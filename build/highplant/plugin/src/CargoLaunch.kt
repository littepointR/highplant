// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.ide.actions.runAnything.activity.RunAnythingProviderBase
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.IconLoader
import com.intellij.util.execution.ParametersListUtil
import java.nio.file.Path

internal val commonCommands = listOf("check", "check --workspace", "build", "build --release", "run", "test", "clippy", "fmt", "clean")

internal fun NativeConfiguration.setCargoTarget(target: NativeTarget, testName: String? = null) {
  name = testName ?: target.name + " · " + target.kind
  options.manifest = manifestPath(project, requireNotNull(target.root))
  options.packageName = target.packageName
  options.kind = target.kind
  options.target = target.name
  options.tests = testName != null || !target.runnable
  options.testName = testName
}

private fun executeCargo(project: Project, init: NativeConfiguration.() -> Unit) {
  if (project.isDisposed || !TrustedProjects.isProjectTrusted(project)) return
  FileDocumentManager.getInstance().saveAllDocuments()
  val manager = RunManager.getInstance(project)
  val settings = manager.createConfiguration(Text.msg("workspace.tool"), NativeType::class.java)
  val configuration = settings.configuration as NativeConfiguration
  configuration.init()
  val existing = manager.tempConfigurationsList.firstOrNull {
    val other = it.configuration as? NativeConfiguration ?: return@firstOrNull false
    other.options == configuration.options
  }
  if (existing == null) {
    manager.setUniqueNameIfNeeded(settings)
    manager.setTemporaryConfiguration(settings)
  }
  val selected = existing ?: settings
  manager.selectedConfiguration = selected
  ProgramRunnerUtil.executeConfiguration(selected, DefaultRunExecutor.getRunExecutorInstance())
}

internal fun executeCargoCommand(project: Project, root: Path, text: String) {
  if (root !in project.service<CargoProject>().configuredRoots() || cargoCommand(text).isEmpty()) return
  executeCargo(project) {
    val command = text.trim()
    name = if (command.startsWith("cargo ")) command else "cargo $command"
    options.manifest = manifestPath(project, root)
    options.command = command
  }
}

internal fun runCargoTests(project: Project, plan: BuildPlan, label: String) {
  val settings = RunManager.getInstance(project).createConfiguration(label, NativeType::class.java)
  val config = settings.configuration as NativeConfiguration
  plan.focus?.let { config.setCargoTarget(it) }
  val run = plan.cargoRun
  config.name = label
  config.options.apply {
    manifest = manifestPath(project, plan.root)
    tests = true
    testName = run.testNames.joinToString("\n")
    features = run.features
    noDefaultFeatures = run.noDefaults
    profile = run.profile
    targetTriple = run.triple
    cargoArguments = ParametersListUtil.join(run.extra)
    arguments = plan.settings.args
  }
  ProgramRunnerUtil.executeConfiguration(settings, DefaultRunExecutor.getRunExecutorInstance())
}

internal fun activateTarget(project: Project, target: NativeTarget) {
  val workspace = project.service<CargoProject>().workspace(target.root) ?: return
  if (target !in workspace.targets || !TrustedProjects.isProjectTrusted(project)) return
  val platform = workspace.platform
  if (platform.hasRunner || platform.targets.any { it != platform.rust?.host }) {
    val answer = Messages.showOkCancelDialog(project, Text.msg("cargo.runner.warning", target.name),
                                             Text.msg("cargo.runner.title"), Text.msg("cargo.command.run"),
                                             Messages.getCancelButton(), Messages.getWarningIcon())
    if (answer != Messages.OK) return
  }
  executeCargo(project) { setCargoTarget(target) }
}

internal class CargoCommandProvider : RunAnythingProviderBase<String>() {
  private fun workspace(context: DataContext): Pair<Project, Path>? {
    val project = CommonDataKeys.PROJECT.getData(context) ?: return null
    if (project.isDisposed || !TrustedProjects.isProjectTrusted(project)) return null
    val file = CommonDataKeys.VIRTUAL_FILE.getData(context)?.takeIf { it.isInLocalFileSystem }
    val root = project.service<CargoProject>().projectRoot(file?.toNioPath()) ?: return null
    return project to root
  }

  override fun getValues(context: DataContext, pattern: String): Collection<String> =
    if (workspace(context) == null) emptyList() else commonCommands.map { "cargo $it" }

  override fun findMatchingValue(context: DataContext, pattern: String): String? =
    pattern.takeIf { it.startsWith("cargo ") && cargoCommand(it).isNotEmpty() && workspace(context) != null }

  override fun execute(context: DataContext, value: String) {
    val (project, root) = workspace(context) ?: return
    executeCargoCommand(project, root, value)
  }

  override fun getCommand(value: String) = value
  override fun getIcon(value: String) = IconLoader.getIcon("/icons/cargo.svg", javaClass)
  override fun getCompletionGroupTitle() = Text.msg("workspace.tool")
}

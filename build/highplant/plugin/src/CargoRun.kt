// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.intellij.execution.ExecutionException
import com.intellij.openapi.components.service
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.io.FileUtil
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import java.nio.file.Path
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent

internal data class CargoRun(
  val features: String = "",
  val noDefaults: Boolean = false,
  val triple: String = "",
  val remote: String = "",
) {
  fun appendTo(command: MutableList<String>) {
    if (triple.isNotBlank()) command.add("--target=$triple")
    if (noDefaults) command.add("--no-default-features")
    if (features.isNotBlank()) command.add("--features=$features")
  }
}

internal fun manifestPath(project: Project, root: Path): String {
  val base = project.basePath?.let(Path::of)
  val directory = if (base != null && root.startsWith(base)) base.relativize(root) else root
  return FileUtil.toSystemIndependentName(directory.resolve("Cargo.toml").toString())
}

private fun CargoProject.targets(root: Path): List<NativeTarget> =
  workspaces.value.firstOrNull { it.root == root }?.targets.orEmpty().filter { it.runnable }

internal fun cargoPlan(project: Project, options: NativeOptions, defaults: Settings, task: Task): BuildPlan {
  val cargo = project.service<CargoProject>()
  val manifest = options.manifest.orEmpty().ifBlank { "Cargo.toml" }
  val root = cargo.configuredRoots().firstOrNull { manifestPath(project, it) == manifest }
             ?: throw ExecutionException(Text.msg("cargo.run.detached", manifest))
  val args = options.arguments.orEmpty().ifBlank { defaults.args }
  val binary = options.target.orEmpty().ifBlank { if (manifest == "Cargo.toml") defaults.target else "" }
  val kind = options.kind.orEmpty().ifBlank { "bin" }
  val pkg = options.packageName?.takeIf { it.isNotBlank() }
  val focus = if (binary.isBlank()) null else {
    cargo.targets(root).singleOrNull { it.name == binary && it.kind == kind && (pkg == null || it.packageName == pkg) }
    ?: throw ExecutionException(Text.msg("cargo.run.missing", binary, manifest))
  }
  val run = CargoRun(options.features.orEmpty(), options.noDefaultFeatures, options.targetTriple.orEmpty(), options.remoteAddress.orEmpty())
  if (task == Task.DEBUG && !validDebugAddress(run.remote)) throw ExecutionException(Text.msg("cargo.remote.invalid"))
  val plan = BuildPlan(root, null, defaults.copy(target = "", args = args), task, focus, cargoRun = run)
  if (!plan.cargo) throw ExecutionException(Text.msg("cargo.run.detached", manifest))
  return plan
}

private data class CargoChoice(val pkg: String?, val kind: String, val name: String) {
  override fun toString(): String {
    if (name.isEmpty()) return Text.msg("cargo.run.default")
    return listOfNotNull(pkg, kind, name).joinToString(" · ")
  }
}

internal class CargoRunEditor(private val project: Project) : SettingsEditor<NativeConfiguration>() {
  private val cargo = project.service<CargoProject>()
  private val manifests = ComboBox<String>().apply { name = "manifest" }
  private val targets = ComboBox<CargoChoice>().apply { name = "target" }
  private val arguments = JBTextField(32).apply { name = "arguments" }
  private val features = JBTextField(32).apply { name = "features" }
  private val noDefaults = JBCheckBox(Text.msg("cargo.run.no.defaults")).apply { name = "noDefaultFeatures" }
  private val triple = JBTextField(32).apply { name = "targetTriple" }
  private val remote = JBTextField(32).apply { name = "remoteAddress" }

  init {
    manifests.addActionListener { refreshTargets(null) }
  }

  private fun refreshTargets(saved: CargoChoice?) {
    val root = cargo.configuredRoots().firstOrNull { manifestPath(project, it) == manifests.selectedItem }
    val choices = mutableListOf(CargoChoice(null, "bin", ""))
    if (root != null) {
      choices.addAll(cargo.targets(root).map { CargoChoice(it.packageName, it.kind, it.name) })
    }
    val selected = if (saved == null || saved.name.isEmpty()) choices.first() else {
      choices.singleOrNull { it.kind == saved.kind && it.name == saved.name && (saved.pkg == null || it.pkg == saved.pkg) }
      ?: saved.also { choices.add(it) }
    }
    targets.model = DefaultComboBoxModel(choices.toTypedArray())
    targets.selectedItem = selected
  }

  override fun resetEditorFrom(config: NativeConfiguration) {
    val options = config.options
    val paths = cargo.configuredRoots().map { manifestPath(project, it) }
    val saved = options.manifest.orEmpty().ifBlank { "Cargo.toml" }
    manifests.model = DefaultComboBoxModel((paths + saved).distinct().toTypedArray())
    manifests.selectedItem = saved
    refreshTargets(CargoChoice(options.packageName?.takeIf { it.isNotBlank() }, options.kind.orEmpty().ifBlank { "bin" },
                              options.target.orEmpty()))
    arguments.text = options.arguments.orEmpty()
    features.text = options.features.orEmpty()
    noDefaults.isSelected = options.noDefaultFeatures
    triple.text = options.targetTriple.orEmpty()
    remote.text = options.remoteAddress.orEmpty()
  }

  override fun applyEditorTo(config: NativeConfiguration) {
    val manifest = manifests.selectedItem as? String ?: throw ConfigurationException(Text.msg("cargo.unlinked"))
    val target = targets.selectedItem as? CargoChoice ?: throw ConfigurationException(Text.msg("cargo.unlinked"))
    val address = remote.text.trim()
    if (!validDebugAddress(address)) throw ConfigurationException(Text.msg("cargo.remote.invalid"))
    val options = config.options
    options.manifest = manifest
    options.packageName = target.pkg
    options.kind = target.kind
    options.target = target.name
    options.arguments = arguments.text
    options.features = features.text.trim()
    options.noDefaultFeatures = noDefaults.isSelected
    options.targetTriple = triple.text.trim()
    options.remoteAddress = address
  }

  override fun createEditor(): JComponent = panel {
    row(Text.msg("cargo.run.manifest")) { cell(manifests).align(AlignX.FILL) }
    row(Text.msg("cargo.run.target")) { cell(targets).align(AlignX.FILL) }
    row(Text.msg("cargo.run.triple")) { cell(triple).align(AlignX.FILL) }
    row(Text.msg("cargo.run.features")) {
      cell(features).align(AlignX.FILL).comment(Text.msg("cargo.run.features.help"))
    }
    row("") { cell(noDefaults) }
    row(Text.msg("settings.args")) { cell(arguments).align(AlignX.FILL) }
    row(Text.msg("cargo.remote.address")) {
      cell(remote).align(AlignX.FILL).comment(Text.msg("cargo.remote.help"))
    }
  }
}

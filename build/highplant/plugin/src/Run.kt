// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionManager
import com.intellij.execution.Executor
import com.intellij.execution.RunManager
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunConfigurationBase
import com.intellij.execution.configurations.RunConfigurationOptions
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ProgramRunner
import com.intellij.execution.runners.RunContentBuilder
import com.intellij.icons.AllIcons
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.ui.dsl.builder.panel
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.JTextField
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.concurrency.resolvedPromise

internal class NativeType : ConfigurationTypeBase(
  "HighplantNative", Text.msg("workspace.tool"), Text.msg("run.description"), AllIcons.Actions.Execute
) {
  init {
    addFactory(object : ConfigurationFactory(this) {
      override fun getId(): String = "HighplantNative"
      override fun getOptionsClass(): Class<NativeOptions> = NativeOptions::class.java
      override fun createTemplateConfiguration(project: Project): RunConfiguration = NativeConfiguration(project, this)
    })
  }
}

internal class NativeOptions : RunConfigurationOptions() {
  var target by string()
  var arguments by string()
}

internal class NativeConfiguration(project: Project, factory: ConfigurationFactory) :
  RunConfigurationBase<NativeOptions>(project, factory, Text.msg("workspace.tool")) {
  override fun getOptions(): NativeOptions = super.getOptions() as NativeOptions

  override fun getConfigurationEditor() = object : SettingsEditor<NativeConfiguration>() {
    private val target = JTextField(28)
    private val args = JTextField(42)

    override fun resetEditorFrom(config: NativeConfiguration) {
      target.text = config.options.target.orEmpty()
      args.text = config.options.arguments.orEmpty()
    }

    override fun applyEditorTo(config: NativeConfiguration) {
      config.options.target = target.text.trim()
      config.options.arguments = args.text
    }

    override fun createEditor(): JComponent = panel {
      row(Text.msg(if (rust) "settings.bin" else "settings.target")) { cell(target) }
      row(Text.msg("settings.args")) { cell(args) }
      row { comment(Text.msg("run.defaults")) }
    }
  }

  override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState {
    if (!TrustedProjects.isProjectTrusted(project)) throw ExecutionException(Text.msg("workspace.trust"))
    val path = project.basePath ?: throw ExecutionException(Text.msg("workspace.open"))
    val defaults = Settings.load(project)
    val settings = defaults.copy(
      target = options.target.orEmpty().ifBlank { defaults.target },
      args = options.arguments.orEmpty().ifBlank { defaults.args },
    )
    val task = if (executor.id == DefaultDebugExecutor.EXECUTOR_ID) Task.DEBUG else Task.RUN
    return RunProfileState { _, _ ->
      val selected = FileEditorManager.getInstance(project).selectedFiles.firstOrNull { it.isInLocalFileSystem }
      val source = selected?.toNioPath()
      val root = if (rust) project.service<CargoProject>().executionRoot(source) ?: throw ExecutionException(Text.msg("cargo.unlinked"))
                 else Path.of(path)
      prepareTask(project, BuildPlan(root, source, settings, task), name)
    }
  }
}

internal class NativeDebugRunner : ProgramRunner<RunnerSettings> {
  override fun getRunnerId(): String = "HighplantLLDB"
  override fun canRun(executorId: String, profile: RunProfile): Boolean =
    executorId == DefaultDebugExecutor.EXECUTOR_ID && profile is NativeConfiguration

  override fun execute(environment: ExecutionEnvironment) {
    val state = environment.state ?: return
    ExecutionManager.getInstance(environment.project).startRunProfile(environment) {
      FileDocumentManager.getInstance().saveAllDocuments()
      val result = requireNotNull(state.execute(environment.executor, this))
      resolvedPromise(RunContentBuilder(result, environment).showRunContent(environment.contentToReuse))
    }
  }
}

internal class NativeProject : ProjectActivity {
  override suspend fun execute(project: Project) {
    val root = project.basePath?.let { Path.of(it) } ?: return
    if (!TrustedProjects.isProjectTrusted(project)) return
    val manifest = if (rust) "Cargo.toml" else "CMakeLists.txt"
    val found = withContext(Dispatchers.IO) { Files.isRegularFile(root.resolve(manifest)) }
    if (rust) {
      val cargo = project.service<CargoProject>()
      cargo.open(found)
      if (cargo.projectRoot() == null) return
    }
    else if (!found) return
    withContext(Dispatchers.EDT) {
      if (!project.isDisposed) ensureRunConfiguration(project)
    }
  }
}

internal fun ensureRunConfiguration(project: Project) {
  val key = "highplant.configured." + System.getProperty("highplant.edition")
  val props = PropertiesComponent.getInstance(project)
  if (props.getBoolean(key)) return
  val manager = RunManager.getInstance(project)
  if (manager.getConfigurationSettingsList(NativeType::class.java).isEmpty()) {
    val previous = manager.selectedConfiguration
    val label = Text.msg("workspace.tool") + " · " + project.name
    val config = manager.createConfiguration(label, NativeType::class.java)
    manager.addConfiguration(config)
    if (previous == null) manager.selectedConfiguration = config
  }
  props.setValue(key, true)
}

// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.intellij.diagnostic.rethrowControlFlowException
import com.intellij.execution.DefaultExecutionResult
import com.intellij.execution.ExecutionException
import com.intellij.execution.RunManager
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.filters.RegexpFilter
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.execution.ui.RunContentManager
import com.intellij.ide.impl.ProjectUtil
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorOpenRequest
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.ui.dsl.builder.panel
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JTextField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

internal fun restart(project: Project) {
  LspClientManager.getInstance(project).stopAndRestartClientsIfNeeded(NativeLanguage::class.java)
}

private fun message(project: Project?, details: String) {
  Messages.showErrorDialog(project, details, Text.msg("workspace.name"))
}

internal class OptionsAction : DumbAwareAction() {
  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    if (rust) {
      ShowSettingsUtil.getInstance().showSettingsDialog(project, RustConfigurable::class.java)
      return
    }
    val previous = Settings.load(project)
    val tools = JTextField(previous.tools, 42)
    val target = JTextField(previous.target, 28)
    val args = JTextField(previous.args, 42)
    val build = JTextField(previous.build, 42)
    val configure = JTextField(previous.configure, 42)
    val dialog = object : DialogWrapper(project) {
      init {
        title = Text.msg("settings.name")
        init()
      }

      override fun createCenterPanel() = panel {
        row(Text.msg("settings.tools")) { cell(tools) }
        row(Text.msg("settings.target")) { cell(target) }
        row(Text.msg("settings.args")) { cell(args) }
        row(Text.msg("settings.build")) { cell(build) }
        row(Text.msg("settings.cmake")) { cell(configure) }
        row { comment(Text.msg("settings.auto")) }
      }

      override fun doValidate(): ValidationInfo? {
        if (tools.text.isNotBlank() && !runCatching { Path.of(tools.text.trim()).isAbsolute }.getOrDefault(false)) {
          return ValidationInfo(Text.msg("settings.absolute"), tools)
        }
        return null
      }
    }
    if (dialog.showAndGet()) {
      Settings(tools.text.trim(), target.text.trim(), args.text, build.text.trim(), configure.text).save(project)
      restart(project)
    }
  }
}

internal class RestartAction : DumbAwareAction() {
  override fun actionPerformed(e: AnActionEvent) {
    e.project?.let(::restart)
  }
}

internal class NewWorkspace : DumbAwareAction() {
  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project
    val defaultPath = Path.of(System.getProperty("user.home"), "highplant-projects", "hello")
    val location = TextFieldWithBrowseButton(JTextField(defaultPath.toString(), 45))
    location.addBrowseFolderListener(project, FileChooserDescriptorFactory.createSingleFolderDescriptor())
    val kind = JComboBox(arrayOf("C++", "C"))
    val dialog = object : DialogWrapper(project) {
      init {
        title = Text.msg("workspace.create")
        init()
      }

      override fun createCenterPanel(): JComponent = panel {
        row(Text.msg("workspace.path")) { cell(location) }
        if (!rust) row(Text.msg("workspace.language")) { cell(kind) }
      }
    }
    if (!dialog.showAndGet()) return
    val path = location.text.trim()
    val c = kind.selectedIndex == 1
    e.coroutineScope.launch {
      try {
        withContext(Dispatchers.IO) {
          val root = Path.of(path)
          require(root.isAbsolute) { Text.msg("settings.absolute") }
          val source = createExample(root, c)
          val opened = ProjectUtil.openOrImport(root) ?: return@withContext
          val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(source) ?: return@withContext
          FileEditorManager.getInstance(opened).openFile(file, FileEditorOpenRequest.withFocus(true))
        }
      }
      catch (ex: CancellationException) {
        throw ex
      }
      catch (ex: Exception) {
        withContext(Dispatchers.EDT) { message(project, ex.message ?: Text.msg("workspace.failed")) }
      }
    }
  }
}

internal fun createExample(root: Path, c: Boolean): Path {
  Files.createDirectories(root)
  require(Files.list(root).use { it.findAny().isEmpty }) { Text.msg("workspace.empty") }
  val folder = if (rust) "rust" else if (c) "c" else "cpp"
  val files = if (rust) listOf("Cargo.toml", "src/main.rs") else listOf("CMakeLists.txt", if (c) "main.c" else "main.cpp")
  for (file in files) {
    val dest = root.resolve(file)
    Files.createDirectories(dest.parent)
    val data = requireNotNull(NewWorkspace::class.java.getResourceAsStream("/examples/$folder/$file")).use { it.readBytes() }
    Files.write(dest, data, StandardOpenOption.CREATE_NEW)
  }
  return root.resolve(files.last())
}

internal class BuildAction : ToolAction(Task.BUILD)
internal class RunAction : ToolAction(Task.RUN)
internal class DebugAction : ToolAction(Task.DEBUG)
internal class TestAction : ToolAction(Task.TEST)
internal class FormatAction : ToolAction(Task.FORMAT)
internal class CleanAction : ToolAction(Task.CLEAN)
internal class CheckAction : ToolAction(Task.CHECK)
internal class ReloadAction : ToolAction(Task.RELOAD)

internal abstract class ToolAction(private val task: Task) : DumbAwareAction() {
  override fun getActionUpdateThread() = ActionUpdateThread.BGT

  private fun usesConfiguration(e: AnActionEvent) =
    rust && e.place != CARGO_CONTEXT && task in setOf(Task.BUILD, Task.RUN, Task.DEBUG)

  override fun update(e: AnActionEvent) {
    val target = if (usesConfiguration(e)) null else e.getData(TARGET_SELECTION)?.value
    val canExecute = task !in setOf(Task.RUN, Task.DEBUG) || target?.runnable != false || (rust && target.testable)
    e.presentation.isEnabled = e.project?.basePath != null && canExecute
  }

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    if (!TrustedProjects.isProjectTrusted(project)) return message(project, Text.msg("workspace.trust"))
    val root = project.basePath ?: return message(project, Text.msg("workspace.open"))
    val active = e.getData(CommonDataKeys.VIRTUAL_FILE)?.takeIf { it.isInLocalFileSystem }?.toNioPath()
    val configured = usesConfiguration(e)
    val target = if (configured) null else e.getData(TARGET_SELECTION)?.value
    FileDocumentManager.getInstance().saveAllDocuments()
    val cargoRoot = if (configured) null else target?.root ?: e.getData(CARGO_ROOT)?.value
    val config = if (configured) {
      RunManager.getInstance(project).selectedConfiguration?.configuration as? NativeConfiguration
    }
    else null
    val plan = if (config != null) {
      try {
        config.plan(task, active)
      }
      catch (ex: ExecutionException) {
        return message(project, ex.message ?: Text.msg("cargo.unlinked"))
      }
    }
    else {
      val directory = if (rust) cargoRoot ?: project.service<CargoProject>().executionRoot(active)
                                ?: return message(project, Text.msg("cargo.unlinked"))
                      else Path.of(root)
      val settings = Settings.load(project)
      if (rust && target != null && task.usesCargoTarget) {
        try {
          project.service<CargoProject>().targetPlan(directory, settings, task, target)
        }
        catch (ex: ExecutionException) {
          return message(project, ex.message ?: Text.msg("cargo.unlinked"))
        }
      }
      else {
        val defaults = if (rust && task == Task.TEST) settings.copy(args = "") else settings
        BuildPlan(directory, active, defaults, task, target)
      }
    }
    startTask(project, plan, e.presentation.text ?: Text.msg("workspace.tool"))
  }
}

internal fun startTask(project: Project, plan: BuildPlan, label: String) {
  if (plan.tests && (plan.task == Task.TEST || plan.task == Task.RUN)) return runCargoTests(project, plan, label)
  val result = prepareTask(project, plan, label)
  val console = requireNotNull(result.executionConsole)
  val handler = requireNotNull(result.processHandler)
  val tab = RunContentDescriptor(console, handler, console.component, Text.msg("workspace.tool") + " · " + label)
  RunContentManager.getInstance(project).showRunContent(DefaultRunExecutor.getRunExecutorInstance(), tab)
  handler.startNotify()
}

internal data class TargetList(val items: List<NativeTarget> = emptyList(), val message: String = Text.msg("targets.empty"))

@Service(Service.Level.PROJECT)
internal class NativeTasks(val scope: CoroutineScope) {
  val targets = MutableStateFlow(TargetList(message = Text.msg("targets.load")))
}

internal fun prepareTask(
  project: Project,
  plan: BuildPlan,
  label: String,
  configuration: NativeConfiguration? = null,
): DefaultExecutionResult {
  val scope = project.service<NativeTasks>().scope
  val handler = BuildHandler(plan) { runTask(scope, project, plan, label, it) }
  if (plan.tests && plan.task == Task.RUN && configuration != null) {
    return cargoTestResult(plan, handler, configuration)
  }
  val console = TextConsoleBuilderFactory.getInstance().createBuilder(project).apply {
    addFilter(RegexpFilter(project, "\$FILE_PATH\$:\$LINE\$:\$COLUMN\$"))
  }.console
  console.attachToProcess(handler)
  return DefaultExecutionResult(console, handler)
}

private fun runTask(scope: CoroutineScope, project: Project, plan: BuildPlan, label: String, handler: BuildHandler) {
  scope.launch(Dispatchers.IO) {
    var result = 1
    try {
      result = runInterruptible { handler.build() }
      if (project.isDisposed || handler.cancelled) return@launch
      if (plan.task == Task.FORMAT) LocalFileSystem.getInstance().refresh(true)
      if (result != 0) return@launch
      if (plan.needsReload()) restart(project)
      if (plan.task == Task.RELOAD || (plan.cmake && plan.task in setOf(Task.BUILD, Task.RUN, Task.DEBUG, Task.TEST))) {
        val targets = plan.targets()
        if (plan.cargo) project.service<CargoProject>().importWorkspace(plan)
        else project.service<NativeTasks>().targets.value = TargetList(targets)
        if (plan.task == Task.RELOAD) {
          handler.notifyTextAvailable(Text.msg("targets.loaded", targets.size) + "\n", ProcessOutputTypes.SYSTEM)
          withContext(Dispatchers.EDT) {
            ToolWindowManager.getInstance(project).getToolWindow(Text.msg("workspace.tool"))?.show()
          }
        }
      }
      if (plan.task != Task.DEBUG && (plan.task != Task.RUN || plan.cargo)) return@launch
      val programs = plan.programs()
      require(programs.isNotEmpty()) { Text.msg("console.none") }
      val program = if (programs.size == 1) programs.first() else withContext(Dispatchers.EDT) {
        val target = JComboBox(programs.map { it.name }.toTypedArray())
        val dialog = object : DialogWrapper(project) {
          init {
            title = label
            init()
          }

          override fun createCenterPanel(): JComponent = panel {
            row(Text.msg("console.choose")) { cell(target) }
          }
        }
        if (dialog.showAndGet()) programs.getOrNull(target.selectedIndex) else null
      } ?: return@launch
      val args = plan.arguments
      if (handler.cancelled) return@launch
      if (plan.task == Task.DEBUG) {
        if (plan.cargo) plan.cargoRun.checkDebugProgram(program.executable)
        withContext(Dispatchers.EDT) {
          if (!project.isDisposed) startDebug(project, plan.root, program, args, plan.cargoRun.remote)
        }
      }
      else {
        result = runInterruptible { handler.execute(listOf(program.executable.toString()) + args) }
      }
    }
    catch (ex: CancellationException) {
      handler.destroyProcess()
      throw ex
    }
    catch (ex: Exception) {
      rethrowControlFlowException(ex)
      if (ex !is ExecutionException) Logger.getInstance(BuildHandler::class.java).warn(ex)
      result = 1
      handler.notifyTextAvailable(Text.msg("console.error", ex.message ?: ex.javaClass.simpleName) + "\n", ProcessOutputTypes.STDERR)
    }
    finally {
      handler.finish(result)
    }
  }
}

private class BuildHandler(private val plan: BuildPlan, private val start: (BuildHandler) -> Unit) : ProcessHandler() {
  @Volatile private var process: Process? = null
  private val stopped = AtomicBoolean()
  val cancelled: Boolean get() = stopped.get()

  override fun startNotify() {
    super.startNotify()
    start(this)
  }

  override fun getProcessInput(): OutputStream? = process?.outputStream
  override fun detachIsDefault(): Boolean = false
  override fun detachProcessImpl() = destroyProcessImpl()
  override fun destroyProcessImpl() {
    stopped.set(true)
    process?.let { child ->
      child.descendants().use { children -> children.forEach { it.destroyForcibly() } }
      child.destroyForcibly()
    }
  }

  fun finish(code: Int) {
    val status = if (cancelled) 130 else code
    notifyTextAvailable("\n" + Text.msg("console.finished", status) + "\n", ProcessOutputTypes.SYSTEM)
    notifyProcessTerminated(status)
  }

  fun build(): Int {
    if (plan.cargo) notifyTextAvailable(Text.msg("cargo.working.directory", plan.root) + "\n", ProcessOutputTypes.SYSTEM)
    val features = plan.cargoRun.addedFeatures
    if (features.isNotEmpty()) {
      notifyTextAvailable(Text.msg("cargo.required.added", features.joinToString()) + "\n", ProcessOutputTypes.SYSTEM)
    }
    for (command in plan.commands()) {
      val code = execute(command)
      if (code != 0) return code
    }
    return 0
  }

  fun execute(command: List<String>): Int {
    if (cancelled) return 130
    val line = GeneralCommandLine(command).withWorkDirectory(plan.root.toFile())
      .withEnvironment(plan.settings.environment()).withRedirectErrorStream(true)
    notifyTextAvailable("$ " + line.commandLineString + "\n", ProcessOutputTypes.SYSTEM)
    val child = try {
      line.createProcess()
    }
    catch (e: com.intellij.execution.ExecutionException) {
      throw IllegalStateException(Text.msg("console.missing", command.first()), e)
    }
    process = child
    if (cancelled) destroyProcessImpl()
    try {
      child.inputStream.bufferedReader().use { stream ->
        if (plan.cargo && plan.task in setOf(Task.DEBUG, Task.RELOAD)) {
          stream.forEachLine { if (!plan.recordCargoOutput(it)) notifyTextAvailable("$it\n", ProcessOutputTypes.STDOUT) }
        }
        else {
          val buffer = CharArray(4096)
          while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            notifyTextAvailable(String(buffer, 0, count), ProcessOutputTypes.STDOUT)
          }
        }
      }
      return child.waitFor()
    }
    finally {
      if (child.isAlive) destroyProcessImpl()
      process = null
    }
  }
}

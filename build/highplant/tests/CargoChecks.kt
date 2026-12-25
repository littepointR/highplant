// This test runs only in a disposable IDE profile.
package io.highplant.tests

import com.intellij.execution.ExecutionException
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.execution.ui.RunContentManager
import com.intellij.ide.actions.runAnything.activity.RunAnythingProvider
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.TextFieldWithHistory
import com.intellij.xdebugger.XDebuggerManager
import java.awt.Component
import java.awt.Container
import java.awt.Window
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JTextField
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jdom.Element

internal fun components(node: Component): Sequence<Component> = sequence {
  yield(node)
  if (node is Container) for (child in node.components) yieldAll(components(child))
}

internal data class LaunchFields(
  val profile: String = "",
  val cargo: String = "",
  val args: String = "",
  val addRequired: Boolean = true,
  val tests: Boolean = false,
  val testName: String = "",
)

internal class CargoChecks(private val project: Project, private val log: (String) -> Unit) {
  private val manager = RunManager.getInstance(project)

  suspend fun save(
    name: String,
    manifest: String,
    target: String,
    features: String = "",
    noDefaults: Boolean = false,
    triple: String = "",
    remote: String = "",
    launch: LaunchFields = LaunchFields(),
  ): RunnerAndConfigurationSettings = withContext(Dispatchers.EDT) {
    val factory = manager.allSettings.first { it.type.id == "HighplantNative" }.factory
    val config = manager.createConfiguration(name, factory).configuration
    @Suppress("UNCHECKED_CAST")
    val editor = config.configurationEditor as SettingsEditor<RunConfiguration>
    try {
      editor.resetFrom(config)
      val fields = components(editor.component).filter { it.name != null }.associateBy { it.name }
      val paths = fields["manifest"] as JComboBox<*>
      val choices = fields["target"] as JComboBox<*>
      val address = fields["remoteAddress"] as JTextField
      val flags = fields["features"] as JTextField
      val defaults = fields["noDefaultFeatures"] as JCheckBox
      val platform = fields["targetTriple"] as JTextField
      val profile = fields["profile"] as JComboBox<*>
      val extra = fields["cargoArguments"] as JTextField
      val program = fields["arguments"] as JTextField
      val required = fields["addRequiredFeatures"] as JCheckBox
      val tests = fields["tests"] as JCheckBox
      val testName = fields["testName"] as JTextField
      paths.selectedItem = manifest
      choices.selectedIndex = (0 until choices.itemCount).single { choices.getItemAt(it).toString() == target }
      flags.text = features
      defaults.isSelected = noDefaults
      platform.text = triple
      profile.selectedItem = launch.profile
      extra.text = "--bin different"
      program.text = launch.args
      required.isSelected = launch.addRequired
      if (tests.isEnabled) tests.isSelected = launch.tests
      testName.text = launch.testName
      try {
        editor.applyTo(config)
        error("Accepted an extra target selector")
      }
      catch (_: ConfigurationException) {
        extra.text = launch.cargo
      }
      address.text = "host:3333\ncontinue"
      try {
        editor.applyTo(config)
        error("Invalid remote address")
      }
      catch (_: ConfigurationException) {
        address.text = remote
      }
      editor.applyTo(config)
      val xml = Element("configuration")
      config.writeExternal(xml)
      val saved = manager.createConfiguration(name, factory)
      saved.configuration.readExternal(xml)
      paths.selectedIndex = 0
      choices.selectedIndex = 0
      flags.text = ""
      platform.text = ""
      defaults.isSelected = false
      address.text = ""
      profile.selectedItem = ""
      extra.text = ""
      program.text = ""
      tests.isSelected = false
      testName.text = ""
      required.isSelected = false
      editor.resetFrom(saved.configuration)
      check(paths.selectedItem == manifest && choices.selectedItem.toString() == target)
      check(flags.text == features && defaults.isSelected == noDefaults && platform.text == triple && address.text == remote)
      check(profile.selectedItem == launch.profile && extra.text == launch.cargo && program.text == launch.args)
      check(required.isSelected == launch.addRequired && tests.isSelected == launch.tests && testName.text == launch.testName)
      if ("lamp-test" in target) check(required.isVisible && "board" in required.text)
      manager.addConfiguration(saved)
      log("Restored $name from XML with $manifest and $target")
      saved
    }
    finally {
      Disposer.dispose(editor)
    }
  }

  suspend fun execute(
    saved: RunnerAndConfigurationSettings,
    debug: Boolean = false,
    expected: Int = 0,
  ): String {
    val text = StringBuffer()
    val result = withContext(Dispatchers.EDT) {
      val executor = if (debug) DefaultDebugExecutor.getDebugExecutorInstance() else DefaultRunExecutor.getRunExecutorInstance()
      val env = ExecutionEnvironmentBuilder.create(executor, saved).build()
      val execution = requireNotNull(requireNotNull(env.state).execute(executor, env.runner))
      val process = requireNotNull(execution.processHandler)
      process.addProcessListener(object : ProcessListener {
        override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
          text.append(event.text)
        }
      })
      process.startNotify()
      execution
    }
    val process = requireNotNull(result.processHandler)
    try {
      check(withContext(Dispatchers.IO) { process.waitFor(75_000) })
      log("Executed ${saved.name}, exit ${process.exitCode}\n$text")
      check(process.exitCode == expected) { "Expected exit $expected. Got ${process.exitCode}." }
      if (debug && expected == 1) check("GDB server" in text && XDebuggerManager.getInstance(project).currentSession == null)
      return text.toString()
    }
    finally {
      withContext(Dispatchers.EDT) {
        if (!process.isProcessTerminated) process.destroyProcess()
        result.executionConsole?.let(Disposer::dispose)
      }
    }
  }

  suspend fun command(source: VirtualFile, arguments: String) {
    val content = RunContentManager.getInstance(project)
    val existing = withContext(Dispatchers.EDT) { content.allDescriptors.mapNotNull { it.processHandler } }
    val data = SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project).add(CommonDataKeys.VIRTUAL_FILE, source).build()
    val quick = arguments.startsWith("cargo ")
    if (quick) {
      withContext(Dispatchers.EDT) {
        val provider = requireNotNull(RunAnythingProvider.findMatchedProvider(data, arguments))
        @Suppress("UNCHECKED_CAST")
        (provider as RunAnythingProvider<String>).execute(data, arguments)
      }
    }
    else runDialog(data, arguments)
    withTimeout(45_000) {
      while (!withContext(Dispatchers.EDT) {
        val process = content.allDescriptors.mapNotNull { it.processHandler }.firstOrNull { it !in existing }
                      ?: return@withContext false
        if (!process.isProcessTerminated) return@withContext false
        check(process.exitCode == 0) { arguments }
        true
      }) delay(100)
    }
    if (quick) {
      val saved = withContext(Dispatchers.EDT) {
        val selected = requireNotNull(manager.selectedConfiguration)
        check(selected.name == arguments && selected.isTemporary)
        manager.makeStable(selected)
        selected
      }
      check(arguments.removePrefix("cargo ") in execute(saved))
      log("Saved and reran the Cargo command from Run Anything")
    }
    log("Ran Cargo command $arguments")
  }

  private suspend fun runDialog(data: DataContext, arguments: String) {
    ApplicationManager.getApplication().invokeLater {
      val action = requireNotNull(ActionManager.getInstance().getAction("Highplant.CargoCommand"))
      action.actionPerformed(AnActionEvent.createEvent(action, data, null, "HighplantTest", ActionUiKind.NONE, null))
    }
    withTimeout(20_000) {
      while (!withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
        val dialog = Window.getWindows().filterIsInstance<JDialog>().firstOrNull { it.isShowing && it.title == "Run Cargo Command" }
                     ?: return@withContext false
        components(dialog).filterIsInstance<TextFieldWithHistory>().single().text = arguments
        requireNotNull(dialog.rootPane.defaultButton).doClick()
        true
      }) delay(100)
    }
  }

  suspend fun checkRejected(saved: RunnerAndConfigurationSettings, message: String) {
    try {
      execute(saved)
      error("The IDE ran a configuration with a missing target or manifest")
    }
    catch (e: ExecutionException) {
      check(message in e.message.orEmpty())
      log("Rejected the configuration. ${e.message}")
    }
  }
}

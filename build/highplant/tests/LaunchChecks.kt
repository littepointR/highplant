// This test runs only in a disposable IDE profile.
package io.highplant.tests

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.testframework.sm.runner.ui.SMTRunnerConsoleView
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.execution.ui.RunContentManager
import com.intellij.ide.DataManager
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.impl.ActionButton
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.writeAction
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorOpenRequest
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XDebuggerUtil
import io.highplant.NativeBreakpoint
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal class LaunchChecks(
  private val project: Project,
  private val cargo: CargoChecks,
  private val log: (String) -> Unit,
) {
  private val editors = FileEditorManager.getInstance(project)
  private val content = RunContentManager.getInstance(project)

  suspend fun reload(tree: JTree, path: Path, saved: RunnerAndConfigurationSettings) {
    val manifest = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
    val original = Files.readString(path)
    fun items() = (tree.model.root as DefaultMutableTreeNode).depthFirstEnumeration().asSequence()
      .filterIsInstance<DefaultMutableTreeNode>().mapNotNull { it.userObject }.toList()
    val other = withContext(Dispatchers.EDT) { items().first { it.toString().startsWith("NativeTarget(name=hello,") } }
    suspend fun update(text: String, failed: Boolean) {
      Files.writeString(path, text)
      manifest.refresh(false, false)
      withTimeout(35_000) {
        while (!withContext(Dispatchers.EDT) {
          val nodes = items()
          val header = nodes.map { it.toString() }.singleOrNull {
            it.startsWith("CargoGroup(root=${path.parent},") && "directory=${path.parent}, header=true," in it
          } ?: return@withContext false
          if (("error=null" !in header) != failed) return@withContext false
          check(nodes.any { it === other })
          check(nodes.any { it.toString().startsWith("NativeTarget(name=lamp-test,") })
          true
        }) delay(200)
      }
    }
    update(original + "\n[invalid", true)
    cargo.checkRejected(saved, "Fix the manifest")
    update(original, false)
    cargo.execute(saved)
    log("Kept the previous targets during an import error. Only the affected root reloaded.")
  }

  private fun popup(tree: JTree, id: String) {
    val action = requireNotNull(ActionManager.getInstance().getAction("Highplant.$id"))
    val context = DataManager.getInstance().getDataContext(tree)
    action.actionPerformed(AnActionEvent.createEvent(action, context, null, "Highplant.CargoContext", ActionUiKind.NONE, null))
  }

  suspend fun tree(tree: JTree, source: VirtualFile, result: Path) {
    withContext(Dispatchers.EDT) { popup(tree, "CargoSource") }
    withTimeout(30_000) {
      while (!withContext(Dispatchers.EDT) { editors.selectedFiles.firstOrNull() == source }) delay(120)
    }
    log("Opened the target source from the Cargo popup")
    run(0) {
      val path = requireNotNull(tree.selectionPath)
      tree.scrollPathToVisible(path)
      val bounds = requireNotNull(tree.getPathBounds(path))
      for (click in 1..2) {
        for (id in listOf(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED, MouseEvent.MOUSE_CLICKED)) {
          tree.dispatchEvent(MouseEvent(tree, id, System.currentTimeMillis(), 0, bounds.x + 12, bounds.y + bounds.height / 2,
                                        click, false, MouseEvent.BUTTON1))
        }
      }
    }
    withContext(Dispatchers.EDT) { check(RunManager.getInstance(project).selectedConfiguration?.isTemporary == true) }
    check(Files.readString(result) == "true false ")
    log("Double-click ran the selected binary in a temporary configuration")
  }

  private suspend fun run(exit: Int, action: () -> Unit): RunContentDescriptor {
    val previous = withContext(Dispatchers.EDT) {
      val existing = content.allDescriptors.mapNotNull { it.processHandler }
      action()
      existing
    }
    return withTimeout(60_000) {
      suspend fun result() = withContext(Dispatchers.EDT) {
        val tab = content.allDescriptors.firstOrNull { it.processHandler != null && it.processHandler !in previous }
                  ?: return@withContext null
        val handler = requireNotNull(tab.processHandler)
        if (!handler.isProcessTerminated) return@withContext null
        check(handler.exitCode == exit) { "Expected $exit, got ${handler.exitCode}" }
        tab
      }
      var tab = result()
      while (tab == null) {
        delay(100)
        tab = result()
      }
      tab
    }
  }

  private suspend fun entry(source: VirtualFile, function: String): RunnerAndConfigurationSettings {
    editors.openFile(source, FileEditorOpenRequest.withFocus(true))
    withTimeout(45_000) {
      while (!withContext(Dispatchers.EDT) {
        val editor = editors.selectedTextEditor ?: return@withContext false
        val doc = editor.document
        val offset = doc.text.indexOf("fn $function(") + 3
        val marks = DocumentMarkupModel.forDocument(doc, project, true).allHighlighters + editor.markupModel.allHighlighters
        marks.any { it.gutterIconRenderer != null && offset in it.startOffset until it.endOffset }
      }) delay(150)
    }
    val setting = withContext(Dispatchers.EDT) {
      val psi = requireNotNull(PsiManager.getInstance(project).findFile(source))
      val offset = psi.text.indexOf("fn $function(") + 3
      val context = ConfigurationContext(requireNotNull(psi.findElementAt(offset)))
      requireNotNull(context.configuration)
    }
    check(setting.type.id == "HighplantNative")
    log("Found a gutter action and a Cargo configuration for $function")
    return setting
  }

  suspend fun tests(main: VirtualFile, file: Path, tree: JTree) {
    val program = entry(main, "main")
    val run = cargo.execute(program)
    check("--bin lamp-test" in run && "--features=board" in run && "--all-features" !in run)
    val source = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file))
    val one = entry(source, "reads")
    val output = cargo.execute(one)
    check("--exact board::reads" in output && "board::reads ... ok" in output && "reads_again ... FAILED" !in output)
    debug(source, one, Files.readAllLines(file).indexOfFirst { "assert_eq!" in it })
    val ignored = cargo.execute(entry(source, "skipped"))
    check("--exact board::skipped --ignored" in ignored && "board::skipped ... ok" in ignored)
    val first = run(101) { popup(tree, "Run") }
    val view = first.executionConsole as SMTRunnerConsoleView
    withTimeout(20_000) {
      while (!withContext(Dispatchers.EDT) {
        val root = view.resultsViewer.testsRootNode
        val tests = root.allTests.filter { it.isLeaf }
        if (root.isInProgress || tests.size < 3) return@withContext false
        log("Test tree " + tests.map { listOf(it.name, it.isPassed, it.isDefect, it.isIgnored, it.locationUrl) })
        check(tests.single { it.name == "board::reads" }.isPassed)
        check(tests.single { it.name == "board::skipped" }.isIgnored)
        val failure = tests.single { it.name == "board::reads_again" }
        check(failure.isDefect && "tests/smoke.rs:8:" in failure.locationUrl.orEmpty())
        check("extra test" in failure.stacktrace.orEmpty())
        val location = requireNotNull(failure.getLocation(project, GlobalSearchScope.allScope(project)))
        check(location.virtualFile == source)
        requireNotNull(failure.getDescriptor(location, view.properties)).navigate(true)
        true
      }) delay(100)
    }
    withTimeout(15_000) {
      while (!withContext(Dispatchers.EDT) {
        val editor = editors.selectedTextEditor ?: return@withContext false
        editor.virtualFile == source && editor.caretModel.logicalPosition.line == 7
      }) delay(100)
    }
    val tab = run(101) {
      val buttons = components(first.component).filterIsInstance<ActionButton>().toList()
      val name = "Rerun Failed Rust Tests"
      val button = buttons.firstOrNull { it.action.templatePresentation.text == name }
      log("Rerun button ${button?.isShowing}. Restart actions " + first.restartActions.map { it.templatePresentation.text })
      val action = button?.action ?: first.restartActions.single { it.templatePresentation.text == name }
      val data = DataManager.getInstance().getDataContext(button ?: first.component)
      action.actionPerformed(AnActionEvent.createEvent(action, data, null, "HighplantTest", ActionUiKind.NONE, null))
    }
    withTimeout(20_000) {
      while (!withContext(Dispatchers.EDT) {
        val root = (tab.executionConsole as SMTRunnerConsoleView).resultsViewer.testsRootNode
        if (root.isInProgress) return@withContext false
        check(root.allTests.single { it.isLeaf }.name == "board::reads_again")
        true
      }) delay(100)
    }
    log("The test tree located the panic and reran only the failed case")
  }

  suspend fun firmware(emulator: String, image: Path, source: VirtualFile, line: Int) = withContext(Dispatchers.IO) {
    val board = ProcessBuilder(emulator, "-machine", "microbit", "-display", "none", "-serial", "none", "-monitor", "none",
                               "-S", "-kernel", image.toString(), "-gdb", "tcp:127.0.0.1:0", "-qmp", "stdio")
      .redirectError(ProcessBuilder.Redirect.INHERIT).start()
    try {
      val monitor = board.inputStream.bufferedReader()
      suspend fun query(command: String): JsonElement = withTimeout(15_000) {
        board.outputStream.write("{\"execute\":\"$command\"}\n".toByteArray())
        board.outputStream.flush()
        var result: JsonElement? = null
        while (result == null) {
          check(board.isAlive) { "QEMU exited during $command" }
          if (monitor.ready()) {
            val response = JsonParser.parseString(monitor.readLine()).asJsonObject
            check(!response.has("error")) { response }
            result = response["return"]
          }
          else delay(50)
        }
        result
      }
      suspend fun socket() = query("query-chardev").asJsonArray.single { it.asJsonObject["label"].asString == "gdb" }
        .asJsonObject["filename"].asString
      query("qmp_capabilities")
      val address = socket().removePrefix("disconnected:tcp:").substringBefore(',')
      check(address.startsWith("127.0.0.1:")) { address }
      val saved = cargo.save("Remote ARM", "firmware/Cargo.toml", "controller · bin · controller", "usb",
                             triple = "thumbv6m-none-eabi", remote = address)
      debug(source, saved, line, remote = true)
      check(socket().startsWith("disconnected:"))
      check(query("query-status").asJsonObject["running"].asBoolean)
      log("Detached from the simulated Cortex-M0 and kept the board running")
    }
    finally {
      board.destroyForcibly()
    }
  }

  private suspend fun checkBoard(session: XDebugSession, file: VirtualFile, line: Int) {
    suspend fun resume() {
      val previous = session.suspendContext
      withContext(Dispatchers.EDT) { session.resume() }
      withTimeout(20_000) {
        while (!session.isSuspended || session.suspendContext === previous || session.currentPosition == null) {
          check(!session.isStopped)
          delay(100)
        }
      }
    }
    for ((hit, expected) in listOf("7", "10").withIndex()) {
      if (hit > 0 || session.currentPosition?.line != line) resume()
      val pos = requireNotNull(session.currentPosition)
      check(pos.file == file && pos.line == line) { pos }
      val value = debugValue(requireNotNull(session.currentStackFrame?.evaluator), "counter", pos)
      log("ARM breakpoint at ${file.name}:${line + 1} with counter = $value")
      check(value.trim() == expected)
    }
    val handler = session.debugProcess.processHandler
    withContext(Dispatchers.EDT) { session.stop() }
    withTimeout(15_000) { while (!session.isStopped || !handler.isProcessTerminated) delay(100) }
  }

  private suspend fun debug(file: VirtualFile, saved: RunnerAndConfigurationSettings, line: Int, remote: Boolean = false) {
    val debugger = XDebuggerManager.getInstance(project)
    val type = XDebuggerUtil.getInstance().findBreakpointType(NativeBreakpoint::class.java)
    val breakpoint = writeAction { debugger.breakpointManager.addLineBreakpoint(type, file.url, line, null) }
    try {
      val output = cargo.execute(saved, debug = true)
      withTimeout(45_000) {
        while (debugger.currentSession?.isSuspended != true || debugger.currentSession?.currentPosition == null) delay(100)
      }
      val session = requireNotNull(debugger.currentSession)
      if (remote) return checkBoard(session, file, line)
      check("--no-run" in output && "--test smoke" in output)
      val position = requireNotNull(session.currentPosition)
      check(position.file == file && position.line == line)
      log("The exact test stopped at " + file.name + ":" + (line + 1))
      val text = StringBuffer()
      session.debugProcess.processHandler.addProcessListener(object : ProcessListener {
        override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
          text.append(event.text)
        }
      })
      writeAction { debugger.breakpointManager.removeBreakpoint(breakpoint) }
      withContext(Dispatchers.EDT) { session.resume() }
      val stopped = session.suspendContext
      withTimeout(30_000) {
        while (!session.isStopped) {
          if (session.isSuspended && session.suspendContext !== stopped) {
            log("Second stop " + session.currentPosition + " " + text)
            withContext(Dispatchers.EDT) { session.resume() }
          }
          delay(150)
        }
      }
      log("Test process output $text")
      check("2 filtered out" in text && "extra test" !in text)
    }
    finally {
      writeAction {
        if (breakpoint in debugger.breakpointManager.getBreakpoints(type)) debugger.breakpointManager.removeBreakpoint(breakpoint)
      }
    }
  }
}

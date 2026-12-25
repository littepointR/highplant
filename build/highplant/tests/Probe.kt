// This test is loaded only into a disposable project in a separate IDE process.
package io.highplant.tests

import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.ui.RunContentManager
import com.intellij.ide.DataManager
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataKey
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorOpenRequest
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectCloseListener
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.ui.popup.Balloon
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.WindowManager
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspClientManagerListener
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiManager
import com.intellij.refactoring.rename.RenameHandlerRegistry
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XValue
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import io.highplant.NativeBreakpoint
import io.highplant.NativeLanguage
import java.awt.Component
import java.awt.Container
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.ReferenceContext
import org.eclipse.lsp4j.ReferenceParams
import org.eclipse.lsp4j.RenameParams

class CloseProbe : ProjectCloseListener {
  override fun projectClosed(project: Project) {
    logger<CloseProbe>().info("Highplant test project closed")
  }
}

internal suspend fun debugValue(evaluator: XDebuggerEvaluator, expression: String, position: XSourcePosition): String {
  val evaluated = CompletableDeferred<String>()
  evaluator.evaluate(expression, object : XDebuggerEvaluator.XEvaluationCallback {
    override fun errorOccurred(errorMessage: String) {
      evaluated.completeExceptionally(IllegalStateException(errorMessage))
    }
    override fun evaluated(result: XValue) {
      val node = Proxy.newProxyInstance(XValueNode::class.java.classLoader, arrayOf(XValueNode::class.java)) { _, method, args ->
        if (method.name == "setPresentation") evaluated.complete(args!![2].toString())
        if (method.name == "isObsolete") false else null
      } as XValueNode
      result.computePresentation(node, XValuePlace.TREE)
    }
  }, position)
  return withTimeout(10_000) { evaluated.await() }
}

class Probe : ProjectActivity {
  private val output = Path.of(System.getProperty("highplant.test.output"))

  private fun log(text: String) {
    Files.writeString(output, text + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
  }

  override suspend fun execute(project: Project) {
    val root = Path.of(System.getProperty("highplant.test.project"))
    if (project.basePath?.let { Path.of(it) } != root) return
    try {
      withTimeout(450_000) { runProbe(project, root) }
      val app = ApplicationManager.getApplication()
      val closed = withContext(Dispatchers.EDT) {
        val pane = WindowManager.getInstance().getFrame(project)?.layeredPane
        val balloons = pane?.components.orEmpty().mapNotNull { (it as? JComponent)?.getClientProperty(Balloon.KEY) as? Balloon }
        balloons.forEach { it.hideImmediately() }
        balloons.size
      }
      log("Closed $closed balloons before shutdown")
      log("SUCCESS")
      app.invokeLater { app.exit(false, true, false) }
    }
    catch (error: Throwable) {
      log("FAILURE " + error.stackTraceToString())
      throw error
    }
  }

  private suspend fun checkEditor(project: Project, root: Path, file: VirtualFile, rust: Boolean) {
    val document = smartReadAction(project) {
      val sdk = ProjectRootManager.getInstance(project).projectSdk
      if (rust) check(sdk?.sdkType?.name == "Highplant Rust") { "Expected a Rust SDK. Got $sdk" }
      else check(sdk == null) { "A C/C++ project acquired a project SDK." }
      requireNotNull(FileDocumentManager.getInstance().getDocument(file))
    }
    val editors = FileEditorManager.getInstance(project)
    editors.openFile(file, FileEditorOpenRequest.withFocus(true))
    val offset = document.immutableCharSequence.indexOf("add(20")
    check(offset >= 0)
    withContext(Dispatchers.EDT) {
      val editor = requireNotNull(editors.selectedTextEditor)
      check(editor.document == document)
      editor.caretModel.moveToOffset(offset + 1)
      val data = SimpleDataContext.builder()
        .setParent(DataManager.getInstance().getDataContext(editor.contentComponent))
        .add(CommonDataKeys.PROJECT, project)
        .add(CommonDataKeys.EDITOR, editor)
        .add(CommonDataKeys.VIRTUAL_FILE, file)
        .add(CommonDataKeys.PSI_FILE, requireNotNull(PsiManager.getInstance(project).findFile(file)))
        .build()
      check(RenameHandlerRegistry.getInstance().hasAvailableHandler(data))
      val action = requireNotNull(ActionManager.getInstance().getAction("GotoDeclaration"))
      val event = AnActionEvent.createEvent(action, data, null, "HighplantTest", ActionUiKind.NONE, null)
      check(ActionUtil.performAction(action, event).isPerformed)
    }
    withTimeout(40_000) {
      while (true) {
        val name = withContext(Dispatchers.EDT) { editors.selectedTextEditor?.virtualFile?.name }
        if (name != null && name != file.name) {
          check(if (rust) name == "arithmetic.rs" else name.startsWith("add.")) { name }
          log("Opened declaration " + name)
          break
        }
        delay(100)
      }
    }
    editors.openFile(file, FileEditorOpenRequest.withFocus(true))
    suspend fun replace(before: String, after: String) {
      val expected = withContext(Dispatchers.EDT) {
        WriteCommandAction.runWriteCommandAction(project) {
          check(document.immutableCharSequence.startsWith(before, offset))
          document.replaceString(offset, offset + before.length, after)
        }
        PsiDocumentManager.getInstance(project).commitDocument(document)
        FileDocumentManager.getInstance().saveDocument(document)
        document.text
      }
      withContext(Dispatchers.IO) {
        val path = file.toNioPath()
        check(withTimeoutOrNull(5_000) {
          while (Files.readString(path).replace("\r\n", "\n") != expected) delay(100)
          true
        } == true) { "The saved file differs from the editor after the change to $after." }
      }
      log("Saved the call to $after")
    }
    suspend fun errors() = withContext(Dispatchers.EDT) {
      val markup = DocumentMarkupModel.forDocument(document, project, true)
      markup.allHighlighters.mapNotNull { mark ->
        val info = mark.errorStripeTooltip as? HighlightInfo ?: return@mapNotNull null
        if (offset + 1 !in mark.startOffset until mark.endOffset) return@mapNotNull null
        info.description.takeIf { info.severity == HighlightSeverity.ERROR }
      }
    }
    val events = ConcurrentLinkedQueue<String>()
    val lifetime = Disposer.newDisposable()
    try {
      LspClientManager.getInstance(project).addListener(object : LspClientManagerListener {
        override fun fileEdited(lspClient: LspClient, file: VirtualFile) {
          events.add("${Instant.now()} edited ${file.name}")
        }

        override fun diagnosticsReceived(lspClient: LspClient, file: VirtualFile) {
          events.add("${Instant.now()} diagnostics for ${file.name}")
        }
      }, lifetime)
      repeat(2) { index ->
        val wrong = "functionDoesNotExist$index"
        if (rust && index == 0) {
          val slowCall = "add /* slow check */"
          replace("add", slowCall)
          val marker = root.resolve("check-started")
          withContext(Dispatchers.IO) {
            withTimeout(45_000) { while (!Files.exists(marker)) delay(40) }
          }
          replace(slowCall, wrong)
          log("Saved a second edit during a Cargo check")
        }
        else {
          replace("add", wrong)
        }
        val reported = withTimeoutOrNull(60_000) {
          while (errors().none { wrong in it }) delay(200)
          true
        }
        if (reported != true) error("Expected an error for $wrong but saw " + errors())
        log("Reported an undefined function $wrong")
        replace(wrong, "add")
        val cleared = withTimeoutOrNull(40_000) {
          // A new analysis can briefly remove all the markers.
          var clean = 0
          while (clean < 5) {
            delay(200)
            clean = if (errors().isEmpty()) clean + 1 else 0
          }
          true
        }
        if (cleared != true) error("The editor still marks the restored call with " + errors())
        log("Cleared the diagnostic after correction")
      }
    }
    finally {
      Disposer.dispose(lifetime)
      for (event in events) log("LSP $event")
    }
  }

  private suspend fun runProbe(project: Project, root: Path) {
    log("Project: " + project.basePath)
    val rust = Files.exists(root.resolve("Cargo.toml"))
    val source = root.resolve(if (rust) "src/main.rs" else if (Files.exists(root.resolve("main.c"))) "main.c" else "main.cpp")
    val file = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(source))
    FileEditorManager.getInstance(project).openFile(file, FileEditorOpenRequest.withFocus(true))
    withContext(Dispatchers.EDT) {
      val type = XDebuggerUtil.getInstance().findBreakpointType(NativeBreakpoint::class.java)
      val line = Files.readAllLines(source).indexOfFirst { it.contains("Hello from") }
      check(type.canPutAt(file, line, project))
      WriteAction.run<RuntimeException> {
        XDebuggerManager.getInstance(project).breakpointManager.addLineBreakpoint(type, file.url, line, null)
      }
      log("Opened " + file.fileType.name + " with line breakpoint " + (line + 1))
    }

    val toolbar = if (source.fileName.toString() != "main.c") withTimeout(60_000) {
      val manager = RunManager.getInstance(project)
      while (manager.selectedConfiguration == null) delay(100)
      requireNotNull(manager.selectedConfiguration).also {
        check(it.type.id == "HighplantNative")
        log("Run configuration " + it.name)
      }
    } else null
    suspend fun invoke(id: String, selected: Component? = null, click: (suspend () -> Unit)? = null) {
      val existing = withContext(Dispatchers.EDT) {
        val manager = RunContentManager.getInstance(project)
        val existing = manager.allDescriptors.mapNotNull { it.processHandler }
        if (click != null) click()
        else if (selected == null && toolbar != null && (id == "Run" || id == "Debug")) {
          val executor = if (id == "Run") DefaultRunExecutor.getRunExecutorInstance() else DefaultDebugExecutor.getDebugExecutorInstance()
          ProgramRunnerUtil.executeConfiguration(toolbar, executor)
        }
        else {
          val action = requireNotNull(ActionManager.getInstance().getAction("Highplant.$id"))
          val context = if (selected != null) DataManager.getInstance().getDataContext(selected)
                        else SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project).add(CommonDataKeys.VIRTUAL_FILE, file).build()
          if (selected != null) {
            val selection = DataKey.create<StateFlow<*>>("highplant.native.targetSelection")
            val target = requireNotNull(selection.getData(context)?.value)
            val item = if (selected is JTree) (selected.lastSelectedPathComponent as DefaultMutableTreeNode).userObject
                       else (selected as JList<*>).selectedValue
            check(target == item)
            log("Target $target")
          }
          val place = if (selected != null && rust) "Highplant.CargoContext" else "HighplantTest"
          action.actionPerformed(AnActionEvent.createEvent(action, context, null, place, ActionUiKind.NONE, null))
        }
        log("Invoked $id")
        existing
      }
      val handle = withTimeout(30_000) {
        suspend fun handler() = withContext(Dispatchers.EDT) {
          RunContentManager.getInstance(project).allDescriptors.mapNotNull { it.processHandler }.firstOrNull { it !in existing }
        }
        var process = handler()
        while (process == null) {
          delay(50)
          process = handler()
        }
        process
      }
      handle.addProcessListener(object : ProcessListener {
        override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
          event.text?.trim()?.takeIf { it.isNotEmpty() }?.let { log("Console " + it.take(1024)) }
        }
      })
      withTimeout(80_000) {
        while (!handle.isProcessTerminated) delay(100)
      }
      log("$id exit " + handle.exitCode)
      check(handle.exitCode == 0)
    }

    suspend fun selectTarget(name: String, count: Int, kind: String? = null, targetFile: Path? = null) = withTimeout(45_000) {
      fun targetList(node: Component): Component? {
        if (node is JTree && rust) {
          val rootNode = node.model.root as? DefaultMutableTreeNode ?: return null
          val leaves = rootNode.depthFirstEnumeration().asSequence().filterIsInstance<DefaultMutableTreeNode>()
            .filter { it.userObject?.toString()?.startsWith("NativeTarget(") == true }.toList()
          if (leaves.size != count) return null
          val target = leaves.firstOrNull {
            val data = it.userObject.toString()
            "name=$name," in data && (kind == null || "kind=$kind," in data) && (targetFile == null || "source=$targetFile," in data)
          } ?: return null
          check(target.level >= 3 && "label=targets," in target.parent.toString())
          node.selectionPath = TreePath(target.path)
          return node
        }
        if (node is JList<*> && node.model.size == count) {
          val index = (0 until count).firstOrNull { i -> node.model.getElementAt(i).toString().contains("name=$name,") }
          if (index != null) {
            node.selectedIndex = index
            return node
          }
        }
        return (node as? Container)?.components?.firstNotNullOfOrNull { targetList(it) }
      }
      suspend fun list() = withContext(Dispatchers.EDT) {
        val view = ToolWindowManager.getInstance(project).getToolWindow(if (rust) "Cargo" else "CMake")
        view?.contentManager?.contents?.firstNotNullOfOrNull { targetList(it.component) }
      }
      var list = list()
      while (list == null) {
        delay(100)
        list = list()
      }
      list
    }
    val rustChecks = if (rust) RustChecks(project, file, ::log) else null
    if (rustChecks != null) {
      rustChecks.checkProject()
      selectTarget("hello", 1)
      log("Loaded the Cargo target without Reload")
      invoke("Build", click = rustChecks::clickBuild)
    }
    else invoke("Reload")
    invoke("Build", selectTarget("hello", 1))
    invoke("Run")
    invoke("Test")
    invoke("Check")
    val manager = LspClientManager.getInstance(project)
    val sourceLines = Files.readAllLines(source)
    val line = sourceLines.indexOfFirst { it.contains("= add(") }
    withTimeout(90_000) {
      while (true) {
        val client = manager.getClients(NativeLanguage::class.java).firstOrNull { it.state == LspServerState.Running }
        if (client != null) try {
          val document = client.getDocumentIdentifier(file)
          val pos = Position(line, sourceLines[line].indexOf("add") + 1)
          val definitions = client.sendRequest { it.textDocumentService.definition(DefinitionParams(document, pos)) }
          val files = definitions?.left.orEmpty().map { it.uri } + definitions?.right.orEmpty().map { it.targetUri }
          if (files.any { if (rust) it.endsWith("/arithmetic.rs") else "/calculator/add." in it }) {
            log("Definition " + files)
            val completion = client.sendRequest { it.textDocumentService.completion(CompletionParams(document, pos)) }
            val items = completion?.left ?: completion?.right?.items.orEmpty()
            log("Completion " + items.map { it.label }.take(15))
            if (items.any { it.label.trimStart().startsWith("add") }) {
              val references = client.sendRequest {
                it.textDocumentService.references(ReferenceParams(document, pos, ReferenceContext(true)))
              }
              val referenceFiles = references.orEmpty().map { it.uri }.toSet()
              if (referenceFiles.size > 1) {
                val edits = client.sendRequest { it.textDocumentService.rename(RenameParams(document, pos, "sumValues")) }
                val changes = edits?.changes.orEmpty() + edits?.documentChanges.orEmpty().mapNotNull { change ->
                  change.left?.let { edit -> edit.textDocument.uri to edit.edits.mapNotNull { it.left } }
                }
                val renameFiles = changes.filterValues { fileEdits -> fileEdits.any { it.newText == "sumValues" } }.keys
                if (renameFiles.size > 1) {
                  log("Reference files " + referenceFiles)
                  log("Rename files " + renameFiles)
                  break
                }
              }
            }
          }
        }
        catch (response: org.eclipse.lsp4j.jsonrpc.ResponseErrorException) {
          val transient = listOf("content modified", "non-added document", "server cancelled", "file not found")
          if (transient.none { response.message.orEmpty().contains(it, ignoreCase = true) }) throw response
        }
        delay(500)
      }
    }
    rustChecks?.checkEditor()
    rustChecks?.checkFeatures { invoke("Run") }
    rustChecks?.checkMacros()
    checkEditor(project, root, file, rust)
    invoke("Debug")
    val debugger = XDebuggerManager.getInstance(project)
    withTimeout(45_000) {
      while (debugger.currentSession?.isSuspended != true) delay(150)
    }
    val session = requireNotNull(debugger.currentSession)
    val debugText = StringBuffer()
    session.debugProcess.processHandler.addProcessListener(object : ProcessListener {
      override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
        debugText.append(event.text)
      }
    })
    val pos = requireNotNull(session.currentPosition)
    log("Stopped " + pos.file.name + ":" + (pos.line + 1))
    check(pos.file == file && pos.line == sourceLines.indexOfFirst { it.contains("Hello from") })
    val frame = requireNotNull(session.currentStackFrame)
    val locals = CompletableDeferred<List<String>>()
    val tree = Proxy.newProxyInstance(XCompositeNode::class.java.classLoader, arrayOf(XCompositeNode::class.java)) { _, method, args ->
      when (method.name) {
        "addChildren" -> {
          val children = args!![0] as XValueChildrenList
          locals.complete((0 until children.size()).map { children.getName(it) })
        }
        "setErrorMessage" -> locals.completeExceptionally(IllegalStateException(args!![0].toString()))
      }
      if (method.name == "isObsolete") false else null
    } as XCompositeNode
    frame.computeChildren(tree)
    val names = withTimeout(10_000) { locals.await() }
    log("Frame variables " + names)
    check("answer" in names)
    val evaluator = requireNotNull(frame.evaluator)
    val value = debugValue(evaluator, "answer", pos)
    log("Evaluated answer = $value")
    check(value.contains("42"))
    // LLDB can stop several times on the same Rust macro.
    for (step in 1..8) {
      val previous = session.suspendContext
      withContext(Dispatchers.EDT) {
        // Step while the variables view still has requests in flight.
        if (step == 1) repeat(4) { frame.computeChildren(tree) }
        session.stepOver(false)
      }
      withTimeout(25_000) {
        while (!session.isSuspended || session.suspendContext === previous) {
          check(!session.isStopped) { "Program exited while stepping" }
          delay(100)
        }
      }
      val current = requireNotNull(session.currentPosition)
      log("Step $step to " + current.file.name + ":" + (current.line + 1))
      if (current.line != pos.line) break
    }
    check(session.currentPosition?.line != pos.line)
    val obsolete = CompletableDeferred<Boolean>()
    evaluator.evaluate("answer", object : XDebuggerEvaluator.XEvaluationCallback {
      override fun errorOccurred(errorMessage: String) {
        obsolete.complete(true)
      }
      override fun evaluated(result: XValue) {
        obsolete.complete(false)
      }
    }, pos)
    check(obsolete.isCompleted && obsolete.await()) { "The old frame still accepts requests after a step." }
    log("Rejected a request for the old frame")
    withContext(Dispatchers.EDT) { session.resume() }
    withTimeout(10_000) { while (!session.isStopped) delay(100) }
    log("Debug output " + debugText.toString().trim())
    check(debugText.contains("Hello from highplant! 42"))
    check(!debugText.contains("Internal debugger error"))
    invoke("Format")
    if (source.fileName.toString() != "main.c") {
      if (rust) {
        Files.writeString(root.resolve("second.rs"),
                          """fn main() { std::fs::write("selected.txt", "second").unwrap(); }""")
        val manifest = root.resolve("Cargo.toml")
        Files.writeString(manifest, "\n[[bin]]\nname = \"second\"\npath = \"second.rs\"\n", StandardOpenOption.APPEND)
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(manifest)?.refresh(false, false)
        selectTarget("second", 2)
        log("Refreshed the targets after a manifest change")
      }
      else {
        Files.writeString(root.resolve("second.cpp"), """#include <fstream>
int main() { std::ofstream("selected.txt") << "second"; }
""")
        Files.writeString(root.resolve("CMakeLists.txt"), "\nadd_executable(second second.cpp)\n", StandardOpenOption.APPEND)
      }
      invoke("Reload")
      invoke("Build", selectTarget("hello", 2))
      invoke("Run", selectTarget("second", 2))
      check(Files.readString(root.resolve("selected.txt")) == "second")
      log("Ran the selected target in a project with two executables")
      rustChecks?.checkLinkedProject(::selectTarget) { id, item -> invoke(id, item) }
      rustChecks?.checkSettings()
    }
  }
}

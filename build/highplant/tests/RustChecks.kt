// This test runs only in a disposable IDE profile.
package io.highplant.tests

import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.codeInsight.intention.IntentionManager
import com.intellij.execution.RunManager
import com.intellij.ide.DataManager
import com.intellij.ide.FileIconProvider
import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.ide.util.PropertiesComponent
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.lang.LanguageStructureViewBuilder
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.ActionButton
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.application.readAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.impl.AbstractColorsScheme
import com.intellij.openapi.editor.colors.impl.EditorColorsSchemeImpl
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorOpenRequest
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.colors.ColorSettingsPage
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.popup.ListPopup
import com.intellij.openapi.ui.popup.ListPopupStep
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.WindowManager
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspServerNotificationsHandler
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import io.highplant.NativeLanguage
import java.awt.Color
import java.awt.Component
import java.awt.Window
import java.awt.event.MouseEvent
import java.awt.event.WindowEvent
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JTree
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.eclipse.lsp4j.ProgressParams
import org.eclipse.lsp4j.WorkDoneProgressBegin
import org.eclipse.lsp4j.WorkDoneProgressEnd
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.jdom.Element

internal class RustChecks(private val project: Project, private val file: VirtualFile, private val log: (String) -> Unit) {
  private val cargo = CargoChecks(project, log)

  suspend fun checkProject() {
    val board = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file.toNioPath().parent.resolve("board/mod.rs")))
    val toml = requireNotNull(file.parent.parent.findChild("Cargo.toml"))
    readAction {
      val icons = FileIconProvider.EP_NAME.extensionList.single { it.javaClass.name == "io.highplant.CargoFileIcons" }
      check(icons.getIcon(toml, 0, project)?.iconWidth == 16 && icons.getIcon(file, 0, project) == null)
      for (source in listOf(file, board)) {
        check(source.fileType.name == "Rust" && source.fileType.icon?.iconWidth == 16)
        val psi = requireNotNull(PsiManager.getInstance(project).findFile(source))
        check(psi.language.id == "Rust")
        val error = PsiTreeUtil.findChildOfType(psi, PsiErrorElement::class.java)
        check(error == null) { error.toString() }
      }
      val sample = """
        #![no_std]
        unsafe extern "C" { pub safe fn read_clock() -> u32; safe static ID: u32; }
        fn timer<'a, T>(safe: T) -> impl Copy + use<'a, T> { 1u32 }
        #[embassy_executor::main]
        async fn main(_spawner: Spawner) -> ! {
            let mut pwm = SimplePwm::new(Some(pin), None, Hertz(1_000), CountingMode::EdgeAlignedUp);
            let mut fan = pwm.ch1();
            fan.enable();
            loop {}
        }
      """.trimIndent()
      val example = PsiFileFactory.getInstance(project).createFileFromText("embedded.rs", file.fileType, sample)
      val errors = PsiTreeUtil.findChildrenOfType(example, PsiErrorElement::class.java)
      check(errors.isEmpty()) { errors }
    }
    log("Rust PSI and icons for main.rs, board/mod.rs and Cargo.toml")
    withTimeout(60_000) {
      while (readAction { ProjectRootManager.getInstance(project).projectSdk?.sdkType?.name } != "Highplant Rust") delay(150)
    }
    val sdk = readAction { requireNotNull(ProjectRootManager.getInstance(project).projectSdk) }
    check(sdk.versionString?.startsWith("rustc ") == true && Path.of(sdk.homePath!!).isAbsolute)
    log("Rust SDK " + sdk.versionString)
    withContext(Dispatchers.EDT) {
      val actions = ActionManager.getInstance()
      val toolbar = actions.getAction("Highplant.CargoToolbar") as DefaultActionGroup
      val ids = toolbar.childActionsOrStubs.mapNotNull { actions.getId(it) }
      check(ids == listOf("Highplant.RefreshCargo", "Highplant.Attach", "Highplant.Detach", "Highplant.CargoCommand",
                          "Highplant.Check", "Highplant.Format", "ExpandAll", "CollapseAll", "Highplant.Options")) { ids }
      log("Cargo toolbar $ids")
    }
  }

  suspend fun clickBuild() {
    withTimeout(60_000) {
      while (!withContext(Dispatchers.EDT) {
        val window = ToolWindowManager.getInstance(project).getToolWindow("Cargo")
        if (window?.isVisible != true) return@withContext false
        val build = ActionManager.getInstance().getAction("Highplant.Build")
        val button = Window.getWindows().asSequence().filter { it.isShowing }.flatMap { components(it) }.filterIsInstance<ActionButton>()
          .firstOrNull { it.action == build && it.isShowing && it.isEnabled && ActionToolbar.findToolbarBy(it)?.place != "Highplant.Targets" }
          ?: return@withContext false
        button.click()
        true
      }) delay(200)
    }
    log("Clicked the Build button on the main toolbar with Cargo visible")
  }

  private fun checkScheme() {
    val page = ColorSettingsPage.EP_NAME.extensionList.single { it.displayName == "Rust" }
    val keys = page.attributeDescriptors.associate { it.key.externalName to it.key }
    val type = keys.getValue("HIGHPLANT_RUST_TYPE")
    val enumeration = keys.getValue("HIGHPLANT_RUST_ENUM")
    val scheme = EditorColorsManager.getInstance().globalScheme
    val copy = scheme.clone() as AbstractColorsScheme
    copy.name = "Highplant test"
    val color = Color(0x2468AD)
    val original = scheme.getAttributes(type).foregroundColor
    val unchanged = scheme.getAttributes(enumeration).foregroundColor
    copy.setAttributes(type, copy.getAttributes(type).clone().apply { foregroundColor = color })
    val stored = Element("scheme")
    copy.writeExternal(stored)
    val reload = EditorColorsSchemeImpl(scheme)
    reload.readExternal(stored)
    check(reload.getAttributes(type).foregroundColor == color)
    check(reload.getAttributes(enumeration).foregroundColor == unchanged)
    check(scheme.getAttributes(type).foregroundColor == original)
    log("Saved and read a custom Rust color. The other colors did not change.")
  }

  private fun checkFields(editor: Editor) {
    val document = editor.document
    val psi = requireNotNull(PsiDocumentManager.getInstance(project).getPsiFile(document))
    val original = document.text
    val offset = original.indexOf("pin: pin")
    check(offset > 0)
    editor.caretModel.moveToOffset(offset + 1)
    fun apply(name: String) {
      val action = IntentionManager.getInstance().intentionActions.single { it.familyName == name }
      check(action.isAvailable(project, editor, psi))
      WriteCommandAction.runWriteCommandAction(project) { action.invoke(project, editor, psi) }
      PsiDocumentManager.getInstance(project).commitDocument(document)
    }
    apply("Use field init shorthand")
    check(document.text == original.replace("pin: pin", "pin"))
    apply("Expand field init shorthand")
    check(document.text == original)
    log("Converted the field in both directions")
  }

  private fun checkAnalysisRefresh() {
    val calls = mutableListOf<String>()
    val type = LspServerNotificationsHandler::class.java
    val recorder = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
      calls.add(method.name)
      CompletableFuture.completedFuture<Void>(null)
    } as LspServerNotificationsHandler
    val server = LspClientManager.getInstance(project).getClients(NativeLanguage::class.java)
      .single { it.state == LspServerState.Running && it.descriptor.isSupportedFile(file) }
    val client = server.descriptor.createLsp4jClient(recorder)
    fun progress(token: String, cancellable: Boolean, refresh: Boolean) {
      calls.clear()
      val begin = WorkDoneProgressBegin().apply {
        title = token
        this.cancellable = true
      }
      client.notifyProgress(ProgressParams(Either.forLeft(token), Either.forLeft(begin)))
      check(begin.cancellable == cancellable && calls == listOf("notifyProgress"))
      client.notifyProgress(ProgressParams(Either.forLeft(token), Either.forLeft(WorkDoneProgressEnd())))
      check(calls.count { it == "notifyProgress" } == 2)
      val updates = calls.filterNot { it == "notifyProgress" }
      if (refresh) check(updates.sorted() == listOf("refreshInlayHints", "refreshSemanticTokens")) { calls }
      else check(updates.isEmpty()) { calls }
    }
    progress("rustAnalyzer/cachePriming", cancellable = false, refresh = true)
    progress("rust-analyzer/flycheck/0", cancellable = false, refresh = false)
    progress("other", cancellable = true, refresh = false)
    log("Only the end of Rust indexing requested new hints and semantic colors")
  }

  suspend fun checkEditor() {
    val manager = FileEditorManager.getInstance(project)
    manager.openFile(file, FileEditorOpenRequest.withFocus(true))
    val editor = withContext(Dispatchers.EDT) { requireNotNull(manager.selectedTextEditor) }
    withTimeout(75_000) {
      while (true) {
        val ready = withContext(Dispatchers.EDT) {
          val document = editor.document
          val hints = editor.inlayModel.getInlineElementsInRange(0, document.textLength)
          val labels = hints.joinToString { it.renderer.toString() }
          val marks = DocumentMarkupModel.forDocument(document, project, true).allHighlighters
          val colors = marks.mapNotNull { it.textAttributesKey?.externalName }.toSet()
          val expected = listOf("TYPE", "ENUM", "VARIANT", "MUTABLE", "FUNCTION", "ATTRIBUTE")
          val local = marks.any { it.layer == HighlighterLayer.ADDITIONAL_SYNTAX && it.startOffset == document.text.indexOf("Clock;") &&
                                   it.textAttributesKey?.externalName == "HIGHPLANT_RUST_TYPE" }
          val pass = local && expected.all { "HIGHPLANT_RUST_$it" in colors } &&
                     "i32" in labels && "left:" in labels && "right:" in labels && "&mut" in labels &&
                     hints.any { it.offset == document.text.indexOf("fan.set_duty") && "&mut" in it.renderer.toString() }
          if (pass) log("Rendered Rust semantic colors and inline hints $labels")
          pass
        }
        if (ready) break
        delay(250)
      }
    }
    checkAnalysisRefresh()
    withContext(Dispatchers.EDT) {
      val psi = requireNotNull(PsiManager.getInstance(project).findFile(file))
      val builder = LanguageStructureViewBuilder.getInstance().getStructureViewBuilder(psi) as TreeBasedStructureViewBuilder
      val model = builder.createStructureViewModel(editor)
      try {
        val names = model.root.children.map { it.presentation.presentableText }
        check("board" in names && "main" in names && "ticks" in names) { names }
        log("Structure view $names")
      }
      finally {
        Disposer.dispose(model)
      }
      checkScheme()
      checkFields(editor)
    }
  }

  private fun clickMarker(editor: Editor, marker: GutterIconRenderer) {
    val action = requireNotNull(marker.clickAction)
    val data = SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project).build()
    val mouse = MouseEvent(editor.gutter as Component, MouseEvent.MOUSE_CLICKED, System.currentTimeMillis(), 0, 1, 1, 1, false)
    action.actionPerformed(AnActionEvent.createEvent(action, data, null, "HighplantTest", ActionUiKind.NONE, mouse))
  }

  private suspend fun clickManifestFeature(manifest: Path, title: String) {
    val toml = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(manifest))
    val manager = FileEditorManager.getInstance(project)
    manager.openFile(toml, FileEditorOpenRequest.withFocus(true))
    withTimeout(45_000) {
      while (!withContext(Dispatchers.EDT) {
        val editor = manager.selectedTextEditor ?: return@withContext false
        val marks = DocumentMarkupModel.forDocument(editor.document, project, true).allHighlighters + editor.markupModel.allHighlighters
        val marker = marks.mapNotNull { it.gutterIconRenderer }.firstOrNull { it.tooltipText?.startsWith(title) == true }
                     ?: return@withContext false
        clickMarker(editor, marker)
        log("Cargo.toml gutter: $title")
        true
      }) delay(150)
    }
  }

  private suspend fun waitForFeature(
    feature: String,
    enabled: Boolean,
    click: Boolean,
    inactive: String,
    active: String? = null,
    implied: String? = null,
  ) {
    val editor = withContext(Dispatchers.EDT) { requireNotNull(FileEditorManager.getInstance(project).selectedTextEditor) }
    withTimeout(90_000) {
      val wanted = when {
        implied != null -> "$feature is enabled by $implied"
        enabled -> "Disable $feature"
        else -> "Enable $feature"
      }
      val type = if (enabled) "&str" else "u32"
      while (true) {
        val done = withContext(Dispatchers.EDT) {
          val doc = editor.document
          val marks = DocumentMarkupModel.forDocument(doc, project, true).allHighlighters
          val renderers = (marks + editor.markupModel.allHighlighters).distinct().mapNotNull { it.gutterIconRenderer }
          val switches = renderers.filter { it.tooltipText?.startsWith(wanted) == true }
          if (switches.size < 2) return@withContext false
          if (feature == "no-battery" && active == null &&
              (switches.size < 4 || renderers.none { "no-battery, sensor" in it.tooltipText.orEmpty() })) {
            return@withContext false
          }
          val offset = doc.text.indexOf("let source") + "let source".length
          if (editor.inlayModel.getInlineElementsInRange(offset, offset).none { type in it.renderer.toString() }) return@withContext false
          val dimmed = marks.filter { it.textAttributesKey?.externalName == "HIGHPLANT_RUST_INACTIVE" }
          if (dimmed.none { it.layer > HighlighterLayer.WEAK_WARNING && it.layer < HighlighterLayer.WARNING &&
                            doc.text.indexOf(inactive) in it.startOffset until it.endOffset }) return@withContext false
          if (active != null && dimmed.any { doc.text.indexOf(active) in it.startOffset until it.endOffset }) return@withContext false
          log("Cargo feature $feature=$enabled, inferred $type, inactive $inactive")
          if (click) clickMarker(editor, switches.first())
          true
        }
        if (done) break
        delay(250)
      }
    }
  }

  suspend fun checkFeatures(run: suspend () -> Unit) {
    val root = Path.of(requireNotNull(project.basePath))
    val manifest = Files.readString(root.resolve("Cargo.toml"))
    suspend fun waitFor(enabled: Boolean, click: Boolean) {
      waitForFeature("no-battery", enabled, click, if (enabled) "pin: fan.pin" else "pin: 0")
    }
    val output = root.resolve("mode.txt")
    check(Files.readString(output) == "123 1000")
    waitFor(false, true)
    waitFor(true, false)
    Files.writeString(output, "waiting for cargo run")
    run()
    check(Files.readString(output) == "123 1000")
    clickManifestFeature(root.resolve("Cargo.toml"), "Disable no-battery")
    FileEditorManager.getInstance(project).openFile(file, FileEditorOpenRequest.withFocus(true))
    waitFor(false, false)
    check(Files.readString(root.resolve("Cargo.toml")) == manifest)
    log("Both gutters changed the analysis. Cargo kept its defaults and the manifest did not change.")
  }

  private suspend fun attach(manifest: Path, main: Path): VirtualFile {
    val fs = LocalFileSystem.getInstance()
    val toml = requireNotNull(fs.refreshAndFindFileByNioFile(manifest))
    val source = requireNotNull(fs.refreshAndFindFileByNioFile(main))
    withContext(Dispatchers.EDT) {
      val action = requireNotNull(ActionManager.getInstance().getAction("Highplant.Attach"))
      val context = SimpleDataContext.builder().add(CommonDataKeys.VIRTUAL_FILE, toml).add(CommonDataKeys.PROJECT, project).build()
      action.actionPerformed(AnActionEvent.createEvent(action, context, null, "HighplantTest", ActionUiKind.NONE, null))
    }
    return source
  }

  suspend fun checkLinkedProject(
    select: suspend (String, Int, String?, Path?) -> Component,
    invoke: suspend (String, Component?) -> Unit,
  ) {
    val base = Path.of(requireNotNull(project.basePath))
    val root = base.resolve("other tool")
    val main = root.resolve("src/main.rs")
    val library = root.resolve("src/lib.rs")
    val manifest = root.resolve("Cargo.toml")
    Files.createDirectories(main.parent)
    Files.writeString(manifest, """
      [package]
      name = "hello"
      version = "0.1.0"
      edition = "2021"
      [workspace]
      [features]
      external = []
    """.trimIndent())
    Files.writeString(library, """pub const VERSION: u32 = 2;""")
    Files.writeString(main, """
      #[cfg(feature = "external")]
      fn port() -> &'static str { "UART" }
      #[cfg(not(feature = "external"))]
      fn port() -> u32 { 123 }
      fn main() {
          let source = port();
          std::fs::write("selected.txt", source.to_string()).unwrap();
      }
    """.trimIndent())
    val clients = LspClientManager.getInstance(project)
    val original = clients.getClients(NativeLanguage::class.java).single { it.descriptor.isSupportedFile(file) }
    val source = attach(manifest, main)
    invoke("Build", select("hello", 4, "lib", library))
    val manager = FileEditorManager.getInstance(project)
    manager.openFile(source, FileEditorOpenRequest.withFocus(true))
    waitForFeature("external", false, true, "UART")
    waitForFeature("external", true, false, "123")
    val servers = clients.getClients(NativeLanguage::class.java).filter { it.state == LspServerState.Running }
    check(servers.size == 2)
    check(servers.any { it === original })
    log("Kept the first analysis server when attaching a second project")
    for (client in servers) check(client.descriptor.isSupportedFile(file) != client.descriptor.isSupportedFile(source))
    invoke("Run", select("hello", 4, "bin", main))
    check(Files.readString(root.resolve("selected.txt")) == "123")
    check(Files.readString(base.resolve("selected.txt")) == "second")
    val parent = cargo.save("Parent", "Cargo.toml", "hello · bin · hello")
    val other = cargo.save("Other", "other tool/Cargo.toml", "hello · bin · hello", "external", noDefaults = true)
    Files.writeString(base.resolve("mode.txt"), "waiting")
    cargo.execute(parent)
    check(Files.readString(base.resolve("mode.txt")) == "123 1000")
    waitForFeature("external", true, true, "123")
    waitForFeature("external", false, false, "UART")
    manager.openFile(file, FileEditorOpenRequest.withFocus(true))
    waitForFeature("no-battery", false, false, "pin: 0")
    val command = cargo.execute(other)
    check("--no-default-features" in command && "--features=external" in command)
    check(Files.readString(root.resolve("selected.txt")) == "UART")
    cargo.execute(parent)
    log("The two Cargo projects have separate analysis, features and outputs")
    Files.writeString(manifest, Files.readString(manifest).replace("name = \"hello\"", "name = \"renamed\""))
    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(manifest)?.refresh(false, false)
    val tree = select("renamed", 4, "bin", main)
    cargo.checkRejected(other, "Cannot select a unique target")
    ApplicationManager.getApplication().invokeLater {
      val action = requireNotNull(ActionManager.getInstance().getAction("Highplant.Detach"))
      val context = DataManager.getInstance().getDataContext(tree)
      action.actionPerformed(AnActionEvent.createEvent(action, context, null, "HighplantTest", ActionUiKind.NONE, null))
    }
    withTimeout(15_000) {
      while (true) {
        val confirmed = withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
          val dialog = Window.getWindows().filterIsInstance<JDialog>()
            .firstOrNull { it.isShowing && it.title == "Detach Cargo Project" } ?: return@withContext false
          requireNotNull(dialog.rootPane.defaultButton).doClick()
          true
        }
        if (confirmed) break
        delay(150)
      }
    }
    select("hello", 2, "bin", file.toNioPath())
    cargo.checkRejected(other, "not attached")
    check(Files.isRegularFile(manifest) && Files.isRegularFile(main))
    log("Detached the second Cargo project and kept its files")
    val arm = System.getenv("HIGHPLANT_TEST_ARM") == "1"
    if (arm) checkFirmware(base.resolve("firmware")) { main ->
      invoke("Build", main?.let { select("controller", 3, "bin", it) })
    }
    checkForwardedFeature(base.resolve("forwarded"), if (arm) 5 else 4, select)
    checkLaunch(base.resolve("gated"), if (arm) 7 else 6, select, invoke)
  }

  private suspend fun checkLaunch(
    root: Path,
    count: Int,
    select: suspend (String, Int, String?, Path?) -> Component,
    invoke: suspend (String, Component?) -> Unit,
  ) {
    val manifest = root.resolve("Cargo.toml")
    val source = root.resolve("src/bin/lamp-test.rs")
    val integration = root.resolve("tests/smoke.rs")
    Files.createDirectories(source.parent)
    Files.createDirectories(integration.parent)
    val contents = """
      [package]
      name = "controller"
      version = "0.1.0"
      edition = "2021"
      [features]
      default = ["battery"]
      battery = []
      board = []
      full = ["board"]
      usb = []
      [[bin]]
      name = "lamp-test"
      path = "src/bin/lamp-test.rs"
      required-features = ["board"]
      [profile.fast]
      inherits = "dev"
    """.trimIndent()
    Files.writeString(manifest, contents)
    Files.writeString(source, """
      fn main() {
          let arg = std::env::args().nth(1).unwrap_or_default();
          let out = format!("{} {} {}", cfg!(feature = "battery"), cfg!(feature = "usb"), arg);
          std::fs::write("result.txt", out).unwrap();
      }
    """.trimIndent())
    Files.writeString(integration, """
      mod board {
          #[test]
          fn reads() {
              let value = std::hint::black_box(2);
              assert_eq!(value + 2, 4);
          }
          #[test]
          fn reads_again() { panic!("extra test"); }
          #[test]
          #[ignore]
          fn skipped() {}
      }
    """.trimIndent())
    val main = attach(manifest, source)
    val tree = select("lamp-test", count, "bin", source)
    invoke("Run", tree)
    val result = root.resolve("result.txt")
    check(Files.readString(result) == "true false ")
    val checks = LaunchChecks(project, cargo, log)
    Files.writeString(result, "waiting")
    checks.tree(tree as JTree, main, result)
    val path = "gated/Cargo.toml"
    val target = "controller · bin · lamp-test"
    val launch = LaunchFields("fast", "--offline --jobs 1", "\"two words\"")
    val config = cargo.save("Lamp", path, target, "usb", noDefaults = true, launch = launch)
    val output = cargo.execute(config)
    check("--features=usb,board" in output && "--profile=fast" in output && "--offline --jobs 1" in output)
    check(Files.readString(result) == "false true two words")
    val strict = LaunchFields("release", addRequired = false)
    cargo.checkRejected(cargo.save("Missing features", path, target, launch = strict), "requires board")
    val release = cargo.execute(cargo.save("Full", path, target, "full", launch = strict))
    check("--release" in release && "--features=full" in release && "--features=full,board" !in release)
    val all = cargo.execute(cargo.save("All", path, target, launch = LaunchFields(cargo = "--all-features", addRequired = false)))
    check("--all-features" in all && "--features=" !in all)
    val test = cargo.save("Reads", path, "controller · test · smoke", launch = LaunchFields(tests = true, testName = "board::reads"))
    val results = cargo.execute(test)
    check("board::reads ... ok" in results && "2 filtered out" in results)
    val tests = select("smoke", count, "test", integration) as JTree
    checks.tests(main, integration, tests)
    checks.reload(tree, manifest, config)
    check(Files.readString(manifest) == contents)
    log("Ran the gated binary, custom profile and one exact integration test. Cargo.toml stayed unchanged.")
  }

  private suspend fun checkForwardedFeature(
    root: Path,
    count: Int,
    select: suspend (String, Int, String?, Path?) -> Component,
  ) {
    val manifest = root.resolve("Cargo.toml")
    val gauge = root.resolve("gauge/src/lib.rs")
    Files.createDirectories(root.resolve("src"))
    Files.createDirectories(gauge.parent)
    Files.writeString(manifest, """
      [package]
      name = "firmware"
      version = "0.1.0"
      edition = "2021"
      [workspace]
      members = ["gauge"]
      [dependencies]
      gauge = { path = "gauge" }
      [features]
      default = ["board-usb"]
      board-usb = ["gauge/no-battery"]
    """.trimIndent())
    Files.writeString(root.resolve("src/main.rs"), """
      fn main() {
          let mode = gauge::mode().to_string();
          println!("{mode}");
          std::fs::write("mode.txt", mode).unwrap();
      }
    """.trimIndent())
    Files.writeString(root.resolve("gauge/Cargo.toml"), """
      [package]
      name = "gauge"
      version = "0.1.0"
      edition = "2021"
      [features]
      no-battery = []
    """.trimIndent())
    Files.writeString(gauge, """
      #[cfg(feature = "no-battery")]
      pub fn mode() -> &'static str { "USB_MODE" }
      #[cfg(not(feature = "no-battery"))]
      pub fn mode() -> u32 { 17 }
      pub fn detect() {
          let source = mode();
          println!("{source}");
      }
    """.trimIndent())
    val library = attach(manifest, gauge)
    select("gauge", count, "lib", gauge)
    val manager = FileEditorManager.getInstance(project)
    manager.openFile(library, FileEditorOpenRequest.withFocus(true))
    waitForFeature("no-battery", true, false, "17", "USB_MODE", "firmware/default")
    clickManifestFeature(manifest, "Disable default")
    manager.openFile(library, FileEditorOpenRequest.withFocus(true))
    waitForFeature("no-battery", false, false, "USB_MODE", "17")
    val firmware = cargo.save("Forwarded", "forwarded/Cargo.toml", "firmware · bin · firmware")
    check("USB_MODE" in cargo.execute(firmware))
    val result = root.resolve("mode.txt")
    for (args in listOf("run -p firmware", "run --package=firmware", "cargo --offline run -pfirmware")) {
      Files.writeString(result, "waiting")
      cargo.command(library, args)
      check(Files.readString(result) == "USB_MODE")
    }
    cargo.command(library, "run --package firmware --no-default-features")
    check(Files.readString(result) == "17")
    log("The dependency feature followed its parent. Only the inactive function was dim.")
    manager.openFile(file, FileEditorOpenRequest.withFocus(true))
  }

  private suspend fun checkFirmware(root: Path, build: suspend (Path?) -> Unit) {
    val main = root.resolve("src/main.rs")
    val manifest = root.resolve("Cargo.toml")
    Files.createDirectories(main.parent)
    Files.createDirectories(root.resolve(".cargo"))
    Files.writeString(root.resolve(".cargo/config.toml"), """
      [build]
      target = "thumbv6m-none-eabi"
      rustflags = ["-C", "link-arg=-Tlayout.x"]
    """.trimIndent())
    Files.writeString(root.resolve("layout.x"), """
      ENTRY(Reset)
      MEMORY {
        FLASH : ORIGIN = 0, LENGTH = 256K
        RAM : ORIGIN = 0x20000000, LENGTH = 16K
      }
      SECTIONS {
        .vectors 0 : { LONG(0x20004000); LONG(Reset); } > FLASH
        .text : { *(.text .text.*); *(.rodata .rodata.*); } > FLASH
        .data : { *(.data .data.*); } > RAM
        .bss (NOLOAD) : { *(.bss .bss.*); } > RAM
        /DISCARD/ : { *(.ARM.exidx .ARM.exidx.*); }
      }
    """.trimIndent())
    Files.writeString(manifest, """
      [package]
      name = "controller"
      version = "0.1.0"
      edition = "2021"
      [workspace]
      [features]
      usb = []
    """.trimIndent())
    Files.writeString(main, """
      #![no_std]
      #![no_main]
      #[cfg(not(target_arch = "arm"))]
      compile_error!("Expected ARM");
      #[cfg(target_arch = "arm")]
      pub const ARM_ONLY: usize = 1;
      #[cfg(not(target_arch = "arm"))]
      pub const HOST_ONLY: usize = 2;
      #[cfg(all(target_arch = "arm", feature = "usb"))]
      fn mode() -> &'static str { "USB_MODE" }
      #[cfg(all(target_arch = "arm", not(feature = "usb")))]
      fn mode() -> u32 { core::hint::black_box("BAT_MODE"); 123 }
      #[panic_handler]
      fn panic(_: &core::panic::PanicInfo) -> ! { loop {} }
      #[no_mangle]
      pub extern "C" fn Reset() -> ! {
          let source = mode();
          core::hint::black_box(source);
          let mut counter: u32 = 7;
          loop {
              let sample = core::hint::black_box(counter);
              counter = sample.wrapping_add(3);
          }
      }
    """.trimIndent())
    val source = attach(manifest, main)
    val manager = FileEditorManager.getInstance(project)
    manager.openFile(source, FileEditorOpenRequest.withFocus(true))
    val image = root.resolve("target/thumbv6m-none-eabi/debug/controller")
    for (usb in listOf(false, true)) {
      val inactive = if (usb) "BAT_MODE" else "USB_MODE"
      waitForFeature("usb", usb, false, inactive)
      build(main)
      val binary = Files.readAllBytes(image)
      check(binary[18].toInt() == 40 && binary[19].toInt() == 0)
      val text = binary.toString(Charsets.ISO_8859_1)
      check("BAT_MODE" in text && "USB_MODE" !in text)
      withContext(Dispatchers.EDT) {
        val doc = requireNotNull(manager.selectedTextEditor).document
        val errors = DocumentMarkupModel.forDocument(doc, project, true).allHighlighters
          .mapNotNull { it.errorStripeTooltip as? HighlightInfo }.filter { it.severity == HighlightSeverity.ERROR }
        check(errors.isEmpty()) { errors.map { it.description } }
      }
      log("Built ARM firmware with BAT_MODE and no editor errors while the editor had usb=$usb")
      if (!usb) waitForFeature("usb", false, true, inactive)
    }
    switchArchitecture(host = true)
    build(main)
    check(Files.readAllBytes(image)[18].toInt() == 40)
    switchArchitecture(host = false)
    manager.openFile(file, FileEditorOpenRequest.withFocus(true))
    val config = cargo.save("ARM", "firmware/Cargo.toml", "controller · bin · controller", "usb")
    cargo.execute(config, debug = true, expected = 1)
    val runs = RunManager.getInstance(project)
    val previous = runs.selectedConfiguration
    withContext(Dispatchers.EDT) { runs.selectedConfiguration = config }
    try {
      build(null)
      val binary = Files.readAllBytes(image)
      val text = binary.toString(Charsets.ISO_8859_1)
      check("USB_MODE" in text && "BAT_MODE" !in text)
      log("The main build action used the saved ARM configuration and its explicit feature")
      System.getenv("HIGHPLANT_TEST_QEMU")?.let { emulator ->
        val line = Files.readAllLines(main).indexOfFirst { "counter = sample" in it }
        LaunchChecks(project, cargo, log).firmware(emulator, image, source, line)
      }
    }
    finally {
      withContext(Dispatchers.EDT) { runs.selectedConfiguration = previous }
    }
  }

  private suspend fun switchArchitecture(host: Boolean) {
    fun widget(): StatusBarWidget.MultipleTextValuesPresentation {
      val bar = requireNotNull(WindowManager.getInstance().getStatusBar(project))
      return requireNotNull(bar.getWidget("Highplant.RustTarget")).getPresentation() as StatusBarWidget.MultipleTextValuesPresentation
    }
    val target = withContext(Dispatchers.EDT) {
      val present = widget()
      val popup = present.getPopup() as ListPopup
      try {
        @Suppress("UNCHECKED_CAST")
        val step = popup.listStep as ListPopupStep<String>
        check("controller" in step.title.orEmpty())
        val target = if (host) step.values.single { "(host)" in step.getTextFor(it) } else ""
        step.onChosen(target, true)
        requireNotNull(step.finalRunnable).run()
        target.ifBlank { "thumbv6m-none-eabi" }
      }
      finally {
        popup.cancel()
      }
    }
    withTimeout(75_000) {
      while (!withContext(Dispatchers.EDT) {
        if (target !in widget().getSelectedValue().orEmpty()) return@withContext false
        val editor = FileEditorManager.getInstance(project).selectedTextEditor ?: return@withContext false
        val doc = editor.document
        val marks = DocumentMarkupModel.forDocument(doc, project, true).allHighlighters
        val platform = marks.any { it.gutterIconRenderer?.tooltipText == "Switch Rust Analysis Target" }
        val inactive = marks.filter { it.textAttributesKey?.externalName == "HIGHPLANT_RUST_INACTIVE" }
        fun dimmed(name: String) = inactive.any { doc.text.indexOf(name) in it.startOffset until it.endOffset }
        platform && dimmed("ARM_ONLY") == host && dimmed("HOST_ONLY") != host
      }) delay(250)
    }
    log("Switched editor to $target. Target conditions followed the status bar.")
  }

  suspend fun checkMacros() {
    val manager = FileEditorManager.getInstance(project)
    val editor = withContext(Dispatchers.EDT) { requireNotNull(manager.selectedTextEditor) }
    val cases = listOf("ticks!(1)" to "1 * 1000", "board_entry]" to "#[inline]", "HasTimer)]" to "impl Clock")
    for ((call, expansion) in cases) {
      withContext(Dispatchers.EDT) {
        val index = editor.document.text.indexOf(call)
        check(index > 0)
        editor.caretModel.moveToOffset(index + 1)
        val action = requireNotNull(ActionManager.getInstance().getAction("Highplant.ExpandMacro"))
        val context = SimpleDataContext.builder().add(CommonDataKeys.EDITOR, editor).add(CommonDataKeys.VIRTUAL_FILE, file)
          .add(CommonDataKeys.PROJECT, project).build()
        val event = AnActionEvent.createEvent(action, context, null, "HighplantTest", ActionUiKind.NONE, null)
        check(ActionUtil.performAction(action, event).isPerformed)
      }
      withTimeout(25_000) {
        while (true) {
          val closed = withContext(Dispatchers.EDT) {
            val preview = EditorFactory.getInstance().allEditors.firstOrNull {
              it.project == project && it.isViewer && it.contentComponent.isShowing && expansion in it.document.text
            } ?: return@withContext false
            val dialog = javax.swing.SwingUtilities.getWindowAncestor(preview.contentComponent) as? JDialog ?: return@withContext false
            log("Read-only macro expansion $call contains $expansion")
            dialog.dispatchEvent(WindowEvent(dialog, WindowEvent.WINDOW_CLOSING))
            true
          }
          if (closed) break
          delay(150)
        }
      }
    }
  }

  suspend fun checkSettings() {
    withContext(Dispatchers.EDT) {
      val entry = Configurable.PROJECT_CONFIGURABLE.getExtensions(project).single { it.id == "highplant.rust.toolchain" }
      val config = requireNotNull(entry.createConfigurable())
      try {
        val panel = requireNotNull(config.createComponent())
        config.reset()
        val controls = components(panel).toList()
        val options = controls.filterIsInstance<JCheckBox>()
        val parameter = options.single { it.text == "Parameter names" }
        val edition = controls.single { it.name == "rustEdition" } as JComboBox<*>
        check(edition.selectedItem == "2021")
        edition.selectedItem = "2024"
        check(parameter.isSelected)
        parameter.isSelected = false
        val selector = controls.filterIsInstance<JComboBox<*>>().first()
        selector.selectedIndex = selector.itemCount - 1
        val location = controls.filterIsInstance<TextFieldWithBrowseButton>().single()
        location.text = "relative"
        try {
          config.apply()
          error("Accepted a relative Rust toolchain path")
        }
        catch (_: ConfigurationException) {
          log("Rejected an invalid Rust SDK path")
        }
        val home = requireNotNull(ProjectRootManager.getInstance(project).projectSdk?.homePath)
        location.text = home
        config.apply()
        config.reset()
        val prefs = PropertiesComponent.getInstance(project)
        check(edition.selectedItem == "2024" && prefs.getValue("highplant.rust.edition") == "2024")
        check(Path.of(prefs.getValue("highplant.tools")!!) == Path.of(home).resolve("bin"))
        check(!parameter.isSelected && options.count { it.isSelected } == 3)
        log("Saved the Rust toolchain and independent inlay hint options")
      }
      finally {
        config.disposeUIResources()
      }
    }
  }
}

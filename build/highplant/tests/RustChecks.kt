// This test runs only in a disposable IDE profile.
package io.highplant.tests

import com.intellij.codeInsight.intention.IntentionManager
import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.ide.util.PropertiesComponent
import com.intellij.lang.LanguageStructureViewBuilder
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.impl.ActionButton
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.impl.AbstractColorsScheme
import com.intellij.openapi.editor.colors.impl.EditorColorsSchemeImpl
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorOpenRequest
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.colors.ColorSettingsPage
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Window
import java.nio.file.Path
import javax.swing.JCheckBox
import javax.swing.JComboBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jdom.Element

internal class RustChecks(private val project: Project, private val file: VirtualFile, private val log: (String) -> Unit) {
  private fun components(node: Component): Sequence<Component> = sequence {
    yield(node)
    if (node is Container) for (child in node.components) yieldAll(components(child))
  }

  suspend fun checkProject(): ActionButton {
    val board = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file.toNioPath().parent.resolve("board/mod.rs")))
    readAction {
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
    log("Rust PSI and icons for main.rs and board/mod.rs")
    withTimeout(60_000) {
      while (readAction { ProjectRootManager.getInstance(project).projectSdk?.sdkType?.name } != "Highplant Rust") delay(150)
    }
    val sdk = readAction { requireNotNull(ProjectRootManager.getInstance(project).projectSdk) }
    check(sdk.versionString?.startsWith("rustc ") == true && Path.of(sdk.homePath!!).isAbsolute)
    log("Rust SDK " + sdk.versionString)
    suspend fun button() = withContext(Dispatchers.EDT) {
      val window = ToolWindowManager.getInstance(project).getToolWindow("Cargo")
      if (window?.isVisible != true) return@withContext null
      val build = ActionManager.getInstance().getAction("Highplant.Build")
      Window.getWindows().asSequence().filter { it.isShowing }.flatMap { components(it) }.filterIsInstance<ActionButton>()
        .firstOrNull { it.action == build && it.isShowing && it.isEnabled && ActionToolbar.findToolbarBy(it)?.place != "Highplant.Targets" }
    }
    return withTimeout(60_000) {
      var toolbar = button()
      while (toolbar == null) {
        delay(200)
        toolbar = button()
      }
      log("Cargo is visible. Click the Build button on the main toolbar.")
      toolbar
    }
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
          val pass = expected.all { "HIGHPLANT_RUST_$it" in colors } &&
                     "i32" in labels && "left:" in labels && "right:" in labels && "&mut" in labels &&
                     hints.any { it.offset == document.text.indexOf("fan.set_duty") && "&mut" in it.renderer.toString() }
          if (pass) log("Rendered Rust semantic colors and inline hints $labels")
          pass
        }
        if (ready) break
        delay(250)
      }
    }
    withContext(Dispatchers.EDT) {
      val psi = requireNotNull(PsiManager.getInstance(project).findFile(file))
      val builder = LanguageStructureViewBuilder.getInstance().getStructureViewBuilder(psi) as TreeBasedStructureViewBuilder
      val model = builder.createStructureViewModel(editor)
      try {
        val names = model.root.children.map { it.presentation.presentableText }
        check("board" in names && "main" in names) { names }
        log("Structure view $names")
      }
      finally {
        Disposer.dispose(model)
      }
      checkScheme()
      checkFields(editor)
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

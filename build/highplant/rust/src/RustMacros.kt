// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant.rust

import com.intellij.codeInsight.hint.HintManager
import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.lang.ASTNode
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.util.ui.JBUI
import io.highplant.MacroExpansion
import io.highplant.NativeLanguage
import io.highplant.NativeTasks
import io.highplant.RustAnalyzer
import io.highplant.Text
import io.highplant.rust.RsElementTypes.*
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentPositionParams

private fun macroPath(element: PsiElement): ASTNode? {
  for (node in generateSequence(element.node) { it.treeParent }) {
    if (node.elementType == MACRO_CALL) return node.findChildByType(PATH)
    if (node.elementType != OUTER_ATTR) continue
    val meta = node.findChildByType(META_ITEM) ?: return null
    val path = meta.findChildByType(PATH) ?: return null
    return when (path.text) {
      "cfg", "cfg_attr", "allow", "deny", "warn", "forbid", "doc", "test", "inline", "repr", "path" -> null
      "derive" -> {
        val args = meta.findChildByType(META_ITEM_ARGS) ?: return null
        val names = args.getChildren(null).mapNotNull { it.findChildByType(PATH) }
        names.firstOrNull { it.textRange.containsOffset(element.textOffset) } ?: names.firstOrNull()
      }
      else -> path
    }
  }
  return null
}

internal class RustExpandMacro : PsiElementBaseIntentionAction(), DumbAware {
  override fun getText() = Text.msg("action.Highplant.ExpandMacro.text")
  override fun getFamilyName() = text
  override fun startInWriteAction() = false

  override fun isAvailable(project: Project, editor: Editor?, element: PsiElement) =
    editor != null && element.containingFile?.virtualFile?.isInLocalFileSystem == true && macroPath(element) != null

  override fun invoke(project: Project, editor: Editor?, element: PsiElement) {
    if (editor != null) expand(project, editor)
  }
}

internal class ExpandRustMacroAction : DumbAwareAction() {
  override fun getActionUpdateThread() = ActionUpdateThread.BGT

  override fun update(e: AnActionEvent) {
    val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
    e.presentation.isEnabledAndVisible = e.project != null && file?.fileType === RustFileType && file.isInLocalFileSystem &&
                                          e.getData(CommonDataKeys.EDITOR) != null
  }

  override fun actionPerformed(e: AnActionEvent) {
    expand(e.project ?: return, e.getData(CommonDataKeys.EDITOR) ?: return)
  }
}

private fun expand(project: Project, editor: Editor) {
  fun errorHint(message: String) = HintManager.getInstance().showErrorHint(editor, message)
  if (!TrustedProjects.isProjectTrusted(project)) return errorHint(Text.msg("workspace.trust"))
  val document = editor.document
  val stamp = document.modificationStamp
  val psi = PsiDocumentManager.getInstance(project).getPsiFile(document) ?: return
  val file = psi.virtualFile?.takeIf { it.isInLocalFileSystem && it.fileType === RustFileType } ?: return
  val offset = editor.caretModel.offset
  val path = psi.findElementAt(offset)?.let(::macroPath) ?: if (offset > 0) psi.findElementAt(offset - 1)?.let(::macroPath) else null
  if (path == null) return errorHint(Text.msg("rust.macro.caret"))
  val start = path.lastChildNode?.startOffset ?: path.startOffset
  val line = document.getLineNumber(start)
  val pos = Position(line, start - document.getLineStartOffset(line))
  val client = LspClientManager.getInstance(project).getClients(NativeLanguage::class.java)
    .firstOrNull { it.state == LspServerState.Running && it.descriptor.isSupportedFile(file) }
    ?: return errorHint(Text.msg("rust.macro.unavailable"))
  val params = TextDocumentPositionParams(client.getDocumentIdentifier(file), pos)
  project.service<NativeTasks>().scope.launch {
    val result = try {
      withTimeoutOrNull(20_000) {
        client.sendRequest { (it as RustAnalyzer).expandMacro(params) }
      }
    }
    catch (e: CancellationException) {
      throw e
    }
    catch (e: Exception) {
      logger<ExpandRustMacroAction>().warn("Cannot expand the Rust macro", e)
      null
    }
    withContext(Dispatchers.EDT) {
      if (project.isDisposed || editor.isDisposed || document.modificationStamp != stamp) return@withContext
      if (result == null) errorHint(Text.msg("rust.macro.failed"))
      else MacroPreview(project, result).show()
    }
  }
}

private class MacroPreview(project: Project, result: MacroExpansion) :
  DialogWrapper(project, true, IdeModalityType.MODELESS) {
  private val code = StringUtil.convertLineSeparators(result.expansion)
  private val factory = EditorFactory.getInstance()
  private val viewer = factory.createViewer(factory.createDocument(code), project) as EditorEx

  init {
    Disposer.register(disposable) { factory.releaseEditor(viewer) }
    viewer.highlighter = EditorHighlighterFactory.getInstance().createEditorHighlighter(project, RustFileType)
    viewer.settings.isLineNumbersShown = true
    viewer.settings.isFoldingOutlineShown = false
    viewer.component.preferredSize = JBUI.size(740, 420)
    title = Text.msg("rust.macro.title", result.name)
    setCancelButtonText(Text.msg("rust.macro.close"))
    init()
  }

  override fun createCenterPanel(): JComponent = viewer.component
  override fun getPreferredFocusedComponent(): JComponent = viewer.contentComponent
  override fun getDimensionServiceKey() = "highplant.rust.macro"

  override fun createActions(): Array<Action> = arrayOf(object : AbstractAction(Text.msg("rust.macro.copy")) {
    override fun actionPerformed(e: ActionEvent) {
      CopyPasteManager.getInstance().setContents(StringSelection(code))
    }
  }, cancelAction)
}

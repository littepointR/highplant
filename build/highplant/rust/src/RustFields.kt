// Adapted from IntelliJ Rust. See licenses/IntelliJ-Rust.txt for the MIT license.
package io.highplant.rust

import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction
import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.lang.ASTNode
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.TokenType
import com.intellij.psi.util.PsiTreeUtil
import io.highplant.Text
import io.highplant.rust.RsElementTypes.*

internal class RustLiteralField(node: ASTNode) : ASTWrapperPsiElement(node)

internal class RustUseShorthand : RustFieldAction(false)
internal class RustExpandShorthand : RustFieldAction(true)

internal abstract class RustFieldAction(private val expand: Boolean) : PsiElementBaseIntentionAction(), DumbAware {
  override fun getText() = Text.msg(if (expand) "rust.field.expand" else "rust.field.shorten")
  override fun getFamilyName() = text

  private fun fieldAt(element: PsiElement): PsiElement? {
    val field = PsiTreeUtil.getParentOfType(element, RustLiteralField::class.java, false) ?: return null
    val parts = field.node.getChildren(null).filter { it.elementType != TokenType.WHITE_SPACE }
    if (parts.firstOrNull()?.elementType != IDENTIFIER) return null
    if (expand) return field.takeIf { parts.size == 1 }
    return field.takeIf {
      parts.size == 3 && parts[1].elementType == COLON && parts[2].elementType == PATH_EXPR && parts[0].text == parts[2].text
    }
  }

  override fun isAvailable(project: Project, editor: Editor?, element: PsiElement) = fieldAt(element) != null

  override fun invoke(project: Project, editor: Editor?, element: PsiElement) {
    val field = fieldAt(element) ?: return
    val identifier = field.node.findChildByType(IDENTIFIER) ?: return
    val document = editor?.document ?: return
    val offset = identifier.textRange.endOffset
    if (expand) document.insertString(offset, ": " + identifier.text)
    else document.deleteString(offset, field.textRange.endOffset)
  }
}

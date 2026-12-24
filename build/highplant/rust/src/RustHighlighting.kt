// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant.rust

import com.intellij.lang.ASTNode
import com.intellij.lang.BracePair
import com.intellij.lang.Commenter
import com.intellij.lang.PairedBraceMatcher
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.lexer.FlexAdapter
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors as Colors
import com.intellij.openapi.editor.HighlighterColors
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.fileTypes.SyntaxHighlighterBase
import com.intellij.openapi.fileTypes.SyntaxHighlighterFactory
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import io.highplant.RustColor
import io.highplant.rust.RsElementTypes.*

internal class RustCommenter : Commenter {
  override fun getLineCommentPrefix() = "//"
  override fun getBlockCommentPrefix() = "/*"
  override fun getBlockCommentSuffix() = "*/"
  override fun getCommentedBlockCommentPrefix(): String? = null
  override fun getCommentedBlockCommentSuffix(): String? = null
}

internal class RustBraces : PairedBraceMatcher {
  override fun getPairs() = MacroBraces.entries.map { BracePair(it.openToken, it.closeToken, it == MacroBraces.BRACES) }.toTypedArray()

  override fun isPairedBracesAllowedBeforeType(left: IElementType, next: IElementType?): Boolean =
    next == null || next == TokenType.WHITE_SPACE || next in RustParserDefinition.COMMENTS ||
    next == COMMA || next == SEMICOLON || next == RBRACE || next == RBRACK || next == RPAREN

  override fun getCodeConstructStart(file: PsiFile, openingBraceOffset: Int) = openingBraceOffset
}

internal class RustHighlighterFactory : SyntaxHighlighterFactory() {
  override fun getSyntaxHighlighter(project: Project?, virtualFile: VirtualFile?) = RustHighlighter()
}

internal class RustHighlighter : SyntaxHighlighterBase() {
  override fun getHighlightingLexer() = FlexAdapter(_RustLexer())

  override fun getTokenHighlights(tokenType: IElementType): Array<TextAttributesKey> = pack(when (tokenType) {
    RustParserDefinition.EOL_COMMENT, SHEBANG_LINE -> Colors.LINE_COMMENT
    RustParserDefinition.BLOCK_COMMENT -> Colors.BLOCK_COMMENT
    in RustParserDefinition.COMMENTS -> Colors.DOC_COMMENT
    in RS_KEYWORDS, BOOL_LITERAL -> Colors.KEYWORD
    in RustParserDefinition.STRINGS, BYTE_LITERAL, CHAR_LITERAL -> Colors.STRING
    INTEGER_LITERAL, FLOAT_LITERAL -> Colors.NUMBER
    QUOTE_IDENTIFIER -> RustColor.LIFETIME.key
    LBRACE, RBRACE -> Colors.BRACES
    LPAREN, RPAREN -> Colors.PARENTHESES
    LBRACK, RBRACK -> Colors.BRACKETS
    COMMA -> Colors.COMMA
    DOT -> Colors.DOT
    SEMICOLON -> Colors.SEMICOLON
    SHA -> RustColor.ATTRIBUTE.key
    TokenType.BAD_CHARACTER -> HighlighterColors.BAD_CHARACTER
    else -> null
  })
}

internal class RustSyntaxColors : Annotator, DumbAware {
  override fun annotate(element: PsiElement, holder: AnnotationHolder) {
    val node = element.node ?: return
    if (node.elementType != IDENTIFIER) return
    val color = color(node.treeParent ?: return) ?: return
    holder.newSilentAnnotation(HighlightSeverity.INFORMATION).textAttributes(color.key).create()
  }

  private fun color(parent: ASTNode): RustColor? = when (parent.elementType) {
    FUNCTION, METHOD_CALL -> RustColor.FUNCTION
    STRUCT_ITEM, TYPE_ALIAS -> RustColor.TYPE
    ENUM_ITEM -> RustColor.ENUM
    ENUM_VARIANT -> RustColor.VARIANT
    TRAIT_ITEM, TRAIT_ALIAS -> RustColor.TRAIT
    TYPE_PARAMETER, CONST_PARAMETER -> RustColor.PARAMETER
    MACRO, MACRO_2 -> RustColor.MACRO
    CONSTANT -> RustColor.CONSTANT
    NAMED_FIELD_DECL, FIELD_LOOKUP -> RustColor.FIELD
    STRUCT_LITERAL_FIELD -> if (parent.findChildByType(COLON) != null) RustColor.FIELD else null
    PAT_BINDING -> if (parent.findChildByType(BINDING_MODE)?.findChildByType(MUT) != null) RustColor.MUTABLE else null
    PATH -> when (parent.treeParent?.elementType) {
      MACRO_CALL -> RustColor.MACRO
      META_ITEM -> RustColor.ATTRIBUTE
      PATH_TYPE, STRUCT_LITERAL -> RustColor.TYPE
      PATH_EXPR -> if (parent.treeParent.treeParent?.elementType == CALL_EXPR) RustColor.FUNCTION else null
      else -> null
    }
    else -> null
  }
}

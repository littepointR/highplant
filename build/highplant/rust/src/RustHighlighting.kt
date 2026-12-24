// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant.rust

import com.intellij.lang.BracePair
import com.intellij.lang.Commenter
import com.intellij.lang.PairedBraceMatcher
import com.intellij.lexer.FlexAdapter
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors as Colors
import com.intellij.openapi.editor.HighlighterColors
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.fileTypes.SyntaxHighlighterBase
import com.intellij.openapi.fileTypes.SyntaxHighlighterFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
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
    QUOTE_IDENTIFIER -> Colors.PARAMETER
    LBRACE, RBRACE -> Colors.BRACES
    LPAREN, RPAREN -> Colors.PARENTHESES
    LBRACK, RBRACK -> Colors.BRACKETS
    COMMA -> Colors.COMMA
    DOT -> Colors.DOT
    SEMICOLON -> Colors.SEMICOLON
    SHA -> Colors.METADATA
    TokenType.BAD_CHARACTER -> HighlighterColors.BAD_CHARACTER
    else -> null
  })
}

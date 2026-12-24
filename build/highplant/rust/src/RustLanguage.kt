// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant.rust

import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.extapi.psi.PsiFileBase
import com.intellij.lang.ASTNode
import com.intellij.lang.Language
import com.intellij.lang.LanguageUtil
import com.intellij.lang.ParserDefinition
import com.intellij.lexer.FlexAdapter
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.IconLoader
import com.intellij.psi.FileViewProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet
import io.highplant.Text
import io.highplant.rust.RsElementTypes.*

internal object RustLanguage : Language("Rust")

internal object RustFileType : LanguageFileType(RustLanguage) {
  private val rustIcon = IconLoader.getIcon("/icons/rust.svg", RustFileType::class.java)
  override fun getName() = "Rust"
  override fun getDescription() = Text.msg("rust.file")
  override fun getDefaultExtension() = "rs"
  override fun getIcon() = rustIcon
}

internal class RsElementType(name: String) : IElementType(name, RustLanguage)

internal class RustFile(provider: FileViewProvider) : PsiFileBase(provider, RustLanguage) {
  override fun getFileType() = RustFileType
}

internal class RustParserDefinition : ParserDefinition {
  override fun createFile(viewProvider: FileViewProvider) = RustFile(viewProvider)
  override fun createElement(node: ASTNode): PsiElement = when (node.elementType) {
    in RustItem.TYPES -> RustItem(node)
    STRUCT_LITERAL_FIELD -> RustLiteralField(node)
    else -> ASTWrapperPsiElement(node)
  }
  override fun createLexer(project: Project?) = FlexAdapter(_RustLexer())
  override fun createParser(project: Project?) = RustParser()
  override fun getFileNodeType() = FILE
  override fun getStringLiteralElements(): TokenSet = STRINGS
  override fun getCommentTokens(): TokenSet = COMMENTS

  override fun spaceExistenceTypeBetweenTokens(left: ASTNode, right: ASTNode): ParserDefinition.SpaceRequirements {
    if (left.elementType in LINE_COMMENTS) return ParserDefinition.SpaceRequirements.MUST_LINE_BREAK
    return LanguageUtil.canStickTokensTogetherByLexer(left, right, createLexer(null))
  }

  companion object {
    private val FILE = IFileElementType(RustLanguage)
    @JvmField val BLOCK_COMMENT = RsElementType("BLOCK_COMMENT")
    @JvmField val EOL_COMMENT = RsElementType("EOL_COMMENT")
    @JvmField val INNER_BLOCK_DOC_COMMENT = RsElementType("INNER_BLOCK_DOC_COMMENT")
    @JvmField val OUTER_BLOCK_DOC_COMMENT = RsElementType("OUTER_BLOCK_DOC_COMMENT")
    @JvmField val INNER_EOL_DOC_COMMENT = RsElementType("INNER_EOL_DOC_COMMENT")
    @JvmField val OUTER_EOL_DOC_COMMENT = RsElementType("OUTER_EOL_DOC_COMMENT")

    val LINE_COMMENTS = TokenSet.create(EOL_COMMENT, INNER_EOL_DOC_COMMENT, OUTER_EOL_DOC_COMMENT)
    val COMMENTS = TokenSet.orSet(LINE_COMMENTS, TokenSet.create(BLOCK_COMMENT, INNER_BLOCK_DOC_COMMENT, OUTER_BLOCK_DOC_COMMENT))
    val STRINGS = TokenSet.create(STRING_LITERAL, BYTE_STRING_LITERAL, CSTRING_LITERAL, RAW_STRING_LITERAL, RAW_BYTE_STRING_LITERAL,
                                  RAW_CSTRING_LITERAL)
  }
}

internal val RS_KEYWORDS = TokenSet.create(
  AS, ASYNC, AUTO, BOX, BREAK, CONST, CONTINUE, CRATE, CSELF, DEFAULT, DYN, ELSE, ENUM, EXTERN, FN, FOR,
  IF, IMPL, IN, MACRO_KW, LET, LOOP, MATCH, MOD, MOVE, MUT, PUB, RAW, REF, RETURN, SAFE, SELF, STATIC, STRUCT,
  SUPER, TRAIT, TYPE_KW, UNION, UNSAFE, USE, WHERE, WHILE, YIELD,
)
internal val RS_BLOCK_LIKE_EXPRESSIONS = TokenSet.create(WHILE_EXPR, IF_EXPR, FOR_EXPR, LOOP_EXPR, MATCH_EXPR, BLOCK_EXPR)

internal enum class MacroBraces(val openToken: IElementType, val closeToken: IElementType, val closeText: String) {
  PARENS(LPAREN, RPAREN, ")"),
  BRACKS(LBRACK, RBRACK, "]"),
  BRACES(LBRACE, RBRACE, "}");

  val needsSemicolon: Boolean get() = this != BRACES

  companion object {
    fun fromToken(token: IElementType): MacroBraces? = entries.firstOrNull { token == it.openToken || token == it.closeToken }
    fun fromTokenOrFail(token: IElementType): MacroBraces = requireNotNull(fromToken(token))
  }
}

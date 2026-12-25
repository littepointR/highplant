// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.ide.util.PropertiesComponent
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.platform.lsp.api.customization.LspCodeActionsSupport
import com.intellij.platform.lsp.api.customization.LspCustomization
import com.intellij.platform.lsp.api.customization.LspDiagnosticsSupport
import com.intellij.platform.lsp.api.customization.LspDocumentHighlightsSupport
import com.intellij.platform.lsp.api.customization.LspDocumentSymbolSupport
import com.intellij.platform.lsp.api.customization.LspInlayHintSupport
import com.intellij.platform.lsp.api.customization.LspRenameSupport
import com.intellij.platform.lsp.api.customization.LspSemanticTokensSupport
import com.intellij.psi.PsiFile
import java.nio.file.Path
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors as Colors

internal enum class RustHint(val key: String) {
  TYPES("typeHints"),
  PARAMETERS("parameterHints"),
  CHAINS("chainingHints"),
  ADJUSTMENTS("expressionAdjustmentHints");

  private val setting get() = "highplant.rust.hints.$key"

  fun enabled(project: Project): Boolean = PropertiesComponent.getInstance(project).getBoolean(setting, true)

  fun save(project: Project, enabled: Boolean) {
    PropertiesComponent.getInstance(project).setValue(setting, enabled, true)
  }
}

private const val HINT_LENGTH = 72

internal fun rustOptions(project: Project, root: Path, bareMetal: Boolean): Map<String, Any> {
  val hints = buildMap<String, Any> {
    put("maxLength", HINT_LENGTH)
    for (hint in RustHint.entries) {
      val enabled = hint.enabled(project)
      val option = when (hint) {
        RustHint.ADJUSTMENTS -> mapOf("enable" to if (enabled) "always" else "never", "mode" to "prefix")
        RustHint.TYPES, RustHint.PARAMETERS, RustHint.CHAINS -> mapOf("enable" to enabled)
      }
      put(hint.key, option)
    }
    put("reborrowHints", mapOf("enable" to if (RustHint.ADJUSTMENTS.enabled(project)) "mutable" else "never"))
  }
  val model = project.service<CargoProject>()
  val flags = model.features.value.flags(root)
  val target = model.analysisTarget(root)
  val hostTests = if (target.isEmpty()) !bareMetal else !isBareMetal(target)
  val cargo = buildMap<String, Any> {
    put("features", flags.names)
    put("noDefaultFeatures", flags.noDefaults)
    put("allTargets", hostTests)
    if (target.isNotEmpty()) put("target", target)
  }
  return mapOf("inlayHints" to hints, "semanticHighlighting" to mapOf("nonStandardTokens" to true),
               "cargo" to cargo, "cfg" to mapOf("setTest" to hostTests))
}

internal enum class RustColor(fallback: TextAttributesKey) {
  TYPE(Colors.CLASS_NAME),
  ENUM(Colors.CLASS_NAME),
  VARIANT(Colors.STATIC_FIELD),
  TRAIT(Colors.INTERFACE_NAME),
  PARAMETER(Colors.PARAMETER),
  FUNCTION(Colors.FUNCTION_CALL),
  MACRO(Colors.METADATA),
  ATTRIBUTE(Colors.METADATA),
  FIELD(Colors.INSTANCE_FIELD),
  MUTABLE(Colors.REASSIGNED_LOCAL_VARIABLE),
  CONSTANT(Colors.CONSTANT),
  LIFETIME(Colors.PARAMETER),
  INACTIVE(CodeInsightColors.NOT_USED_ELEMENT_ATTRIBUTES);

  val key: TextAttributesKey = TextAttributesKey.createTextAttributesKey("HIGHPLANT_RUST_$name", fallback)
}

internal object RustFeatures : LspCustomization() {
  private fun supports(file: PsiFile) = file.virtualFile?.let(::language) == "rust"

  override val diagnosticsCustomizer = object : LspDiagnosticsSupport() {
    override fun createAnnotation(holder: AnnotationHolder, diagnostic: Diagnostic, textRange: TextRange,
                                  quickFixes: List<IntentionAction>) {
      if (diagnostic.source != "rust-analyzer" || diagnostic.code?.left != "inactive_code" ||
          diagnostic.severity != DiagnosticSeverity.Hint || textRange.isEmpty) {
        super.createAnnotation(holder, diagnostic, textRange, quickFixes)
        return
      }
      val annotation = holder.newAnnotation(HighlightSeverity.INFORMATION, getMessage(diagnostic))
        .range(textRange).tooltip(getTooltip(diagnostic)).textAttributes(RustColor.INACTIVE.key)
      for (fix in quickFixes) annotation.withFix(fix)
      annotation.create()
    }
  }

  override val renameCustomizer = object : LspRenameSupport() {
    override fun shouldRunRename(psiFile: PsiFile) = supports(psiFile)
  }

  override val codeActionsCustomizer = object : LspCodeActionsSupport() {
    override fun shouldRunRefactoring(psiFile: PsiFile) = supports(psiFile)
  }

  override val documentHighlightsCustomizer = object : LspDocumentHighlightsSupport() {
    override fun shouldAskServerForDocumentHighlights(psiFile: PsiFile) = supports(psiFile)
  }

  override val documentSymbolCustomizer = object : LspDocumentSymbolSupport() {
    override val structureViewSupport = false
  }

  override val inlayHintCustomizer = object : LspInlayHintSupport() {
    override fun getMaxInlayHintChars() = HINT_LENGTH
  }

  override val semanticTokensCustomizer = object : LspSemanticTokensSupport() {
    override fun shouldAskServerForSemanticTokens(psiFile: PsiFile) = supports(psiFile)

    override val tokenTypes = super.tokenTypes + listOf(
      "attribute", "attributeBracket", "boolean", "builtinAttribute", "builtinType", "character", "const", "constParameter",
      "derive", "deriveHelper", "escapeSequence", "formatSpecifier", "generic", "invalidEscapeSequence", "lifetime", "macroBang",
      "procMacro", "selfKeyword", "selfTypeKeyword", "static", "typeAlias", "union",
    )
    override val tokenModifiers = super.tokenModifiers + listOf("attribute", "constant", "macro", "mutable", "procMacro", "trait")

    override fun getTextAttributesKey(tokenType: String, modifiers: List<String>): TextAttributesKey? {
      if ("attribute" in modifiers && tokenType in setOf("namespace", "generic", "macro")) return RustColor.ATTRIBUTE.key
      return when (tokenType) {
        "type", "struct", "union", "class", "typeAlias", "builtinType", "selfTypeKeyword" -> RustColor.TYPE.key
        "enum" -> RustColor.ENUM.key
        "enumMember" -> RustColor.VARIANT.key
        "interface" -> RustColor.TRAIT.key
        "typeParameter", "constParameter", "generic" -> RustColor.PARAMETER.key
        "function", "method" -> RustColor.FUNCTION.key
        "macro", "macroBang", "procMacro" -> RustColor.MACRO.key
        "attribute", "attributeBracket", "builtinAttribute", "derive", "deriveHelper", "decorator" -> RustColor.ATTRIBUTE.key
        "property" -> RustColor.FIELD.key
        "variable", "parameter", "selfKeyword" -> when {
          "mutable" in modifiers -> RustColor.MUTABLE.key
          "constant" in modifiers -> RustColor.CONSTANT.key
          tokenType == "selfKeyword" -> Colors.KEYWORD
          else -> super.getTextAttributesKey(tokenType, modifiers)
        }
        "static", "const" -> RustColor.CONSTANT.key
        "lifetime", "label" -> RustColor.LIFETIME.key
        "keyword", "boolean" -> Colors.KEYWORD
        "escapeSequence", "formatSpecifier" -> Colors.VALID_STRING_ESCAPE
        "invalidEscapeSequence" -> Colors.INVALID_STRING_ESCAPE
        "comment", "character", "string", "number", "operator" -> null
        else -> super.getTextAttributesKey(tokenType, modifiers)
      }
    }
  }
}

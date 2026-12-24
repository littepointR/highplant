// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant.rust

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProviderDescriptor
import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.codeInsight.daemon.impl.InternalLayerSupplier
import com.intellij.lang.ASTNode
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.IconLoader
import com.intellij.psi.PsiElement
import com.intellij.psi.tree.TokenSet
import com.intellij.ui.awt.RelativePoint
import io.highplant.CargoProject
import io.highplant.PackageFeatures
import io.highplant.RustColor
import io.highplant.Text
import io.highplant.rust.RsElementTypes.*

private val META_ITEMS = TokenSet.create(META_ITEM)

private fun ASTNode.arguments(): List<ASTNode> =
  findChildByType(META_ITEM_ARGS)?.getChildren(META_ITEMS)?.toList().orEmpty()

private fun ASTNode.featureName(): String? {
  val value = findChildByType(LIT_EXPR)?.text ?: return null
  val start = value.indexOf('"')
  val end = value.lastIndexOf('"')
  return if (start >= 0 && end > start) value.substring(start + 1, end) else null
}

private class CargoCondition(val member: PackageFeatures) {
  val names = linkedSetOf<String>()
  var inactive = false

  private fun evaluate(node: ASTNode): Boolean? {
    return when (node.findChildByType(PATH)?.text) {
      "feature" -> {
        val name = node.featureName() ?: return null
        if (name !in member.pkg.definitions) return null
        names.add(name)
        member.enabled(name)
      }
      "not" -> node.arguments().singleOrNull()?.let { evaluate(it)?.not() }
      "all", "any" -> {
        val any = node.findChildByType(PATH)?.text == "any"
        val values = node.arguments().map(::evaluate)
        when {
          any in values -> any
          null in values -> null
          else -> !any
        }
      }
      else -> null
    }
  }

  companion object {
    fun read(attribute: PsiElement): CargoCondition? {
      val meta = attribute.node.findChildByType(META_ITEM) ?: return null
      val path = meta.findChildByType(PATH)?.text
      if (path != "cfg" && path != "cfg_attr") return null
      val condition = meta.arguments().firstOrNull() ?: return null
      val file = attribute.containingFile.virtualFile?.takeIf { it.isInLocalFileSystem } ?: return null
      val cargo = attribute.project.service<CargoProject>()
      val member = cargo.features.value.forFile(file.toNioPath()) ?: return null
      val result = CargoCondition(member)
      result.inactive = result.evaluate(condition) == false && path == "cfg"
      return result.takeIf { it.names.isNotEmpty() }
    }
  }
}

internal class RustFeatureMarker : LineMarkerProviderDescriptor(), DumbAware {
  private val on = IconLoader.getIcon("/icons/featureOn.svg", RustFeatureMarker::class.java)
  private val off = IconLoader.getIcon("/icons/featureOff.svg", RustFeatureMarker::class.java)

  override fun getName() = Text.msg("rust.features.marker")
  override fun getIcon() = on

  override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
    if (element.node?.elementType != SHA) return null
    val attribute = element.parent ?: return null
    if (attribute.node.elementType != OUTER_ATTR && attribute.node.elementType != INNER_ATTR) return null
    val cfg = CargoCondition.read(attribute) ?: return null
    val member = cfg.member
    val pkg = member.pkg.name
    val choices = cfg.names.associateBy { name ->
      val implied = member.implied[name]
      when {
        implied != null -> Text.msg("rust.features.required", name, implied)
        member.enabled(name) -> Text.msg("rust.features.disable", name, pkg)
        else -> Text.msg("rust.features.enable", name, pkg)
      }
    }
    val title = if (choices.size == 1) choices.keys.single() else Text.msg("rust.features.marker") + " · " + cfg.names.joinToString()
    val icon = if (cfg.names.all(member::enabled)) on else off
    return LineMarkerInfo(element, element.textRange, icon, { title }, { event, clicked ->
      val cargo = clicked.project.service<CargoProject>()
      if (choices.size == 1 && choices.values.single() !in member.implied) {
        cargo.toggle(member.pkg.directory, choices.values.single())
      }
      else {
        JBPopupFactory.getInstance().createPopupChooserBuilder(choices.keys.toList())
          .setTitle(Text.msg("rust.features.marker"))
          .setItemChosenCallback { choice -> choices[choice]?.let { cargo.toggle(member.pkg.directory, it) } }
          .createPopup().show(RelativePoint(event))
      }
    }, GutterIconRenderer.Alignment.LEFT, { title })
  }
}

internal class RustInactiveCode : Annotator, DumbAware {
  override fun annotate(element: PsiElement, holder: AnnotationHolder) {
    val node = element.node ?: return
    if (node.firstChildNode == null || element is RustFile || node.findChildByType(OUTER_ATTR) == null) return
    val attrs = node.getChildren(ATTRIBUTES)
    if (attrs.none { CargoCondition.read(it.psi)?.inactive == true }) return
    holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
      .range(element.textRange)
      .textAttributes(RustColor.INACTIVE.key)
      .create()
  }

  private companion object {
    val ATTRIBUTES = TokenSet.create(OUTER_ATTR)
  }
}

internal class RustInactiveLayer : InternalLayerSupplier {
  override fun getLayer(info: HighlightInfo): Int =
    if (info.forcedTextAttributesKey === RustColor.INACTIVE.key) HighlighterLayer.WEAK_WARNING + 1 else -1
}

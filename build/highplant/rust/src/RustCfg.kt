// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant.rust

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProviderDescriptor
import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.codeInsight.daemon.impl.InternalLayerSupplier
import com.intellij.icons.AllIcons
import com.intellij.lang.ASTNode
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
import io.highplant.analysisPopup
import io.highplant.rust.RsElementTypes.*
import io.highplant.showCargoFeatures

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
  var platform = false
    private set

  private fun collect(node: ASTNode) {
    when (node.findChildByType(PATH)?.text) {
      "feature" -> node.featureName()?.takeIf { it in member.pkg.definitions }?.let(names::add)
      "target_arch", "target_os", "target_env", "target_family", "target_vendor", "target_endian", "target_pointer_width",
      "target_feature", "target_abi", "target_has_atomic", "unix", "windows" -> platform = true
      "not", "all", "any" -> node.arguments().forEach(::collect)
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
      result.collect(condition)
      return result.takeIf { it.names.isNotEmpty() || it.platform }
    }
  }
}

internal class RustFeatureMarker : CargoFeatureMarker() {
  override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
    if (element.node?.elementType != SHA) return null
    val attribute = element.parent ?: return null
    if (attribute.node.elementType != OUTER_ATTR && attribute.node.elementType != INNER_ATTR) return null
    val cfg = CargoCondition.read(attribute) ?: return null
    if (cfg.names.isEmpty()) {
      val title = Text.msg("action.Highplant.AnalysisTarget.text")
      return LineMarkerInfo(element, element.textRange, AllIcons.General.Settings, { title }, { event, clicked ->
        analysisPopup(clicked.project, cfg.member.pkg.root)?.show(RelativePoint(event))
      }, GutterIconRenderer.Alignment.LEFT, { title })
    }
    return marker(element, cfg.member, cfg.names)
  }
}

internal abstract class CargoFeatureMarker : LineMarkerProviderDescriptor(), DumbAware {
  private val on = IconLoader.getIcon("/icons/featureOn.svg", RustFeatureMarker::class.java)
  private val off = IconLoader.getIcon("/icons/featureOff.svg", RustFeatureMarker::class.java)

  override fun getName() = Text.msg("rust.features.marker")
  override fun getIcon() = on

  protected fun marker(element: PsiElement, member: PackageFeatures, names: Set<String>): LineMarkerInfo<*> {
    val pkg = member.pkg.name
    val choices = names.associateBy { name ->
      val implied = member.implied[name]
      when {
        implied != null -> Text.msg("rust.features.required", name, implied)
        member.enabled(name) -> Text.msg("rust.features.disable", name, pkg)
        else -> Text.msg("rust.features.enable", name, pkg)
      }
    }
    val title = if (choices.size == 1) choices.keys.single() else Text.msg("rust.features.marker") + " · " + names.joinToString()
    val icon = if (names.all(member::enabled)) on else off
    return LineMarkerInfo(element, element.textRange, icon, { title }, { event, clicked ->
      fun choose(name: String) {
        val source = member.implied[name]
        if (source == null) clicked.project.service<CargoProject>().toggle(member.pkg.directory, name)
        else showCargoFeatures(clicked.project, member.pkg.root, source.substringBefore('/'))
      }
      if (choices.size == 1) choose(choices.values.single())
      else {
        JBPopupFactory.getInstance().createPopupChooserBuilder(choices.keys.toList())
          .setTitle(Text.msg("rust.features.marker"))
          .setItemChosenCallback { choice -> choices[choice]?.let(::choose) }
          .createPopup().show(RelativePoint(event))
      }
    }, GutterIconRenderer.Alignment.LEFT, { title })
  }
}

internal class RustInactiveLayer : InternalLayerSupplier {
  override fun getLayer(info: HighlightInfo): Int =
    if (info.forcedTextAttributesKey === RustColor.INACTIVE.key) HighlighterLayer.WEAK_WARNING + 1 else -1
}

// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant.rust

import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.LazyRunConfigurationProducer
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.lineMarker.RunLineMarkerContributor
import com.intellij.icons.AllIcons
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.util.Ref
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.tree.TokenSet
import com.intellij.psi.util.PsiTreeUtil
import io.highplant.CargoProject
import io.highplant.NativeConfiguration
import io.highplant.NativeTarget
import io.highplant.NativeType
import io.highplant.manifestPath
import io.highplant.rust.RsElementTypes.FUNCTION
import io.highplant.rust.RsElementTypes.IDENTIFIER
import io.highplant.rust.RsElementTypes.META_ITEM
import io.highplant.rust.RsElementTypes.MOD_DECL_ITEM
import io.highplant.rust.RsElementTypes.MOD_ITEM
import io.highplant.rust.RsElementTypes.OUTER_ATTR
import io.highplant.rust.RsElementTypes.PATH
import io.highplant.setCargoTarget
import java.nio.file.Path

private val attributes = TokenSet.create(OUTER_ATTR)
private val modules = TokenSet.create(MOD_DECL_ITEM)

private data class RustEntry(val function: RustItem, val target: NativeTarget, val test: String?) {
  val arguments = if (test != null && function.hasAttribute("ignore")) "--ignored" else ""
}

private fun RustItem.hasAttribute(name: String): Boolean = node.getChildren(attributes).any {
  it.findChildByType(META_ITEM)?.findChildByType(PATH)?.text?.substringAfterLast("::") == name
}

private fun RustItem.enclosingModules(): List<String>? {
  val path = mutableListOf<String>()
  var item = PsiTreeUtil.getParentOfType(this, RustItem::class.java)
  while (item != null) {
    if (item.node.elementType != MOD_ITEM) return null
    path.add(item.label().removePrefix("r#"))
    item = PsiTreeUtil.getParentOfType(item, RustItem::class.java)
  }
  return path.reversed()
}

private fun RustItem.modulePath(source: Path, file: Path): List<String>? {
  if (!file.startsWith(source.parent)) return null
  val path = source.parent.relativize(file).map { it.toString() }.toMutableList()
  val leaf = path.removeLast().removeSuffix(".rs")
  if (leaf != "mod") path.add(leaf)
  if (path.isEmpty()) return null
  val files = LocalFileSystem.getInstance()
  val manager = PsiManager.getInstance(project)
  var parent = files.findFileByNioFile(source) ?: return null
  var directory = parent.parent ?: return null
  for ((index, name) in path.withIndex()) {
    val psi = manager.findFile(parent) ?: return null
    val declared = psi.node.getChildren(modules).any { it.findChildByType(IDENTIFIER)?.text?.removePrefix("r#") == name }
    if (!declared) return null
    if (index == path.lastIndex) break
    val subdirectory = directory.findChild(name) ?: return null
    parent = directory.findChild("$name.rs") ?: subdirectory.findChild("mod.rs") ?: return null
    directory = subdirectory
  }
  return path
}

private fun RustItem.entry(): RustEntry? {
  if (node.elementType != FUNCTION || !TrustedProjects.isProjectTrusted(project)) return null
  val test = hasAttribute("test")
  val name = label().removePrefix("r#")
  if (!test && name != "main") return null
  val parents = enclosingModules() ?: return null
  val file = containingFile.virtualFile?.takeIf { it.isInLocalFileSystem }?.toNioPath() ?: return null
  val cargo = project.service<CargoProject>()
  val workspace = cargo.workspace(cargo.projectRoot(file)) ?: return null
  val direct = workspace.targets.filter { it.source == file }
  if (!test) {
    if (parents.isNotEmpty()) return null
    return RustEntry(this, direct.singleOrNull { it.runnable } ?: return null, null)
  }
  val local = parents + name
  if (direct.isNotEmpty()) return RustEntry(this, direct.singleOrNull() ?: return null, local.joinToString("::"))
  val pkg = cargo.features.value.forFile(file)?.pkg ?: return null
  return workspace.targets.asSequence().filter { it.packageName == pkg.name && it.testable }.mapNotNull {
    val prefix = modulePath(it.source ?: return@mapNotNull null, file) ?: return@mapNotNull null
    RustEntry(this, it, (prefix + local).joinToString("::"))
  }.singleOrNull()
}

internal class RustRunMarker : RunLineMarkerContributor(), DumbAware {
  override fun getInfo(element: PsiElement): Info? = null

  // Resolving a unit test can require declarations from other modules.
  override fun getSlowInfo(element: PsiElement): Info? {
    if (element.node.elementType != IDENTIFIER) return null
    val item = element.parent as? RustItem ?: return null
    if (item.node.elementType != FUNCTION || element.node !== item.node.findChildByType(IDENTIFIER)) return null
    val entry = item.entry() ?: return null
    return withExecutorActions(if (entry.test == null) AllIcons.Actions.Execute else AllIcons.RunConfigurations.TestState.Run)
  }
}

internal class RustRunProducer : LazyRunConfigurationProducer<NativeConfiguration>(), DumbAware {
  override fun getConfigurationFactory() = ConfigurationTypeUtil.findConfigurationType(NativeType::class.java).configurationFactories.single()

  private fun entry(context: ConfigurationContext): RustEntry? =
    PsiTreeUtil.getParentOfType(context.psiLocation, RustItem::class.java, false)?.entry()

  override fun setupConfigurationFromContext(
    configuration: NativeConfiguration,
    context: ConfigurationContext,
    sourceElement: Ref<PsiElement>,
  ): Boolean {
    val entry = entry(context) ?: return false
    sourceElement.set(entry.function)
    configuration.setCargoTarget(entry.target, entry.test)
    configuration.options.arguments = entry.arguments
    return true
  }

  override fun isConfigurationFromContext(configuration: NativeConfiguration, context: ConfigurationContext): Boolean {
    val entry = entry(context) ?: return false
    val options = configuration.options
    if (options.arguments.orEmpty() != entry.arguments || !options.cargoArguments.isNullOrBlank() || !options.features.isNullOrBlank() ||
        options.noDefaultFeatures || !options.addRequiredFeatures || !options.remoteAddress.isNullOrBlank() ||
        !options.targetTriple.isNullOrBlank() || !options.profile.isNullOrBlank()) return false
    val target = entry.target
    return options.command.isNullOrBlank() && options.manifest == manifestPath(context.project, target.root ?: return false) &&
           options.target == target.name && options.packageName == target.packageName && options.kind == target.kind &&
           options.tests == (entry.test != null) && options.testName.orEmpty() == entry.test.orEmpty()
  }
}

// Adapted from IntelliJ Rust. See licenses/IntelliJ-Rust.txt for the MIT license.
package io.highplant.rust

import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.icons.AllIcons
import com.intellij.ide.projectView.PresentationData
import com.intellij.ide.structureView.StructureViewModel
import com.intellij.ide.structureView.StructureViewModelBase
import com.intellij.ide.structureView.StructureViewTreeElement
import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.ide.util.treeView.smartTree.Sorter
import com.intellij.ide.util.treeView.smartTree.TreeElement
import com.intellij.lang.ASTNode
import com.intellij.lang.PsiStructureViewFactory
import com.intellij.openapi.editor.Editor
import com.intellij.pom.Navigatable
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.tree.TokenSet
import io.highplant.rust.RsElementTypes.*
import javax.swing.Icon

internal class RustItem(node: ASTNode) : ASTWrapperPsiElement(node) {
  companion object {
    private val IDENTIFIERS = TokenSet.create(IDENTIFIER)
    val TYPES = TokenSet.create(FUNCTION, STRUCT_ITEM, TRAIT_ITEM, IMPL_ITEM, ENUM_ITEM, ENUM_VARIANT, MOD_ITEM,
                                MOD_DECL_ITEM, TYPE_ALIAS, TRAIT_ALIAS, NAMED_FIELD_DECL, CONSTANT, MACRO, MACRO_2)
  }

  private val nameElement: ASTNode?
    get() = if (node.elementType == MACRO) node.getChildren(IDENTIFIERS).lastOrNull() else node.findChildByType(IDENTIFIER)

  override fun getTextOffset() = nameElement?.startOffset ?: super.getTextOffset()

  fun label(): String {
    val name = nameElement?.text
    if (node.elementType == IMPL_ITEM) {
      val first = node.findChildByType(IMPL)?.startOffsetInParent ?: 0
      val last = node.findChildByType(MEMBERS)?.startOffsetInParent ?: textLength
      return node.chars.subSequence(first, last).toString().trim()
    }
    return name ?: node.firstChildNode.text
  }

  fun symbolIcon(): Icon = when (node.elementType) {
    FUNCTION -> AllIcons.Nodes.Function
    STRUCT_ITEM -> AllIcons.Nodes.Class
    ENUM_ITEM -> AllIcons.Nodes.Enum
    ENUM_VARIANT, CONSTANT -> AllIcons.Nodes.Constant
    TRAIT_ITEM, TRAIT_ALIAS -> AllIcons.Nodes.Interface
    NAMED_FIELD_DECL -> AllIcons.Nodes.Field
    MOD_ITEM, MOD_DECL_ITEM -> AllIcons.Nodes.Module
    else -> RustFileType.icon
  }
}

internal class RustStructure : PsiStructureViewFactory {
  override fun getStructureViewBuilder(psiFile: PsiFile) = object : TreeBasedStructureViewBuilder() {
    override fun isRootNodeShown() = false
    override fun createStructureViewModel(editor: Editor?): StructureViewModel =
      StructureViewModelBase(psiFile, editor, RustNode(psiFile))
        .withSuitableClasses(RustItem::class.java)
        .withSorters(Sorter.ALPHA_SORTER)
  }
}

private class RustNode(element: PsiElement) : StructureViewTreeElement {
  private val pointer = SmartPointerManager.createPointer(element)
  private val item get() = pointer.element

  override fun getValue() = item
  override fun canNavigate() = (item as? Navigatable)?.canNavigate() == true
  override fun canNavigateToSource() = canNavigate()
  override fun navigate(requestFocus: Boolean) {
    (item as? Navigatable)?.navigate(requestFocus)
  }

  override fun getPresentation(): PresentationData {
    val current = item
    val declaration = current as? RustItem
    val title = declaration?.label() ?: (current as? PsiFile)?.name
    return PresentationData(title, null, declaration?.symbolIcon() ?: RustFileType.icon, null)
  }

  override fun getChildren(): Array<TreeElement> {
    val current = item ?: return emptyArray()
    val children = mutableListOf<TreeElement>()
    for (child in current.children) {
      if (child is RustItem) children.add(RustNode(child))
      else if (child.node.elementType in CONTAINERS) {
        child.children.filterIsInstance<RustItem>().mapTo(children, ::RustNode)
      }
    }
    return children.toTypedArray()
  }

  private companion object {
    val CONTAINERS = TokenSet.create(MEMBERS, ENUM_BODY, BLOCK_FIELDS, BLOCK)
  }
}

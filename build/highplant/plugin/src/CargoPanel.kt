// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.intellij.ide.DefaultTreeExpander
import com.intellij.ide.FileIconProvider
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.DataKey
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.PlatformDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorOpenRequest
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.PopupHandler
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import java.awt.BorderLayout
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.nio.file.Path
import javax.swing.Icon
import javax.swing.JTree
import javax.swing.KeyStroke
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val CARGO_ROOT = DataKey.create<StateFlow<Path?>>("highplant.cargo.root")

private data class CargoGroup(val root: Path, val label: String, val directory: Path, val header: Boolean, val error: String? = null)

private object CargoIcons {
  private fun icon(name: String) = IconLoader.getIcon("/icons/$name.svg", CargoIcons::class.java)

  val project = icon("cargo")
  val lock = icon("cargoLock")
  val targets = icon("targets")
  val kinds: Map<String, Icon> = listOf("Lib", "Bin", "Test", "Example", "Bench").associate {
    it.lowercase() to icon("target$it")
  }
}

internal class CargoFileIcons : FileIconProvider {
  override fun getIcon(file: VirtualFile, flags: Int, project: Project?): Icon? {
    if (file.isDirectory) return null
    return when (file.name) {
      "Cargo.toml" -> CargoIcons.project
      "Cargo.lock" -> CargoIcons.lock
      else -> null
    }
  }
}

private class CargoRenderer : ColoredTreeCellRenderer() {
  var refreshing: Set<Path> = emptySet()

  override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean,
                                     row: Int, hasFocus: Boolean) {
    toolTipText = null
    when (val item = (value as? DefaultMutableTreeNode)?.userObject) {
      is CargoGroup -> {
        icon = if (item.header) CargoIcons.project else CargoIcons.targets
        append(item.label, if (item.error == null) SimpleTextAttributes.REGULAR_ATTRIBUTES else SimpleTextAttributes.ERROR_ATTRIBUTES)
        if (item.header && item.directory == item.root) {
          if (item.root in refreshing) append("  " + Text.msg("cargo.reload.active"), SimpleTextAttributes.GRAYED_ATTRIBUTES)
          else if (item.error != null) append("  " + Text.msg("cargo.reload.failed"), SimpleTextAttributes.ERROR_ATTRIBUTES)
        }
        toolTipText = item.error ?: item.directory.resolve("Cargo.toml").toString()
      }
      is NativeTarget -> {
        icon = CargoIcons.kinds[item.kind]
        append(item.name)
        toolTipText = Text.msg("cargo.target", item.kind, item.source.toString())
        if (item.requiredFeatures.isNotEmpty()) {
          val required = Text.msg("cargo.required.label", item.requiredFeatures.joinToString())
          append("  $required", SimpleTextAttributes.REGULAR_ITALIC_ATTRIBUTES)
          toolTipText += " · $required"
        }
      }
    }
  }
}

internal const val CARGO_CONTEXT = "Highplant.CargoContext"

internal class CargoSourceAction : DumbAwareAction() {
  override fun getActionUpdateThread() = ActionUpdateThread.BGT

  override fun update(e: AnActionEvent) {
    e.presentation.isEnabled = e.getData(TARGET_SELECTION)?.value?.source != null
  }

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    val path = e.getData(TARGET_SELECTION)?.value?.source ?: return
    project.service<NativeTasks>().scope.launch(Dispatchers.EDT) {
      val file = withContext(Dispatchers.IO) { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path) }
      if (file != null && !project.isDisposed) FileEditorManager.getInstance(project).openFile(file, FileEditorOpenRequest.withFocus(true))
    }
  }
}

internal class CargoPanel(private val project: Project) : NativePanel() {
  private val tree = Tree()
  private val renderer = CargoRenderer()
  private val expander = DefaultTreeExpander(tree)
  private val selected = MutableStateFlow<NativeTarget?>(null)
  private val directory = MutableStateFlow<Path?>(null)
  private val updates: Job

  init {
    val manager = ActionManager.getInstance()
    val group = manager.getAction("Highplant.CargoToolbar") as ActionGroup
    val toolbar = manager.createActionToolbar("Highplant.Cargo", group, true)
    toolbar.targetComponent = tree
    add(toolbar.component, BorderLayout.NORTH)
    tree.isRootVisible = false
    tree.showsRootHandles = true
    tree.cellRenderer = renderer
    tree.model = DefaultTreeModel(DefaultMutableTreeNode())
    tree.selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
    tree.addTreeSelectionListener {
      val item = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject
      selected.value = item as? NativeTarget
      directory.value = (item as? CargoGroup)?.root ?: selected.value?.root
    }
    PopupHandler.installPopupMenu(tree, "Highplant.CargoPopup", CARGO_CONTEXT)
    val tasks = project.service<NativeTasks>()
    val shortcut = manager.getAction(IdeActions.ACTION_EDIT_SOURCE).shortcutSet
    CargoSourceAction().registerCustomShortcutSet(shortcut, tree, this)
    object : DumbAwareAction() {
      override fun actionPerformed(e: AnActionEvent) {
        selected.value?.let { activateTarget(project, it) }
      }
    }.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0)), tree, this)
    object : DoubleClickListener() {
      override fun onDoubleClick(event: MouseEvent): Boolean {
        if (!javax.swing.SwingUtilities.isLeftMouseButton(event)) return false
        val node = tree.getPathForLocation(event.x, event.y)?.lastPathComponent as? DefaultMutableTreeNode ?: return false
        val target = node.userObject as? NativeTarget ?: return false
        activateTarget(project, target)
        return true
      }
    }.installOn(tree)
    add(JBScrollPane(tree), BorderLayout.CENTER)
    val cargo = project.service<CargoProject>()
    updates = tasks.scope.launch(Dispatchers.EDT) { cargo.workspaces.collect { render(it) } }
  }

  private fun render(workspaces: List<CargoWorkspace>) {
    renderer.refreshing = workspaces.filter { it.refreshing }.mapTo(mutableSetOf()) { it.root }
    val previous = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject
    val collapsed = (0 until tree.rowCount).filter { tree.isCollapsed(it) }
      .mapNotNull { (tree.getPathForRow(it)?.lastPathComponent as? DefaultMutableTreeNode)?.userObject }.toSet()
    val root = DefaultMutableTreeNode()
    var selection: DefaultMutableTreeNode? = null
    fun DefaultMutableTreeNode.child(value: Any): DefaultMutableTreeNode {
      val node = DefaultMutableTreeNode(value)
      if (previous == value) selection = node
      add(node)
      return node
    }
    val names = workspaces.groupingBy { it.name }.eachCount()
    for (workspace in workspaces) {
      val dir = workspace.root
      val name = if (names[workspace.name] == 1) workspace.name else workspace.name + " · " + manifestPath(project, dir)
      val item = root.child(CargoGroup(dir, name, dir, true, workspace.error))
      for (pkg in workspace.packages) {
        val parent = if (pkg.directory == dir) item else item.child(CargoGroup(dir, pkg.name, pkg.directory, true))
        val group = parent.child(CargoGroup(dir, Text.msg("cargo.targets"), pkg.directory, false))
        workspace.targets.filter { it.packageName == pkg.name }.sortedWith(compareBy({ it.name }, { it.kind != "lib" }))
          .forEach { group.child(it) }
      }
    }
    tree.emptyText.setText(Text.msg(if (project.service<CargoProject>().projectRoot() != null) "rust.loading" else "cargo.empty"))
    tree.model = DefaultTreeModel(root)
    var row = 0
    while (row < tree.rowCount) {
      val node = tree.getPathForRow(row)?.lastPathComponent as? DefaultMutableTreeNode
      if (node?.userObject !in collapsed) tree.expandRow(row)
      row++
    }
    selection?.let { tree.selectionPath = TreePath(it.path) }
  }

  override fun uiDataSnapshot(sink: DataSink) {
    sink.set(TARGET_SELECTION, selected)
    sink.set(CARGO_ROOT, directory)
    sink.set(PlatformDataKeys.TREE_EXPANDER, expander)
  }

  override fun dispose() {
    updates.cancel()
  }
}

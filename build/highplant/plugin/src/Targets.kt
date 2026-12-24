// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DataKey
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorOpenRequest
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import java.awt.BorderLayout
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.DefaultListModel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val TARGET_SELECTION = DataKey.create<StateFlow<NativeTarget?>>("highplant.native.targetSelection")

internal class TargetWindow : ToolWindowFactory, DumbAware {
  override suspend fun isApplicableAsync(project: Project): Boolean {
    val root = project.basePath ?: return false
    if (rust) return true
    return withContext(Dispatchers.IO) {
      Files.isRegularFile(Path.of(root, "CMakeLists.txt"))
    }
  }

  override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
    val panel = if (rust) CargoPanel(project) else TargetPanel(project)
    val content = ContentFactory.getInstance().createContent(panel, if (rust) "" else Text.msg("targets.title"), false)
    content.setDisposer(panel)
    toolWindow.contentManager.addContent(content)
  }
}

internal abstract class NativePanel : JPanel(BorderLayout()), UiDataProvider, Disposable

private class TargetPanel(project: Project) : NativePanel() {
  private val items = DefaultListModel<NativeTarget>()
  private val targets = JBList(items)
  private val selection = MutableStateFlow<NativeTarget?>(null)
  private val updates: Job

  init {
    val tasks = project.service<NativeTasks>()
    val manager = ActionManager.getInstance()
    val commands = listOf("Reload", "Build", "Run", "Debug", "Test", "Options")
    val actions = commands.map { requireNotNull(manager.getAction("Highplant.$it")) }
    val bar = manager.createActionToolbar("Highplant.Targets", DefaultActionGroup(actions), true)
    bar.targetComponent = targets
    add(bar.component, BorderLayout.NORTH)
    targets.selectionMode = ListSelectionModel.SINGLE_SELECTION
    targets.addListSelectionListener { selection.value = targets.selectedValue }
    targets.toolTipText = Text.msg("targets.info")
    targets.cellRenderer = object : ColoredListCellRenderer<NativeTarget>() {
      override fun customizeCellRenderer(list: JList<out NativeTarget>, value: NativeTarget, index: Int, selected: Boolean,
                                         hasFocus: Boolean) {
        icon = if (value.runnable) AllIcons.Actions.Execute else AllIcons.Nodes.Module
        append(value.name)
        val details = listOfNotNull(value.packageName?.takeUnless { it == value.name }, value.kind.lowercase()).joinToString(" · ")
        append("  " + details, SimpleTextAttributes.GRAYED_ATTRIBUTES)
      }
    }
    object : DoubleClickListener() {
      override fun onDoubleClick(event: MouseEvent): Boolean {
        val index = targets.locationToIndex(event.point)
        if (index < 0 || !targets.getCellBounds(index, index).contains(event.point)) return false
        val path = items[index].source ?: return false
        tasks.scope.launch {
          val file = withContext(Dispatchers.IO) { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path) }
          if (file != null) FileEditorManager.getInstance(project).openFile(file, FileEditorOpenRequest.withFocus(true))
        }
        return true
      }
    }.installOn(targets)
    add(JBScrollPane(targets), BorderLayout.CENTER)
    updates = tasks.scope.launch(Dispatchers.EDT) {
      tasks.targets.collect { list ->
        val selected = targets.selectedValue
        targets.emptyText.setText(list.message)
        items.clear()
        items.addAll(list.items.sortedWith(compareBy({ it.packageName }, { it.name })))
        if (selected != null) targets.setSelectedValue(selected, true)
      }
    }
  }

  override fun uiDataSnapshot(sink: DataSink) {
    sink.set(TARGET_SELECTION, selection)
  }

  override fun dispose() {
    updates.cancel()
  }
}

// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.intellij.execution.RunManager
import com.intellij.icons.AllIcons
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ex.ComboBoxAction
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.ListPopup
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import java.nio.file.Path
import javax.swing.JComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

private const val WIDGET_ID = "Highplant.RustTarget"

private fun Project.cargoConfiguration(): NativeConfiguration? {
  val selected = RunManager.getInstance(this).selectedConfiguration?.configuration as? NativeConfiguration ?: return null
  return selected.takeIf { it.options.command.isNullOrBlank() }
}

private fun NativeConfiguration.workspace(): CargoWorkspace? {
  val manifest = options.manifest.orEmpty().ifBlank { "Cargo.toml" }
  return project.service<CargoProject>().workspaces.value.firstOrNull { manifestPath(project, it.root) == manifest }
}

private fun CargoWorkspace.buildTarget(options: NativeOptions?): String =
  options?.targetTriple.orEmpty().ifBlank { platform.defaultTarget }.ifBlank { Text.msg("cargo.platform.auto") }

internal fun CargoWorkspace?.profiles(): List<String> =
  (listOf("", "dev", "release", "test", "bench") + this?.platform?.profiles.orEmpty()).distinct()

internal class CargoProfileAction : ComboBoxAction(), DumbAware {
  override fun getActionUpdateThread() = ActionUpdateThread.BGT

  override fun update(e: AnActionEvent) {
    val config = e.project?.cargoConfiguration()
    val workspace = config?.workspace()
    e.presentation.isEnabledAndVisible = workspace != null
    if (workspace == null) return
    val profile = config.options.profile.orEmpty().ifBlank { Text.msg("cargo.profile.default") }
    val target = workspace.buildTarget(config.options)
    e.presentation.setText(profile + " · " + target.substringBefore('-'), false)
    e.presentation.description = Text.msg("cargo.profile.description", config.name, profile, target)
  }

  override fun createPopupActionGroup(button: JComponent, context: DataContext): DefaultActionGroup {
    val config = CommonDataKeys.PROJECT.getData(context)?.cargoConfiguration() ?: return DefaultActionGroup()
    val actions = DefaultActionGroup()
    val current = config.options.profile.orEmpty()
    for (name in (config.workspace().profiles() + current).distinct()) {
      val label = name.ifEmpty { Text.msg("cargo.profile.default") }
      val icon = if (current == name) AllIcons.Actions.Checked else null
      actions.add(object : DumbAwareAction(label, null, icon) {
        override fun actionPerformed(e: AnActionEvent) {
          if (config.project.cargoConfiguration() === config) config.options.profile = name
        }
      })
    }
    return actions
  }
}

internal fun analysisPopup(project: Project, root: Path): ListPopup? {
  val cargo = project.service<CargoProject>()
  val workspace = cargo.workspace(root) ?: return null
  return workspace.targetPopup(cargo.analysisTarget(root), Text.msg("cargo.analysis.title", workspace.name)) {
    if (!project.isDisposed) cargo.selectAnalysisTarget(root, it)
  }
}

internal fun CargoWorkspace.targetPopup(current: String, title: String, select: (String) -> Unit): ListPopup {
  val rust = platform.rust
  val values = buildSet {
    add("")
    add(current)
    addAll(platform.targets)
    if (rust != null) {
      add(rust.host)
      addAll(rust.installed)
      addAll(rust.supported)
    }
  }.toList()
  val step = object : BaseListPopupStep<String>(title, values) {
    override fun isSpeedSearchEnabled() = true

    override fun getIconFor(value: String) = if (value == current) AllIcons.Actions.Checked else null

    override fun getTextFor(value: String): String = when {
      value.isEmpty() -> Text.msg("cargo.analysis.default", buildTarget(null))
      value == rust?.host -> Text.msg("cargo.analysis.host", value)
      rust != null && value in rust.installed -> Text.msg("cargo.analysis.installed", value)
      else -> value
    }

    override fun onChosen(value: String, finalChoice: Boolean): PopupStep<*>? = doFinalStep { select(value) }
  }
  step.defaultOptionIndex = values.indexOf(current)
  return JBPopupFactory.getInstance().createListPopup(step)
}

internal class CargoAnalysisAction : CargoAction() {
  override fun perform(project: Project, cargo: CargoProject, event: AnActionEvent) {
    val file = event.getData(CommonDataKeys.VIRTUAL_FILE)?.takeIf { it.isInLocalFileSystem }
    val root = event.getData(CARGO_ROOT)?.value ?: cargo.projectRoot(file?.toNioPath()) ?: return
    analysisPopup(project, root)?.showInBestPositionFor(event.dataContext)
  }
}

internal class RustTargetWidgetFactory : StatusBarWidgetFactory {
  override fun getId() = WIDGET_ID
  override fun getDisplayName() = Text.msg("action.Highplant.AnalysisTarget.text")
  override fun createWidget(project: Project, scope: CoroutineScope): StatusBarWidget = RustTargetWidget(project, scope)
}

private class RustTargetWidget(private val project: Project, private val scope: CoroutineScope) :
  StatusBarWidget, StatusBarWidget.MultipleTextValuesPresentation {
  private val cargo = project.service<CargoProject>()
  private var root: Path? = null

  override fun ID() = WIDGET_ID
  override fun getPresentation() = this

  override fun install(statusBar: StatusBar) {
    fun update() {
      if (project.isDisposed) return
      val file = FileEditorManager.getInstance(project).selectedFiles.firstOrNull { it.isInLocalFileSystem }
      root = cargo.projectRoot(file?.toNioPath())
      statusBar.updateWidget(ID())
    }
    project.messageBus.connect(scope).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
      override fun selectionChanged(event: FileEditorManagerEvent) = update()
    })
    scope.launch(Dispatchers.EDT) {
      combine(cargo.workspaces, cargo.analysisTargets) { _, _ -> Unit }.collect { update() }
    }
  }

  override fun getSelectedValue(): String? {
    val workspace = cargo.workspace(root) ?: return null
    val target = cargo.analysisTarget(workspace.root).ifBlank { workspace.buildTarget(null) }
    return Text.msg("cargo.analysis.label", target)
  }

  override fun getTooltipText(): String {
    val workspace = cargo.workspace(root) ?: return Text.msg("cargo.unlinked")
    val config = project.cargoConfiguration()
    val build = config?.workspace() ?: workspace
    val analysis = cargo.analysisTarget(workspace.root).ifBlank { workspace.buildTarget(null) }
    return Text.msg("cargo.analysis.tooltip", workspace.name, analysis, build.name, build.buildTarget(config?.options))
  }

  override fun getPopup(): ListPopup? {
    if (!TrustedProjects.isProjectTrusted(project)) return null
    return root?.let { analysisPopup(project, it) }
  }
}

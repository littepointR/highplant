// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.CheckBoxList
import com.intellij.ui.TextFieldWithHistory
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.execution.ParametersListUtil
import com.intellij.util.ui.JBUI
import java.nio.file.Path
import javax.swing.JComponent

internal abstract class CargoAction : DumbAwareAction() {
  override fun getActionUpdateThread() = ActionUpdateThread.BGT

  override fun update(e: AnActionEvent) {
    val project = e.project
    e.presentation.isEnabled = project?.basePath != null && TrustedProjects.isProjectTrusted(project)
  }

  final override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    if (project.basePath == null || !TrustedProjects.isProjectTrusted(project)) return
    perform(project, project.service<CargoProject>(), e)
  }

  protected abstract fun perform(project: Project, cargo: CargoProject, event: AnActionEvent)
}

internal class RefreshCargoAction : CargoAction() {
  override fun perform(project: Project, cargo: CargoProject, event: AnActionEvent) {
    FileDocumentManager.getInstance().saveAllDocuments()
    cargo.refreshToolchain(false)
    restart(project)
  }
}

internal class AttachCargoAction : CargoAction() {
  override fun perform(project: Project, cargo: CargoProject, event: AnActionEvent) {
    fun attach(file: VirtualFile) {
      if (project.isDisposed || !file.isInLocalFileSystem || file.name != "Cargo.toml" || file.isDirectory) return
      val directory = file.toNioPath().parent ?: return
      if (!directory.startsWith(Path.of(requireNotNull(project.basePath)))) {
        val answer = Messages.showYesNoDialog(project, Text.msg("cargo.trust", directory),
                                              Text.msg("cargo.attach"), Messages.getQuestionIcon())
        if (answer != Messages.YES) return
      }
      if (!cargo.attach(directory)) Messages.showInfoMessage(project, Text.msg("cargo.exists"), Text.msg("cargo.attach"))
    }
    val current = event.getData(CommonDataKeys.VIRTUAL_FILE)?.takeIf { it.isInLocalFileSystem }
    if (event.place != "Highplant.Cargo" && current?.name == "Cargo.toml") return attach(current)
    val chooser = FileChooserDescriptorFactory.createSingleFileDescriptor("toml")
      .withTitle(Text.msg("cargo.attach")).withFileFilter { it.name == "Cargo.toml" }
    FileChooser.chooseFile(chooser, project, current) { attach(it) }
  }
}

internal class DetachCargoAction : CargoAction() {
  override fun update(e: AnActionEvent) {
    super.update(e)
    e.presentation.isEnabled = e.presentation.isEnabled && e.getData(CARGO_ROOT)?.value != null
  }

  override fun perform(project: Project, cargo: CargoProject, event: AnActionEvent) {
    val root = event.getData(CARGO_ROOT)?.value ?: return
    val answer = Messages.showYesNoDialog(project, Text.msg("cargo.detach", root), Text.msg("action.Highplant.Detach.text"),
                                          Messages.getQuestionIcon())
    if (answer == Messages.YES) cargo.detach(root)
  }
}

internal class CargoCommandAction : CargoAction() {
  override fun perform(project: Project, cargo: CargoProject, event: AnActionEvent) {
    val projects = cargo.workspaces.value
    if (projects.isEmpty()) {
      Messages.showInfoMessage(project, Text.msg("cargo.unlinked"), Text.msg("cargo.command"))
      return
    }
    val current = event.getData(CommonDataKeys.VIRTUAL_FILE)?.takeIf { it.isInLocalFileSystem }
    val root = event.getData(CARGO_ROOT)?.value ?: cargo.projectRoot(current?.toNioPath())
    val paths = ComboBox(projects.map { it.root.toString() }.toTypedArray())
    paths.selectedIndex = projects.indexOfFirst { it.root == root }.coerceAtLeast(0)
    val entry = TextFieldWithHistory()
    entry.setHistory(listOf("check", "check --workspace", "build", "build --release", "run", "test", "clippy", "fmt", "clean"))
    entry.text = "check"
    fun args(): List<String> {
      val words = ParametersListUtil.parse(entry.text.trim())
      return if (words.firstOrNull() == "cargo") words.drop(1) else words
    }
    val dialog = object : DialogWrapper(project) {
      init {
        title = Text.msg("cargo.command")
        setOKButtonText(Text.msg("cargo.command.run"))
        init()
      }

      override fun createCenterPanel() = panel {
        row(Text.msg("cargo.root")) { cell(paths).align(AlignX.FILL) }
        row(Text.msg("cargo.command.label")) { cell(entry).align(AlignX.FILL) }
        row { comment(Text.msg("cargo.command.example")) }
      }.apply { preferredSize = JBUI.size(530, preferredSize.height) }

      override fun getPreferredFocusedComponent() = entry.editor.editorComponent as JComponent
      override fun doValidate() = if (args().isEmpty()) ValidationInfo(Text.msg("cargo.command.invalid"), entry) else null
    }
    if (!dialog.showAndGet()) return
    val selected = projects.getOrNull(paths.selectedIndex) ?: return
    FileDocumentManager.getInstance().saveAllDocuments()
    val plan = BuildPlan(selected.root, null, Settings.load(project), Task.BUILD, command = args())
    startTask(project, plan, Text.msg("cargo.command"))
  }
}

internal class CargoFeaturesAction : CargoAction() {
  override fun perform(project: Project, cargo: CargoProject, event: AnActionEvent) {
    val target = event.getData(TARGET_SELECTION)?.value
    val file = event.getData(CommonDataKeys.VIRTUAL_FILE)?.takeIf { it.isInLocalFileSystem }
    val member = file?.let { cargo.features.value.forFile(it.toNioPath()) }?.pkg
    val root = event.getData(CARGO_ROOT)?.value ?: member?.root
    showCargoFeatures(project, root, target?.packageName ?: member?.takeIf { it.root == root }?.name)
  }
}

internal fun showCargoFeatures(project: Project, root: Path? = null, packageName: String? = null) {
  if (!TrustedProjects.isProjectTrusted(project)) return
  val cargo = project.service<CargoProject>()
  var state = cargo.features.value
  if (state.members.isEmpty()) {
    Messages.showInfoMessage(project, Text.msg("rust.features.unavailable"), Text.msg("cargo.features.title"))
    return
  }
  val names = state.packages.groupingBy { it.name }.eachCount()
  val packages = ComboBox(state.packages.map {
    if (names[it.name] == 1) it.name else it.name + " · " + it.directory
  }.toTypedArray())
  val selectedPackage = state.packages.firstOrNull { it.root == root && it.name == packageName }
                        ?: state.packages.firstOrNull { it.root == root && it.directory == root }
                        ?: state.packages.firstOrNull { it.root == root }
  packages.selectedIndex = state.packages.indexOf(selectedPackage).coerceAtLeast(0)
  val features = CheckBoxList<String>()
  features.emptyText.setText(Text.msg("rust.features.empty"))
  features.accessibleContext.accessibleName = Text.msg("rust.features")

  fun render() {
    val index = features.selectedIndex
    features.clear()
    val member = state.members.getOrNull(packages.selectedIndex) ?: return
    for (name in member.pkg.definitions.keys.sortedWith(compareBy({ it != "default" }, { it }))) {
      val parent = member.implied[name]
      val text = if (parent == null) name else Text.msg("rust.features.implied", name, parent)
      features.addItem(name, text, member.enabled(name))
      if (parent != null) features.model.getElementAt(features.model.size - 1).isEnabled = false
    }
    if (index in 0 until features.model.size) features.selectedIndex = index
  }

  features.setCheckBoxListListener { index, _ ->
    val pkg = state.packages.getOrNull(packages.selectedIndex) ?: return@setCheckBoxListListener
    val feature = features.getItemAt(index) ?: return@setCheckBoxListListener
    state = state.toggle(pkg.directory, feature)
    render()
  }
  packages.addActionListener { render() }
  render()
  val dialog = object : DialogWrapper(project) {
    init {
      title = Text.msg("cargo.features.title")
      init()
    }

    override fun createCenterPanel() = panel {
      row(Text.msg("rust.features.package")) { cell(packages).align(AlignX.FILL) }
      row { cell(JBScrollPane(features).apply { preferredSize = JBUI.size(420, 245) }).align(Align.FILL) }.resizableRow()
      row {
        link(Text.msg("rust.features.reset")) {
          state = CargoFeatures(state.packages)
          render()
        }
      }
      row { comment(Text.msg("cargo.features.info")) }
    }
    override fun getPreferredFocusedComponent() = features
  }
  if (dialog.showAndGet()) cargo.applyFeatures(state)
}

// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.launchOnShow
import java.nio.file.Path
import javax.swing.JTextField
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

internal class RustConfigurable(private val project: Project) : BoundConfigurable(Text.msg("settings.rust")) {
  override fun createPanel(): DialogPanel {
    val auto = Text.msg("rust.sdk.automatic")
    val custom = Text.msg("rust.sdk.custom")
    val choice = ComboBox(arrayOf(auto, custom))
    val directory = JBTextField(25)
    val location = TextFieldWithBrowseButton(directory)
    location.addBrowseFolderListener(project, FileChooserDescriptorFactory.createSingleFolderDescriptor())
    val target = JTextField(24)
    val args = JTextField(24)
    val edition = ComboBox(Settings.editions.toTypedArray()).apply { name = "rustEdition" }
    val compiler = JBLabel()
    val cargo = JBLabel()
    val components = JBLabel()
    val sources = JBLabel()
    val hints = RustHint.entries.associateWith { JBCheckBox(Text.msg("rust.hints." + it.name.lowercase())) }
    val requests = MutableStateFlow(0)
    var installed = mapOf<String, Path>()
    var initial = Settings.load(project)

    fun select(tools: String) {
      val bin = absoluteDirectory(tools)
      val known = installed.entries.firstOrNull { it.value.resolve("bin") == bin }?.key
      choice.selectedItem = if (tools.isBlank()) auto else known ?: custom
      location.text = tools
      location.isEnabled = choice.selectedItem == custom
      requests.value++
    }

    fun resetFields() {
      initial = Settings.load(project)
      select(initial.tools)
      target.text = initial.target
      args.text = initial.args
      edition.selectedItem = initial.edition
      hints.forEach { (option, field) -> field.isSelected = option.enabled(project) }
    }

    choice.addActionListener {
      val selection = choice.selectedItem
      location.isEnabled = selection == custom
      if (selection != custom) {
        location.text = installed[selection]?.resolve("bin")?.toString().orEmpty()
      }
      requests.value++
    }

    fun update() {
      val tools = if (choice.selectedItem == auto) "" else {
        val entered = absoluteDirectory(location.text) ?: throw ConfigurationException(Text.msg("settings.absolute"))
        rustBin(entered)?.toString() ?: throw ConfigurationException(Text.msg("rust.sdk.path"))
      }
      val settings = initial.copy(tools = tools, target = target.text.trim(), args = args.text, edition = edition.selectedItem as String)
      val newTools = initial.tools != settings.tools
      val newHints = hints.any { (option, field) -> field.isSelected != option.enabled(project) }
      hints.forEach { (option, field) -> option.save(project, field.isSelected) }
      settings.save(project)
      if (newTools) project.service<CargoProject>().refreshToolchain(true)
      if (newTools || newHints) restart(project)
      resetFields()
    }

    resetFields()
    val page = panel {
      group(Text.msg("rust.sdk")) {
        row(Text.msg("rust.sdk.select")) {
          cell(choice).align(AlignX.FILL)
          button(Text.msg("rust.sdk.refresh")) { requests.value++ }
        }
        row(Text.msg("rust.sdk.location")) { cell(location).align(AlignX.FILL) }
        row(Text.msg("rust.sdk.version")) { cell(compiler) }
        row(Text.msg("workspace.tool")) { cell(cargo) }
        row(Text.msg("rust.sdk.components")) { cell(components) }
        row(Text.msg("rust.sdk.sources")) { cell(sources) }
        row { comment(Text.msg("rust.sdk.rustup")) }
        row { browserLink(Text.msg("rust.sdk.download"), "https://rustup.rs/") }
      }
      group(Text.msg("rust.hints")) {
        hints.values.forEach { field -> row { cell(field) } }
      }
      group(Text.msg("rust.run")) {
        row(Text.msg("settings.bin")) { cell(target).align(AlignX.FILL) }
        row(Text.msg("settings.args")) { cell(args).align(AlignX.FILL) }
        row(Text.msg("rust.edition")) { cell(edition) }
        row { link(Text.msg("rust.features.configure")) { showCargoFeatures(project) } }
      }
      onApply { update() }
      onReset { resetFields() }
      onIsModified {
        initial.tools != location.text.trim() || initial.target != target.text.trim() || initial.args != args.text ||
        initial.edition != edition.selectedItem || hints.any { (option, field) -> field.isSelected != option.enabled(project) }
      }
    }

    page.launchOnShow("Rust toolchain detection") {
      requests.collectLatest {
        val root = project.basePath?.let(Path::of)
        if (root == null || !TrustedProjects.isProjectTrusted(project)) {
          compiler.text = Text.msg("workspace.trust")
          return@collectLatest
        }
        compiler.text = Text.msg("rust.sdk.detect")
        val directories = withContext(Dispatchers.IO) { installedToolchains().associateBy { it.fileName.toString() } }
        if (directories != installed) {
          val tools = location.text
          installed.keys.forEach { choice.removeItem(it) }
          installed = directories
          installed.keys.forEach { choice.insertItemAt(it, choice.itemCount - 1) }
          select(tools)
          return@collectLatest
        }
        val automatic = choice.selectedItem == auto
        val path = location.text
        val result = runInterruptible(Dispatchers.IO) {
          val tools = if (automatic) "" else absoluteDirectory(path)?.let(::rustBin)?.toString() ?: return@runInterruptible null
          RustInstallation.detect(root, Settings(tools = tools))
        }
        val missing = Text.msg("rust.sdk.none")
        compiler.text = result?.compiler ?: Text.msg("rust.missing")
        cargo.text = result?.cargo ?: missing
        components.text = result?.components?.joinToString()?.ifBlank { missing } ?: missing
        sources.text = result?.source?.let { "…/" + result.home.relativize(it).toString().replace('\\', '/') } ?: missing
        sources.toolTipText = result?.source?.toString()
        directory.toolTipText = result?.home?.toString()
        directory.emptyText.text = result?.home?.toString().orEmpty()
      }
    }
    return page
  }
}

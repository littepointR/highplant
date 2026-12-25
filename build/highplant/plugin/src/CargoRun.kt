// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.intellij.execution.ExecutionException
import com.intellij.openapi.components.service
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.io.FileUtil
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.execution.ParametersListUtil
import java.nio.file.Path
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent

internal data class CargoRun(
  val features: String = "",
  val noDefaults: Boolean = false,
  val triple: String = "",
  val remote: String = "",
  val profile: String = "",
  val extra: List<String> = emptyList(),
  val tests: Boolean = false,
  val testNames: List<String> = emptyList(),
  val addedFeatures: List<String> = emptyList(),
) {
  private val names get() = features.split(',', ' ').filter { it.isNotBlank() }

  fun forTarget(target: NativeTarget, pkg: CargoPackage?, addRequired: Boolean): CargoRun {
    if (target.requiredFeatures.isEmpty() || "--all-features" in extra) return this
    val selected = names.mapTo(mutableSetOf()) { it.removePrefix("${target.packageName}/") }
    val member = pkg?.let {
      val overrides = selected.mapTo(mutableSetOf()) { name -> it.id(name) }
      if (noDefaults && "default" !in selected) overrides.add(it.id("default")) else overrides.remove(it.id("default"))
      PackageFeatures(it, overrides).also { member -> PackageFeatures.resolve(listOf(member), emptyMap()) }
    }
    val missing = target.requiredFeatures.filterNot { it in selected || member?.enabled(it) == true }
    if (noDefaults && "default" in missing) throw ExecutionException(Text.msg("cargo.required.defaults", target.name))
    if (!addRequired && missing.isNotEmpty()) {
      throw ExecutionException(Text.msg("cargo.required.missing", target.name, missing.joinToString()))
    }
    return copy(addedFeatures = missing)
  }

  fun appendTo(command: MutableList<String>) {
    if (triple.isNotBlank()) command.add("--target=$triple")
    if (noDefaults) command.add("--no-default-features")
    val enabled = (names + addedFeatures).distinct()
    if (enabled.isNotEmpty()) command.add("--features=" + enabled.joinToString(","))
    if (profile == "release") command.add("--release")
    else if (profile.isNotEmpty()) command.add("--profile=$profile")
    command.addAll(extra)
  }
}

private val profileName = Regex("[A-Za-z0-9_][A-Za-z0-9_-]*")
private val optionsWithValue = setOf("-j", "--jobs", "--target-dir", "--color", "--artifact-dir")
private val switches = setOf("--offline", "--locked", "--frozen", "--all-features", "--keep-going", "--ignore-rust-version",
                             "--quiet", "-q", "-v", "-vv", "--verbose", "--timings", "--future-incompat-report")

private fun validateBuildOptions(profile: String, arguments: List<String>): String? {
  if (profile.isNotEmpty() && !profileName.matches(profile)) return Text.msg("cargo.run.profile.invalid")
  var index = 0
  while (index < arguments.size) {
    val arg = arguments[index++]
    if (arg in switches || arg.startsWith("-j") && arg.drop(2).toIntOrNull() != null) continue
    if (arg.substringBefore('=') in optionsWithValue) {
      if ('=' in arg && arg.substringAfter('=').isNotBlank()) continue
      if ('=' !in arg && arguments.getOrNull(index)?.let { it.isNotBlank() && !it.startsWith('-') } == true) {
        index++
        continue
      }
    }
    return Text.msg("cargo.run.argument.invalid", arg)
  }
  return null
}

internal fun cargoCommand(text: String): List<String> {
  val words = ParametersListUtil.parse(text.trim())
  return if (words.firstOrNull() == "cargo") words.drop(1) else words
}

internal fun manifestPath(project: Project, root: Path): String {
  val base = project.basePath?.let(Path::of)
  val directory = if (base != null && root.startsWith(base)) base.relativize(root) else root
  return FileUtil.toSystemIndependentName(directory.resolve("Cargo.toml").toString())
}

private fun CargoProject.targets(root: Path): List<NativeTarget> =
  workspace(root)?.targets.orEmpty()

internal fun CargoProject.targetPlan(
  root: Path,
  settings: Settings,
  task: Task,
  focus: NativeTarget?,
  run: CargoRun = CargoRun(),
  addRequired: Boolean = true,
): BuildPlan {
  val workspace = workspace(root)
  if (root !in configuredRoots()) throw ExecutionException(Text.msg("cargo.unlinked"))
  if (workspace?.error != null) throw ExecutionException(Text.msg("cargo.reload.blocked", workspace.name, workspace.error))
  if (focus != null && workspace?.targets?.contains(focus) != true) throw ExecutionException(Text.msg("cargo.target.stale"))
  val pkg = workspace?.packages?.firstOrNull { it.name == focus?.packageName }
  val testing = task == Task.TEST || run.tests || (task in setOf(Task.RUN, Task.DEBUG) && focus?.runnable == false)
  val options = if (focus == null) run else run.forTarget(focus, pkg, addRequired)
  val defaults = if (testing && !run.tests) settings.copy(args = "") else settings
  val plan = BuildPlan(root, null, defaults, task, focus, cargoRun = options.copy(tests = testing))
  if (!plan.cargo) throw ExecutionException(Text.msg("cargo.target.stale"))
  return plan
}

internal fun cargoPlan(project: Project, options: NativeOptions, defaults: Settings, task: Task): BuildPlan {
  val cargo = project.service<CargoProject>()
  val manifest = options.manifest.orEmpty().ifBlank { "Cargo.toml" }
  val root = cargo.configuredRoots().firstOrNull { manifestPath(project, it) == manifest }
             ?: throw ExecutionException(Text.msg("cargo.run.detached", manifest))
  if (!options.command.isNullOrBlank()) {
    if (task == Task.DEBUG) throw ExecutionException(Text.msg("cargo.command.debug"))
    val command = if (task == Task.RUN) cargoCommand(options.command.orEmpty()) else null
    return BuildPlan(root, null, defaults.copy(target = "", args = ""), Task.BUILD, command = command)
  }
  val binary = options.target.orEmpty().ifBlank { if (!options.tests && manifest == "Cargo.toml") defaults.target else "" }
  val kind = options.kind.orEmpty().ifBlank { "bin" }
  val pkg = options.packageName?.takeIf { it.isNotBlank() }
  val focus = if (binary.isBlank()) null else {
    cargo.targets(root).singleOrNull { it.name == binary && it.kind == kind && (pkg == null || it.packageName == pkg) }
    ?: throw ExecutionException(Text.msg("cargo.run.missing", binary, manifest))
  }
  val profile = options.profile.orEmpty().trim()
  val extra = ParametersListUtil.parse(options.cargoArguments.orEmpty())
  validateBuildOptions(profile, extra)?.let { throw ExecutionException(it) }
  val tests = options.tests || focus?.runnable == false
  val args = options.arguments.orEmpty().ifBlank { if (tests) "" else defaults.args }
  val names = if (tests) options.testName.orEmpty().lines().filter { it.isNotBlank() } else emptyList()
  val run = CargoRun(options.features.orEmpty(), options.noDefaultFeatures, options.targetTriple.orEmpty(), options.remoteAddress.orEmpty(),
                     profile, extra, tests, names)
  if (task == Task.DEBUG && !validDebugAddress(run.remote)) throw ExecutionException(Text.msg("cargo.remote.invalid"))
  return cargo.targetPlan(root, defaults.copy(target = "", args = args), task, focus, run, options.addRequiredFeatures)
}

internal class CargoCommandEditor(private val project: Project) : SettingsEditor<NativeConfiguration>() {
  private val manifests = ComboBox<String>().apply { name = "manifest" }
  private val command = JBTextField(40).apply { name = "command" }

  override fun resetEditorFrom(config: NativeConfiguration) {
    val paths = project.service<CargoProject>().configuredRoots().map { manifestPath(project, it) }
    val saved = config.options.manifest.orEmpty()
    manifests.model = DefaultComboBoxModel((paths + saved).distinct().toTypedArray())
    manifests.selectedItem = saved
    command.text = config.options.command.orEmpty()
  }

  override fun applyEditorTo(config: NativeConfiguration) {
    if (cargoCommand(command.text).isEmpty()) throw ConfigurationException(Text.msg("cargo.command.invalid"))
    config.options.manifest = manifests.selectedItem as? String ?: throw ConfigurationException(Text.msg("cargo.unlinked"))
    config.options.command = command.text.trim()
  }

  override fun createEditor(): JComponent = cargoCommandPanel(Text.msg("cargo.run.manifest"), manifests, command)
}

internal fun cargoCommandPanel(label: String, roots: ComboBox<String>, command: JComponent) = panel {
  row(label) { cell(roots).align(AlignX.FILL) }
  row(Text.msg("cargo.command.label")) { cell(command).align(AlignX.FILL) }
  row { comment(Text.msg("cargo.command.example")) }
}

private data class CargoChoice(val pkg: String?, val kind: String, val name: String, val required: List<String> = emptyList()) {
  override fun toString(): String {
    if (name.isEmpty()) return Text.msg("cargo.run.default")
    return listOfNotNull(pkg, kind, name).joinToString(" · ")
  }
}

internal class CargoRunEditor(private val project: Project) : SettingsEditor<NativeConfiguration>() {
  private val cargo = project.service<CargoProject>()
  private val manifests = ComboBox<String>().apply { name = "manifest" }
  private val targets = ComboBox<CargoChoice>().apply { name = "target" }
  private val arguments = JBTextField(32).apply { name = "arguments" }
  private val cargoArguments = JBTextField(32).apply {
    name = "cargoArguments"
    emptyText.text = Text.msg("cargo.run.arguments.example")
  }
  private val profile = ComboBox<String>().apply {
    name = "profile"
    isEditable = true
  }
  private val required = JBCheckBox().apply { name = "addRequiredFeatures" }
  private val tests = JBCheckBox(Text.msg("cargo.run.tests")).apply { name = "tests" }
  private val testName = JBTextField(24).apply {
    name = "testName"
    emptyText.text = Text.msg("cargo.run.tests.example")
  }
  private val features = JBTextField(32).apply { name = "features" }
  private val noDefaults = JBCheckBox(Text.msg("cargo.run.no.defaults")).apply { name = "noDefaultFeatures" }
  private val triple = JBTextField(32).apply { name = "targetTriple" }
  private val remote = JBTextField(32).apply { name = "remoteAddress" }
  private var current: CargoChoice? = null
  private var workspace: CargoWorkspace? = null

  init {
    manifests.addActionListener { refreshTargets(null) }
    targets.addActionListener { updateTarget() }
    tests.addItemListener { testName.isEnabled = tests.isSelected }
  }

  private fun updateTarget() {
    val choice = targets.selectedItem as? CargoChoice ?: return
    if (current != choice) {
      testName.text = ""
      if (!tests.isEnabled) tests.isSelected = false
      current = choice
    }
    required.isVisible = choice.required.isNotEmpty()
    required.text = Text.msg("cargo.required.add", choice.required.joinToString())
    tests.isEnabled = choice.kind in setOf("bin", "example")
    if (!tests.isEnabled) tests.isSelected = true
    testName.isEnabled = tests.isSelected
  }

  private fun refreshTargets(saved: CargoChoice?) {
    val root = cargo.configuredRoots().firstOrNull { manifestPath(project, it) == manifests.selectedItem }
    workspace = cargo.workspace(root)
    val mode = profile.editor.item
    profile.model = DefaultComboBoxModel(workspace.profiles().toTypedArray())
    profile.selectedItem = mode ?: ""
    triple.emptyText.text = workspace?.platform?.defaultTarget.orEmpty()
    val choices = mutableListOf(CargoChoice(null, "bin", ""))
    if (root != null) {
      choices.addAll(cargo.targets(root).map { CargoChoice(it.packageName, it.kind, it.name, it.requiredFeatures) })
    }
    val selected = if (saved == null || saved.name.isEmpty()) choices.first() else {
      choices.singleOrNull { it.kind == saved.kind && it.name == saved.name && (saved.pkg == null || it.pkg == saved.pkg) }
      ?: saved.also { choices.add(it) }
    }
    targets.model = DefaultComboBoxModel(choices.toTypedArray())
    targets.selectedItem = selected
    updateTarget()
  }

  override fun resetEditorFrom(config: NativeConfiguration) {
    val options = config.options
    val paths = cargo.configuredRoots().map { manifestPath(project, it) }
    val saved = options.manifest.orEmpty().ifBlank { "Cargo.toml" }
    manifests.model = DefaultComboBoxModel((paths + saved).distinct().toTypedArray())
    manifests.selectedItem = saved
    refreshTargets(CargoChoice(options.packageName?.takeIf { it.isNotBlank() }, options.kind.orEmpty().ifBlank { "bin" },
                              options.target.orEmpty()))
    arguments.text = options.arguments.orEmpty()
    cargoArguments.text = options.cargoArguments.orEmpty()
    profile.selectedItem = options.profile.orEmpty()
    required.isSelected = options.addRequiredFeatures
    tests.isSelected = options.tests || !tests.isEnabled
    testName.text = options.testName.orEmpty().lines().joinToString(", ")
    features.text = options.features.orEmpty()
    noDefaults.isSelected = options.noDefaultFeatures
    triple.text = options.targetTriple.orEmpty()
    remote.text = options.remoteAddress.orEmpty()
  }

  override fun applyEditorTo(config: NativeConfiguration) {
    val manifest = manifests.selectedItem as? String ?: throw ConfigurationException(Text.msg("cargo.unlinked"))
    val target = targets.selectedItem as? CargoChoice ?: throw ConfigurationException(Text.msg("cargo.unlinked"))
    val address = remote.text.trim()
    if (!validDebugAddress(address)) throw ConfigurationException(Text.msg("cargo.remote.invalid"))
    val mode = profile.editor.item?.toString().orEmpty().trim()
    validateBuildOptions(mode, ParametersListUtil.parse(cargoArguments.text))?.let { throw ConfigurationException(it) }
    val options = config.options
    options.manifest = manifest
    options.packageName = target.pkg
    options.kind = target.kind
    options.target = target.name
    options.arguments = arguments.text
    options.cargoArguments = cargoArguments.text.trim()
    options.profile = mode
    options.addRequiredFeatures = required.isSelected
    options.tests = tests.isSelected
    options.testName = if (tests.isSelected) {
      testName.text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
    }
    else null
    options.features = features.text.trim()
    options.noDefaultFeatures = noDefaults.isSelected
    options.targetTriple = triple.text.trim()
    options.remoteAddress = address
  }

  override fun createEditor(): JComponent = panel {
    row(Text.msg("cargo.run.manifest")) { cell(manifests).align(AlignX.FILL) }
    row(Text.msg("cargo.run.target")) { cell(targets).align(AlignX.FILL) }
    row(Text.msg("cargo.run.profile")) {
      cell(profile).align(AlignX.FILL).resizableColumn()
      contextHelp(Text.msg("cargo.run.profile.help"))
    }
    row(Text.msg("cargo.run.triple")) {
      cell(triple).align(AlignX.FILL).resizableColumn()
      button(Text.msg("cargo.run.choose.target")) {
        workspace?.targetPopup(triple.text.trim(), Text.msg("cargo.run.choose.title")) { triple.text = it }?.showUnderneathOf(triple)
      }
    }
    row(Text.msg("cargo.run.features")) {
      cell(features).align(AlignX.FILL).comment(Text.msg("cargo.run.features.help"))
    }
    row("") { cell(noDefaults) }
    row("") { cell(required) }
    row(Text.msg("cargo.run.arguments")) { cell(cargoArguments).align(AlignX.FILL) }
    row("") {
      cell(tests)
      cell(testName).align(AlignX.FILL).applyToComponent { accessibleContext.accessibleName = Text.msg("cargo.run.tests.names") }
    }
    row(Text.msg("cargo.run.program")) { cell(arguments).align(AlignX.FILL) }
    row(Text.msg("cargo.remote.address")) {
      cell(remote).align(AlignX.FILL).comment(Text.msg("cargo.remote.help"))
    }
  }
}

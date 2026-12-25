// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.diagnostic.rethrowControlFlowException
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.writeAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootEvent
import com.intellij.openapi.roots.ModuleRootListener
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowEx
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.util.ui.JBUI
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.eclipse.lsp4j.DidChangeConfigurationParams

private const val FEATURES_KEY = "highplant.rust.features"
private const val MANIFESTS_KEY = "highplant.rust.manifests"
private const val DETACHED_KEY = "highplant.rust.detached"

internal data class CargoWorkspace(
  val root: Path,
  val packages: List<CargoPackage> = emptyList(),
  val targets: List<NativeTarget> = emptyList(),
  val error: String? = null,
  val platform: CargoPlatform = CargoPlatform(),
  val refreshing: Boolean = false,
) {
  val name: String get() = packages.firstOrNull { it.directory == root }?.name ?: root.fileName?.toString().orEmpty()
}

@Service(Service.Level.PROJECT)
internal class CargoProject(private val project: Project, private val scope: CoroutineScope) {
  private val imports = mutableMapOf<Path, Job>()
  private val importDispatcher = Dispatchers.IO.limitedParallelism(3)
  private var sdkJob: Job? = null
  private val analysisJobs = mutableMapOf<Path, Job>()
  private val resolveJobs = mutableMapOf<Path, Job>()
  private var attached: Path? = null
  private val prefs get() = PropertiesComponent.getInstance(project)
  private val manifestsKey = "$MANIFESTS_KEY.${project.locationHash}"
  private val base = project.basePath?.let(Path::of)
  private val imported = MutableStateFlow<List<CargoWorkspace>>(emptyList())
  val workspaces = imported.asStateFlow()
  @Volatile private var roots = listOf<Path>()
  @Volatile private var baseDetached = prefs.getBoolean(DETACHED_KEY)
  private val selected = MutableStateFlow(CargoFeatures(overrides = prefs.getList(FEATURES_KEY).orEmpty().toSet()))
  val features = selected.asStateFlow()
  private val targets = MutableStateFlow<Map<Path, String>>(emptyMap())
  val analysisTargets = targets.asStateFlow()

  private fun targetKey(root: Path) = "highplant.rust.analysis." + manifestPath(project, root)

  fun analysisTarget(root: Path): String = targets.value[root] ?: prefs.getValue(targetKey(root), "")

  fun selectAnalysisTarget(root: Path, target: String) {
    if (!TrustedProjects.isProjectTrusted(project) || root !in roots || target == analysisTarget(root)) return
    prefs.setValue(targetKey(root), target, "")
    targets.value = targets.value + (root to target)
    update(selected.value, root)
    notifyAnalysis(root)
    DaemonCodeAnalyzer.getInstance(project).restart(this)
  }

  fun workspace(root: Path?): CargoWorkspace? = imported.value.firstOrNull { it.root == root }

  suspend fun importWorkspace(plan: BuildPlan) {
    val platform = CargoPlatform.read(plan.root, workspace(plan.root)?.platform?.rust)
    val workspace = CargoWorkspace(plan.root, plan.packages, plan.targets(), platform = platform)
    withContext(Dispatchers.EDT) {
      if (project.isDisposed || plan.root !in roots) return@withContext
      install(roots.map { dir ->
        if (dir == plan.root) workspace else imported.value.firstOrNull { it.root == dir } ?: CargoWorkspace(dir)
      }, plan.root)
    }
  }

  private fun install(all: List<CargoWorkspace>, reloaded: Path? = null) {
    imported.value = all
    val packages = all.flatMap { it.packages }
    val next = if (all.all { it.error == null && it.packages.isNotEmpty() }) selected.value.withPackages(packages)
               else CargoFeatures(packages, selected.value.overrides)
    update(next, reloaded)
  }

  fun projectRoot(file: Path? = null): Path? {
    if (file != null) {
      val direct = roots.filter { file.startsWith(it) }.maxByOrNull { it.nameCount }
      val member = selected.value.forFile(file)?.pkg
      if (member != null && (direct == null || member.directory.nameCount >= direct.nameCount)) return member.root
      if (direct != null) return direct
      if (baseDetached && base != null && file.startsWith(base)) return null
    }
    return roots.firstOrNull()
  }

  fun executionRoot(file: Path?): Path? = projectRoot(file) ?: base?.takeUnless { baseDetached }

  fun configuredRoots(): List<Path> = roots

  fun attach(directory: Path): Boolean {
    if (!TrustedProjects.isProjectTrusted(project) || directory in roots ||
        selected.value.packages.any { it.directory == directory }) return false
    val reassignFiles = roots.isEmpty() || FileEditorManager.getInstance(project).openFiles.any {
      it.isInLocalFileSystem && language(it) != null && it.toNioPath().startsWith(directory)
    }
    if (directory == base) baseDetached = false
    changeRoots(roots + listOf(directory), restartAnalysis = reassignFiles)
    return true
  }

  fun detach(directory: Path) {
    if (directory !in roots || !TrustedProjects.isProjectTrusted(project)) return
    if (directory == base) baseDetached = true
    changeRoots(roots.filter { it != directory }, restartAnalysis = true)
  }

  private fun changeRoots(updated: List<Path>, restartAnalysis: Boolean) {
    roots = updated
    prefs.setValue(DETACHED_KEY, baseDetached, false)
    PropertiesComponent.getInstance().setList(manifestsKey, updated.filter { it != base }.map(Path::toString))
    install(updated.map { dir -> imported.value.firstOrNull { it.root == dir } ?: CargoWorkspace(dir) })
    refreshTargets(false, updated.filter { workspace(it)?.packages.isNullOrEmpty() }.toSet())
    if (updated.isNotEmpty()) ensureRunConfiguration(project)
    for (root in resolveJobs.keys - updated.toSet()) resolveJobs.remove(root)?.cancel()
    if (restartAnalysis) {
      analysisJobs.values.forEach { it.cancel() }
      analysisJobs.clear()
      restart(project)
    }
    ToolWindowManager.getInstance(project).getToolWindow("Cargo")?.show()
  }

  fun toggle(directory: Path, feature: String) {
    update(selected.value.toggle(directory, feature))
  }

  fun applyFeatures(features: CargoFeatures) {
    update(features.withPackages(selected.value.packages))
  }

  private fun update(next: CargoFeatures, reloaded: Path? = null) {
    if (!TrustedProjects.isProjectTrusted(project)) return
    val previous = selected.value
    val changed = roots.filter { previous.flags(it) != next.flags(it) }
    val refresh = changed.toMutableSet()
    if (reloaded != null) refresh.add(reloaded)
    val retained = next.packages.filter { it.root !in refresh }.mapTo(mutableSetOf()) { it.directory }
    val state = next.copy(resolved = previous.resolved.filterKeys { it in retained })
    if (state != previous) {
      selected.value = state
      if (previous.overrides != state.overrides) prefs.setList(FEATURES_KEY, state.overrides.sorted())
      DaemonCodeAnalyzer.getInstance(project).restart(this)
    }
    changed.forEach(::notifyAnalysis)
    refresh.forEach(::resolveFeatures)
  }

  private fun resolveFeatures(root: Path) {
    resolveJobs.remove(root)?.cancel()
    val snapshot = selected.value
    val packages = snapshot.packages.filter { it.root == root }
    if (packages.size < 2) return
    val flags = snapshot.flags(root)
    val target = analysisTarget(root)
    resolveJobs[root] = scope.launch(importDispatcher) {
      delay(250)
      if (!TrustedProjects.isProjectTrusted(project)) return@launch
      val settings = Settings.load(project)
      val resolved = try {
        runInterruptible { settings.resolveFeatures(root, packages, flags, target) }
      }
      catch (e: Exception) {
        rethrowControlFlowException(e)
        logger<CargoProject>().debug("Cannot resolve offline Cargo features in $root", e)
        return@launch
      }
      if (resolved.isEmpty()) return@launch
      withContext(Dispatchers.EDT) {
        if (project.isDisposed || root !in roots || !TrustedProjects.isProjectTrusted(project)) return@withContext
        val current = selected.value
        selected.value = current.copy(resolved = current.resolved + resolved)
        DaemonCodeAnalyzer.getInstance(project).restart(this@CargoProject)
      }
    }
  }

  private fun notifyAnalysis(root: Path) {
    analysisJobs[root]?.cancel()
    analysisJobs[root] = scope.launch {
      delay(200)
      val clients = LspClientManager.getInstance(project).getClients(NativeLanguage::class.java)
        .filter { (it.descriptor as? NativeServer)?.root == root }
      if (clients.any { it.state == LspServerState.Initializing }) {
        restart(project)
        return@launch
      }
      for (client in clients.filter { it.state == LspServerState.Running }) {
        val descriptor = client.descriptor as? NativeServer ?: continue
        val params = DidChangeConfigurationParams(mapOf("rust-analyzer" to descriptor.rustConfiguration()))
        client.sendNotification { it.workspaceService.didChangeConfiguration(params) }
        client.invalidateServerResults()
      }
    }
  }

  fun open(hasManifest: Boolean) {
    val base = project.basePath ?: return
    val additional = PropertiesComponent.getInstance().getList(manifestsKey).orEmpty().mapNotNull(::absoluteDirectory)
    roots = if (hasManifest && !baseDetached) listOf(Path.of(base)) + additional else additional
    if (additional.isNotEmpty()) restart(project)
    val messages = project.messageBus.connect(scope)
    messages.subscribe(ToolWindowManagerListener.TOPIC, object : ToolWindowManagerListener {
      override fun toolWindowsRegistered(ids: List<String>, toolWindowManager: ToolWindowManager) {
        if ("Cargo" in ids) showOnFirstOpen()
      }
    })
    messages.subscribe(ModuleRootListener.TOPIC, object : ModuleRootListener {
      override fun rootsChanged(event: ModuleRootEvent) {
        val sdk = ProjectRootManager.getInstance(project).projectSdk ?: return
        if (sdk.sdkType !is RustSdkType) return
        val home = sdk.homePath?.let(::absoluteDirectory) ?: return
        if (attached == null || home == attached) return
        attached = home
        scope.launch(Dispatchers.IO) {
          val bin = rustBin(home) ?: return@launch
          withContext(Dispatchers.EDT) {
            if (attached != home || project.isDisposed) return@withContext
            Settings.load(project).copy(tools = bin.toString()).save(project)
            refreshToolchain(true)
            restart(project)
          }
        }
      }
    })
    ApplicationManager.getApplication().messageBus.connect(scope).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
      override fun after(events: List<VFileEvent>) {
        val reload = mutableSetOf<Path>()
        var toolchain = false
        val directories = (roots.map { it.toString().replace('\\', '/') } + base).distinct().sortedByDescending { it.length }
        for (event in events) {
          val path = event.path
          val folder = directories.firstOrNull { path.startsWith("$it/") } ?: continue
          val relative = path.substring(folder.length + 1)
          if (relative.startsWith("target/") || relative.startsWith(".idea/")) continue
          val root = Path.of(folder)
          when (relative.substringAfterLast('/')) {
            "rust-toolchain", "rust-toolchain.toml" -> toolchain = true
            "Cargo.lock" -> if (path == "$folder/Cargo.lock") reload.add(root)
            "Cargo.toml" -> {
              if (path == "$base/Cargo.toml" && !baseDetached && Path.of(base) !in roots && event.file?.isValid == true) {
                scope.launch(Dispatchers.EDT) {
                  if (!project.isDisposed && !baseDetached) attach(Path.of(base))
                }
              }
              else reload.add(root)
            }
            "config", "config.toml" -> if (relative.startsWith(".cargo/")) toolchain = true
            else -> if (event !is VFileContentChangeEvent && relative.endsWith(".rs")) reload.add(root)
          }
        }
        if (toolchain) {
          refreshToolchain(false)
          restart(project)
        }
        else if (reload.isNotEmpty()) refreshTargets(true, reload)
      }
    })
    showOnFirstOpen()
    refreshToolchain(false)
  }

  private fun showOnFirstOpen() {
    scope.launch(Dispatchers.EDT) {
      if (project.isDisposed || roots.isEmpty()) return@launch
      val props = PropertiesComponent.getInstance(project)
      val key = "highplant.cargo.opened"
      if (props.getBoolean(key)) return@launch
      val window = ToolWindowManager.getInstance(project).getToolWindow("Cargo") ?: return@launch
      props.setValue(key, true)
      if (window.isVisible) return@launch
      window.show {
        val frame = window.component.rootPane ?: return@show
        val width = (frame.width / 5).coerceAtLeast(JBUI.scale(278))
        if (window is ToolWindowEx && window.component.width > width) window.stretchWidth(width - window.component.width)
      }
    }
  }

  @Synchronized
  fun refreshToolchain(explicit: Boolean) {
    val root = project.basePath?.let(Path::of) ?: return
    sdkJob?.cancel()
    sdkJob = scope.launch(Dispatchers.IO) {
      if (!TrustedProjects.isProjectTrusted(project)) return@launch
      val settings = Settings.load(project)
      val installation = runInterruptible { RustInstallation.detect(root, settings) } ?: return@launch
      writeAction {
        if (!project.isDisposed && settings.tools == Settings.load(project).tools) {
          attached = installation.home
          installation.attach(project, explicit)
        }
      }
    }
    refreshTargets(false, roots.toSet(), refreshCompiler = true)
  }

  @Synchronized
  private fun refreshTargets(debounce: Boolean, changed: Set<Path>, refreshCompiler: Boolean = false) {
    for (root in imports.keys - roots.toSet()) imports.remove(root)?.cancel()
    for (root in roots.filter { it in changed }) {
      imports[root]?.cancel()
      imports[root] = scope.launch(Dispatchers.EDT) {
        if (debounce) delay(450)
        if (project.isDisposed || !TrustedProjects.isProjectTrusted(project)) return@launch
        val previous = workspace(root) ?: CargoWorkspace(root)
        imported.value = roots.map { if (it == root) previous.copy(refreshing = true) else workspace(it) ?: CargoWorkspace(it) }
        val next = withContext(importDispatcher) {
          val compiler = if (refreshCompiler) null else previous.platform.rust
          readWorkspace(root, Settings.load(project), compiler)
        }
        if (project.isDisposed || root !in roots || !TrustedProjects.isProjectTrusted(project)) return@launch
        val result = if (next.error == null) next else previous.copy(error = next.error, refreshing = false)
        install(imported.value.map { if (it.root == root) result else it }, root.takeIf { next.error == null })
      }
    }
  }

  private suspend fun readWorkspace(root: Path, settings: Settings, compiler: RustPlatforms?): CargoWorkspace {
    if (!Files.isRegularFile(root.resolve("Cargo.toml"))) return CargoWorkspace(root, error = Text.msg("targets.manifest"))
    try {
      val plan = BuildPlan(root, null, settings, Task.RELOAD)
      val output = runInterruptible { settings.capture(root, plan.commands().single(), 30_000) }
      if (!output.isTimeout && output.exitCode == 0 && output.stdoutLines.any(plan::recordCargoOutput)) {
        val rust = compiler ?: runInterruptible { RustPlatforms.detect(root, settings) }
        return CargoWorkspace(root, plan.packages, plan.targets(), platform = CargoPlatform.read(root, rust))
      }
      return CargoWorkspace(root, error = output.stderrLines.firstOrNull { it.isNotBlank() } ?: Text.msg("rust.load.failed"))
    }
    catch (e: Exception) {
      rethrowControlFlowException(e)
      logger<CargoProject>().warn("Cannot read Cargo metadata", e)
      return CargoWorkspace(root, error = Text.msg("rust.missing"))
    }
  }
}

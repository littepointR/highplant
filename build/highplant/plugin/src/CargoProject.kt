// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.intellij.diagnostic.rethrowControlFlowException
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.writeAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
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
import com.intellij.util.ui.JBUI
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

@Service(Service.Level.PROJECT)
internal class CargoProject(private val project: Project, private val scope: CoroutineScope) {
  private var importJob: Job? = null
  private var sdkJob: Job? = null
  private var attached: Path? = null
  private val targets get() = project.service<NativeTasks>().targets

  fun open() {
    val base = project.basePath ?: return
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
        var reload = false
        var toolchain = false
        for (event in events) {
          val path = event.path
          if (!path.startsWith("$base/")) continue
          val relative = path.substring(base.length + 1)
          if (relative.startsWith("target/") || relative.startsWith(".idea/")) continue
          when (relative.substringAfterLast('/')) {
            "rust-toolchain", "rust-toolchain.toml" -> toolchain = true
            "Cargo.toml" -> reload = true
            "config", "config.toml" -> if (relative.startsWith(".cargo/")) toolchain = true
            else -> if (event !is VFileContentChangeEvent && relative.endsWith(".rs")) reload = true
          }
        }
        if (toolchain) {
          refreshToolchain(false)
          restart(project)
        }
        else if (reload) refreshTargets(true)
      }
    })
    showOnFirstOpen()
    refreshToolchain(false)
  }

  private fun showOnFirstOpen() {
    scope.launch(Dispatchers.EDT) {
      if (project.isDisposed) return@launch
      val props = PropertiesComponent.getInstance(project)
      val key = "highplant.cargo.opened"
      if (props.getBoolean(key)) return@launch
      val window = ToolWindowManager.getInstance(project).getToolWindow("Cargo") ?: return@launch
      props.setValue(key, true)
      if (window.isVisible) return@launch
      window.show {
        val frame = window.component.rootPane ?: return@show
        val width = (frame.width / 5).coerceAtLeast(JBUI.scale(245))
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
    refreshTargets(false)
  }

  @Synchronized
  private fun refreshTargets(debounce: Boolean) {
    val root = project.basePath?.let(Path::of) ?: return
    importJob?.cancel()
    importJob = scope.launch(Dispatchers.IO) {
      if (debounce) delay(450)
      if (!TrustedProjects.isProjectTrusted(project)) return@launch
      if (!Files.isRegularFile(root.resolve("Cargo.toml"))) {
        targets.value = TargetList(message = Text.msg("targets.manifest"))
        return@launch
      }
      if (targets.value.items.isEmpty()) targets.value = TargetList(message = Text.msg("rust.loading"))
      val settings = Settings.load(project)
      try {
        val plan = BuildPlan(root, null, settings, Task.RELOAD)
        val output = runInterruptible { settings.capture(root, plan.commands().single(), 30_000) }
        targets.value = if (!output.isTimeout && output.exitCode == 0 && output.stdoutLines.any(plan::recordCargoOutput)) {
          TargetList(plan.targets())
        }
        else TargetList(message = Text.msg("rust.load.failed"))
      }
      catch (e: Exception) {
        rethrowControlFlowException(e)
        logger<CargoProject>().warn("Cannot read Cargo metadata", e)
        targets.value = TargetList(message = Text.msg("rust.missing"))
      }
    }
  }
}

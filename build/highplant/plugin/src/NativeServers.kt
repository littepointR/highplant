// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.intellij.execution.process.BaseProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectCloseListener
import com.intellij.openapi.util.Disposer
import com.intellij.platform.ide.progress.ModalTaskOwner
import com.intellij.platform.ide.progress.TaskCancellation
import com.intellij.platform.ide.progress.runWithModalProgressBlocking
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspClientManagerListener
import com.intellij.platform.lsp.api.LspServerListener
import com.intellij.serviceContainer.AlreadyDisposedException
import java.nio.file.Path
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

@Service(Service.Level.PROJECT)
internal class NativeServers : LspServerListener {
  private val active = MutableStateFlow(0)
  @Volatile var closing = false
    private set

  fun start(server: NativeServer, launch: () -> BaseProcessHandler<*>): BaseProcessHandler<*> {
    active.update { it + 1 }
    var handler: BaseProcessHandler<*>? = null
    try {
      if (closing) throw AlreadyDisposedException("The project is closing")
      val manager = if (rust) LspClientManager.getInstance(server.project) else null
      handler = launch()
      if (manager != null) {
        val checks = CargoChecks(server, handler.process.toHandle())
        handler.addProcessListener(checks)
        manager.addListener(checks, checks.lifetime)
      }
      return handler
    }
    finally {
      if (handler == null) active.update { it - 1 }
    }
  }

  override fun serverStopped(shutdownNormally: Boolean) {
    active.update { it - 1 }
  }

  fun stop(project: Project) {
    closing = true
    LspClientManager.getInstance(project).stopClients(NativeLanguage::class.java)
    if (active.value == 0) return
    runWithModalProgressBlocking(ModalTaskOwner.project(project), Text.msg("workspace.stopping"), TaskCancellation.nonCancellable()) {
      if (withTimeoutOrNull(5_000) { active.first { it == 0 } } == null) {
        logger<NativeServers>().warn("Language servers still active on project close: ${active.value}")
      }
    }
  }
}

private class CargoChecks(private val server: NativeServer, private val process: ProcessHandle) :
  LspClientManagerListener, ProcessListener {
  val lifetime = Disposer.newDisposable("Highplant Cargo checks")
  @Volatile private var children = emptyList<ProcessHandle>()

  override fun clientRemoved(lspClient: LspClient) {
    if (lspClient.descriptor !== server) return
    children = process.children().use { it.toList() }
  }

  override fun processTerminated(event: ProcessEvent) {
    Disposer.dispose(lifetime)
    for (cargo in children) {
      if (!cargo.isAlive) continue
      val command = cargo.info().command().orElse(null) ?: continue
      if (Path.of(command).fileName.toString().lowercase().removeSuffix(".exe") != "cargo") continue
      val tasks = cargo.descendants().use { it.toList() }
      cargo.destroy()
      for (task in tasks.asReversed()) task.destroy()
    }
  }
}

internal class StopNativeServers : ProjectCloseListener {
  override fun projectClosing(project: Project) {
    project.serviceIfCreated<NativeServers>()?.stop(project)
  }
}

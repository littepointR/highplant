// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.intellij.DynamicBundle
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.BaseProcessHandler
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.service
import com.intellij.openapi.project.BaseProjectDirectories.Companion.getBaseDirectories
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.Lsp4jClient
import com.intellij.platform.lsp.api.LspClientDescriptor
import com.intellij.platform.lsp.api.LspIntegrationProvider
import com.intellij.platform.lsp.api.LspServerNotificationsHandler
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import org.eclipse.lsp4j.ConfigurationItem
import org.eclipse.lsp4j.ProgressParams
import org.eclipse.lsp4j.TextDocumentPositionParams
import org.eclipse.lsp4j.WorkDoneProgressBegin
import org.eclipse.lsp4j.WorkDoneProgressEnd
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest
import org.eclipse.lsp4j.services.LanguageServer
import org.jetbrains.annotations.PropertyKey

internal object Text : DynamicBundle(Text::class.java, "messages.Highplant") {
  fun msg(@PropertyKey(resourceBundle = "messages.Highplant") key: String, vararg args: Any): String = getMessage(key, *args)
}

internal val rust: Boolean get() = System.getProperty("highplant.edition") == "rust"

internal fun tool(path: String): String =
  Path.of(PathManager.getHomePath(), "highplant", if (SystemInfo.isWindows) "$path.exe" else path).toString()

internal fun language(file: VirtualFile): String? {
  val ext = file.extension ?: return null
  if (rust) return if (ext == "rs") "rust" else null
  if (ext == "c") return "c"
  return when (ext.lowercase()) {
    "c", "cc", "cpp", "cxx", "c++", "h", "hh", "hpp", "hxx", "h++", "inl", "ipp", "tpp", "ixx", "cppm", "cxxm" -> "cpp"
    else -> null
  }
}

class NativeLanguage : LspIntegrationProvider {
  override fun fileOpened(project: Project, file: VirtualFile, clientStarter: LspIntegrationProvider.LspClientStarter) {
    val base = project.basePath ?: return
    if (!TrustedProjects.isProjectTrusted(project) || !file.isInLocalFileSystem || language(file) == null) return
    if (project.service<NativeServers>().closing) return
    if (rust) {
      val root = project.service<CargoProject>().executionRoot(file.toNioPath()) ?: return
      val directory = LocalFileSystem.getInstance().findFileByNioFile(root) ?: return
      clientStarter.ensureClientStarted(NativeServer(project, root, directory))
    }
    else {
      clientStarter.ensureClientStarted(NativeServer(project, Path.of(base), *project.getBaseDirectories().toTypedArray()))
    }
  }
}

internal data class MacroExpansion(val name: String, val expansion: String)

internal interface RustAnalyzer : LanguageServer {
  @JsonRequest("rust-analyzer/expandMacro")
  fun expandMacro(params: TextDocumentPositionParams): CompletableFuture<MacroExpansion?>
}

internal class NativeServer(project: Project, val root: Path, vararg directories: VirtualFile) :
  LspClientDescriptor(project, if (rust) "rust-analyzer" else "clangd", *directories) {
  override val lspServerListener = project.service<NativeServers>()
  @Volatile private var bareMetal = false

  override fun startServerProcess(): BaseProcessHandler<*> = lspServerListener.start(this) { super.startServerProcess() }

  override fun isSupportedFile(file: VirtualFile): Boolean =
    language(file) != null && (!rust || file.isInLocalFileSystem && project.service<CargoProject>().executionRoot(file.toNioPath()) == root)

  override fun getLanguageId(file: VirtualFile): String = language(file) ?: super.getLanguageId(file)

  override val lspCustomization get() = if (rust) RustFeatures else super.lspCustomization
  override val lsp4jServerClass get() = if (rust) RustAnalyzer::class.java else super.lsp4jServerClass

  fun rustConfiguration() = rustOptions(project, root, bareMetal)

  override fun createInitializationOptions(): Any? = if (rust) rustConfiguration() else super.createInitializationOptions()

  override fun getWorkspaceConfiguration(item: ConfigurationItem): Any? {
    if (rust && item.section == "rust-analyzer") return rustConfiguration()
    return super.getWorkspaceConfiguration(item)
  }

  override fun createLsp4jClient(handler: LspServerNotificationsHandler): Lsp4jClient {
    if (!rust) return super.createLsp4jClient(handler)
    return super.createLsp4jClient(object : LspServerNotificationsHandler by handler {
      override fun notifyProgress(params: ProgressParams) {
        val token = params.token.left
        val priming = token == "rustAnalyzer/cachePriming"
        val phase = params.value.left
        // rust-analyzer reuses these tokens. A late cancel can stop the next task.
        if (phase is WorkDoneProgressBegin && (priming || token?.startsWith("rust-analyzer/flycheck/") == true)) {
          phase.cancellable = false
        }
        handler.notifyProgress(params)
        if (priming && phase is WorkDoneProgressEnd && !lspServerListener.closing) {
          // Cargo can change the crate graph and invalidate the first requests while rust-analyzer builds its caches.
          handler.refreshInlayHints()
          handler.refreshSemanticTokens()
        }
      }
    })
  }

  override fun createCommandLine(): GeneralCommandLine {
    val paths = Settings.load(project)
    val command = if (rust) {
      bareMetal = buildTargets(root).any(::isBareMetal)
      GeneralCommandLine(tool("rust-analyzer"))
    }
    else {
      GeneralCommandLine(tool("clangd/bin/clangd"), "--background-index", "--clang-tidy", "--completion-style=detailed").apply {
        val dir = listOf(root, paths.buildDir(root), root.resolve("build")).firstOrNull {
          Files.isRegularFile(it.resolve("compile_commands.json"))
        }
        if (dir != null) withParameters("--compile-commands-dir=$dir")
      }
    }
    return command.withWorkDirectory(root.toFile()).withEnvironment(paths.environment())
  }
}

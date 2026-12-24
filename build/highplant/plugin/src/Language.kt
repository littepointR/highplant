// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.intellij.DynamicBundle
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspIntegrationProvider
import com.intellij.platform.lsp.api.ProjectWideLspClientDescriptor
import java.nio.file.Files
import java.nio.file.Path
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
    if (project.basePath != null && TrustedProjects.isProjectTrusted(project) && file.isInLocalFileSystem && language(file) != null) {
      clientStarter.ensureClientStarted(NativeServer(project))
    }
  }
}

internal class NativeServer(project: Project) :
  ProjectWideLspClientDescriptor(project, if (rust) "rust-analyzer" else "clangd") {
  override fun isSupportedFile(file: VirtualFile): Boolean = language(file) != null

  override fun getLanguageId(file: VirtualFile): String = language(file) ?: super.getLanguageId(file)

  override fun createCommandLine(): GeneralCommandLine {
    val root = Path.of(requireNotNull(project.basePath))
    val paths = Settings.load(project)
    val command = if (rust) {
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

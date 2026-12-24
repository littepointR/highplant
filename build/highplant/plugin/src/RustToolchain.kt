// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.execution.process.ProcessOutput
import com.intellij.openapi.project.Project
import com.intellij.openapi.projectRoots.ProjectJdkTable
import com.intellij.openapi.projectRoots.SdkAdditionalData
import com.intellij.openapi.projectRoots.SdkModel
import com.intellij.openapi.projectRoots.SdkModificator
import com.intellij.openapi.projectRoots.SdkType
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.EnvironmentUtil
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import org.jdom.Element

private fun userDirectory(variable: String, default: String): Path {
  val value = EnvironmentUtil.getEnvironmentMap()[variable]
  if (!value.isNullOrBlank()) absoluteDirectory(value)?.let { return it }
  return Path.of(System.getProperty("user.home"), default)
}

internal fun cargoHome(): Path = userDirectory("CARGO_HOME", ".cargo")

internal fun rustupToolchains(): Path = userDirectory("RUSTUP_HOME", ".rustup").resolve("toolchains")

internal fun absoluteDirectory(value: String): Path? = try {
  Path.of(value.trim()).normalize().takeIf { it.isAbsolute }
}
catch (_: InvalidPathException) {
  null
}

private fun Path.hasTool(name: String): Boolean {
  val path = resolve(if (SystemInfo.isWindows) "$name.exe" else name)
  return Files.isRegularFile(path) && Files.isExecutable(path)
}

internal fun rustBin(home: Path): Path? = listOf(home.resolve("bin"), home).firstOrNull {
  it.hasTool("rustc") && it.hasTool("cargo")
}

internal fun installedToolchains(): List<Path> {
  val folder = rustupToolchains()
  if (!Files.isDirectory(folder)) return emptyList()
  return try {
    Files.list(folder).use { dirs -> dirs.filter { rustBin(it) != null }.sorted().toList() }
  }
  catch (_: java.io.IOException) {
    emptyList()
  }
}

internal class RustSdkType : SdkType("Highplant Rust") {
  override fun getPresentableName() = Text.msg("rust.sdk")
  override fun getIcon() = IconLoader.getIcon("/icons/rust.svg", RustSdkType::class.java)
  override fun isRelevantForFile(project: Project, file: VirtualFile) = file.extension == "rs" || file.name == "Cargo.toml"
  override fun suggestHomePaths(project: Project?) = installedToolchains().map(Path::toString)
  override fun isValidSdkHome(path: String) = absoluteDirectory(path)?.let(::rustBin) != null
  override fun adjustSelectedSdkHome(home: String): String {
    val path = absoluteDirectory(home) ?: return home
    return if (path.fileName?.toString() == "bin" && path.parent != null) path.parent.toString() else home
  }
  override fun suggestSdkName(current: String?, sdkHome: String) = "Rust " + Path.of(sdkHome).fileName
  override fun createAdditionalDataConfigurable(model: SdkModel, modificator: SdkModificator) = null
  override fun saveAdditionalData(data: SdkAdditionalData, element: Element) {}
  override fun getDownloadSdkUrl() = "https://rustup.rs/"
}

internal fun Settings.capture(root: Path, command: List<String>, timeout: Int = 8_000): ProcessOutput {
  val line = GeneralCommandLine(command).withWorkDirectory(root.toFile()).withCharset(Charsets.UTF_8)
    .withEnvironment(environment()).withEnvironment("RUSTUP_AUTO_INSTALL", "0")
  val handler = CapturingProcessHandler(line)
  try {
    return handler.runProcess(timeout)
  }
  finally {
    if (!handler.isProcessTerminated && !handler.isProcessTerminating) handler.destroyProcess()
  }
}

internal data class RustInstallation(
  val home: Path,
  val compiler: String,
  val cargo: String,
  val source: Path?,
  val components: List<String>,
) {
  companion object {
    fun detect(root: Path, settings: Settings): RustInstallation? {
      fun version(tool: String, vararg args: String): String? {
        val result = try {
          settings.capture(root, listOf(settings.executable(tool), *args))
        }
        catch (_: ExecutionException) {
          return null
        }
        return result.stdout.trim().takeIf { result.exitCode == 0 && !result.isTimeout && it.isNotEmpty() }
      }
      val sysroot = version("rustc", "--print", "sysroot")?.let(::absoluteDirectory) ?: return null
      val compiler = version("rustc", "--version") ?: return null
      val cargo = version("cargo", "--version") ?: return null
      val bin = sysroot.resolve("bin")
      val source = sysroot.resolve("lib/rustlib/src/rust/library").takeIf { Files.isDirectory(it) }
      val components = buildList {
        if (bin.hasTool("rustfmt")) add("rustfmt")
        if (bin.hasTool("clippy-driver")) add("clippy")
        if (source != null) add("rust-src")
      }
      return RustInstallation(sysroot, compiler, cargo, source, components)
    }
  }

  fun attach(project: Project, explicit: Boolean) {
    val roots = ProjectRootManager.getInstance(project)
    val type = SdkType.findInstance(RustSdkType::class.java)
    val current = roots.projectSdk
    if (!explicit && current != null && current.sdkType != type) return
    val table = ProjectJdkTable.getInstance()
    val existing = table.getSdksOfType(type).firstOrNull { it.homePath?.let(::absoluteDirectory) == home }
    val sdk = existing ?: run {
      val base = "Rust " + compiler.removePrefix("rustc ").substringBefore(' ') + " (" + home.fileName + ")"
      var name = base
      var i = 2
      while (table.findJdk(name) != null) name = "$base #${i++}"
      table.createSdk(name, type).also {
        val model = it.sdkModificator
        model.homePath = home.toString().replace('\\', '/')
        model.versionString = compiler
        model.commitChanges()
        table.addJdk(it)
      }
    }
    if (sdk.versionString != compiler) {
      val model = sdk.sdkModificator
      model.versionString = compiler
      model.commitChanges()
    }
    if (current != sdk) roots.projectSdk = sdk
  }
}

// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.fasterxml.jackson.dataformat.toml.TomlMapper
import com.fasterxml.jackson.databind.JsonNode
import com.intellij.execution.ExecutionException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.EnvironmentUtil
import com.intellij.util.system.CpuArch
import com.intellij.util.system.LowLevelLocalMachineAccess
import java.io.EOFException
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path

private object CargoConfig {
  private val mapper by lazy { TomlMapper() }

  fun read(file: Path): JsonNode? {
    return try {
      Files.newInputStream(file).use { mapper.readTree(it) }
    }
    catch (e: IOException) {
      logger<CargoConfig>().debug("Cannot read $file", e)
      null
    }
  }

  fun files(root: Path): Sequence<JsonNode> {
    val directories = generateSequence(root) { it.parent }.map { it.resolve(".cargo") }
    return (directories + sequenceOf(cargoHome())).mapNotNull { dir ->
      listOf("config", "config.toml").map(dir::resolve).firstOrNull(Files::isRegularFile)?.let(::read)
    }
  }
}

private fun configuredTargets(files: Sequence<JsonNode>): List<String> {
  val override = EnvironmentUtil.getValue("CARGO_BUILD_TARGET")?.trim()
  if (!override.isNullOrEmpty()) return listOf(override)
  for (file in files) {
    val target = file.path("build").path("target")
    if (target.isTextual) return listOf(target.asText())
    if (target.isArray) return target.filter { it.isTextual }.map { it.asText() }
  }
  return emptyList()
}

internal fun buildTargets(root: Path): List<String> = configuredTargets(CargoConfig.files(root))

internal fun isBareMetal(target: String): Boolean = target.endsWith("-none") || "-none-" in target

internal data class RustPlatforms(
  val host: String,
  val installed: List<String>,
  val supported: List<String>,
) {
  companion object {
    fun detect(root: Path, settings: Settings): RustPlatforms {
      val compiler = settings.executable("rustc")
      fun output(vararg args: String) = settings.capture(root, listOf(compiler, *args)).stdoutLines
      val host = output("-vV").firstOrNull { it.startsWith("host: ") }?.substringAfter(": ").orEmpty()
      val supported = output("--print", "target-list")
      val lib = output("--print", "sysroot").firstOrNull()?.let(::absoluteDirectory)?.resolve("lib/rustlib")
      val installed = lib?.toFile()?.list()?.filter { it in supported && Files.isDirectory(lib.resolve("$it/lib")) }?.sorted().orEmpty()
      return RustPlatforms(host, installed, supported)
    }
  }
}

internal data class CargoPlatform(
  val rust: RustPlatforms? = null,
  val targets: List<String> = emptyList(),
  val profiles: List<String> = emptyList(),
  val hasRunner: Boolean = false,
) {
  val defaultTarget: String get() = targets.joinToString().ifEmpty { rust?.host.orEmpty() }

  companion object {
    fun read(root: Path, rust: RustPlatforms?): CargoPlatform {
      val files = CargoConfig.files(root).toList()
      val runner = files.any { config -> config.path("target").any { it.has("runner") } } ||
                   EnvironmentUtil.getEnvironmentMap().keys.any { it.startsWith("CARGO_TARGET_") && it.endsWith("_RUNNER") }
      val profiles = (files + listOfNotNull(CargoConfig.read(root.resolve("Cargo.toml"))))
        .flatMap { it.path("profile").fieldNames().asSequence().toList() }.distinct().sorted()
      return CargoPlatform(rust, configuredTargets(files.asSequence()), profiles, runner)
    }
  }
}

private val serverAddress = Regex("""(?:[a-zA-Z0-9][a-zA-Z0-9.-]*|\[[0-9a-fA-F:]+]):([0-9]{1,5})""")

internal fun validDebugAddress(address: String): Boolean {
  if (address.isEmpty()) return true
  val match = serverAddress.matchEntire(address) ?: return false
  return match.groupValues[1].toInt() in 1..65535
}

// The bundled LLDB process runs on the IDE host.
@OptIn(LowLevelLocalMachineAccess::class)
private val debuggerCpu get() = CpuArch.CURRENT

internal fun CargoRun.checkDebugTarget(root: Path) {
  if (!validDebugAddress(remote)) throw ExecutionException(Text.msg("cargo.remote.invalid"))
  val targets = if (triple.isEmpty()) buildTargets(root) else listOf(triple)
  if (targets.size > 1) throw ExecutionException(Text.msg("cargo.debug.multiple"))
  if (remote.isNotEmpty()) return
  val target = targets.singleOrNull() ?: return
  val targetCpu = CpuArch.fromString(target.substringBefore('-'))
  val compatible = (SystemInfo.isLinux && "-linux-" in target && "android" !in target) ||
                   (SystemInfo.isWindows && "-windows-" in target) ||
                   (SystemInfo.isMac && target.endsWith("-apple-darwin"))
  if (!compatible || targetCpu != debuggerCpu || target.endsWith(".json")) {
    throw ExecutionException(Text.msg("cargo.debug.remote.required", target))
  }
}

internal fun CargoRun.checkDebugProgram(executable: Path) {
  if (remote.isNotEmpty()) return
  val compatible = try {
    RandomAccessFile(executable.toFile(), "r").use { file ->
      when {
        SystemInfo.isLinux -> {
          if (file.readInt() != 0x7f454c46 || file.read() != 2 || file.read() != 1) return@use false
          file.seek(18)
          java.lang.Short.reverseBytes(file.readShort()).toInt() == if (debuggerCpu == CpuArch.ARM64) 183 else 62
        }
        SystemInfo.isWindows -> {
          if (file.readUnsignedShort() != 0x4d5a) return@use false
          file.seek(60)
          val offset = Integer.reverseBytes(file.readInt())
          if (offset !in 64..file.length()) return@use false
          file.seek(offset.toLong())
          if (file.readInt() != 0x50450000) return@use false
          val machine = java.lang.Short.reverseBytes(file.readShort()).toInt() and 0xffff
          machine == if (debuggerCpu == CpuArch.ARM64) 0xaa64 else 0x8664
        }
        SystemInfo.isMac -> {
          if (file.readInt() != 0xcffaedfe.toInt()) return@use false
          Integer.reverseBytes(file.readInt()) == if (debuggerCpu == CpuArch.ARM64) 0x0100000c else 0x01000007
        }
        else -> false
      }
    }
  }
  catch (_: EOFException) {
    false
  }
  if (!compatible) throw ExecutionException(Text.msg("cargo.debug.remote.required", executable.fileName))
}

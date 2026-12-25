// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.fasterxml.jackson.dataformat.toml.TomlMapper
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
  val mapper by lazy { TomlMapper() }

  fun targets(directory: Path): List<String> {
    val file = listOf("config", "config.toml").map(directory::resolve).firstOrNull(Files::isRegularFile)
               ?: return emptyList()
    return try {
      val target = Files.newInputStream(file).use { mapper.readTree(it) }.path("build").path("target")
      when {
        target.isTextual -> listOf(target.asText())
        target.isArray -> target.filter { it.isTextual }.map { it.asText() }
        else -> emptyList()
      }
    }
    catch (e: IOException) {
      logger<CargoConfig>().debug("Cannot read the Cargo target from $file", e)
      emptyList()
    }
  }
}

internal fun buildTargets(root: Path): List<String> {
  val override = EnvironmentUtil.getValue("CARGO_BUILD_TARGET")?.trim()
  if (!override.isNullOrEmpty()) return listOf(override)
  val directories = generateSequence(root) { it.parent }.map { it.resolve(".cargo") }
  for (directory in directories + sequenceOf(cargoHome())) {
    val targets = CargoConfig.targets(directory)
    if (targets.isNotEmpty()) return targets
  }
  return emptyList()
}

internal fun isBareMetalProject(root: Path): Boolean =
  buildTargets(root).any { it.endsWith("-none") || "-none-" in it }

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

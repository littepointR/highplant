// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.fasterxml.jackson.dataformat.toml.TomlMapper
import com.intellij.openapi.diagnostic.logger
import com.intellij.util.EnvironmentUtil
import java.io.IOException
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

internal fun isBareMetalProject(root: Path): Boolean {
  fun bareMetal(target: String): Boolean = target.endsWith("-none") || "-none-" in target

  val override = EnvironmentUtil.getValue("CARGO_BUILD_TARGET")?.trim()
  if (!override.isNullOrEmpty()) return bareMetal(override)
  val directories = generateSequence(root) { it.parent }.map { it.resolve(".cargo") }
  for (directory in directories + sequenceOf(cargoHome())) {
    val targets = CargoConfig.targets(directory)
    if (targets.isNotEmpty()) return targets.any(::bareMetal)
  }
  return false
}

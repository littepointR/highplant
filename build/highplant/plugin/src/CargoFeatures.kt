// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.google.gson.JsonObject
import java.nio.file.Path

internal data class CargoPackage(
  val name: String,
  val root: Path,
  val directory: Path,
  val defaultMember: Boolean,
  val definitions: Map<String, List<String>>,
  val dependencies: Map<Path, String>,
) {
  fun id(feature: String) = "$directory#$feature"

  companion object {
    fun read(metadata: JsonObject, root: Path): List<CargoPackage> {
      val defaults = metadata.getAsJsonArray("workspace_default_members")?.map { it.asString }?.toSet()
      return metadata.getAsJsonArray("packages").map {
        val pkg = it.asJsonObject
        val directory = Path.of(pkg["manifest_path"].asString).parent.normalize()
        val definitions = pkg.getAsJsonObject("features").entrySet().associate { (key, values) ->
          key to values.asJsonArray.map { value -> value.asString }
        }
        val dependencies = pkg.getAsJsonArray("dependencies").mapNotNull { item ->
          val dep = item.asJsonObject
          val path = dep["path"]?.takeIf { it.isJsonPrimitive }?.asString ?: return@mapNotNull null
          if (dep["optional"].asBoolean) return@mapNotNull null
          val alias = dep["rename"]?.takeIf { it.isJsonPrimitive }?.asString ?: dep["name"].asString
          Path.of(path).normalize() to alias
        }.toMap()
        CargoPackage(pkg["name"].asString, root, directory, defaults == null || pkg["id"].asString in defaults, definitions, dependencies)
      }.sortedBy { it.name }
    }
  }
}

internal class PackageFeatures(val pkg: CargoPackage, overrides: Set<String>) {
  val selected = pkg.definitions.keys.filterTo(linkedSetOf()) { (it == "default") xor (pkg.id(it) in overrides) }
  val implied = buildMap<String, String> {
    val queue = ArrayDeque(selected)
    while (queue.isNotEmpty()) {
      val parent = queue.removeFirst()
      for (entry in pkg.definitions[parent].orEmpty()) {
        val child = entry.substringBefore('/')
        if (child in pkg.definitions && child !in selected && !containsKey(child)) {
          put(child, get(parent) ?: parent)
          queue.addLast(child)
        }
      }
    }
  }

  fun enabled(name: String): Boolean = name in selected || name in implied
}

internal data class CargoFlags(val noDefaults: Boolean, val names: List<String>) {
  fun appendTo(command: MutableList<String>) {
    if (noDefaults) command.add("--no-default-features")
    if (names.isNotEmpty()) command.addAll(listOf("--features", names.joinToString(",")))
  }
}

internal data class CargoFeatures(val packages: List<CargoPackage> = emptyList(), val overrides: Set<String> = emptySet()) {
  val members = packages.map { PackageFeatures(it, overrides) }

  fun forFile(file: Path): PackageFeatures? =
    members.filter { file.startsWith(it.pkg.directory) }.maxByOrNull { it.pkg.directory.nameCount }

  fun toggle(directory: Path, feature: String): CargoFeatures {
    val member = members.firstOrNull { it.pkg.directory == directory } ?: return this
    if (feature !in member.pkg.definitions || feature in member.implied) return this
    val id = member.pkg.id(feature)
    return copy(overrides = if (id in overrides) overrides - id else overrides + id)
  }

  fun flags(packageName: String? = null, workspace: Boolean = false, root: Path? = null): CargoFlags {
    if (overrides.isEmpty()) return CargoFlags(false, emptyList())
    val scope = if (root == null) members else members.filter { it.pkg.root == root }
    val targets = scope.filter {
      if (packageName != null) it.pkg.name == packageName else workspace || it.pkg.defaultMember
    }
    val noDefaults = targets.any { it.pkg.id("default") in overrides }
    val names = sortedSetOf<String>()
    for (member in targets) {
      for (feature in member.selected) {
        if (feature == "default" && !noDefaults) continue
        names.add(if (scope.size == 1) feature else member.pkg.name + "/" + feature)
      }
      for (other in scope) {
        if (other in targets) continue
        val alias = member.pkg.dependencies[other.pkg.directory] ?: continue
        for (feature in other.selected) {
          if (feature != "default") names.add("$alias/$feature")
        }
      }
    }
    return CargoFlags(noDefaults, names.toList())
  }

  fun withPackages(updated: List<CargoPackage>): CargoFeatures {
    val keys = updated.flatMap { pkg -> pkg.definitions.keys.map { pkg.id(it) } }
    return CargoFeatures(updated, overrides.intersect(keys.toSet()))
  }
}

// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Path

internal data class CargoDependency(
  val alias: String,
  val directory: Path,
  val optional: Boolean,
  val features: List<String>,
)

internal data class CargoPackage(
  val name: String,
  val root: Path,
  val directory: Path,
  val cargoId: String,
  val definitions: Map<String, List<String>>,
  val dependencies: List<CargoDependency>,
) {
  fun id(feature: String) = "$directory#$feature"

  companion object {
    fun read(metadata: JsonObject, root: Path): List<CargoPackage> =
      metadata.getAsJsonArray("packages").map {
        val pkg = it.asJsonObject
        val directory = Path.of(pkg["manifest_path"].asString).parent.normalize()
        val definitions = pkg.getAsJsonObject("features").entrySet().associate { (key, values) ->
          key to values.asJsonArray.map { value -> value.asString }
        }
        val dependencies = pkg.getAsJsonArray("dependencies").mapNotNull { item ->
          val dep = item.asJsonObject
          val path = dep["path"]?.takeIf { it.isJsonPrimitive }?.asString ?: return@mapNotNull null
          // Leave platform conditions to Cargo's filtered resolve graph.
          if (dep["target"]?.isJsonPrimitive == true) return@mapNotNull null
          val alias = dep["rename"]?.takeIf { it.isJsonPrimitive }?.asString ?: dep["name"].asString
          val features = dep["features"].asJsonArray.map { it.asString }.toMutableList()
          if (dep["uses_default_features"].asBoolean) features.add("default")
          CargoDependency(alias, Path.of(path).normalize(), dep["optional"].asBoolean, features)
        }
        CargoPackage(pkg["name"].asString, root, directory, pkg["id"].asString, definitions, dependencies)
      }.sortedBy { it.name }
  }
}

internal class PackageFeatures(val pkg: CargoPackage, overrides: Set<String>) {
  val selected = pkg.definitions.keys.filterTo(linkedSetOf()) { (it == "default") xor (pkg.id(it) in overrides) }
  private val sources = mutableMapOf<String, String>()
  val implied: Map<String, String> get() = sources

  fun enabled(name: String): Boolean = name in selected || name in implied

  companion object {
    // During import, before a lockfile exists and while editing the dialog, follow local edges only.
    // An offline Cargo resolve supersedes this preview, including target-specific and optional dependencies.
    fun resolve(members: List<PackageFeatures>, resolved: Map<Path, Set<String>>) {
      val byPath = members.associateBy { it.pkg.directory }
      val queue = ArrayDeque<Pair<PackageFeatures, String>>()
      val active = mutableSetOf<Pair<PackageFeatures, String>>()
      val weak = mutableMapOf<Pair<PackageFeatures, String>, MutableMap<String, String>>()

      fun enable(member: PackageFeatures, feature: String, source: String) {
        if (feature !in member.pkg.definitions || member.enabled(feature)) return
        member.sources[feature] = source
        queue.addLast(member to feature)
      }

      fun dependency(member: PackageFeatures, alias: String, feature: String?, optional: Boolean, source: String) {
        val key = member to alias
        if (optional && key !in active && feature != null) {
          weak.getOrPut(key) { mutableMapOf() }[feature] = source
          return
        }
        val activate = active.add(key)
        for (dep in member.pkg.dependencies.filter { it.alias == alias }) {
          val other = byPath[dep.directory] ?: continue
          if (activate) {
            for (name in dep.features) enable(other, name, source)
            weak[key]?.forEach { (name, origin) -> enable(other, name, origin) }
          }
          if (feature != null) enable(other, feature, source)
        }
      }

      for (member in members) {
        member.selected.forEach { queue.addLast(member to it) }
        for (dep in member.pkg.dependencies) {
          if (!dep.optional) dependency(member, dep.alias, null, false, member.pkg.name)
        }
      }
      while (queue.isNotEmpty()) {
        val (member, parent) = queue.removeFirst()
        val source = member.implied[parent] ?: "${member.pkg.name}/$parent"
        for (entry in member.pkg.definitions[parent].orEmpty()) {
          when {
            entry.startsWith("dep:") -> dependency(member, entry.removePrefix("dep:"), null, false, source)
            '/' in entry -> {
              val alias = entry.substringBefore('/')
              if (!alias.endsWith('?')) enable(member, alias, source)
              dependency(member, alias.removeSuffix("?"), entry.substringAfter('/'), alias.endsWith('?'), source)
            }
            else -> enable(member, entry, source)
          }
        }
      }
      for (member in members) {
        val enabled = resolved[member.pkg.directory] ?: continue
        member.sources.keys.retainAll(enabled)
        for (name in enabled) {
          if (!member.enabled(name)) member.sources[name] = Text.msg("rust.features.dependencies")
        }
      }
    }
  }
}

internal data class CargoFlags(val noDefaults: Boolean, val names: List<String>) {
  fun appendTo(command: MutableList<String>) {
    if (noDefaults) command.add("--no-default-features")
    if (names.isNotEmpty()) command.addAll(listOf("--features", names.joinToString(",")))
  }
}

internal fun Settings.resolveFeatures(root: Path, packages: List<CargoPackage>, flags: CargoFlags, target: String): Map<Path, Set<String>> {
  val command = mutableListOf(executable("cargo"), "metadata", "--format-version", "1", "--offline", "--locked")
  val targets = if (target.isNotEmpty()) listOf(target) else buildTargets(root).ifEmpty {
    val rustc = capture(root, listOf(executable("rustc"), "-vV"))
    val host = rustc.stdoutLines.firstOrNull { it.startsWith("host: ") } ?: return emptyMap()
    listOf(host.removePrefix("host: ").trim())
  }
  for (target in targets) command.addAll(listOf("--filter-platform", target))
  flags.appendTo(command)
  val output = capture(root, command)
  if (output.exitCode != 0 || output.isTimeout) return emptyMap()
  val nodes = JsonParser.parseString(output.stdout).asJsonObject.getAsJsonObject("resolve").getAsJsonArray("nodes")
  val members = packages.associateBy { it.cargoId }
  return buildMap {
    for (item in nodes) {
      val node = item.asJsonObject
      val pkg = members[node["id"].asString] ?: continue
      put(pkg.directory, node.getAsJsonArray("features").mapTo(mutableSetOf()) { it.asString })
    }
  }
}

internal data class CargoFeatures(
  val packages: List<CargoPackage> = emptyList(),
  val overrides: Set<String> = emptySet(),
  val resolved: Map<Path, Set<String>> = emptyMap(),
) {
  val members = packages.map { PackageFeatures(it, overrides) }

  init {
    for (workspace in members.groupBy { it.pkg.root }.values) PackageFeatures.resolve(workspace, resolved)
  }

  fun forFile(file: Path): PackageFeatures? =
    members.filter { file.startsWith(it.pkg.directory) }.maxByOrNull { it.pkg.directory.nameCount }

  fun toggle(directory: Path, feature: String): CargoFeatures {
    val member = members.firstOrNull { it.pkg.directory == directory } ?: return this
    if (feature !in member.pkg.definitions || feature in member.implied) return this
    val id = member.pkg.id(feature)
    val otherRoots = packages.filter { it.root != member.pkg.root }.mapTo(mutableSetOf()) { it.directory }
    return copy(overrides = if (id in overrides) overrides - id else overrides + id, resolved = resolved.filterKeys { it in otherRoots })
  }

  fun flags(root: Path): CargoFlags {
    val scope = members.filter { it.pkg.root == root }
    val noDefaults = scope.any { it.pkg.id("default") in overrides }
    val names = sortedSetOf<String>()
    for (member in scope) {
      for (feature in member.selected) {
        if (feature == "default" && !noDefaults) continue
        names.add(if (scope.size == 1) feature else member.pkg.name + "/" + feature)
      }
    }
    return CargoFlags(noDefaults, names.toList())
  }

  fun withPackages(updated: List<CargoPackage>): CargoFeatures {
    val keys = updated.flatMap { pkg -> pkg.definitions.keys.map { pkg.id(it) } }
    return CargoFeatures(updated, overrides.intersect(keys.toSet()))
  }
}

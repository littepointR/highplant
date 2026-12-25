// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.EnvironmentUtil
import com.intellij.util.execution.ParametersListUtil
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

internal data class Settings(
  val tools: String = "",
  val target: String = "",
  val args: String = "",
  val build: String = "",
  val configure: String = "",
  val edition: String = "2021",
) {
  companion object {
    val editions = listOf("2015", "2018", "2021", "2024")
    private val keys = listOf("tools", "target", "args", "build", "configure")
    fun load(project: Project): Settings {
      val p = PropertiesComponent.getInstance(project)
      val values = keys.map { p.getValue("highplant.$it", "") }
      val edition = p.getValue("highplant.rust.edition")?.takeIf { it in editions } ?: "2021"
      return Settings(values[0], values[1], values[2], values[3], values[4], edition)
    }
  }

  fun save(project: Project) {
    val store = PropertiesComponent.getInstance(project)
    if (rust) store.setValue("highplant.rust.edition", edition, "2021")
    keys.zip(listOf(tools, target, args, build, configure)).forEach { (key, value) ->
      store.setValue("highplant.$key", value, "")
    }
  }

  fun buildDir(root: Path): Path = root.resolve(build.ifBlank { "cmake-build-debug" }).normalize()

  fun environment(): Map<String, String> {
    val paths = mutableListOf<String>()
    if (tools.isNotBlank()) paths.add(tools)
    if (rust) paths.add(cargoHome().resolve("bin").toString())
    else paths.add(Path.of(PathManager.getHomePath(), "highplant", "build", "bin").toString())
    val env = EnvironmentUtil.getEnvironmentMap()
    env.entries.firstOrNull { it.key.equals("PATH", ignoreCase = SystemInfo.isWindows) }?.value?.let { paths.add(it) }
    if (SystemInfo.isMac) paths.addAll(listOf("/opt/homebrew/bin", "/usr/local/bin"))
    if (SystemInfo.isWindows) paths.add(Path.of(env["ProgramFiles"] ?: "C:\\Program Files", "CMake", "bin").toString())
    val result = mutableMapOf("PATH" to paths.joinToString(File.pathSeparator))
    if (rust && tools.isNotBlank()) {
      val home = Path.of(tools).parent
      if (home?.parent == rustupToolchains()) result["RUSTUP_TOOLCHAIN"] = home.fileName.toString()
    }
    return result
  }

  fun executable(name: String, vararg alternatives: String): String {
    val paths = environment().getValue("PATH").split(File.pathSeparator).filter { it.isNotBlank() }
    for (candidate in listOf(name, *alternatives)) {
      val file = if (SystemInfo.isWindows) "$candidate.exe" else candidate
      if (rust && tools.isNotBlank() && candidate in setOf("cargo", "rustc", "rustfmt")) {
        return Path.of(tools, file).toString()
      }
      for (dir in paths) {
        val path = try {
          Path.of(dir.trim('"'), file)
        }
        catch (_: java.nio.file.InvalidPathException) {
          continue
        }
        if (path.isAbsolute && Files.isRegularFile(path) && Files.isExecutable(path)) return path.toString()
      }
    }
    return if (SystemInfo.isWindows) "$name.exe" else name
  }
}

internal enum class Task {
  BUILD, RUN, DEBUG, TEST, CHECK, FORMAT, CLEAN, RELOAD
}

internal val Task.usesCargoTarget: Boolean
  get() = this in setOf(Task.BUILD, Task.RUN, Task.DEBUG, Task.TEST, Task.CHECK)

internal data class Program(val name: String, val executable: Path)

internal data class NativeTarget(
  val name: String,
  val kind: String,
  val packageName: String?,
  val source: Path?,
  val executable: Path? = null,
  val root: Path? = null,
  val requiredFeatures: List<String> = emptyList(),
) {
  val runnable: Boolean get() = kind in setOf("bin", "example", "EXECUTABLE")
  val testable: Boolean get() = kind in setOf("bin", "example", "lib", "test", "bench")
}

internal class BuildPlan(
  val root: Path,
  val selected: Path?,
  val settings: Settings,
  val task: Task,
  val focus: NativeTarget? = null,
  private val command: List<String>? = null,
  val cargoRun: CargoRun = CargoRun(),
) {
  private val dir = settings.buildDir(root)
  val cargo = rust && Files.isRegularFile(root.resolve("Cargo.toml"))
  val cmake = !rust && Files.isRegularFile(root.resolve("CMakeLists.txt"))
  private val database = dir.resolve("compile_commands.json")
  private val hadDatabase = cmake && Files.isRegularFile(database)
  fun needsReload(): Boolean = cmake && !hadDatabase && Files.isRegularFile(database)

  private val singleOutput = root.resolve(".highplant").resolve(if (SystemInfo.isWindows) "main.exe" else "main")
  private val target = focus?.name ?: settings.target
  val tests = cargo && (task == Task.TEST || cargoRun.tests)
  val arguments: List<String> = buildList {
    if (tests && cargoRun.testNames.isNotEmpty()) {
      add("--exact")
      addAll(cargoRun.testNames)
    }
    addAll(ParametersListUtil.parse(settings.args))
  }
  private val rustPrograms = mutableSetOf<Program>()
  private val cargoTargets = mutableListOf<NativeTarget>()
  var packages: List<CargoPackage> = emptyList()
    private set

  fun commands(): List<List<String>> = when {
    cargo -> rustCommands()
    cmake -> cmakeCommands()
    task == Task.RELOAD || command != null -> error(Text.msg("targets.manifest"))
    else -> fileCommands()
  }

  private fun rustCommands(): List<List<String>> {
    val cmd = mutableListOf(settings.executable("cargo"))
    if (command != null) return listOf(cmd + command)
    when (task) {
      Task.BUILD, Task.DEBUG -> if (tests) cmd.addAll(listOf("test", "--no-run")) else cmd.add("build")
      Task.CHECK -> cmd.add("clippy")
      Task.FORMAT -> cmd.addAll(listOf("fmt", "--all"))
      Task.CLEAN -> cmd.add("clean")
      Task.TEST -> cmd.add("test")
      Task.RUN -> cmd.add(if (tests) "test" else "run")
      Task.RELOAD -> cmd.addAll(listOf("metadata", "--offline", "--no-deps", "--format-version", "1"))
    }
    if (task.usesCargoTarget) {
      if (focus != null) {
        focus.packageName?.let { cmd.addAll(listOf("--package", it)) }
        if (focus.kind == "lib") cmd.add("--lib")
        else cmd.addAll(listOf("--" + focus.kind, focus.name))
      }
      else if (target.isNotBlank() && task in setOf(Task.BUILD, Task.RUN, Task.DEBUG)) {
        cmd.addAll(listOf("--bin", target))
      }
      cargoRun.appendTo(cmd)
    }
    if (task == Task.DEBUG) {
      cargoRun.checkDebugTarget(root)
      cmd.add("--message-format=json-render-diagnostics")
    }
    if (task in setOf(Task.RUN, Task.TEST) && arguments.isNotEmpty()) cmd.addAll(listOf("--") + arguments)
    return listOf(cmd)
  }

  private fun cmakeCommands(): List<List<String>> {
    if (task == Task.FORMAT) return listOf(format())
    val generator = settings.executable("cmake")
    val query = dir.resolve(".cmake/api/v1/query")
    Files.createDirectories(query)
    Files.writeString(query.resolve("codemodel-v2"), "")
    val options = ParametersListUtil.parse(settings.configure)
    val chooseGenerator = !Files.exists(dir.resolve("CMakeCache.txt")) && options.none { it.startsWith("-G") } &&
                          EnvironmentUtil.getValue("CMAKE_GENERATOR").isNullOrBlank()
    val ninja = chooseGenerator && (!SystemInfo.isWindows || Path.of(settings.executable("cl", "clang", "gcc")).isAbsolute)
    val configure = buildList {
      addAll(listOf(generator, "-S", root.toString(), "-B", dir.toString(), "-DCMAKE_BUILD_TYPE=Debug",
                    "-DCMAKE_EXPORT_COMPILE_COMMANDS=ON"))
      if (ninja) addAll(listOf("-G", "Ninja"))
      addAll(options)
    }
    val build = mutableListOf(generator, "--build", dir.toString(), "--config", "Debug", "--parallel")
    if (task == Task.CLEAN) build.addAll(listOf("--target", "clean"))
    else if (target.isNotBlank() && task != Task.TEST) build.addAll(listOf("--target", target))
    return when (task) {
      Task.TEST -> listOf(configure, build, listOf(settings.executable("ctest"), "--test-dir", dir.toString(),
                                                   "-C", "Debug", "--output-on-failure", "--no-tests=error"))
      Task.CHECK -> listOf(configure, checkFile())
      Task.RELOAD -> listOf(configure)
      else -> listOf(configure, build)
    }
  }

  private fun currentFile(): Path {
    val source = selected?.takeIf { it.startsWith(root) && Files.isRegularFile(it) }
    require(source != null) { Text.msg("source.required") }
    return source
  }

  private fun format(): List<String> = if (rust) {
    listOf(settings.executable("rustfmt"), "--edition", settings.edition, currentFile().toString())
  }
  else listOf(settings.executable("clang-format"), "-i", currentFile().toString())

  private fun checkFile(): List<String> = buildList {
    add(tool("clangd/bin/clangd"))
    add("--check=" + currentFile())
    add("--clang-tidy")
    if (cmake) add("--compile-commands-dir=$dir")
  }

  private fun fileCommands(): List<List<String>> {
    if (task == Task.FORMAT) return listOf(format())
    if (task == Task.CLEAN) {
      Files.deleteIfExists(singleOutput)
      return emptyList()
    }
    if (!rust && task == Task.CHECK) return listOf(checkFile())
    val source = currentFile()
    val ext = source.fileName.toString().substringAfterLast('.')
    require(if (rust) ext == "rs" else ext in listOf("c", "C", "cpp", "cc", "cxx", "c++")) { Text.msg("source.required") }
    require(rust || task != Task.TEST) { Text.msg("test.requires.cmake") }
    Files.createDirectories(singleOutput.parent)
    val compiler = when {
      rust -> settings.executable("rustc")
      ext == "c" -> settings.executable("cc", "clang", "gcc", "cl")
      else -> settings.executable("c++", "clang++", "g++", "cl")
    }
    val cmd = mutableListOf(compiler)
    if (SystemInfo.isWindows && Path.of(compiler).fileName.toString().equals("cl.exe", ignoreCase = true)) {
      cmd.addAll(listOf("/nologo", "/Zi", "/Od", "/EHsc", if (ext == "c") "/std:c17" else "/std:c++20",
                       source.toString(), "/Fe:$singleOutput", "/Fo:" + singleOutput.resolveSibling("main.obj"),
                       "/Fd:" + singleOutput.resolveSibling("compile.pdb")))
    }
    else {
      cmd.add("-g")
      if (rust) cmd.addAll(listOf("--edition", settings.edition))
      else cmd.add(if (ext == "c") "-std=c17" else "-std=c++20")
      if (task == Task.TEST) cmd.add("--test")
      cmd.addAll(listOf(source.toString(), "-o", singleOutput.toString()))
    }
    return if (task == Task.TEST) listOf(cmd, listOf(singleOutput.toString())) else listOf(cmd)
  }

  fun recordCargoOutput(line: String): Boolean {
    if (!cargo || !line.startsWith("{")) return false
    val obj = try {
      JsonParser.parseString(line).asJsonObject
    }
    catch (_: com.google.gson.JsonParseException) {
      return false
    }
    if (task == Task.RELOAD && obj.has("packages")) {
      packages = CargoPackage.read(obj, root)
      for (pkg in obj.getAsJsonArray("packages").map { it.asJsonObject }) {
        for (item in pkg.getAsJsonArray("targets").map { it.asJsonObject }) {
          val kind = item.getAsJsonArray("kind").firstOrNull()?.asString ?: continue
          val flag = when (kind) {
            "bin", "example", "test", "bench" -> kind
            "lib", "rlib", "cdylib", "dylib", "staticlib", "proc-macro" -> "lib"
            else -> continue
          }
          val required = item.getAsJsonArray("required-features")?.map { it.asString }.orEmpty()
          cargoTargets.add(NativeTarget(item["name"].asString, flag, pkg["name"].asString, Path.of(item["src_path"].asString),
                                        root = root, requiredFeatures = required))
        }
      }
      return true
    }
    val reason = obj["reason"]?.asString ?: return false
    if (reason == "compiler-artifact" && obj["executable"]?.isJsonPrimitive == true) {
      val item = obj.getAsJsonObject("target")
      val isTest = obj.getAsJsonObject("profile")?.get("test")?.asBoolean == true
      val matches = focus == null || focus.source == Path.of(item["src_path"].asString)
      if (matches && tests == isTest && (isTest || item.getAsJsonArray("kind").any { it.asString == "bin" || it.asString == "example" })) {
        rustPrograms.add(Program(item["name"].asString, Path.of(obj["executable"].asString)))
      }
    }
    return true
  }

  fun programs(): List<Program> {
    val programs = when {
      cargo -> rustPrograms.toList()
      cmake -> cmakeTargets().mapNotNull { item -> item.executable?.let { Program(item.name, it) } }
      else -> listOf(Program("main", singleOutput))
    }
    return programs.filter { Files.isRegularFile(it.executable) && (target.isBlank() || it.name == target || (!cargo && !cmake)) }
  }

  fun targets(): List<NativeTarget> = if (cmake) cmakeTargets() else cargoTargets.toList()

  private fun cmakeTargets(): List<NativeTarget> {
    val reply = dir.resolve(".cmake/api/v1/reply")
    fun read(path: Path): JsonObject = JsonParser.parseString(Files.readString(path)).asJsonObject
    fun entry(file: String): JsonObject {
      require(file == Path.of(file).fileName.toString())
      return read(reply.resolve(file))
    }
    val index = Files.list(reply).use { files ->
      files.filter { it.fileName.toString().startsWith("index-") }.max(Comparator.naturalOrder()).orElseThrow()
    }
    val model = entry(read(index)["reply"].asJsonObject["codemodel-v2"].asJsonObject["jsonFile"].asString)
    val configs = model.getAsJsonArray("configurations")
    val config = configs.firstOrNull { it.asJsonObject["name"].asString == "Debug" } ?: configs.first()
    return config.asJsonObject.getAsJsonArray("targets").mapNotNull { item ->
      val meta = entry(item.asJsonObject["jsonFile"].asString)
      val kind = meta["type"].asString
      if (kind == "UTILITY") return@mapNotNull null
      val output = if (kind == "EXECUTABLE") {
        meta.getAsJsonArray("artifacts")?.firstOrNull()?.asJsonObject?.get("path")?.asString?.let { dir.resolve(it).normalize() }
      }
      else null
      val source = meta.getAsJsonArray("sources")?.firstOrNull { it.asJsonObject["isGenerated"]?.asBoolean != true }
        ?.asJsonObject?.get("path")?.asString?.let { root.resolve(it).normalize() }
      NativeTarget(meta["name"].asString, kind, null, source, output)
    }
  }
}

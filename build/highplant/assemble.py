#!/usr/bin/env python3
# Copyright highplant contributors. Licensed under Apache-2.0.
"""Build portable highplant distributions from the pinned open-source platform."""

import argparse
import gzip
import hashlib
import json
import os
import plistlib
import shutil
import subprocess
import tarfile
import tempfile
import zipfile
from pathlib import Path
from xml.etree import ElementTree as XML

from brand import EDITIONS, icon, image_bytes, raster, splash

BASE = Path(__file__).resolve().parent
DEPS = json.loads((BASE / "downloads.json").read_text())
VERSION = "0.1.2"
REPO = "https://github.com/littepointR/highplant"
NATIVE = {"rust", "cpp"}
PLATFORMS = {
  "linux-x64": ("Linux", "amd64", "linux", "amd64"),
  "windows-x64": ("Windows", "amd64", "windows", "amd64"),
  "macos-arm64": ("macOS", "aarch64", "darwin", "arm64"),
}
EXTENSIONS = {
  "java": ["java", "gradle", "pom"],
  "kotlin": ["kt", "kts"],
  "python": ["py", "pyi", "ipynb"],
  "rust": ["rs", "toml"],
  "cpp": ["c", "cc", "cpp", "cxx", "c++", "h", "hxx", "hpp", "hh", "ipp", "inl", "tpp", "cppm", "ixx", "cmake"],
}


def sha256(path):
  with path.open("rb") as stream:
    return hashlib.file_digest(stream, "sha256").hexdigest()


def fetch(cache, dependency):
  entry = DEPS[dependency]
  file = cache / entry["url"].split("/")[-1]
  if not file.exists():
    tmp = file.with_suffix(file.suffix + ".partial")
    print("Download", file.name, flush=True)
    subprocess.run(["curl", "--fail", "--retry", "4", "--location", "--silent", "--show-error",
                    "--proto", "=https", "--output", tmp, entry["url"]], check=True)
    if sha256(tmp) != entry["sha256"]:
      raise ValueError(f"Digest mismatch for {tmp}")
    tmp.replace(file)
  elif sha256(file) != entry["sha256"]:
    raise ValueError(f"Digest mismatch for {file}")
  return file


def extract(source, dest, include=lambda _: True, strip=0):
  with zipfile.ZipFile(source) as archive:
    for entry in archive.infolist():
      if entry.is_dir() or not include(entry.filename):
        continue
      relative = Path(*entry.filename.split("/")[strip:])
      if relative.is_absolute() or ".." in relative.parts:
        raise ValueError(entry.filename)
      file = dest / relative
      file.parent.mkdir(parents=True, exist_ok=True)
      with archive.open(entry) as f, file.open("wb") as out:
        shutil.copyfileobj(f, out, 1024 * 1024)
      file.chmod(0o755 if entry.external_attr >> 16 & 0o111 else 0o644)


def platform_tree(cache, key):
  archive = fetch(cache, key)
  folder = cache / (key + "-" + DEPS[key]["sha256"][:12])
  if not folder.exists():
    with tempfile.TemporaryDirectory(dir=cache) as scratch:
      path = Path(scratch) / "tree"
      extract(archive, path)
      path.rename(folder)
  return folder


def customize_jar(source, target, edition):
  name = "highplant-" + edition
  namespace = "http://jetbrains.org/intellij/schema/application-info"
  XML.register_namespace("", namespace)
  with zipfile.ZipFile(source) as old, zipfile.ZipFile(target, "w") as jar:
    app = next(n for n in old.namelist() if n.endswith("ApplicationInfo.xml"))
    root = XML.fromstring(old.read(app))
    names = root.find(f"{{{namespace}}}names")
    names.attrib.clear()
    names.attrib.update(product=name, fullname=name, script=name, motto=EDITIONS[edition][1])
    vendor = root.find(f"{{{namespace}}}company")
    vendor.attrib.clear()
    vendor.attrib.update(name="highplant", url=REPO)
    xml = XML.tostring(root, encoding="utf-8")
    for file in old.namelist():
      if file == "__index__":
        continue
      if file == app:
        data = b"<!-- highplant modified the product name and artwork. -->\n" + xml
      elif file.endswith(".svg") and file.startswith(("idea-ce", "pycharm-ce")):
        data = icon(edition, 16 if "_16" in file else 128)
      elif file.endswith(("_logo.png", "_logo@2x.png")):
        data = splash(edition, VERSION, 2 if "@2x" in file else 1)
      else:
        data = old.read(file)
      jar.writestr(file, data)


def link_or_copy(src, dst):
  try:
    os.link(src, dst)
  except OSError:
    shutil.copy2(src, dst)


def layout(source, home, edition, target_os, arch):
  system = {"Linux": "linux", "macOS": "mac", "Windows": "win"}[target_os]
  name = "highplant-" + edition
  info = json.loads((source / "product-info.json").read_text())
  specific = next(row for row in info["launch"] if row["os"] == target_os and row["arch"] == arch)
  mac = system == "mac"
  windows = system == "win"
  prefix = "../" if mac else ""
  resources = home / "Resources" if mac else home
  resources.mkdir(parents=True, exist_ok=True)
  info.update(name=name, productVendor="highplant", dataDirectoryName=name + "-2026.3",
              envVarBaseName=name.replace("-", "_").upper(), svgIconPath=prefix + "bin/" + name + ".svg",
              launch=[specific], fileExtensions=["*." + ext for ext in EXTENSIONS[edition]])
  jbr = "jbr/Contents/Home" if mac else "jbr"
  specific["javaExecutablePath"] = prefix + jbr + ("/bin/java.exe" if windows else "/bin/java")
  specific["launcherPath"] = prefix + ("MacOS/" if mac else "bin/") + name + (".exe" if windows else "")
  if system == "linux":
    specific["startupWmClass"] = "jetbrains-" + name
  vm = source / specific["vmOptionsFilePath"]
  specific["vmOptionsFilePath"] = prefix + "bin/" + name + ".vmoptions"
  args = specific["additionalJvmArguments"]
  args[:] = [s for s in args if not s.startswith(("-Didea.vendor.name=", "-Didea.paths.selector="))]
  args.extend(["-Didea.vendor.name=highplant", "-Didea.paths.selector=" + info["dataDirectoryName"],
               "-Dhighplant.edition=" + edition, "-Dhighplant.version=" + VERSION,
               "-Dide.no.platform.update=true", "-Dide.native.launcher=true"])
  if windows:
    # The Windows shell bridge expects a registered application and a <script>64.exe launcher.
    args.append("-Dide.win.shell.integration.disabled=true")
  if edition in NATIVE:
    args.append("-Djdk.auto.setup=false")
  skip = {"Kotlin", "compose-ide-plugin", "android-gradle-declarative-lang-ide"} if edition not in ("kotlin", "python") else set()
  if edition in NATIVE:
    skip.update({"gradle-plugin", "gradle-java-plugin", "android-gradle-dsl", "maven-plugin", "Groovy",
                 "groovy-live-templates", "groovy-scripting", "eclipse", "javaFX", "junit", "testng"})
  excluded = tuple("plugins/" + s + "/" for s in skip)
  removed = {row["name"] for row in info["layout"] if any(p.startswith(excluded) for p in row.get("classPath", []))}
  if "Kotlin" in skip:
    removed.update(["com.intellij.modules.kotlin", "com.intellij.modules.compose"])
  if "gradle-java-plugin" in skip:
    removed.update(["com.intellij.modules.gradle.java", "org.jetbrains.plugins.gradle.java"])
  # The universal ZIP lists the aliases of its Linux build.
  removed.update(module for module in info["modules"] if module.startswith(("com.intellij.modules.os.", "com.intellij.modules.arch.")))
  aliases = {
    "linux": ["os.linux", "os.unix", "os.xwindow"],
    "mac": ["os.mac", "os.unix"],
    "win": ["os.windows"],
  }[system]
  aliases.append("arch.arm64" if arch == "aarch64" else "arch.x86_64")
  markers = ["com.intellij.modules." + suffix for suffix in aliases]
  info["layout"] = [row for row in info["layout"] if row["name"] not in removed]
  info["layout"].extend({"name": marker, "kind": "pluginAlias"} for marker in markers)
  info["modules"] = sorted((set(info["modules"]) - removed).union(markers))
  info["bundledPlugins"] = [p for p in info["bundledPlugins"] if p not in removed]
  if edition in NATIVE:
    for module in ["debug", "jsonrpc.debug"]:
      jar = f"intellij.libraries.eclipse.lsp4j.{module}.jar"
      if jar not in specific["bootClassPathJarNames"]:
        specific["bootClassPathJarNames"].append(jar)
    plugin = "io.highplant." + edition
    info["bundledPlugins"].append(plugin)
    info["layout"].append({"name": plugin, "kind": "plugin", "classPath": [f"plugins/{name}/lib/{name}.jar"]})
  (resources / "product-info.json").write_text(json.dumps(info, ensure_ascii=False, indent=2) + "\n")

  for entry in source.iterdir():
    if entry.name in ("bin", "plugins", "lib", "product-info.json", "Install-Linux-tar.txt"):
      continue
    if entry.is_dir():
      shutil.copytree(entry, home / entry.name, copy_function=link_or_copy)
    else:
      link_or_copy(entry, home / entry.name)
  for plugin in (source / "plugins").iterdir():
    if plugin.name not in skip:
      shutil.copytree(plugin, home / "plugins" / plugin.name, copy_function=link_or_copy)
  app = "intellij.pycharm.community.jar" if edition == "python" else "intellij.idea.community.customization.jar"
  shutil.copytree(source / "lib", home / "lib", ignore=shutil.ignore_patterns(app), copy_function=link_or_copy)
  customize_jar(source / "lib" / app, home / "lib" / app, edition)
  bin_dir = home / "bin"
  bin_dir.mkdir()
  shutil.copy2(vm, bin_dir / (name + ".vmoptions"))
  shutil.copy2(source / "bin" / system / "idea.properties", bin_dir / "idea.properties")
  for file in (source / "bin" / system / arch).iterdir():
    if file.suffix not in {".ico", ".png", ".bat", ".sh"}:
      link_or_copy(file, bin_dir / file.name)
  (bin_dir / (name + ".svg")).write_bytes(icon(edition))
  if mac:
    (resources / (name + ".icns")).write_bytes(image_bytes(raster(edition, 1024), "ICNS"))
    (home / "Info.plist").write_bytes(plistlib.dumps({
      "CFBundleName": name, "CFBundleDisplayName": name, "CFBundleExecutable": name,
      "CFBundleIdentifier": "io.highplant." + edition, "CFBundleIconFile": name + ".icns",
      "CFBundlePackageType": "APPL", "CFBundleShortVersionString": VERSION, "CFBundleVersion": VERSION,
      "NSHighResolutionCapable": True, "NSRequiresAquaSystemAppearance": False,
      "LSMultipleInstancesProhibited": False, "LSMinimumSystemVersion": "15.0" if edition == "rust" else "13.0",
      "CFBundleDocumentTypes": [{"CFBundleTypeExtensions": EXTENSIONS[edition], "CFBundleTypeRole": "Editor",
                                 "CFBundleTypeName": EDITIONS[edition][1], "LSHandlerRank": "Alternate"}],
    }))
  elif windows:
    (bin_dir / (name + ".ico")).write_bytes(image_bytes(raster(edition, 256), "ICO"))
  else:
    (bin_dir / (name + ".png")).write_bytes(image_bytes(raster(edition, 256)))
  return resources / specific["launcherPath"]


def compile_launcher(home, path, goos, goarch):
  path.parent.mkdir(exist_ok=True)
  flags = "-s -w"
  with tempfile.TemporaryDirectory() as tmp:
    src = Path(tmp) / "launcher"
    shutil.copytree(BASE / "launcher", src)
    if goos == "windows":
      flags += " -H windowsgui"
      subprocess.run(["rsrc", "-arch", "amd64", "-ico", path.with_suffix(".ico"), "-o", "icon.syso"], cwd=src, check=True)
    env = {**os.environ, "GOOS": goos, "GOARCH": goarch, "CGO_ENABLED": "0"}
    subprocess.run(["go", "build", "-trimpath", "-buildvcs=false", "-ldflags", flags, "-o", path, "."],
                   env=env, cwd=src, check=True)
  shutil.copy2(BASE / "licenses/Go.txt", home / "license")
  path.chmod(0o755)


def install_runtime(cache, platform, home):
  archive = fetch(cache, "runtime-" + platform)
  with tempfile.TemporaryDirectory(dir=home.parent) as temp:
    with tarfile.open(archive) as tar:
      tar.extractall(temp, filter="data")
    root, = Path(temp).iterdir()
    root.rename(home / "jbr")


def build_tools(cache, platform, home):
  root = home / "highplant/build"
  for name in ("cmake", "ninja", "format"):
    wheel = fetch(cache, name + "-" + platform)
    extract(wheel, home / "license" / name, lambda n: ".dist-info/licenses/" in n, strip=2)
    if name == "cmake":
      extract(wheel, root, lambda n: n.startswith("cmake/data/") and
              n not in {"cmake/data/bin/cmake-gui.exe", "cmake/data/bin/ccmake"}, strip=2)
    elif name == "ninja":
      extract(wheel, root / "bin", lambda n: ".data/scripts/ninja" in n, strip=2)
    else:
      extract(wheel, root, lambda n: n.startswith("clang_format/data/bin/"), strip=2)
  for file in (root / "bin").iterdir():
    file.chmod(0o755)


def native_tools(cache, edition, platform, home):
  directory = home / "highplant"
  directory.mkdir()
  adapter = fetch(cache, "debugger-" + platform)
  extract(adapter, directory / "debugger",
          lambda n: n.startswith(("extension/adapter/", "extension/lldb/", "extension/lang_support/")), strip=1)
  archive = fetch(cache, edition + "-" + platform)
  if edition == "cpp":
    extract(archive, directory / "clangd", strip=1)
    build_tools(cache, platform, home)
  elif platform == "windows-x64":
    extract(archive, directory, lambda n: n == "rust-analyzer.exe")
  else:
    with gzip.open(archive, "rb") as src, (directory / "rust-analyzer").open("wb") as dest:
      shutil.copyfileobj(src, dest)
    (directory / "rust-analyzer").chmod(0o755)
  for binary in ("debugger/adapter/codelldb", "debugger/lldb/bin/lldb-server", "debugger/lldb/bin/lldb",
                 "debugger/lldb/bin/lldb-argdumper", "clangd/bin/clangd"):
    path = directory / binary
    if path.exists():
      path.chmod(0o755)
  for file in ("CodeLLDB", "LLDB", "cpython", *(["rust-analyzer"] if edition == "rust" else [])):
    shutil.copy2(BASE / "licenses" / (file + ".txt"), home / "license")


def kotlin_compiler(cache, *, toml=False):
  source = platform_tree(cache, "idea")
  compiler = source / "plugins/Kotlin/kotlinc/bin/kotlinc"
  jars = sorted((source / "lib").glob("*.jar"))
  runner = source / "plugins/platform-testRunner-plugin/lib/modules"
  jars.extend(runner / f"intellij.platform.{module}.jar" for module in ("testRunner", "smRunner"))
  if toml:
    jars.append(source / "plugins/toml/lib/intellij.toml.core.jar")
  classes = os.pathsep.join(str(f) for f in jars)
  return ["bash", compiler, "-jvm-target", "21", "-classpath", classes, "-J-Xmx1900m"]


def generate_rust_parser(cache, work):
  grammar = BASE / "rust/grammar"
  flex = fetch(cache, "jflex")
  skeleton = work / "idea-flex.skeleton"
  with zipfile.ZipFile(flex) as jflex:
    skeleton.write_bytes(jflex.read("jflex/idea-flex.skeleton"))
  subprocess.run(["java", "-jar", flex, "--quiet", "--skel", skeleton, "-d", work,
                  grammar / "RustLexer.flex"], check=True)
  home = platform_tree(cache, "idea")
  classpath = os.pathsep.join([str(fetch(cache, "grammar-kit")), str(home / "lib/*")])
  subprocess.run(["java", "-Djava.awt.headless=true", f"-Didea.home.path={home}", "-cp", classpath,
                  "org.intellij.grammar.Main", work, grammar / "RustParser.bnf"], check=True)
  return sorted(work.rglob("*.java"))


def compile_plugin(cache, plugin, edition):
  sources = sorted((BASE / "plugin/src").glob("*.kt"))
  plugin.parent.mkdir(parents=True, exist_ok=True)
  compiler = kotlin_compiler(cache, toml=edition == "rust")
  if edition != "rust":
    subprocess.run(compiler + sources + ["-d", plugin], check=True)
    return
  with tempfile.TemporaryDirectory(dir=plugin.parent) as scratch:
    work = Path(scratch)
    generated = generate_rust_parser(cache, work)
    classes = work / "classes"
    sources += sorted((BASE / "rust/src").glob("*.kt"))
    subprocess.run(compiler + sources + generated + ["-d", classes], check=True)
    classpath = os.pathsep.join([compiler[compiler.index("-classpath") + 1], str(classes)])
    subprocess.run(["javac", "-proc:none", "--release", "21", "-classpath", classpath,
                    "-d", classes, *generated], check=True)
    with zipfile.ZipFile(plugin, "w", zipfile.ZIP_DEFLATED) as jar:
      for file in sorted(classes.rglob("*")):
        if file.is_file():
          jar.write(file, file.relative_to(classes))


def write_plugin(home, plugin, edition):
  name = "highplant-" + edition
  directory = home / "plugins" / name / "lib"
  directory.mkdir(parents=True, exist_ok=True)
  path = directory / (name + ".jar")
  shutil.copy2(plugin, path)
  files = BASE / "plugin/resources"
  extensions = (BASE / "rust/extensions.xml").read_text() if edition == "rust" else ""
  toml = '<depends optional="true" config-file="highplant-toml.xml">org.toml.lang</depends>' if edition == "rust" else ""
  actions = ""
  if edition == "rust":
    groups = XML.parse(BASE / "rust/actions.xml").getroot()
    actions = "".join(XML.tostring(item, encoding="unicode") for item in groups)
  with zipfile.ZipFile(path, "a", zipfile.ZIP_DEFLATED) as jar:
    for resource in sorted(files.rglob("*")):
      if resource.is_file():
        content = resource.read_text().replace("@EDITION@", edition).replace("@VERSION@", VERSION)
        content = content.replace("@TOOL@", EDITIONS[edition][2]).replace("@LANG@", EDITIONS[edition][1])
        content = content.replace("@WINDOW_ICON@", "/icons/cargo.svg" if edition == "rust" else "AllIcons.Nodes.ModuleGroup")
        content = content.replace("@CHECK_ICON@", "/icons/externalLinter.svg" if edition == "rust" else "AllIcons.General.InspectionsOK")
        content = content.replace("@FORMAT_ICON@", "/icons/cargoFormat.svg" if edition == "rust" else "AllIcons.Actions.ReformatCode")
        content = content.replace("@RUST_EXTENSIONS@", extensions).replace("@RUST_ACTIONS@", actions).replace("@RUST_TOML@", toml)
        jar.writestr(resource.relative_to(files).as_posix(), content)
    if edition == "rust":
      resources = BASE / "rust/resources"
      for resource in sorted(resources.rglob("*")):
        if resource.is_file():
          jar.write(resource, resource.relative_to(resources))
    jar.writestr("META-INF/pluginIcon.svg", icon(edition, 40))


def add_notices(home, edition):
  shutil.copy2(BASE / "licenses/Apache-2.0.txt", home / "license")
  changes = [
    f"highplant-{edition} {VERSION}",
    REPO,
    "",
    "This independent distribution uses JetBrains Open-Source Build 2026.3.2.",
    "The highplant contributors changed the product names, artwork, platform layout, launcher and plugin selection.",
    "The upstream notices and licenses apply to their respective components.",
    "The highplant code uses the Apache License 2.0. See license/Apache-2.0.txt.",
    "The launcher uses Go. See license/Go.txt.",
    "The release includes the sources of JetBrains Runtime 25.0.5.1b635.117.",
    f"{REPO}/releases/download/v{VERSION}/JetBrainsRuntime-25.0.5.1b635.117-sources.tar.gz",
    "See jbr for the runtime license files.",
  ]
  if edition in NATIVE:
    changes += [
      "This edition adds a highplant plugin for project tasks, language services and debugging.",
      "It includes CodeLLDB 1.12.3, LLDB 22.1.8 and Python 3.12.",
      "See license/CodeLLDB.txt, license/LLDB.txt and license/cpython.txt.",
      "Rust uses rust-analyzer 2026-12-21. See license/rust-analyzer.txt." if edition == "rust"
      else "C and C++ use clangd 23.1.0. See highplant/clangd/LICENSE.TXT.",
    ]
  if edition == "rust":
    shutil.copy2(BASE / "licenses/IntelliJ-Rust.txt", home / "license")
    changes += [
      "The grammar, Rust file icons and some Cargo icons come from the MIT-licensed IntelliJ Rust project.",
      "See license/IntelliJ-Rust.txt.",
      "https://github.com/intellij-rust/intellij-rust/tree/c6657c02bb62075bf7b7ceb84d000f93dda34dc1",
    ]
  if edition == "cpp":
    changes += [
      "The build tools include CMake 3.31.10, Ninja 1.13.2 and clang-format 23.1.8.",
      "See highplant/build/doc, license/cmake, license/ninja and license/format.",
    ]
  (home / "HIGHPLANT.txt").write_text("\n".join(changes) + "\n")
  shutil.copy2(BASE / "GUIDE.md", home / "GUIDE.md")


def assemble(cache, stage, edition, platform, plugin):
  target_os, arch, goos, goarch = PLATFORMS[platform]
  name = "highplant-" + edition
  mac = goos == "darwin"
  root = stage / (name + (".app" if mac else ""))
  root.mkdir()
  home = root / "Contents" if mac else root
  source = platform_tree(cache, "python" if edition == "python" else "idea")
  executable = layout(source, home, edition, target_os, arch)
  compile_launcher(home, executable, goos, goarch)
  install_runtime(cache, platform, home)
  if edition in NATIVE:
    write_plugin(home, plugin, edition)
    native_tools(cache, edition, platform, home)
  add_notices(home, edition)
  return root


def pack(root, dest, edition, platform):
  path = dest / f"highplant-{edition}-{VERSION}-{platform}"
  if platform == "windows-x64":
    path = Path(str(path) + ".zip")
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED, compresslevel=4) as archive:
      for file in sorted(root.rglob("*")):
        if file.is_file():
          archive.write(file, file.relative_to(root.parent))
  else:
    path = Path(str(path) + ".tar.gz")
    def permissions(entry):
      entry.uid = entry.gid = 0
      entry.uname = entry.gname = ""
      if entry.isdir() or entry.isfile():
        entry.mode = 0o755 if entry.isdir() or entry.mode & 0o111 else 0o644
      return entry

    with tarfile.open(path, "w:gz", compresslevel=4) as archive:
      archive.add(root, arcname=root.name, filter=permissions)
  print(sha256(path), path.name, flush=True)


def main():
  cli = argparse.ArgumentParser(description=__doc__)
  cli.add_argument("--platform", choices=PLATFORMS, required=True)
  cli.add_argument("--edition", choices=EDITIONS, required=True)
  cli.add_argument("--cache", type=Path, required=True)
  cli.add_argument("--output", type=Path, required=True)
  cli.add_argument("--unpacked", action="store_true", help="Keep a directory for local tests.")
  cli.add_argument("--plugin", type=Path, help="Use an existing highplant plugin build.")
  args = cli.parse_args()
  cache, dest = args.cache.resolve(), args.output.resolve()
  for folder in [cache, dest]:
    folder.mkdir(parents=True, exist_ok=True)
  with tempfile.TemporaryDirectory(dir=dest) as scratch:
    stage = Path(scratch)
    plugin = args.plugin
    if args.edition in NATIVE and not plugin:
      plugin = stage / "plugin.jar"
      compile_plugin(cache, plugin, args.edition)
    root = assemble(cache, stage, args.edition, args.platform, plugin)
    if args.unpacked:
      root.rename(dest / root.name)
    else:
      pack(root, dest, args.edition, args.platform)


if __name__ == "__main__":
  main()

#!/usr/bin/env python3
"""Exercise the installed IDE with an isolated project and settings."""

import argparse
import os
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import zipfile
from pathlib import Path

NATIVE = ("rust", "cpp")
SAMPLES = {
  "java": ("com.intellij.java", "Example.java",
           "class Example { int value() { int answer = 42; return answer; } }\n"),
  "kotlin": ("org.jetbrains.kotlin", "Example.kt",
             "fun value(): Int { val answer = 42; return answer }\n"),
  "python": ("PythonCore", "example.py", "def value():\n    answer = 42\n    return answer\n"),
}


NATIVE_PROBE_SOURCES = ("Probe.kt", "RustChecks.kt", "CargoChecks.kt", "LaunchChecks.kt")
TEST_RUNNER_MODULES = ("intellij.platform.testRunner", "intellij.platform.smRunner")


def compile_probe(cache, plugin, probe):
  sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
  from assemble import BASE, kotlin_compiler

  args = kotlin_compiler(cache)
  if plugin:
    args[args.index("-classpath") + 1] += os.pathsep + str(plugin)
  sources = NATIVE_PROBE_SOURCES if plugin else ["LanguageProbe.kt"]
  subprocess.run(args + [BASE / "tests" / source for source in sources] + ["-d", probe], check=True)


def check_editor(home, edition, work, tools, compiler_env=None):
  native = edition in NATIVE
  probe = tools / ("native.jar" if native else "language.jar")
  compiler = tools / "kotlinc"
  if edition == "kotlin":
    shutil.copytree(home / "plugins/Kotlin/kotlinc", compiler)
  if not probe.exists():
    java = home / "jbr/bin" / ("java.exe" if os.name == "nt" else "java")
    classes = sorted((home / "lib").glob("*.jar"))
    if native:
      classes.append(home / f"plugins/{home.name}/lib/{home.name}.jar")
      runner = home / "plugins/platform-testRunner-plugin/lib/modules"
      classes.extend(runner / f"{name}.jar" for name in TEST_RUNNER_MODULES)
    classpath = os.pathsep.join(path.relative_to(home).as_posix() for path in classes)
    directory = Path(__file__).resolve().parent
    sources = [directory / source for source in NATIVE_PROBE_SOURCES] if native else [directory / "LanguageProbe.kt"]
    subprocess.run([java, "-Xmx1900m", "--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow",
                    f"-Dkotlin.home={compiler}", "-jar", compiler / "lib/kotlin-compiler.jar",
                    "-jvm-target", "21", "-classpath", classpath, *sources, "-d", probe],
                   check=True, cwd=home, timeout=200)
  for language in (["cpp", "c"] if edition == "cpp" else [edition]):
    run_probe(home, edition, language, probe, work / language, compiler_env)


def extract_sample(home, name, language, root):
  with zipfile.ZipFile(home / f"plugins/{name}/lib/{name}.jar") as jar:
    prefix = f"examples/{language}/"
    for entry in jar.namelist():
      if entry.startswith(prefix) and not entry.endswith("/"):
        dest = root / entry.removeprefix(prefix)
        if not dest.resolve().is_relative_to(root):
          raise ValueError(entry)
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(jar.read(entry))


def split_sample(root, language):
  if language == "rust":
    source = root / "src/main.rs"
    function, main = source.read_text().split("fn main()", 1)
    (root / "src/arithmetic.rs").write_text("pub " + function)
    (root / "src/board").mkdir()
    (root / "src/board/mod.rs").write_text("""pub enum CountingMode { EdgeAlignedUp }
pub struct Controller { pub pin: i32 }
impl Controller {
    pub fn set_duty(&mut self, _mode: CountingMode, duty: i32) { self.pin = duty; }
}
""")
    (root / "chip_macros/src").mkdir(parents=True)
    (root / "chip_macros/Cargo.toml").write_text("""[package]
name = "chip_macros"
version = "0.1.0"
edition = "2021"

[lib]
proc-macro = true
""")
    (root / "chip_macros/src/lib.rs").write_text("""use proc_macro::TokenStream;

#[proc_macro]
pub fn twice(input: TokenStream) -> TokenStream {
    format!("({input}) * 2u32").parse().unwrap()
}

#[proc_macro_attribute]
pub fn board_entry(_: TokenStream, item: TokenStream) -> TokenStream {
    format!("#[inline] {item}").parse().unwrap()
}

#[proc_macro_derive(HasTimer)]
pub fn timer(_: TokenStream) -> TokenStream {
    "impl Clock { fn timer() -> u32 { 1000 } }".parse().unwrap()
}
""")
    with (root / "Cargo.toml").open("a") as manifest:
      manifest.write("""
[dependencies]
chip_macros = { path = "chip_macros" }

[features]
default = ["sensor"]
sensor = []
no-battery = []
""")
    setup = """use chip_macros::{board_entry, twice, HasTimer};

macro_rules! ticks { ($n:expr) => { $n * 1000 } }

#[derive(HasTimer)]
struct Clock;

#[board_entry]
fn pulse() -> u32 { twice!(21) }

#[cfg(feature = "no-battery")]
fn mode() -> &'static str { "USB" }

#[cfg(not(feature = "no-battery"))]
fn mode() -> u32 { 123 }

"""
    main = main.replace("    println!", """    let pin = answer;
    let mut fan = Controller { pin: pin };
    fan.set_duty(CountingMode::EdgeAlignedUp, 1_000);
    let source = mode();
    let state = Controller {
        #[cfg(feature = "no-battery")]
        pin: 0,
        #[cfg(not(feature = "no-battery"))]
        pin: fan.pin,
    };
    #[cfg(all(not(feature = "no-battery"), feature = "sensor"))]
    { fan.set_duty(CountingMode::EdgeAlignedUp, 500); }
    std::fs::write("mode.txt", format!("{source} {}", state.pin)).unwrap();
    assert_eq!(Clock::timer(), ticks!(1));
    assert_eq!(pulse(), twice!(21));
    println!""")
    source.write_text("mod arithmetic;\nmod board;\nuse board::{Controller, CountingMode};\nuse arithmetic::add;\n" + setup + "fn main()" + main)
    (root / "build.rs").write_text("""fn main() {
    println!("cargo:rerun-if-changed=src/main.rs");
    if std::fs::read_to_string("src/main.rs").unwrap().contains("/* slow check */") {
        std::fs::write("check-started", "1").unwrap();
        std::thread::sleep(std::time::Duration::from_secs(7));
    }
}
""")
  else:
    source = root / ("main." + language)
    include, function, main = source.read_text().split("\n\n", 2)
    other = root / "calculator"
    other.mkdir()
    (other / "add.h").write_text("int add(int left, int right);\n")
    (other / ("add." + language)).write_text('#include "add.h"\n' + function + "\n")
    source.write_text(include + '\n#include "add.h"\n\n' + main)
    with (root / "CMakeLists.txt").open("a") as build:
      build.write(f"\ntarget_sources(hello PRIVATE calculator/add.{language})\n")
      build.write("target_include_directories(hello PRIVATE calculator)\n")


def check_server_exit(content):
  before, closed, after = content.partition("Highplant test project closed")
  events = [line for line in before.splitlines() if "NativeServer@" in line]
  started = sum("LSP server process started:" in line for line in events)
  exited = sum("LSP server process terminated." in line for line in events)
  if not closed or not started or started != exited:
    raise RuntimeError(f"Before project close, {started} language servers started and {exited} stopped. Close event: {bool(closed)}")
  late = any("NativeServer@" in line and "LSP server process" in line for line in after.splitlines())
  if "Language servers still active on project close" in before or late:
    raise RuntimeError("A language server outlived the test project.")
  print(f"All {exited} language servers stopped before the project closed.", flush=True)


def run_probe(home, edition, language, probe, work, compiler_env=None):
  name = "highplant-" + edition
  program = home / "bin" / (name + ".exe" if os.name == "nt" else name)
  root = work / ("test project " + language)
  plugin = work / "plugins/probe/lib/probe.jar"
  plugin.parent.mkdir(parents=True)
  listener = ""
  modules = ""
  if edition in NATIVE:
    dependency, activity = f"io.highplant.{edition}", "Probe"
    dependencies = "".join(f'<module name="{module}"/>' for module in TEST_RUNNER_MODULES)
    modules = f"<dependencies>{dependencies}</dependencies>"
    listener = """<applicationListeners>
        <listener class="io.highplant.tests.CloseProbe" topic="com.intellij.openapi.project.ProjectCloseListener"/>
      </applicationListeners>"""
    source = {"cpp": "main.cpp", "c": "main.c", "rust": "src/main.rs"}[language]
    extract_sample(home, name, language, root)
    split_sample(root, language)
  else:
    dependency, source, content = SAMPLES[edition]
    activity = "LanguageProbe"
    root.mkdir()
    (root / source).write_text(content)
  shutil.copyfile(probe, plugin)
  with zipfile.ZipFile(plugin, "a") as archive:
    archive.writestr("META-INF/plugin.xml", f"""<idea-plugin>
      <id>io.highplant.integrationtest</id>
      <name>Integration test</name>
      <version>0.1</version>
      <vendor>highplant</vendor>
      <depends>{dependency}</depends>
      <depends>com.intellij.modules.platform</depends>
      {modules}
      {listener}
      <extensions defaultExtensionNs="com.intellij">
        <postStartupActivity implementation="io.highplant.tests.{activity}"/>
      </extensions>
    </idea-plugin>""")

  result = work / "results.txt"
  options = work / "test.vmoptions"
  options.write_text(f"""-XX:ActiveProcessorCount=3
-Duser.home={work}
-Didea.config.path={work}/config
-Didea.system.path={work}/system
-Didea.log.path={work}/log
-Didea.plugins.path={work}/plugins
-Dhighplant.test.output={result}
-Dhighplant.test.project={root}
-Dhighplant.test.source={source}
-Didea.trust.all.projects=true
-Dide.show.tips.on.startup.default.value=false
-Didea.is.internal=false
""")
  env = os.environ.copy()
  env.setdefault("RUSTUP_HOME", str(Path.home() / ".rustup"))
  env.setdefault("CARGO_HOME", str(Path.home() / ".cargo"))
  server_log = work / "rust-analyzer.log"
  if edition == "rust":
    env["RA_LOG_FILE"] = str(server_log)
    env["RA_LOG"] = "warn,rust_analyzer::main_loop=debug,rust_analyzer::flycheck=debug"
  if compiler_env is not None:
    env.update(compiler_env)
  elif os.name == "nt" and edition == "cpp":
    env["CC"] = shutil.which("gcc") or "clang"
    env["CXX"] = shutil.which("g++") or "clang++"
  env["HOME"] = str(work)
  env[f"HIGHPLANT_{edition.upper()}_VM_OPTIONS"] = str(options)
  target = root / source if language in NATIVE else root
  startup = work / "startup.log"
  log = work / "log/idea.log"
  with startup.open("w") as stream:
    process = subprocess.Popen([program, target], stdout=stream, stderr=subprocess.STDOUT, env=env,
                               start_new_session=os.name != "nt")
    try:
      offset = 0
      deadline = time.monotonic() + 600
      while time.monotonic() < deadline:
        if result.exists():
          text = result.read_text(encoding="utf-8", errors="replace")
          if len(text) > offset:
            print(text[offset:], end="", flush=True)
            offset = len(text)
          if "FAILURE " in text:
            raise RuntimeError(f"The {language} integration test failed.")
          if text.endswith("SUCCESS\n"):
            if process.wait(timeout=90) != 0:
              raise RuntimeError(f"The {language} editor exited with code {process.returncode}.")
            content = log.read_text(encoding="utf-8", errors="replace")
            for line in content.splitlines():
              if "NativeServer@" in line and ("Stopping LSP server " in line or "LSP server process terminated" in line):
                print(line, flush=True)
            if " SEVERE " in content:
              raise RuntimeError("The IDE logged a severe error.")
            if edition in NATIVE:
              check_server_exit(content)
            print("Closed the editor for", language, flush=True)
            return
        if process.poll() is not None:
          break
        time.sleep(0.5)
      raise RuntimeError(f"No result for {language}. Exit code {process.poll()}.")
    except Exception:
      for file in (startup, log):
        if file.exists():
          content = file.read_text(encoding="utf-8", errors="replace")
          severe = content.find(" SEVERE ")
          print(content[max(0, severe - 1200):severe + 14000] if severe >= 0 else content[-2200:])
      raise
    finally:
      if process.poll() is None and os.name == "nt":
        subprocess.run(["taskkill", "/PID", str(process.pid), "/T", "/F"], timeout=30)
        process.wait(timeout=15)
      elif process.poll() is None:
        os.killpg(process.pid, signal.SIGTERM)
        try:
          process.wait(timeout=15)
        except subprocess.TimeoutExpired:
          os.killpg(process.pid, signal.SIGKILL)
          process.wait()
      if server_log.is_file():
        events = ("textDocument/didChange", "textDocument/didSave", "did restart flycheck", "flycheck finished",
                  "did cancel flycheck", "flycheck cancelled", "failed to build flycheck command")
        for line in server_log.read_text(encoding="utf-8", errors="replace").splitlines():
          if "window/workDoneProgress/cancel" in line and "rust-analyzer/flycheck/" in line:
            print("rust-analyzer", line[:23], "received a cancel request for a background check", flush=True)
          for event in events:
            if event in line:
              print("rust-analyzer", line[:23], event, flush=True)
              break


def main():
  cli = argparse.ArgumentParser(description=__doc__)
  cli.add_argument("--home", type=Path, required=True)
  cli.add_argument("--cache", type=Path, required=True)
  cli.add_argument("--probe", type=Path)
  cli.add_argument("--language", choices=("c", "cpp", "rust", *SAMPLES))
  args = cli.parse_args()
  home = args.home.resolve()
  edition = home.name.removeprefix("highplant-")
  languages = ["cpp", "c"] if edition == "cpp" else [edition]
  if args.language:
    if args.language not in languages:
      cli.error("Select a language in the current edition.")
    languages = [args.language]
  with tempfile.TemporaryDirectory() as temp:
    probe = args.probe or Path(temp) / "probe.jar"
    if not args.probe:
      plugin = home / f"plugins/{home.name}/lib/{home.name}.jar" if edition in NATIVE else None
      compile_probe(args.cache.resolve(), plugin, probe)
    for language in languages:
      run_probe(home, edition, language, probe, Path(temp) / language)


if __name__ == "__main__":
  main()

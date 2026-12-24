#!/usr/bin/env python3
"""Exercise the installed native IDE on an isolated Linux display."""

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

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from assemble import BASE, kotlin_compiler


def compile_probe(cache, plugin, probe):
  args = kotlin_compiler(cache)
  args[args.index("-classpath") + 1] += os.pathsep + str(plugin)
  subprocess.run(args + [BASE / "tests/Probe.kt", "-d", probe], check=True)


def run_probe(home, edition, language, probe, work):
  name = "highplant-" + edition
  program = home / "bin" / name
  root = work / ("test project " + language)
  plugin = work / "plugins/probe/lib/probe.jar"
  plugin.parent.mkdir(parents=True)
  shutil.copyfile(probe, plugin)
  with zipfile.ZipFile(plugin, "a") as archive:
    archive.writestr("META-INF/plugin.xml", f"""<idea-plugin>
      <id>io.highplant.integrationtest</id>
      <name>Integration test</name>
      <version>0.1</version>
      <vendor>highplant</vendor>
      <depends>io.highplant.{edition}</depends>
      <depends>com.intellij.modules.platform</depends>
      <extensions defaultExtensionNs="com.intellij">
        <postStartupActivity implementation="io.highplant.tests.Probe"/>
      </extensions>
    </idea-plugin>""")
  with zipfile.ZipFile(home / f"plugins/{name}/lib/{name}.jar") as jar:
    prefix = f"examples/{language}/"
    for entry in jar.namelist():
      if entry.startswith(prefix) and not entry.endswith("/"):
        dest = root / entry.removeprefix(prefix)
        if not dest.resolve().is_relative_to(root):
          raise ValueError(entry)
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(jar.read(entry))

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
-Didea.trust.all.projects=true
-Dide.show.tips.on.startup.default.value=false
-Didea.is.internal=false
""")
  env = os.environ.copy()
  env.setdefault("RUSTUP_HOME", str(Path.home() / ".rustup"))
  env.setdefault("CARGO_HOME", str(Path.home() / ".cargo"))
  env["HOME"] = str(work)
  env[f"HIGHPLANT_{edition.upper()}_VM_OPTIONS"] = str(options)
  source = {"cpp": "main.cpp", "c": "main.c", "rust": "src/main.rs"}[language]
  target = root / source if language != "c" else root
  startup = work / "startup.log"
  log = work / "log/idea.log"
  with startup.open("w") as stream:
    process = subprocess.Popen([program, target], stdout=stream, stderr=subprocess.STDOUT, env=env, start_new_session=True)
    try:
      offset = 0
      deadline = time.monotonic() + 420
      while time.monotonic() < deadline and process.poll() is None:
        if result.exists():
          text = result.read_text(errors="replace")
          if len(text) > offset:
            print(text[offset:], end="", flush=True)
            offset = len(text)
          if "FAILURE " in text:
            raise RuntimeError(f"The {language} integration test failed.")
          if text.endswith("SUCCESS\n"):
            if " SEVERE " in log.read_text(errors="replace"):
              raise RuntimeError("The IDE logged a severe error.")
            return
        time.sleep(0.5)
      raise RuntimeError(f"No result for {language}. Exit code {process.poll()}.")
    except Exception:
      for file in (startup, log):
        if file.exists():
          content = file.read_text(errors="replace")
          severe = content.find(" SEVERE ")
          print(content[severe:severe + 2500] if severe >= 0 else content[-2200:])
      raise
    finally:
      if process.poll() is None:
        os.killpg(process.pid, signal.SIGTERM)
        try:
          process.wait(timeout=15)
        except subprocess.TimeoutExpired:
          os.killpg(process.pid, signal.SIGKILL)
          process.wait()


def main():
  cli = argparse.ArgumentParser(description=__doc__)
  cli.add_argument("--home", type=Path, required=True)
  cli.add_argument("--cache", type=Path, required=True)
  cli.add_argument("--probe", type=Path)
  cli.add_argument("--language", choices=("c", "cpp", "rust"))
  args = cli.parse_args()
  home = args.home.resolve()
  edition = home.name.removeprefix("highplant-")
  languages = {"cpp": ["cpp", "c"], "rust": ["rust"]}[edition]
  if args.language:
    if args.language not in languages:
      cli.error("Select a language in the current edition.")
    languages = [args.language]
  with tempfile.TemporaryDirectory() as temp:
    probe = args.probe or Path(temp) / "probe.jar"
    if not args.probe:
      compile_probe(args.cache.resolve(), home / f"plugins/{home.name}/lib/{home.name}.jar", probe)
    for language in languages:
      run_probe(home, edition, language, probe, Path(temp) / language)


if __name__ == "__main__":
  main()

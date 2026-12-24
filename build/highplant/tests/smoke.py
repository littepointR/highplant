#!/usr/bin/env python3
"""Check an unpacked release on its target operating system."""

import argparse
import json
import os
import platform
import plistlib
import subprocess
import sys
import tempfile
import threading
import zipfile
from pathlib import Path
from xml.etree import ElementTree as XML


def run(program, expected, *args, env=None):
  result = subprocess.run([program, *args], env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          text=True, errors="replace", timeout=120)
  print(result.stdout.strip()[:1000], flush=True)
  result.check_returncode()
  if expected.lower() not in result.stdout.lower():
    raise RuntimeError(f"{program} did not report {expected}.")


def debug_adapter(root, windows, mac):
  binary = root / "adapter" / ("codelldb.exe" if windows else "codelldb")
  lib = root / "lldb" / ("bin/liblldb.dll" if windows else "lib/liblldb.dylib" if mac else "lib/liblldb.so")
  assert lib.is_file()
  with subprocess.Popen([binary, "--liblldb", lib], stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
    timer = threading.Timer(40, proc.kill)
    timer.start()
    try:
      request = {"seq": 1, "type": "request", "command": "initialize",
                 "arguments": {"clientID": "highplant", "adapterID": "lldb", "pathFormat": "path"}}
      body = json.dumps(request).encode()
      proc.stdin.write(f"Content-Length: {len(body)}\r\n\r\n".encode() + body)
      proc.stdin.flush()
      while True:
        header = proc.stdout.readline()
        if not header:
          raise RuntimeError("The debug adapter closed the connection.")
        length = int(header.decode().split(":")[1])
        assert proc.stdout.readline() in (b"\r\n", b"\n")
        message = json.loads(proc.stdout.read(length))
        if message["type"] == "response":
          assert message["request_seq"] == 1 and message["success"], message
          print("CodeLLDB initialized.")
          break
    finally:
      timer.cancel()
      if proc.poll() is None:
        proc.terminate()


def smoke(root, edition):
  windows, mac = sys.platform == "win32", sys.platform == "darwin"
  assert platform.machine().lower() in ({"arm64", "aarch64"} if mac else {"amd64", "x86_64"})
  name = "highplant-" + edition
  home = root / (name + ".app") / "Contents" if mac else root / name
  resources = home / "Resources" if mac else home
  metadata = json.loads((resources / "product-info.json").read_text(encoding="utf-8"))
  assert metadata["name"] == name and metadata["productVendor"] == "highplant"
  assert metadata["dataDirectoryName"].startswith(name)
  assert (resources / metadata["svgIconPath"]).is_file()
  assert (home / "GUIDE.md").is_file()
  if mac:
    info = plistlib.loads((home / "Info.plist").read_bytes())
    assert info["CFBundleExecutable"] == name and info["CFBundleIdentifier"] == "io.highplant." + edition
    assert (resources / info["CFBundleIconFile"]).is_file()
  if windows:
    assert (home / f"bin/{name}.ico").is_file()
  if not windows and not mac:
    assert (home / f"bin/{name}.png").is_file()
  launch, = metadata["launch"]
  assert launch["os"] == ("Windows" if windows else "macOS" if mac else "Linux")
  assert launch["arch"] == ("aarch64" if mac else "amd64")
  markers = {"os.windows"} if windows else {"os.mac", "os.unix"} if mac else {"os.linux", "os.xwindow", "os.unix"}
  markers.add("arch.arm64" if mac else "arch.x86_64")
  markers = {"com.intellij.modules." + key for key in markers}
  aliases = [entry["name"] for entry in metadata["layout"] if entry["kind"] == "pluginAlias"]
  for names in (metadata["modules"], aliases):
    assert {key for key in names if key.startswith(("com.intellij.modules.os.", "com.intellij.modules.arch."))} == markers
  if launch["os"] == "Linux":
    assert launch["startupWmClass"] == "jetbrains-" + name
  for field in ("launcherPath", "javaExecutablePath", "vmOptionsFilePath"):
    assert (resources / launch[field]).is_file(), field
  for jar in launch["bootClassPathJarNames"]:
    assert (home / "lib" / jar).is_file(), jar
  bundled = metadata["bundledPlugins"]
  assert ("org.jetbrains.kotlin" in bundled) == (edition == "kotlin")
  assert ("PythonCore" in bundled) == (edition == "python")
  assert ("io.highplant." + edition in bundled) == (edition in ("rust", "cpp"))
  for plugin, folder in (("com.intellij.gradle", "gradle-plugin"), ("org.jetbrains.idea.maven", "maven-plugin")):
    assert (plugin in bundled) == (edition in ("java", "kotlin"))
    assert (home / "plugins" / folder).is_dir() == (plugin in bundled)
  assert not (home / "plugins/probe").exists()
  customization = "intellij.pycharm.community.jar" if edition == "python" else "intellij.idea.community.customization.jar"
  with zipfile.ZipFile(home / "lib" / customization) as jar:
    info = XML.fromstring(jar.read(next(path for path in jar.namelist() if path.endswith("ApplicationInfo.xml"))))
    assert info.find("{*}names").get("fullname") == name
    assert info.find("{*}company").get("name") == "highplant"
    assert jar.read(info.find("{*}logo").get("url").lstrip("/")).startswith(b"\x89PNG")
  if edition in ("rust", "cpp"):
    with zipfile.ZipFile(home / f"plugins/{name}/lib/{name}.jar") as jar:
      descriptor = XML.fromstring(jar.read("META-INF/plugin.xml"))
      assert descriptor.findtext("id") == "io.highplant." + edition
      assert descriptor.find("extensions/toolWindow").get("id") == ("Cargo" if edition == "rust" else "CMake")
      assert not any("/tests/" in path for path in jar.namelist())
  with tempfile.TemporaryDirectory() as tmp:
    options = Path(tmp) / "test.vmoptions"
    options.write_text(f"-Duser.home={tmp}\n-Didea.config.path={tmp}/config\n-Didea.system.path={tmp}/system\n",
                       encoding="utf-8")
    env = {**os.environ, metadata["envVarBaseName"] + "_VM_OPTIONS": str(options)}
    run(resources / launch["launcherPath"], name, "--version", env=env)
  if edition in ("cpp", "rust"):
    tools = home / "highplant"
    suffix = ".exe" if windows else ""
    if edition == "rust":
      run(tools / ("rust-analyzer" + suffix), "rust-analyzer", "--version")
    else:
      run(tools / ("clangd/bin/clangd" + suffix), "clangd", "--version")
      for tool, expected in (("cmake", "3.31.10"), ("ctest", "3.31.10"), ("ninja", "1.13.2"), ("clang-format", "23.1.8")):
        run(tools / "build/bin" / (tool + suffix), expected, "--version")
    debug_adapter(tools / "debugger", windows, mac)


if __name__ == "__main__":
  cli = argparse.ArgumentParser(description=__doc__)
  cli.add_argument("root", type=Path, help="Directory with the unpacked package.")
  cli.add_argument("edition", choices=("java", "kotlin", "python", "rust", "cpp"))
  args = cli.parse_args()
  smoke(args.root.resolve(), args.edition)

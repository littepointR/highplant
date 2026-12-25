#!/usr/bin/env python3
"""Check an unpacked release on its target operating system."""

import argparse
import json
import os
import platform
import plistlib
import secrets
import socket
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


class DebugClient:
  def __init__(self, stream):
    self.stream = stream
    self.seq = 0
    self.responses = {}
    self.events = {}
    self.output = []

  def send(self, command, **arguments):
    self.seq += 1
    body = json.dumps({"seq": self.seq, "type": "request", "command": command, "arguments": arguments}).encode()
    self.stream.write(f"Content-Length: {len(body)}\r\n\r\n".encode() + body)
    self.stream.flush()
    return self.seq

  def read(self, key):
    pending = self.responses if isinstance(key, int) else self.events
    while key not in pending:
      header = self.stream.readline()
      if not header:
        raise RuntimeError(f"The debug adapter closed the connection while waiting for {key}.")
      assert header.startswith(b"Content-Length: ")
      length = int(header.decode().split(":")[1])
      assert self.stream.readline() in (b"\r\n", b"\n")
      message = json.loads(self.stream.read(length))
      if message["type"] == "response":
        assert message["success"], message
        self.responses[message["request_seq"]] = message.get("body")
      elif message["event"] == "output":
        self.output.append(message["body"]["output"])
        print(message["body"]["output"], end="", flush=True)
      else:
        if message["event"] == "terminated" and key == "stopped":
          raise RuntimeError("The program exited before it hit the breakpoint.")
        self.events[message["event"]] = message.get("body")
    return pending.pop(key)

  def check_program(self, program, source):
    languages = ["rust"] if source.suffix == ".rs" else ["c", "cpp"]
    project = source.parent.parent if source.suffix == ".rs" else source.parent
    line = next(i for i, text in enumerate(source.read_text().splitlines(), 1) if "Hello from" in text)
    launch = self.send("launch", program=str(program), cwd=str(project), args=[],
                       terminal="console", sourceLanguages=languages)
    self.read("initialized")
    self.read(self.send("setBreakpoints", source={"path": str(source)}, breakpoints=[{"line": line}]))
    self.read(self.send("configurationDone"))
    self.read(launch)
    stop = self.read("stopped")
    assert stop["reason"] == "breakpoint", stop
    frame = self.read(self.send("stackTrace", threadId=stop["threadId"]))["stackFrames"][0]
    assert frame["line"] == line and Path(frame["source"]["path"]).samefile(source), frame
    result = self.read(self.send("evaluate", expression="answer", frameId=frame["id"], context="watch"))
    assert result["result"].strip() == "42", result
    print(f"LLDB hit {source.name}:{line} and evaluated answer = 42", flush=True)
    self.read(self.send("setBreakpoints", source={"path": str(source)}, breakpoints=[]))
    self.read(self.send("continue", threadId=stop["threadId"]))
    self.read("terminated")
    assert self.read("exited")["exitCode"] == 0


def debug_adapter(root, program=None, source=None):
  windows, mac = sys.platform == "win32", sys.platform == "darwin"
  binary = root / "adapter" / ("codelldb.exe" if windows else "codelldb")
  lib = root / "lldb" / ("bin/liblldb.dll" if windows else "lib/liblldb.dylib" if mac else "lib/liblldb.so")
  assert lib.is_file()
  token = secrets.token_hex(24)
  with socket.create_server(("127.0.0.1", 0)) as listener:
    listener.settimeout(30)
    cmd = [binary, "--liblldb", lib, "--connect", str(listener.getsockname()[1]), "--auth-token", token]
    with subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
      timer = threading.Timer(90, proc.kill)
      timer.start()
      try:
        channel, _ = listener.accept()
        listener.close()
        with channel, channel.makefile("rwb") as stream:
          channel.settimeout(30)
          header = f"Auth-Token: {token}\r\n".encode()
          assert secrets.compare_digest(header, stream.read(len(header)))
          client = DebugClient(stream)
          client.read(client.send("initialize", clientID="highplant", adapterID="lldb", pathFormat="path",
                                  linesStartAt1=True, columnsStartAt1=True, supportsRunInTerminalRequest=False))
          print("CodeLLDB initialized.", flush=True)
          if program:
            client.check_program(program, source)
            client.read(client.send("disconnect", terminateDebuggee=True))
        if program:
          output, _ = proc.communicate(timeout=15)
          console = output.decode(errors="replace")
          print(console, end="", flush=True)
          assert "Hello from highplant! 42" in ("".join(client.output) + console)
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
    assert info["LSMinimumSystemVersion"] == ("15.0" if edition == "rust" else "13.0")
    assert int(platform.mac_ver()[0].split(".")[0]) >= int(info["LSMinimumSystemVersion"].split(".")[0])
    assert (resources / info["CFBundleIconFile"]).is_file()
  if windows:
    assert (home / f"bin/{name}.ico").is_file()
  if not windows and not mac:
    assert (home / f"bin/{name}.png").is_file()
  launch, = metadata["launch"]
  assert launch["os"] == ("Windows" if windows else "macOS" if mac else "Linux")
  assert launch["arch"] == ("aarch64" if mac else "amd64")
  assert ("-Dide.win.shell.integration.disabled=true" in launch["additionalJvmArguments"]) == windows
  assert ("-Djdk.auto.setup=false" in launch["additionalJvmArguments"]) == (edition in ("rust", "cpp"))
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
      if edition == "rust":
        assert (home / "license/IntelliJ-Rust.txt").is_file()
        assert descriptor.find("extensions/fileType[@language='Rust']").get("extensions") == "rs"
        assert descriptor.find("extensions/sdkType").get("implementation") == "io.highplant.RustSdkType"
        assert descriptor.find("actions/group[@id='Highplant.CargoToolbar']") is not None
        assert descriptor.find("actions/action[@id='Highplant.ExpandMacro']") is not None
        assert descriptor.find("extensions/codeInsight.lineMarkerProvider[@language='Rust']") is not None
        toml = descriptor.find("depends[@config-file='highplant-toml.xml']")
        assert toml.text == "org.toml.lang" and toml.get("optional") == "true"
        extension = XML.fromstring(jar.read("META-INF/highplant-toml.xml"))
        assert extension.find("extensions/codeInsight.lineMarkerProvider[@language='TOML']") is not None
        for item in ("icons/rust.svg", "icons/rust_dark.svg", "icons/featureOn.svg", "icons/featureOff.svg",
                     "icons/cargo.svg", "icons/targets.svg", "icons/targetBin.svg", "icons/targetLib.svg",
                     "icons/externalLinter.svg", "icons/cargoFormat.svg", "icons/cargoLock.svg",
                     "io/highplant/rust/RustParser.class", "io/highplant/rust/RustExpandMacro.class",
                     "io/highplant/rust/CargoTomlMarker.class", "io/highplant/CargoRunEditor.class",
                     "colorSchemes/RustDefault.xml", "colorSchemes/RustDarcula.xml"):
          assert jar.getinfo(item).file_size > 0
      if edition == "cpp":
        assert descriptor.find("extensions/fileType[@language='Rust']") is None
        assert descriptor.find("actions/group[@id='Highplant.CargoToolbar']") is None
        assert descriptor.find("actions/action[@id='Highplant.ExpandMacro']") is None
        assert "io/highplant/rust/RustParser.class" not in jar.namelist()
        assert "META-INF/highplant-toml.xml" not in jar.namelist()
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
    debug_adapter(tools / "debugger")


if __name__ == "__main__":
  cli = argparse.ArgumentParser(description=__doc__)
  cli.add_argument("root", type=Path, help="Directory with the unpacked package.")
  cli.add_argument("edition", choices=("java", "kotlin", "python", "rust", "cpp"))
  args = cli.parse_args()
  smoke(args.root.resolve(), args.edition)

#!/usr/bin/env python3
"""Verify the actual archive bytes and run examples on the target OS."""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import zipfile
from contextlib import contextmanager
from pathlib import Path

from integration import check_editor, run_probe
from smoke import debug_adapter, smoke


def test_programs(home, edition, directory):
  windows = sys.platform == "win32"
  suffix = ".exe" if windows else ""
  name = "highplant-" + edition
  with zipfile.ZipFile(home / f"plugins/{name}/lib/{name}.jar") as plugin:
    for language in (["rust"] if edition == "rust" else ["cpp", "c"]):
      source = directory / "sample projects" / language
      source.mkdir(parents=True)
      files = {"rust": ["Cargo.toml", "src/main.rs"], "cpp": ["CMakeLists.txt", "main.cpp"],
               "c": ["CMakeLists.txt", "main.c"]}[language]
      for file in files:
        path = source / file
        path.parent.mkdir(exist_ok=True)
        path.write_bytes(plugin.read(f"examples/{language}/{file}"))
      if language == "rust":
        subprocess.run(["cargo", "test", "--offline"], check=True, cwd=source, timeout=180)
        cmd = ["cargo", "run", "--offline"]
        program = source / "target/debug" / ("hello" + suffix)
      else:
        tools = home / "highplant/build/bin"
        build = source / "build"
        cmake = tools / ("cmake" + suffix)
        configure = [cmake, "-S", source, "-B", build, "-G", "Ninja", "-DCMAKE_BUILD_TYPE=Debug",
                     "-DCMAKE_MAKE_PROGRAM=" + (tools / ("ninja" + suffix)).as_posix()]
        if windows:
          kind = "C" if language == "c" else "CXX"
          names = ["gcc", "clang"] if language == "c" else ["g++", "clang++"]
          compiler = next(path for tool in names if (path := shutil.which(tool)))
          configure.append(f"-DCMAKE_{kind}_COMPILER={Path(compiler).as_posix()}")
        subprocess.run(configure, check=True, timeout=120)
        subprocess.run([cmake, "--build", build], check=True, timeout=120)
        subprocess.run([tools / ("ctest" + suffix), "--test-dir", build, "--no-tests=error", "--output-on-failure"],
                       check=True, timeout=120)
        program = build / ("hello" + suffix)
        cmd = [program]
      output = subprocess.check_output(cmd, cwd=source, text=True, timeout=120)
      print(language, output, flush=True)
      assert "Hello from highplant! 42" in output
      debug_adapter(home / "highplant/debugger", program, source / files[-1])


def msvc_environment():
  installer = Path(os.environ["ProgramFiles(x86)"]) / "Microsoft Visual Studio/Installer/vswhere.exe"
  location = subprocess.check_output(
    [installer, "-latest", "-products", "*", "-requires", "Microsoft.VisualStudio.Component.VC.Tools.x86.x64",
     "-property", "installationPath", "-utf8"], encoding="utf-8-sig", timeout=30).strip()
  if not location:
    raise RuntimeError("The C and C++ tests require the Visual Studio x64 build tools.")
  output = subprocess.check_output(
    [os.environ["COMSPEC"], "/d", "/u", "/s", "/c", "call vcvars64.bat >nul && set"],
    cwd=Path(location) / "VC/Auxiliary/Build", encoding="utf-16-le", timeout=60)
  env = {"CC": "cl", "CXX": "cl"}
  for line in output.splitlines():
    key, separator, value = line.partition("=")
    if separator and key.upper() in {"PATH", "INCLUDE", "LIB", "LIBPATH", "VCINSTALLDIR", "VCTOOLSINSTALLDIR", "WINDOWSSDKDIR"}:
      env[key.upper()] = value
  if not shutil.which("cl", path=env["PATH"]):
    raise RuntimeError("The Visual Studio x64 environment must provide cl.exe.")
  return env


def check_second_compiler(home, work, tools):
  windows = sys.platform == "win32"
  compiler = "MSVC" if windows else "Clang"
  env = msvc_environment() if windows else {"CC": "clang", "CXX": "clang++"}
  print("Testing C++ and C with", compiler, flush=True)
  check_editor(home, "cpp", work, tools, env)
  for language, kind in (("cpp", "CXX"), ("c", "C")):
    build = work / language / ("test project " + language) / "cmake-build-debug"
    file, = (build / "CMakeFiles").glob(f"*/CMake{kind}Compiler.cmake")
    info = file.read_text(encoding="utf-8")
    assert f'set(CMAKE_{kind}_COMPILER_ID "{compiler}")' in info
    version = re.search(rf'set\(CMAKE_{kind}_COMPILER_VERSION "([^"]+)"\)', info)
    print("Verified", language, "in the editor with", compiler, version[1], flush=True)


def main():
  cli = argparse.ArgumentParser(description=__doc__)
  cli.add_argument("dist", type=Path)
  cli.add_argument("metadata", type=Path)
  cli.add_argument("version")
  cli.add_argument("platform")
  cli.add_argument("--editor", action="store_true", help="Run the editor tests on Windows or Linux.")
  cli.add_argument("--rust-probe", type=Path, help="Test only the Rust archive with a compiled editor test.")
  cli.add_argument("--second-compiler", action="store_true", help="Repeat the C and C++ tests with MSVC or Clang.")
  args = cli.parse_args()
  if args.rust_probe and (args.editor or args.second_compiler):
    cli.error("Use --rust-probe by itself for a Rust release.")
  if args.second_compiler and (not args.editor or sys.platform not in ("win32", "linux")):
    cli.error("--second-compiler requires --editor on Windows or Linux.")
  with tempfile.TemporaryDirectory() as temp:
    verify_archives(args, Path(temp).resolve())


@contextmanager
def test_installation():
  root = Path(tempfile.mkdtemp(prefix="test install ", dir=Path.cwd())).resolve()
  try:
    yield root
  finally:
    # On Windows, a process can still hold a DLL after taskkill returns.
    deadline = time.monotonic() + 30
    while True:
      try:
        shutil.rmtree(root)
        break
      except PermissionError:
        if sys.platform != "win32" or time.monotonic() >= deadline:
          raise
        time.sleep(0.5)


def verify_archives(args, tools):
  entries = json.loads(args.metadata.read_text(encoding="utf-8"))["assets"]
  digests = {item["name"]: item["digest"] for item in entries}
  extension = ".zip" if args.platform == "windows-x64" else ".tar.gz"
  # The Kotlin edition supplies the compiler for both editor tests.
  editions = ("rust",) if args.rust_probe else ("kotlin", "rust", "cpp", "java", "python")
  for edition in editions:
    name = "highplant-" + edition
    archive = args.dist / f"{name}-{args.version}-{args.platform}{extension}"
    with archive.open("rb") as stream:
      assert "sha256:" + hashlib.file_digest(stream, "sha256").hexdigest() == digests[archive.name]
    print("Verified", archive.name, flush=True)
    with test_installation() as root:
      if extension == ".zip":
        shutil.unpack_archive(archive, root)
      else:
        shutil.unpack_archive(archive, root, filter="data")
      smoke(root, edition)
      home = root / (name + ".app") / "Contents" if sys.platform == "darwin" else root / name
      if edition in ("rust", "cpp"):
        test_programs(home, edition, root)
      if args.rust_probe:
        run_probe(home, "rust", "rust", args.rust_probe, root / "editor")
      if args.editor:
        check_editor(home, edition, root / "editor", tools)
        if edition == "cpp" and args.second_compiler:
          check_second_compiler(home, root / "other compiler", tools)


if __name__ == "__main__":
  main()

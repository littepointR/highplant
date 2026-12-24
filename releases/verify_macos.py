#!/usr/bin/env python3
"""Check the Apple Silicon archives and their deployment targets on any build host."""

import argparse
import hashlib
import json
import plistlib
import struct
import tarfile
from pathlib import Path, PurePosixPath

ARM64 = 0x0100000C


def binary_targets(name, edition):
  targets = {
    f"MacOS/{name}", "bin/fsnotifier", "bin/printenv", "bin/libmacscreenmenu64.dylib", "bin/libnst64.dylib",
    "jbr/Contents/Home/bin/java", "jbr/Contents/Home/lib/libjava.dylib", "jbr/Contents/Home/lib/libjli.dylib",
    "jbr/Contents/Home/lib/server/libjvm.dylib",
  }
  if edition in ("rust", "cpp"):
    targets.update(("highplant/debugger/adapter/codelldb", "highplant/debugger/lldb/bin/lldb-server",
                    "highplant/debugger/lldb/lib/liblldb.dylib"))
  if edition == "rust":
    targets.add("highplant/rust-analyzer")
  if edition == "cpp":
    targets.add("highplant/clangd/bin/clangd")
    targets.update("highplant/build/bin/" + tool for tool in ("cmake", "ctest", "ninja", "clang-format"))
  return targets


def arm64_slice(data):
  magic, count = struct.unpack_from(">II", data)
  if magic not in (0xCAFEBABE, 0xCAFEBABF):
    return data
  entry = struct.Struct(">IIQQII" if magic == 0xCAFEBABF else ">IIIII")
  assert count <= (len(data) - 8) // entry.size
  for index in range(count):
    cpu, _, start, size, *_ = entry.unpack_from(data, 8 + index * entry.size)
    if cpu == ARM64:
      assert start + size <= len(data)
      return memoryview(data)[start:start + size]
  raise ValueError("The universal binary has no ARM64 image.")


def minimum_version(data):
  image = arm64_slice(data)
  magic, cpu, _, _, count, length = struct.unpack_from("<6I", image)
  assert magic == 0xFEEDFACF and cpu == ARM64
  assert length <= len(image) - 32
  pos = 32
  version = None
  for _ in range(count):
    command, size = struct.unpack_from("<II", image, pos)
    assert 8 <= size <= 32 + length - pos
    if command == 0x32:  # LC_BUILD_VERSION
      platform, version = struct.unpack_from("<II", image, pos + 8)
      assert platform == 1
    elif command == 0x24:  # LC_VERSION_MIN_MACOSX
      version, = struct.unpack_from("<I", image, pos + 8)
    pos += size
  assert pos == 32 + length and version is not None
  return version >> 16, (version >> 8) & 255, version & 255


def verify(archive, edition, version, digest):
  with archive.open("rb") as stream:
    assert hashlib.file_digest(stream, "sha256").hexdigest() == digest, archive.name
  name = f"highplant-{edition}"
  bundle = name + ".app"
  targets = binary_targets(name, edition)
  versions = {}
  files = set()
  metadata = {}
  with tarfile.open(archive, "r|gz") as tar:
    for entry in tar:
      path = PurePosixPath(entry.name)
      assert path.parts[0] == bundle and ".." not in path.parts
      if not entry.isfile():
        continue
      file = path.relative_to(bundle, "Contents").as_posix()
      assert file not in files, file
      files.add(file)
      if file in targets:
        assert file.endswith(".dylib") or entry.mode & 0o111, file
        versions[file] = minimum_version(tar.extractfile(entry).read())
      elif file in ("Info.plist", "Resources/product-info.json"):
        metadata[file] = tar.extractfile(entry).read()
  assert set(versions) == targets, targets - versions.keys()
  info = plistlib.loads(metadata["Info.plist"])
  assert info["CFBundleExecutable"] == name and info["CFBundleIdentifier"] == "io.highplant." + edition
  assert info["CFBundleShortVersionString"] == version
  assert "Resources/" + info["CFBundleIconFile"] in files
  minimum = tuple(map(int, info["LSMinimumSystemVersion"].split(".")))
  assert minimum == ((15, 0) if edition == "rust" else (13, 0))
  assert max(versions.values()) <= (*minimum, 0), versions
  product = json.loads(metadata["Resources/product-info.json"])
  launch, = product["launch"]
  assert product["name"] == name and launch["os"] == "macOS" and launch["arch"] == "aarch64"
  assert all("lib/" + jar in files for jar in launch["bootClassPathJarNames"])
  print(archive.name, len(versions), "ARM64 images, minimum macOS", info["LSMinimumSystemVersion"], flush=True)


def main():
  cli = argparse.ArgumentParser(description=__doc__)
  cli.add_argument("dist", type=Path)
  cli.add_argument("manifest", type=Path)
  cli.add_argument("version")
  args = cli.parse_args()
  digests = {name: value for value, name in (line.split("  ", 1) for line in args.manifest.read_text().splitlines())}
  for edition in ("rust", "cpp", "java", "kotlin", "python"):
    archive = args.dist / f"highplant-{edition}-{args.version}-macos-arm64.tar.gz"
    verify(archive, edition, args.version, digests[archive.name])


if __name__ == "__main__":
  main()

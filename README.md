# highplant

Five desktop IDEs share an open-source platform. Each edition has its own launcher, icon and settings directory.

[Rust 0.1.3](https://github.com/littepointR/highplant/releases/tag/v0.1.3) · [Rust checksums](https://github.com/littepointR/highplant/releases/download/v0.1.3/SHA256SUMS) · [All 0.1.0 editions](https://github.com/littepointR/highplant/releases/tag/v0.1.0) · [0.1.0 checksums](https://github.com/littepointR/highplant/releases/download/v0.1.0/SHA256SUMS) · [User guide](build/highplant/GUIDE.md)

| Edition | Language | Linux x64 | Windows x64 | macOS Apple Silicon |
| --- | --- | --- | --- | --- |
| `highplant-rust` | Rust | [0.1.3 tar.gz](https://github.com/littepointR/highplant/releases/download/v0.1.3/highplant-rust-0.1.3-linux-x64.tar.gz) | [0.1.3 zip](https://github.com/littepointR/highplant/releases/download/v0.1.3/highplant-rust-0.1.3-windows-x64.zip) | [0.1.0 tar.gz](https://github.com/littepointR/highplant/releases/download/v0.1.0/highplant-rust-0.1.0-macos-arm64.tar.gz) |
| `highplant-cpp` | C and C++ | [tar.gz](https://github.com/littepointR/highplant/releases/download/v0.1.0/highplant-cpp-0.1.0-linux-x64.tar.gz) | [zip](https://github.com/littepointR/highplant/releases/download/v0.1.0/highplant-cpp-0.1.0-windows-x64.zip) | [tar.gz](https://github.com/littepointR/highplant/releases/download/v0.1.0/highplant-cpp-0.1.0-macos-arm64.tar.gz) |
| `highplant-java` | Java | [tar.gz](https://github.com/littepointR/highplant/releases/download/v0.1.0/highplant-java-0.1.0-linux-x64.tar.gz) | [zip](https://github.com/littepointR/highplant/releases/download/v0.1.0/highplant-java-0.1.0-windows-x64.zip) | [tar.gz](https://github.com/littepointR/highplant/releases/download/v0.1.0/highplant-java-0.1.0-macos-arm64.tar.gz) |
| `highplant-kotlin` | Kotlin | [tar.gz](https://github.com/littepointR/highplant/releases/download/v0.1.0/highplant-kotlin-0.1.0-linux-x64.tar.gz) | [zip](https://github.com/littepointR/highplant/releases/download/v0.1.0/highplant-kotlin-0.1.0-windows-x64.zip) | [tar.gz](https://github.com/littepointR/highplant/releases/download/v0.1.0/highplant-kotlin-0.1.0-macos-arm64.tar.gz) |
| `highplant-python` | Python | [tar.gz](https://github.com/littepointR/highplant/releases/download/v0.1.0/highplant-python-0.1.0-linux-x64.tar.gz) | [zip](https://github.com/littepointR/highplant/releases/download/v0.1.0/highplant-python-0.1.0-windows-x64.zip) | [tar.gz](https://github.com/littepointR/highplant/releases/download/v0.1.0/highplant-python-0.1.0-macos-arm64.tar.gz) |

## Start the IDE

The Apple Silicon packages are experimental. We have checked their contents but have not run them on a Mac.
Use macOS 15 or later for Rust. The other editions require macOS 13 or later.

1. Download one archive and verify its SHA-256 digest. Extract the entire archive.
2. On Linux, run the matching program in `bin`. On Windows, open the matching `.exe` in `bin`.
   On macOS, open the `.app` bundle. These builds have no publisher signature or Apple notarization.
3. Install a toolchain for your project. The bundled Java runtime runs the IDE.

### Rust

Install Rust and Cargo. Run `rustup component add rust-src rustfmt clippy` if you use rustup.
Open the folder with `Cargo.toml`. For a new project, use **Find Action** and select **New Cargo Project**.
Rust 0.1.3 imports Cargo targets on project open. Click the hammer beside the run configuration to build.
Expand **targets** in the Cargo tree. Double-click a binary to run it or a test target to run its tests.
Use **Open Target Source** in the context menu for source navigation.
Click the gutter icon beside a `#[test]` function to run or debug that test.
Use the checkboxes beside `#[cfg]` or in `Cargo.toml` to preview features in the editor.
Select **Run → Edit Configurations** to choose a manifest, package, target and build features.
The toolbar uses this configuration when you switch files. Change the build profile beside the hammer.
Use the **Rust** selector in the status bar to change the target for analysis independently of the build.
The tree lists required features. The IDE can add missing features to one command without changing `Cargo.toml`.
To debug firmware, set the address of a compatible GDB server. Use your board tools to program the device.
Place the caret on a macro call and select **Code → Expand Rust Macro** to inspect the expansion.
Select **Settings → Languages & Frameworks → Rust** to change the toolchain or inlay hints.
Use **Settings → Editor → Color Scheme → Rust** for colors and effects.
The native parser supplies the file structure, syntax colors and local edits.
Rust-analyzer supplies types, diagnostics, navigation and cross-file refactoring.

![A Rust test failure and the assertion that caused it](releases/v0.1.3/tests.png)

### C and C++

Install a compiler. For MSVC on Windows, start the IDE from an x64 developer shell.
Open the folder with `CMakeLists.txt`, or use **Find Action → New CMake Project**.
The **CMake** menu configures the build, runs targets and starts CTest.
The package includes clangd, clang-format, CMake, CTest and Ninja.

For both editions, use the main toolbar to run or debug the selected configuration.
Use **Reload Cargo Project** or **Reload CMake Project** to refresh the targets. Double-click a target to open its source.
Click the gutter to set a breakpoint. Use the Debug window to inspect variables, evaluate expressions and step through the program.
Only trust projects that can safely run code on your computer.

### Java, Kotlin and Python

Select a project JDK for Java or Kotlin. Select a local interpreter or a virtual environment for Python.
The Kotlin edition includes the Kotlin plugin and Java support.

## Build from this repository

Use the [Rust release tag](https://github.com/littepointR/highplant/tree/v0.1.3) for Rust 0.1.3.
Use the [original tag](https://github.com/littepointR/highplant/tree/v0.1.0) for 0.1.0.
The default Docker target packages `highplant-rust` for Linux x64.
Use Docker with BuildKit. Mount an output directory and reuse the download cache.

```sh
docker build -t highplant-builder .
mkdir -p out/highplant
docker run --rm -v highplant-cache:/cache -v "$PWD/out/highplant:/out" highplant-builder
docker run --rm -v highplant-cache:/cache -v "$PWD/out/highplant:/out" highplant-builder \
  --edition cpp --platform windows-x64
```

Use `rust`, `cpp`, `java`, `kotlin` or `python` with `--edition`.
Use `linux-x64`, `windows-x64` or `macos-arm64` with `--platform`.

For a proxy with a private certificate authority, pass the host's public CA bundle to BuildKit.
For example, add `--secret id=ca_bundle,src=/etc/ssl/certs/ca-certificates.crt` to the build command on Debian.
Mount the same file read-only at `/etc/ssl/certs/ca-certificates.crt` in the container if it must download dependencies.

For a local build on Linux, install Python 3.12, Cairo, DejaVu fonts, curl, Go 1.27.5 and JDK 25.
For Windows packages, install `github.com/akavel/rsrc@v0.10.2` with Go and put it on PATH.

```sh
python3 -m venv out/highplant-venv
. out/highplant-venv/bin/activate
python -m pip install -r build/highplant/requirements.txt
python build/highplant/assemble.py --edition rust --platform linux-x64 \
  --cache out/highplant-cache --output out/highplant --unpacked
python build/highplant/tests/smoke.py out/highplant rust
xvfb-run -a python build/highplant/tests/integration.py \
  --home out/highplant/highplant-rust --cache out/highplant-cache
```

Omit `--unpacked` to create an archive.
The [Rust workflow](.github/workflows/highplant-rust.yml) verifies the archive digests and opens a test project on Linux and Windows.
It checks the editor, Cargo, the Rust SDK and LLDB before it records the checksums.
It also checks two stops at a firmware breakpoint and disconnects from a simulated Cortex-M0.
The workflow uses QEMU for this test only. The IDE packages do not include the simulator.
The [0.1.0 workflow](.github/workflows/highplant.yml) covers all five editions.

## Source and licenses

Highplant is an independent distribution. The [build](build/highplant/assemble.py) uses the
[verified dependencies](build/highplant/downloads.json) from the 2026.3.2 Open-Source Builds of IntelliJ IDEA and PyCharm.
It compiles the highplant launcher and native plugin from this repository.
The platform binaries come from those versioned builds. The upstream source tree has its own development version.
The native editions retain required Java modules and use open-source language servers and CodeLLDB.
They do not contain the proprietary CLion or RustRover engines.
The Rust grammar, parser utilities and some icons come from [IntelliJ Rust](https://github.com/intellij-rust/intellij-rust/tree/c6657c02bb62075bf7b7ceb84d000f93dda34dc1).
See the [MIT license](build/highplant/licenses/IntelliJ-Rust.txt). The build uses JFlex and Grammar-Kit to generate the parser.

See [the license](LICENSE.txt), [upstream notices](NOTICE.txt) and the license files in each archive.
The release also provides the [runtime sources](https://github.com/littepointR/highplant/releases/download/v0.1.3/JetBrainsRuntime-25.0.5.1b635.117-sources.tar.gz).
See [the upstream guide](UPSTREAM.md) for the original platform build targets.

# highplant 0.1.0

Keep all the files in the extracted directory together. Use the executable in `bin` on Linux or Windows.
Open the application bundle on macOS. Each edition has its own settings. The IDE includes its Java runtime.
Install a compiler or interpreter for your project separately.
On Windows, use the recent projects list in the IDE. The portable launcher does not add projects to the taskbar menu.
On Apple Silicon, use macOS 15 or later for Rust. The other editions require macOS 13 or later.

| Edition | Linux executable | Windows executable | macOS bundle |
| --- | --- | --- | --- |
| Rust | `bin/highplant-rust` | `bin/highplant-rust.exe` | `highplant-rust.app` |
| C and C++ | `bin/highplant-cpp` | `bin/highplant-cpp.exe` | `highplant-cpp.app` |
| Java | `bin/highplant-java` | `bin/highplant-java.exe` | `highplant-java.app` |
| Kotlin | `bin/highplant-kotlin` | `bin/highplant-kotlin.exe` | `highplant-kotlin.app` |
| Python | `bin/highplant-python` | `bin/highplant-python.exe` | `highplant-python.app` |

## Rust

Install a Rust toolchain with Cargo. Add the `rust-src`, `rustfmt` and `clippy` components with rustup.
Open the directory that contains `Cargo.toml`. The **Cargo** menu has commands to build, run, debug, test and clean the project.
**Check Code** runs Clippy. **Format Code** runs `cargo fmt --all`.
For a project with several binaries, enter the binary name in **Toolchain and Run Settings**.
For one standalone source file, open its directory and select the file before you build it.

## C and C++

Install a C or C++ compiler. The IDE includes CMake, CTest, Ninja, clangd and clang-format.
On Windows, start the IDE from an x64 developer shell for MSVC. On macOS, install the Xcode command line tools.
Open the directory that contains `CMakeLists.txt`. Select **CMake → Build** to configure and build the project.
The default directory is `cmake-build-debug`. A build requests a compilation database for clangd.
The IDE selects Ninja for a new build when the compiler environment is available.
Use Ninja or Makefiles for the compilation database. Visual Studio generators do not write this file.
Use a new build directory after you change the generator or compiler.
Use **Run Tests** for CTest. **Check Code** runs clangd on the selected file.
Use **Format Code** to apply clang-format to the selected file.
To compile one file, open its directory and select it. The IDE looks for a C or C++ compiler on your path.

## Native tools

Select **New** on the home screen. Choose **New Cargo Project** or **New CMake Project**.
You can also use **Find Action** to locate these commands.
Choose a new or empty directory. The IDE opens the source file. Each example includes a test.
Only trust a project if you trust its build scripts. The IDE can run project code during code analysis.
The language server starts when you open a matching source file in a trusted local project.
Use **Restart Language Server** after a toolchain change.

### Work with multiple targets

Use **Cargo → Reload Cargo Project** or **CMake → Reload CMake Project**.
The Cargo command reads the local workspace metadata. The CMake command configures the build.
The **Targets** view lists the results. Double-click a target to open its source file.
Select a row and use the buttons above the list to build, run or debug that target.
Libraries support the build command. Cargo can run tests for an individual target.
Use **Reload** after adding or removing targets.

Select **Toolchain and Run Settings** to set a tool directory, select a target or pass program arguments.
Use the toolbar to run or debug the first configuration. Add other configurations under **Run → Edit Configurations**.
The Cargo binary name or CMake target and program arguments in a configuration override the project defaults.
Use the editor context menu to start a task. Open the Run window for the output.
To debug, click the gutter next to a line and select **Debug with LLDB**.
Use the Debug window to step, inspect variables, evaluate expressions or resume.
The debugger uses CodeLLDB and the local operating system must allow debugging.

## Java, Kotlin and Python

Open the project directory and select a project JDK for Java or Kotlin. Kotlin uses the Java platform modules.
For Python, select a Python interpreter or a virtual environment. Use the IDE run configurations to run and debug.

## Distribution

These are independent, unsigned builds. Verify the SHA-256 digest of the archive before you run it.
The Rust and C/C++ editions use open-source language servers and LLDB. They do not include proprietary JetBrains plugins.
The Java platform modules remain in the JVM and native editions. Each edition has a separate launcher and settings.
See `HIGHPLANT.txt`, `LICENSE.txt`, `NOTICE.txt` and the license directory for component information.

# highplant 0.1.3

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
Open the directory that contains `Cargo.toml`. The first import opens **Cargo** on the right.
The window lists the targets in your workspace. You can close it. The IDE continues to refresh the targets when you save a manifest.
Click the hammer next to the run configuration to build the project. You can also select **Build → Build**.
The **Cargo** menu has commands to build, run, debug, test and clean the project.
**Check Code** runs Clippy. **Format Code** runs `cargo fmt --all`.
For a project with several binaries, select the package and target in **Run → Edit Configurations**.
For one standalone source file, open its directory and select the file before you build it.
Under **Settings → Languages & Frameworks → Rust**, set **Standalone file edition** to 2015, 2018, 2021 or 2024.
The compiler and formatter use this edition for standalone files. Cargo uses the edition in each package manifest.

### Rust tools and inlay hints

Select **Cargo → Toolchain and Run Settings** or **Settings → Languages & Frameworks → Rust**.
Automatic selection uses the project toolchain if rustup specifies one. Otherwise, it uses the default toolchain.
Select an installed toolchain or select **Custom directory**. Choose the toolchain directory or its `bin` directory.
Click **Refresh** to check the tools. Click **Apply** to save the selection for this project.
The IDE uses the same selection for Cargo, the debugger build and rust-analyzer.
The Java runtime in the distribution runs the IDE. You can use a Rust SDK without a Java SDK in your project.
Automatic detection keeps an existing project SDK for another language. To replace it, select an installed Rust toolchain and click **Apply**.

The Rust settings have separate controls for types, parameter names, method chains and implicit borrows.
An inline `&mut` shows a borrow that the compiler adds. The hint does not change the source.
If all hints are missing, check **Settings → Editor → Inlay Hints**. Wait for rust-analyzer to finish loading the workspace.
Select **Settings → Editor → Color Scheme → Rust** to change the colors and effects for Rust symbols.
The native parser colors declarations while rust-analyzer loads. Analysis adds colors for symbols from other files.
Use **View → Tool Windows → Structure** to see declarations. At a struct initializer, press **Alt+Enter** to expand or shorten a field.

### Use the Cargo window

Expand the project and its **targets** group. Each target has an icon for its kind.
Double-click a target or press **Enter** to run a binary or example. For a library, test or benchmark target, this starts Cargo tests.
Check the runner before you continue. A runner can program a device.
To open the source, right-click the target and select **Open Target Source**. You can also use the **Edit Source** shortcut.
The context menu also has commands to build, run, debug or test the target.
The toolbar has these commands, from left to right.

| Command | Effect |
| --- | --- |
| Reload All Cargo Projects | Read the manifests and refresh the tree. |
| Attach Cargo Project (+) | Select another `Cargo.toml`. Only attach a project you trust. |
| Detach Cargo Project (−) | Remove the selected project from the tree. Keep its files on disk. |
| Run Cargo Command | Select the project and enter a command such as `test --lib`. |
| Check Code | Run Clippy. |
| Format Code | Run `cargo fmt --all`. |
| Expand All | Show all targets. |
| Collapse All | Collapse the tree. |
| Toolchain and Run Settings | Select a compiler and edit the project defaults. |

Use **+** to attach an independent Cargo project. You can also right-click its `Cargo.toml` in the Project window.
Select **Cargo → Attach Cargo Project**. The IDE lists the workspace members automatically.
The IDE analyzes each attached project separately. Each project uses its own features. Cargo selects the build directory.
When two targets have the same name, hover over each target to see its kind and source path.
Select a project or one of its targets and click **−** to detach it. The IDE keeps the files.
When you save a manifest, the tree shows the refresh status for that project.
If the import fails, the tree keeps the last targets. Point to the project name for the error.
Correct the manifest and save it before you use those targets again.

### Save a Cargo configuration

1. Open **Run → Edit Configurations**. Select a Cargo configuration or add one.
2. Select **Cargo manifest**. A relative path starts in the IDE project directory.
3. Select **Package and target**. Each entry shows the package, the target kind and the name.
   To follow the project settings, select **Project default**. Select a specific binary or example to keep that target.
4. Select a **Profile** or enter a custom name. Leave it empty to let Cargo select the profile.
5. For a cross build, use **Choose** or type a **Target triple**. Install the target in your toolchain first.
6. Enter **Build features**, such as `no-battery,logging`. Select **Disable default features** if necessary.
7. Enter build options such as `--offline --jobs 2` in **Cargo arguments**. Put program arguments in **Program or test arguments**.
8. Save the configuration and select it on the main toolbar. The profile menu beside the hammer also shows the build architecture.

The hammer, Run and Debug use this configuration when you switch editor tabs.
If you detach its manifest or remove the target, reattach the project or select a new target.
For a configuration from 0.1.1, check the manifest and target. That version saved only the binary name and arguments.
The target context menu uses the selected item and Cargo defaults.

If a target needs features, look for **requires** beside its name in the tree.
For example, a target with `required-features = ["board"]` needs the `board` feature.
By default, the IDE adds any missing features to that command. It keeps your explicit choices and leaves the manifest and editor settings unchanged.
Clear **Add required features for this launch** to stop before launch when a feature is missing.

![The lamp-test target needs the board feature. The configuration also selects usb.](https://raw.githubusercontent.com/littepointR/highplant/v0.1.3/releases/v0.1.3/run-config.png)

For other options, select **Run Cargo Command** and enter a command such as `run -p firmware --features board-usb`.
You can also press **Ctrl** twice to open **Run Anything** and type `cargo check --offline --lib`.
Save the temporary configuration from the run menu to use it again. Cargo receives the command as entered.
Choose a target configuration for LLDB or the test tree.

### Run and debug tests

Click the gutter icon beside `main` or a `#[test]` function. Select **Run** or **Debug**.
For a saved configuration, select **Run tests** and enter exact test names separated by commas, such as `board::reads, board::writes`.
Leave the field empty to run all tests for the target. To run ignored tests, enter `--ignored` in **Program or test arguments**.

The test tree reads the standard text output from the Rust test harness.
Double-click a failed test to open the panic location when the harness supplies a path and line number.
Select **Rerun Failed Rust Tests** to repeat failures that the IDE can match to a target.
Custom harnesses and output formats can require the console instead.

### Preview Cargo features

Select **Cargo → Features**. Select a package. The list comes from Cargo metadata.
Select the features you need or select **Restore Cargo defaults**. Click **OK**.
If another feature enables a feature, clear the parent first. Clear **default** to disable the default set.

You can also click the checkbox beside a `#[cfg]` or `#[cfg_attr]` attribute or in the `[features]` section of `Cargo.toml`.
For a condition with several features, select one from the popup.
The check mark shows the state of the feature. For example, these two conditions use the same switch.

```rust
#[cfg(feature = "no-battery")]
fn source() -> &'static str { "USB" }

#[cfg(not(feature = "no-battery"))]
fn source() -> &'static str { "Battery" }
```

Select **no-battery** to analyze the first function. Clear it to analyze the second.
If another package enables a feature, the checkbox shows its effective state. Click it to inspect the source of the selection.
The IDE uses local feature declarations until Cargo can resolve the dependencies offline with the current lockfile.
Change the **Inactive code** color under **Settings → Editor → Color Scheme → Rust**.
Move the pointer over an inactive branch to see why rust-analyzer disabled it.
The IDE saves the selection for the project and keeps `Cargo.toml` unchanged.
These checkboxes affect only editor analysis, navigation, hints and highlighting.
Build, Run, Debug, tests and Clippy use Cargo defaults, required features and the options you specify.
For example, `run -p firmware` and `run --package=firmware` use the same defaults.
Wait for rust-analyzer to reload the project after a change. The checkboxes update before the type hints.

### Select a target for analysis

Click **Rust** in the status bar or use **Cargo → Switch Rust Analysis Target**.
On a platform condition such as `#[cfg(target_arch = "arm")]`, you can also click the gear in the gutter.
Select the host or a target triple. The IDE saves the choice separately for each attached project.
Select **Follow Cargo** to restore the project default.
Point to the status bar to compare the editor target with the target of the selected build configuration.
This selector changes editor analysis only. To run host tests in a firmware project, also select the host in the test configuration.

### Build for a microcontroller

Install the target that your board requires. For example, run `rustup target add thumbv6m-none-eabi` for a Cortex-M0.
Set the target in the project file `.cargo/config.toml`. Keep the linker options that your board requires.

```toml
[build]
target = "thumbv6m-none-eabi"
```

For a target such as `thumbv6m-none-eabi`, the IDE skips the test harness in automatic checks.
It reads `CARGO_BUILD_TARGET` first, then the Cargo configuration in the project and its parent directories.
It also checks the Cargo home directory. Select **Reload All Cargo Projects** after a change outside the project.
The selected configuration can override the target for Build, Run and Debug. **Run Tests** still requests tests explicitly.
Run uses the runner in your Cargo configuration. Check what that runner does before you start it.

### Debug firmware on a GDB server

1. Build the firmware with debug information. Use your board tools to load the matching image and start a compatible GDB server.
2. In **Run → Edit Configurations**, select the manifest, binary and build options for this firmware.
3. Enter the trusted server address in **GDB remote address**, for example `127.0.0.1:3333`.
4. Set a breakpoint. Select this configuration and click **Debug** on the main toolbar.

CodeLLDB uses the local executable for symbols and attaches to the server. The IDE does not send flash or reset commands.
Stop disconnects the debugger. The server controls the device state after disconnect.
Leave the address empty for a local executable. The IDE rejects incompatible targets before it starts the local debugger.

### Inspect a macro expansion

Put the caret on a macro name. Press **Alt+Enter** and select **Expand Rust Macro**, or use **Code → Expand Rust Macro**.
For `#[derive(A, B)]`, place the caret on the required derive name. Use **Copy Expansion** to copy the read-only result.
The IDE requests the expansion from rust-analyzer. Let Cargo finish loading the dependencies and compiling procedural macros first.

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
The IDE restarts rust-analyzer after a toolchain change. Use **Restart Language Server** to restart it manually.

### Work with multiple targets

Use **Cargo → Reload Cargo Project** or **CMake → Reload CMake Project**.
The Cargo command reads the local workspace metadata. The CMake command configures the build.
Double-click a target to open its source file.
In Cargo, use the target context menu. In CMake, select a row and use the buttons above the list.
Libraries support the build command. Cargo can run tests for an individual target.
Use **Reload** if a target is missing.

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

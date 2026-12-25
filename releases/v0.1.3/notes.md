# highplant-rust 0.1.3

This update covers Windows x64 and Linux x64. The [other editions and macOS packages](https://github.com/littepointR/highplant/releases/tag/v0.1.0) stay at 0.1.0.

## Before you run a target

**Double-click now runs a target.** It runs tests for libraries, test targets and benchmarks.
If Cargo uses an external runner, check what it does first. A runner can program a board.
To open the file, right-click the target and select **Open Target Source**.

## Choose how to build

The Cargo tree shows the features that each target requires. The IDE adds missing features to the selected command by default.
In **Run → Edit Configurations**, clear **Add required features for this launch** to stop when a requirement is missing.
The gutter checkboxes still control editor analysis only. Your manifest stays unchanged.

Select a profile beside the hammer. The configuration stores Cargo options separately from arguments for the program or test.
Use the **Rust** selector in the status bar to analyze a different target without changing your build.
For example, you can inspect host code while the selected configuration still builds ARM firmware.

![A launch that preserves usb, adds board and uses the fast profile](https://raw.githubusercontent.com/littepointR/highplant/v0.1.3/releases/v0.1.3/run-config.png)

## Run one test

Click the gutter icon beside `main` or `#[test]` to run or debug it.
With the standard Rust test harness, double-click a failure to open the reported panic location.
Use **Rerun Failed Rust Tests** to repeat only the failures that match a Cargo target.

![The sample test expects 512. The test tree shows 500 and the editor opens line 11.](https://raw.githubusercontent.com/littepointR/highplant/v0.1.3/releases/v0.1.3/tests.png)

## Other changes

- The debugger waits for the GDB connection before it reports the first stop. Use your board tools to load the matching firmware.
- Press **Ctrl** twice and enter a Cargo command such as `cargo check --offline --lib`. Save the temporary configuration to use it again.
- Save a manifest to refresh its project. If Cargo reports an error, the tree keeps the last targets until you fix the manifest.
- Attach another Cargo project without restarting analysis when the new project has no open Rust files.
- In Rust settings, select the edition for standalone files. Cargo projects keep their own editions.

## Install

1. Verify the archive with `SHA256SUMS`. Extract all files into a new directory.
2. Start `bin/highplant-rust.exe` on Windows or `bin/highplant-rust` on Linux.
3. Install Rust and Cargo. With rustup, run `rustup component add rust-src rustfmt clippy`.
4. Open the directory with `Cargo.toml`. Trust only projects whose build scripts you trust.

See the [guide](https://github.com/littepointR/highplant/blob/v0.1.3/build/highplant/GUIDE.md) for build, test and debugging options.
These independent builds have no publisher signature. The archives include JetBrains Runtime, rust-analyzer and CodeLLDB.
The separate runtime source archive is for license compliance.

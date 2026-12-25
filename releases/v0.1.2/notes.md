# highplant-rust 0.1.2

This release updates Rust on Windows x64 and Linux x64. The [other editions and macOS packages](https://github.com/littepointR/highplant/releases/tag/v0.1.0) stay at 0.1.0.

## Upgrade from 0.1.1

**Feature checkboxes now control editor analysis only.** To include a feature in your program, open **Run → Edit Configurations**.
Select the manifest, package and target. Enter the feature in **Build features** or pass it to Cargo, for example `run --features no-battery`.
Check existing configurations once. Older versions saved only the binary name and program arguments.

## Changes

- The toolbar keeps the selected Cargo configuration when you switch files. A missing or detached target produces an error.
- The gutters in Rust sources and `Cargo.toml` show feature selections. Click an inherited feature to inspect its source.
- The editor uses rust-analyzer to dim inactive branches. The checkbox shows the feature state even inside `not(...)`.
- Run Cargo Command keeps your arguments. Equivalent package selectors use the same features. Explicit flags still work.
- Run uses the Cargo runner. Debug checks the target before a local launch. For remote debugging, enter a trusted **GDB remote address** such as `127.0.0.1:3333`.

Use your board tools to load the matching firmware and start the GDB server. The IDE attaches with local symbols.
It does not flash or reset the board. We tested remote attachment with a Cortex-M0 emulator on Linux. We did not test a physical board.

## Preview a feature

The same file has two definitions of `mode`. Both checkboxes show the state of `no-battery`. Only the inactive function appears dim.

| The parent package enables `no-battery` | The parent package leaves it off |
| --- | --- |
| ![Checked boxes with an inferred type of &str](https://raw.githubusercontent.com/littepointR/highplant/v0.1.2/releases/v0.1.2/feature-on.png) | ![Clear boxes with an inferred type of u32](https://raw.githubusercontent.com/littepointR/highplant/v0.1.2/releases/v0.1.2/feature-off.png) |

## Install

1. Verify the archive with `SHA256SUMS`. Extract all files to a new directory.
2. Start `bin/highplant-rust.exe` on Windows or `bin/highplant-rust` on Linux.
3. Install Rust and Cargo. With rustup, run `rustup component add rust-src rustfmt clippy`.
4. Open the directory with `Cargo.toml`. Trust only projects whose build scripts you trust.

See the [guide](https://github.com/littepointR/highplant/blob/v0.1.2/build/highplant/GUIDE.md) for configuration and debugging instructions.
These independent builds have no publisher signature. The archives include JetBrains Runtime, rust-analyzer and CodeLLDB.
The separate runtime source archive is for license compliance. You do not need it to run the IDE.

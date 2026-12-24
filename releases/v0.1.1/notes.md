# highplant-rust 0.1.1

This update covers Windows x64 and Linux x64. See [0.1.0](https://github.com/littepointR/highplant/releases/tag/v0.1.0) for the other packages.

![The Rust editor and Cargo targets with the no-battery feature enabled](https://raw.githubusercontent.com/littepointR/highplant/v0.1.1/releases/v0.1.1/editor.png)

## Install

1. Check the archive against `SHA256SUMS`. Extract all files to a new directory.
2. Start `bin/highplant-rust.exe` on Windows or `bin/highplant-rust` on Linux.
3. Install Rust and Cargo. For rustup, run `rustup component add rust-src rustfmt clippy`.
4. Open the project directory that contains `Cargo.toml`. Trust the project only if you trust its build scripts.

## Changes

- Use the hammer on the main toolbar to build. The Cargo window opens on the right at the first import.
- Expand **targets** or attach a second project with **+**. Each attached project has its own analysis and features.
- Right-click a target to build, run, debug or test it. Double-click a target to open its source.
- Use the Cargo toolbar to run a command, check code with Clippy or format a workspace.
- Click a gutter checkbox next to `#[cfg]` or use **Cargo → Features**. The selection applies to analysis and Cargo tasks.
- Build for a bare-metal target such as `thumbv6m-none-eabi`. Automatic checks skip the host test harness for these targets.
- Place the caret on a macro call or derive name. Use **Code → Expand Rust Macro** to inspect and copy its expansion.
- Use **Settings → Languages & Frameworks → Rust** to select a toolchain. Automatic selection follows rustup and project overrides.
- Switch inferred types, parameter names, chain types and implicit borrows on or off separately.
- Use **Settings → Editor → Color Scheme → Rust** to customize colors and effects. Rust files, Cargo manifests and lockfiles have distinct icons.
- Use the Structure window to navigate declarations. Press **Alt+Enter** at a struct initializer to expand or shorten a field.

Highplant combines a native parser with the bundled rust-analyzer. The grammar and some icons come from the MIT-licensed [IntelliJ Rust project](https://github.com/intellij-rust/intellij-rust/tree/c6657c02bb62075bf7b7ceb84d000f93dda34dc1).
See the [user guide](https://github.com/littepointR/highplant/blob/v0.1.1/build/highplant/GUIDE.md) for the Cargo toolbar and feature controls.
These independent builds have no publisher signature. The archives include JetBrains Runtime, rust-analyzer and CodeLLDB.
The separate JetBrains Runtime source archive is for license compliance. You do not need it to run the IDE.

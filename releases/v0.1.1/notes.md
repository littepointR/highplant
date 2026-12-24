# highplant-rust 0.1.1

This update covers Windows x64 and Linux x64. See [0.1.0](https://github.com/littepointR/highplant/releases/tag/v0.1.0) for the other packages.

## Install

1. Check the archive against `SHA256SUMS`. Extract all files to a new directory.
2. Start `bin/highplant-rust.exe` on Windows or `bin/highplant-rust` on Linux.
3. Install Rust and Cargo. For rustup, run `rustup component add rust-src rustfmt clippy`.
4. Open the project directory that contains `Cargo.toml`. Trust the project only if you trust its build scripts.

## Changes

- Use the hammer on the main toolbar to build. The Cargo window opens on the right at the first import.
- Use **Settings → Languages & Frameworks → Rust** to select a toolchain. Automatic selection follows rustup and project overrides.
- Switch inferred types, parameter names, chain types and implicit borrows on or off separately.
- Use **Settings → Editor → Color Scheme → Rust** to customize colors and effects. Rust files have an orange R icon.
- Use the Structure window to navigate declarations. Press **Alt+Enter** at a struct initializer to expand or shorten a field.

Highplant combines a native parser with the bundled rust-analyzer. The parser uses the MIT-licensed [IntelliJ Rust grammar](https://github.com/intellij-rust/intellij-rust/tree/c6657c02bb62075bf7b7ceb84d000f93dda34dc1).
These independent builds have no publisher signature. The archives include JetBrains Runtime, rust-analyzer and CodeLLDB.
The separate JetBrains Runtime source archive is for license compliance. You do not need it to run the IDE.

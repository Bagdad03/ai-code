<!-- Modified for AI Code from Codex CLI Companion by lawlielt. -->

# Compatibility checks

For the Windows release, follow the [build and verification instructions](../docs/releasing.md#build-and-verify-windows-zips). `verify_windows_distribution.py` checks the GitHub and Marketplace ZIPs for Windows x86-64 metadata, System Codex packaging, license files and the expected ZIP updater contents.

The POSIX diagnostics in this directory require Codex on `PATH` and a host with PTY support. `relay_gate.py` exercises the Codex TUI and App Server through the relay. `supervised_launch_gate.py` exercises a shell-owned launcher and process cleanup. Run either script with `--help` to see its options. These scripts write local diagnostics under `compatibility/runtime/` by default.

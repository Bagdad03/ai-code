<!-- Modified for AI Code from Codex CLI Companion by lawlielt. -->

# Compatibility checks

For the Windows release, follow the [build and verification instructions](../docs/releasing.md#build-and-verify-windows-zips). `verify_windows_distribution.py` checks the GitHub and Marketplace ZIPs for Windows x86-64 metadata, System Codex packaging, license files and the expected ZIP updater contents.

## Windows release check

Run on an interactive Windows desktop with Python 3.11+, Git, JDK 25 (`JAVA_HOME`), System Codex (`codex.exe` on `PATH`) and both IDEA installations with Terminal enabled. Use the SHA-256 recorded when the candidate was built or signed. The example uses the local GitHub candidate for 0.1.37. Replace the paths, filename and digest for your release.

```powershell
python compatibility/windows_release_gate.py `
    out/windows-zips/codex-cli-review-0.1.37-windows-x86_64.zip `
    --sha256 05fb6e7f2fc68b0c353b728a2c52dbce025d32381f00872e53aef3e69b0f41d8 `
    --idea 'C:\path\to\IDEA 2026.2' 'C:\path\to\IDEA 2026.3'
if ($LASTEXITCODE -ne 0) { throw 'Windows release check failed' }
```

Use `--marketplace` for the Marketplace layout. Use `--jdk <directory>` and `--cli <codex.exe>` to override discovery. The script checks the ZIP and both build numbers before launching each IDEA build in turn with an isolated profile. Leave its windows alone during the run. Each instance installs the ZIP through **Settings > Plugins > Install Plugin from Disk**, restarts, checks the loaded version and compares installed files with the archive.

The test opens a file in one Git root and selects the other root in **Open AI Code**. It drives three native `/review` commands and a follow-up in the same terminal. A loopback server uses synthetic credentials and scripted Responses API events to exercise the real Git tools without paid model requests. The checks cover large patches read by path, staged and unstaged edits, renames, ignored files, untracked text and binary files, CRLF, and movement of `main` before and after the first diff. Both repositories must finish with their original files, staged entries and refs.

The command exits nonzero on failure. Each run prints the isolated profile paths under `build/release-check/`. Inspect `progress.txt`, `terminal.txt` and `log/idea.log` there. The profiles include IDE caches and can take about 1 GB per pair. Remove old test profiles after the IDEs exit when you no longer need the diagnostics.

The UI driver targets English IDEA and Codex CLI 0.180.0. Recheck the menu labels and tool protocol when upgrading the CLI.

## POSIX diagnostics

The POSIX diagnostics in this directory require Codex on `PATH` and a host with PTY support. `relay_gate.py` exercises the Codex TUI and App Server through the relay. `supervised_launch_gate.py` exercises a shell-owned launcher and process cleanup. Run either script with `--help` to see its options. These scripts write local diagnostics under `compatibility/runtime/` by default.

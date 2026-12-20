# Releasing AI Code

## GitHub Releases

AI Code 0.1.31.11 for Windows x86-64 uses System Codex and supports IntelliJ IDEA 2026.2 and 2026.3. Attach the checked Windows ZIP to the GitHub release for the matching `v0.1.31.11` tag. Keep the upstream attribution and Apache 2.0 license in the source and archive.

## Future JetBrains Marketplace listing

- Keep the plugin ID `dev.codexreview.cli`. The planned free Stable listing uses separate packages per supported platform. Apple Silicon has its own [build and validation plan](plans/macos-arm64.md).
- Check the proposed name and plugin ID in Marketplace before submission. Fill in the publisher's name, public website and contact email. Link the public repository, `LICENSE` and [privacy information](../PRIVACY.md) from the listing. Limit the compatible IDEs to IntelliJ IDEA in General Information and confirm how the account chooser's local email lookup meets the Marketplace consent requirement.
- Review the remaining third-party licenses of both linked clients. The packages already include the pinned V8 and Ratatui notices. Repeat Plugin Verifier on the release artifacts and resolve the internal VCS and VFS API usages in file creation and Java rename before submission. [Internal API guidance](https://plugins.jetbrains.com/docs/intellij/api-internal.html)
- Create the initial listing by uploading the first checked package manually. Upload the other platform package to the same listing in Stable. [Publication instructions](https://plugins.jetbrains.com/docs/intellij/publishing-plugin.html)

## Build the Windows Marketplace candidate

The Marketplace package uses the installed System Codex CLI. IntelliJ IDEA handles plugin updates in **Settings > Plugins**. The GitHub ZIP includes **Tools > Update AI Code from ZIP...** for updating from a downloaded archive.

```powershell
.\gradlew.bat "-PreviewIdePath=$ideaPath" '-PpluginVersion=0.1.32' `
    '-PcodexComposerPlatform=windows-x86_64' '-PaiCodeReleaseTarget=marketplace' `
    test buildPlugin verifyPlugin
```

The Marketplace ZIP is in `build/marketplace/distributions`. Use `compatibility/verify_windows_distribution.py` with the GitHub ZIP followed by the Marketplace ZIP to check the packaged actions, classes, and platform metadata.

## Build both platform packages

Use JDK 25. The Windows x64 ZIP uses System Codex and blocks profiles requiring managed HTTPS or the managed GitLab proxy. For the Linux client, use the [Docker commands](../AGENTS.md) and pass `-e CARGO_PROFILE_RELEASE_OPT_LEVEL=s -e CARGO_PROFILE_RELEASE_LTO=thin`. The Linux ZIP includes that native client.

Machine-local Gradle properties `pluginVendorName`, `pluginVendorUrl`, and `pluginVendorEmail` can supply the public metadata for the publisher. Keep personal configuration and credentials outside the repository. Run the following from the project root for the desired platform.

```powershell
$ideaPath = 'C:\path\to\IntelliJ IDEA'
$version = '0.1.31.11'
.\gradlew.bat "-PreviewIdePath=$ideaPath" "-PpluginVersion=$version" `
    '-PcodexComposerPlatform=windows-x86_64' test buildPlugin verifyPlugin

$composerDir = 'build/native-codex/dist'
.\gradlew.bat "-PreviewIdePath=$ideaPath" "-PpluginVersion=$version" `
    '-PcodexComposerPlatform=linux-x86_64' "-PcodexComposerDir=$composerDir" test buildPlugin verifyPlugin
```

The outputs in `build/distributions` end in `-windows-x86_64.zip` and `-linux-x86_64.zip`. Each descriptor includes its operating system, x86-64 architecture and platform-specific version. Check that the Windows ZIP has `system-codex-only` alongside `lib/` and has no `native/` directory. The Linux client needs an executable file mode of `0755` and its licenses under `native/`. Use Plugin Verifier with IDEA 262 and 263 for each supported OS and install each archive on its matching OS before uploading it. [OS-specific versions](https://plugins.jetbrains.com/docs/marketplace/os-architecture-specific-plugin-versions.html)

## Verify the official Codex runtime on Windows x64

Install the plugin in IDEA 262 and 263. Start with Codex CLI unavailable on IDEA's PATH and verify the link to the installation instructions. Make the CLI available and verify both accounts, an explicit path, the Windows `codex.cmd` wrapper, and `/resume`. Verify that managed settings block the affected profiles before launch.

Update the installed Codex CLI through its package manager. Bundled builds use the patched native binaries from the packaging instructions.

## Verify local updates on Windows

**Tools > Update AI Code from ZIP...** is a supported manual update path between Windows x64 System Codex builds. IDEA activates the newer ZIP in the same process, and AI Code attempts to restore the previous version if activation fails.

Use **Install Plugin from Disk** to move from older Bundled packages to the first System Codex package. To verify the ZIP updater, use two System Codex releases with the same plugin ID and increasing versions. The updater chooses a new installation directory from the package version.

On each supported IDEA build, finish requests and close all AI Code tabs before selecting the newer ZIP. Confirm that the same IDEA process and project remain open, both profiles can resume their original sessions, and a later normal start removes the previous installation. Test a failed activation and confirm that the previous version loads again.

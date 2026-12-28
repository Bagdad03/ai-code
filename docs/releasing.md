# Releasing AI Code

## Windows x86-64 release targets

Both Windows ZIPs use an installed System Codex CLI (`codex.exe` or `codex.cmd`) and support IntelliJ IDEA 2026.2 and 2026.3 (builds `262` through `263.*`). Profiles requiring managed HTTPS or a managed GitLab proxy are unsupported on Windows. The plugin ID is `dev.codexreview.cli` for both targets.

| Target | Distribution | AI Code plugin updates |
| --- | --- | --- |
| `marketplace` | Windows x86-64 ZIP for the free Stable listing | **Settings > Plugins**. Restart IDEA when prompted. |
| `zip` (default) | GitHub Releases ZIP | **Tools > Update AI Code from ZIP...**. AI Code attempts rollback if activation fails. |

The **Update Codex to …** button updates an eligible System Codex npm installation in either target. It operates independently of AI Code plugin updates.

### Verification of the ZIP updater

The GitHub build uses IntelliJ's internal plugin management APIs in `PluginUpdateCoordinator` to validate the ZIP, unload the running plugin and restore it if activation fails. The standalone verifier reports `Compatible` with internal API usage on IDEA 262 and 263. The strict Gradle `verifyPlugin` task treats `INTERNAL_API_USAGES` as a failure. Record this result separately from the runtime update tests.

The Marketplace build excludes `src/localZipUpdate`. Verify this ZIP independently and investigate any internal API usage in its report. Use `--marketplace` with the Windows release check for this archive.

## Build and verify Windows ZIPs

Use JDK 25 and build against an installed IDEA 2026.2. Set `$version` to the release version and `$ideaPath` to the IDEA installation directory. The Marketplace ZIP has the plain plugin version. The GitHub descriptor appends `-windows-x86_64`.

```powershell
$ideaPath = 'C:\path\to\IntelliJ IDEA 2026.2'
$version = '0.1.32'

.\gradlew.bat "-PreviewIdePath=$ideaPath" "-PpluginVersion=$version" `
    '-PcodexComposerPlatform=windows-x86_64' '-PaiCodeReleaseTarget=marketplace' `
    test buildPlugin verifyPlugin
if ($LASTEXITCODE -ne 0) { throw 'Marketplace build or verification failed' }

.\gradlew.bat "-PreviewIdePath=$ideaPath" "-PpluginVersion=$version" `
    '-PcodexComposerPlatform=windows-x86_64' '-PaiCodeReleaseTarget=zip' `
    test buildPlugin verifyPlugin
if ($LASTEXITCODE -ne 0) { throw 'GitHub build or verification failed' }

$marketplaceZip = "build/marketplace/distributions/codex-cli-review-$version-marketplace-windows-x86_64.zip"
$githubZip = "build/distributions/codex-cli-review-$version-windows-x86_64.zip"
python compatibility/verify_windows_distribution.py $githubZip $marketplaceZip
```

The archive check covers the Windows x86-64 dependencies, `system-codex-only`, absence of bundled binaries, and the expected ZIP updater action and classes for each target. Keep [LICENSE](../LICENSE), upstream attribution in [NOTICE](../NOTICE), and [PRIVACY.md](../PRIVACY.md) alongside `lib/`.

Record the SHA-256 and copy the exact candidate to `out/windows-zips/`. Run the [Windows release check](../compatibility/README.md#windows-release-check) against that file on both IDEA builds to verify installation and native `/review`.

Use [Plugin Verifier](https://plugins.jetbrains.com/docs/intellij/verifying-plugin-compatibility.html) on the exact candidate ZIP against both IDEA builds. The Gradle task checks the IDEA installation selected for the build. Use the standalone verifier to check the same archive against the other IDEA version.

In isolated Windows profiles for both IDEA versions, verify CLI discovery and the installation link when Codex is absent, both Codex profiles, explicit email consent, a configured `codex.cmd` path, and `/resume`. Check that managed profiles are blocked before launch. Include a delayed first TUI connection and the applicable plugin update path in the release checks.

## Publish the Windows Marketplace build

1. Confirm the name **AI Code** and plugin ID `dev.codexreview.cli` in the Marketplace account. Create or select the Vendor Profile, declare the applicable trader status, and accept the Developer Agreement. [First upload](https://plugins.jetbrains.com/docs/marketplace/uploading-a-new-plugin.html)
2. Set the public vendor name, website, and support email with the machine-local Gradle properties `pluginVendorName`, `pluginVendorUrl`, and `pluginVendorEmail`. Write English change notes for the release. Prepare the listing with links to the matching public source, the Apache 2.0 license, the privacy policy, and the support channel.
3. Build the final `marketplace` ZIP and sign it with [Marketplace ZIP Signer](https://plugins.jetbrains.com/docs/intellij/plugin-signing.html). Keep the signing key and its credentials outside the repository. Verify the signature and record the SHA-256 of the signed ZIP. Run Plugin Verifier on that ZIP against builds 262 and 263.
4. Upload the signed ZIP manually with **Upload plugin** as a free Stable release for Windows x86-64. Limit the listing to IntelliJ IDEA in **General Information**. After approval, test installation and updates in **Settings > Plugins** on both IDEA versions. When updating a prior disk install, check the selected update source and confirm that `/resume` opens its saved conversations.

## GitHub Releases and other ZIP builds

Attach the verified GitHub Windows ZIP to the release for the matching `v<version>` tag. For Windows x64, **Tools > Update AI Code from ZIP...** activates a newer System Codex ZIP in the same IDEA process. Use **Install Plugin from Disk** to move from older Bundled packages to the first System Codex release.

The Windows ZIP attached to GitHub release 0.1.36 used the Marketplace layout. To switch from 0.1.36 to the GitHub ZIP, use **Settings > Plugins > Install Plugin from Disk** and restart IDEA if prompted. Subsequent GitHub ZIP updates are available through **Tools > Update AI Code from ZIP...**.

For a GitHub update check, build two increasing versions with the same plugin ID. In each supported IDEA build, finish requests and close all AI Code tabs before selecting the newer file. Confirm that the IDEA process and project stay open, both profiles can resume their sessions, and a later normal start removes the old installation. Test failed activation and rollback to the previous version.

For the separate Linux x86-64 ZIP, follow the [native Linux build instructions](../AGENTS.md#universal-plugin-zip). Use `CARGO_PROFILE_RELEASE_OPT_LEVEL=s` and `CARGO_PROFILE_RELEASE_LTO=thin` for the native release build, then package the native client with the default `zip` target.

```powershell
$composerDir = 'build/native-codex/dist'
.\gradlew.bat "-PreviewIdePath=$ideaPath" "-PpluginVersion=$version" `
    '-PcodexComposerPlatform=linux-x86_64' "-PcodexComposerDir=$composerDir" `
    test buildPlugin verifyPlugin
```

The Linux ZIP in `build/distributions` includes the native client with mode `0755` and its licenses under `native/`. See the separate [macOS ARM64 build instructions](plans/macos-arm64.md) for that target.

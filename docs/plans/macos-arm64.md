# AI Code for macOS on Apple Silicon

The build and launcher support Apple Silicon. The first native build, archive and macOS runtime validation are pending.

## First release

Ship a separate ZIP for Apple Silicon. Add Intel support later if needed, with a separate native build and runtime verification.

## Build the native client

Use an Apple Silicon Mac or a macOS ARM64 runner with Xcode Command Line Tools, native Rust 1.99.1 and Python 3.11 or newer. GitHub Actions provides ARM64 `macos-15` runners. OpenAI uses `macos-15-xlarge` for the upstream Cargo release job.

```sh
uname -m  # arm64
xcode-select -p
rustup toolchain install 1.99.1 --profile minimal
python3 native/build-composer.py --output-dir build/native-codex/mac-dist
file build/native-codex/mac-dist/mac-arm64/codex
build/native-codex/mac-dist/mac-arm64/codex --version
```

[`native/build-composer.py`](../../native/build-composer.py) applies the AI Code patch to Codex 0.172.0 and verifies the source archive, V8 manifest, library and bindings against the pinned checksums. Cargo targets `aarch64-apple-darwin` with `opt-level=s`, ThinLTO and 16 codegen units. Record the resulting native file and archive sizes when both are available.

[Codex release workflow](https://github.com/openai/codex/blob/rust-v0.172.0/.github/workflows/rust-release.yml) · [V8 release artifacts](https://github.com/openai/codex/releases/expanded_assets/rusty-v8-v152.2.0) · [GitHub-hosted runners](https://docs.github.com/en/actions/reference/runners/github-hosted-runners)

## Package and launch

[`BridgeSessionBundle`](../../src/main/kotlin/com/openai/codex/jetbrains/bridge/BridgeSessionBundle.kt) selects the bundled terminal client when IDEA runs on macOS ARM64 and uses the POSIX launcher. The App Server comes from the installed Codex CLI. The background email lookup resolves `codex` using IDEA's imported shell environment.

With JDK 25, run these Gradle gates when packaging is requested. Set `release_version` to the intended plugin version and `idea_path` to the installed ARM64 IDEA application path.

```sh
./gradlew "-PreviewIdePath=$idea_path" "-PpluginVersion=$release_version" \
  -PcodexComposerPlatform=mac-arm64 -PcodexComposerDir=build/native-codex/mac-dist \
  test buildPlugin verifyPlugin
```

The archive name ends in `-mac-arm64.zip`. Its plugin directory includes `native/mac-arm64/codex` with mode `0755` and upstream `LICENSE` and `NOTICE` alongside the `mac-arm64` directory. Marketplace variants can be configured separately if needed.

[JetBrains Marketplace platform-specific versions](https://plugins.jetbrains.com/docs/marketplace/os-architecture-specific-plugin-versions.html) · [IntelliJ Platform Gradle Plugin 2.19.0](https://github.com/JetBrains/intellij-platform-gradle-plugin/releases/tag/2.19.0)

## Verify on macOS

- Run the project gates for IntelliJ Platform builds 262 and 263. Verify the ZIP contents, executable permissions and ARM64 Mach-O architecture.
- Install the ZIP in IntelliJ on an Apple Silicon Mac. Confirm that the Terminal and the background account lookup can find `codex` on `PATH`. Exercise both account profiles, Esc, Tab, and editor selection transfer.
- Before public distribution, test the downloaded ZIP under Gatekeeper. Evaluate Developer ID signing and notarization of the native executable and verify V8 behavior with the relevant entitlements if signing with the hardened runtime.

[Apple notarization guidance](https://developer.apple.com/documentation/security/notarizing-macos-software-before-distribution)

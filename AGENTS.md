<!-- Modified for AI Code from Codex CLI Companion by lawlielt. -->

# Project agent guidance

- Use JDK 25 and the checked-in Gradle wrapper. The local gates are `test buildPlugin verifyPlugin`. Compile against IntelliJ Platform build 262 and verify compatibility with builds 262 and 263. Use `-PreviewIdePath=<IDE directory>` to use an installed IDE.
- Keep terminal startup shell-owned. Each managed tab owns its mode, local protocol relay, and editable IDE diffs. The toolbar and editor actions target the most recently selected managed tab. The relay pins its tab's mode before each turn and fails closed when its managed session cannot start.
- Manual updates and creations review one text file. A Java class rename reviews its declaration, file name and resolved uses together in one IDEA diff window. Apply uses the reviewer-edited documents and rechecks paths and contents before writing. Reject, cancellation, and session teardown resolve pending proposals without writing.
- Keep Terminal integration optional in `META-INF/plugin-terminal.xml` and attach file references to the owned terminal widget only. The Windows x86-64 package and development sandboxes use the installed Codex CLI. The universal, Linux x86-64 and macOS ARM64 packages include their native clients.

## Plugin ZIP location

- Place every installable plugin ZIP directly in `out/windows-zips/` and link to it there. Keep all versions, platforms, and build variants in this one folder. Do not create per-build subfolders.
- Keep the standard filename for the latest build. Before replacing a different ZIP with the same name, append the first eight characters of its SHA-256 to the older filename before `.zip`. Keep each `.zip.sha256` file beside its ZIP and verify that both the filename and digest match.

## Universal plugin ZIP

- Bundle both x86-64 clients in one ZIP. Use `native/build-composer.py --output-dir <shared-output>` on both platforms. After changing the native patch, build both clients from that patch before packaging.
- On Windows, build in an x64 Visual Studio developer shell. For Linux, use Docker Desktop in Linux-container mode. Use the Rust version pinned in `native/build-composer.py` and the corresponding Debian Bookworm image. For the current pin, run the following from the plugin directory in PowerShell. Set `$out` to the same directory used for the Windows client.

```powershell
$out = (New-Item -ItemType Directory -Force 'build/native-codex/dist').FullName
$native = (Resolve-Path 'native').ProviderPath
$image = 'rust:1.99.1-bookworm'
docker pull $image
if ($LASTEXITCODE -ne 0) { throw 'Could not pull the Rust build image' }
docker run --rm --memory 22g --cpus 14 `
  --mount "type=bind,source=$native,target=/project/native,readonly" `
  --mount "type=bind,source=$out,target=/out" `
  --mount type=volume,source=aicode-tui-cargo,target=/usr/local/cargo/registry `
  --mount type=volume,source=aicode-tui-git,target=/usr/local/cargo/git `
  --mount type=volume,source=aicode-tui-target-0118,target=/work `
  -e CARGO_BUILD_JOBS=14 -e CARGO_NET_GIT_FETCH_WITH_CLI=true `
  $image python3 /project/native/build-composer.py --work-dir /work --output-dir /out
if ($LASTEXITCODE -ne 0) { throw 'Linux composer build failed' }
```

- Pass `"-PcodexComposerDir=$out"` and the release's `-PpluginVersion` to the Gradle gates. Verify the final ZIP contains `native/windows-x86_64/codex.exe`, `native/linux-x86_64/codex` with mode `0755`, and the upstream `LICENSE` and `NOTICE`. Run native terminal smoke tests for input changes on both platforms.
- After Linux testing, remove the Rust image with `docker image rm $image`. Keep the named build caches for the next build unless asked to clear them.

## Apple Silicon plugin ZIP

- Build the ARM64 terminal client on an Apple Silicon Mac or a macOS ARM64 runner with the pinned Rust toolchain and Xcode Command Line Tools. Use a separate output directory and package with `-PcodexComposerPlatform=mac-arm64` and `-PcodexComposerDir=<mac-output>`. See [the macOS build and test commands](docs/plans/macos-arm64.md).
- Verify `native/mac-arm64/codex` is an ARM64 Mach-O executable with mode `0755`, and the archive contains upstream `LICENSE` and `NOTICE`. Verify the installed plugin and terminal on Apple Silicon before declaring macOS runtime support validated.

## JetBrains Marketplace

- Build the Windows x86-64 package with `-PcodexComposerPlatform=windows-x86_64` and `-PaiCodeReleaseTarget=marketplace`. This target uses System Codex and updates AI Code through **Settings > Plugins**. See [the release instructions](docs/releasing.md).
- Verify the same Marketplace ZIP against IDEA builds 262 and 263. The default `zip` target remains the GitHub release path, including the bundled build instructions above.
- Keep the plugin ID stable and include the plugin's `LICENSE`, `NOTICE`, and `PRIVACY.md` alongside `lib/`. Preserve the bundled Codex client's separate notices and third-party licenses under `native/`.

"""Build the patched Codex client for Windows or Linux x86-64 or macOS ARM64."""

import argparse
import hashlib
import os
import platform
from pathlib import Path
import shutil
import subprocess
import sys


VERSION = "0.172.0"
RUST = "1.99.1"
SOURCE_NAME = f"codex-rust-v{VERSION}"
SOURCE_SHA256 = "8a4a4bd174f87394ed7a63c8fe1bf8207d9d691468e465fe56e418018ecc5549"
SOURCE_URL = f"https://codeload.github.com/openai/codex/tar.gz/refs/tags/rust-v{VERSION}"
V8_VERSION = "152.2.0"
NATIVE = Path(__file__).resolve().parent
BUILD = NATIVE.parent / "build" / "native-codex"


def verified_download(url, path, sha256):
    if not path.is_file():
        download = path.with_suffix(path.suffix + ".part")
        subprocess.run([
            "curl", "--fail", "--location", "--silent", "--show-error", "--retry", "3",
            "--connect-timeout", "20", "--output", str(download), url,
        ], check=True)
        download.replace(path)
    with path.open("rb") as data:
        if hashlib.file_digest(data, "sha256").hexdigest() != sha256:
            raise SystemExit(f"Unexpected SHA-256 for {path}")
    return path


def checksums(path):
    return {name: digest for digest, name in (line.split() for line in path.read_text().splitlines() if line)}


def prepare_v8(source, build, target):
    variant = f"ptrcomp_sandbox_release_{target}"
    manifest_name = f"rusty_v8_{variant}.sha256"
    version_file = V8_VERSION.replace(".", "_")
    trusted = checksums(source / "third_party" / "v8" / f"rusty_v8_{version_file}_release_manifests.sha256")
    base = f"https://github.com/openai/codex/releases/download/rusty-v8-v{V8_VERSION}"
    assets = build / "rusty-v8"
    assets.mkdir(parents=True, exist_ok=True)
    manifest = verified_download(f"{base}/{manifest_name}", assets / manifest_name, trusted[manifest_name])
    hashes = checksums(manifest)
    archive = f"rusty_v8_{variant}.lib.gz" if target.endswith("-windows-msvc") else f"librusty_v8_{variant}.a.gz"
    binding = f"src_binding_{variant}.rs"
    return {
        "RUSTY_V8_ARCHIVE": str(verified_download(f"{base}/{archive}", assets / archive, hashes[archive])),
        "RUSTY_V8_SRC_BINDING_PATH": str(verified_download(f"{base}/{binding}", assets / binding, hashes[binding])),
    }


def prepare_source(build):
    build.mkdir(parents=True, exist_ok=True)
    archive = verified_download(SOURCE_URL, build / f"{SOURCE_NAME}.tar.gz", SOURCE_SHA256)

    patches = [
        NATIVE / "codex-tui.patch",
        NATIVE / "managed-https-read.patch",
        NATIVE / "sqlite-migration-line-endings.patch",
    ]
    revision = hashlib.sha256(b"".join(hashlib.sha256(patch.read_bytes()).digest() for patch in patches)).hexdigest()[:12]
    checkout = build / f"source-{revision}"
    source = checkout / SOURCE_NAME
    ready = checkout / ".patched"
    if not ready.exists():
        checkout.mkdir(parents=True, exist_ok=True)
        subprocess.run(["tar", "-xzf", str(archive), "-C", str(checkout)], check=True)
        git_env = dict(os.environ, GIT_CEILING_DIRECTORIES=str(checkout))
        patch_args = [str(patch) for patch in patches]
        subprocess.run(["git", "apply", "--check", *patch_args], cwd=source, env=git_env, check=True)
        subprocess.run(["git", "apply", *patch_args], cwd=source, env=git_env, check=True)
        # The release tag sets the workspace version after Cargo.lock is generated.
        lockfile = source / "codex-rs" / "Cargo.lock"
        blocks = lockfile.read_text(encoding="utf-8").split("\n[[package]]\n")
        for index, block in enumerate(blocks[1:], 1):
            if "\nsource = " not in block:
                blocks[index] = block.replace('\nversion = "0.0.0"\n', f'\nversion = "{VERSION}"\n', 1)
        lockfile.write_text("\n[[package]]\n".join(blocks), encoding="utf-8", newline="\n")
        ready.touch()
    return source


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--work-dir", type=Path, default=BUILD)
    parser.add_argument("--output-dir", type=Path, default=BUILD / "dist")
    args = parser.parse_args()
    machine = platform.machine().lower()
    x64 = machine in ("amd64", "x86_64")
    mac_arm64 = sys.platform == "darwin" and machine in ("arm64", "aarch64")
    if sys.platform == "win32" and x64:
        platform_name, rust_target, executable = "windows-x86_64", "x86_64-pc-windows-msvc", "codex.exe"
    elif sys.platform == "linux" and x64:
        platform_name, rust_target, executable = "linux-x86_64", "x86_64-unknown-linux-gnu", "codex"
    elif mac_arm64:
        platform_name, rust_target, executable = "mac-arm64", "aarch64-apple-darwin", "codex"
    else:
        raise SystemExit("Use an x86-64 Windows or Linux host or an Apple Silicon Mac with native ARM64 tools")
    build = args.work_dir.resolve()
    source = prepare_source(build)
    env = os.environ.copy()
    env.update(prepare_v8(source, build, rust_target))
    if sys.platform == "win32":
        env.setdefault("LIBSQLITE3_FLAGS", "SQLITE_DISABLE_INTRINSIC")
    if mac_arm64:
        env.setdefault("CARGO_NET_GIT_FETCH_WITH_CLI", "true")
    env.setdefault("CARGO_TARGET_DIR", str(build / f"target-{platform_name}"))
    env.setdefault("CARGO_PROFILE_RELEASE_LTO", "thin" if mac_arm64 else "false")
    env.setdefault("CARGO_PROFILE_RELEASE_DEBUG", "0")
    env.setdefault("CARGO_PROFILE_RELEASE_OPT_LEVEL", "s" if mac_arm64 else "1")
    env.setdefault("CARGO_PROFILE_RELEASE_CODEGEN_UNITS", "16")
    env.setdefault("CARGO_PROFILE_RELEASE_STRIP", "symbols")
    cargo = ["cargo", f"+{RUST}", "build", "--locked", "--release", "--package", "codex-cli", "--bin", "codex"]
    executables = [executable]
    if sys.platform == "win32":
        cargo.extend(["--package", "codex-code-mode-host", "--bin", "codex-code-mode-host"])
        executables.append("codex-code-mode-host.exe")
    target_dir = Path(env["CARGO_TARGET_DIR"])
    if mac_arm64:
        cargo.extend(["--target", rust_target])
        target_dir /= rust_target
    subprocess.run(cargo, cwd=source / "codex-rs", env=env, check=True)
    output = args.output_dir.resolve()
    destination = output / platform_name
    destination.mkdir(parents=True, exist_ok=True)
    for binary in executables:
        shutil.copy2(target_dir / "release" / binary, destination / binary)
        print(destination / binary)
    for notice in ("LICENSE", "NOTICE"):
        shutil.copyfile(source / notice, output / notice)


if __name__ == "__main__":
    main()

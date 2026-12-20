import hashlib
import importlib.util
import os
from pathlib import Path
import sys
import tarfile
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch


SPEC = importlib.util.spec_from_file_location("build_composer", Path(__file__).with_name("build-composer.py"))
composer = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(composer)


class BuildComposerTest(unittest.TestCase):
    def test_builds_and_exports_both_windows_executables(self):
        with TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            source = root / "source"
            (source / "codex-rs").mkdir(parents=True)
            (source / "LICENSE").touch()
            (source / "NOTICE").touch()
            output = root / "out"

            def cargo(command, *, cwd, env, check):
                self.assertEqual(cwd, source / "codex-rs")
                release = Path(env["CARGO_TARGET_DIR"]) / "release"
                release.mkdir(parents=True, exist_ok=True)
                for package, binary in (("codex-cli", "codex"), ("codex-code-mode-host", "codex-code-mode-host")):
                    if package in command and binary in command:
                        (release / f"{binary}.exe").write_bytes(binary.encode("ascii"))

            with (
                patch.object(sys, "argv", ["build-composer.py", "--work-dir", str(root / "work"), "--output-dir", str(output)]),
                patch.object(sys, "platform", "win32"),
                patch.object(composer.platform, "machine", return_value="AMD64"),
                patch.object(composer, "prepare_source", return_value=source),
                patch.object(composer, "prepare_v8", return_value={}),
                patch.object(composer.subprocess, "run", side_effect=cargo),
                patch.dict(os.environ, {}, clear=True),
            ):
                composer.main()

            windows = output / "windows-x86_64"
            self.assertEqual((windows / "codex.exe").read_bytes(), b"codex")
            self.assertEqual((windows / "codex-code-mode-host.exe").read_bytes(), b"codex-code-mode-host")

    def test_prepare_source_applies_client_and_server_patches(self):
        with TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            source = root / composer.SOURCE_NAME / "codex-rs"
            source.mkdir(parents=True)
            (source / "Cargo.lock").write_text("# fixture\n", encoding="utf-8")
            (source / "tui.txt").write_text("client\n", encoding="utf-8")
            (source / "server.txt").write_text("server\n", encoding="utf-8")
            (source / "state.txt").write_text("state\n", encoding="utf-8")
            archive = root / "source.tar.gz"
            with tarfile.open(archive, "w:gz") as fixture:
                fixture.add(source.parent, arcname=composer.SOURCE_NAME)

            native = root / "native"
            native.mkdir()
            for name, file, before, after in (
                ("codex-tui.patch", "tui.txt", "client", "patched client"),
                ("managed-https-read.patch", "server.txt", "server", "patched server"),
                ("sqlite-migration-line-endings.patch", "state.txt", "state", "patched state"),
            ):
                path = f"codex-rs/{file}"
                (native / name).write_text(
                    f"diff --git a/{path} b/{path}\n--- a/{path}\n+++ b/{path}\n@@ -1 +1 @@\n-{before}\n+{after}\n",
                    encoding="utf-8",
                )

            with patch.object(composer, "NATIVE", native), patch.object(composer, "verified_download", return_value=archive):
                result = composer.prepare_source(root / "build") / "codex-rs"

            self.assertEqual((result / "tui.txt").read_text(encoding="utf-8"), "patched client\n")
            self.assertEqual((result / "server.txt").read_text(encoding="utf-8"), "patched server\n")
            self.assertEqual((result / "state.txt").read_text(encoding="utf-8"), "patched state\n")

    def test_builds_mac_arm64_composer_using_verified_darwin_assets(self):
        with TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            source = root / "source"
            assets = root / "work" / "rusty-v8"
            trusted = source / "third_party" / "v8" / "rusty_v8_152_2_0_release_manifests.sha256"
            manifest = assets / "rusty_v8_ptrcomp_sandbox_release_aarch64-apple-darwin.sha256"
            archive = assets / "librusty_v8_ptrcomp_sandbox_release_aarch64-apple-darwin.a.gz"
            binding = assets / "src_binding_ptrcomp_sandbox_release_aarch64-apple-darwin.rs"
            trusted.parent.mkdir(parents=True)
            assets.mkdir(parents=True)
            archive.write_bytes(b"Darwin archive fixture")
            binding.write_bytes(b"Darwin binding fixture")
            manifest.write_text(checksum_entry(archive) + checksum_entry(binding), encoding="ascii")
            trusted.write_text(checksum_entry(manifest), encoding="ascii")
            (source / "LICENSE").write_bytes(b"upstream license")
            (source / "NOTICE").write_bytes(b"upstream notice")
            output = root / "out"

            def cargo(command, *, cwd, env, check):
                self.assertEqual(command[-2:], ["--target", "aarch64-apple-darwin"])
                self.assertEqual(cwd, source / "codex-rs")
                self.assertTrue(check)
                self.assertEqual(Path(env["RUSTY_V8_ARCHIVE"]), archive)
                self.assertEqual(Path(env["RUSTY_V8_SRC_BINDING_PATH"]), binding)
                binary = Path(env["CARGO_TARGET_DIR"]) / "aarch64-apple-darwin" / "release" / "codex"
                binary.parent.mkdir(parents=True)
                binary.write_bytes(b"arm64 executable fixture")

            with (
                patch.object(sys, "argv", ["build-composer.py", "--work-dir", str(root / "work"), "--output-dir", str(output)]),
                patch.object(sys, "platform", "darwin"),
                patch.object(composer.platform, "machine", return_value="arm64"),
                patch.object(composer, "prepare_source", return_value=source),
                patch.object(composer.subprocess, "run", side_effect=cargo),
                patch.dict(os.environ, {}, clear=True),
            ):
                composer.main()

            self.assertEqual((output / "mac-arm64" / "codex").read_bytes(), b"arm64 executable fixture")
            self.assertEqual((output / "LICENSE").read_bytes(), b"upstream license")
            self.assertEqual((output / "NOTICE").read_bytes(), b"upstream notice")


def checksum_entry(path):
    return f"{hashlib.sha256(path.read_bytes()).hexdigest()}  {path.name}\n"

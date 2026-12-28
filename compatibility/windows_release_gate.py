"""Install one Windows release ZIP and run native /review on IDEA 262 and 263."""

import argparse
import base64
import datetime
import hashlib
import http.server
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import traceback
import zipfile

from review_fixture import LocalModel, Review, create_project, snapshot
from verify_windows_distribution import verify


HERE = Path(__file__).resolve().parent


def digest_file(path):
    with path.open("rb") as entry:
        return hashlib.file_digest(entry, "sha256").hexdigest()


def artifact_files(path):
    with zipfile.ZipFile(path) as archive:
        return {name: hashlib.sha256(archive.read(name)).hexdigest() for name in archive.namelist() if not name.endswith("/")}


def configure_account(home, project, url):
    claims = {"email": "fixture@example.test", "exp": int(time.time()) + 3600,
              "https://api.openai.com/auth": {"chatgpt_account_id": "fixture", "chatgpt_plan_type": "plus", "chatgpt_user_id": "fixture"}}
    encoded = base64.urlsafe_b64encode(json.dumps(claims).encode()).decode().rstrip("=")
    auth = {"auth_mode": "chatgpt", "last_refresh": datetime.datetime.now(datetime.timezone.utc).isoformat(),
            "tokens": {"id_token": "eyJhbGciOiJub25lIn0." + encoded + ".fixture", "access_token": "local-offline-fixture",
                       "refresh_token": "local-offline-fixture", "account_id": "fixture"}}
    (home / "auth.json").write_text(json.dumps(auth), encoding="utf-8")
    (home / "config.toml").write_text(f"""
cli_auth_credentials_store = "file"
chatgpt_base_url = "{url}/backend-api/"
model = "gpt-6.2-sol"
model_provider = "mock_provider"
check_for_update_on_startup = false
[analytics]
enabled = false
[tui]
screen_reader_detection_done = true
[windows]
sandbox = "unelevated"
[projects.{json.dumps(str(project / "second repo"))}]
trust_level = "trusted"
[projects.{json.dumps((project / "second repo").as_posix())}]
trust_level = "trusted"
[features]
code_mode = false
unified_exec = true
tui_workspace = false
[model_providers.mock_provider]
name = "Local offline probe"
base_url = "{url}/v1"
wire_api = "responses"
requires_openai_auth = false
request_max_retries = 0
stream_max_retries = 0
""", encoding="utf-8")


def prepare(root, ide, jdk, cli, candidate, version, url):
    project = root / "review-project"
    plugins = root / "plugins"
    classes = root / "classes"
    home = root / "home/.codex"
    for path in (plugins / "runner/lib", classes / "META-INF", root / "config/options", root / "tmp", home):
        path.mkdir(parents=True, exist_ok=True)
    create_project(project)
    configure_account(home, project, url)
    (classes / "META-INF/plugin.xml").write_text("""<idea-plugin>
      <id>dev.codexreview.plugins-smoke</id><name>AI Code Plugins Test Runner</name><version>1</version><vendor>AI Code test</vendor>
      <depends>com.intellij.modules.platform</depends><depends>org.jetbrains.plugins.terminal</depends>
      <extensions defaultExtensionNs="com.intellij"><postStartupActivity implementation="smokeplugins.WindowsReleaseSmoke"/></extensions>
      </idea-plugin>""", encoding="utf-8")
    (root / "config/options/other.xml").write_text(
        '<application><component name="GeneralSettings"><option name="showTipsOnStartup" value="false"/><option name="confirmExit" value="false"/></component></application>',
        encoding="utf-8")
    properties = root / "fixture.properties"
    properties.write_text("\n".join(f"idea.{field}.path={(root / field).as_posix()}" for field in ("config", "system", "plugins", "log")) + "\n",
                          encoding="utf-8")
    cp = ";".join(str(ide / directory / "*") for directory in ("lib", "lib/modules", "plugins/terminal/lib", "plugins/terminal/lib/modules"))
    subprocess.run([jdk / "javac.exe", "-proc:none", "-cp", cp, "-d", classes, HERE / "WindowsReleaseSmoke.java"], check=True)
    subprocess.run([jdk / "jar.exe", "--create", "--file", plugins / "runner/lib/smoke.jar", "-C", classes, "."], check=True)
    base_vmoptions = (ide / "bin/idea64.exe.vmoptions").read_text(encoding="utf-8") + f"""
-Didea.trust.all.projects=true
-Didea.suppress.statistics.report=true
-Didea.check.updates=false
-Dconsent.confirmation.enabled=false
-Djb.consents.confirmation.enabled=false
-Dide.show.tips.on.startup.default.value=false
-Didea.initially.ask.config=never
-Dide.experimental.ui.onboarding=false
-Duniversal.file.chooser.is.enabled=false
-Xmx1200m
-Duser.home={home.parent.as_posix()}
-Djava.io.tmpdir={(root / "tmp").as_posix()}
-Djava.net.useSystemProxies=false
-Dhttp.proxyHost=127.0.0.1
-Dhttp.proxyPort=9
-Dhttps.proxyHost=127.0.0.1
-Dhttps.proxyPort=9
-Dhttp.nonProxyHosts=localhost|127.0.0.1
-Didea.plugin.hosts={url}/updatePlugins.xml
-Dsmoke.zip={candidate.as_posix()}
-Dsmoke.cli={cli.as_posix()}
-Dsmoke.version={version}
-Duser.language=en
-Duser.country=US
"""
    env = {key: value for key, value in os.environ.items()
           if not key.upper().startswith(("CODEX_", "AICODE_", "OPENAI_"))
           and key.upper() not in ("GH_TOKEN", "GITHUB_TOKEN", "GITLAB_TOKEN")}
    env.update(IDEA_PROPERTIES=str(properties), IDEA_VM_OPTIONS=str(root / "fixture.vmoptions"),
               CODEX_HOME=str(home), CODEX_SQLITE_HOME=str(home),
               NO_PROXY="localhost,127.0.0.1", TERM="xterm-256color", CODEX_TUI_DISABLE_KEYBOARD_ENHANCEMENT="1",
               CODEX_REFRESH_TOKEN_URL_OVERRIDE=url + "/blocked-refresh", HTTP_PROXY="http://127.0.0.1:9",
               HTTPS_PROXY="http://127.0.0.1:9", ALL_PROXY="http://127.0.0.1:9")
    env["PATH"] = str(cli.parent) + os.pathsep + env["PATH"]

    return env, base_vmoptions


def launch(ide, root, env, options, stage, server):
    (root / "fixture.vmoptions").write_text(options + f"-Dsmoke.stage={stage}\n", encoding="utf-8")
    project = root / "review-project"
    with (root / f"{stage}.log").open("wb") as stream:
        app = subprocess.Popen([ide / "bin/idea64.exe", project], env=env, cwd=project,
                               stdout=stream, stderr=subprocess.STDOUT)
        result = root / f"{stage}.result"
        deadline = time.monotonic() + (150 if stage == "install" else 240)
        try:
            while not result.exists():
                if server.failure:
                    raise RuntimeError(server.failure)
                if app.poll() is not None:
                    raise RuntimeError(f"IDE exited during {stage} ({app.returncode})")
                if time.monotonic() >= deadline:
                    raise TimeoutError(f"{stage} timed out. See progress.txt and terminal.txt")
                time.sleep(.4)
            content = result.read_text(encoding="utf-8")
            assert content == "PASS\n", content
            assert app.wait(timeout=30) == 0, f"IDE exit code {app.returncode}"
        finally:
            if app.poll() is None:
                app.terminate()
                app.wait(timeout=15)


def run(ide, build, jdk, cli, candidate, version, expected, check_fast, check_prompt):
    work = HERE.parent / "build" / "release-check"
    work.mkdir(parents=True, exist_ok=True)
    root = Path(tempfile.mkdtemp(prefix=build + "-", dir=work))

    def report(line):
        print(f"[{build}] {line}", flush=True)

    report(f"Diagnostics: {root}")
    try:
        with http.server.ThreadingHTTPServer(("127.0.0.1", 0), LocalModel) as server:
            url = f"http://127.0.0.1:{server.server_port}"
            env, options = prepare(root, ide, jdk, cli, candidate, version, url)
            if check_fast:
                # Bind F8 only in this isolated CLI profile.
                with (root / "home/.codex/config.toml").open("a", encoding="utf-8") as config:
                    config.write('\n[tui.keymap.global]\ntoggle_fast_mode = "f8"\n')
                options += "-Dsmoke.checkFast=true\n"
            if check_prompt:
                options += "-Dsmoke.checkPrompt=true\n"
            project = root / "review-project"
            initial = snapshot(project)
            server.review = Review(project, report)
            server.failure = None
            threading.Thread(target=server.serve_forever, daemon=True).start()
            try:
                launch(ide, root, env, options, "install", server)
                report("PASS Install Plugin from Disk in clean profile")
                launch(ide, root, env, options, "review", server)
                assert server.review.complete and not server.failure, server.failure or "Incomplete review"
                assert initial == snapshot(project), "Git refs, index or working tree changed"
                report("PASS native /review and follow-up on same thread, Git state unchanged")
                if check_fast:
                    report("PASS CLI Fast toggle on and off in the IDEA footer")
                if check_prompt:
                    report("PASS suggestion survives mode changes and Backspace, hides during typing and stages on Tab")
            finally:
                server.shutdown()
        plugins = root / "plugins"
        installed = {p.relative_to(plugins).as_posix(): digest_file(p)
                     for p in (plugins / "codex-cli-review").rglob("*") if p.is_file()}
        assert installed == expected, f"Installed files differ: {installed.items() ^ expected.items()}"
        report(f"PASS all {len(expected)} installed files match the ZIP")
        return True
    except Exception:
        report(f"FAIL {root}\n{traceback.format_exc()}")
        return False


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("zip", type=Path)
    parser.add_argument("--sha256", required=True, help="Expected SHA-256 from the release record")
    parser.add_argument("--idea", type=Path, nargs=2, required=True, metavar=("IDEA_262", "IDEA_263"))
    parser.add_argument("--cli", type=Path, default=shutil.which("codex.exe"))
    parser.add_argument("--jdk", type=Path, default=os.environ.get("JAVA_HOME"))
    parser.add_argument("--marketplace", action="store_true", help="Expect the Marketplace distribution")
    parser.add_argument("--check-fast", action="store_true", help="Toggle Fast twice in the CLI and check the IDEA footer")
    parser.add_argument("--check-prompt", action="store_true", help="Check the next prompt across mode changes and editing")
    args = parser.parse_args()
    if not __debug__:
        parser.error("Run without -O or PYTHONOPTIMIZE to enable release assertions")
    candidate = args.zip.resolve(strict=True)
    digest = digest_file(candidate)
    assert digest == args.sha256.lower(), f"SHA-256 mismatch: got {digest}"
    print(f"PASS SHA-256 {digest}", flush=True)
    version = verify(candidate, marketplace=args.marketplace)
    expected = artifact_files(candidate)
    assert all(name.startswith("codex-cli-review/") for name in expected), "Unexpected plugin directory"
    if not args.jdk or not args.cli:
        parser.error("Set JAVA_HOME to JDK 25 and put codex.exe on PATH or pass --jdk and --cli")
    jdk = args.jdk.resolve() / "bin"
    javac = subprocess.check_output([jdk / "javac.exe", "-version"], text=True).strip()
    assert javac == "javac 25" or javac.startswith("javac 25."), javac
    cli = args.cli.resolve(strict=True)
    print(javac, subprocess.check_output([cli, "--version"], text=True).strip(), flush=True)
    builds = []
    for ide, series in zip(args.idea, ("262", "263")):
        build = (ide / "build.txt").read_text(encoding="utf-8").strip()
        assert build.partition("-")[2].startswith(series + "."), f"Expected IDEA {series}, found {build}"
        builds.append((ide.resolve(), build))
    # Keep git init, commits and update-ref confined to the synthetic repositories,
    # including when the caller launched this script from a Git hook.
    for key in list(os.environ):
        if key.upper().startswith("GIT_"):
            del os.environ[key]
    os.environ.update(GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1")
    # The modal installer needs a foreground owner. Do not compete for desktop focus.
    passed = [run(ide, build, jdk, cli, candidate, version, expected, args.check_fast, args.check_prompt)
              for ide, build in builds]
    assert all(passed), "Windows release check failed. See the diagnostics above"
    assert digest_file(candidate) == digest, "ZIP changed during verification"
    print(f"PASS Windows {version} on IDEA 262 and 263", flush=True)


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        sys.exit(f"FAIL {error or repr(error)}")

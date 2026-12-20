// Modified for AI Code from Codex CLI Companion by lawlielt.

package com.openai.codex.jetbrains.bridge

import com.intellij.openapi.util.SystemInfo
import com.intellij.util.system.CpuArch
import com.intellij.util.system.OS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.TimeUnit

class BridgeLaunchCommandTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val spec = BridgeLaunchSpec(
        relayEndpoint = "ws://127.0.0.1:4100",
        appServerEndpoint = "ws://127.0.0.1:4200",
        relayTokenFile = Path.of("/private/state", "remote.token"),
        appServerTokenFile = Path.of("/private/state", "app.token"),
        relayFailureMarker = Path.of("/private/state", "relay-failed"),
        stateDirectory = Path.of("/private/state"),
    )

    @Test
    fun `bundled client selection matches the IDE operating system and architecture`() {
        val plugin = temporaryFolder.root.toPath()
        val jar = Files.createFile(Files.createDirectory(plugin.resolve("lib")).resolve("ai-code.jar"))
        val mac = plugin.resolve("native/mac-arm64/codex")
        val linux = plugin.resolve("native/linux-x86_64/codex")
        val windows = plugin.resolve("native/windows-x86_64/codex.exe")
        for (client in listOf(mac, linux, windows)) {
            Files.createDirectories(client.parent)
            Files.createFile(client)
        }

        assertEquals(mac, BundledCodexLaunch.bundledComposerPath(jar, OS.macOS, CpuArch.ARM64))
        assertEquals(linux, BundledCodexLaunch.bundledComposerPath(jar, OS.Linux, CpuArch.X86_64))
        assertEquals(windows, BundledCodexLaunch.bundledComposerPath(jar, OS.Windows, CpuArch.X86_64))
        assertNull(BundledCodexLaunch.bundledComposerPath(jar, OS.macOS, CpuArch.X86_64))
        assertNull(BundledCodexLaunch.bundledComposerPath(jar, OS.Linux, CpuArch.ARM64))
        assertNull(BundledCodexLaunch.bundledComposerPath(jar, OS.Windows, CpuArch.ARM64))
        Files.delete(mac)
        assertNull(BundledCodexLaunch.bundledComposerPath(jar, OS.macOS, CpuArch.ARM64))
    }

    @Test
    fun `posix launcher installs an isolated script and submits one terminal command`() {
        val state = Files.createTempDirectory("bridge-launch-test-")
        try {
            val localSpec = spec.copy(stateDirectory = state)
            val launch = BridgeLaunchCommand.install(localSpec, windows = false)
            val script = Files.readString(launch.scriptFile)

            assertFalse(launch.terminalCommand.contains('\n'))
            assertFalse(launch.terminalCommand.contains("set -u"))
            assertEquals("/bin/sh '${launch.scriptFile}'", launch.terminalCommand)
            assertTrue(script.startsWith("#!/bin/sh\nset -u\n"))
            assertTrue(script.contains("codex app-server --help"))
            assertTrue(script.contains("generate-json-schema --experimental"))
            assertTrue(script.contains("\"dynamicTools\"") && script.contains("item/tool/call"))
            assertTrue(script.contains("--remote-auth-token-env CODEX_JETBRAINS_RELAY_TOKEN"))
            assertTrue(script.contains("app-server -c sandbox_mode=read-only -c approval_policy=never"))
            assertTrue(
                "The managed app server must expose interactive questions in Default mode",
                script.lineSequence().any {
                    it.startsWith("codex app-server ") && it.contains("-c features.default_mode_request_user_input=true")
                },
            )
            assertFalse(script.contains("--sandbox read-only"))
            assertTrue(script.contains("trap cleanup EXIT INT TERM HUP"))
            assertTrue(script.contains("kill \"${'$'}server_pid\"") && script.contains("wait \"${'$'}server_pid\""))
            assertFalse(script.contains("exec codex"))
            assertTrue(script.contains("if [ -f '${spec.relayFailureMarker}' ]; then unavailable; fi"))
            assertTrue(script.contains("curl --noproxy 127.0.0.1"))
            assertTrue(script.contains("while [ \"${'$'}attempt\" -lt 100 ]"))
            assertTrue(script.contains("|| \\\n"))
            assertFalse(script.contains("|| \\\\\n"))
            assertFalse(script.contains("$(seq"))
            assertFalse(script.contains("remote-token-value"))
            if (!SystemInfo.isWindows) assertTrue(Files.isExecutable(launch.scriptFile))
        } finally {
            state.toFile().deleteRecursively()
        }
    }

    @Test
    fun `powershell launcher installs a script and submits one terminal command`() {
        val root = Files.createTempDirectory("bridge-launch-test-")
        val state = Files.createDirectory(root.resolve("state with spaces"))
        try {
            val localSpec = spec.copy(stateDirectory = state)
            val launch = BridgeLaunchCommand.install(localSpec, windows = true)
            val script = Files.readString(launch.scriptFile)

            assertFalse(launch.terminalCommand.contains('\n'))
            assertFalse(launch.terminalCommand.contains("${'$'}ErrorActionPreference"))
            assertTrue(launch.terminalCommand.startsWith("powershell.exe -NoLogo -NoProfile"))
            assertTrue(launch.terminalCommand.endsWith("-File \"${launch.scriptFile}\""))
            assertTrue(script.contains("Get-Command codex -CommandType Application -All"))
            assertTrue(script.contains("Start-Process -FilePath ${'$'}serverExecutable -ArgumentList ${'$'}serverArgs"))
            assertTrue(
                "The managed app server must expose interactive questions in Default mode",
                script.lineSequence().any {
                    it.startsWith("  ${'$'}serverArgs = @('app-server',") &&
                        it.contains("'-c', 'features.default_mode_request_user_input=true'")
                },
            )
            assertTrue(script.contains("${'$'}serverExecutable = ${'$'}env:ComSpec"))
            assertTrue(script.contains("-WindowStyle Hidden"))
            assertTrue(script.contains("generate-json-schema --experimental"))
            assertTrue(script.contains("Get-ChildItem -LiteralPath ${'$'}schemaDir -File -Recurse"))
            assertTrue(script.contains("Select-String -LiteralPath ${'$'}schemaFiles.FullName"))
            assertFalse(script.contains("Select-String -Path (Join-Path ${'$'}schemaDir '*')"))
            assertTrue(script.contains("try {") && script.contains("} finally {"))
            assertTrue(script.contains("taskkill.exe /PID ${'$'}server.Id /T /F"))
            assertTrue(script.contains("Stop-Process -InputObject ${'$'}server -Force"))
            assertTrue(script.contains("Remove-Item Env:CODEX_JETBRAINS_RELAY_TOKEN"))
            assertTrue(script.contains("Test-Path -LiteralPath '${spec.relayFailureMarker}'"))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `native update probe shares managed startup checks and authenticates without a terminal client`() {
        val script = BridgeLaunchCommand.powerShell(spec, startupProbe = true)

        assertTrue(script.contains("generate-json-schema --experimental"))
        assertTrue(script.contains("'-c', 'features.default_mode_request_user_input=true'"))
        assertTrue(script.contains("'capability-token', '--ws-token-file'"))
        assertTrue(script.contains("http://127.0.0.1:4200/readyz"))
        assertTrue(script.contains("SetRequestHeader('Authorization'"))
        assertTrue(script.contains("ConnectAsync([Uri]'ws://127.0.0.1:4200'"))
        assertFalse(script.contains("--remote 'ws://127.0.0.1:4100'"))
    }

    @Test
    fun `only Windows System Codex launches the status line as a stdio server`() {
        val state = temporaryFolder.newFolder("O'Brien Codex tab").toPath()
        val system = spec.copy(stateDirectory = state, useSystemAppServer = true)
        val launcher = BridgeLaunchCommand.install(system, windows = true)
        val script = Files.readString(launcher.scriptFile)
        assertTrue(script.contains("mcp_servers.aicode_status_line.command"))
        assertTrue(script.contains("mcp_servers.aicode_status_line.env_vars"))
        assertTrue(script.contains("O''Brien Codex tab"))
        assertTrue(Files.isRegularFile(state.resolve("statusline.ps1")))
        assertFalse(BridgeLaunchCommand.powerShell(spec).contains("aicode_status_line"))
        assertFalse(BridgeLaunchCommand.posix(system).contains("aicode_status_line"))
    }

    @Test
    fun `powershell launcher single quotes Windows paths and capability files`() {
        val windowsSpec = spec.copy(
            relayTokenFile = Path.of("C:\\Users\\O'Brien\\Codex State\\remote.token"),
            appServerTokenFile = Path.of("C:\\Users\\O'Brien\\Codex State\\app.token"),
            relayFailureMarker = Path.of("C:\\Users\\O'Brien\\Codex State\\relay-failed"),
            stateDirectory = Path.of("C:\\Users\\O'Brien\\Codex State"),
        )

        val script = BridgeLaunchCommand.powerShell(windowsSpec)

        assertTrue(script.contains("'C:\\Users\\O''Brien\\Codex State\\remote.token'"))
        assertTrue(script.contains("'C:\\Users\\O''Brien\\Codex State\\app.token'"))
        assertTrue(script.contains("Test-Path -LiteralPath 'C:\\Users\\O''Brien\\Codex State\\relay-failed'"))
        assertFalse(script.contains("remote-token-value"))
    }

    @Test
    fun `launch passes the exact restart ID and keeps the current directory`() {
        val thread = "3130ae97-412e-45bd-a149-23e48efcd6d1"
        val restart = spec.copy(useSystemAppServer = true, resumeThreadId = thread)
        val posix = BridgeLaunchCommand.posix(restart)
        val powershell = BridgeLaunchCommand.powerShell(restart)
        assertTrue(posix.contains("--cd \"${'$'}PWD\" --remote"))
        assertTrue(powershell.contains("--cd (Get-Location).Path --remote"))
        for (script in listOf(posix, powershell)) {
            assertTrue(script.contains(" resume '$thread'"))
            assertTrue(script.contains("tui.resume_cwd="))
            assertTrue(script.contains("current"))
        }
    }

    @Test
    fun `bundled binary serves managed HTTPS and runs the foreground client`() {
        val client = Path.of("/private", "native client", "codex")
        val composerSpec = spec.copy(composerExecutable = client)
        val posix = BridgeLaunchCommand.posix(composerSpec)
        val powershell = BridgeLaunchCommand.powerShell(composerSpec)

        assertTrue(posix.contains("AI_CODE_MANAGED_HTTPS=1 '$client' app-server -c sandbox_mode=read-only"))
        assertTrue(posix.contains("'$client' app-server generate-json-schema"))
        assertTrue(posix.lineSequence().any {
            it.contains("AI_CODE_EDITOR_SELECTION_FILE='${spec.stateDirectory.resolve("editor-selection.json")}'") && it.contains("'$client' -c")
        })
        assertTrue(powershell.contains("${'$'}serverExecutable = ${'$'}CodexPath"))
        assertTrue(powershell.contains("${'$'}serverPath = '$client'"))
        assertTrue(powershell.contains("${'$'}env:AI_CODE_MANAGED_HTTPS = '1'"))
        assertTrue(powershell.contains("& ${'$'}serverPath app-server generate-json-schema"))
        assertTrue(powershell.contains("${'$'}env:AI_CODE_EDITOR_SELECTION_FILE = '${spec.stateDirectory.resolve("editor-selection.json")}'"))
        assertTrue(powershell.contains("& '$client' -c"))
    }

    @Test
    fun `only the bundled foreground client receives the native draft handoff`() {
        val restart = spec.copy(
            composerExecutable = Path.of("/private/codex"),
            resumeThreadId = "saved-thread",
            restoreBundledDraftId = "snapshot-id",
        )
        val posix = BridgeLaunchCommand.posix(restart)
        val powershell = BridgeLaunchCommand.powerShell(restart)
        val client = posix.lineSequence().single { it.contains("--remote-auth-token-env CODEX_JETBRAINS_RELAY_TOKEN") }
        assertTrue(client.contains("AI_CODE_DRAFT_STATE=") && client.contains("AI_CODE_DRAFT_RESTORE_ID='snapshot-id'"))
        assertTrue(client.contains("resume 'saved-thread'"))
        val foreground = powershell.substringAfter("${'$'}env:CODEX_JETBRAINS_RELAY_TOKEN = Get-Content")
        assertTrue(foreground.contains("${'$'}env:AI_CODE_DRAFT_RESTORE_ID = 'snapshot-id'"))
        assertTrue(foreground.contains("resume 'saved-thread'"))
        assertFalse(powershell.substringBefore(foreground).contains("'snapshot-id'"))
        val system = restart.copy(composerExecutable = null, useSystemAppServer = true, restoreBundledDraftId = null)
        assertFalse(BridgeLaunchCommand.posix(system).contains("snapshot-id"))
        assertFalse(BridgeLaunchCommand.powerShell(system).contains("snapshot-id"))
    }

    @Test
    fun `Windows launcher uses the first Codex on PATH and stops the server through its cmd wrapper`() {
        assumeTrue(SystemInfo.isWindows)
        val root = Files.createTempDirectory("bridge-lifecycle-test-")
        val state = Files.createDirectory(root.resolve("bridge state"))
        val profileHome = Files.createDirectory(root.resolve("O'Brien's second profile"))
        val laterOnPath = Files.createDirectory(root.resolve("later on PATH"))
        Files.createFile(laterOnPath.resolve("codex.exe"))
        val localSpec = spec.copy(
            stateDirectory = state,
            relayTokenFile = Files.writeString(state.resolve("remote.token"), "test-token"),
            appServerTokenFile = Files.writeString(state.resolve("app.token"), "test-token"),
            relayFailureMarker = state.resolve("relay-failed"),
            codexHome = profileHome,
        )
        val schema = Files.writeString(root.resolve("schema.json"), """{"dynamicTools":{},"experimentalApi":true,"method":"item/tool/call","approvalPolicy":{},"approvalsReviewer":{},"sandboxPolicy":{},"collaborationMode":{},"auto_review":true}""")
        val serverPid = root.resolve("server.pid")
        val serverProfile = root.resolve("server-profile.txt")
        val serverScript = Files.writeString(root.resolve("fake-server.ps1"), """
            if (${'$'}env:CODEX_API_KEY -or ${'$'}env:CODEX_ACCESS_TOKEN -or ${'$'}env:OPENAI_API_KEY) { exit 64 }
            Set-Content -LiteralPath ${'$'}env:BRIDGE_TEST_PROFILE -Value @(${'$'}env:CODEX_HOME, ${'$'}env:CODEX_SQLITE_HOME)
            Set-Content -LiteralPath ${'$'}env:BRIDGE_TEST_PID -Value ${'$'}PID
            while (${ '$' }true) { Start-Sleep -Seconds 1 }
        """.trimIndent())
        Files.writeString(root.resolve("codex.cmd"), """
            @echo off
            if "%1"=="--help" (
              echo --remote-auth-token-env
              exit /b 0
            )
            if "%2"=="--help" (
              echo --listen --ws-auth --ws-token-file
              exit /b 0
            )
            if "%2"=="generate-json-schema" (
              mkdir "%BRIDGE_TEST_STATE%\protocol-schema\v2"
              copy /Y "%BRIDGE_TEST_SCHEMA%" "%BRIDGE_TEST_STATE%\protocol-schema\v2\TurnStartParams.json" >nul
              exit /b 0
            )
            powershell.exe -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%BRIDGE_TEST_SERVER%"
        """.trimIndent().replace("\n", "\r\n"))
        val launch = BridgeLaunchCommand.install(localSpec, windows = true)
        val output = root.resolve("launcher.log")
        val launcher = ProcessBuilder("powershell.exe", "-NoLogo", "-NoProfile", "-WindowStyle", "Hidden", "-ExecutionPolicy", "Bypass", "-File", launch.scriptFile.toString())
            .redirectErrorStream(true)
            .redirectOutput(output.toFile())
            .apply {
                val system32 = Path.of(environment().getValue("SystemRoot"), "System32")
                environment()["Path"] = listOf(root, laterOnPath, system32, system32.resolve("WindowsPowerShell/v1.0")).joinToString(";")
                environment()["BRIDGE_TEST_STATE"] = state.toString()
                environment()["BRIDGE_TEST_SCHEMA"] = schema.toString()
                environment()["BRIDGE_TEST_PID"] = serverPid.toString()
                environment()["BRIDGE_TEST_SERVER"] = serverScript.toString()
                environment()["BRIDGE_TEST_PROFILE"] = serverProfile.toString()
                environment()["CODEX_HOME"] = root.toString()
                environment()["CODEX_SQLITE_HOME"] = root.toString()
                environment()["CODEX_API_KEY"] = "test-key"
                environment()["CODEX_ACCESS_TOKEN"] = "test-token"
                environment()["OPENAI_API_KEY"] = "test-key"
            }.start()
        var children = emptyList<ProcessHandle>()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (launcher.isAlive && !Files.exists(serverPid) && System.nanoTime() < deadline) Thread.sleep(50)
            assertTrue("Fake app server did not start. ${Files.readString(output)}", Files.exists(serverPid))
            val pid = Files.readString(serverPid).trim().toLong()
            children = launcher.descendants().use { it.toList() }
            val server = children.single { it.pid() == pid }
            assertTrue(server.isAlive)
            assertEquals(listOf(profileHome.toString(), profileHome.toString()), Files.readAllLines(serverProfile))

            launcher.destroyForcibly()
            assertTrue(launcher.waitFor(5, TimeUnit.SECONDS))
            server.onExit().get(5, TimeUnit.SECONDS)
            assertFalse(server.isAlive)
        } finally {
            launcher.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            children.asReversed().filter(ProcessHandle::isAlive).forEach { child ->
                child.destroyForcibly()
                runCatching { child.onExit().get(3, TimeUnit.SECONDS) }
            }
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `posix launcher executes through one child shell without multiline terminal parsing`() {
        assumeFalse(SystemInfo.isWindows)
        val root = Files.createTempDirectory("bridge-launch-execution-")
        try {
            val state = Files.createDirectory(root.resolve("state with ' quote"))
            val fakeBin = Files.createDirectory(root.resolve("bin"))
            val profileHome = Files.createDirectory(root.resolve("O'Brien's second profile"))
            val remoteMarker = root.resolve("remote-ran")
            val serverMarker = root.resolve("server-ran")
            val relayToken = state.resolve("remote.token")
            val appToken = state.resolve("app.token")
            Files.writeString(relayToken, "relay-token")
            Files.writeString(appToken, "app-token")
            writeExecutable(
                fakeBin.resolve("codex"),
                """#!/bin/sh
if [ "${'$'}1" = "app-server" ] && [ "${'$'}2" = "--help" ]; then
  printf '%s\n' '--listen --ws-auth --ws-token-file'
  exit 0
fi
if [ "${'$'}1" = "app-server" ] && [ "${'$'}2" = "generate-json-schema" ]; then
  mkdir -p "${'$'}5/v2"
  printf '%s\n' '"dynamicTools" "experimentalApi" item/tool/call "approvalPolicy" "approvalsReviewer" "sandboxPolicy" "collaborationMode" "auto_review"' >"${'$'}5/v2/TurnStartParams.json"
  exit 0
fi
if [ "${'$'}1" = "--help" ]; then
  printf '%s\n' '--remote-auth-token-env'
  exit 0
fi
if [ "${'$'}1" = "app-server" ]; then
  touch "${'$'}SERVER_MARKER"
  trap 'exit 0' INT TERM
  while :; do sleep 1; done
fi
if [ "${'$'}1" = "--remote" ]; then
  [ -z "${'$'}{CODEX_API_KEY:-}${'$'}{CODEX_ACCESS_TOKEN:-}${'$'}{OPENAI_API_KEY:-}" ] || exit 64
  printf '%s\n' "${'$'}CODEX_HOME" "${'$'}CODEX_SQLITE_HOME" >"${'$'}REMOTE_MARKER"
  exit 0
fi
exit 64
""",
            )
            writeExecutable(fakeBin.resolve("curl"), """
                #!/bin/sh
                [ "${'$'}1" = "--noproxy" ] && [ "${'$'}2" = "127.0.0.1" ] && [ -f "${'$'}SERVER_MARKER" ]
            """.trimIndent())
            val launch = BridgeLaunchCommand.install(
                spec.copy(
                    relayTokenFile = relayToken,
                    appServerTokenFile = appToken,
                    relayFailureMarker = state.resolve("relay-failed"),
                    stateDirectory = state,
                    codexHome = profileHome,
                ),
                windows = false,
            )

            val process = ProcessBuilder("/bin/sh", "-c", launch.terminalCommand)
                .directory(root.toFile())
                .redirectErrorStream(true)
                .apply {
                    environment()["PATH"] = "${fakeBin}:${environment()["PATH"]}"
                    environment()["REMOTE_MARKER"] = remoteMarker.toString()
                    environment()["SERVER_MARKER"] = serverMarker.toString()
                    environment()["CODEX_HOME"] = root.toString()
                    environment()["CODEX_SQLITE_HOME"] = root.toString()
                    environment()["CODEX_API_KEY"] = "test-key"
                    environment()["CODEX_ACCESS_TOKEN"] = "test-token"
                    environment()["OPENAI_API_KEY"] = "test-key"
                }
                .start()
            val output = process.inputStream.bufferedReader().readText()

            assertEquals(output, 0, process.waitFor())
            assertEquals(listOf(profileHome.toString(), profileHome.toString()), Files.readAllLines(remoteMarker))
            assertFalse(Files.exists(state))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `incompatible app server never starts unprotected Codex`() {
        assumeFalse(SystemInfo.isWindows)
        val root = Files.createTempDirectory("bridge-launch-incompatible-")
        try {
            val state = Files.createDirectory(root.resolve("state"))
            val bin = Files.createDirectory(root.resolve("bin"))
            val unsafeMarker = root.resolve("unsafe")
            writeExecutable(bin.resolve("codex"), """#!/bin/sh
if [ "${'$'}#" -eq 0 ]; then touch "${'$'}UNSAFE_MARKER"; fi
exit 0
""")
            val launch = BridgeLaunchCommand.install(
                spec.copy(
                    stateDirectory = state,
                    relayTokenFile = state.resolve("remote.token"),
                    appServerTokenFile = state.resolve("app.token"),
                    relayFailureMarker = state.resolve("relay-failed"),
                ),
                windows = false,
            )
            val process = ProcessBuilder("/bin/sh", "-c", launch.terminalCommand)
                .redirectErrorStream(true)
                .apply {
                    environment()["PATH"] = "${bin}:${environment()["PATH"]}"
                    environment()["UNSAFE_MARKER"] = unsafeMarker.toString()
                }
                .start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(output, 1, process.waitFor())
            assertTrue(output.contains("Codex mode controls are unavailable"))
            assertFalse(Files.exists(unsafeMarker))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun writeExecutable(path: Path, content: String) {
        Files.writeString(path, content)
        Files.setPosixFilePermissions(
            path,
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            ),
        )
    }
}

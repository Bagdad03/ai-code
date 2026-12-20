// Modified for AI Code from Codex CLI Companion by lawlielt.

package com.openai.codex.jetbrains.bridge

import com.intellij.openapi.util.SystemInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Opt-in, no-model smoke through the generated launcher and production relay. */
class WebSocketRelayRealCliSmokeTest {
    @Test
    fun `real remote TUI stays connected through production relay`() {
        assumeTrue(System.getenv("CODEX_REAL_TRANSPORT_SMOKE") == "1")
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/script")))

        val state = Files.createTempDirectory("codex-relay-real-smoke-")
        val ambient = System.getenv("CODEX_REAL_TRANSPORT_AMBIENT") == "1"
        val project = if (ambient) {
            System.getenv("CODEX_REAL_TRANSPORT_CWD")?.let(Path::of)?.toAbsolutePath()?.normalize()
                ?: Path.of("").toAbsolutePath().normalize()
        } else {
            Files.createDirectory(state.resolve("project"))
        }
        val codexHome = if (ambient) null else Files.createDirectory(state.resolve("codex-home"))
        val bridge = Files.createDirectory(state.resolve("bridge state"))
        val tokenPermissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        val appTokenFile = Files.createFile(bridge.resolve("app-server.token"), tokenPermissions)
        val relayTokenFile = Files.createFile(bridge.resolve("remote.token"), tokenPermissions)
        Files.writeString(appTokenFile, "app-token")
        Files.writeString(relayTokenFile, "remote-token")
        val failureMarker = bridge.resolve("relay-failed")
        val transcript = state.resolve("terminal.log")
        val appPort = freePort()
        var relay: WebSocketRelay? = null
        var tui: Process? = null
        try {
            val failures = CopyOnWriteArrayList<Throwable>()
            relay = WebSocketRelay(
                appPort,
                "remote-token",
                "app-token",
                failureMarker,
                onClosed = {},
                failureObserver = failures::add,
                workspaceRoot = project,
            ).also(WebSocketRelay::start)
            val launch = BridgeLaunchCommand.install(
                BridgeLaunchSpec(
                    relayEndpoint = relay.endpoint,
                    appServerEndpoint = "ws://127.0.0.1:$appPort",
                    relayTokenFile = relayTokenFile,
                    appServerTokenFile = appTokenFile,
                    relayFailureMarker = failureMarker,
                    stateDirectory = bridge,
                ),
            )
            // A headless test process has no terminal size for script to inherit.
            val shellCommand = "stty rows 24 cols 100 && ${launch.terminalCommand}"
            val command = if (SystemInfo.isLinux) {
                listOf("/usr/bin/script", "-q", "-e", "-c", shellCommand, "/dev/null")
            } else {
                listOf("/usr/bin/script", "-q", "/dev/null", "/bin/sh", "-c", shellCommand)
            }
            tui = ProcessBuilder(command)
                .directory(project.toFile())
                .redirectErrorStream(true)
                .redirectOutput(transcript.toFile())
                .apply {
                    codexHome?.let { environment()["CODEX_HOME"] = it.toString() }
                    environment()["TERM"] = "xterm-256color"
                }.start()

            val serverReady = awaitReady(appPort, tui)
            val startupOutput = if (ambient || serverReady) "" else Files.readString(transcript).takeLast(1200)
            assertTrue("app-server did not become ready\n$startupOutput", serverReady)
            Thread.sleep(5_000)
            assertTrue("remote TUI exited before the observation window", tui.isAlive)
            assertTrue("relay reported an unexpected transport fault: ${failures.firstOrNull()?.javaClass?.simpleName}", failures.isEmpty())
            assertFalse("relay wrote a failure marker while the TUI was connected", Files.exists(failureMarker))
            if (!ambient) {
                val terminalOutput = Files.readAllBytes(transcript).toString(Charsets.UTF_8)
                assertTrue("remote TUI did not render its login screen\n${terminalOutput.takeLast(1500)}", terminalOutput.contains("Sign in with ChatGPT"))
            }
        } finally {
            relay?.close()
            stop(tui)
            state.toFile().deleteRecursively()
        }
    }

    private fun awaitReady(port: Int, process: Process): Boolean {
        repeat(100) {
            if (!process.isAlive) return false
            val ready = runCatching {
                (URI.create("http://127.0.0.1:$port/readyz").toURL().openConnection() as HttpURLConnection).run {
                    connectTimeout = 200
                    readTimeout = 200
                    responseCode in 200..299
                }
            }.getOrDefault(false)
            if (ready) return true
            Thread.sleep(100)
        }
        return false
    }

    private fun stop(process: Process?) {
        if (process == null || !process.isAlive) return
        if (process.waitFor(2, TimeUnit.SECONDS)) return
        val descendants = process.descendants().use { it.toList() }
        process.destroy()
        if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
        descendants.filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly)
    }

    private fun freePort(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
}

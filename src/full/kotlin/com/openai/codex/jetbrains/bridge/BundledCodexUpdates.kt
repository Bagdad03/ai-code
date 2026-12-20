package com.openai.codex.jetbrains.bridge

import com.intellij.ide.plugins.cl.PluginAwareClassLoader
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.system.CpuArch
import com.intellij.util.system.OS
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Opt-in local feed for the bundled Windows x64 runtime. */
internal object BundledCodexUpdates {
    private val log = Logger.getInstance(BundledCodexUpdates::class.java)
    private val repository by lazy { createRepository() }

    val enabled: Boolean get() = repository != null
    val executable: Path? get() = repository?.activeExecutable

    fun refresh(checkCanceled: () -> Unit) {
        repository?.refresh(checkCanceled)?.let(log::info)
    }

    private fun createRepository(): NativeCodexRepository? {
        if (OS.CURRENT != OS.Windows || CpuArch.CURRENT != CpuArch.X86_64) return null
        val directory = System.getProperty("aicode.native.update.repository") ?: return null
        val publicKey = System.getProperty("aicode.native.update.publicKey") ?: return null
        val classLoader = BundledCodexUpdates::class.java.classLoader as? PluginAwareClassLoader ?: return null
        val plugin = classLoader.pluginDescriptor
        if (!Files.isRegularFile(plugin.pluginPath.resolve("native/windows-x86_64/codex.exe")) ||
            !Files.isRegularFile(plugin.pluginPath.resolve("native/windows-x86_64/codex-code-mode-host.exe"))
        ) return null
        return try {
            val path = Path.of(directory)
            require(path.isAbsolute && !path.root.toString().startsWith("\\\\")) { "Expected a local absolute path" }
            val key = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(publicKey)))
            NativeCodexRepository(path, PathManager.getSystemDir().resolve("ai-code/native-updates"), key, plugin.version) { managedCodexStartupProbe(it) }
        } catch (error: GeneralSecurityException) {
            log.warn("Invalid Ed25519 public key for the Codex native update repository", error)
            null
        } catch (error: IllegalArgumentException) {
            log.warn("Invalid Codex native update configuration", error)
            null
        }
    }

}

internal fun managedCodexStartupProbe(
    executable: Path,
    prepare: (Path) -> Unit = {},
    verifyProtocol: ((workspace: Path, profile: Path, endpoint: URI, token: String) -> Unit)? = null,
) {
    val home = Files.createTempDirectory("ai-code-native-probe-")
    try {
        val profile = Files.createDirectory(home.resolve("profile"))
        Files.writeString(profile.resolve("config.toml"), "check_for_update_on_startup = false\n[analytics]\nenabled = false\n")
        prepare(profile)
        val state = Files.createDirectory(home.resolve("bridge"))
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
        val appToken = Files.writeString(state.resolve("app-server.token"), token)
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val endpoint = "ws://127.0.0.1:$port"
        val spec = BridgeLaunchSpec(
            relayEndpoint = "",
            appServerEndpoint = endpoint,
            relayTokenFile = state.resolve("unused-relay.token"),
            appServerTokenFile = appToken,
            relayFailureMarker = state.resolve("relay-failed"),
            stateDirectory = state,
            composerExecutable = executable.takeIf { verifyProtocol == null },
            codexHome = profile,
            useSystemAppServer = verifyProtocol != null,
            systemCodexExecutable = executable.takeIf { verifyProtocol != null },
        )
        val script = BridgeLaunchCommand.install(
            spec, windows = true, startupProbe = true, protocolProbe = verifyProtocol != null,
        ).scriptFile
        val process = ProcessBuilder(
            "powershell.exe", "-NoLogo", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
            "-File", script.toString(),
        )
            .directory(home.toFile())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        try {
            process.outputStream.close()
            if (verifyProtocol != null) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
                val ready = state.resolve("probe.ready")
                while (process.isAlive && !Files.exists(ready) && System.nanoTime() < deadline) Thread.sleep(100)
                if (!process.isAlive || !Files.exists(ready)) throw IOException("Official Codex did not open its authenticated App Server")
                verifyProtocol(home, profile, URI(endpoint), token)
                Files.createFile(state.resolve("probe.done"))
            }
            if (!process.waitFor(30, TimeUnit.SECONDS)) throw IOException("Managed Codex startup probe timed out")
            if (process.exitValue() != 0) throw IOException("Managed Codex startup probe exited with code ${process.exitValue()}")
        } finally {
            if (process.isAlive) {
                // Invalidate the supervisor's token, including when a failed protocol check is interrupted.
                Files.deleteIfExists(appToken)
                process.destroyForcibly()
                process.waitFor(2, TimeUnit.SECONDS)
            }
        }
    } finally {
        runCatching { deleteOfficialCodexDirectory(home) }
    }
}

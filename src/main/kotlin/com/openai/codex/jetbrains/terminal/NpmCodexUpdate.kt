package com.openai.codex.jetbrains.terminal

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.execution.process.CapturingProcessHandler
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal class NpmCodexUpdate(
    private val npm: Path,
    private val run: (executable: Path, args: List<String>, globalPrefix: Path?) -> String,
) {
    data class Offer(
        val executable: Path,
        val prefix: Path,
        val installed: String,
        val version: String,
        val needsRepair: Boolean = false,
    )

    class IncompleteInstall(val retry: Offer, failure: IOException?) : IOException(
        failure?.message ?: "npm could not verify Codex ${retry.version}. Click Update again to retry the same version.",
        failure,
    )

    class InstallationInUse : IOException("Codex sessions are using this npm installation.")

    class InstallFileAccessError(message: String) : IOException(message)

    fun findOffer(executable: Path, retry: Offer? = null): Offer? {
        val prefix = globalPrefix() ?: return null
        val installed = installedVersion(executable, prefix)
            ?: return retry?.takeIf { it.executable == executable && it.prefix == prefix && canRepair(it) }
        val response = run(npm, listOf("view", "$PACKAGE@latest", "version", "--json", "--global", "--prefer-online"), prefix)
        val release = jsonString(Json.parseToJsonElement(response.trim())) ?: return null
        if (!newerThan(release, installed)) return null
        return Offer(executable, prefix, installed, release)
    }

    fun install(offer: Offer, stillInUse: () -> Boolean = { false }) {
        if (globalPrefix() != offer.prefix || !newerThan(offer.version, offer.installed)) {
            throw IOException("The selected Codex installation changed. Wait for the next update check and try again.")
        }
        val lockPath = offer.prefix.resolve(".ai-code-npm-update.lock")
        FileChannel.open(lockPath, CREATE, WRITE).use { channel ->
            val lock = try {
                channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            } ?: throw IOException("Another System Codex update is in progress.")
            lock.use {
                if (stillInUse()) throw InstallationInUse()
                val installed = installedVersion(offer.executable, offer.prefix)
                if (installed != offer.installed && !(installed == null && canRepair(offer))) {
                    throw IOException("The selected Codex installation changed. Wait for the next update check and try again.")
                }
                if (stillInUse()) throw InstallationInUse()
                val failure = try {
                    run(npm, listOf("install", "--global", "--no-audit", "--no-fund", "--ignore-scripts",
                        "$PACKAGE@${offer.version}"), offer.prefix)
                    null
                } catch (error: IOException) {
                    error
                }
                val verified = installedVersion(offer.executable, offer.prefix)
                if (verified == null) {
                    val retry = offer.copy(needsRepair = true)
                    if (canRepair(retry)) throw IncompleteInstall(retry, failure)
                }
                if (failure != null) throw failure
                if (verified != offer.version) {
                    throw IOException("npm finished, but the selected Codex did not report version ${offer.version}.")
                }
            }
        }
    }

    private fun globalPrefix(): Path? = try {
        Path.of(run(npm, listOf("prefix", "--global"), null).trim()).takeIf(Path::isAbsolute)?.normalize()
    } catch (_: InvalidPathException) {
        null
    }

    private fun installedVersion(executable: Path, prefix: Path): String? {
        val pkg = prefix.resolve("node_modules/$PACKAGE")
        if (!Files.isRegularFile(executable)) return null
        val shim = prefix.resolve("codex.cmd")
        // npm may either nest the platform package or hoist it into the global node_modules.
        if (executable == shim) {
            if (!Files.isRegularFile(pkg.resolve("bin/codex.js")) ||
                !readSmallFile(shim).contains("""%dp0%\node_modules\@openai\codex\bin\codex.js""", ignoreCase = true)
            ) return null
        } else if (executable !in npmCodexImages(prefix)) return null

        val version = packageVersion(prefix)?.takeIf(STABLE_VERSION::matches) ?: return null
        val probe = try {
            run(executable, listOf("--version"), null).trim()
        } catch (_: IOException) {
            return null
        }
        return version.takeIf { probe == "codex-cli $it" }
    }

    private fun canRepair(offer: Offer): Boolean =
        offer.needsRepair && packageVersion(offer.prefix) in listOf(offer.installed, offer.version)

    private fun packageVersion(prefix: Path): String? {
        val manifest = prefix.resolve("node_modules/$PACKAGE/package.json")
        if (!Files.isRegularFile(manifest)) return null
        val metadata = Json.parseToJsonElement(readSmallFile(manifest)) as? JsonObject ?: return null
        if (jsonString(metadata["name"]) != PACKAGE) return null
        return jsonString(metadata["version"])
    }

    companion object {
        private const val PACKAGE = "@openai/codex"
        private val STABLE_VERSION = Regex("""(?:0|[1-9][0-9]{0,8})(?:\.(?:0|[1-9][0-9]{0,8})){2}""")

        fun fromPath(): NpmCodexUpdate? {
            val npm = PathEnvironmentVariableUtil.findInPath("npm.cmd")?.toPath() ?: return null
            return NpmCodexUpdate(npm, ::runUpdateCommand)
        }

        private fun newerThan(candidate: String, installed: String): Boolean {
            if (!STABLE_VERSION.matches(candidate) || !STABLE_VERSION.matches(installed)) return false
            return candidate.split('.').zip(installed.split('.'))
                .map { (left, right) -> left.toInt().compareTo(right.toInt()) }
                .firstOrNull { it != 0 } == 1
        }

        private fun jsonString(value: JsonElement?): String? =
            (value as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun readSmallFile(path: Path): String =
            Files.newInputStream(path).use { it.readNBytes(64 * 1024).toString(Charsets.UTF_8) }
    }
}

internal fun npmCodexImages(prefix: Path): List<Path> {
    val platform = "@openai/codex-win32-x64/vendor/x86_64-pc-windows-msvc/bin/codex.exe"
    val modules = prefix.resolve("node_modules")
    return listOf(modules.resolve(platform), modules.resolve("@openai/codex/node_modules/$platform"))
}

internal fun npmCodexHolders(prefix: Path): List<Long> {
    fun Path.canonical() = runCatching { toRealPath() }.getOrElse { normalize() }
    val images = npmCodexImages(prefix).map { it.canonical() }.toSet()
    return ProcessHandle.allProcesses().use { processes ->
        processes.filter { process ->
            val command = process.info().command().orElse(null) ?: return@filter false
            val path = runCatching { Path.of(command) }.getOrNull() ?: return@filter false
            path.fileName?.toString()?.equals("codex.exe", ignoreCase = true) == true && path.canonical() in images
        }.map { it.pid() }.toList().sorted()
    }
}

private fun runUpdateCommand(executable: Path, args: List<String>, prefix: Path?): String {
    val batch = executable.fileName.toString().endsWith(".cmd", ignoreCase = true)
    val command = if (batch) {
        val windowsRoot = System.getenv("SystemRoot") ?: throw IOException("Windows PowerShell was not found.")
        val shell = Path.of(windowsRoot, "System32/WindowsPowerShell/v1.0/powershell.exe").toString()
        GeneralCommandLine(shell, "-NoProfile", "-NonInteractive", "-Command",
            "[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new(\$false); " +
                "\$arguments = [string[]](ConvertFrom-Json -InputObject \$env:AI_CODE_UPDATE_ARGS); " +
                "if (\$env:AI_CODE_UPDATE_PREFIX) { \$env:npm_config_prefix = \$env:AI_CODE_UPDATE_PREFIX }; " +
                "& \$env:AI_CODE_UPDATE_PROGRAM @arguments; exit \$LASTEXITCODE")
            .withEnvironment("AI_CODE_UPDATE_PROGRAM", executable.toString())
            .withEnvironment("AI_CODE_UPDATE_ARGS", JsonArray(args.map(::JsonPrimitive)).toString())
            .withEnvironment("AI_CODE_UPDATE_PREFIX", prefix?.toString().orEmpty())
    } else {
        GeneralCommandLine(listOf(executable.toString()) + args)
    }
    command.withWorkDirectory(System.getProperty("user.home")).withCharset(Charsets.UTF_8)

    val installing = args.firstOrNull() == "install"
    val output = try {
        CapturingProcessHandler(command).runProcess(if (installing) 300_000 else 25_000)
    } catch (error: ExecutionException) {
        throw IOException("Could not run ${executable.fileName}.", error)
    }
    if (output.isTimeout) throw IOException("${executable.fileName} timed out.")
    if (output.exitCode != 0) {
        val fileAccessError = Regex("""\b(?:EBUSY|EPERM|EACCES)\b""", RegexOption.IGNORE_CASE)
        if (installing && (fileAccessError.containsMatchIn(output.stderr) ||
                fileAccessError.containsMatchIn(output.stdout))
        ) {
            throw NpmCodexUpdate.InstallFileAccessError(
                "${executable.fileName} exited with code ${output.exitCode}. Exit Codex sessions using this installation " +
                    "and try again. If the issue persists, check write access to the npm installation.",
            )
        }
        throw IOException("${executable.fileName} exited with code ${output.exitCode}.")
    }
    return output.stdout
}

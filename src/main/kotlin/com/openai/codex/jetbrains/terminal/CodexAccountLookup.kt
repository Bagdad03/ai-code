package com.openai.codex.jetbrains.terminal

import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.util.ProgressIndicatorUtils.awaitWithCheckCanceled
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.EnvironmentUtil
import com.intellij.util.concurrency.AppExecutorUtil
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal fun CodexAccountProfile.codexHome(environment: Map<String, String> = EnvironmentUtil.getEnvironmentMap()): Path = when (this) {
    CodexAccountProfile.PRIMARY -> environment["CODEX_HOME"]?.takeIf(String::isNotBlank)?.let(Path::of)
        ?: Path.of(System.getProperty("user.home"), ".codex")
    CodexAccountProfile.SECONDARY -> Path.of(System.getProperty("user.home"), ".codex-ai-code-2")
}

internal enum class CodexSignInStatus(val displayText: String) {
    SIGNED_IN("Signed in"),
    SIGNED_OUT("Sign-in required"),
    UNAVAILABLE("Couldn't check sign-in"),
}

internal data class CodexAccountCheck(val status: CodexSignInStatus, val email: String? = null)

internal fun checkCodexAccount(
    projectRoot: Path,
    profile: CodexAccountProfile,
    executable: Path,
    indicator: ProgressIndicator,
): CodexAccountCheck {
    val environment = EnvironmentUtil.getEnvironmentMap()
    val home = profile.codexHome(environment).toAbsolutePath().normalize()
    val secondary = profile == CodexAccountProfile.SECONDARY
    if (secondary && Files.notExists(home)) return CodexAccountCheck(CodexSignInStatus.SIGNED_OUT)

    fun command(vararg args: String): ProcessBuilder {
        val batch = SystemInfo.isWindows && executable.toString().endsWith(".cmd", ignoreCase = true)
        val command = if (batch) {
            listOf("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                "& \$env:AI_CODE_ACCOUNT_EXECUTABLE ${args.joinToString(" ")}; exit \$LASTEXITCODE")
        } else listOf(executable.toString()) + args
        return ProcessBuilder(command).directory(projectRoot.toFile()).apply {
            environment().putAll(environment)
            environment().put("CODEX_HOME", home.toString())
            if (batch) environment().put("AI_CODE_ACCOUNT_EXECUTABLE", executable.toString())
            if (secondary) {
                val primaryVariables = setOf("CODEX_API_KEY", "CODEX_ACCESS_TOKEN", "OPENAI_API_KEY", "CODEX_SQLITE_HOME")
                environment().keys.removeIf { (if (SystemInfo.isWindows) it.uppercase() else it) in primaryVariables }
                environment().put("CODEX_SQLITE_HOME", home.toString())
            }
        }
    }

    val status = runAccountProbe(command("login", "status").redirectErrorStream(true), indicator) { process ->
        val reportedSignedOut = process.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.fold(false) { signedOut, line -> signedOut || line.trim() == "Not logged in" }
        }
        when (process.waitFor()) {
            0 -> CodexSignInStatus.SIGNED_IN
            1 -> if (reportedSignedOut) CodexSignInStatus.SIGNED_OUT else CodexSignInStatus.UNAVAILABLE
            else -> CodexSignInStatus.UNAVAILABLE
        }
    } ?: CodexSignInStatus.UNAVAILABLE
    if (status != CodexSignInStatus.SIGNED_IN) return CodexAccountCheck(status)

    val email = runAccountProbe(
        command("app-server", "--listen", "stdio://").redirectError(ProcessBuilder.Redirect.DISCARD), indicator,
    ) { process -> readAccountEmail(process) }
    return CodexAccountCheck(status, email)
}

private fun <T> runAccountProbe(
    builder: ProcessBuilder,
    indicator: ProgressIndicator,
    read: (Process) -> T?,
): T? {
    indicator.checkCanceled()
    val process = try {
        builder.start()
    } catch (_: IOException) {
        return null
    }
    return try {
        val reply = CompletableFuture.supplyAsync({
            try {
                read(process)
            } catch (_: IOException) {
                null
            }
        }, AppExecutorUtil.getAppExecutorService()).completeOnTimeout(null, 10, TimeUnit.SECONDS)
        awaitWithCheckCanceled(reply, indicator)
    } finally {
        process.descendants().use { descendants -> descendants.forEach { it.destroyForcibly() } }
        process.destroyForcibly()
    }
}

private fun readAccountEmail(process: Process): String? {
    val input = process.inputStream.bufferedReader(Charsets.UTF_8)
    process.outputStream.bufferedWriter(Charsets.UTF_8).use { output ->
        fun send(message: String) {
            output.write(message)
            output.newLine()
            output.flush()
        }

        fun awaitReply(id: Int): JsonObject? {
            val expected = JsonPrimitive(id)
            return generateSequence(input::readLine).filter(String::isNotBlank).mapNotNull { line ->
                try {
                    Json.parseToJsonElement(line) as? JsonObject
                } catch (_: IllegalArgumentException) {
                    null
                }
            }.firstOrNull { it["id"] == expected }
        }

        send("""{"id":1,"method":"initialize","params":{"clientInfo":{"name":"ai-code-account-menu","version":"1"}}}""")
        if (awaitReply(1)?.get("result") !is JsonObject) return null
        send("""{"method":"initialized"}""")
        send("""{"id":2,"method":"account/read","params":{"refreshToken":false}}""")
        val result = awaitReply(2)?.get("result") as? JsonObject
        return (result?.get("account") as? JsonObject)?.let(::codexAccountEmail)
    }
}

internal fun codexAccountEmail(account: JsonObject): String? {
    if (account["type"] != JsonPrimitive("chatgpt")) return null
    return (account["email"] as? JsonPrimitive)
        ?.takeIf { it.isString }
        ?.content
        ?.takeIf { it.isNotBlank() && it.none(Char::isISOControl) }
}

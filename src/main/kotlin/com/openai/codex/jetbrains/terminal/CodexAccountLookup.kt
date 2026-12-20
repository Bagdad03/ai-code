package com.openai.codex.jetbrains.terminal

import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.util.ProgressIndicatorUtils.awaitWithCheckCanceled
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.EnvironmentUtil
import com.intellij.util.concurrency.AppExecutorUtil
import com.openai.codex.jetbrains.terminal.CodexAccountLookupResult.Status
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun CodexAccountProfile.codexHome(environment: Map<String, String> = EnvironmentUtil.getEnvironmentMap()): Path = when (this) {
    CodexAccountProfile.PRIMARY -> environment["CODEX_HOME"]?.takeIf(String::isNotBlank)?.let(Path::of)
        ?: Path.of(System.getProperty("user.home"), ".codex")
    CodexAccountProfile.SECONDARY -> Path.of(System.getProperty("user.home"), ".codex-ai-code-2")
}

internal sealed interface CodexAccountLookupResult {
    val displayText: String

    data class Email(override val displayText: String) : CodexAccountLookupResult

    enum class Status(override val displayText: String, val retryable: Boolean = false) : CodexAccountLookupResult {
        PROFILE_NOT_INITIALIZED("Not set up"),
        SIGNED_OUT("Not signed in"),
        NO_EMAIL("No email available"),
        STARTUP_FAILED("Codex unavailable"),
        BUNDLED_REQUIRED("Bundled Codex required"),
        MANAGED_READS_UNSUPPORTED("Managed access unsupported"),
        STARTUP_TIMEOUT("Codex startup timed out", retryable = true),
        ACCOUNT_TIMEOUT("Account check timed out", retryable = true),
        CHATGPT_UNAVAILABLE("Check network or proxy", retryable = true),
        TRANSPORT_FAILED("Codex connection interrupted", retryable = true),
        REQUEST_FAILED("Account check failed"),
    }
}

internal fun lookupWithAccountRetry(attempt: () -> CodexAccountLookupResult): CodexAccountLookupResult {
    val result = attempt()
    return if (result is Status && result.retryable) attempt() else result
}

internal fun lookupCodexAccountEmail(
    projectRoot: Path,
    profile: CodexAccountProfile,
    indicator: ProgressIndicator,
    executable: Path,
): CodexAccountLookupResult {
    indicator.checkCanceled()
    val environment = EnvironmentUtil.getEnvironmentMap()
    val profileHome = profile.codexHome(environment).toAbsolutePath().normalize()
    val secondary = profile == CodexAccountProfile.SECONDARY
    if (secondary && Files.notExists(profileHome)) return Status.PROFILE_NOT_INITIALIZED
    val args = listOf("app-server", "--listen", "stdio://")
    val batch = SystemInfo.isWindows && executable.toString().endsWith(".cmd", ignoreCase = true)
    val command = if (batch) {
        listOf("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
            "& \$env:AI_CODE_ACCOUNT_EXECUTABLE app-server --listen stdio://; exit \$LASTEXITCODE")
    } else listOf(executable.toString()) + args
    val builder = ProcessBuilder(command)
        .directory(projectRoot.toFile())
        .redirectError(ProcessBuilder.Redirect.DISCARD)
    builder.environment().putAll(environment)
    if (batch) builder.environment()["AI_CODE_ACCOUNT_EXECUTABLE"] = executable.toString()

    builder.environment().apply {
        put("CODEX_HOME", profileHome.toString())
        if (secondary) {
            put("CODEX_SQLITE_HOME", profileHome.toString())
            remove("CODEX_API_KEY")
            remove("CODEX_ACCESS_TOKEN")
            remove("OPENAI_API_KEY")
        }
    }

    indicator.checkCanceled()
    val process = try {
        builder.start()
    } catch (_: IOException) {
        return Status.STARTUP_FAILED
    }

    val initialized = CompletableFuture<Unit>()
    val reply = CompletableFuture.supplyAsync({
        try {
            process.outputStream.bufferedWriter().use { output ->
                process.inputStream.bufferedReader().use { input ->
                    readCodexAccountEmail(input, output) { initialized.complete(Unit) }
                }
            }
        } catch (_: IOException) {
            Status.TRANSPORT_FAILED
        }
    }, AppExecutorUtil.getAppExecutorService())
    return try {
        val startup = CompletableFuture.anyOf(initialized, reply)
            .completeOnTimeout(null, ACCOUNT_LOOKUP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (awaitWithCheckCanceled(startup, indicator) == null) return Status.STARTUP_TIMEOUT

        reply.completeOnTimeout(Status.ACCOUNT_TIMEOUT, ACCOUNT_LOOKUP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        awaitWithCheckCanceled(reply, indicator)
    } finally {
        try {
            if (reply.isDone) process.waitFor(250, TimeUnit.MILLISECONDS)
        } finally {
            if (process.isAlive) stopAccountLookup(process)
        }
    }
}

private const val ACCOUNT_LOOKUP_TIMEOUT_SECONDS = 3L

private fun stopAccountLookup(process: Process) {
    process.descendants().use { descendants -> descendants.forEach { it.destroyForcibly() } }
    process.destroyForcibly()
}

internal fun readCodexAccountEmail(
    input: BufferedReader,
    output: BufferedWriter,
    onInitialized: () -> Unit = {},
): CodexAccountLookupResult {
    fun send(message: String) {
        output.write(message)
        output.newLine()
        output.flush()
    }

    fun awaitReply(id: Int): JsonObject? {
        val expectedId = JsonPrimitive(id)
        return try {
            generateSequence(input::readLine)
                .filter { it.isNotBlank() }
                .mapNotNull { Json.parseToJsonElement(it) as? JsonObject }
                .firstOrNull { it["id"] == expectedId }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    send("""{"id":1,"method":"initialize","params":{"clientInfo":{"name":"ai-code-account-menu","version":"1"}}}""")
    val initialization = awaitReply(1) ?: return Status.TRANSPORT_FAILED
    if (initialization["result"] !is JsonObject) return Status.STARTUP_FAILED
    send("""{"method":"initialized"}""")
    onInitialized()
    send("""{"id":2,"method":"account/read","params":{"refreshToken":false}}""")

    val reply = awaitReply(2) ?: return Status.TRANSPORT_FAILED
    val error = reply["error"] as? JsonObject
    // App Server reports workspace discovery failures as JSON-RPC errors without a transport-specific code.
    when ((error?.get("message") as? JsonPrimitive)?.content) {
        "workspace routing discovery failed",
        "workspace routing discovery timed out",
        "failed to load workspace requirements: request timed out",
        "failed to reload workspace requirements: request timed out",
        -> return Status.CHATGPT_UNAVAILABLE
    }

    val account = (reply["result"] as? JsonObject)?.get("account")
    if (account == JsonNull) return Status.SIGNED_OUT
    if (account !is JsonObject) return Status.REQUEST_FAILED
    return codexAccountEmail(account)?.let { CodexAccountLookupResult.Email(it) } ?: Status.NO_EMAIL
}

internal fun codexAccountEmail(account: JsonObject): String? {
    if (account["type"] != JsonPrimitive("chatgpt")) return null
    return (account["email"] as? JsonPrimitive)
        ?.takeIf { it.isString }
        ?.content
        ?.takeIf { it.isNotBlank() && it.none(Char::isISOControl) }
}

package com.openai.codex.jetbrains.bridge

import java.io.IOException
import java.net.URI
import java.net.ProxySelector
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*

internal object OfficialCodexProbe {
    fun check(executable: Path, version: String) {
        managedCodexStartupProbe(
            executable,
            prepare = { profile -> checkVersion(executable, version, profile) },
            verifyProtocol = ::verifyProtocol,
        )
    }

    private fun checkVersion(executable: Path, version: String, profile: Path) {
        val builder = ProcessBuilder(executable.toString(), "--version")
            .directory(profile.toFile())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.environment().apply {
            put("CODEX_HOME", profile.toString())
            put("CODEX_SQLITE_HOME", profile.toString())
            remove("CODEX_API_KEY")
            remove("CODEX_ACCESS_TOKEN")
            remove("OPENAI_API_KEY")
        }
        val process = builder.start()
        try {
            process.outputStream.close()
            if (!process.waitFor(10, TimeUnit.SECONDS)) throw IOException("Official Codex --version timed out")
            if (process.exitValue() != 0) throw IOException("Official Codex --version exited with code ${process.exitValue()}")
            if (process.inputStream.use { it.readNBytes(256).decodeToString().trim() } != "codex-cli $version") {
                throw IOException("Official Codex executable does not report version $version")
            }
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun verifyProtocol(workspace: Path, profile: Path, endpoint: URI, token: String) {
        val now = Instant.now()
        val date = now.atZone(ZoneOffset.UTC).toLocalDate()
        val sessionId = UUID.randomUUID().toString()
        val session = Files.createDirectories(profile.resolve("sessions").resolve(date.format(DateTimeFormatter.ofPattern("yyyy/MM/dd"))))
            .resolve("rollout-${DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH-mm-ss").withZone(ZoneOffset.UTC).format(now)}-$sessionId.jsonl")
        val sessionMeta = buildJsonObject {
            put("timestamp", now.toString())
            put("type", "session_meta")
            putJsonObject("payload") {
                put("id", sessionId)
                put("timestamp", now.toString())
                put("cwd", workspace.toString())
                put("originator", "codex_cli_rs")
                put("cli_version", "0.173.0")
                put("source", "cli")
                put("model_provider", "openai")
            }
        }
        val sessionMessage = buildJsonObject {
            put("timestamp", now.toString())
            put("type", "response_item")
            putJsonObject("payload") {
                put("type", "message")
                put("role", "user")
                putJsonArray("content") {
                    addJsonObject {
                        put("type", "input_text")
                        put("text", "AI Code startup probe")
                    }
                }
            }
        }
        Files.writeString(session, "$sessionMeta\n$sessionMessage\n")
        val replies = ProbeReplies()
        HttpClient.newBuilder().proxy(ProxySelector.of(null)).connectTimeout(Duration.ofSeconds(3)).build().use { client ->
            val socket = client.newWebSocketBuilder().header("Authorization", "Bearer $token")
                .connectTimeout(Duration.ofSeconds(3)).buildAsync(endpoint, replies).get(4, TimeUnit.SECONDS)
            try {
                fun request(id: Int, method: String, params: JsonObject): JsonObject {
                    val message = buildJsonObject {
                        put("id", id)
                        put("method", method)
                        put("params", params)
                    }
                    socket.sendText(message.toString(), true).get(3, TimeUnit.SECONDS)
                    return replies.result(id, method)
                }
                request(1, "initialize", buildJsonObject {
                    putJsonObject("clientInfo") {
                        put("name", "ai-code-update-probe")
                        put("version", "1")
                    }
                    putJsonObject("capabilities") { put("experimentalApi", true) }
                })
                socket.sendText("""{"method":"initialized"}""", true).get(3, TimeUnit.SECONDS)
                val started = request(2, "thread/start", buildJsonObject {
                    put("cwd", workspace.toString())
                    put("sandbox", "read-only")
                    put("approvalPolicy", "never")
                    put("ephemeral", true)
                    putJsonArray("dynamicTools") {
                        addJsonObject {
                            put("name", "read_git_status")
                            put("description", "Probe the IDE Git bridge")
                            putJsonObject("inputSchema") { put("type", "object") }
                        }
                    }
                })
                if ((started["thread"] as? JsonObject)?.get("id") !is JsonPrimitive) {
                    throw IOException("Official Codex cannot start a managed thread")
                }
                val resumed = request(3, "thread/resume", buildJsonObject {
                    put("threadId", sessionId)
                    put("cwd", workspace.toString())
                    put("path", session.toString())
                })
                if ((resumed["thread"] as? JsonObject)?.get("id") != JsonPrimitive(sessionId)) {
                    throw IOException("Official Codex cannot resume an existing thread")
                }
            } finally {
                socket.abort()
            }
        }
    }

    private class ProbeReplies : WebSocket.Listener {
        private val messages = LinkedBlockingQueue<JsonObject>(32)
        private val text = StringBuilder()

        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): java.util.concurrent.CompletionStage<*>? {
            text.append(data)
            if (text.length > 1024 * 1024) {
                webSocket.abort()
                return null
            }
            if (last) {
                val message = Json.parseToJsonElement(text.toString()).jsonObject
                text.clear()
                if (message["id"] != null && !messages.offer(message)) webSocket.abort()
            }
            webSocket.request(1)
            return null
        }

        fun result(id: Int, method: String): JsonObject {
            val reply = messages.poll(5, TimeUnit.SECONDS)
            if (reply?.get("id") == JsonPrimitive(id)) {
                (reply["result"] as? JsonObject)?.let { return it }
                val error = (reply["error"] as? JsonObject)?.get("message") as? JsonPrimitive
                throw IOException("Official Codex probe failed ${method}: ${error?.content?.take(300).orEmpty()}")
            }
            throw IOException("Official Codex probe timed out waiting for $method")
        }
    }
}

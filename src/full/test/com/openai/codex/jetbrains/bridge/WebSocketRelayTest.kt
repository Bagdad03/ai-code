// Modified for AI Code from Codex CLI Companion by lawlielt.

package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class WebSocketRelayTest {
    @Test
    fun `Plan declines HTTPS consent when IDEA cannot show the dialog and stays read only`() {
        checkReadConsent(CodexMode.PLAN, expectedApproval = false)
    }

    @Test
    fun `Auto approves an active HTTPS request without a dialog`() {
        checkReadConsent(CodexMode.AUTO, expectedApproval = true, HttpsReadPresenter { _, _, _ ->
            error("Auto must not open the confirmation dialog")
        })
    }

    @Test
    fun `Plan requests consent for the exact resource before approving HTTPS`() {
        checkReadConsent(CodexMode.PLAN, expectedApproval = true, HttpsReadPresenter { address, pending, complete ->
            assertEquals("https://docs.example.org/guide.md?…", address)
            assertTrue(pending())
            complete(true)
        })
    }

    @Test
    fun `Manual and Auto edits send a cancellation when the user declines HTTPS`() {
        for (selection in listOf(CodexMode.MANUAL, CodexMode.WORKSPACE)) {
            checkReadConsent(selection, expectedApproval = false, HttpsReadPresenter { address, pending, complete ->
                assertEquals("https://docs.example.org/guide.md?…", address)
                assertTrue(pending())
                complete(false)
            })
        }
    }

    @Test
    fun `Git and GitLab reads use the active turn without changing mode permissions`() {
        for (selection in CodexMode.entries) {
            checkReadConsent(selection, expectedApproval = true, gitLab = true, presenter = HttpsReadPresenter { address, _, complete ->
                check(selection != CodexMode.AUTO) { "Auto must not open the confirmation dialog" }
                assertEquals("https://git.example.org/team/project/-/merge_requests/12", address)
                complete(true)
            })
        }
    }

    @Test
    fun `Manual can decline a GitLab read without approving a command`() {
        checkReadConsent(CodexMode.MANUAL, expectedApproval = false, gitLab = true, presenter = HttpsReadPresenter { _, _, done -> done(false) })
    }

    @Test
    fun `resolving a private GitLab request cancels the IDEA work`() {
        checkReadConsent(CodexMode.AUTO, expectedApproval = true, gitLab = true, cancelRead = true)
    }

    private fun checkReadConsent(
        selection: CodexMode,
        expectedApproval: Boolean,
        presenter: HttpsReadPresenter? = null,
        gitLab: Boolean = false,
        cancelRead: Boolean = false,
    ) {
        val state = Files.createTempDirectory("relay-https-")
        val mode = CodexModeController()
        val reading = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        try {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { appServer ->
                appServer.soTimeout = 10000
                WebSocketRelay(
                    appServer.localPort, "remote-token", "app-token", state.resolve("relay-failed"), {},
                    modeController = mode,
                    privateReads = BundledReadCallbacks(presenter, presenter) { tool, _, pending ->
                        if (cancelRead && tool == GITLAB_READ_TOOL) {
                            reading.countDown()
                            try {
                                Thread.sleep(5000)
                                error("The relay did not cancel its GitLab read")
                            } catch (cancelled: InterruptedException) {
                                if (!pending()) interrupted.countDown()
                                throw cancelled
                            }
                        }
                        val detail = when (tool) {
                            GIT_STATUS_TOOL -> "branch: example"
                            GITLAB_RESOLVE_TOOL -> """{"url":"https://git.example.org/team/project/-/merge_requests/12","branch":null}"""
                            GITLAB_READ_TOOL -> "unresolved discussion"
                            else -> error("Unexpected callback: $tool")
                        }
                        GitReadResult(true, detail)
                    },
                ).use { relay ->
                    val upstream = CompletableFuture.runAsync {
                        appServer.accept().use serverConnection@ { socket ->
                            socket.soTimeout = 10000
                            val request = readHeaders(socket.getInputStream())
                            socket.getOutputStream().write(upgradeResponse(request.headers.getValue("sec-websocket-key")).encodeToByteArray())
                            socket.getOutputStream().flush()
                            assertEquals("initialize", readJson(socket)["method"]?.jsonPrimitive?.content)
                            sendJson(socket, """{"id":1,"result":{}}""")
                            assertEquals("thread/start", readJson(socket)["method"]?.jsonPrimitive?.content)
                            sendJson(socket, THREAD_RESPONSE)
                            val turn = readJson(socket).getValue("params").jsonObject
                            val sandbox = turn.getValue("sandboxPolicy").jsonObject
                            assertEquals(JsonPrimitive(false), sandbox["networkAccess"])
                            if (selection == CodexMode.PLAN || selection == CodexMode.MANUAL) {
                                assertEquals(JsonPrimitive("readOnly"), sandbox["type"])
                                assertEquals(JsonPrimitive("never"), turn["approvalPolicy"])
                            }
                            sendJson(socket, TURN_RESPONSE)
                            if (selection == CodexMode.PLAN || selection == CodexMode.MANUAL) {
                                sendJson(socket, """{"id":"command","method":"item/commandExecution/requestApproval","params":{"threadId":"thread","turnId":"turn","command":"curl https://docs.example.org"}}""")
                                assertEquals(JsonPrimitive("decline"), readJson(socket).getValue("result").jsonObject["decision"])
                                sendJson(socket, """{"id":"write","method":"item/fileChange/requestApproval","params":{"threadId":"thread","turnId":"turn","itemId":"write"}}""")
                                assertEquals(JsonPrimitive("decline"), readJson(socket).getValue("result").jsonObject["decision"])
                            }
                            val consent = if (gitLab) {
                                """{"id":"ai-code-https:confirm","method":"item/tool/call","params":{"threadId":"thread","turnId":"turn","callId":"read","tool":"aiCodeConfirmGitLab","arguments":{"url":"https://git.example.org/team/project/-/merge_requests/12","challenge":"one-time"}}}"""
                            } else {
                                """{"id":"ai-code-https:confirm","method":"item/tool/call","params":{"threadId":"thread","turnId":"turn","callId":"read","tool":"aiCodeConfirmHttps","arguments":{"url":"https://docs.example.org/guide.md?signature=sensitive","challenge":"one-time"}}}"""
                            }
                            sendJson(socket, consent.replace("ai-code-https:confirm", "ai-code-https:stale").replace("\"turnId\":\"turn\"", "\"turnId\":\"previous\""))
                            assertEquals(JsonPrimitive(false), readJson(socket).getValue("result").jsonObject["success"])
                            sendJson(socket, consent)
                            val result = readJson(socket).getValue("result").jsonObject
                            assertEquals(JsonPrimitive(expectedApproval), result["success"])
                            val detail = result.getValue("contentItems").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
                            if (expectedApproval) {
                                assertEquals("IDE_HTTPS_APPROVED:one-time", detail)
                                if (gitLab) {
                                    for ((callback, result) in listOf(
                                        "aiCodeReadGitStatus" to "branch: example",
                                        "aiCodeResolveGitLab" to """{"url":"https://git.example.org/team/project/-/merge_requests/12","branch":null}""",
                                        "aiCodeReadGitLab" to "unresolved discussion",
                                    )) {
                                        val args = when (callback) {
                                            "aiCodeReadGitStatus" -> "{}"
                                            "aiCodeResolveGitLab" -> """{"mrUrl":"https://git.example.org/team/project/-/merge_requests/12"}"""
                                            else -> """{"url":"https://git.example.org/team/project/-/merge_requests/12","branch":null}"""
                                        }
                                        sendJson(socket, """{"id":"ai-code-https:$callback","method":"item/tool/call","params":{"threadId":"thread","turnId":"turn","callId":"read","tool":"$callback","arguments":$args}}""")
                                        if (cancelRead && callback == GITLAB_READ_TOOL) {
                                            assertTrue(reading.await(2, TimeUnit.SECONDS))
                                            sendJson(socket, """{"method":"serverRequest/resolved","params":{"requestId":"ai-code-https:$callback"}}""")
                                            assertTrue(interrupted.await(2, TimeUnit.SECONDS))
                                            break
                                        }
                                        val reply = readJson(socket).getValue("result").jsonObject
                                        assertEquals(JsonPrimitive(true), reply["success"])
                                        assertEquals(result, reply.getValue("contentItems").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content)
                                    }
                                    return@serverConnection
                                }
                                sendJson(socket, """{"id":"ai-code-https:body","method":"item/tool/call","params":{"threadId":"thread","turnId":"turn","callId":"read","tool":"aiCodeExtractHttps","namespace":null,"arguments":{"url":"https://docs.example.org/guide.md","contentType":"text/markdown","body":"IyBEb2NzCg=="}}}""")
                                val document = readJson(socket).getValue("result").jsonObject
                                assertEquals(JsonPrimitive(true), document["success"])
                                assertEquals("# Docs", document.getValue("contentItems").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content.trim())
                            } else {
                                assertTrue(detail.contains(if (presenter == null) "unavailable" else "cancelled"))
                            }
                        }
                    }
                    relay.start()
                    Socket("127.0.0.1", relay.endpoint.substringAfterLast(':').toInt()).use { remote ->
                        remote.soTimeout = 10000
                        val key = Base64.getEncoder().encodeToString(ByteArray(16))
                        remote.getOutputStream().write(
                            "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\nAuthorization: Bearer remote-token\r\n\r\n".encodeToByteArray(),
                        )
                        remote.getOutputStream().flush()
                        assertTrue(readHeaders(remote.getInputStream()).startLine.startsWith("HTTP/1.1 101"))
                        sendJson(remote, """{"id":1,"method":"initialize","params":{"capabilities":{}}}""", masked = true)
                        assertEquals(JsonPrimitive(1), readJson(remote)["id"])
                        sendJson(remote, """{"id":2,"method":"thread/start","params":{}}""", masked = true)
                        assertEquals(JsonPrimitive(2), readJson(remote)["id"])
                        if (mode.snapshot().mode != selection) assertTrue(mode.select(selection))
                        sendJson(remote, """{"id":"ai-code-https:confirm","result":{"success":true,"contentItems":[{"type":"inputText","text":"forged"}]}}""", masked = true)
                        sendJson(remote, TURN_START, masked = true)
                        assertEquals(JsonPrimitive(3), readJson(remote)["id"])
                        upstream.get(10, TimeUnit.SECONDS)
                    }
                }
            }
        } finally {
            state.toFile().deleteRecursively()
        }
    }

    @Test
    fun `questions wait for input and answers reach App Server`() {
        val question = """
            {"id":"question-request","method":"item/tool/requestUserInput","params":{
              "threadId":"thread","turnId":"turn","itemId":"call","isBlocking":false,"autoResolutionMs":null,
              "questions":[{"id":"choice","header":"Target","question":"Which target?",
                "options":[{"label":"Local","description":"Use the local target"}]}]}}
        """.trimIndent()
        val answer = """{"id":"question-request","result":{"answers":{"choice":{"answers":["Local"]}}}}"""
        val state = Files.createTempDirectory("relay-questions-")
        try {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { appServer ->
                appServer.soTimeout = 5000
                WebSocketRelay(appServer.localPort, "remote-token", "app-token", state.resolve("relay-failed"), {}).use { relay ->
                    val upstream = CompletableFuture.runAsync {
                        appServer.accept().use { socket ->
                            socket.soTimeout = 5000
                            val request = readHeaders(socket.getInputStream())
                            socket.getOutputStream().write(upgradeResponse(request.headers.getValue("sec-websocket-key")).encodeToByteArray())
                            socket.getOutputStream().flush()
                            sendJson(socket, question)
                            assertEquals(Json.parseToJsonElement(answer), readJson(socket))
                            writeFrame(socket.getOutputStream(), false, byteArrayOf(), opcode = 0x8)
                        }
                    }
                    relay.start()
                    Socket("127.0.0.1", relay.endpoint.substringAfterLast(':').toInt()).use { remote ->
                        remote.soTimeout = 5000
                        val key = Base64.getEncoder().encodeToString(ByteArray(16))
                        remote.getOutputStream().write(
                            "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\nAuthorization: Bearer remote-token\r\n\r\n".encodeToByteArray(),
                        )
                        remote.getOutputStream().flush()
                        assertTrue(readHeaders(remote.getInputStream()).startLine.startsWith("HTTP/1.1 101"))
                        assertEquals(Json.parseToJsonElement(question.replace("\"isBlocking\":false", "\"isBlocking\":true")), readJson(remote))
                        sendJson(remote, answer, masked = true)
                        assertEquals(0x8, readTestFrame(remote.getInputStream()).opcode)
                        writeFrame(remote.getOutputStream(), true, byteArrayOf(), opcode = 0x8)
                    }
                    upstream.get(5, TimeUnit.SECONDS)
                }
            }
        } finally {
            state.toFile().deleteRecursively()
        }
    }

    @Test
    fun `Manual routes IDE tools and declines built in command approval`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { appServer ->
            val upstreamDone = CountDownLatch(1)
            val failures = mutableListOf<Throwable>()
            val root = java.nio.file.Files.createTempDirectory("relay-open-diff")
            val source = root.resolve("source.txt")
            java.nio.file.Files.writeString(source, "before\n")
            val appThread = Thread {
                runCatching {
                    appServer.accept().use { socket ->
                        val request = readHeaders(socket.getInputStream())
                        val key = request.headers.getValue("sec-websocket-key")
                        socket.getOutputStream().write(upgradeResponse(key).encodeToByteArray())
                        socket.getOutputStream().flush()
                        val initialize = Json.parseToJsonElement(readFrame(socket.getInputStream()).decodeToString()).jsonObject
                        assertEquals("true", initialize["params"]?.jsonObject?.get("capabilities")?.jsonObject?.get("experimentalApi")?.jsonPrimitive?.content)
                        sendJson(socket, """{"id":1,"result":{}}""")
                        val start = Json.parseToJsonElement(readFrame(socket.getInputStream()).decodeToString()).jsonObject
                        assertEquals(listOf("openDiff", "manualGit"), start["params"]?.jsonObject?.get("dynamicTools")?.jsonArray?.map { it.jsonObject["name"]?.jsonPrimitive?.content })
                        sendJson(socket, THREAD_RESPONSE)
                        val turn = readJson(socket)
                        assertEquals("readOnly", turn["params"]?.jsonObject?.get("sandboxPolicy")?.jsonObject?.get("type")?.jsonPrimitive?.content)
                        sendJson(socket, TURN_RESPONSE)
                        val ordinaryClientMessage = readFrame(socket.getInputStream())
                        assertTrue(ordinaryClientMessage.contentEquals("""{"jsonrpc":"2.0","method":"model/list","params":{}}""".encodeToByteArray()))
                        writeFrame(socket.getOutputStream(), false, """{"jsonrpc":"2.0","method":"item/started","params":{"threadId":"thread","turnId":"turn","item":{"id":"dynamic-item","type":"dynamicToolCall","tool":"openDiff","arguments":{}}}}""".encodeToByteArray())
                        writeFrame(socket.getOutputStream(), false, """{"jsonrpc":"2.0","id":"tool-request","method":"item/tool/call","params":{"callId":"call","threadId":"thread","turnId":"turn","tool":"openDiff","arguments":{"operation":"update","oldPath":"source.txt","newPath":"source.txt","content":"proposed\n","preimage":"before\n"}}}""".encodeToByteArray())
                        val dynamicResponse = Json.parseToJsonElement(readFrame(socket.getInputStream()).decodeToString()).jsonObject
                        assertEquals("tool-request", dynamicResponse["id"]?.jsonPrimitive?.content)
                        assertEquals("true", dynamicResponse["result"]?.jsonObject?.get("success")?.jsonPrimitive?.content)
                        val git = """{"id":"git-request","method":"item/tool/call","params":{"callId":"git","threadId":"thread","turnId":"turn","tool":"manualGit","arguments":{"operation":"push","ref":"other-branch"}}}"""
                        sendJson(socket, git.replace("git-request", "stale-git-request").replace("\"turn\"", "\"previous-turn\""))
                        val stale = readJson(socket)
                        assertEquals("stale-git-request", stale["id"]?.jsonPrimitive?.content)
                        assertTrue(stale.toString().contains("only available during an active Manual turn"))
                        sendJson(socket, git)
                        val scoped = readJson(socket)
                        assertEquals("git-request", scoped["id"]?.jsonPrimitive?.content)
                        assertTrue(scoped.toString().contains("invalid commit or push request"))
                        sendJson(socket, """{"id":9,"method":"item/commandExecution/requestApproval","params":{"threadId":"thread","turnId":"turn","command":"pwd"}}""")
                        assertEquals("decline", readJson(socket)["result"]?.jsonObject?.get("decision")?.jsonPrimitive?.content)
                        writeFrame(socket.getOutputStream(), false, byteArrayOf(), opcode = 0x8)
                        assertEquals(0x8, readTestFrame(socket.getInputStream()).opcode)
                    }
                }.onFailure { failures += it }
                upstreamDone.countDown()
            }
            appThread.start()

            var committed: String? = null
            val coordinator = OpenDiffCoordinator(
                OpenDiffValidator(root, object : OpenDiffSnapshotStore {
                    override fun read(path: java.nio.file.Path): String? = if (path == source) java.nio.file.Files.readString(path) else null
                    override fun hasUnsavedDocument(path: java.nio.file.Path): Boolean = false
                }),
                OpenDiffPresenter { _, complete -> complete(OpenDiffCompletion.Apply("reviewer-edited\n")) },
                OpenDiffWriter { _, content -> committed = content; true },
            )
            val relay = WebSocketRelay(
                appServer.localPort,
                "remote-token",
                "app-token",
                java.nio.file.Files.createTempDirectory("relay-dynamic-test").resolve("relay-failed"),
                onClosed = {},
                openDiffs = coordinator,
                gitReviews = ManualGitCoordinator(root, { _, _, done -> done(false) }, Runnable::run),
            )
            relay.start()
            Socket("127.0.0.1", relay.endpoint.substringAfterLast(':').toInt()).use { remote ->
                val key = Base64.getEncoder().encodeToString(ByteArray(16) { it.toByte() })
                remote.getOutputStream().write(
                    "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\nAuthorization: Bearer remote-token\r\n\r\n".encodeToByteArray(),
                )
                remote.getOutputStream().flush()
                assertTrue(readHeaders(remote.getInputStream()).startLine.startsWith("HTTP/1.1 101"))
                writeFrame(remote.getOutputStream(), true, """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"capabilities":{}}}""".encodeToByteArray())
                assertEquals("1", readJson(remote)["id"]?.jsonPrimitive?.content)
                writeFrame(remote.getOutputStream(), true, """{"jsonrpc":"2.0","id":2,"method":"thread/start","params":{"developerInstructions":"existing"}}""".encodeToByteArray())
                assertEquals("2", readJson(remote)["id"]?.jsonPrimitive?.content)
                sendJson(remote, TURN_START, masked = true)
                assertEquals("3", readJson(remote)["id"]?.jsonPrimitive?.content)
                writeFrame(remote.getOutputStream(), true, """{"jsonrpc":"2.0","method":"model/list","params":{}}""".encodeToByteArray())
                val dynamicStarted = Json.parseToJsonElement(readFrame(remote.getInputStream()).decodeToString()).jsonObject
                assertEquals("item/started", dynamicStarted["method"]?.jsonPrimitive?.content)
                assertEquals(0x8, readTestFrame(remote.getInputStream()).opcode)
                writeFrame(remote.getOutputStream(), true, byteArrayOf(), opcode = 0x8)
            }
            assertTrue("fake app-server did not finish", upstreamDone.await(5, TimeUnit.SECONDS))
            relay.close()
            assertEquals("reviewer-edited\n", committed)
            assertTrue(failures.isEmpty())
        }
    }

    @Test
    fun `oversized item notifications cannot disable approval enforcement`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { appServer ->
            val upstreamDone = CountDownLatch(1)
            val failures = mutableListOf<Throwable>()
            val relayFailures = mutableListOf<Throwable>()
            val prefix = """{"jsonrpc":"2.0","method":"item/started","params":{},"padding":""".encodeToByteArray()
            val suffix = """"}""".encodeToByteArray()
            val oversized = prefix + ByteArray(4 * 1024 * 1024 + 1 - prefix.size - suffix.size) { 'x'.code.toByte() } + suffix
            val approval = """{"jsonrpc":"2.0","id":17,"method":"item/fileChange/requestApproval","params":{"itemId":"item"}}""".encodeToByteArray()
            val appThread = Thread {
                runCatching {
                    appServer.accept().use { socket ->
                        val request = readHeaders(socket.getInputStream())
                        val key = request.headers.getValue("sec-websocket-key")
                        socket.getOutputStream().write(upgradeResponse(key).encodeToByteArray())
                        socket.getOutputStream().flush()
                        writeFrame(socket.getOutputStream(), false, oversized)
                        writeFrame(socket.getOutputStream(), false, approval)
                        assertEquals("decline", readJson(socket)["result"]?.jsonObject?.get("decision")?.jsonPrimitive?.content)
                        writeFrame(socket.getOutputStream(), false, byteArrayOf(), opcode = 0x8)
                        assertEquals(0x8, readTestFrame(socket.getInputStream()).opcode)
                    }
                }.onFailure { failures += it }
                upstreamDone.countDown()
            }
            appThread.start()

            val marker = java.nio.file.Files.createTempDirectory("relay-oversized-native-test").resolve("relay-failed")
            val relay = WebSocketRelay(
                appServer.localPort,
                "remote-token",
                "app-token",
                marker,
                onClosed = {},
                failureObserver = { relayFailures += it },
            )
            relay.start()
            Socket("127.0.0.1", relay.endpoint.substringAfterLast(':').toInt()).use { remote ->
                val key = Base64.getEncoder().encodeToString(ByteArray(16) { it.toByte() })
                remote.getOutputStream().write(
                    "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\nAuthorization: Bearer remote-token\r\n\r\n".encodeToByteArray(),
                )
                remote.getOutputStream().flush()
                assertTrue(readHeaders(remote.getInputStream()).startLine.startsWith("HTTP/1.1 101"))
                assertTrue(oversized.contentEquals(readFrame(remote.getInputStream())))
                assertEquals(0x8, readTestFrame(remote.getInputStream()).opcode)
                writeFrame(remote.getOutputStream(), true, byteArrayOf(), opcode = 0x8)
            }
            assertTrue("fake app-server did not finish", upstreamDone.await(10, TimeUnit.SECONDS))
            relay.close()
            assertTrue(failures.isEmpty())
            assertTrue(relayFailures.isEmpty())
            assertTrue(java.nio.file.Files.notExists(marker))
        }
    }

    @Test
    fun `streams plugin catalog response larger than the legacy frame limit`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { appServer ->
            val upstreamDone = CountDownLatch(1)
            val failures = mutableListOf<Throwable>()
            val relayFailures = mutableListOf<Throwable>()
            val prefix = """{"jsonrpc":"2.0","id":"plugin-list","result":{"marketplaces":[{"plugins":[{"icon":""".encodeToByteArray()
            val suffix = """"}]}],"nextCursor":null}}""".encodeToByteArray()
            val payload = prefix + ByteArray(6_577_006 - prefix.size - suffix.size) { 'x'.code.toByte() } + suffix
            val appThread = Thread {
                runCatching {
                    appServer.accept().use { socket ->
                        val request = readHeaders(socket.getInputStream())
                        val key = request.headers.getValue("sec-websocket-key")
                        socket.getOutputStream().write(upgradeResponse(key).encodeToByteArray())
                        socket.getOutputStream().flush()
                        writeFrame(socket.getOutputStream(), false, payload)
                        writeFrame(socket.getOutputStream(), false, byteArrayOf(), opcode = 0x8)
                        assertEquals(0x8, readTestFrame(socket.getInputStream()).opcode)
                    }
                }.onFailure { failures += it }
                upstreamDone.countDown()
            }
            appThread.start()

            val marker = java.nio.file.Files.createTempDirectory("relay-large-catalog-test").resolve("relay-failed")
            val relay = WebSocketRelay(
                appServer.localPort,
                "remote-token",
                "app-token",
                marker,
                onClosed = {},
                failureObserver = { relayFailures += it },
            )
            relay.start()
            Socket("127.0.0.1", relay.endpoint.substringAfterLast(':').toInt()).use { remote ->
                val key = Base64.getEncoder().encodeToString(ByteArray(16) { it.toByte() })
                remote.getOutputStream().write(
                    "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\nAuthorization: Bearer remote-token\r\n\r\n".encodeToByteArray(),
                )
                remote.getOutputStream().flush()
                assertTrue(readHeaders(remote.getInputStream()).startLine.startsWith("HTTP/1.1 101"))
                assertTrue(payload.contentEquals(readFrame(remote.getInputStream())))
                assertEquals(0x8, readTestFrame(remote.getInputStream()).opcode)
                writeFrame(remote.getOutputStream(), true, byteArrayOf(), opcode = 0x8)
            }
            assertTrue("fake app-server did not finish", upstreamDone.await(10, TimeUnit.SECONDS))
            relay.close()
            assertTrue(failures.isEmpty())
            assertTrue(relayFailures.isEmpty())
            assertTrue(java.nio.file.Files.notExists(marker))
        }
    }

    @Test
    fun `Auto edits after approving a plan preserves native Codex approval prompts`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { appServer ->
            val upstreamDone = CountDownLatch(1)
            val failures = mutableListOf<Throwable>()
            val mode = CodexModeController()
            val planChoice = CompletableFuture<(CodexMode?) -> Unit>()
            val appThread = Thread {
                runCatching {
                    appServer.accept().use { socket ->
                        val request = readHeaders(socket.getInputStream())
                        assertEquals("Bearer app-token", request.headers.getValue("authorization"))
                        val key = request.headers.getValue("sec-websocket-key")
                        socket.getOutputStream().write(upgradeResponse(key).encodeToByteArray())
                        socket.getOutputStream().flush()
                        assertEquals("initialize", readJson(socket)["method"]?.jsonPrimitive?.content)
                        sendJson(socket, """{"id":1,"result":{}}""")
                        assertEquals("thread/start", readJson(socket)["method"]?.jsonPrimitive?.content)
                        sendJson(socket, THREAD_RESPONSE)
                        val turn = readJson(socket)["params"]?.jsonObject
                        assertEquals("workspaceWrite", turn?.get("sandboxPolicy")?.jsonObject?.get("type")?.jsonPrimitive?.content)
                        assertEquals("on-request", turn?.get("approvalPolicy")?.jsonPrimitive?.content)
                        sendJson(socket, TURN_RESPONSE)
                        sendJson(socket, """{"id":7,"method":"item/fileChange/requestApproval","params":{"threadId":"thread","turnId":"turn","itemId":"item"}}""")
                        val response = Json.parseToJsonElement(readFrame(socket.getInputStream()).decodeToString()).jsonObject
                        assertEquals("7", response["id"]?.jsonPrimitive?.content)
                        assertEquals("accept", response["result"]?.jsonObject?.get("decision")?.jsonPrimitive?.content)
                        sendJson(socket, """{"id":9,"method":"item/commandExecution/requestApproval","params":{"threadId":"thread","turnId":"turn","command":"pwd"}}""")
                        writeFrame(socket.getOutputStream(), false, byteArrayOf(), opcode = 0x8)
                        assertEquals(0x8, readTestFrame(socket.getInputStream()).opcode)
                    }
                }.onFailure { failures += it }
                upstreamDone.countDown()
            }
            appThread.start()

            val relay = WebSocketRelay(
                appServer.localPort,
                "remote-token",
                "app-token",
                java.nio.file.Files.createTempDirectory("relay-test").resolve("relay-failed"),
                onClosed = {},
                modeController = mode,
                choosePlanMode = { isPending, complete ->
                    assertTrue(isPending())
                    planChoice.complete(complete)
                },
            )
            relay.start()
            Socket("127.0.0.1", relay.endpoint.substringAfterLast(':').toInt()).use { remote ->
                val key = Base64.getEncoder().encodeToString(ByteArray(16) { it.toByte() })
                remote.getOutputStream().write(
                    "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\nAuthorization: Bearer remote-token\r\n\r\n".encodeToByteArray(),
                )
                remote.getOutputStream().flush()
                assertTrue(readHeaders(remote.getInputStream()).startLine.startsWith("HTTP/1.1 101"))
                sendJson(remote, """{"id":1,"method":"initialize","params":{}}""", masked = true)
                assertEquals("1", readJson(remote)["id"]?.jsonPrimitive?.content)
                sendJson(remote, """{"id":2,"method":"thread/start","params":{}}""", masked = true)
                assertEquals("2", readJson(remote)["id"]?.jsonPrimitive?.content)
                assertTrue(mode.select(CodexMode.PLAN))
                sendJson(remote, """{"id":6,"method":"thread/settings/update","params":{"threadId":"thread","approvalPolicy":null,"collaborationMode":{"mode":"default"}}}""", masked = true)
                assertEquals("{}", readJson(remote)["result"].toString())
                sendJson(remote, """{"id":3,"method":"turn/start","params":{"threadId":"thread","input":[{"type":"text","text":"Implement the plan.","text_elements":[]}],"collaborationMode":{"mode":"default"}}}""", masked = true)
                val choose = planChoice.get(5, TimeUnit.SECONDS)
                writeFrame(remote.getOutputStream(), true, byteArrayOf(), opcode = 0x9)
                assertEquals(0xA, readTestFrame(remote.getInputStream()).opcode)
                choose(CodexMode.WORKSPACE)
                assertEquals("3", readJson(remote)["id"]?.jsonPrimitive?.content)
                assertEquals("item/fileChange/requestApproval", readJson(remote)["method"]?.jsonPrimitive?.content)
                sendJson(remote, """{"id":7,"result":{"decision":"accept"}}""", masked = true)
                val forwarded = Json.parseToJsonElement(readFrame(remote.getInputStream()).decodeToString()).jsonObject
                assertEquals("item/commandExecution/requestApproval", forwarded["method"]?.jsonPrimitive?.content)
                assertEquals(0x8, readTestFrame(remote.getInputStream()).opcode)
                writeFrame(remote.getOutputStream(), true, byteArrayOf(), opcode = 0x8)
            }
            assertTrue("fake app-server did not finish", upstreamDone.await(5, TimeUnit.SECONDS))
            relay.close()
            assertTrue(failures.isEmpty())
        }
    }

    @Test
    fun `resume forwards the saved history after a transient writer conflict`() {
        val workspace = Files.createTempDirectory("relay-ai-chat-resume")
        val cwd = JsonPrimitive(workspace.toString())
        val metadata = """{"id":"thread","originator":"JetBrains.IntelliJ IDEA","source":"vscode","cwd":$cwd}"""
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { appServer ->
            val upstream = CompletableFuture.runAsync {
                appServer.accept().use { socket ->
                    socket.soTimeout = 5000
                    val request = readHeaders(socket.getInputStream())
                    val key = request.headers.getValue("sec-websocket-key")
                    socket.getOutputStream().write(upgradeResponse(key).encodeToByteArray())
                    socket.getOutputStream().flush()
                    assertEquals("initialize", readJson(socket).stringAt("method"))
                    sendJson(socket, """{"id":1,"result":{}}""")

                    val probe = readJson(socket)
                    assertEquals("thread/read", probe.stringAt("method"))
                    assertEquals("thread", probe.objectAt("params")?.stringAt("threadId"))
                    sendJson(socket, """{"id":${probe["id"]},"result":{"thread":$metadata}}""")

                    val resume = readJson(socket)
                    assertEquals(JsonPrimitive(2), resume["id"])
                    assertEquals("thread/resume", resume.stringAt("method"))
                    assertEquals("thread", resume.objectAt("params")?.stringAt("threadId"))
                    sendJson(socket, """{"id":2,"error":{"code":-32600,"message":"thread thread already has an active writer"}}""")
                    assertEquals(resume, readJson(socket))
                    val savedThread = """{"id":"thread","originator":"JetBrains.IntelliJ IDEA","source":"vscode","turns":[{"id":"previous-turn"}]}"""
                    sendJson(socket, """{"id":2,"result":{"thread":$savedThread,"cwd":$cwd,"model":"gpt-test","sandbox":{"type":"readOnly","networkAccess":false},"approvalPolicy":"never","approvalsReviewer":"user"}}""")
                    val list = readJson(socket)
                    assertEquals("thread/list", list.stringAt("method"))
                    assertEquals("thread", list.objectAt("params")?.stringAt("ancestorThreadId"))
                    sendJson(socket, """{"id":${list["id"]},"result":{"data":[{"id":"child","parentThreadId":"thread","status":{"type":"active"}}]}}""")
                    sendJson(socket, """{"method":"thread/status/changed","params":{"threadId":"unrelated","status":{"type":"active"}}}""")
                    assertEquals("model/list", readJson(socket).stringAt("method"))
                    sendJson(socket, """{"method":"thread/closed","params":{"threadId":"thread"}}""")
                    assertEquals(0x8, readTestFrame(socket.getInputStream()).opcode)
                }
            }
            val mode = CodexModeController()
            WebSocketRelay(
                appServer.localPort, "remote-token", "app-token", workspace.resolve("relay-failed"),
                onClosed = {}, modeController = mode, workspaceRoot = workspace,
            ).use { relay ->
                relay.start()
                Socket("127.0.0.1", relay.endpoint.substringAfterLast(':').toInt()).use { remote ->
                    remote.soTimeout = 5000
                    val key = Base64.getEncoder().encodeToString(ByteArray(16))
                    remote.getOutputStream().write(
                        "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\nAuthorization: Bearer remote-token\r\n\r\n".encodeToByteArray(),
                    )
                    remote.getOutputStream().flush()
                    assertTrue(readHeaders(remote.getInputStream()).startLine.startsWith("HTTP/1.1 101"))
                    sendJson(remote, """{"id":1,"method":"initialize","params":{}}""", masked = true)
                    assertEquals(JsonPrimitive(1), readJson(remote)["id"])
                    sendJson(remote, """{"id":2,"method":"thread/resume","params":{"threadId":"thread"}}""", masked = true)
                    val response = readJson(remote)
                    assertEquals(JsonPrimitive(2), response["id"])
                    val history = requireNotNull(response.objectAt("result")?.objectAt("thread")?.get("turns")).jsonArray
                    assertEquals("previous-turn", history.single().jsonObject.stringAt("id"))
                    assertEquals(CodexMode.PLAN, mode.snapshot().mode)
                    assertEquals("thread/status/changed", readJson(remote).stringAt("method"))
                    assertEquals("child", relay.subagents.view().rows.single().id)
                    sendJson(remote, """{"id":3,"method":"model/list","params":{}}""", masked = true)
                    assertEquals("thread/closed", readJson(remote).stringAt("method"))
                    assertTrue(relay.subagents.view().rows.isEmpty())
                    writeFrame(remote.getOutputStream(), true, byteArrayOf(), opcode = 0x8)
                }
                upstream.get(5, TimeUnit.SECONDS)
            }
        }
    }

    @Test
    fun `IDEA prompt metadata stays out of the stock terminal stream and history`() {
        val workspace = Files.createTempDirectory("relay-idea-prompt")
        val tag = "<ai_code_next_prompt>Continue privately</ai_code_next_prompt>"
        val example = "Keep this example:\n```xml\n$tag\n```\n"
        val answer = "Visible answer.\n"
        fun agent(text: String) = """{"type":"agentMessage","id":"answer","phase":"final_answer","text":${JsonPrimitive(text)}}"""
        fun turn(text: String) = """{"id":"turn","status":"completed","items":[${agent(text)}]}"""
        fun event(method: String, data: String) =
            """{"method":"$method","params":{"threadId":"thread","turnId":"turn",$data}}"""

        val forwardedHistory = LinkedBlockingQueue<String>()
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { appServer ->
            val relay = WebSocketRelay(
                appServer.localPort, "remote-token", "app-token", workspace.resolve("relay-failed"),
                onClosed = {}, modeController = CodexModeController(), workspaceRoot = workspace, ideaPromptEnabled = true,
            )
            val connected = CompletableFuture<Socket>()
            val upstream = CompletableFuture.runAsync {
                appServer.accept().use { socket ->
                    socket.soTimeout = 10000
                    val key = readHeaders(socket.getInputStream()).headers.getValue("sec-websocket-key")
                    socket.getOutputStream().write(upgradeResponse(key).encodeToByteArray())
                    socket.getOutputStream().flush()
                    connected.complete(socket)
                    repeat(3) { forwardedHistory.add(checkNotNull(readJson(socket).stringAt("method"))) }
                    socket.getInputStream().read()
                }
            }
            relay.use {
                relay.start()
                Socket("127.0.0.1", relay.endpoint.substringAfterLast(':').toInt()).use { terminal ->
                    terminal.soTimeout = 5000
                    terminal.getOutputStream().write(
                        "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\nAuthorization: Bearer remote-token\r\n\r\n".encodeToByteArray(),
                    )
                    assertTrue(readHeaders(terminal.getInputStream()).startLine.startsWith("HTTP/1.1 101"))
                    val server = connected.get(5, TimeUnit.SECONDS)
                    fun sendDelta(delta: String) =
                        sendJson(server, event("item/agentMessage/delta", """"itemId":"answer","delta":${JsonPrimitive(delta)}"""))
                    for (visible in listOf("Visible answer.", "\n")) {
                        sendDelta(visible)
                        assertEquals(visible, readJson(terminal).objectAt("params")?.get("delta")?.jsonPrimitive?.content)
                    }
                    sendDelta("<ai_code_")
                    sendDelta("next_prompt>Continue")
                    sendJson(server, """{"method":"account/updated","params":{"authMode":"chatgpt"}}""")
                    assertEquals("account/updated", readJson(terminal).stringAt("method"))
                    sendDelta(" privately</ai_code_next_prompt>")
                    sendJson(server, event("item/completed", """"item":${agent(answer + tag)}"""))
                    val completion = readJson(terminal)
                    assertEquals("item/completed", completion.stringAt("method"))
                    assertEquals(answer, completion.objectAt("params")?.objectAt("item")?.stringAt("text"))

                    for (literal in listOf("Keep this example:\n```xml\n", "$tag\n", "```\nKeep this too.\n")) {
                        sendDelta(literal)
                        assertEquals(literal, readJson(terminal).objectAt("params")?.get("delta")?.jsonPrimitive?.content)
                    }
                    sendJson(server, event("item/completed", """"item":${agent(example)}"""))
                    assertEquals(example, readJson(terminal).objectAt("params")?.objectAt("item")?.stringAt("text"))

                    val quotedSyntax = "The literal tag is `<proposed_plan>`.\n```xml``` is inline code.\n"
                    sendJson(server, event("item/completed", """"item":${agent(quotedSyntax + tag)}"""))
                    assertEquals(quotedSyntax, readJson(terminal).objectAt("params")?.objectAt("item")?.stringAt("text"))
                    sendJson(server, event("turn/completed", """"turn":${turn(answer + tag)}"""))
                    val completed = readJson(terminal).objectAt("params")?.objectAt("turn")
                    assertEquals(answer, completed?.get("items")?.jsonArray?.single()?.jsonObject?.stringAt("text"))

                    sendJson(terminal, """{"id":21,"method":"thread/turns/list","params":{"threadId":"thread"}}""", masked = true)
                    assertEquals("thread/turns/list", forwardedHistory.poll(5, TimeUnit.SECONDS))
                    sendJson(server, """{"id":21,"result":{"data":[${turn(answer + tag)}],"nextCursor":"keep"}}""")
                    val page = readJson(terminal).objectAt("result")
                    assertEquals("keep", page?.stringAt("nextCursor"))
                    assertEquals(answer, page?.get("data")?.jsonArray?.single()?.jsonObject
                        ?.get("items")?.jsonArray?.single()?.jsonObject?.stringAt("text"))

                    sendJson(terminal, """{"id":22,"method":"thread/items/list","params":{"threadId":"thread"}}""", masked = true)
                    assertEquals("thread/items/list", forwardedHistory.poll(5, TimeUnit.SECONDS))
                    sendJson(server, """{"id":22,"result":{"data":[{"turnId":"turn","item":${agent(answer + tag)}},{"turnId":"turn","item":${agent(example)}}]}}""")
                    val items = readJson(terminal).objectAt("result")?.get("data")?.jsonArray
                    assertEquals(listOf(answer, example), items?.map { it.jsonObject.objectAt("item")?.stringAt("text") })

                    sendJson(terminal, """{"id":23,"method":"thread/read","params":{"threadId":"thread","includeTurns":true}}""", masked = true)
                    assertEquals("thread/read", forwardedHistory.poll(5, TimeUnit.SECONDS))
                    sendJson(server, """{"id":23,"result":{"thread":{"id":"thread","turns":[${turn(answer + tag)}]}}}""")
                    val thread = readJson(terminal).objectAt("result")?.objectAt("thread")
                    assertEquals(answer, thread?.get("turns")?.jsonArray?.single()?.jsonObject
                        ?.get("items")?.jsonArray?.single()?.jsonObject?.stringAt("text"))
                }
            }
            upstream.get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `reassembles fragmented app-server text before intercepting approval`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { appServer ->
            val upstreamDone = CountDownLatch(1)
            val failures = mutableListOf<Throwable>()
            val relayFailures = mutableListOf<Throwable>()
            val appThread = Thread {
                runCatching {
                    appServer.accept().use { socket ->
                        val request = readHeaders(socket.getInputStream())
                        val key = request.headers.getValue("sec-websocket-key")
                        socket.getOutputStream().write(upgradeResponse(key).encodeToByteArray())
                        socket.getOutputStream().flush()

                        val started = """{"jsonrpc":"2.0","method":"item/started","params":{"threadId":"thread","turnId":"turn","item":{"id":"item","type":"fileChange","changes":[{"path":"file.txt","kind":"update","diff":"@@ -1,1 +1,1 @@\n-before\n+after"}]}}}""".encodeToByteArray()
                        val startedSplit = started.size / 2
                        writeFrame(socket.getOutputStream(), false, started.copyOfRange(0, startedSplit), fin = false)
                        writeFrame(socket.getOutputStream(), false, started.copyOfRange(startedSplit, started.size), opcode = 0x0)

                        val approval = """{"jsonrpc":"2.0","id":11,"method":"item/fileChange/requestApproval","params":{"threadId":"thread","turnId":"turn","itemId":"item"}}""".encodeToByteArray()
                        val approvalSplit = approval.size / 2
                        writeFrame(socket.getOutputStream(), false, approval.copyOfRange(0, approvalSplit), fin = false)
                        writeFrame(socket.getOutputStream(), false, approval.copyOfRange(approvalSplit, approval.size), opcode = 0x0)

                        val response = Json.parseToJsonElement(readFrame(socket.getInputStream()).decodeToString()).jsonObject
                        assertEquals("11", response["id"]?.jsonPrimitive?.content)
                        assertEquals("decline", response["result"]?.jsonObject?.get("decision")?.jsonPrimitive?.content)
                        writeFrame(socket.getOutputStream(), false, """{"jsonrpc":"2.0","method":"thread/status/changed","params":{}}""".encodeToByteArray())
                        writeFrame(socket.getOutputStream(), false, byteArrayOf(), opcode = 0x8)
                        assertEquals(0x8, readTestFrame(socket.getInputStream()).opcode)
                    }
                }.onFailure { failures += it }
                upstreamDone.countDown()
            }
            appThread.start()

            val relay = WebSocketRelay(
                appServer.localPort,
                "remote-token",
                "app-token",
                java.nio.file.Files.createTempDirectory("relay-fragment-test").resolve("relay-failed"),
                onClosed = {},
                failureObserver = { relayFailures += it },
            )
            relay.start()
            Socket("127.0.0.1", relay.endpoint.substringAfterLast(':').toInt()).use { remote ->
                val key = Base64.getEncoder().encodeToString(ByteArray(16) { it.toByte() })
                remote.getOutputStream().write(
                    "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\nAuthorization: Bearer remote-token\r\n\r\n".encodeToByteArray(),
                )
                remote.getOutputStream().flush()
                assertTrue(readHeaders(remote.getInputStream()).startLine.startsWith("HTTP/1.1 101"))
                val started = Json.parseToJsonElement(readFrame(remote.getInputStream()).decodeToString()).jsonObject
                assertEquals("item/started", started["method"]?.jsonPrimitive?.content)
                val status = Json.parseToJsonElement(readFrame(remote.getInputStream()).decodeToString()).jsonObject
                assertEquals("thread/status/changed", status["method"]?.jsonPrimitive?.content)
                assertEquals(0x8, readTestFrame(remote.getInputStream()).opcode)
                writeFrame(remote.getOutputStream(), true, byteArrayOf(), opcode = 0x8)
            }
            assertTrue("fake app-server did not finish", upstreamDone.await(5, TimeUnit.SECONDS))
            relay.close()
            assertTrue(failures.isEmpty())
            assertTrue(relayFailures.isEmpty())
        }
    }

    @Test
    fun `marks a pre-ready upstream fault so the shell can report it`() {
        val unusedPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val marker = java.nio.file.Files.createTempDirectory("relay-fault").resolve("relay-failed")
        val relay = WebSocketRelay(
            unusedPort,
            "remote-token",
            "app-token",
            marker,
            onClosed = {},
        )
        relay.start()
        Socket("127.0.0.1", relay.endpoint.substringAfterLast(':').toInt()).use { remote ->
            remote.getOutputStream().write(
                "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\nAuthorization: Bearer remote-token\r\n\r\n".encodeToByteArray(),
            )
            remote.getOutputStream().flush()
        }
        repeat(50) {
            if (java.nio.file.Files.exists(marker)) return@repeat
            Thread.sleep(20)
        }
        relay.close()
        assertTrue(java.nio.file.Files.exists(marker))
    }

    @Test
    fun `authenticated TUI can exit at a frame boundary without a relay failure`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { appServer ->
            val forwarded = CountDownLatch(1)
            val disconnected = CountDownLatch(1)
            val state = java.nio.file.Files.createTempDirectory("relay-tui-exit-")
            val marker = state.resolve("relay-failed")
            val relay = WebSocketRelay(appServer.localPort, "remote-token", "app-token", marker, onClosed = disconnected::countDown)
            val appThread = Thread {
                appServer.accept().use { socket ->
                    socket.soTimeout = 4000
                    val request = readHeaders(socket.getInputStream())
                    socket.getOutputStream().write(upgradeResponse(request.headers.getValue("sec-websocket-key")).encodeToByteArray())
                    socket.getOutputStream().flush()
                    if (readJson(socket)["method"]?.jsonPrimitive?.content == "model/list") forwarded.countDown()
                    socket.getInputStream().read()
                }
            }.apply { isDaemon = true; start() }
            try {
                relay.start()
                Socket("127.0.0.1", relay.endpoint.substringAfterLast(':').toInt()).use { remote ->
                    remote.soTimeout = 4000
                    val key = Base64.getEncoder().encodeToString(ByteArray(16))
                    remote.getOutputStream().write(
                        "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\nAuthorization: Bearer remote-token\r\n\r\n".encodeToByteArray(),
                    )
                    remote.getOutputStream().flush()
                    assertTrue(readHeaders(remote.getInputStream()).startLine.startsWith("HTTP/1.1 101"))
                    sendJson(remote, """{"id":1,"method":"model/list","params":{}}""", masked = true)
                    assertTrue("app server did not receive the forwarded message", forwarded.await(4, TimeUnit.SECONDS))
                    remote.shutdownOutput()
                    assertTrue("relay did not close after the regular TUI exit", disconnected.await(4, TimeUnit.SECONDS))
                    assertTrue(java.nio.file.Files.notExists(marker))
                }
            } finally {
                relay.close()
                appThread.join(4000)
                state.toFile().deleteRecursively()
            }
        }
    }

    private data class HeaderBlock(val startLine: String, val headers: Map<String, String>)

    private fun readHeaders(input: InputStream): HeaderBlock {
        val bytes = StringBuilder()
        while (!bytes.endsWith("\r\n\r\n")) bytes.append(input.read().toChar())
        val lines = bytes.toString().split("\r\n")
        return HeaderBlock(lines.first(), lines.drop(1).mapNotNull { line ->
            line.substringBefore(':', "").takeIf { it.isNotEmpty() }?.lowercase()?.let { it to line.substringAfter(':').trim() }
        }.toMap())
    }

    private fun upgradeResponse(key: String): String = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${accept(key)}\r\n\r\n"

    private fun accept(key: String): String = Base64.getEncoder().encodeToString(
        MessageDigest.getInstance("SHA-1").digest("${key}258EAFA5-E914-47DA-95CA-C5AB0DC85B11".encodeToByteArray()),
    )

    private fun writeFrame(
        output: OutputStream,
        masked: Boolean,
        payload: ByteArray,
        fin: Boolean = true,
        opcode: Int = 0x1,
    ) {
        output.write((if (fin) 0x80 else 0) or opcode)
        val maskBit = if (masked) 0x80 else 0
        if (payload.size < 126) {
            output.write(maskBit or payload.size)
        } else if (payload.size <= 0xFFFF) {
            output.write(maskBit or 126)
            output.write(payload.size ushr 8)
            output.write(payload.size)
        } else {
            output.write(maskBit or 127)
            for (shift in 56 downTo 0 step 8) output.write((payload.size.toLong() ushr shift).toInt())
        }
        if (masked) {
            val key = byteArrayOf(1, 2, 3, 4)
            output.write(key)
            output.write(ByteArray(payload.size) { index -> (payload[index].toInt() xor key[index % 4].toInt()).toByte() })
        } else output.write(payload)
        output.flush()
    }

    private data class TestFrame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    private fun readFrame(input: InputStream): ByteArray = readTestFrame(input).payload

    private fun readJson(socket: Socket) = Json.parseToJsonElement(readFrame(socket.getInputStream()).decodeToString()).jsonObject

    private fun sendJson(socket: Socket, message: String, masked: Boolean = false) =
        writeFrame(socket.getOutputStream(), masked, message.encodeToByteArray())

    private fun readTestFrame(input: InputStream): TestFrame {
        val first = input.read()
        check(first >= 0)
        val lengthFlag = input.read()
        val masked = lengthFlag and 0x80 != 0
        val longLength = when (val shortLength = lengthFlag and 0x7F) {
            126 -> ((input.read() shl 8) or input.read()).toLong()
            127 -> (0 until 8).fold(0L) { value, _ -> (value shl 8) or input.read().toLong() }
            else -> shortLength.toLong()
        }
        check(longLength <= Int.MAX_VALUE)
        val length = longLength.toInt()
        val key = if (masked) ByteArray(4).also { input.readNBytes(it, 0, 4) } else null
        val payload = ByteArray(length).also { bytes ->
            input.readNBytes(bytes, 0, length)
            if (key != null) bytes.indices.forEach { bytes[it] = (bytes[it].toInt() xor key[it % 4].toInt()).toByte() }
        }
        return TestFrame(first and 0x80 != 0, first and 0x0F, payload)
    }

    private companion object {
        const val THREAD_RESPONSE = """{"id":2,"result":{"thread":{"id":"thread"},"model":"model","sandbox":{"type":"readOnly","networkAccess":false},"approvalPolicy":"never","approvalsReviewer":"user"}}"""
        const val TURN_START = """{"id":3,"method":"turn/start","params":{"threadId":"thread","input":[]}}"""
        const val TURN_RESPONSE = """{"id":3,"result":{"turn":{"id":"turn","status":"inProgress"}}}"""
    }
}

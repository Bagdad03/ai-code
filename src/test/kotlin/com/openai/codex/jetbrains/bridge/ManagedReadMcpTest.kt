package com.openai.codex.jetbrains.bridge

import com.openai.codex.jetbrains.settings.SystemGitLabSettings
import com.openai.codex.jetbrains.terminal.CodexAccountProfile

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ManagedReadMcpTest {
    private val http = HttpClient.newHttpClient()
    private val token = "local-test-token"
    private val lease = AtomicReference<ReviewLease>()
    private val calls = AtomicInteger()

    @Test
    fun `only this tab can discover and call its read-only Git tool during an active turn`() {
        server().use { mcp ->
            server("another-tab-token").use { other ->
                assertEquals("127.0.0.1", URI(mcp.endpoint).host)
                assertEquals(401, send(mcp, LIST, null).statusCode())
                assertEquals(401, send(other, LIST).statusCode())
                assertEquals(403, http.send(request(mcp, LIST).header("Origin", "https://example.com").build(), HttpResponse.BodyHandlers.ofString()).statusCode())
                assertEquals("2025-03-26", result(send(mcp, INIT)).stringAt("protocolVersion"))
                val badVersion = request(mcp, LIST).header("MCP-Protocol-Version", "unsupported").build()
                assertEquals(400, http.send(badVersion, HttpResponse.BodyHandlers.ofString()).statusCode())
                val tool = result(send(mcp, LIST))["tools"]!!.jsonArray.single().jsonObject
                assertEquals("read_git_status", tool.stringAt("name"))
                assertEquals("true", tool.objectAt("annotations")?.get("readOnlyHint").toString())
                assertEquals("true", result(send(mcp, CALL))["isError"].toString())
                assertEquals(0, calls.get())
                lease.set(ReviewLease())
                assertEquals("true", result(send(mcp, CALL.replace("tab-thread", "other-thread")))["isError"].toString())
                assertEquals("true", result(send(mcp, CALL.replace("active-turn", "finished-turn")))["isError"].toString())
                assertEquals(0, calls.get())
                assertEquals("false", result(send(mcp, CALL))["isError"].toString())
                assertEquals("## topic", result(send(mcp, CALL))["content"]!!.jsonArray.single().jsonObject.stringAt("text"))
                assertEquals("true", result(send(mcp, CALL.replace("read_git_status", "read_gitlab")))["isError"].toString())
                assertEquals("true", result(send(mcp, CALL.replace("\"arguments\":{}", "\"arguments\":{\"path\":\"other\"}")))["isError"].toString())
                assertEquals(2, calls.get())
            }
            assertThrows(java.io.IOException::class.java) { sendToClosedTab(mcp, LIST) }
        }
    }

    @Test
    fun `cancelled turn cannot return status after a new turn starts`() {
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val original = ReviewLease()
        lease.set(original)
        ManagedReadMcp(token, ::activeLease) { pending ->
            started.countDown()
            assertTrue(finish.await(5, TimeUnit.SECONDS))
            assertFalse(pending())
            GitReadResult(true, "old-turn-result")
        }.use { mcp ->
            mcp.start()
            val response = http.sendAsync(request(mcp, CALL).build(), HttpResponse.BodyHandlers.ofString())
            assertTrue(started.await(5, TimeUnit.SECONDS))
            original.cancel()
            lease.set(ReviewLease())
            finish.countDown()
            val answer = response.get(5, TimeUnit.SECONDS)
            assertEquals("true", result(answer)["isError"].toString())
            assertFalse(answer.body().contains("old-turn-result"))
        }
    }

    @Test
    fun gitLabReadRejectsOtherTab() {
        lease.set(ReviewLease())
        val url = "https://git.example.com/team/project/-/merge_requests/12"
        val gitLab = OfficialGitLabRead(
            resolve = { supplied, _ -> supplied?.let(GitLabTarget::fromMergeRequestUrl) },
            settings = SystemGitLabSettings(),
            profile = CodexAccountProfile.PRIMARY,
            presenter = HttpsReadPresenter { _, _, _ -> error("First read should only require one confirmation") },
            firstReadPresenter = HttpsReadPresenter { _, _, approve -> approve(true) },
            fetch = { _, _ ->
                calls.incrementAndGet()
                GitReadResult(true, "test merge request")
            },
        )
        ManagedReadMcp(token, ::activeLease, gitLab) { error("Expected GitLab") }.use { mcp ->
            mcp.start()
            val tool = result(send(mcp, LIST))["tools"]!!.jsonArray.last().jsonObject
            assertEquals("read_gitlab", tool.stringAt("name"))
            val body = CALL.replace("read_git_status", "read_gitlab")
                .replace("\"arguments\":{}", "\"arguments\":{\"mrUrl\":\"$url\"}")
            assertEquals(401, send(mcp, body, "another-tab-token").statusCode())
            assertEquals("true", result(send(mcp, body.replace("tab-thread", "other-thread")))["isError"].toString())
            assertEquals("true", result(send(mcp, body.replace("active-turn", "other-turn")))["isError"].toString())
            assertEquals("true", result(send(mcp, body.replace("\"mrUrl\"", "\"host\"")))["isError"].toString())
            assertEquals(0, calls.get())
            assertEquals("false", result(send(mcp, body))["isError"].toString())
            assertEquals(1, calls.get())
        }
    }

    @Test
    fun `diff uses the active review target and accepts only literal paths in the selected root`() {
        val target = GitReviewTarget(JsonObject(mapOf("type" to JsonPrimitive("baseBranch"), "branch" to JsonPrimitive("main"))))
        val reviewLease = ReviewLease()
        val scope = AtomicReference(LocalGitReadTurn(reviewLease, target))
        val query = AtomicReference<GitDiffQuery>()
        ManagedReadMcp(
            token,
            activeTurn = { null },
            activeGitTurn = { key -> scope.get().takeIf { key == TurnKey("worker-thread", "review-turn") && reviewLease.isActive } },
            readGitDiff = { selected, request, pending ->
                assertEquals(target, selected)
                assertTrue(pending())
                query.set(request)
                GitReadResult(true, "review patch")
            },
            readGitStatus = { GitReadResult(true, "## topic") },
        ).use { mcp ->
            mcp.start()
            val diff = CALL.replace("read_git_status", "read_git_diff")
            val review = diff.replace("tab-thread", "worker-thread").replace("active-turn", "review-turn")
            assertEquals("true", result(send(mcp, diff))["isError"].toString())
            val outside = review.replace("\"arguments\":{}", "\"arguments\":{\"path\":\"../other.txt\"}")
            assertEquals("true", result(send(mcp, outside))["isError"].toString())
            val named = review.replace("\"arguments\":{}", "\"arguments\":{\"path\":\"dir/file.txt\",\"namesOnly\":true}")
            assertEquals("false", result(send(mcp, named))["isError"].toString())
            assertEquals(GitDiffQuery("dir/file.txt", namesOnly = true), query.get())
            val base = "ab".repeat(20)
            val baseRead = named.replace("\"namesOnly\":true", "\"namesOnly\":true,\"mergeBase\":\"$base\"")
            assertEquals("false", result(send(mcp, baseRead))["isError"].toString())
            assertEquals(GitDiffQuery("dir/file.txt", namesOnly = true, mergeBase = base), query.get())
            assertEquals("true", result(send(mcp, baseRead.replace(base, "HEAD")))["isError"].toString())
            val paired = review.replace("\"arguments\":{}", "\"arguments\":{\"paths\":[\"old [file].txt\",\"new [file].txt\"]}")
            assertEquals("false", result(send(mcp, paired))["isError"].toString())
            assertEquals(GitDiffQuery(paths = listOf("old [file].txt", "new [file].txt")), query.get())
            val mixed = paired.replace("\"paths\":", "\"path\":\"file.txt\",\"paths\":")
            assertEquals("true", result(send(mcp, mixed))["isError"].toString())
            assertEquals("true", result(send(mcp, paired.replace("new [file].txt", "../outside.txt")))["isError"].toString())
            scope.set(LocalGitReadTurn(reviewLease, null))
            assertEquals("true", result(send(mcp, review))["isError"].toString())
            reviewLease.cancel()
            assertEquals("true", result(send(mcp, named))["isError"].toString())
        }
    }

    private fun activeLease(key: TurnKey) = lease.get()
        ?.takeIf { key == TurnKey("tab-thread", "active-turn") }
        ?.let { ActiveReadTurn(CodexMode.MANUAL, it, it::commitIfActive) }

    private fun server(secret: String = token) = ManagedReadMcp(secret, ::activeLease) {
        calls.incrementAndGet()
        GitReadResult(true, "## topic")
    }.also { it.start() }

    private fun result(response: HttpResponse<String>): JsonObject {
        assertEquals(response.body(), 200, response.statusCode())
        return Json.parseToJsonElement(response.body()).jsonObject.objectAt("result")!!
    }

    private fun sendToClosedTab(mcp: ManagedReadMcp, body: String): HttpResponse<String> {
        mcp.close()
        return send(mcp, body)
    }

    private fun send(mcp: ManagedReadMcp, body: String, secret: String? = token): HttpResponse<String> =
        http.send(request(mcp, body, secret).build(), HttpResponse.BodyHandlers.ofString())

    private fun request(mcp: ManagedReadMcp, body: String, secret: String? = token) =
        HttpRequest.newBuilder(URI(mcp.endpoint)).timeout(Duration.ofSeconds(5))
            .header("Accept", "application/json, text/event-stream")
            .header("Content-Type", "application/json")
            .apply { secret?.let { header("Authorization", "Bearer $it") } }
            .POST(HttpRequest.BodyPublishers.ofString(body))

    private companion object {
        const val INIT = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"test","version":"1"}}}"""
        const val LIST = """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}"""
        const val CALL = """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"read_git_status","arguments":{},"_meta":{"threadId":"tab-thread","x-codex-turn-metadata":{"turn_id":"active-turn"}}}}"""
    }
}

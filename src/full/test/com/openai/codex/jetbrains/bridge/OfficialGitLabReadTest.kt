package com.openai.codex.jetbrains.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class OfficialGitLabReadTest {
    @get:Rule val temporary = TemporaryFolder()

    private val url = "https://git.example.com/team/project/-/merge_requests/12"
    private val target = checkNotNull(GitLabTarget.fromMergeRequestUrl(url))

    private fun reader(
        request: (List<String>, Map<String, String>, ReadBudget) -> GlabOutput,
    ): GlabGitLabRead {
        val worktree = temporary.newFolder("repo").toPath()
        val config = temporary.newFolder("login")
        config.resolve("config.yml").writeText("""{"hosts":{"git.example.com":{"token":"fixture-token"}}}""")
        return GlabGitLabRead(
            worktree,
            mapOf("GLAB_CONFIG_DIR" to config.absolutePath, "GITLAB_TOKEN" to "ambient-token", "GITLAB_HOST" to "other.example.com"),
            executable = { Path.of("glab") },
        ) { _, directory, args, env, budget ->
            when (args.firstOrNull()) {
                "version" -> {
                    directory.resolve("aliases.yml").toFile().writeText("{}")
                    directory.resolve("config.lock").toFile().createNewFile()
                    GlabOutput(0, "glab 1.128.0", "")
                }
                "api" -> request(args, env, budget)
                else -> error("Unexpected glab command")
            }
        }
    }

    @Test
    fun `the glab tunnel rejects redirects outside the approved HTTPS origin`() {
        val attempts = AtomicInteger()
        GlabOriginProxy("git.example.com") { _, host ->
            assertEquals("git.example.com", host)
            attempts.incrementAndGet()
            throw java.io.IOException("No test upstream")
        }.use { proxy ->
            fun status(request: String): String? = Socket().use { socket ->
                socket.soTimeout = 2_000
                socket.connect(InetSocketAddress("127.0.0.1", proxy.address.port), 2_000)
                socket.getOutputStream().write("$request HTTP/1.1\r\n\r\n".toByteArray())
                socket.getInputStream().bufferedReader().readLine()
            }
            assertEquals("HTTP/1.1 403 Forbidden", status("CONNECT other.example.com:443"))
            assertEquals("HTTP/1.1 403 Forbidden", status("CONNECT localhost:443"))
            assertEquals("HTTP/1.1 403 Forbidden", status("CONNECT git.example.com:8443"))
            assertEquals("HTTP/1.1 403 Forbidden", status("GET http://git.example.com/api"))
            assertEquals(0, attempts.get())
            assertEquals(null, status("CONNECT git.example.com:443"))
            assertEquals(1, attempts.get())
        }
    }

    @Test
    fun gitLabReadRejectsUnapprovedHost() {
        val read = OfficialGitLabRead(
            resolve = { _, _ -> target },
            hostAllowed = { it == "approved.example.com" },
            presenter = HttpsReadPresenter { _, _, _ -> error("Unapproved host requested confirmation") },
            fetch = { _, _ -> error("Unapproved host reached glab") },
        )
        for (mode in CodexMode.entries) {
            assertFalse(read.read(url, mode) { true }.success)
        }
    }

    @Test
    fun gitLabReadStopsOnTurnCancel() {
        val turn = ReviewLease()
        val read = OfficialGitLabRead(
            resolve = { _, _ -> target },
            hostAllowed = { true },
            presenter = HttpsReadPresenter { _, _, approve ->
                turn.cancel()
                approve(true)
            },
            fetch = { _, _ -> error("Cancelled read reached glab") },
        )
        val result = read.read(url, CodexMode.MANUAL) { turn.isActive }
        assertFalse(result.success)
        assertTrue(result.detail.contains("cancelled"))
    }

    @Test
    fun `IDEA approval is required outside Auto and a revoked host discards the result`() {
        var allowed = true
        var approvals = 0
        val read = OfficialGitLabRead(
            resolve = { _, _ -> target },
            hostAllowed = { allowed },
            presenter = HttpsReadPresenter { address, _, approve ->
                assertEquals(url, address)
                approvals++
                approve(true)
            },
            fetch = { _, pending ->
                assertTrue(pending())
                allowed = false
                assertFalse(pending())
                GitReadResult(true, "private data")
            },
        )
        for (mode in CodexMode.entries) {
            allowed = true
            val result = read.read(url, mode) { true }
            assertFalse(result.success)
            assertFalse(result.detail.contains("private data"))
        }
        assertEquals(CodexMode.entries.size - 1, approvals)
    }

    @Test
    fun `IDEA network policy prevents glab from starting`() {
        val restrictions = listOf(
            "ai_code_network_disabled" to "true",
            "CODEX_SANDBOX_NETWORK_DISABLED" to "1",
            "AI_CODE_GITLAB_PROXY_URL" to "http://proxy.example.com:8080",
        )
        for (restriction in restrictions) {
            val read = GlabGitLabRead(Path.of("."), mapOf(restriction), executable = { Path.of("glab") }) { _, _, _, _, _ ->
                error("Restricted IDEA process started glab")
            }
            assertFalse(read.read(target) { true }.success)
        }
    }

    @Test
    fun `an active GitLab read observes Stop and cannot deliver a result`() {
        val turn = ReviewLease()
        val started = CountDownLatch(1)
        val waiting = CompletableFuture<String>()
        val read = reader { _, _, budget ->
            started.countDown()
            budget.await(waiting)
            error("Cancelled glab read returned a result")
        }
        val result = FutureTask { read.read(target) { turn.isActive } }
        Thread.ofVirtual().start(result)
        assertTrue(started.await(5, TimeUnit.SECONDS))
        turn.cancel()
        val response = result.get(5, TimeUnit.SECONDS)
        assertFalse(response.success)
        assertTrue(response.detail.contains("cancelled"))
        assertTrue(waiting.isCancelled)
    }

    @Test
    fun gitLabReadReportsExpiredLogin() {
        val read = reader { _, _, _ ->
            GlabOutput(1, "", "glab: 401 Unauthorized (private response)")
        }
        val result = read.read(target) { true }
        assertFalse(result.success)
        assertTrue(result.detail.contains("glab auth login --hostname git.example.com"))
        assertFalse(result.detail.contains("private response"))
    }

    @Test
    fun `glab uses GET and reads the unresolved discussions on later pages`() {
        val calls = mutableListOf<String>()
        val read = reader { args, environment, _ ->
            assertEquals(listOf("api", "--method", "GET", "--hostname"), args.take(4))
            assertEquals("--", args[5])
            assertEquals("fixture-token", environment["GITLAB_TOKEN"])
            val path = args[6].also(calls::add)
            val resolved = """{"notes":[{"resolvable":true,"resolved":true,"body":"Resolved comment"}]}"""
            val unresolved = """{"notes":[{"resolvable":true,"resolved":false,"body":"Unresolved comment"},{"body":"Thread reply"}]}"""
            val payload = when {
                path.endsWith("/12") -> """{"iid":12,"title":"Merge request"}"""
                path.endsWith("&page=1") -> List(50) { resolved }.joinToString(",", "[", "]")
                path.endsWith("&page=2") -> "[$unresolved]"
                else -> error("Unexpected GitLab path")
            }
            GlabOutput(0, payload, "")
        }
        val result = read.read(target) { true }
        assertTrue(result.detail, result.success)
        assertEquals(3, calls.size)
        assertTrue(calls.first().startsWith("https://git.example.com/api/v4/projects/team%2Fproject/merge_requests/12"))
        assertTrue(result.detail.contains("Unresolved comment"))
        assertTrue(result.detail.contains("Thread reply"))
        assertFalse(result.detail.contains("Resolved comment"))
    }
}

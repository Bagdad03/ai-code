package com.openai.codex.jetbrains.bridge

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

class ManualGitReviewTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `editable review commit and push each need their own approval`() {
        val repo = repository()
        val source = repo.root.resolve("source.txt")
        val before = repo.git("rev-parse", "HEAD")
        val staged = repo.git("ls-files", "--stage", "--", "unrelated.txt")
        val originalIndex = Files.readAllBytes(repo.root.resolve(".git/index"))
        var apply = false
        var approveGit = false
        val confirmations = mutableListOf<GitConfirmation>()
        val manualGit = ManualGitCoordinator(repo.root, { confirmation, _, complete ->
            confirmations += confirmation
            complete(approveGit)
        }, Runnable::run)
        val diffs = OpenDiffCoordinator(
            OpenDiffValidator(repo.root, object : OpenDiffSnapshotStore {
                override fun read(path: Path): String = Files.readString(path)
            }),
            OpenDiffPresenter { _, complete ->
                complete(if (apply) OpenDiffCompletion.Apply("reviewer edit\n") else OpenDiffCompletion.Reject)
            },
            OpenDiffWriter { proposal, content -> Files.writeString(proposal.target, content); true },
            manualGit::rememberApplied,
        )
        fun reviewDiff(id: String): Boolean {
            var applied = false
            diffs.toolRequested(JsonPrimitive(id), json("""
                {"tool":"openDiff","threadId":"dialog","turnId":"edit-turn","callId":"$id","arguments":{
                 "operation":"update","oldPath":"source.txt","newPath":"source.txt",
                 "preimage":"before\n","content":"agent proposal\n"}}
            """)) { success, _ -> applied = success }
            return applied
        }

        assertFalse(reviewDiff("reject"))
        assertEquals("before\n", Files.readString(source))
        assertFalse(manualGit.request(commit("source.txt")))
        assertTrue(confirmations.isEmpty())
        apply = true
        assertTrue(reviewDiff("apply"))
        assertEquals("reviewer edit\n", Files.readString(source))

        assertFalse(manualGit.request(commit("source.txt")))
        assertEquals(GitConfirmation.Commit(repo.root.toRealPath(), "feature", listOf("source.txt"), "Reviewed change\n"),
            confirmations.single())
        assertArrayEquals(originalIndex, Files.readAllBytes(repo.root.resolve(".git/index")))
        assertEquals(before, repo.git("rev-parse", "HEAD"))
        assertEquals(before, repo.remoteTip())

        approveGit = true
        manualGit.request(commit("source.txt"), expectSuccess = true)
        val commit = repo.git("rev-parse", "HEAD")
        assertNotEquals(before, commit)
        assertEquals("Reviewed change", repo.git("log", "-1", "--format=%B"))
        assertEquals("source.txt", repo.git("diff-tree", "--no-commit-id", "--name-only", "-r", "HEAD"))
        assertEquals("reviewer edit", repo.git("show", "HEAD:source.txt"))
        assertEquals(staged, repo.git("ls-files", "--stage", "--", "unrelated.txt"))
        assertEquals("unrelated.txt", repo.git("diff", "--cached", "--name-only"))
        assertEquals(before, repo.remoteTip())

        val committedIndex = Files.readAllBytes(repo.root.resolve(".git/index"))
        approveGit = false
        assertFalse(manualGit.request(push))
        val prompt = confirmations.last() as GitConfirmation.Push
        assertEquals("origin", prompt.remote)
        assertEquals("feature", prompt.sourceBranch)
        assertEquals("refs/heads/feature", prompt.destinationRef)
        assertEquals(commit, prompt.commit)
        assertEquals(before, repo.remoteTip())
        assertArrayEquals(committedIndex, Files.readAllBytes(repo.root.resolve(".git/index")))
        assertEquals(commit, repo.git("rev-parse", "HEAD"))

        approveGit = true
        manualGit.request(push, expectSuccess = true)
        assertEquals(commit, repo.remoteTip())
        assertArrayEquals(committedIndex, Files.readAllBytes(repo.root.resolve(".git/index")))
    }

    @Test
    fun `a new file is recorded for commit after the writer publishes reviewed bytes`() {
        val repo = repository()
        val manualGit = ManualGitCoordinator(repo.root, { _, _, done -> done(true) }, Runnable::run)
        val writer = object : OpenDiffWriter {
            override fun apply(proposal: PreparedOpenDiff, reviewerContent: String): Boolean =
                error("The review must use the guarded write")

            override fun applyChecked(
                proposal: PreparedOpenDiff,
                reviewerContent: String,
                commit: (() -> Boolean) -> Boolean,
            ): Boolean {
                if (!commit {
                    Files.createFile(proposal.target)
                    true
                }) return false
                // IDEA can persist the document after the write action has finished.
                Files.writeString(proposal.target, reviewerContent)
                return true
            }
        }
        val diffs = OpenDiffCoordinator(
            OpenDiffValidator(repo.root, object : OpenDiffSnapshotStore {
                override fun read(path: Path): String = Files.readString(path)
            }),
            OpenDiffPresenter { _, complete -> complete(OpenDiffCompletion.Apply("reviewed content\n")) },
            writer,
            manualGit::rememberApplied,
        )
        var applied = false
        diffs.toolRequested(JsonPrimitive("add"), json("""
            {"tool":"openDiff","threadId":"dialog","turnId":"edit-turn","callId":"add","arguments":{
             "operation":"add","oldPath":"new.txt","newPath":"new.txt","preimage":"","content":"proposed content\n"}}
        """)) { success, _ -> applied = success }

        assertTrue(applied)
        assertEquals("reviewed content\n", Files.readString(repo.root.resolve("new.txt")))
        manualGit.request(commit("new.txt"), expectSuccess = true)
        assertEquals("reviewed content", repo.git("show", "HEAD:new.txt"))
    }

    @Test
    fun `rejects files that changed after Apply or were approved in another dialog`() {
        val repo = repository()
        val file = repo.root.resolve("source.txt")
        var prompts = 0
        val coordinator = ManualGitCoordinator(repo.root, { _, _, done -> prompts++; done(true) }, Runnable::run)
        Files.writeString(file, "reviewed\n")
        coordinator.rememberApplied("other", file, "reviewed\n")
        assertFalse(coordinator.request(commit("source.txt")))
        coordinator.rememberApplied("dialog", file, "reviewed\n")
        Files.writeString(file, "edited outside the review\n")
        assertFalse(coordinator.request(commit("source.txt")))
        assertFalse(coordinator.request(commit("unrelated.txt")))
        assertEquals(0, prompts)
    }

    @Test
    fun `commits a reviewed new file and refuses changes made while the confirmation is open`() {
        val repo = repository()
        val file = repo.root.resolve("new file.txt")
        var changeBeforeAccept = true
        val coordinator = ManualGitCoordinator(repo.root, { _, _, done ->
            if (changeBeforeAccept) Files.writeString(file, "unexpected\n")
            done(true)
        }, Runnable::run)
        Files.writeString(file, "reviewed new file\n")
        coordinator.rememberApplied("dialog", file, "reviewed new file\n")
        val before = repo.git("rev-parse", "HEAD")
        val index = Files.readAllBytes(repo.root.resolve(".git/index"))
        assertFalse(coordinator.request(commit("new file.txt")))
        assertEquals(before, repo.git("rev-parse", "HEAD"))
        assertArrayEquals(index, Files.readAllBytes(repo.root.resolve(".git/index")))

        changeBeforeAccept = false
        Files.writeString(file, "reviewed new file\n")
        coordinator.request(commit("new file.txt"), expectSuccess = true)
        assertEquals("reviewed new file", repo.git("show", "HEAD:new file.txt"))
        assertEquals("unrelated.txt", repo.git("diff", "--cached", "--name-only"))
    }

    @Test
    fun `a reviewed path cannot replace a different tracked file or a staged directory`() {
        val repo = repository()
        val source = repo.root.resolve("source.txt")
        Files.delete(source)
        Files.createDirectory(source)
        val nested = Files.writeString(source.resolve("nested.txt"), "reviewed\n")
        val staged = Files.createDirectory(repo.root.resolve("staged"))
        Files.writeString(staged.resolve("old.txt"), "staged separately\n")
        repo.git("add", "--", "staged/old.txt")
        Files.delete(staged.resolve("old.txt"))
        Files.delete(staged)
        Files.writeString(staged, "reviewed\n")
        val coordinator = ManualGitCoordinator(repo.root, { _, _, done -> done(true) }, Runnable::run)
        coordinator.rememberApplied("dialog", nested, "reviewed\n")
        coordinator.rememberApplied("dialog", staged, "reviewed\n")
        val before = repo.git("rev-parse", "HEAD")
        val index = Files.readAllBytes(repo.root.resolve(".git/index"))

        assertFalse(coordinator.request(commit("source.txt/nested.txt")))
        assertFalse(coordinator.request(commit("staged")))
        assertEquals(before, repo.git("rev-parse", "HEAD"))
        assertArrayEquals(index, Files.readAllBytes(repo.root.resolve(".git/index")))
    }

    @Test
    fun `refusing commit leaves a split index and its shared file untouched`() {
        val repo = repository()
        val file = Files.writeString(repo.root.resolve("source.txt"), "reviewed\n")
        repo.git("update-index", "--split-index")
        val shared = repo.root.resolve(repo.git("rev-parse", "--shared-index-path"))
        val index = Files.readAllBytes(repo.root.resolve(".git/index"))
        val oldTime = FileTime.from(Instant.parse("2025-01-01T00:00:00Z"))
        Files.setLastModifiedTime(shared, oldTime)
        var asked = false
        val coordinator = ManualGitCoordinator(repo.root, { _, _, done -> asked = true; done(false) }, Runnable::run)
        coordinator.rememberApplied("dialog", file, "reviewed\n")

        assertFalse(coordinator.request(commit("source.txt")))
        assertTrue(asked)
        assertEquals(oldTime, Files.getLastModifiedTime(shared))
        assertArrayEquals(index, Files.readAllBytes(repo.root.resolve(".git/index")))
    }

    @Test
    fun `refusing push makes no request and accepting pushes to the pinned upstream over HTTP`() {
        val repo = repository()
        val file = Files.writeString(repo.root.resolve("source.txt"), "reviewed\n")
        repo.git("--git-dir", repo.remote.toString(), "config", "http.receivepack", "true")
        val requests = AtomicInteger()
        val http = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        http.createContext("/") { exchange ->
            requests.incrementAndGet()
            exchange.use { serveGit(it, repo.remote.parent) }
        }
        http.start()
        try {
            val endpoint = "http://127.0.0.1:${http.address.port}/${repo.remote.fileName}"
            repo.git("remote", "set-url", "--push", "origin", endpoint)
            var approve = true
            val coordinator = ManualGitCoordinator(repo.root, { confirmation, _, done ->
                if (confirmation is GitConfirmation.Push) assertEquals(endpoint, confirmation.endpoint)
                done(approve)
            }, Runnable::run)
            coordinator.rememberApplied("dialog", file, "reviewed\n")
            val remoteBefore = repo.remoteTip()
            coordinator.request(commit("source.txt"), expectSuccess = true)
            assertEquals(0, requests.get())

            approve = false
            assertFalse(coordinator.request(push))
            assertEquals(remoteBefore, repo.remoteTip())
            assertEquals(0, requests.get())

            approve = true
            coordinator.request(push, expectSuccess = true)
            assertEquals(repo.git("rev-parse", "HEAD"), repo.remoteTip())
            assertTrue(requests.get() > 0)
        } finally {
            http.stop(0)
        }
    }

    private fun serveGit(exchange: HttpExchange, repositories: Path) {
        val input = exchange.requestBody.readAllBytes()
        val backend = ProcessBuilder("git", "http-backend")
            .redirectError(ProcessBuilder.Redirect.INHERIT).apply {
                environment()["GIT_PROJECT_ROOT"] = repositories.toString()
                environment()["GIT_HTTP_EXPORT_ALL"] = "1"
                environment()["PATH_INFO"] = exchange.requestURI.path
                environment()["QUERY_STRING"] = exchange.requestURI.rawQuery.orEmpty()
                environment()["REQUEST_METHOD"] = exchange.requestMethod
                environment()["CONTENT_TYPE"] = exchange.requestHeaders.getFirst("Content-Type").orEmpty()
                environment()["CONTENT_LENGTH"] = input.size.toString()
                environment()["REMOTE_USER"] = "test"
            }.start()
        backend.outputStream.use { it.write(input) }
        val output = backend.inputStream.use { it.readAllBytes() }.toString(Charsets.ISO_8859_1)
        check(backend.waitFor() == 0)
        val boundary = output.indexOf("\r\n\r\n")
        check(boundary >= 0)
        var status = 200
        for (header in output.substring(0, boundary).split("\r\n")) {
            val (key, value) = header.split(':', limit = 2)
            if (key == "Status") status = value.trim().substringBefore(' ').toInt()
            else exchange.responseHeaders.add(key, value.trim())
        }
        val body = output.substring(boundary + 4).toByteArray(Charsets.ISO_8859_1)
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    private fun ManualGitCoordinator.request(payload: String, expectSuccess: Boolean = false): Boolean {
        var result: Boolean? = null
        var detail: String? = null
        toolRequested(json(payload), ReviewLease()) { success, message ->
            result = success
            detail = message
        }
        val success = checkNotNull(result) { detail.orEmpty() }
        if (expectSuccess) assertTrue(detail, success)
        return success
    }

    private fun commit(path: String) = """
        {"tool":"manualGit","threadId":"dialog","turnId":"git-turn","callId":"commit",
        "arguments":{"operation":"commit","files":["$path"],"message":"Reviewed change"}}
    """

    private val push = """
        {"tool":"manualGit","threadId":"dialog","turnId":"git-turn","callId":"push","arguments":{"operation":"push"}}
    """

    private fun json(raw: String) = Json.parseToJsonElement(raw).jsonObject

    private fun repository(): Repository {
        val repo = Repository(temp.newFolder("work").toPath(), temp.newFolder("remote=mirror.git").toPath())
        repo.git("init", "--initial-branch=feature")
        repo.git("init", "--bare", repo.remote.toString())
        repo.git("config", "user.name", "AI Code Test")
        repo.git("config", "user.email", "test@example.invalid")
        repo.git("config", "commit.gpgSign", "false")
        repo.git("config", "core.autocrlf", "false")
        Files.writeString(repo.root.resolve("source.txt"), "before\n")
        Files.writeString(repo.root.resolve("unrelated.txt"), "original\n")
        repo.git("add", "--", "source.txt", "unrelated.txt")
        repo.git("commit", "-m", "Initial")
        repo.git("remote", "add", "origin", repo.remote.toString())
        repo.git("push", "-u", "origin", "feature")
        Files.writeString(repo.root.resolve("unrelated.txt"), "staged separately\n")
        repo.git("add", "--", "unrelated.txt")
        return repo
    }

    private data class Repository(val root: Path, val remote: Path) {
        fun remoteTip() = git("--git-dir", remote.toString(), "rev-parse", "refs/heads/feature")

        fun git(vararg args: String): String {
            val process = ProcessBuilder(listOf("git") + args).directory(root.toFile()).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText().trimEnd() }
            check(process.waitFor() == 0) { "git ${args.first()} failed: $output" }
            return output
        }
    }
}

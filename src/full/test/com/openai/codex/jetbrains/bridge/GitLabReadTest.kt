package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class GitLabReadTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `canonicalizes a project-scoped merge request and round trips its trusted reply`() {
        val target = checkNotNull(GitLabTarget.fromMergeRequestUrl("https://GIT.EXAMPLE:443/Group/sub/Project/-/merge_requests/42"))

        assertEquals("https://git.example/Group/sub/Project/-/merge_requests/42", target.url)
        assertEquals("Group/sub/Project", target.projectPath)
        assertEquals(42L, target.iid)
        assertEquals(target, GitLabTarget.parseResolved(target.toJson()))
    }

    @Test
    fun `rejects ambiguous or credential-bearing merge request URLs`() {
        for (invalid in listOf(
            "http://git.example/group/project/-/merge_requests/42",
            "https://user:secret@git.example/group/project/-/merge_requests/42",
            "https://git.example:8443/group/project/-/merge_requests/42",
            "https://git.example/group/project/-/merge_requests/42?token=secret",
            "https://git.example/group/%2E%2E/project/-/merge_requests/42",
            "https://git.example/group/project/-/merge_requests/42/diffs",
        )) assertNull(invalid, GitLabTarget.fromMergeRequestUrl(invalid))
    }

    @Test
    fun `normalizes HTTPS scp and SSH project remotes to the same target`() {
        val https = "https://git.example/group/project.git"
        val target = checkNotNull(GitLabTarget.fromRemote(https, "feature/hello"))

        assertEquals("https://git.example/group/project", target.url)
        assertEquals(target, GitLabTarget.fromRemote("git@git.example:group/project.git", "feature/hello"))
        assertEquals(target, GitLabTarget.fromRemote("ssh://git@git.example:2222/group/project.git", "feature/hello"))
        assertEquals(target, GitLabTarget.parseResolved(target.toJson()))
        assertNull(GitLabTarget.parseResolved(buildJsonObject { put("url", target.url) }))
    }

    @Test
    fun `does not look up credentials when proxy or network policy disallows access`() {
        val target = sampleTarget()
        val proxy = "http://proxy.example:3128"
        val environments = listOf(
            emptyMap(),
            mapOf("AI_CODE_GITLAB_PROXY_URL" to "http://user:secret@proxy.example:3128"),
            mapOf("AI_CODE_GITLAB_PROXY_URL" to proxy, "CODEX_SANDBOX_NETWORK_DISABLED" to "1"),
            mapOf("AI_CODE_GITLAB_PROXY_URL" to proxy, "HTTPS_PROXY" to "http://127.0.0.1:9"),
        )
        for (environment in environments) {
            val result = GitLabRead(tokenForHost = { error("Unexpected credential lookup") }, environment = environment).read(target) { true }
            assertFalse(result.detail, result.success)
            assertFalse(result.detail, result.detail.contains("secret"))
        }
    }

    @Test
    fun `encodes branch and project and asks only for opened merge requests`() {
        val target = checkNotNull(GitLabTarget.fromRemote("git@git.example:group/project.git", "feature/plus+one"))
        val result = readGitLabTarget(target) { uri ->
            assertEquals("https://git.example/api/v4/projects/group%2Fproject/merge_requests?state=opened&scope=all&source_branch=feature%2Fplus%2Bone&per_page=50&page=1", uri.toASCIIString())
            Json.parseToJsonElement("""[{"iid":7,"title":"Improve imports"}]""")
        }

        assertTrue(result.detail, result.success)
        assertTrue(result.detail, result.detail.contains("https://git.example/group/project/-/merge_requests/7"))
        assertTrue(result.detail, result.detail.contains("Improve imports"))
    }

    @Test
    fun `renders only unresolved review discussions with their reply context`() {
        val result = readGitLabTarget(sampleTarget()) { uri ->
            Json.parseToJsonElement(if (uri.path.endsWith("/discussions")) {
                """[{"notes":[{"resolvable":true,"resolved":true,"body":"Closed live issue"}]},
                    {"notes":[{"resolvable":true,"resolved":false,"body":"Fix the nullable value","position":{"new_path":"src/Main.kt","new_line":11}},
                    {"body":"Follow-up context"}]}]"""
            } else {
                """{"iid":42,"title":"Useful MR","description":"Description","state":"opened"}"""
            })
        }

        assertTrue(result.detail, result.success)
        assertTrue(result.detail, result.detail.contains("Useful MR"))
        assertTrue(result.detail, result.detail.contains("src/Main.kt:11"))
        assertTrue(result.detail, result.detail.contains("Follow-up context"))
        assertFalse(result.detail, result.detail.contains("Closed live issue"))
    }

    @Test
    fun `reads subsequent discussion pages on the same canonical project endpoint`() {
        val requests = mutableListOf<String>()
        val result = readGitLabTarget(sampleTarget()) { uri ->
            requests += uri.toASCIIString()
            when (requests.size) {
                1 -> Json.parseToJsonElement("""{"iid":42,"title":"Useful MR"}""")
                2 -> JsonArray(List(50) { Json.parseToJsonElement("""{"notes":[]}""") })
                3 -> Json.parseToJsonElement("""[{"notes":[{"resolvable":true,"resolved":false,"body":"Second page"}]}]""")
                else -> error("Unexpected extra request")
            }
        }

        val base = "https://git.example/api/v4/projects/group%2Fproject/merge_requests/42"
        assertEquals(listOf(base, "$base/discussions?per_page=50&page=1", "$base/discussions?per_page=50&page=2"), requests)
        assertTrue(result.detail, result.detail.contains("Second page"))
    }

    @Test
    fun `does not look up a fallback token after an installed glab fails`() {
        val executable = if (System.getProperty("os.name").startsWith("Windows", true)) "glab.exe" else "glab"
        val badGlab = folder.newFile(executable)
        badGlab.writeText("invalid executable")
        if (!badGlab.canExecute()) assertTrue(badGlab.setExecutable(true))
        var fallbackCalls = 0
        val result = GitLabRead(
            tokenForHost = { fallbackCalls++; null },
            environment = mapOf(
                "PATH" to badGlab.parent + File.pathSeparator,
                "AI_CODE_GITLAB_PROXY_URL" to "http://proxy.example:3128",
                "AI_CODE_GITLAB_PROXY_HOST" to "git.example",
            ),
        ).read(sampleTarget()) { true }

        assertFalse(result.detail, result.success)
        assertEquals(0, fallbackCalls)
    }

    @Test
    fun `does not start a glab executable stored in the workspace`() {
        val executable = if (System.getProperty("os.name").startsWith("Windows", true)) "glab.exe" else "glab"
        val workspaceGlab = folder.newFile(executable)
        workspaceGlab.writeText("invalid executable in workspace")
        if (!workspaceGlab.canExecute()) assertTrue(workspaceGlab.setExecutable(true))
        var fallbackCalls = 0
        val result = GitLabRead(
            tokenForHost = { fallbackCalls++; null },
            environment = mapOf("PATH" to workspaceGlab.parent, "AI_CODE_GITLAB_PROXY_URL" to "http://proxy.example:3128"),
            workspaceRoot = folder.root.toPath(),
        ).read(sampleTarget()) { true }

        assertFalse(result.detail, result.success)
        assertEquals(1, fallbackCalls)
    }

    @Test
    fun `real glab uses mandatory proxy despite a different proxy in the saved host profile`() {
        val glab = installedGlab()
        assumeTrue("This regression uses glab from IDEA's PATH", glab != null)
        val executable = checkNotNull(glab)
        val configDirectory = folder.newFolder()
        DenyingLoopbackProxy().use { managed ->
            DenyingLoopbackProxy().use { stored ->
                val config = configDirectory.resolve("config.yml").toPath()
                val initialConfig = """
                    host: git.example
                    hosts:
                      git.example:
                        token: synthetic-test-credential
                        proxy: ${stored.url}
                """.trimIndent()
                Files.writeString(config, initialConfig)
                if ("posix" in config.fileSystem.supportedFileAttributeViews()) {
                    Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("rw-------"))
                }
                val environment = mapOf(
                    "PATH" to executable.parent.toString(),
                    "AI_CODE_GITLAB_PROXY_URL" to managed.url,
                    "AI_CODE_GITLAB_PROXY_HOST" to "git.example",
                    "GLAB_CONFIG_DIR" to configDirectory.absolutePath,
                )
                val result = GitLabRead(tokenForHost = { error("Unexpected fallback credential lookup") }, environment = environment)
                    .read(sampleTarget()) { true }

                assertFalse(result.detail, result.success)
                assertTrue("Managed proxy received a CONNECT", managed.headers().firstOrNull()?.startsWith("CONNECT git.example:443 HTTP/") == true)
                assertTrue("Saved profile proxy received no connection", stored.headers().isEmpty())
                assertEquals(initialConfig, Files.readString(config))
            }
        }
    }

    @Test
    fun `Java backend uses the configured CONNECT proxy and stops when the tunnel is denied`() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { proxy ->
            proxy.soTimeout = 3_000
            val connect = FutureTask {
                proxy.accept().use { socket ->
                    socket.soTimeout = 3_000
                    val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                    val headers = generateSequence(reader::readLine).takeWhile(String::isNotEmpty).toList()
                    socket.getOutputStream().write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    headers
                }
            }
            Thread.ofVirtual().start(connect)
            val result = GitLabRead(
                tokenForHost = { host -> assertEquals("git.example", host); "test-credential" },
                environment = mapOf("AI_CODE_GITLAB_PROXY_URL" to "http://127.0.0.1:${proxy.localPort}"),
            ).read(sampleTarget()) { true }

            val headers = connect.get(3, TimeUnit.SECONDS)
            assertTrue(headers.first(), headers.first().startsWith("CONNECT git.example:443 HTTP/"))
            assertFalse(headers.joinToString("\n"), headers.any { "test-credential" in it || it.startsWith("PRIVATE-TOKEN:", true) })
            assertFalse(result.detail, result.success)
        }
    }

    @Test
    fun `passes glab environment credentials only for their explicitly bound host`() {
        val proxy = URI("http://proxy.example:3128")
        val inherited = mapOf("GITLAB_TOKEN" to "synthetic-token", "NO_PROXY" to "*", "GITLAB_HOST" to "https://git.example")
        val matched = glabEnvironment(sampleTarget(), proxy, inherited)
        val mismatched = glabEnvironment(sampleTarget(), proxy, inherited + ("GITLAB_HOST" to "git.other.example"))

        assertEquals("git.example", matched["GITLAB_HOST"])
        assertTrue("GITLAB_TOKEN" in matched)
        assertEquals(proxy.toString(), matched["GLAB_PROXY"])
        assertFalse("NO_PROXY" in matched)
        assertFalse("GITLAB_TOKEN" in mismatched)
    }

    private fun sampleTarget() = checkNotNull(GitLabTarget.fromMergeRequestUrl("https://git.example/group/project/-/merge_requests/42"))

    private fun installedGlab(): Path? {
        val executable = if (System.getProperty("os.name").startsWith("Windows", true)) "glab.exe" else "glab"
        return System.getenv("PATH").split(File.pathSeparatorChar).asSequence()
            .filter(String::isNotBlank)
            .map { Path.of(it.removeSurrounding("\"")).resolve(executable) }
            .firstOrNull { it.isAbsolute && Files.isExecutable(it) && Files.isRegularFile(it) }
    }

    private class DenyingLoopbackProxy : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 5_000 }
        val url: String get() = "http://127.0.0.1:${server.localPort}"
        private val captured = FutureTask {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 3_000
                    val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                    val headers = generateSequence(reader::readLine).takeWhile(String::isNotEmpty).toList()
                    socket.getOutputStream().write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    headers
                }
            } catch (_: java.net.SocketTimeoutException) {
                emptyList()
            }
        }.also { Thread.ofVirtual().start(it) }

        fun headers(): List<String> = captured.get(5, TimeUnit.SECONDS)

        override fun close() = server.close()
    }
}

package com.openai.codex.jetbrains.bridge

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

class OfficialCodexUpdatesTest {
    @get:Rule val folder = TemporaryFolder()
    private val cache by lazy { folder.newFolder().toPath() }
    private var version = "0.173.0"
    private var downloads = 0
    private var archive = packageBytes(version)
    private var digest = sha(archive)
    private val source = object : OfficialCodexReleaseSource {
        override fun latest() = OfficialCodexRelease(version, archive.size.toLong(), digest)
        override fun download(release: OfficialCodexRelease) = ByteArrayInputStream(archive).also { downloads++ }
    }

    @Test fun corruptAssetKeepsActiveVersion() {
        val repo = seeded()
        advance()
        digest = "0".repeat(64)
        assertThrows(IOException::class.java) { repo.refresh {} }
        assertEquals("0.173.0", repo.active()!!.version)
    }

    @Test fun archivePathCannotEscapeCache() {
        for (name in listOf("../escape", "bin/../escape", "/escape", "C:/escape", "bin/CODEX.EXE", "bin/COM1", "bin/a:stream", "bin/end.")) {
            val repo = OfficialCodexRepository(folder.newFolder().toPath(), source) { _, _ -> }
            archive = packageBytes(version, name)
            digest = sha(archive)
            assertThrows(name, IOException::class.java) { repo.refresh {} }
            assertNull(repo.active())
        }
    }

    @Test fun concurrentRefreshDownloadsOnce() {
        val verifying = CountDownLatch(1)
        val release = CountDownLatch(1)
        val repo = OfficialCodexRepository(cache, source) { _, _ ->
            verifying.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        Executors.newFixedThreadPool(2).use { pool ->
            val first = pool.submit { repo.refresh {} }
            assertTrue(verifying.await(10, TimeUnit.SECONDS))
            val second = pool.submit { repo.refresh {} }
            release.countDown()
            first.get(10, TimeUnit.SECONDS)
            second.get(10, TimeUnit.SECONDS)
        }
        assertEquals(1, downloads)
    }

    @Test fun failedHandshakeKeepsActiveVersion() {
        val repo = seeded { _, version -> if (version == "0.174.0") throw IOException("initialize failed") }
        advance()
        assertThrows(IOException::class.java) { repo.refresh {} }
        assertEquals("0.173.0", repo.active()!!.version)
    }

    @Test fun interruptedInstallKeepsActiveVersion() {
        var verified = false
        val repo = seeded { _, value -> verified = value == "0.174.0" }
        advance()
        assertThrows(IOException::class.java) {
            repo.refresh { if (verified) throw IOException("installation interrupted") }
        }
        assertEquals("0.173.0", repo.active()!!.version)
    }

    @Test fun failedFirstLaunchRestoresPreviousVersion() {
        val repo = seeded()
        val openTab = repo.active()!!
        advance()
        repo.refresh {}
        val newTab = repo.active()!!
        assertEquals("0.174.0", newTab.version)
        assertEquals(openTab, repo.failedStartup(newTab))
        assertEquals(openTab, repo.active())
        assertEquals(openTab, repo.failedStartup(newTab))
        repo.refresh {}
        assertEquals(2, downloads)
        assertTrue(Files.isRegularFile(newTab.executable))
    }

    @Test fun successfulFirstLaunchDisarmsAutomaticRollback() {
        val repo = seeded()
        advance()
        repo.refresh {}
        val candidate = repo.active()!!
        repo.started(candidate)
        assertNull(repo.failedStartup(candidate))
        assertEquals(candidate.copy(promotionId = null), repo.active())
    }

    @Test fun rollbackSkipsCandidateThatNeverStartedInATab() {
        val repo = seeded()
        advance()
        repo.refresh {}
        advance("0.175.0")
        repo.refresh {}
        assertEquals("0.173.0", repo.failedStartup(repo.active()!!)!!.version)
        assertEquals("0.173.0", repo.active()!!.version)
    }

    @Test fun legacyInitialLaunchRejectionIsRetriedOnceAfterPluginUpdate() {
        advance()
        Files.writeString(cache.resolve("active.json"), """{"rejected":"0.174.0","pending":false}""")
        val repo = OfficialCodexRepository(cache, source) { _, _ -> }

        repo.refresh {}
        val recovered = repo.active()
        assertNotNull("The legacy rejection must not block recovery", recovered)
        assertEquals("0.174.0", recovered!!.version)
        assertEquals(1, downloads)

        assertNull(repo.failedStartup(recovered))
        val reopened = OfficialCodexRepository(cache, source) { _, _ -> }
        reopened.refresh {}
        assertNull(reopened.active())
        assertEquals(1, downloads)
    }

    @Test fun failedInitialLaunchCanBeRetriedExplicitly() {
        val repo = OfficialCodexRepository(cache, source) { _, _ -> }
        repo.refresh {}
        val candidate = repo.active()!!
        assertNull(repo.failedStartup(candidate))
        repo.refresh {}
        assertNull(repo.active())
        repo.refresh(retryRejected = true) {}
        assertEquals(candidate.executable, repo.active()!!.executable)
    }

    @Test fun oldTabCannotCompleteOrRejectANewAttemptOfTheSameVersion() {
        val repo = OfficialCodexRepository(cache, source) { _, _ -> }
        repo.refresh {}
        val original = repo.active()!!
        repo.failedStartup(original)
        repo.refresh(retryRejected = true) {}
        val retried = repo.active()!!

        repo.failedStartup(original)
        assertEquals(retried, repo.active())
        repo.started(original)
        repo.failedStartup(retried)
        assertNull(repo.active())
    }

    @Test fun explicitRetryReplacesAnIncompleteRejectedPackage() {
        val repo = OfficialCodexRepository(cache, source) { _, _ -> }
        repo.refresh {}
        val original = repo.active()!!
        repo.failedStartup(original)
        val missing = original.executable.resolveSibling("codex-exec-server.exe")
        Files.delete(missing)

        repo.refresh(retryRejected = true) {}
        assertEquals(original.version, repo.active()!!.version)
        assertTrue(Files.isRegularFile(missing))
        assertEquals(2, downloads)
    }

    @Test fun legacyRejectionWithAnIntactCachedPackageCanRecoverOffline() {
        val repo = seeded()
        val cached = repo.active()!!
        Files.writeString(cache.resolve("active.json"), """{"rejected":"${cached.version}","pending":false}""")
        val offline = OfficialCodexRepository(cache, object : OfficialCodexReleaseSource {
            override fun latest(): OfficialCodexRelease = throw IOException("Offline")
            override fun download(release: OfficialCodexRelease) = throw IOException("Offline")
        }) { _, _ -> }

        offline.cleanOnStartup()
        offline.refresh {}
        assertEquals(cached.version, offline.active()!!.version)
        assertEquals(1, downloads)
    }

    @Test fun officialReleaseMetadataMustMatchPublishedStablePackage() {
        val body = """
            {"tag_name":"rust-v0.174.0","draft":false,"prerelease":false,"assets":[{
                "name":"codex-package-x86_64-pc-windows-msvc.tar.gz","state":"uploaded","size":197655995,
                "digest":"sha256:${"a".repeat(64)}",
                "browser_download_url":"https://github.com/openai/codex/releases/download/rust-v0.174.0/codex-package-x86_64-pc-windows-msvc.tar.gz"
            }]}
        """.trimIndent()
        assertEquals(
            OfficialCodexRelease("0.174.0", 197655995, "a".repeat(64)),
            GitHubCodexReleaseSource.parseRelease(body),
        )
        for (invalid in listOf(
            body.replace("\"prerelease\":false", "\"prerelease\":true"),
            body.replace("github.com/openai/", "github.com/another-owner/"),
            body.replace("x86_64", "aarch64"),
            body.replace("sha256:", ""),
            body.replace("197655995", "0"),
        )) {
            assertThrows(IOException::class.java) { GitHubCodexReleaseSource.parseRelease(invalid) }
        }
    }

    @Test fun explicitRollbackSurvivesRestart() {
        val repo = seeded()
        advance()
        repo.refresh {}
        val rejected = repo.active()!!
        assertEquals("0.173.0", repo.rollback()!!.version)
        val reopened = OfficialCodexRepository(cache, source) { _, _ -> }
        reopened.cleanOnStartup()
        assertFalse(Files.exists(rejected.executable))
        reopened.refresh {}
        assertEquals("0.173.0", reopened.active()!!.version)
        assertEquals(2, downloads)
        advance("0.175.0")
        reopened.refresh {}
        assertEquals("0.175.0", reopened.active()!!.version)
    }

    private fun seeded(probe: (Path, String) -> Unit = { _, _ -> }) =
        OfficialCodexRepository(cache, source, probe).also { it.refresh {}; it.started(it.active()!!) }

    private fun advance(next: String = "0.174.0") {
        version = next
        archive = packageBytes(next)
        digest = sha(archive)
    }

    private fun packageBytes(value: String, extra: String? = null): ByteArray {
        val bytes = ByteArrayOutputStream()
        TarArchiveOutputStream(GZIPOutputStream(bytes)).use { tar ->
            val manifest = """{"layoutVersion":1,"version":"$value","target":"x86_64-pc-windows-msvc","variant":"codex","entrypoint":"bin/codex.exe","execServer":"bin/codex-exec-server.exe","resourcesDir":"codex-resources","pathDir":"codex-path"}"""
            val names = listOf("bin/codex.exe", "bin/codex-exec-server.exe", "bin/codex-code-mode-host.exe",
                "codex-resources/codex-command-runner.exe", "codex-resources/codex-windows-sandbox-setup.exe",
                "codex-path/rg.exe", "codex-package.json") + listOfNotNull(extra)
            for (name in names) {
                val data = (if (name == "codex-package.json") manifest else "fixture").encodeToByteArray()
                val entry = TarArchiveEntry(name, true).apply { size = data.size.toLong() }
                tar.putArchiveEntry(entry)
                tar.write(data)
                tar.closeArchiveEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun sha(bytes: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}

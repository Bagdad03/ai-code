package com.openai.codex.jetbrains.bridge

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale
import java.util.UUID
import java.util.zip.GZIPInputStream
import kotlinx.serialization.json.*
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream

internal data class OfficialCodexRuntime(val version: String, val executable: Path, val promotionId: String? = null)

internal data class OfficialCodexStartupFailure(val version: String, val canRetryAutomatically: Boolean)

internal data class OfficialCodexAvailability(
    val runtime: OfficialCodexRuntime?,
    val startupFailure: OfficialCodexStartupFailure?,
)

internal class OfficialCodexRepository(
    private val cache: Path,
    private val source: OfficialCodexReleaseSource,
    private val probe: (Path, String) -> Unit,
) {
    private val pointer = cache.resolve("active.json")

    fun active(): OfficialCodexRuntime? = readState().let { runtime(it.active, it.promotionId) }

    fun availability(): OfficialCodexAvailability {
        val state = readState()
        val active = runtime(state.active, state.promotionId)
        val failure = if (active == null) {
            state.rejected?.let { OfficialCodexStartupFailure(it, state.canRetryLegacyRejection) }
        } else null
        return OfficialCodexAvailability(active, failure)
    }

    @Synchronized
    fun refresh(retryRejected: Boolean = false, checkCanceled: () -> Unit) {
        Files.createDirectories(cache)
        FileChannel.open(cache.resolve("refresh.lock"), CREATE, WRITE).use { channel ->
            val lock = try {
                channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            } ?: return
            lock.use {
                checkCanceled()
                val state = readState()
                val legacyVersion = state.rejected?.takeIf { !retryRejected && state.canRetryLegacyRejection }
                if (legacyVersion != null && Files.isDirectory(directory(legacyVersion), NOFOLLOW_LINKS)) {
                    if (runCatching { verifyPackage(directory(legacyVersion), legacyVersion) }.isSuccess) {
                        checkCanceled()
                        promote(legacyVersion, retryRejected = false)
                        return
                    }
                    checkCanceled()
                }
                val release = source.latest()
                if (!shouldInstall(release.version, state, retryRejected)) return
                install(release, repairRejected = state.hasNoActiveAfterRejecting(release.version), checkCanceled)
                checkCanceled()
                promote(release.version, retryRejected)
            }
        }
    }

    private fun promote(version: String, retryRejected: Boolean) {
        changeState { current ->
            if (!shouldInstall(version, current, retryRejected)) return@changeState current
            val working = runtime(if (current.pending) current.previous else current.active)
            current.copy(active = version, previous = working?.version, pending = true, promotionId = UUID.randomUUID().toString())
        }
    }

    fun started(runtime: OfficialCodexRuntime) {
        changeState { state ->
            if (!state.isPending(runtime)) return@changeState state
            val rejected = state.rejected?.takeUnless { it == runtime.version }
            state.copy(pending = false, promotionId = null, rejected = rejected,
                rejectedWithHookReviewSupport = rejected != null && state.rejectedWithHookReviewSupport)
        }
    }

    /** Rolls back only a newly promoted version that has not finished starting in a real tab. */
    fun failedStartup(failed: OfficialCodexRuntime): OfficialCodexRuntime? {
        var fallback: OfficialCodexRuntime? = null
        changeState { state ->
            if (state.isPending(failed)) {
                fallback = runtime(state.previous)
                return@changeState rejected(state, fallback)
            }
            if (state.rejected == failed.version && state.active != failed.version) fallback = runtime(state.active, state.promotionId)
            state
        }
        return fallback
    }

    fun rollback(): OfficialCodexRuntime? {
        var fallback: OfficialCodexRuntime? = null
        changeState { state ->
            fallback = runtime(state.previous)
            if (fallback == null) state else rejected(state, fallback)
        }
        return fallback
    }

    fun versions(): Pair<String?, String?> = readState().let { runtime(it.active)?.version to runtime(it.previous)?.version }

    /** Run only once per IDEA process. Current-process tabs can still be using any promoted version. */
    fun cleanOnStartup() {
        Files.createDirectories(cache)
        FileChannel.open(cache.resolve("refresh.lock"), CREATE, WRITE).use { channel ->
            val lock = channel.tryLock() ?: return
            lock.use {
                val state = readState()
                Files.list(cache).use { paths ->
                    paths.filter { Files.isDirectory(it, NOFOLLOW_LINKS) }.forEach { path ->
                        val name = path.fileName.toString()
                        val version = name.removePrefix("codex-")
                        val obsolete = name.startsWith("codex-") && OFFICIAL_CODEX_VERSION.matches(version) &&
                            version != state.active && version != state.previous && !state.hasNoActiveAfterRejecting(version)
                        if (obsolete || name.startsWith(".install-")) {
                            runCatching { deleteOfficialCodexDirectory(path) }
                        }
                    }
                }
            }
        }
    }

    private fun rejected(state: State, fallback: OfficialCodexRuntime?) = State(
        active = fallback?.version,
        rejected = listOfNotNull(state.rejected, state.active).maxWithOrNull(::compareVersions),
        rejectedWithHookReviewSupport = true,
    )

    private fun shouldInstall(version: String, state: State, retryRejected: Boolean): Boolean {
        if (state.hasNoActiveAfterRejecting(version) && (retryRejected || state.canRetryLegacyRejection)) return true
        return listOfNotNull(runtime(state.active)?.version, state.rejected).all { compareVersions(version, it) > 0 }
    }

    private fun install(release: OfficialCodexRelease, repairRejected: Boolean, checkCanceled: () -> Unit) {
        val destination = directory(release.version)
        val alreadyCached = Files.exists(destination, NOFOLLOW_LINKS)
        if (alreadyCached) {
            // An install can have reached its final directory before IDEA was stopped.
            try {
                verifyPackage(destination, release.version)
                return
            } catch (error: Exception) {
                if (!repairRejected) throw error
                checkCanceled()
            }
        }

        val staging = Files.createTempDirectory(cache, ".install-")
        try {
            val archive = staging.resolve("release.tar.gz")
            val digest = MessageDigest.getInstance("SHA-256")
            val size = source.download(release).use { input ->
                Files.newOutputStream(archive, CREATE_NEW, WRITE).use { output ->
                    copy(input, output, release.size, checkCanceled) { bytes, count -> digest.update(bytes, 0, count) }
                }
            }
            if (size != release.size || HexFormat.of().formatHex(digest.digest()) != release.sha256) {
                throw IOException("Official Codex package SHA-256 or size does not match GitHub metadata")
            }
            val packageDir = Files.createDirectory(staging.resolve("package"))
            unpack(archive, packageDir, checkCanceled)
            Files.delete(archive)
            checkCanceled()
            verifyPackage(packageDir, release.version)
            checkCanceled()
            if (alreadyCached) moveAtomically(destination, staging.resolve("replaced"), checkCanceled)
            moveAtomically(packageDir, destination, checkCanceled)
        } finally {
            runCatching { deleteOfficialCodexDirectory(staging) }
        }
    }

    private fun unpack(archive: Path, target: Path, checkCanceled: () -> Unit) {
        val names = mutableMapOf<String, String>()
        val entries = mutableSetOf<String>()
        var remaining = 2L * 1024 * 1024 * 1024
        TarArchiveInputStream(GZIPInputStream(Files.newInputStream(archive))).use { tar ->
            while (true) {
                checkCanceled()
                val entry = tar.nextEntry ?: break
                val directory = entry.isDirectory
                val path = entry.name.removeSuffix(if (directory) "/" else "")
                val components = path.split('/')
                if ((!directory && !entry.isFile) || entry.isSymbolicLink || entry.isLink || entry.isSparse ||
                    !tar.canReadEntryData(entry) || entry.size !in 0..remaining || entries.size >= 4096 ||
                    components.size > 24 || components.any { !safeComponent(it) }
                ) throw IOException("Unsupported entry in the official Codex archive")
                val key = path.lowercase(Locale.ROOT)
                if (!entries.add(key)) throw IOException("Duplicate path in the official Codex archive")
                for (i in components.indices) {
                    val prefix = components.take(i + 1).joinToString("/")
                    val previous = names.putIfAbsent(prefix.lowercase(Locale.ROOT), prefix)
                    if (previous != null && previous != prefix) throw IOException("Conflicting Windows archive paths")
                }
                val output = target.resolve(path)
                if (directory) {
                    Files.createDirectories(output)
                } else {
                    Files.createDirectories(output.parent)
                    Files.newOutputStream(output, CREATE_NEW, WRITE).use {
                        if (copy(tar, it, entry.size, checkCanceled) != entry.size) throw IOException("Truncated Codex archive entry")
                    }
                    remaining -= entry.size
                }
            }
        }
    }

    private fun verifyPackage(root: Path, version: String) {
        validatePackage(root, version)
        probe(root.resolve(ENTRYPOINT), version)
    }

    private fun validatePackage(root: Path, version: String) {
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) throw IOException("Codex package directory is missing")
        val manifest = root.resolve("codex-package.json")
        if (!Files.isRegularFile(manifest, NOFOLLOW_LINKS) || Files.size(manifest) !in 1..8192) {
            throw IOException("Codex package manifest is missing or invalid")
        }
        val fields = try {
            Json.parseToJsonElement(Files.readString(manifest)).jsonObject
        } catch (error: IllegalArgumentException) {
            throw IOException("Invalid Codex package manifest", error)
        }
        val required = mapOf(
            "layoutVersion" to JsonPrimitive(1),
            "version" to JsonPrimitive(version),
            "target" to JsonPrimitive(GitHubCodexReleaseSource.TARGET),
            "variant" to JsonPrimitive("codex"),
            "entrypoint" to JsonPrimitive(ENTRYPOINT),
            "execServer" to JsonPrimitive("bin/codex-exec-server.exe"),
            "resourcesDir" to JsonPrimitive("codex-resources"),
            "pathDir" to JsonPrimitive("codex-path"),
        )
        if (required.any { (key, value) -> fields[key] != value } || REQUIRED_FILES.any {
                val path = root.resolve(it)
                !Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) == 0L
            }
        ) throw IOException("Unsupported or incomplete official Codex package")
    }

    private fun changeState(change: (State) -> State) {
        synchronized(stateLock) {
            Files.createDirectories(cache)
            FileChannel.open(cache.resolve("state.lock"), CREATE, WRITE).use { channel ->
                channel.lock().use {
                    val before = readState()
                    val after = change(before)
                    if (before == after) return
                    val temporary = Files.createTempFile(cache, ".active-", ".json")
                    try {
                        Files.writeString(temporary, buildJsonObject {
                            after.active?.let { put("active", it) }
                            after.previous?.let { put("previous", it) }
                            after.rejected?.let { put("rejected", it) }
                            put("pending", after.pending)
                            after.promotionId?.let { put("promotionId", it) }
                            if (after.rejectedWithHookReviewSupport) put("rejectedWithHookReviewSupport", true)
                        }.toString())
                        moveAtomically(temporary, pointer, {}, replace = true)
                    } finally {
                        Files.deleteIfExists(temporary)
                    }
                }
            }
        }
    }

    private fun moveAtomically(from: Path, to: Path, checkCanceled: () -> Unit, replace: Boolean = false) {
        // Windows scanners can briefly hold newly written archives, executables or pointer files open.
        repeat(5) { attempt ->
            checkCanceled()
            try {
                if (replace) Files.move(from, to, ATOMIC_MOVE, REPLACE_EXISTING)
                else Files.move(from, to, ATOMIC_MOVE)
                return
            } catch (error: AccessDeniedException) {
                if (attempt == 4) throw error
                Thread.sleep(100L * (attempt + 1))
            }
        }
    }

    private fun readState(): State {
        if (Files.notExists(pointer, NOFOLLOW_LINKS)) return State()
        try {
            if (!Files.isRegularFile(pointer, NOFOLLOW_LINKS) || Files.size(pointer) > 8192) throw IOException("Invalid Codex cache pointer")
            val fields = Json.parseToJsonElement(Files.readString(pointer)).jsonObject
            fun version(key: String) = fields[key]?.jsonPrimitive?.content?.also {
                if (!OFFICIAL_CODEX_VERSION.matches(it)) throw IOException("Invalid Codex version in cache pointer")
            }
            return State(
                active = version("active"),
                previous = version("previous"),
                rejected = version("rejected"),
                pending = fields["pending"]?.jsonPrimitive?.boolean ?: false,
                promotionId = fields["promotionId"]?.jsonPrimitive?.content,
                rejectedWithHookReviewSupport = fields["rejectedWithHookReviewSupport"]?.jsonPrimitive?.boolean ?: false,
            )
        } catch (error: IllegalArgumentException) {
            throw IOException("Invalid official Codex cache pointer", error)
        }
    }

    private fun runtime(version: String?, promotionId: String? = null): OfficialCodexRuntime? {
        val dir = version?.let(::directory) ?: return null
        val exe = dir.resolve(ENTRYPOINT)
        return OfficialCodexRuntime(version, exe, promotionId).takeIf {
            Files.isDirectory(dir, NOFOLLOW_LINKS) && Files.isRegularFile(exe, NOFOLLOW_LINKS)
        }
    }

    private fun directory(version: String) = cache.resolve("codex-$version")

    private data class State(
        val active: String? = null,
        val previous: String? = null,
        val rejected: String? = null,
        val pending: Boolean = false,
        val promotionId: String? = null,
        val rejectedWithHookReviewSupport: Boolean = false,
    ) {
        // Older AI Code versions could reject the first launch while hook review was waiting for input.
        val canRetryLegacyRejection: Boolean
            get() = rejected != null && hasNoActiveAfterRejecting(rejected) && !rejectedWithHookReviewSupport

        fun hasNoActiveAfterRejecting(version: String): Boolean = active == null && previous == null && rejected == version

        fun isPending(runtime: OfficialCodexRuntime): Boolean =
            pending && active == runtime.version && promotionId == runtime.promotionId
    }

    private companion object {
        val stateLock = Any()
        const val ENTRYPOINT = "bin/codex.exe"
        val REQUIRED_FILES = listOf(ENTRYPOINT, "bin/codex-exec-server.exe", "bin/codex-code-mode-host.exe",
            "codex-resources/codex-command-runner.exe", "codex-resources/codex-windows-sandbox-setup.exe", "codex-path/rg.exe")
        val COMPONENT = Regex("[A-Za-z0-9._+ -]{1,128}")
        val RESERVED = Regex("(?i)(CON|PRN|AUX|NUL|COM[0-9]|LPT[0-9])")

        fun safeComponent(value: String): Boolean =
            COMPONENT.matches(value) && !value.endsWith('.') && !value.endsWith(' ') &&
                !RESERVED.matches(value.substringBefore('.').trimEnd())

        fun compareVersions(left: String, right: String): Int {
            val a = left.split('.')
            val b = right.split('.')
            for (index in a.indices) {
                val compared = a[index].toInt().compareTo(b[index].toInt())
                if (compared != 0) return compared
            }
            return 0
        }

        fun copy(
            input: InputStream,
            output: OutputStream,
            maximum: Long,
            checkCanceled: () -> Unit,
            onBytes: (ByteArray, Int) -> Unit = { _, _ -> },
        ): Long {
            val buffer = ByteArray(128 * 1024)
            var copied = 0L
            while (true) {
                checkCanceled()
                val count = input.read(buffer)
                if (count < 0) return copied
                copied += count
                if (copied > maximum) throw IOException("Official Codex archive exceeds its expected size")
                onBytes(buffer, count)
                output.write(buffer, 0, count)
            }
        }
    }
}

internal fun deleteOfficialCodexDirectory(path: Path) {
    if (Files.exists(path, NOFOLLOW_LINKS)) {
        Files.walk(path).use { children -> children.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }
}

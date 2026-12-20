package com.openai.codex.jetbrains.bridge

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal data class GitReadResult(val success: Boolean, val detail: String)

internal class GitStatusRead(private val root: Path) {
    fun status(isPending: () -> Boolean): GitReadResult {
        return try {
            val git = session(isPending)
            val paths = git.read(
                "rev-parse", "--path-format=absolute", "--git-path", "index", "--git-path", "objects",
                "--git-path", "info/exclude", "--show-object-format",
            ).lines().takeIf { it.size == 4 } ?: fail("Git could not locate the repository metadata.")
            val (index, objects, exclude) = paths.take(3).map(Path::of)
            val objectFormat = paths[3]
            val hashSize = when (objectFormat) {
                "sha1" -> 20
                "sha256" -> 32
                else -> fail("The Git object format is unsupported.")
            }
            val branch = git.branch()
            val commit = git.read("rev-parse", "--verify", "--quiet", "HEAD", allowMissing = true)
            if (commit.isNotEmpty() && (commit.length != hashSize * 2 || !commit.all { it in '0'..'9' || it in 'a'..'f' })) {
                fail("Git returned an invalid HEAD object ID.")
            }
            if (commit.isEmpty() && branch == null) fail("Git could not resolve HEAD.")
            val config = git.safeStatusConfig()
            val indexBytes = boundedFile(index, MAX_INDEX_BYTES)
            if (indexBytes != null) checkIndex(indexBytes, hashSize, git)
            val excludeBytes = boundedFile(exclude, MAX_EXCLUDE_BYTES)
            val tempRoot = Path.of(System.getProperty("java.io.tmpdir")).toRealPath()
            if (tempRoot.startsWith(git.worktree)) fail("Git status requires a temporary directory outside the workspace.")
            git.checkPending()
            val isolated = Files.createTempDirectory(tempRoot, "ai-code-git-status-")
            val changes = try {
                // Run status against a private index and a config without external filter commands.
                // The original worktree and object store are only used as inputs.
                Files.createDirectory(isolated.resolve("refs"))
                Files.createDirectory(isolated.resolve("objects"))
                Files.createDirectory(isolated.resolve("info"))
                val formatConfig = if (objectFormat == "sha256") "\trepositoryformatversion = 1\n[extensions]\n\tobjectformat = sha256\n" else ""
                Files.writeString(isolated.resolve("config"), "[core]\n\tbare = false\n$config$formatConfig")
                Files.writeString(isolated.resolve("HEAD"), if (commit.isEmpty()) "ref: refs/heads/ai-code-status\n" else "$commit\n")
                indexBytes?.let { Files.write(isolated.resolve("index"), it) }
                excludeBytes?.let { Files.write(isolated.resolve("info/exclude"), it) }
                git.readStatus(isolated, objects)
            } finally {
                for (file in listOf("index.lock", "index", "HEAD", "config", "info/exclude", "info", "refs", "objects", "")) {
                    runCatching { Files.deleteIfExists(isolated.resolve(file)) }
                }
            }
            git.checkPending()
            val header = when {
                commit.isEmpty() -> "## No commits yet on $branch"
                branch == null -> "## HEAD (detached)"
                else -> "## $branch"
            }
            GitReadResult(true, if (changes.isEmpty()) header else "$header\n$changes")
        } catch (error: GitStatusReadException) {
            GitReadResult(false, error.message.orEmpty())
        } catch (_: IOException) {
            GitReadResult(false, "Git status could not read the recorded workspace.")
        } catch (_: IllegalArgumentException) {
            GitReadResult(false, "Git returned invalid repository metadata.")
        }
    }

    fun branchRemote(isPending: () -> Boolean): Pair<String, String>? {
        return try {
            val git = session(isPending)
            val branch = git.branch() ?: return null
            val remote = git.read("config", "--get", "branch.$branch.remote", allowMissing = true).ifEmpty { "origin" }
            if (remote == "." || !remote.isSingleLine()) return null
            val url = git.read("remote", "get-url", "--all", "--", remote)
            if (!url.isSingleLine()) return null
            git.checkPending()
            branch to url
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun session(isPending: () -> Boolean): ReadSession {
        if (!isPending()) fail("The Git read was cancelled.")
        val worktree = root.toRealPath()
        if (!Files.exists(worktree.resolve(".git"), NOFOLLOW_LINKS)) fail("The workspace is not a Git worktree root.")
        val executable = findGit(worktree) ?: fail("An installed Git executable is required.")
        return ReadSession(executable, worktree, isPending).also {
            val top = it.read("rev-parse", "--show-toplevel")
            if (!top.isSingleLine() || Path.of(top).toRealPath() != worktree) fail("The workspace is not a Git worktree root.")
        }
    }

    private class ReadSession(val executable: Path, val worktree: Path, val isPending: () -> Boolean) {
        private val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)

        fun branch(): String? = read("symbolic-ref", "--quiet", "--short", "HEAD", allowMissing = true)
            .takeIf { it.isSingleLine() }

        fun safeStatusConfig(): String {
            val entries = read("config", "--null", "--get-regexp", "^core\\.(filemode|ignorecase|symlinks|autocrlf|eol|precomposeunicode)$", allowMissing = true)
            return entries.split('\u0000').mapNotNull { entry ->
                val key = entry.substringBefore('\n').removePrefix("core.")
                val value = entry.substringAfter('\n', "").lowercase()
                if (key in STATUS_CONFIG_KEYS && value in STATUS_CONFIG_VALUES) "\t$key = $value\n" else null
            }.joinToString("")
        }

        fun read(vararg args: String, allowMissing: Boolean = false): String = run(args.toList(), allowMissing = allowMissing)

        fun readStatus(gitDir: Path, objects: Path): String = run(
            listOf("status", "--porcelain=v1", "--untracked-files=normal", "--ignore-submodules=all", "--no-renames"),
            gitDir = gitDir, objects = objects,
        )

        fun checkPending() {
            if (!isPending() || Thread.currentThread().isInterrupted) fail("The Git read was cancelled.")
            if (System.nanoTime() - deadline >= 0) fail("The Git read timed out.")
        }

        private fun run(args: List<String>, allowMissing: Boolean = false, gitDir: Path? = null, objects: Path? = null): String {
            checkPending()
            val process = ProcessBuilder(
                listOf(executable.toString(), "--no-pager", "--no-optional-locks", "-c", "core.hooksPath=$NULL_DEVICE",
                    "-c", "core.fsmonitor=false", "-c", "core.untrackedCache=false", "-c", "core.splitIndex=false") + args,
            ).directory(worktree.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).apply {
                environment().apply {
                    keys.removeIf { it.startsWith("GIT_", ignoreCase = true) }
                    put("GIT_OPTIONAL_LOCKS", "0")
                    put("GIT_NO_LAZY_FETCH", "1")
                    put("GIT_NO_REPLACE_OBJECTS", "1")
                    put("GIT_TERMINAL_PROMPT", "0")
                    put("GIT_ALLOW_PROTOCOL", "")
                    if (gitDir != null) {
                        put("GIT_DIR", gitDir.toString())
                        put("GIT_WORK_TREE", worktree.toString())
                        put("GIT_OBJECT_DIRECTORY", checkNotNull(objects).toString())
                        put("GIT_CONFIG_NOSYSTEM", "1")
                        put("GIT_CONFIG_GLOBAL", NULL_DEVICE)
                    }
                }
            }.start()
            val output = AtomicReference<ByteArray>()
            val reader = Thread.startVirtualThread {
                runCatching { process.inputStream.use { output.set(it.readNBytes(MAX_OUTPUT_BYTES + 1)) } }
            }
            try {
                process.outputStream.close()
                while (true) {
                    checkPending()
                    if ((output.get()?.size ?: 0) > MAX_OUTPUT_BYTES || process.waitFor(50, TimeUnit.MILLISECONDS)) break
                }
                while (reader.isAlive) {
                    checkPending()
                    reader.join(50)
                }
                checkPending()
                val bytes = output.get() ?: fail("Git did not return repository data.")
                if (bytes.size > MAX_OUTPUT_BYTES) fail("Git returned too much data to display.")
                if (process.exitValue() == 1 && allowMissing) return ""
                if (process.exitValue() != 0) fail("Git could not read the recorded workspace.")
                return bytes.toString(Charsets.UTF_8).replace("\r\n", "\n").trimEnd('\r', '\n')
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                fail("The Git read was cancelled.")
            } finally {
                if (process.isAlive) {
                    process.destroyForcibly()
                    try {
                        process.waitFor(250, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
                reader.interrupt()
            }
        }
    }

    private companion object {
        val NULL_DEVICE = if (File.separatorChar == '\\') "NUL" else "/dev/null"
        const val MAX_OUTPUT_BYTES = 64 * 1024
        const val MAX_INDEX_BYTES = 32 * 1024 * 1024
        const val MAX_EXCLUDE_BYTES = 1024 * 1024
        val STATUS_CONFIG_KEYS = setOf("filemode", "ignorecase", "symlinks", "autocrlf", "eol", "precomposeunicode")
        val STATUS_CONFIG_VALUES = setOf("true", "false", "yes", "no", "on", "off", "0", "1", "input", "lf", "crlf", "native")

        fun findGit(worktree: Path): Path? {
            val name = if (File.separatorChar == '\\') "git.exe" else "git"
            return System.getenv("PATH").orEmpty().split(File.pathSeparatorChar).asSequence()
                .mapNotNull { runCatching { Path.of(it.trim('"')) }.getOrNull()?.takeIf(Path::isAbsolute) }
                .mapNotNull { directory -> runCatching { directory.resolve(name).toRealPath() }.getOrNull() }
                .firstOrNull { !it.startsWith(worktree) && Files.isRegularFile(it) && Files.isExecutable(it) }
        }

        fun boundedFile(path: Path, limit: Int): ByteArray? {
            if (Files.notExists(path, NOFOLLOW_LINKS)) return null
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) fail("Git metadata must be a regular file.")
            return Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }
                .takeIf { it.size <= limit } ?: fail("Git metadata exceeds the read limit.")
        }

        fun checkIndex(bytes: ByteArray, hashSize: Int, git: ReadSession) {
            val end = bytes.size - hashSize
            if (end < 12 || String(bytes, 0, 4, Charsets.US_ASCII) != "DIRC") fail("The Git index is invalid.")
            val version = indexInt(bytes, 4)
            val entries = indexInt(bytes, 8)
            if (version !in 2..4 || entries < 0 || entries > (end - 12) / (43 + hashSize)) fail("The Git index is invalid.")
            var offset = 12
            repeat(entries) { entry ->
                if (entry % 1024 == 0) git.checkPending()
                val start = offset
                offset += 40 + hashSize
                if (offset > end - 2) fail("The Git index is invalid.")
                val extended = bytes[offset].toInt() and 0x40 != 0
                offset += if (extended) 4 else 2
                // Version 4 stores a varint followed by a path suffix. Versions 2 and 3
                // store the full path and pad each entry to an eight-byte boundary.
                if (version == 4) {
                    while (offset < end && bytes[offset] < 0) offset++
                    offset++
                }
                while (offset < end && bytes[offset].toInt() != 0) offset++
                if (offset >= end) fail("The Git index is invalid.")
                offset++
                if (version != 4) offset = start + ((offset - start + 7) and -8)
            }
            while (offset < end) {
                if (offset > end - 8) fail("The Git index is invalid.")
                if (String(bytes, offset, 4, Charsets.US_ASCII) == "link") fail("Git status cannot read a split index in this workspace.")
                val size = indexInt(bytes, offset + 4)
                offset += 8
                if (size < 0 || size > end - offset) fail("The Git index is invalid.")
                offset += size
            }
            if (offset != end) fail("The Git index is invalid.")
        }

        fun indexInt(bytes: ByteArray, offset: Int): Int =
            (0..3).fold(0) { value, index -> (value shl 8) or (bytes[offset + index].toInt() and 0xff) }

        fun String.isSingleLine(): Boolean = isNotBlank() && none(Char::isISOControl)

        fun fail(message: String): Nothing = throw GitStatusReadException(message)
    }
}

private class GitStatusReadException(message: String) : IOException(message)

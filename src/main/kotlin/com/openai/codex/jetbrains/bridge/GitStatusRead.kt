package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal data class GitReadResult(val success: Boolean, val detail: String)

internal class GitReviewTarget(val request: JsonObject) {
    private var mergeBase: String? = null

    @Synchronized
    fun mergeBase(resolve: () -> String): String = mergeBase ?: resolve().also { mergeBase = it }
}

internal data class GitDiffQuery(
    val path: String? = null,
    val namesOnly: Boolean = false,
    val paths: List<String> = emptyList(),
    val mergeBase: String? = null,
) {
    val pathspecs get() = listOfNotNull(path) + paths

    companion object {
        const val OBJECT_ID_PATTERN = "^([0-9a-f]{40}|[0-9a-f]{64})$"
        private val objectId = Regex(OBJECT_ID_PATTERN)

        fun from(arguments: JsonElement?): GitDiffQuery? {
            if (arguments == null) return GitDiffQuery()
            val args = arguments as? JsonObject ?: return null
            if (args.keys.any { it != "path" && it != "paths" && it != "namesOnly" && it != "mergeBase" }) return null
            val path = if ("path" in args) {
                args.stringAt("path")?.takeIf(::isLiteralPath) ?: return null
            } else null
            val paths = if ("paths" in args) {
                if (path != null) return null
                val pair = (args["paths"] as? JsonArray)?.takeIf { it.size == 2 } ?: return null
                pair.map {
                    (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.takeIf(::isLiteralPath) ?: return null
                }.takeIf { it[0] != it[1] } ?: return null
            } else emptyList()
            val namesOnly = if ("namesOnly" in args) {
                (args["namesOnly"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: return null
            } else false
            val mergeBase = if ("mergeBase" in args) args.stringAt("mergeBase")?.takeIf(objectId::matches) ?: return null else null
            return GitDiffQuery(path, namesOnly, paths, mergeBase)
        }

        fun isLiteralPath(value: String): Boolean =
            value.none { it == '\\' || it == ':' || it.isISOControl() } &&
                value.split('/').none { it.isEmpty() || it == "." || it == ".." || it.equals(".git", ignoreCase = true) }
    }
}

internal class GitStatusRead(private val root: Path) {
    fun status(isPending: () -> Boolean): GitReadResult = readSnapshot(isPending) { git, isolated, objects, branch, commit ->
        val changes = git.readStatus(isolated, objects)
        val header = when {
            commit.isEmpty() -> "## No commits yet on $branch"
            branch == null -> "## HEAD (detached)"
            else -> "## $branch"
        }
        if (changes.isEmpty()) header else "$header\n$changes"
    }

    fun diff(target: GitReviewTarget, query: GitDiffQuery, isPending: () -> Boolean): GitReadResult {
        val type = target.request.stringAt("type")
        if (type != "baseBranch" && query.mergeBase != null) {
            return GitReadResult(false, "Only a base branch review accepts mergeBase.")
        }
        return readSnapshot(isPending, worktree = type != "commit") { git, isolated, objects, _, head ->
            when (type) {
                "uncommittedChanges" -> {
                    val staged = git.readDiff(isolated, objects, query, "--cached")
                    val unstaged = git.readDiff(isolated, objects, query)
                    val tracked = "Staged changes:\n${staged.ifEmpty { "(none)" }}\n\nUnstaged changes:\n${unstaged.ifEmpty { "(none)" }}"
                    val untracked = git.readUntracked(isolated, objects, query, MAX_OUTPUT_BYTES - tracked.toByteArray().size)
                    if (untracked.isEmpty()) tracked else "$tracked\n\nUntracked files:\n$untracked"
                }
                "baseBranch" -> {
                    val announcedBase = query.mergeBase
                        ?: fail("Pass the full merge base SHA from the Codex review prompt as mergeBase. If the prompt has no SHA, restart /review.")
                    val branch = target.request.stringAt("branch") ?: fail("The review has no base branch.")
                    val base = target.mergeBase {
                        if (head.isEmpty()) fail("A base branch review requires an existing HEAD commit.")
                        val local = git.resolveCommit(branch) ?: fail("The selected review base branch could not be resolved.")
                        val upstream = git.resolveCommit("$branch@{upstream}")
                        val reference = if (upstream != null && git.read("merge-base", local, upstream, allowMissing = true) != upstream) {
                            upstream
                        } else local
                        git.read("merge-base", head, reference)
                    }
                    if (base != announcedBase) {
                        fail("The merge base in the Codex review prompt differs from the selected Git comparison. Restart /review.")
                    }
                    val changes = git.readDiff(isolated, objects, query, base)
                    "Changes against $branch (merge base $base):\n${changes.ifEmpty { "(none)" }}"
                }
                "commit" -> {
                    val sha = target.request.stringAt("sha")?.let(git::resolveCommit)
                        ?: fail("The selected review commit could not be resolved.")
                    val changes = git.readCommitDiff(isolated, objects, query, sha)
                    "Changes in commit $sha:\n${changes.ifEmpty { "(none)" }}"
                }
                else -> fail("The selected review target has no supported Git diff.")
            }
        }
    }

    private fun readSnapshot(
        isPending: () -> Boolean,
        worktree: Boolean = true,
        read: (git: ReadSession, isolated: Path, objects: Path, branch: String?, head: String) -> String,
    ): GitReadResult {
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
            val branch = if (worktree) git.branch() else null
            val commit = if (worktree) git.read("rev-parse", "--verify", "--quiet", "HEAD", allowMissing = true) else ""
            if (commit.isNotEmpty() && (commit.length != hashSize * 2 || !commit.all { it in '0'..'9' || it in 'a'..'f' })) {
                fail("Git returned an invalid HEAD object ID.")
            }
            if (worktree && commit.isEmpty() && branch == null) fail("Git could not resolve HEAD.")
            val config = if (worktree) git.safeStatusConfig() else ""
            val indexBytes = if (worktree) boundedFile(index, MAX_INDEX_BYTES) else null
            if (indexBytes != null) checkIndex(indexBytes, hashSize, git)
            val excludeBytes = if (worktree) boundedFile(exclude, MAX_EXCLUDE_BYTES) else null
            val tempRoot = Path.of(System.getProperty("java.io.tmpdir")).toRealPath()
            if (tempRoot.startsWith(git.worktree)) fail("Git reading requires a temporary directory outside the workspace.")
            git.checkPending()
            val isolated = Files.createTempDirectory(tempRoot, "ai-code-git-status-")
            val changes = try {
                // Run worktree reads against a private index and config without external filter commands.
                // The original worktree and object store are only used as inputs.
                Files.createDirectory(isolated.resolve("refs"))
                Files.createDirectory(isolated.resolve("objects"))
                Files.createDirectory(isolated.resolve("info"))
                val formatConfig = if (objectFormat == "sha256") "\trepositoryformatversion = 1\n[extensions]\n\tobjectformat = sha256\n" else ""
                Files.writeString(isolated.resolve("config"), "[core]\n\tbare = false\n$config$formatConfig")
                Files.writeString(isolated.resolve("HEAD"), if (commit.isEmpty()) "ref: refs/heads/ai-code-status\n" else "$commit\n")
                indexBytes?.let { Files.write(isolated.resolve("index"), it) }
                excludeBytes?.let { Files.write(isolated.resolve("info/exclude"), it) }
                read(git, isolated, objects, branch, commit)
            } finally {
                for (file in listOf("index.lock", "index", "HEAD", "config", "info/exclude", "info", "refs", "objects", "")) {
                    runCatching { Files.deleteIfExists(isolated.resolve(file)) }
                }
            }
            git.checkPending()
            if (changes.toByteArray(Charsets.UTF_8).size > MAX_OUTPUT_BYTES) fail("Git returned too much data to display.")
            GitReadResult(true, changes)
        } catch (error: GitStatusReadException) {
            GitReadResult(false, error.message.orEmpty())
        } catch (_: IOException) {
            GitReadResult(false, "Git could not read the recorded workspace.")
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

        fun resolveCommit(ref: String): String? {
            if (!ref.isSingleLine()) return null
            return read("rev-parse", "--verify", "--quiet", "--end-of-options", "$ref^{commit}", allowMissing = true)
                .takeIf { it.isNotEmpty() }
        }

        fun readStatus(gitDir: Path, objects: Path): String = run(
            excludesConfig() + listOf("status", "--porcelain=v1", "--untracked-files=normal", "--ignore-submodules=dirty", "--no-renames"),
            gitDir = gitDir, objects = objects,
        )

        fun readDiff(gitDir: Path, objects: Path, query: GitDiffQuery, vararg comparison: String): String =
            runDiff(listOf("diff"), comparison.toList(), gitDir, objects, query)

        fun readCommitDiff(gitDir: Path, objects: Path, query: GitDiffQuery, commit: String): String =
            runDiff(listOf("show", "--format=", "--diff-merges=first-parent", "--root"), listOf(commit), gitDir, objects, query)

        fun readUntracked(gitDir: Path, objects: Path, query: GitDiffQuery, limit: Int): String {
            val paths = run(
                excludesConfig() + listOf("--literal-pathspecs", "ls-files", "--others", "--exclude-standard", "-z", "--") + query.pathspecs,
                gitDir = gitDir, objects = objects, preserveOutput = true,
            ).split('\u0000').filter(String::isNotEmpty)
            if (query.namesOnly) return paths.joinToString("\n") { "??\t" + JsonPrimitive(it) }
            var remaining = limit
            return paths.joinToString("\n\n") { name ->
                checkPending()
                if (!GitDiffQuery.isLiteralPath(name)) fail("An untracked file has a path that cannot be read safely.")
                val file = worktree.resolve(name)
                if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || file.toRealPath() != file) {
                    fail("An untracked file is not a regular file in the selected Git root: $name")
                }
                val header = "Untracked file: $name\n"
                remaining -= header.toByteArray().size + 2
                if (remaining < 0) fail("Untracked changes exceed the output limit. List the changed paths and read them individually.")
                val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(maxOf(remaining + 1, BINARY_PROBE_BYTES)) }
                val content = untrackedText(bytes, remaining)
                remaining -= content.toByteArray().size
                if (remaining < 0) fail("Untracked changes exceed the output limit. List the changed paths and read them individually.")
                header + content
            }
        }

        private fun untrackedText(bytes: ByteArray, limit: Int): String {
            val omitted = "Binary or non-UTF-8 file. Content omitted."
            if (0.toByte() in bytes) return omitted
            val complete = bytes.size <= limit
            val text = CharBuffer.allocate(bytes.size)
            // A bounded read can end in the middle of a UTF-8 character.
            val decoded = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes), text, complete)
            if (decoded.isError) return omitted
            if (!complete) fail("Untracked changes exceed the output limit. List the changed paths and read them individually.")
            return text.flip().toString()
        }

        private fun excludesConfig(): List<String> {
            val configured = read("config", "--path", "--null", "--get", "core.excludesFile", allowMissing = true)
            return if (configured.isEmpty()) emptyList() else listOf("-c", "core.excludesFile=${configured.removeSuffix("\u0000")}")
        }

        private fun runDiff(command: List<String>, revisions: List<String>, gitDir: Path, objects: Path, query: GitDiffQuery): String {
            val format = if (query.namesOnly) listOf("--name-status") else emptyList()
            return run(listOf("--literal-pathspecs") + command + DIFF_OPTIONS + format + revisions + "--" + query.pathspecs,
                gitDir = gitDir, objects = objects, preserveOutput = !query.namesOnly)
        }

        fun checkPending() {
            if (!isPending() || Thread.currentThread().isInterrupted) fail("The Git read was cancelled.")
            if (System.nanoTime() - deadline >= 0) fail("The Git read timed out.")
        }

        private fun run(
            args: List<String>, allowMissing: Boolean = false, gitDir: Path? = null, objects: Path? = null,
            preserveOutput: Boolean = false,
        ): String {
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
                val result = bytes.toString(Charsets.UTF_8)
                return if (preserveOutput) result else result.replace("\r\n", "\n").trimEnd('\r', '\n')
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
        const val BINARY_PROBE_BYTES = 8192
        const val MAX_INDEX_BYTES = 32 * 1024 * 1024
        const val MAX_EXCLUDE_BYTES = 1024 * 1024
        val DIFF_OPTIONS = listOf("--no-ext-diff", "--no-textconv", "--no-color", "--find-renames", "--ignore-submodules=dirty")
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

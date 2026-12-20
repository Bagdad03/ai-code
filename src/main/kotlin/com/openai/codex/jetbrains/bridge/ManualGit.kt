package com.openai.codex.jetbrains.bridge

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal sealed interface GitConfirmation {
    val root: Path

    data class Commit(
        override val root: Path,
        val branch: String,
        val files: List<String>,
        val message: String,
    ) : GitConfirmation

    data class Push(
        override val root: Path,
        val remote: String,
        val endpoint: String,
        val sourceBranch: String,
        val destinationRef: String,
        val commit: String,
    ) : GitConfirmation
}

internal class PreparedGitOperation(val confirmation: GitConfirmation, val execute: () -> String)

/** Git runs in IDEA's process context. Only prepared, typed operations can mutate the repository. */
internal class ManualGit(
    private val workspace: Path,
    private val flushAppliedFile: (Path) -> Unit,
) {
    private val appliedFiles = mutableMapOf<Pair<String, Path>, String>()

    fun rememberApplied(threadId: String, path: Path, reviewedContent: String) {
        val fingerprint = runCatching {
            flushAppliedFile(path)
            val bytes = Files.readAllBytes(path)
            val disk = decodeOpenDiffDisk(bytes)
            if (disk != null && normalizeOpenDiffText(disk.content) == reviewedContent) fingerprint(bytes) else null
        }.getOrNull()
        synchronized(appliedFiles) {
            val key = threadId to path
            if (fingerprint == null) appliedFiles.remove(key) else appliedFiles[key] = fingerprint
        }
    }

    fun prepare(threadId: String, request: ManualGitRequest): PreparedGitOperation {
        val workDir = workspace.toRealPath()
        val executable = findGit() ?: fail("Git was not found on IDEA's PATH.")
        val repo = Path.of(GitCommand(executable, workDir).text("rev-parse", "--show-toplevel")).toRealPath()
        val git = GitCommand(executable, repo)
        val head = git.head()
        return when (request) {
            is ManualGitRequest.Commit -> prepareCommit(git, head, workDir, threadId, request)
            ManualGitRequest.Push -> preparePush(git, head)
        }
    }

    private fun prepareCommit(
        git: GitCommand,
        head: GitHead,
        workspaceRoot: Path,
        threadId: String,
        request: ManualGitRequest.Commit,
    ): PreparedGitOperation {
        git.checkCommitState()
        val filters = git.disabledFilters()
        val files = git.withAttributeIndex(head) { index ->
            request.files.mapNotNull { name ->
                val input = runCatching { Path.of(name) }.getOrElse { fail("Invalid Git file path.") }
                if (input.root != null || input.any { it.toString() == ".." }) fail("Use project-relative Git file paths.")
                val path = workspaceRoot.resolve(input).normalize()
                val bytes = approvedBytes(threadId, path)
                val relative = git.root.relativize(path.toRealPath()).joinToString("/")
                val entry = git.trackedEntry(head, relative)
                if (entry == null) git.checkIgnored(relative, index)
                git.checkFilter(relative, index)
                val blob = git.hash(relative, bytes, filters, index)
                CommitFile(path, relative, entry?.first ?: "100644", bytes, blob).takeUnless { blob == entry?.second }
            }
        }
        if (files.isEmpty()) fail("The selected files have no reviewed changes to commit.")
        if (files.map(CommitFile::path).toSet().size != files.size) fail("List each Git file once.")
        val confirmation = GitConfirmation.Commit(git.root, head.branch, files.map(CommitFile::relative), request.message)
        return PreparedGitOperation(confirmation) {
            if (git.head() != head) fail("The branch or HEAD changed after review. Request a new commit confirmation.")
            git.checkCommitState()
            val currentFilters = git.disabledFilters()
            for (file in files) if (!approvedBytes(threadId, file.path).contentEquals(file.bytes)) {
                fail("An approved file changed after confirmation opened.")
            }
            val commit = git.commit(head, files, request.message, currentFilters)
            synchronized(appliedFiles) {
                for (file in files) appliedFiles.remove(threadId to file.path, fingerprint(file.bytes))
            }
            "Committed ${files.size} reviewed file(s) on ${head.branch} at $commit."
        }
    }

    private fun approvedBytes(threadId: String, path: Path): ByteArray {
        val expected = synchronized(appliedFiles) { appliedFiles[threadId to path] }
            ?: fail("Every file in a Manual commit needs Apply in an editable diff in this dialog.")
        if (path.toRealPath() != path || !Files.isRegularFile(path, NOFOLLOW_LINKS)) fail("An approved file path changed.")
        val bytes = Files.readAllBytes(path)
        if (fingerprint(bytes) != expected) fail("An approved file changed. Review it again before committing.")
        return bytes
    }

    private fun preparePush(git: GitCommand, head: GitHead): PreparedGitOperation {
        val destination = git.pushDestination(head)
        val confirmation = GitConfirmation.Push(
            git.root, destination.remote, safeEndpoint(destination.endpoint), head.branch, destination.ref, head.commit,
        )
        return PreparedGitOperation(confirmation) {
            if (git.head() != head || git.pushDestination(head) != destination) {
                fail("The branch, HEAD, or upstream changed. Request a new push confirmation.")
            }
            git.push(head, destination)
            "Pushed ${head.commit} to ${destination.remote}/${destination.ref.removePrefix("refs/heads/")}."
        }
    }

    private fun safeEndpoint(endpoint: String): String {
        if ("://" !in endpoint) return endpoint
        val scheme = endpoint.substringBefore("://")
        val rest = endpoint.substringAfter("://").substringBefore('?').substringBefore('#')
        return "$scheme://${rest.substringBefore('/').substringAfterLast('@')}${rest.dropWhile { it != '/' }}"
    }

    private fun fingerprint(bytes: ByteArray): String =
        java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}

private data class CommitFile(val path: Path, val relative: String, val mode: String, val bytes: ByteArray, val blob: String)
private data class PushDestination(val remote: String, val ref: String, val endpoint: String)
private data class GitHead(val ref: String, val commit: String) {
    val branch get() = ref.removePrefix("refs/heads/")
}

internal class ManualGitException(message: String) : IOException(message)
private fun fail(message: String): Nothing = throw ManualGitException(message)

private class GitCommand(private val executable: Path, val root: Path) {
    fun head(): GitHead {
        val ref = text("symbolic-ref", "--quiet", "HEAD")
        if (!ref.startsWith("refs/heads/")) fail("Check out a local branch to use Manual Git.")
        return GitHead(ref, text("rev-parse", "--verify", "HEAD"))
    }

    fun checkCommitState() {
        val active = listOf("MERGE_HEAD", "CHERRY_PICK_HEAD", "REVERT_HEAD", "rebase-merge", "rebase-apply", "sequencer")
        val paths = text("rev-parse", "--path-format=absolute", *active.flatMap { listOf("--git-path", it) }.toTypedArray())
        if (paths.lineSequence().any { Files.exists(Path.of(it), NOFOLLOW_LINKS) }) {
            fail("Resolve the current merge, rebase or cherry-pick before using Manual Git.")
        }
        if (run(listOf("config", "--type=bool", "--get", "commit.gpgSign"), allowed = setOf(0, 1)).trimEnd() == "true") {
            fail("This repository requires signed commits. Use IDEA's Git commit interface to sign the change.")
        }
    }

    fun <T> withAttributeIndex(head: GitHead, use: (Path) -> T): T {
        // Even a read of a split index can update sharedindex metadata. Read attributes
        // against the committed tree and the working copy using an index outside .git.
        val directory = Files.createTempDirectory("ai-code-git-review-")
        val index = directory.resolve("index")
        try {
            run(listOf("read-tree", head.commit), index = index)
            return use(index)
        } finally {
            Files.deleteIfExists(index.resolveSibling("index.lock"))
            Files.deleteIfExists(index)
            Files.deleteIfExists(directory)
        }
    }

    fun trackedEntry(head: GitHead, relative: String): Pair<String, String>? {
        val entry = text("--literal-pathspecs", "ls-tree", "-z", head.commit, "--", relative)
        if (entry.isEmpty()) return null
        val fields = entry.substringBefore('\t').split(' ')
        val mode = fields[0]
        if (mode != "100644" && mode != "100755") fail("Only regular Git files can be committed in Manual.")
        return mode to fields[2]
    }

    fun disabledFilters(): Map<String, String> {
        val result = run(listOf("config", "--null", "--name-only", "--get-regexp", "^filter\\..*\\.(clean|process|required)$"), allowed = setOf(0, 1))
        return result.split('\u0000').filter(String::isNotEmpty).associateWith { key ->
            if (key.endsWith(".required")) "false" else ""
        }
    }

    fun checkIgnored(file: String, index: Path) {
        if (run(listOf("check-ignore", "--no-index", "--", file), index = index, allowed = setOf(0, 1)).isNotEmpty()) {
            fail("Manual Git cannot add a file excluded by Git ignore rules.")
        }
    }

    fun checkFilter(file: String, index: Path) {
        val value = run(listOf("check-attr", "-z", "filter", "--", file), index = index).split('\u0000').getOrNull(2)
        if (value != "unspecified" && value != "unset") fail("Manual Git cannot commit a file that uses a Git clean filter. Review the file in Git's commit interface.")
    }

    fun hash(file: String, bytes: ByteArray, filters: Map<String, String>, index: Path, write: Boolean = false): String =
        run(listOf("hash-object", "--stdin", "--path=$file") + if (write) listOf("-w") else emptyList(),
            bytes, index, config = filters).trimEnd()

    fun commit(head: GitHead, files: List<CommitFile>, message: String, filters: Map<String, String>): String {
        val index = Path.of(text("rev-parse", "--path-format=absolute", "--git-path", "index"))
        val lock = index.resolveSibling("${index.fileName}.lock")
        try {
            Files.createFile(lock)
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            fail("Git's index is busy. Wait for the other Git operation and try again.")
        }
        var ownsLock = true
        try {
            if (head() != head) fail("The current branch changed before committing.")
            checkCommitState()
            val transaction = Files.createTempDirectory(index.parent, "ai-code-commit-")
            val commitIndex = transaction.resolve("commit-index")
            val workIndex = transaction.resolve("work-index")
            try {
                run(listOf("read-tree", head.commit), index = commitIndex)
                if (Files.exists(index)) Files.copy(index, workIndex)
                else run(listOf("read-tree", head.commit), index = workIndex)
                if (run(listOf("ls-files", "--unmerged", "-z"), index = workIndex).isNotEmpty()) fail("Resolve conflicts in the Git index before using Manual Git.")
                val selected = files.map(CommitFile::relative).toSet()
                val unrelated = unrelatedIndexEntries(workIndex, selected)
                for (file in files) {
                    if (trackedEntry(head, file.relative) == null) checkIgnored(file.relative, commitIndex)
                    checkFilter(file.relative, commitIndex)
                    if (hash(file.relative, file.bytes, filters, commitIndex, write = true) != file.blob) fail("Git attributes changed before committing.")
                }
                val entries = files.joinToString("") { "${it.mode} ${it.blob}\t${it.relative}\u0000" }.encodeToByteArray()
                run(listOf("update-index", "-z", "--index-info"), entries, commitIndex)
                run(listOf("update-index", "-z", "--index-info"), entries, workIndex)
                val tree = run(listOf("write-tree"), index = commitIndex).trimEnd()
                val changed = run(listOf(
                    "diff-tree", "--no-commit-id", "--no-renames", "--no-ext-diff",
                    "--name-only", "-r", "-z", head.commit, tree,
                ), index = commitIndex).split('\u0000').filter(String::isNotEmpty).toSet()
                if (changed != selected || unrelatedIndexEntries(workIndex, selected) != unrelated) {
                    fail("A selected path overlaps another tracked or staged path. Review the affected paths in IDEA.")
                }
                val commit = run(listOf("commit-tree", tree, "-p", head.commit, "--no-gpg-sign", "-F", "-"), message.encodeToByteArray()).trimEnd()
                Files.newOutputStream(lock).use { output -> Files.newInputStream(workIndex).use { it.copyTo(output) } }
                text("update-ref", "-m", "AI Code Manual commit", head.ref, commit, head.commit)
                try {
                    Files.move(lock, index, ATOMIC_MOVE, REPLACE_EXISTING)
                    ownsLock = false
                } catch (_: IOException) {
                    text("update-ref", "-m", "AI Code index update failed", head.ref, head.commit, commit)
                    fail("Git could not install the new index. The branch was restored.")
                }
                return commit
            } finally {
                // Git can leave a private index lock behind when interrupted.
                for (name in listOf("commit-index", "work-index", "commit-index.lock", "work-index.lock")) {
                    runCatching { Files.deleteIfExists(transaction.resolve(name)) }
                }
                runCatching { Files.deleteIfExists(transaction) }
            }
        } finally {
            if (ownsLock) Files.deleteIfExists(lock)
        }
    }

    private fun unrelatedIndexEntries(index: Path, selected: Set<String>): List<String> {
        // Latin-1 keeps arbitrary Git path bytes distinct, including non-UTF-8 paths on Unix.
        val selectedBytes = selected.map { it.encodeToByteArray().toString(Charsets.ISO_8859_1) }.toSet()
        return run(listOf("ls-files", "--stage", "-z"), index = index, charset = Charsets.ISO_8859_1)
            .split('\u0000').filter { it.isNotEmpty() && it.substringAfter('\t') !in selectedBytes }
    }

    fun pushDestination(head: GitHead): PushDestination {
        val fields = text("for-each-ref", "--format=%(upstream:remotename)%00%(upstream:remoteref)", head.ref).split('\u0000')
        val remote = fields.firstOrNull()?.takeIf { it.isNotBlank() && it != "." && !it.startsWith('-') }
            ?: fail("Configure an upstream remote for the current branch before pushing.")
        val ref = fields.getOrNull(1)?.takeIf { it.startsWith("refs/heads/") }
            ?: fail("The upstream must point to a branch.")
        val endpoint = text("remote", "get-url", "--push", "--all", remote)
        if (endpoint.isBlank() || endpoint.any(Char::isISOControl)) fail("The upstream must have one push URL.")
        return PushDestination(remote, ref, endpoint)
    }

    fun push(head: GitHead, destination: PushDestination) {
        // A unique URL alias uses the reviewed destination exactly once and avoids remote-specific
        // mirror, push refspec, push-option and receive-pack settings.
        val alias = "ai-code-push:${UUID.randomUUID()}"
        val config = mapOf("url.${destination.endpoint}.insteadOf" to alias, "http.followRedirects" to "false")
        val remoteTip = run(listOf("ls-remote", "--refs", "--exit-code", alias, destination.ref), network = true, config = config)
            .trimEnd().split('\t').takeIf { it.size == 2 && it[1] == destination.ref }?.first()
            ?: fail("Could not verify the existing upstream branch.")
        if (remoteTip == head.commit) return
        if (!remoteTip.matches(Regex("[0-9a-f]{40}|[0-9a-f]{64}"))) fail("The remote returned an invalid object ID.")
        if (runCatching { text("merge-base", "--is-ancestor", remoteTip, head.commit) }.isFailure) {
            fail("Push refused because the upstream cannot be fast-forwarded. Fetch and review the remote changes first.")
        }
        run(listOf(
            "push", "--no-verify", "--no-follow-tags", "--no-signed",
            "--recurse-submodules=no", "--force-with-lease=${destination.ref}:$remoteTip",
            "--", alias, "${head.commit}:${destination.ref}",
        ), network = true, config = config + ("push.pushOption" to ""))
    }

    fun text(vararg args: String): String = run(args.toList()).trimEnd('\r', '\n')

    private fun run(
        args: List<String>,
        input: ByteArray? = null,
        index: Path? = null,
        network: Boolean = false,
        allowed: Set<Int> = setOf(0),
        config: Map<String, String> = emptyMap(),
        charset: java.nio.charset.Charset = Charsets.UTF_8,
    ): String {
        val hooks = if (java.io.File.separatorChar == '\\') "NUL" else "/dev/null"
        val process = ProcessBuilder(
            listOf(executable.toString(), "-c", "core.hooksPath=$hooks", "-c", "core.fsmonitor=false",
                "-c", "core.splitIndex=false", "-c", "i18n.commitEncoding=UTF-8") + args,
        ).directory(root.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).apply {
            environment().apply {
                keys.removeIf { it.startsWith("GIT_", ignoreCase = true) }
                put("GIT_OPTIONAL_LOCKS", "0")
                put("GIT_NO_LAZY_FETCH", "1")
                put("GIT_NO_REPLACE_OBJECTS", "1")
                put("GIT_TERMINAL_PROMPT", "0")
                put("GIT_ALLOW_PROTOCOL", if (network) "https:http:ssh:git:file" else "")
                index?.let { put("GIT_INDEX_FILE", it.toString()) }
                put("GIT_CONFIG_COUNT", config.size.toString())
                config.entries.forEachIndexed { index, (key, value) ->
                    put("GIT_CONFIG_KEY_$index", key)
                    put("GIT_CONFIG_VALUE_$index", value)
                }
            }
        }.start()
        val output = AtomicReference<ByteArray>()
        val outputLimit = 64 * 1024 * 1024
        val reader = Thread.startVirtualThread { runCatching { process.inputStream.use { output.set(it.readNBytes(outputLimit)) } } }
        val writer = Thread.startVirtualThread { runCatching { process.outputStream.use { if (input != null) it.write(input) } } }
        try {
            if (!process.waitFor(if (network) 120 else 15, TimeUnit.SECONDS)) fail("The Git operation timed out.")
            reader.join(1_000)
            val bytes = output.get()
            if (process.exitValue() !in allowed || bytes == null || bytes.size == outputLimit) {
                val command = args.firstOrNull { !it.startsWith('-') }.orEmpty()
                fail("Git $command failed. Check the repository, upstream and Git credentials in IDEA.")
            }
            return bytes.toString(charset)
        } finally {
            if (process.isAlive) {
                process.descendants().use { descendants -> descendants.forEach { it.destroyForcibly() } }
                process.destroyForcibly()
            }
            reader.interrupt()
            writer.interrupt()
        }
    }
}

private fun findGit(): Path? {
    val executable = if (java.io.File.separatorChar == '\\') "git.exe" else "git"
    return System.getenv("PATH").orEmpty().split(java.io.File.pathSeparatorChar).asSequence()
        .mapNotNull { item -> runCatching { Path.of(item.trim('"')) }.getOrNull()?.takeIf(Path::isAbsolute) }
        .map { it.resolve(executable) }
        .firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
}

package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

class GitStatusReadTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `reads staged unstaged and untracked changes without updating the real index`() {
        val root = repository()
        Files.writeString(root.resolve("staged.txt"), "Staged change\n")
        git(root, "add", "staged.txt")
        Files.writeString(root.resolve("tracked.txt"), "Working tree change\n")
        Files.writeString(root.resolve("untracked.txt"), "Untracked file\n")
        val index = root.resolve(".git/index")
        val bytes = Files.readAllBytes(index)
        val mtime = Files.getLastModifiedTime(index)

        val result = GitStatusRead(root).status { true }

        assertTrue(result.detail, result.success)
        assertEquals(listOf("## feature", "M  staged.txt", " M tracked.txt", "?? untracked.txt"), result.detail.lines())
        assertArrayEquals(bytes, Files.readAllBytes(index))
        assertEquals(mtime, Files.getLastModifiedTime(index))
    }

    @Test
    fun `review diff uses the selected worktree and keeps staged and unstaged changes separate`() {
        val selected = repository()
        val other = repository()
        Files.writeString(other.resolve("tracked.txt"), "Other repository\n")
        Files.writeString(selected.resolve("tracked.txt"), "Staged change\n")
        git(selected, "add", "tracked.txt")
        Files.writeString(selected.resolve("tracked.txt"), "Unstaged change\n")
        git(selected, "config", "diff.external", "exit 7")
        val index = selected.resolve(".git/index")
        val bytes = Files.readAllBytes(index)
        val mtime = Files.getLastModifiedTime(index)

        val target = GitReviewTarget(JsonObject(mapOf("type" to JsonPrimitive("uncommittedChanges"))))
        val result = GitStatusRead(selected).diff(target, GitDiffQuery()) { true }

        assertTrue(result.detail, result.success)
        assertTrue(result.detail, result.detail.substringBefore("Unstaged changes:").contains("+Staged change"))
        assertTrue(result.detail, result.detail.substringAfter("Unstaged changes:").contains("+Unstaged change"))
        assertFalse(result.detail.contains("Other repository"))
        assertArrayEquals(bytes, Files.readAllBytes(index))
        assertEquals(mtime, Files.getLastModifiedTime(index))
    }

    @Test
    fun `base branch review compares the current worktree with the merge base`() {
        val root = repository()
        git(root, "branch", "main")
        Files.writeString(root.resolve("tracked.txt"), "Committed change\n")
        git(root, "commit", "-am", "Topic commit")
        Files.writeString(root.resolve("staged.txt"), "Working tree change\n")
        val target = GitReviewTarget(JsonObject(mapOf("type" to JsonPrimitive("baseBranch"), "branch" to JsonPrimitive("main"))))
        val query = GitDiffQuery(mergeBase = git(root, "rev-parse", "main").trim())

        val result = GitStatusRead(root).diff(target, query) { true }

        assertTrue(result.detail, result.success)
        assertTrue(result.detail, result.detail.contains("Changes against main (merge base "))
        assertTrue(result.detail, result.detail.contains("+Committed change"))
        assertTrue(result.detail, result.detail.contains("+Working tree change"))
        assertFalse(GitStatusRead(root).diff(target, query) { false }.success)
    }

    @Test
    fun `large review diffs can be read one literal path at a time`() {
        val root = repository()
        Files.writeString(root.resolve("tracked.txt"), "A".repeat(90).plus("\n").repeat(400))
        Files.writeString(root.resolve("staged.txt"), "B".repeat(90).plus("\n").repeat(400))
        val reader = GitStatusRead(root)
        val target = GitReviewTarget(JsonObject(mapOf("type" to JsonPrimitive("uncommittedChanges"))))

        assertFalse(reader.diff(target, GitDiffQuery()) { true }.success)
        val paths = reader.diff(target, GitDiffQuery(namesOnly = true)) { true }
        assertTrue(paths.detail, paths.success)
        assertTrue(paths.detail.contains("M\tstaged.txt"))
        assertTrue(paths.detail.contains("M\ttracked.txt"))
        val patch = reader.diff(target, GitDiffQuery(path = "tracked.txt")) { true }
        assertTrue(patch.success)
        assertTrue(patch.detail.contains("+++ b/tracked.txt"))
        assertFalse(patch.detail.contains("staged.txt"))
        assertTrue(reader.diff(target, GitDiffQuery(path = "*.txt")) { true }.detail.endsWith("(none)"))
    }

    @Test
    fun `uncommitted review includes only nonignored untracked files`() {
        val root = repository()
        Files.writeString(root.resolve(".gitignore"), "ignored.txt\n")
        git(root, "add", ".gitignore")
        git(root, "commit", "-m", "Ignore a fixture file")
        Files.writeString(root.resolve(".git/info/exclude"), "excluded.txt\n")
        Files.writeString(root.resolve(".git/local-ignore"), "configured.txt\n")
        git(root, "config", "core.excludesFile", ".git/local-ignore")
        Files.writeString(root.resolve("ignored.txt"), "Ignored content\n")
        Files.writeString(root.resolve("excluded.txt"), "Excluded content\n")
        Files.writeString(root.resolve("configured.txt"), "Content ignored by local config\n")
        Files.writeString(root.resolve("new.txt"), "Untracked review content\n")
        val reader = GitStatusRead(root)
        val target = GitReviewTarget(JsonObject(mapOf("type" to JsonPrimitive("uncommittedChanges"))))

        val names = reader.diff(target, GitDiffQuery(namesOnly = true)) { true }
        assertTrue(names.detail, names.success)
        assertEquals(listOf("??\t\"new.txt\""), names.detail.substringAfter("Untracked files:\n").lines())
        val all = reader.diff(target, GitDiffQuery()) { true }
        assertTrue(all.detail, all.success)
        assertEquals("Untracked file: new.txt\nUntracked review content\n", all.detail.substringAfter("Untracked files:\n"))
        assertEquals(all, reader.diff(target, GitDiffQuery(path = "new.txt")) { true })

        Files.writeString(root.resolve("new.txt"), "x".repeat(65_536))
        val oversized = reader.diff(target, GitDiffQuery(path = "new.txt")) { true }
        assertFalse(oversized.detail, oversized.success)
        assertTrue(oversized.detail, oversized.detail.contains("output limit"))
    }

    @Test
    fun `untracked binary files leave staged unstaged and untracked text readable`() {
        val root = repository()
        Files.writeString(root.resolve("staged.txt"), "Staged text\n")
        git(root, "add", "staged.txt")
        Files.writeString(root.resolve("tracked.txt"), "Unstaged text\n")
        Files.write(root.resolve("binary.bin"), ByteArray(128 * 1024))
        Files.write(root.resolve("non-utf8.dat"), byteArrayOf(0xff.toByte(), 0xfe.toByte()))
        Files.writeString(root.resolve("new.txt"), "New text\n")
        val reader = GitStatusRead(root)
        val target = GitReviewTarget(JsonObject(mapOf("type" to JsonPrimitive("uncommittedChanges"))))

        val all = reader.diff(target, GitDiffQuery()) { true }
        assertTrue(all.detail, all.success)
        assertTrue(all.detail, all.detail.contains("+Staged text\n"))
        assertTrue(all.detail, all.detail.contains("+Unstaged text\n"))
        assertTrue(all.detail, all.detail.contains("Untracked file: new.txt\nNew text\n"))
        assertTrue(all.detail, all.detail.contains("Untracked file: binary.bin\nBinary or non-UTF-8 file. Content omitted."))
        assertTrue(all.detail, all.detail.contains("Untracked file: non-utf8.dat\nBinary or non-UTF-8 file. Content omitted."))
        val binary = reader.diff(target, GitDiffQuery(path = "binary.bin")) { true }
        assertTrue(binary.detail, binary.success)
        assertTrue(binary.detail, binary.detail.contains("Untracked file: binary.bin\nBinary or non-UTF-8 file. Content omitted."))
    }

    @Test
    fun `patches preserve CRLF while path listings keep their normal format`() {
        val root = repository()
        Files.writeString(root.resolve("tracked.txt"), "Original\r\n")
        git(root, "add", "tracked.txt")
        val reader = GitStatusRead(root)
        val current = GitReviewTarget(JsonObject(mapOf("type" to JsonPrimitive("uncommittedChanges"))))
        val query = GitDiffQuery(path = "tracked.txt")
        val staged = reader.diff(current, query) { true }
        assertTrue(staged.detail, staged.success)
        assertTrue(staged.detail, staged.detail.contains("-Original\n+Original\r\n"))
        val listed = reader.diff(current, query.copy(namesOnly = true)) { true }
        assertTrue(listed.detail, listed.success)
        assertEquals("Staged changes:\nM\ttracked.txt\n\nUnstaged changes:\n(none)", listed.detail)

        git(root, "commit", "-m", "Change line endings")
        val commit = git(root, "rev-parse", "HEAD").trim()
        val target = GitReviewTarget(JsonObject(mapOf("type" to JsonPrimitive("commit"), "sha" to JsonPrimitive(commit))))
        val patch = reader.diff(target, query) { true }
        assertTrue(patch.detail, patch.success)
        assertTrue(patch.detail, patch.detail.endsWith("-Original\n+Original\r\n"))
    }

    @Test
    fun `one review keeps its merge base when the upstream advances`() {
        val root = repository()
        git(root, "branch", "main")
        git(root, "remote", "add", "origin", "https://example.invalid/review.git")
        git(root, "update-ref", "refs/remotes/origin/main", "main")
        git(root, "branch", "--set-upstream-to=origin/main", "main")
        Files.writeString(root.resolve("tracked.txt"), "Topic change\n")
        git(root, "commit", "-am", "Topic commit")
        val reader = GitStatusRead(root)
        val request = JsonObject(mapOf("type" to JsonPrimitive("baseBranch"), "branch" to JsonPrimitive("main")))
        val target = GitReviewTarget(request)
        val announced = git(root, "rev-parse", "main").trim()
        val query = GitDiffQuery(mergeBase = announced)
        val names = reader.diff(target, query.copy(namesOnly = true)) { true }
        assertTrue(names.detail, names.success)
        assertTrue(names.detail, names.detail.contains("M\ttracked.txt"))
        git(root, "update-ref", "refs/remotes/origin/main", "HEAD")

        val patch = reader.diff(target, query.copy(path = "tracked.txt")) { true }
        assertTrue(patch.detail, patch.success)
        assertEquals(names.detail.lineSequence().first(), patch.detail.lineSequence().first())
        assertTrue(patch.detail, patch.detail.contains("+Topic change"))
        val updated = git(root, "rev-parse", "HEAD").trim()
        val wrongForTurn = reader.diff(target, query.copy(mergeBase = updated)) { true }
        assertFalse(wrongForTurn.detail, wrongForTurn.success)
        assertTrue(wrongForTurn.detail, wrongForTurn.detail.contains("differs"))
        val next = reader.diff(GitReviewTarget(request), query.copy(mergeBase = updated)) { true }
        assertTrue(next.detail, next.success)
        assertTrue(next.detail, next.detail.endsWith("(none)"))
    }

    @Test
    fun `review reports a mismatch if the base advances after the prompt and before the first read`() {
        val root = repository()
        git(root, "branch", "main")
        val announced = git(root, "rev-parse", "main").trim()
        Files.writeString(root.resolve("tracked.txt"), "Topic change\n")
        git(root, "commit", "-am", "Topic commit")
        git(root, "update-ref", "refs/heads/main", "HEAD")
        val reader = GitStatusRead(root)
        val target = GitReviewTarget(JsonObject(mapOf("type" to JsonPrimitive("baseBranch"), "branch" to JsonPrimitive("main"))))

        val missing = reader.diff(target, GitDiffQuery()) { true }
        assertFalse(missing.detail, missing.success)
        assertTrue(missing.detail, missing.detail.contains("from the Codex review prompt"))
        val patch = reader.diff(target, GitDiffQuery(mergeBase = announced)) { true }
        assertFalse(patch.detail, patch.success)
        assertTrue(patch.detail, patch.detail.contains("differs from the selected Git comparison"))
    }

    @Test
    fun `both literal paths preserve a large rename with a small edit`() {
        val root = repository()
        val before = "old [file].txt"
        val after = "new [file].txt"
        val content = (1..2000).joinToString("\n", postfix = "\n") { "Line $it ${"x".repeat(40)}" }
        Files.writeString(root.resolve(before), content)
        git(root, "add", "--", before)
        git(root, "commit", "-m", "Add large file")
        git(root, "mv", "--", before, after)
        Files.writeString(root.resolve(after), content.replaceFirst("Line 1 ", "Edited line 1 "))
        git(root, "add", "--", after)
        val reader = GitStatusRead(root)
        val target = GitReviewTarget(JsonObject(mapOf("type" to JsonPrimitive("uncommittedChanges"))))

        val names = reader.diff(target, GitDiffQuery(namesOnly = true)) { true }
        assertTrue(names.detail, names.success)
        assertTrue(names.detail, names.detail.contains("\t$before\t$after"))
        assertFalse(reader.diff(target, GitDiffQuery(path = after)) { true }.success)
        val patch = reader.diff(target, GitDiffQuery(paths = listOf(before, after))) { true }
        assertTrue(patch.detail, patch.success)
        assertTrue(patch.detail, patch.detail.contains("rename from $before"))
        assertTrue(patch.detail, patch.detail.contains("rename to $after"))
        assertTrue(patch.detail, patch.detail.contains("+Edited line 1 "))
    }

    @Test
    fun `review shows submodule pointer changes while ignoring worktree dirt`() {
        val root = repository()
        val upstream = repository()
        git(root, "-c", "protocol.file.allow=always", "submodule", "add", "-b", "feature", upstream.toString(), "module")
        git(root, "commit", "-m", "Add module")
        val module = root.resolve("module")
        val reader = GitStatusRead(root)
        val target = GitReviewTarget(JsonObject(mapOf("type" to JsonPrimitive("uncommittedChanges"))))
        Files.writeString(module.resolve("tracked.txt"), "Child worktree dirt\n")
        val dirty = reader.diff(target, GitDiffQuery()) { true }
        assertTrue(dirty.detail, dirty.success)
        assertTrue(dirty.detail, dirty.detail.endsWith("(none)"))

        git(module, "-c", "user.name=AI Code Test", "-c", "user.email=test@example.invalid", "-c", "commit.gpgSign=false", "commit", "-am", "Update module")
        val unstaged = reader.diff(target, GitDiffQuery()) { true }
        assertTrue(unstaged.detail, unstaged.success)
        assertTrue(unstaged.detail, unstaged.detail.substringAfter("Unstaged changes:").contains("+Subproject commit "))
        git(root, "add", "module")
        val status = reader.status { true }
        assertTrue(status.detail, status.success)
        assertTrue(status.detail, status.detail.contains("M  module"))
        val names = reader.diff(target, GitDiffQuery(namesOnly = true)) { true }
        assertTrue(names.detail, names.success)
        assertTrue(names.detail, names.detail.contains("M\tmodule"))
        val patch = reader.diff(target, GitDiffQuery(path = "module")) { true }
        assertTrue(patch.detail, patch.success)
        assertTrue(patch.detail, patch.detail.substringBefore("Unstaged changes:").contains("-Subproject commit "))
        assertTrue(patch.detail, patch.detail.substringBefore("Unstaged changes:").contains("+Subproject commit "))
    }

    @Test
    fun `reads files with an external filter without running that filter`() {
        val root = repository()
        Files.writeString(root.resolve(".gitattributes"), "tracked.txt filter=fixture\n")
        git(root, "add", ".gitattributes")
        git(root, "config", "filter.fixture.clean", "exit 7")
        git(root, "config", "filter.fixture.required", "true")
        Files.writeString(root.resolve("tracked.txt"), "Different content\n")

        val result = GitStatusRead(root).status { true }

        assertTrue(result.detail, result.success)
        assertTrue(result.detail.contains(" M tracked.txt"))
    }

    @Test
    fun `leaves existing split index metadata alone`() {
        val root = repository()
        git(root, "update-index", "--split-index")
        val shared = Files.list(root.resolve(".git")).use { paths ->
            paths.filter { it.fileName.toString().startsWith("sharedindex.") }.findFirst().orElseThrow()
        }
        val mtime = Files.getLastModifiedTime(shared)

        val result = GitStatusRead(root).status { true }

        assertFalse(result.detail, result.success)
        assertTrue(result.detail.contains("split index", ignoreCase = true))
        assertEquals(mtime, Files.getLastModifiedTime(shared))
    }

    @Test
    fun `commit review reads objects with a split index and oversized exclude file`() {
        val root = repository()
        Files.writeString(root.resolve("tracked.txt"), "Committed text\n")
        git(root, "commit", "-am", "Commit to review")
        val commit = git(root, "rev-parse", "HEAD").trim()
        git(root, "update-index", "--split-index")
        Files.write(root.resolve(".git/info/exclude"), ByteArray(1024 * 1024 + 1))
        val index = root.resolve(".git/index")
        val previous = Files.readAllBytes(index)
        val target = GitReviewTarget(JsonObject(mapOf("type" to JsonPrimitive("commit"), "sha" to JsonPrimitive(commit))))

        val patch = GitStatusRead(root).diff(target, GitDiffQuery(path = "tracked.txt")) { true }
        assertTrue(patch.detail, patch.success)
        assertTrue(patch.detail, patch.detail.contains("+Committed text"))
        assertArrayEquals(previous, Files.readAllBytes(index))
    }

    @Test
    fun `uses a linked worktree index and rejects a different workspace root`() {
        val root = repository()
        val worktree = temp.root.toPath().resolve("linked")
        git(root, "worktree", "add", "-b", "linked-branch", worktree.toString())
        Files.writeString(worktree.resolve("tracked.txt"), "Linked modification\n")
        val nested = Files.createDirectory(worktree.resolve("nested"))

        val result = GitStatusRead(worktree).status { true }

        assertTrue(result.detail, result.success)
        assertEquals(listOf("## linked-branch", " M tracked.txt"), result.detail.lines())
        assertFalse(GitStatusRead(nested).status { true }.success)
    }

    @Test
    fun `resolves the current branch remote from local configuration`() {
        val root = repository()
        git(root, "remote", "add", "origin", "https://example.invalid/namespace/origin.git")
        git(root, "remote", "add", "upstream", "https://example.invalid/namespace/upstream.git")
        git(root, "config", "branch.feature.remote", "upstream")

        assertEquals("feature" to "https://example.invalid/namespace/upstream.git", GitStatusRead(root).branchRemote { true })

        git(root, "checkout", "--detach")
        assertNull(GitStatusRead(root).branchRemote { true })
    }

    @Test
    fun `cancelled operations return no repository data`() {
        val root = repository()
        git(root, "remote", "add", "origin", "https://example.invalid/namespace/origin.git")
        val reader = GitStatusRead(root)

        assertFalse(reader.status { false }.success)
        assertNull(reader.branchRemote { false })
    }

    private fun repository(): Path = temp.newFolder().toPath().also { root ->
        git(root, "init", "--initial-branch=feature")
        git(root, "config", "core.autocrlf", "false")
        git(root, "config", "user.name", "AI Code Test")
        git(root, "config", "user.email", "test@example.invalid")
        git(root, "config", "commit.gpgSign", "false")
        Files.writeString(root.resolve("staged.txt"), "Original\n")
        Files.writeString(root.resolve("tracked.txt"), "Original\n")
        git(root, "add", "staged.txt", "tracked.txt")
        git(root, "commit", "-m", "Initial")
    }

    private fun git(root: Path, vararg args: String): String {
        val process = ProcessBuilder(listOf("git", "-c", "core.hooksPath=${if (java.io.File.separatorChar == '\\') "NUL" else "/dev/null"}") + args)
            .directory(root.toFile()).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(output, 0, process.waitFor())
        return output
    }
}

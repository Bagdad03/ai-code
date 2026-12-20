package com.openai.codex.jetbrains.bridge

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

    private fun git(root: Path, vararg args: String) {
        val process = ProcessBuilder(listOf("git", "-c", "core.hooksPath=${if (java.io.File.separatorChar == '\\') "NUL" else "/dev/null"}") + args)
            .directory(root.toFile()).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(output, 0, process.waitFor())
    }
}

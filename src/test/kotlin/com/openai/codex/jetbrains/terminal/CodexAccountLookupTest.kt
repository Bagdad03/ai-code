package com.openai.codex.jetbrains.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class CodexAccountLookupTest {
    @Test
    fun `CLI discovery uses the IDEA PATH order and prefers an executable within the same directory`() {
        val temporary = java.nio.file.Files.createTempDirectory("aicode-path")
        try {
            val wrappers = java.nio.file.Files.createDirectory(temporary.resolve("with spaces;tools"))
            val binaries = java.nio.file.Files.createDirectory(temporary.resolve("bin"))
            val batch = java.nio.file.Files.createFile(wrappers.resolve("codex.cmd"))
            val exe = java.nio.file.Files.createFile(binaries.resolve("codex.exe"))
            val path = mapOf("Path" to "\"$wrappers\";$binaries")
            assertEquals(batch, findSystemCodex("", path, windows = true))
            assertEquals(exe, findSystemCodex(exe.toString(), path, windows = true))
            assertEquals(null, findSystemCodex(temporary.resolve("missing.exe").toString(), path, windows = true))
            val earlierExe = java.nio.file.Files.createFile(wrappers.resolve("codex.exe"))
            assertEquals(earlierExe, findSystemCodex("", path, windows = true))
        } finally {
            temporary.toFile().deleteRecursively()
        }
    }

}

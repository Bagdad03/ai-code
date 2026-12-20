package com.openai.codex.jetbrains.terminal

import com.openai.codex.jetbrains.actions.accountChooserLabels
import com.openai.codex.jetbrains.terminal.CodexAccountLookupResult.Status
import java.io.StringWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexAccountLookupTest {
    @Test
    fun `CLI discovery uses the IDEA PATH order and prefers an executable within the same directory`() {
        val temporary = java.nio.file.Files.createTempDirectory("aicode-path")
        try {
            val wrappers = java.nio.file.Files.createDirectory(temporary.resolve("with spaces"))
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

    @Test
    fun `reads the ChatGPT email from the account response`() {
        val input = """
            {"id":1,"result":{}}
            {"method":"account/updated","params":{"authMode":"chatgpt"}}
            {"id":2,"result":{"account":{"type":"chatgpt","email":"second@example.com"}}}
        """.trimIndent().reader().buffered()

        assertEquals(
            CodexAccountLookupResult.Email("second@example.com"),
            readCodexAccountEmail(input, StringWriter().buffered()),
        )
    }

    @Test
    fun `distinguishes signed out profile from an account without email`() {
        assertEquals(Status.SIGNED_OUT, accountResponse("""{"result":{"account":null}}"""))
        for (account in listOf("""{"type":"apiKey"}""", """{"type":"chatgpt","email":null}""")) {
            assertEquals(Status.NO_EMAIL, accountResponse("""{"result":{"account":$account}}"""))
        }
    }

    @Test
    fun `suggests checking the network only for a ChatGPT connection failure`() {
        for (message in listOf("workspace routing discovery failed", "workspace routing discovery timed out")) {
            val result = accountResponse("""{"error":{"code":-32603,"message":"$message"}}""")
            assertEquals(Status.CHATGPT_UNAVAILABLE, result)
            assertTrue(result.displayText.contains("network or proxy"))
        }
        val rejected = accountResponse(
            """{"error":{"code":-32603,"message":"workspace routing discovery unauthorized (401)"}}""",
        )
        assertEquals(Status.REQUEST_FAILED, rejected)
        assertFalse(rejected.displayText.contains("network"))
        assertEquals(Status.REQUEST_FAILED, accountResponse("""{"result":{}}"""))
    }

    @Test
    fun `a failure during initialization is distinct from an account request failure`() {
        val input = """{"id":1,"error":{"code":-32603,"message":"private startup detail"}}""".reader().buffered()
        val result = readCodexAccountEmail(input, StringWriter().buffered())

        assertEquals(Status.STARTUP_FAILED, result)
        assertFalse(result.displayText.contains("private startup detail"))
    }

    @Test
    fun `retries when App Server closes the connection before replying`() {
        val email = CodexAccountLookupResult.Email("test@example.invalid")
        for (incompleteReply in listOf("", """{"id":1,"result":{}}""")) {
            var attempts = 0
            val result = lookupWithAccountRetry {
                if (attempts++ == 0) {
                    readCodexAccountEmail(incompleteReply.reader().buffered(), StringWriter().buffered())
                } else {
                    accountResponse("""{"result":{"account":{"type":"chatgpt","email":"test@example.invalid"}}}""")
                }
            }
            assertEquals(email, result)
            assertEquals(2, attempts)
        }
    }

    @Test
    fun `retries a transient failure once and returns the second result`() {
        val email = CodexAccountLookupResult.Email("test@example.invalid")
        for (first in listOf(Status.STARTUP_TIMEOUT, Status.ACCOUNT_TIMEOUT, Status.CHATGPT_UNAVAILABLE)) {
            val results = listOf(first, email).iterator()
            assertEquals(email, lookupWithAccountRetry(results::next))
        }
    }

    @Test
    fun `preserves a repeated failure and never retries a conclusive result`() {
        var attempts = 0
        val failed = lookupWithAccountRetry {
            attempts++
            Status.CHATGPT_UNAVAILABLE
        }
        assertEquals(Status.CHATGPT_UNAVAILABLE, failed)
        assertEquals(2, attempts)

        for (status in listOf(Status.SIGNED_OUT, Status.NO_EMAIL, Status.STARTUP_FAILED, Status.REQUEST_FAILED)) {
            val results = listOf(status).iterator()
            assertEquals(status, lookupWithAccountRetry(results::next))
        }
    }

    @Test
    fun `lists both profile names with their emails even when the addresses match`() {
        val results = linkedMapOf(
            CodexAccountProfile.SECONDARY to CodexAccountLookupResult.Email("same_name&team@example.com"),
            CodexAccountProfile.PRIMARY to CodexAccountLookupResult.Email("same_name&team@example.com"),
        )
        assertEquals(
            listOf("Primary account · same_name&team@example.com", "Second account · same_name&team@example.com"),
            accountChooserLabels(results),
        )
    }

    @Test
    fun `keeps a button for each profile when account information is unavailable`() {
        val results = mapOf(
            CodexAccountProfile.PRIMARY to Status.CHATGPT_UNAVAILABLE,
            CodexAccountProfile.SECONDARY to Status.SIGNED_OUT,
        )
        assertEquals(
            listOf("Primary account · Check network or proxy", "Second account · Not signed in"),
            accountChooserLabels(results),
        )
    }


    private fun accountResponse(responseWithoutId: String): CodexAccountLookupResult {
        val reply = """{"id":2,${responseWithoutId.drop(1)}"""
        val input = "{\"id\":1,\"result\":{}}\n$reply".reader().buffered()
        return readCodexAccountEmail(input, StringWriter().buffered())
    }
}

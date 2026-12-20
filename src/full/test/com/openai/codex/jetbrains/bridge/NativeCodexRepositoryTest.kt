package com.openai.codex.jetbrains.bridge

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.HexFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NativeCodexRepositoryTest {
    @get:Rule val temporary = TemporaryFolder()
    private val key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    @Test
    fun `new tabs get verified generations and keep the last working pair on failure`() {
        val source = temporary.newFolder("source").toPath()
        val launched = mutableListOf<String>()
        val repository = NativeCodexRepository(source, temporary.newFolder("cache").toPath(), key.public, "0.1.25") {
            val contents = Files.readString(it)
            launched += contents
            if (contents == "unlaunchable") throw IOException("App Server failed to initialize")
        }
        assertNull(repository.activeExecutable)

        publish(source, 1, "first")
        repository.refresh()
        val first = requireNotNull(repository.activeExecutable)
        assertEquals("first", Files.readString(first))
        assertEquals("host-1", Files.readString(first.resolveSibling("codex-code-mode-host.exe")))

        publish(source, 2, "second")
        repository.refresh()
        val second = requireNotNull(repository.activeExecutable)
        assertNotEquals(first, second)
        assertEquals("first", Files.readString(first))
        assertEquals("host-1", Files.readString(first.resolveSibling("codex-code-mode-host.exe")))
        assertEquals("host-2", Files.readString(second.resolveSibling("codex-code-mode-host.exe")))

        publish(source, 3, "unlaunchable")
        repository.refresh()
        assertEquals(second, repository.activeExecutable)
        publish(source, 3, "same failed generation")
        repository.refresh()
        assertEquals(second, repository.activeExecutable)

        publish(source, 4, "fourth")
        Files.writeString(source.resolve("4/codex-code-mode-host.exe"), "modified after signing")
        repository.refresh()
        assertEquals(second, repository.activeExecutable)
        assertEquals("second", Files.readString(second))
        assertEquals(listOf("first", "second", "unlaunchable"), launched)
    }

    @Test
    fun `reuses a verified cached generation after restarting the updater`() {
        val source = temporary.newFolder("source").toPath()
        val cache = temporary.newFolder("cache").toPath()
        publish(source, 1, "first")
        val starting = NativeCodexRepository(source, cache, key.public, "0.1.25") {}
        starting.refresh()

        val restarted = NativeCodexRepository(source, cache, key.public, "0.1.25") {}
        restarted.refresh()
        assertEquals(requireNotNull(starting.activeExecutable), restarted.activeExecutable)
        assertEquals(1L, Files.list(cache).use { it.count() })

        Files.writeString(starting.activeExecutable!!.resolveSibling("codex-code-mode-host.exe"), "host-X")
        val afterTampering = NativeCodexRepository(source, cache, key.public, "0.1.25") {
            throw AssertionError("Tampered cache was executed")
        }
        afterTampering.refresh()
        assertNull(afterTampering.activeExecutable)
    }

    @Test
    fun `never executes a package with a missing signature or mismatched plugin version`() {
        val source = temporary.newFolder("source").toPath()
        val repository = NativeCodexRepository(source, temporary.newFolder("cache").toPath(), key.public, "0.1.25") {
            throw AssertionError("Untrusted package was executed")
        }
        publish(source, 1, "unsigned", signed = false)
        repository.refresh()
        assertNull(repository.activeExecutable)
        publish(source, 2, "incompatible", pluginVersion = "0.1.24")
        repository.refresh()
        assertNull(repository.activeExecutable)
        publish(source, 3, "tampered manifest")
        Files.writeString(source.resolve("current.manifest"), Files.readString(source.resolve("current.manifest")) + "\n")
        repository.refresh()
        assertNull(repository.activeExecutable)
    }

    private fun publish(
        source: Path,
        generation: Int,
        composer: String,
        signed: Boolean = true,
        pluginVersion: String = "0.1.25",
    ) {
        val folder = Files.createDirectories(source.resolve(generation.toString()))
        val manifest = buildString {
            appendLine("aicode-native-windows-x86_64-v1")
            appendLine(pluginVersion)
            appendLine(generation)
            for ((file, content) in mapOf("codex.exe" to composer, "codex-code-mode-host.exe" to "host-$generation")) {
                val bytes = content.toByteArray()
                Files.write(folder.resolve(file), bytes)
                val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
                appendLine("$file ${bytes.size} $digest")
            }
        }.toByteArray()
        val signature = Signature.getInstance("Ed25519").apply {
            initSign(key.private)
            update(manifest)
        }.sign()
        Files.write(source.resolve("current.manifest"), manifest)
        Files.write(source.resolve("current.sig"), if (signed) signature else ByteArray(signature.size))
    }
}

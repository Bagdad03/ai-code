package com.openai.codex.jetbrains.bridge

import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.util.HexFormat

/** The terminal receives a path inside an immutable generation and keeps it for the life of the tab. */
internal class NativeCodexRepository(
    private val source: Path,
    private val cache: Path,
    private val key: PublicKey,
    private val pluginVersion: String,
    private val probe: (Path) -> Unit,
) {
    @Volatile
    var activeExecutable: Path? = null
        private set

    private var attemptedGeneration = 0L

    @Synchronized
    fun refresh(checkCanceled: () -> Unit = {}): String? {
        checkCanceled()
        val manifest = try {
            readManifest() ?: return null
        } catch (error: IOException) {
            return "Codex native update manifest rejected: ${error.message}"
        } catch (error: GeneralSecurityException) {
            return "Codex native update signature rejected: ${error.message}"
        }
        if (manifest.generation <= attemptedGeneration) return null

        val status = try {
            val executable = stage(manifest, checkCanceled)
            activeExecutable = executable
            "Codex native update activated generation ${manifest.generation}"
        } catch (error: IOException) {
            "Codex native update rejected generation ${manifest.generation}: ${error.message}"
        }
        attemptedGeneration = manifest.generation
        return status
    }

    private fun readManifest(): Manifest? {
        val current = source.resolve("current.manifest")
        if (Files.notExists(current)) return null
        val bytes = Files.newInputStream(current).use { it.readNBytes(4097) }
        val signature = Files.newInputStream(source.resolve("current.sig")).use { it.readNBytes(65) }
        if (bytes.size > 4096 || signature.size != 64 || !Signature.getInstance("Ed25519").run {
                initVerify(key)
                update(bytes)
                verify(signature)
            }
        ) throw IOException("Manifest signature is invalid")

        val lines = bytes.decodeToString().trimEnd('\r', '\n').lines()
        if (lines.size != 5 || lines[0] != "aicode-native-windows-x86_64-v1" || lines[1] != pluginVersion) {
            throw IOException("Manifest targets a different AI Code build or platform")
        }
        val generation = lines[2].toLongOrNull()?.takeIf { it > 0 } ?: throw IOException("Invalid generation")
        val artifacts = FILES.zip(lines.drop(3)).map { (name, line) ->
            val fields = line.split(' ')
            val size = fields.getOrNull(1)?.toLongOrNull()
            if (fields.size != 3 || fields[0] != name || size == null || size !in 1..MAX_FILE_BYTES ||
                !SHA256.matches(fields[2])
            ) throw IOException("Invalid manifest entry for $name")
            Artifact(name, size, fields[2])
        }
        val fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        return Manifest(generation, fingerprint, artifacts)
    }

    private fun stage(manifest: Manifest, checkCanceled: () -> Unit): Path {
        val destination = cache.resolve("generation-${manifest.generation}-${manifest.fingerprint}")
        val executable = destination.resolve(FILES.first())
        if (Files.isDirectory(destination, NOFOLLOW_LINKS)) {
            for (artifact in manifest.artifacts) {
                verifyFile(destination.resolve(artifact.name), OutputStream.nullOutputStream(), artifact, checkCanceled)
            }
            probe(executable)
            checkCanceled()
            return executable
        }

        val staged = Files.createTempDirectory(Files.createDirectories(cache), ".staging-")
        try {
            for (artifact in manifest.artifacts) {
                val input = source.resolve(manifest.generation.toString()).resolve(artifact.name)
                Files.newOutputStream(staged.resolve(artifact.name), CREATE_NEW, WRITE).use { output ->
                    verifyFile(input, output, artifact, checkCanceled)
                }
            }
            checkCanceled()
            probe(staged.resolve(FILES.first()))
            checkCanceled()
            Files.move(staged, destination, ATOMIC_MOVE)
            return executable
        } finally {
            FILES.forEach { runCatching { Files.deleteIfExists(staged.resolve(it)) } }
            runCatching { Files.deleteIfExists(staged) }
        }
    }

    private fun verifyFile(input: Path, target: OutputStream, artifact: Artifact, checkCanceled: () -> Unit) {
        if (!Files.isRegularFile(input, NOFOLLOW_LINKS) || Files.size(input) != artifact.size) {
            throw IOException("Missing file or unexpected size: ${artifact.name}")
        }
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        Files.newInputStream(input, NOFOLLOW_LINKS).use { sourceFile ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                checkCanceled()
                val count = sourceFile.read(buffer)
                if (count < 0) break
                total += count
                if (total > artifact.size) throw IOException("Unexpected size: ${artifact.name}")
                digest.update(buffer, 0, count)
                target.write(buffer, 0, count)
            }
        }
        if (total != artifact.size || HexFormat.of().formatHex(digest.digest()) != artifact.sha256) {
            throw IOException("SHA-256 mismatch: ${artifact.name}")
        }
    }

    private data class Manifest(val generation: Long, val fingerprint: String, val artifacts: List<Artifact>)
    private data class Artifact(val name: String, val size: Long, val sha256: String)

    private companion object {
        val FILES = listOf("codex.exe", "codex-code-mode-host.exe")
        val SHA256 = Regex("[0-9a-f]{64}")
        const val MAX_FILE_BYTES = 512L * 1024 * 1024
    }
}

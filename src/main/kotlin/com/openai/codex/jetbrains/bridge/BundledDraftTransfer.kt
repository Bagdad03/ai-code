package com.openai.codex.jetbrains.bridge

import com.intellij.util.concurrency.AppExecutorUtil
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** A private snapshot retained across replacement attempts until the new TUI acknowledges it. */
internal class BundledDraftTransfer private constructor(
    val id: String,
    val threadId: String,
    private val directory: Path,
) : AutoCloseable {
    fun awaitCapture(): CompletableFuture<Boolean> = awaitMarker(directory, "draft.json", "draft-capture-failed")

    override fun close() = removeDraftDirectory(directory)

    companion object {
        const val REQUEST = "draft-capture.json"
        const val RESTORED = "draft-restored"
        const val RESTORE_FAILED = "draft-restore-failed"
        const val IMAGES = "draft-images"

        fun request(state: Path, threadId: String): BundledDraftTransfer {
            val id = UUID.randomUUID().toString()
            val directory = state.resolveSibling("codex-jetbrains-draft-$id")
            val ownerOnly = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
            try {
                Files.createDirectory(directory, ownerOnly)
            } catch (_: UnsupportedOperationException) {
                Files.createDirectory(directory)
            }
            val transfer = BundledDraftTransfer(id, threadId, directory)
            val request = buildJsonObject {
                put("thread_id", threadId)
                put("transfer_id", id)
            }
            try {
                val staged = Files.createTempFile(state, "draft-request-", ".tmp")
                try {
                    Files.writeString(staged, request.toString())
                    Files.move(staged, state.resolve(REQUEST), StandardCopyOption.ATOMIC_MOVE)
                } finally {
                    Files.deleteIfExists(staged)
                }
            } catch (error: Exception) {
                transfer.close()
                throw error
            }
            return transfer
        }

        fun awaitMarker(directory: Path, success: String, failure: String): CompletableFuture<Boolean> {
            val result = CompletableFuture<Boolean>()
            val poll = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay({
                when {
                    Files.isRegularFile(directory.resolve(success)) -> result.complete(true)
                    Files.isRegularFile(directory.resolve(failure)) || Files.notExists(directory) -> result.complete(false)
                    else -> Unit
                }
            }, 0, 100, TimeUnit.MILLISECONDS)
            return result.completeOnTimeout(false, 20, TimeUnit.SECONDS).whenComplete { _, _ -> poll.cancel(false) }
        }

        fun removeDraftDirectory(directory: Path) {
            runCatching {
                Files.walk(directory).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }
    }
}

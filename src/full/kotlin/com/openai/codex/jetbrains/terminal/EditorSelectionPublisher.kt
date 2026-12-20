package com.openai.codex.jetbrains.terminal

import com.intellij.openapi.diagnostic.Logger
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

/** Publishes the live selection of the active tab. The terminal carries submitted snapshots. */
internal class EditorSelectionPublisher : TerminalSelectionPublisher {
    private var destination: Path? = null
    private var snapshot: Snapshot? = null
    private var published = true
    private var closed = false

    @Synchronized
    override fun publish(file: Path?, selection: EditorSelection?) {
        if (closed) return
        val previous = snapshot
        val next = selection?.let {
            val id = previous?.takeIf { current -> current.selection.hasSameRange(it) }?.id ?: UUID.randomUUID().toString()
            Snapshot(id, it)
        }
        val moved = destination != file
        if (moved) destination?.let { write(it, null) }
        destination = file
        snapshot = next
        if (file != null && (moved || previous != next || !published)) published = write(file, next)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        destination?.let { write(it, null) }
        destination = null
        snapshot = null
    }

    private fun write(file: Path, value: Snapshot?): Boolean = try {
        if (value == null) {
            Files.deleteIfExists(file)
        } else {
            replaceTabStateFile(file, value.toJson())
        }
        true
    } catch (error: IOException) {
        // An old snapshot would describe the wrong selection if replacement failed.
        if (value != null) runCatching { Files.deleteIfExists(file) }
        if (Files.isDirectory(file.parent)) logger.warn("Could not update AI Code editor selection", error)
        false
    }

    private data class Snapshot(val id: String, val selection: EditorSelection) {
        fun toJson(): String = buildJsonObject {
            put("id", id)
            put("path", selection.path)
            put("startLine", selection.startLine)
            put("endLine", selection.endLine)
            put("text", selection.text)
        }.toString()
    }

    private companion object {
        val logger: Logger = Logger.getInstance(EditorSelectionPublisher::class.java)
    }
}

internal fun replaceTabStateFile(file: Path, text: String) {
    val temporary = Files.createTempFile(file.parent, "${file.fileName}-", ".tmp")
    try {
        Files.writeString(temporary, text)
        Files.move(temporary, file, ATOMIC_MOVE, REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(temporary)
    }
}

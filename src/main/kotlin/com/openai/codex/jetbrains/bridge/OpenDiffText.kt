package com.openai.codex.jetbrains.bridge

import com.intellij.diff.comparison.ComparisonManager
import com.intellij.diff.comparison.ComparisonPolicy
import com.intellij.diff.comparison.DiffTooBigException
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.progress.EmptyProgressIndicator
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

internal fun normalizeOpenDiffText(text: String): String =
    text.replace("\r\n", "\n").replace('\r', '\n')

internal fun isOpenDiffText(text: String): Boolean =
    '\u0000' !in text && StandardCharsets.UTF_8.newEncoder().canEncode(text)

/** An overlapping line change returns null and must be resolved by the reviewer. */
internal fun mergeOpenDiffLines(
    base: String,
    live: String,
    reviewer: String,
    comparisonManager: () -> ComparisonManager,
): String? {
    if (base == live || live == reviewer) return reviewer
    if (base == reviewer) return live

    val baseLines = base.split('\n')
    val comparison = comparisonManager()
    val changes = try {
        comparison.lineEdits(base, baseLines, live) to comparison.lineEdits(base, baseLines, reviewer)
    } catch (_: DiffTooBigException) {
        return null
    }
    val (liveEdits, reviewerEdits) = changes

    val merged = mutableListOf<String>()
    var baseOffset = 0
    var liveIndex = 0
    var reviewerIndex = 0
    while (liveIndex < liveEdits.size || reviewerIndex < reviewerEdits.size) {
        val current = liveEdits.getOrNull(liveIndex)
        val approved = reviewerEdits.getOrNull(reviewerIndex)
        val edit = when {
            current == null -> checkNotNull(approved).also { reviewerIndex++ }
            approved == null -> current.also { liveIndex++ }
            current == approved -> current.also {
                liveIndex++
                reviewerIndex++
            }
            current.precedes(approved) -> current.also { liveIndex++ }
            approved.precedes(current) -> approved.also { reviewerIndex++ }
            else -> return null
        }
        merged += baseLines.subList(baseOffset, edit.start)
        merged += edit.replacement
        baseOffset = edit.end
    }
    merged += baseLines.subList(baseOffset, baseLines.size)
    return merged.joinToString("\n")
}

private fun ComparisonManager.lineEdits(base: String, baseLines: List<String>, text: String): List<LineEdit> {
    val lines = text.split('\n')
    val indicator = EmptyProgressIndicator(ModalityState.nonModal())
    return buildList {
        for (fragment in compareLines(base, text, ComparisonPolicy.DEFAULT, indicator)) {
            val start = fragment.startLine1
            val end = fragment.endLine1
            val replacement = lines.subList(fragment.startLine2, fragment.endLine2)
            if (end - start == replacement.size) {
                for ((index, line) in replacement.withIndex()) {
                    val position = start + index
                    if (baseLines[position] != line) add(LineEdit(position, position + 1, listOf(line)))
                }
            } else {
                add(LineEdit(start, end, replacement))
            }
        }
    }
}

private data class LineEdit(val start: Int, val end: Int, val replacement: List<String>) {
    fun precedes(other: LineEdit): Boolean =
        end <= other.start && (start != other.start || other.end != other.start)
}

/** Reads the actual persisted preimage, despite a possibly stale VFS or cached editor document. */
internal fun readOpenDiffDisk(path: Path): OpenDiffSourceSnapshot? = decodeOpenDiffDisk(Files.readAllBytes(path))

internal fun decodeOpenDiffDisk(bytes: ByteArray): OpenDiffSourceSnapshot? {
    val (charset, bom) = when {
        bytes.hasPrefix(0xEF, 0xBB, 0xBF) -> StandardCharsets.UTF_8 to 3
        bytes.hasPrefix(0xFF, 0xFE) -> StandardCharsets.UTF_16LE to 2
        bytes.hasPrefix(0xFE, 0xFF) -> StandardCharsets.UTF_16BE to 2
        else -> StandardCharsets.UTF_8 to 0
    }
    val text = try {
        charset.newDecoder().decode(ByteBuffer.wrap(bytes, bom, bytes.size - bom)).toString()
    } catch (_: CharacterCodingException) {
        return null
    }
    if (!isOpenDiffText(text)) return null
    val firstBreak = text.indexOfFirst { it == '\r' || it == '\n' }
    val separator = when {
        firstBreak == -1 -> null
        text.startsWith("\r\n", firstBreak) -> "\r\n"
        else -> text[firstBreak].toString()
    }
    return OpenDiffSourceSnapshot(
        text,
        diskFormat = OpenDiffDiskFormat(charset, bytes.take(bom), separator),
    )
}

private fun ByteArray.hasPrefix(vararg prefix: Int): Boolean =
    size >= prefix.size && prefix.indices.all { this[it].toInt() and 0xFF == prefix[it] }

package com.openai.codex.jetbrains.terminal

import com.intellij.terminal.JBTerminalWidget
import com.intellij.terminal.ui.TerminalWidget
import com.jediterm.terminal.TerminalMode
import com.jediterm.terminal.TextStyle
import com.jediterm.terminal.model.JediTerminal
import java.awt.Rectangle
import java.awt.event.KeyEvent

/** Reads the live Codex input without changing the terminal buffer. */
internal class CodexTerminalScreen private constructor(
    private val classic: JBTerminalWidget,
    private val terminal: JediTerminal,
) {
    val panel get() = classic.terminalPanel
    val font get() = classic.settingsProvider.terminalFont

    fun hasEmptyComposer(): Boolean =
        terminal.isModelEnabled(TerminalMode.BracketedPasteMode) && input()?.empty == true

    fun input(): CodexTerminalInput? {
        val buffer = panel.terminalTextBuffer
        if (!buffer.tryLock()) return null
        try {
            val column = terminal.cursorX - 1
            val row = terminal.cursorY - 1
            if (column < 0 || row < 0 || row >= buffer.screenLinesCount) return null
            val line = buffer.getLine(row)
            val text = line.text
            val prompt = text.indexOf('\u203a')
            if (prompt < 0 || text.take(prompt).isNotBlank() || text.getOrNull(prompt + 1) != ' ') return null
            val start = prompt + 2
            val cursor = column - start
            if (cursor < 0) return null
            val value = text.drop(start).trimEnd()
            // Codex renders the placeholder at the cursor with the DIM attribute.
            val empty = cursor == 0 && value.isNotEmpty() &&
                line.getStyleAt(start)?.hasOption(TextStyle.Option.DIM) == true
            return CodexTerminalInput(value, cursor, empty, start, row)
        } finally {
            buffer.unlock()
        }
    }

    /** Require the ordinary stock prompt and a visible row before offering a terminal paste. */
    fun emptyPromptBounds(): Rectangle? {
        if (!liveInputVisible()) return null
        val input = input() ?: return null
        if (!input.empty || input.text != "Ask Codex to do anything") return null
        val size = terminal.size
        if (size.columns < 12 || size.rows == 0) return null
        val cellWidth = panel.pixelWidth / size.columns
        val cellHeight = panel.pixelHeight / size.rows
        val left = panel.pixelWidth - cellWidth * (size.columns - input.promptColumn)
        val bounds = Rectangle(left, input.row * cellHeight, panel.pixelWidth - left, cellHeight)
        return bounds.takeIf { !it.isEmpty && panel.visibleRect.contains(it) }
    }

    /** A visible native composer that can receive an automatic paste at its cursor. */
    fun referenceInput(requireShowing: Boolean = true): NativeReferenceInput? {
        if (!liveInputVisible(requireShowing)) return null
        val buffer = panel.terminalTextBuffer
        if (!buffer.tryLock()) return null
        try {
            val row = terminal.cursorY - 1
            val column = terminal.cursorX - 1
            val lines = List(buffer.screenLinesCount) { buffer.getLine(it).text }
            val start = PROMPT_PREFIX.length
            if (row !in lines.indices || column < start) return null
            val first = (row downTo 0).firstOrNull { !lines[it].startsWith("  ") && lines[it].isNotBlank() } ?: return null
            if (!lines[first].startsWith(PROMPT_PREFIX) ||
                buffer.getLine(first).getStyleAt(0)?.hasOption(TextStyle.Option.BOLD) != true ||
                first > 0 && lines[first - 1].isNotBlank()
            ) return null

            val below = lines.drop(row + 1)
            if (below.none(String::isBlank) || below.any { it.trimStart().startsWith("Vim: ") }) return null
            val firstText = lines[first].drop(start)
            val cursorText = lines[row].take(column).padEnd(column).drop(start)
            if (firstText.startsWith('/') || firstText.startsWith('!') ||
                cursorText.substringAfterLast(' ').let { it.startsWith('@') || it.startsWith('$') }
            ) return null

            val empty = row == first && column == start && firstText.isNotBlank() &&
                buffer.getLine(first).getStyleAt(start)?.hasOption(TextStyle.Option.DIM) == true
            val end = row + below.takeWhile(String::isNotBlank).size
            val text = lines.subList(first, end + 1).joinToString("") { it.drop(start).trimEnd() }
            return NativeReferenceInput(text, empty)
        } finally {
            buffer.unlock()
        }
    }

    fun eraseUntouchedReference(reference: String): String? =
        terminal.getCodeForKey(KeyEvent.VK_BACK_SPACE, 0)?.toString(Charsets.US_ASCII)
            ?.repeat(reference.codePointCount(0, reference.length))

    /** Returns editing keys only when the cursor is in a visible, ordinary draft. */
    fun draftEraseKeys(): String? {
        if (!liveInputVisible()) return null
        val buffer = panel.terminalTextBuffer
        if (!buffer.tryLock()) return null
        try {
            val row = terminal.cursorY - 1
            val column = terminal.cursorX - 1
            if (row !in 0 until buffer.screenLinesCount || column < 0) return null
            val lines = List(buffer.screenLinesCount) { buffer.getLine(it).text }
            val first = (row downTo 0).firstOrNull { !lines[it].startsWith("  ") && lines[it].isNotBlank() }
                ?: return null
            val prompt = lines[first]
            val start = PROMPT_PREFIX.length
            if (!prompt.startsWith(PROMPT_PREFIX) || column < start ||
                buffer.getLine(first).getStyleAt(0)?.hasOption(TextStyle.Option.BOLD) != true ||
                first > 0 && lines[first - 1].isNotBlank()
            ) return null
            if (buffer.getLine(first).getStyleAt(start)?.hasOption(TextStyle.Option.DIM) == true) return null
            val firstText = prompt.drop(start)
            if (firstText.startsWith('/') || firstText.startsWith('!')) return null
            val cursorText = lines[row].take(column).trimStart()
            if (cursorText.substringAfterLast(' ').startsWith('@') ||
                cursorText.substringAfterLast(' ').startsWith('$')
            ) return null
            val below = lines.drop(row + 1)
            if (below.none(String::isBlank) || below.any { it.trimStart().startsWith("Vim: ") }) return null
            val before = lines.subList(first, row).sumOf { (it.length - start).coerceAtLeast(0) + 1 } + column - start
            // Use an upper bound after the cursor so wrapped lines, blank lines, and the footer
            // do not require guessing how Codex counted graphemes. Delete at the end is a no-op.
            val after = (lines[row].length - column).coerceAtLeast(0) + below.sumOf { it.length + 1 }
            if (firstText.isBlank() && before == 0 && lines[row].drop(start).isBlank()) return null
            val delete = terminal.getCodeForKey(KeyEvent.VK_DELETE, 0)?.toString(Charsets.US_ASCII) ?: return null
            val backspace = terminal.getCodeForKey(KeyEvent.VK_BACK_SPACE, 0)?.toString(Charsets.US_ASCII) ?: return null
            return delete.repeat(after) + backspace.repeat(before)
        } finally {
            buffer.unlock()
        }
    }

    private fun liveInputVisible(requireShowing: Boolean = true) = (!requireShowing || panel.isShowing) &&
        panel.verticalScrollModel.value == 0 &&
        panel.selection == null && terminal.isModelEnabled(TerminalMode.BracketedPasteMode)

    companion object {
        private const val PROMPT_PREFIX = "\u203a "

        fun find(widget: TerminalWidget): CodexTerminalScreen? {
            val classic = JBTerminalWidget.asJediTermWidget(widget) ?: return null
            val terminal = classic.terminal as? JediTerminal ?: return null
            return CodexTerminalScreen(classic, terminal)
        }
    }
}

internal data class NativeReferenceInput(val text: String, val empty: Boolean)

internal data class CodexTerminalInput(
    val text: String,
    val cursor: Int,
    val empty: Boolean,
    val promptColumn: Int,
    val row: Int,
)

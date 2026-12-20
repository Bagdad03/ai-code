package com.openai.codex.jetbrains.terminal

import com.intellij.openapi.util.CheckedDisposable
import com.intellij.openapi.util.Disposer
import com.jediterm.terminal.model.TextBufferChangesListener
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.event.ChangeListener

/** Codex rebuilds inline scrollback on resize. Keep the line the reader was looking at across that rebuild. */
internal fun keepCodexScrollbackPosition(screen: CodexTerminalScreen, lifetime: CheckedDisposable) {
    val panel = screen.panel
    val buffer = panel.terminalTextBuffer
    val range = panel.verticalScrollModel
    val anchor = AtomicReference<ScrollbackAnchor?>()
    val pending = AtomicReference<ScrollbackAnchor?>()
    var stableSize = panel.size
    var ticks = 0

    fun capture() {
        if (!buffer.tryLock()) return
        try {
            val position = range.value
            val historySize = buffer.historyLinesCount
            val selected = if (position in -historySize until 0 && !buffer.isUsingAlternateBuffer) {
                (position until minOf(position + 6, 0)).mapNotNull { row ->
                    buffer.getLine(row).text.trim().takeIf { it.length >= 8 }?.let { row - position to it }
                }.takeIf { it.isNotEmpty() }?.let { ScrollbackAnchor(historySize + position, it) }
            } else null
            anchor.set(selected)
        } finally {
            buffer.unlock()
        }
    }

    val restore = Timer(80, null)
    restore.addActionListener {
        val target = pending.get()
        if (target == null || lifetime.isDisposed) {
            restore.stop()
        } else {
            if (buffer.tryLock()) {
                val position = try {
                    if (buffer.isUsingAlternateBuffer) null else target.find(buffer.historyLinesCount) { index ->
                        buffer.getLine(index).text.trim()
                    }
                } finally {
                    buffer.unlock()
                }
                if (position != null && pending.get() === target && position >= range.minimum) range.value = position
            }
            // ConPTY and the TUI can redraw several times for one resize.
            if (++ticks >= 15) {
                pending.compareAndSet(target, null)
                restore.stop()
                capture()
            }
        }
    }

    fun restoreAfterRedraw() {
        val current = anchor.get() ?: return
        if (!pending.compareAndSet(null, current)) return
        SwingUtilities.invokeLater {
            if (lifetime.isDisposed) return@invokeLater
            ticks = 0
            restore.restart()
        }
    }

    val resized = object : ComponentAdapter() {
        override fun componentResized(event: ComponentEvent) {
            stableSize = panel.size
            restoreAfterRedraw()
        }
    }
    val rangeListener = ChangeListener {
        when {
            range.valueIsAdjusting -> {
                pending.set(null)
                capture()
            }
            pending.get() != null -> Unit
            panel.size != stableSize -> restoreAfterRedraw()
            else -> capture()
        }
    }

    val redraw = object : TextBufferChangesListener {
        override fun historyCleared() = restoreAfterRedraw()
        override fun widthResized() = restoreAfterRedraw()
    }
    val manualScroll = object : MouseAdapter() {
        override fun mouseWheelMoved(event: MouseWheelEvent) { pending.set(null) }
        override fun mousePressed(event: MouseEvent) { pending.set(null) }
    }
    range.addChangeListener(rangeListener)
    buffer.addChangesListener(redraw)
    panel.addComponentListener(resized)
    panel.addMouseWheelListener(manualScroll)
    panel.addMouseListener(manualScroll)
    Disposer.register(lifetime) {
        buffer.removeChangesListener(redraw)
        SwingUtilities.invokeLater {
            restore.stop()
            range.removeChangeListener(rangeListener)
            panel.removeComponentListener(resized)
            panel.removeMouseWheelListener(manualScroll)
            panel.removeMouseListener(manualScroll)
        }
    }
}

internal data class ScrollbackAnchor(val oldIndex: Int, val samples: List<Pair<Int, String>>) {
    fun find(historySize: Int, textAt: (Int) -> String): Int? {
        // Reflow may wrap a sample differently. Choose the closest match for each sampled line.
        for ((offset, previous) in samples) {
            val prefix = previous.take(24)
            val index = (0 until historySize).asSequence()
                .filter { textAt(it - historySize).startsWith(prefix) }
                .minByOrNull { kotlin.math.abs(it - oldIndex - offset) } ?: continue
            return (index - offset).coerceAtLeast(0) - historySize
        }
        return null
    }
}

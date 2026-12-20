package com.openai.codex.jetbrains.terminal

import com.intellij.ide.IdeEventQueue
import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.terminal.ui.TerminalWidget
import com.openai.codex.jetbrains.bridge.CodexModeController
import java.awt.AWTEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.InputMethodEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent

internal class SystemCodexTerminalKeys(
    private val widget: TerminalWidget,
    private val modes: CodexModeController,
    lifetime: Disposable,
    private val screen: CodexTerminalScreen?,
) {
    private var escapeHeld = false
    private var referenceTabHeld = false
    private var stagedInput: StagedInput? = null
    var dismissEditorSelection: (() -> Boolean)? = null
    var keepReferenceDraftOnTab: (() -> Boolean)? = null
    var inputRevision: Long = 0
        private set

    fun protectStagedDraftFromTab() {
        val snapshot = modes.snapshot()
        val thread = snapshot.threadId ?: return
        stagedInput = StagedInput(thread, snapshot.promptRevision, inputRevision)
    }

    private fun keepStagedDraft(): Boolean {
        val staged = stagedInput?.takeIf { it.inputRevision == inputRevision } ?: return false
        val snapshot = modes.snapshot()
        return staged.thread == snapshot.threadId && staged.promptRevision == snapshot.promptRevision
    }

    init {
        screen?.panel?.let { panel ->
            val focusListener = object : FocusAdapter() {
                override fun focusLost(event: FocusEvent) {
                    escapeHeld = false
                    referenceTabHeld = false
                }
            }
            panel.addFocusListener(focusListener)
            Disposer.register(lifetime) { panel.removeFocusListener(focusListener) }
        }
        IdeEventQueue.getInstance().addDispatcher(object : IdeEventQueue.NonLockedEventDispatcher {
            override fun dispatch(e: AWTEvent): Boolean {
                if (widget.hasFocus() && (e is InputMethodEvent || e is MouseEvent && e.id == MouseEvent.MOUSE_PRESSED)) {
                    inputRevision++
                }
                return e is KeyEvent && handleKey(e)
            }
        }, lifetime)
    }

    private fun handleKey(event: KeyEvent): Boolean {
        if (event.isConsumed || !widget.hasFocus()) return false
        val isTab = event.keyCode == KeyEvent.VK_TAB || event.id == KeyEvent.KEY_TYPED && event.keyChar == '\t'
        if (isTab && (referenceTabHeld || event.id == KeyEvent.KEY_PRESSED && event.modifiersEx == 0 &&
                (keepStagedDraft() || keepReferenceDraftOnTab?.invoke() == true))
        ) {
            referenceTabHeld = event.id != KeyEvent.KEY_RELEASED
            event.consume()
            return true
        }
        val isEscape = event.keyCode == KeyEvent.VK_ESCAPE ||
            event.id == KeyEvent.KEY_TYPED && event.keyChar == '\u001b'
        if (isEscape && escapeHeld) {
            if (event.id == KeyEvent.KEY_RELEASED) escapeHeld = false
            event.consume()
            return true
        }
        if (event.id != KeyEvent.KEY_PRESSED) return false
        if (event.keyCode !in MODIFIER_KEYS) inputRevision++
        if (event.modifiersEx != 0) return false
        if (event.keyCode == KeyEvent.VK_BACK_SPACE && modes.snapshot().canSubmit &&
            screen?.hasEmptyComposer() == true && dismissEditorSelection?.invoke() == true
        ) {
            event.consume()
            return true
        }
        if (!isEscape) return false
        val snapshot = modes.snapshot()
        if (!snapshot.canSubmit || snapshot.ideaPromptActivity?.waitingInTerminal == true) return false
        val keys = screen?.draftEraseKeys()
        val dismissed = (screen?.hasEmptyComposer() == true || keys != null) &&
            dismissEditorSelection?.invoke() == true
        if (!dismissed && (keys == null || !write(keys))) return false
        escapeHeld = true
        event.consume()
        return true
    }

    private fun write(text: String): Boolean {
        val connector = widget.ttyConnector?.takeIf { it.isConnected } ?: return false
        return runCatching { connector.write(text) }.isSuccess
    }

    private data class StagedInput(val thread: String, val promptRevision: Long, val inputRevision: Long)

    private companion object {
        val MODIFIER_KEYS = setOf(KeyEvent.VK_CONTROL, KeyEvent.VK_ALT, KeyEvent.VK_SHIFT, KeyEvent.VK_META)
    }
}

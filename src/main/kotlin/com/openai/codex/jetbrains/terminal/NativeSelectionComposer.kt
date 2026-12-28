package com.openai.codex.jetbrains.terminal

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.CheckedDisposable
import com.intellij.openapi.util.Disposer
import com.intellij.terminal.ui.TerminalWidget
import com.openai.codex.jetbrains.bridge.CodexModeController
import com.openai.codex.jetbrains.bridge.NativeSelectionReferences
import com.openai.codex.jetbrains.bridge.objectAt
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import java.awt.KeyboardFocusManager
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import javax.swing.Timer

/** Adds references to a visible native composer without moving focus out of the editor. */
internal class NativeSelectionComposer(
    private val widget: TerminalWidget,
    private val screen: CodexTerminalScreen,
    private val modes: CodexModeController,
    private val keys: SystemCodexTerminalKeys,
    private val references: NativeSelectionReferences,
    private val isActiveTab: () -> Boolean,
    private val activeTabRevision: () -> Long,
    private val lifetime: CheckedDisposable,
) {
    private var lastSelection: EditorSelection? = null
    private var pending: PendingSelection? = null
    private var soleReference: SoleReference? = null
    private var defaultBackspace = false
    private val timer = Timer(SELECTION_DELAY_MS) { insert() }.apply { isRepeats = false }

    init {
        keys.keepReferenceDraftOnTab = ::hasVisibleReference
        Disposer.register(lifetime) {
            keys.keepReferenceDraftOnTab = null
            timer.stop()
        }
    }

    fun configure(config: JsonObject?) {
        defaultBackspace = config?.allowsNativeReferenceReplacement() == true
    }

    fun update(editor: Editor?, selection: EditorSelection?, selectingWithMouse: Boolean) {
        if (editor == null || selection == null || !isActiveTab() || selectingWithMouse) {
            timer.stop()
            pending = null
            if (editor == null || selection == null || selectingWithMouse) lastSelection = null
            return
        }
        val snapshot = modes.snapshot()
        val thread = snapshot.threadId ?: return
        val tab = activeTabRevision()
        val existing = pending
        if (existing != null && !existing.matches(thread, snapshot.promptRevision, tab, keys.inputRevision)) {
            timer.stop()
            pending = null
        }
        if (lastSelection?.hasSameRange(selection) == true) {
            pending = pending?.copy(selection = selection)
            return
        }
        if (!editorHasFocus(editor)) return
        lastSelection = selection
        pending = PendingSelection(
            editor, selection, thread, snapshot.promptRevision, tab, keys.inputRevision,
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RETRY_WINDOW_MS),
        )
        timer.initialDelay = SELECTION_DELAY_MS
        timer.restart()
    }

    private fun insert() {
        val attempt = pending ?: return
        val (editor, selection) = attempt
        pending = null
        if (lifetime.isDisposed || !isActiveTab() || editor.isDisposed ||
            !editorHasFocus(editor) && !widget.hasFocus()
        ) return
        val snapshot = modes.snapshot()
        val thread = snapshot.threadId ?: return
        if (!attempt.matches(thread, snapshot.promptRevision, activeTabRevision(), keys.inputRevision)) return
        val input = if (snapshot.canStageSelection) screen.referenceInput() else null
        if (input == null) {
            if (System.nanoTime() - attempt.deadline < 0) {
                pending = attempt
                timer.initialDelay = RETRY_DELAY_MS
                timer.restart()
            }
            return
        }
        stageSelection(thread, input, selection)
    }

    fun stageExplicit(selection: EditorSelection): Boolean {
        val snapshot = modes.snapshot()
        val thread = snapshot.threadId ?: return false
        if (!snapshot.canStageSelection) return false
        val input = screen.referenceInput(requireShowing = false) ?: return false
        return stageSelection(thread, input, selection)
    }

    private fun stageSelection(thread: String, input: NativeReferenceInput, selection: EditorSelection): Boolean {
        val reference = selection.nativeReference() ?: return false
        val attachment = selection.promptAttachment()
        if (!input.empty && reference in input.text) {
            return references.stage(thread, reference, attachment, resetDraft = false) { true }
        }
        val previous = soleReference?.takeIf { it.thread == thread }
        val erase = if (!input.empty && defaultBackspace && previous?.text == input.text &&
            previous.inputRevision == keys.inputRevision
        ) screen.eraseUntouchedReference(input.text) else null
        val reset = input.empty || erase != null
        val text = if (reset) reference else " $reference "
        if (!references.stage(thread, reference, attachment, reset) { pasteIntoTerminal(widget, text, erase.orEmpty()) }) return false
        // The reference is not visible to hasVisibleReference until the terminal echoes it.
        keys.protectStagedDraftFromTab()
        soleReference = SoleReference(thread, reference, keys.inputRevision).takeIf { reset }
        return true
    }

    private fun hasVisibleReference(): Boolean {
        val thread = modes.snapshot().threadId ?: return false
        val input = screen.referenceInput()?.takeUnless { it.empty } ?: return false
        // Stock Codex submits an idle draft on Tab, even before Enter.
        return references.containsReference(thread, input.text)
    }

    private fun editorHasFocus(editor: Editor): Boolean = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
        ?.let { SwingUtilities.isDescendingFrom(it, editor.contentComponent) } == true

    private data class PendingSelection(
        val editor: Editor,
        val selection: EditorSelection,
        val thread: String,
        val promptRevision: Long,
        val tabRevision: Long,
        val inputRevision: Long,
        val deadline: Long,
    ) {
        fun matches(thread: String, promptRevision: Long, tabRevision: Long, inputRevision: Long): Boolean =
            this.thread == thread && this.promptRevision == promptRevision &&
                this.tabRevision == tabRevision && this.inputRevision == inputRevision
    }

    private data class SoleReference(val thread: String, val text: String, val inputRevision: Long)

    private companion object {
        const val SELECTION_DELAY_MS = 140
        const val RETRY_DELAY_MS = 100
        const val RETRY_WINDOW_MS = 1_500L
    }
}

internal fun JsonObject.allowsNativeReferenceReplacement(): Boolean {
    val keymap = objectAt("tui")?.objectAt("keymap") ?: return true
    val deletion = keymap.objectAt("editor")?.get("delete_backward")
    return (deletion == null || deletion == JsonNull) && !keymap.toString().contains("backspace", ignoreCase = true)
}

private fun EditorSelection.nativeReference(): String? {
    if (path.any(Char::isISOControl)) return null
    val escapedPath = path.replace("`", "\\`")
    val range = when {
        startColumn == null || endColumn == null -> "$startLine\u2013$endLine"
        startLine == endLine -> "$startLine:$startColumn\u2013$endColumn"
        else -> "$startLine:$startColumn\u2013$endLine:$endColumn"
    }
    return "`$escapedPath:$range`"
}

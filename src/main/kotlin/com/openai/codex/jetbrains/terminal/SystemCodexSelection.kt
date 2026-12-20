package com.openai.codex.jetbrains.terminal

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.CheckedDisposable
import com.intellij.openapi.util.Disposer
import com.intellij.terminal.ui.TerminalWidget
import com.openai.codex.jetbrains.bridge.CodexModeController
import com.openai.codex.jetbrains.bridge.WebSocketRelay
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.SwingUtilities

internal fun installSystemCodexSelection(
    root: Path,
    modes: CodexModeController,
    relay: WebSocketRelay,
    lifetime: CheckedDisposable,
    monitor: EditorSelectionMonitor,
    terminal: TerminalWidget,
    keys: SystemCodexTerminalKeys,
    composer: NativeSelectionComposer?,
    publish: (String?) -> Unit,
): JComponent? {
    val row = if (composer == null) EditorSelectionRow(lifetime, compact = true) else null
    var selected: EditorSelection? = null
    var dismissed: EditorSelection? = null
    var configRequested = false
    var dialog = modes.snapshot().let { it.threadId to it.promptRevision }

    fun update(editor: Editor?) {
        if (lifetime.isDisposed) return
        val selection = editorSelection(editor, root)
        if (selection == null || dismissed?.hasSameRange(selection) != true) dismissed = null
        val current = selection.takeIf { dismissed == null }
        if (composer != null) {
            composer.update(editor, current, editor?.let(monitor::isSelectingWithMouse) == true)
        } else if (selected != current) {
            publish(current?.promptAttachment())
            row?.render(current?.description())
        }
        selected = current
    }

    fun dismiss(): Boolean {
        dismissed = selected ?: return false
        // The next monitor update will still see the same editor range.
        selected = null
        if (composer == null) {
            publish(null)
            row?.render(null)
        } else {
            composer.update(null, null, false)
        }
        return true
    }

    keys.dismissEditorSelection = ::dismiss
    row?.preview?.addActionListener { selected?.let { row.showPreview(it.previewText()) } }
    row?.remove?.addActionListener { if (dismiss()) terminal.requestFocus() }

    fun refresh() {
        if (lifetime.isDisposed) return
        val snapshot = modes.snapshot()
        val current = snapshot.threadId to snapshot.promptRevision
        if (dialog != current) {
            dialog = current
            dismissed = null
            row?.closePreview()
        }
        if (composer != null && snapshot.threadId != null && !configRequested) {
            configRequested = true
            relay.readTerminalEditorConfig(root).whenComplete { config, _ ->
                SwingUtilities.invokeLater {
                    if (!lifetime.isDisposed) composer.configure(config)
                }
            }
        }
    }

    val unsubscribeModes = modes.onChange { SwingUtilities.invokeLater(::refresh) }
    val unsubscribeSelection = monitor.onChange(::update)
    refresh()
    Disposer.register(lifetime) {
        keys.dismissEditorSelection = null
        unsubscribeModes()
        unsubscribeSelection()
        publish(null)
    }
    return row?.component
}

private fun EditorSelection.description(): String = "${path.substringAfterLast('/')}:$startLine\u2013$endLine"
private fun EditorSelection.previewText(): String = "$path:$startLine\u2013$endLine\n$text"
internal fun EditorSelection.promptAttachment(): String = "IDE editor selection from ${previewText()}"

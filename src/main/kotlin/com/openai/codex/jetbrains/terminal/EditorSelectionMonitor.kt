package com.openai.codex.jetbrains.terminal

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.event.SelectionEvent
import com.intellij.openapi.editor.event.SelectionListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import java.nio.file.Path
import java.awt.AWTEvent
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.awt.event.MouseEvent
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities

/** Observes the selected file editor even while the terminal has keyboard focus. */
internal class EditorSelectionMonitor(private val project: Project) : Disposable {
    private val publisher = EditorSelectionPublisher()
    private val destination = AtomicReference<EditorSelectionTarget?>()
    private val listeners = CopyOnWriteArrayList<(Editor?) -> Unit>()

    @Volatile
    private var disposed = false

    @Volatile
    private var document: Document? = null
    private var mouseSelecting: Editor? = null
    private val mouseRelease = AWTEventListener { event ->
        if (event is MouseEvent && event.id == MouseEvent.MOUSE_RELEASED &&
            event.button == MouseEvent.BUTTON1 && mouseSelecting != null
        ) {
            mouseSelecting = null
            SwingUtilities.invokeLater(::refresh)
        }
    }

    init {
        Toolkit.getDefaultToolkit().addAWTEventListener(mouseRelease, AWTEvent.MOUSE_EVENT_MASK)
        val multicaster = EditorFactory.getInstance().eventMulticaster
        multicaster.addEditorMouseListener(object : EditorMouseListener {
            override fun mousePressed(event: EditorMouseEvent) {
                if (event.editor.project !== project || event.editor.editorKind != EditorKind.MAIN_EDITOR ||
                    !SwingUtilities.isLeftMouseButton(event.mouseEvent)
                ) return
                mouseSelecting = event.editor
                refresh()
            }

        }, this)
        multicaster.addSelectionListener(object : SelectionListener {
            override fun selectionChanged(e: SelectionEvent) {
                if (e.editor.project === project && e.editor.editorKind == EditorKind.MAIN_EDITOR) refresh()
            }
        }, this)
        multicaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                if (event.document === document) refresh()
            }
        }, this)
        project.messageBus.connect(this).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun selectionChanged(event: FileEditorManagerEvent) = refresh()
        })
    }

    fun onChange(listener: (Editor?) -> Unit): () -> Unit {
        listeners.add(listener)
        refresh()
        return { listeners.remove(listener) }
    }

    fun isSelectingWithMouse(editor: Editor): Boolean = mouseSelecting === editor

    fun routeTo(target: EditorSelectionTarget?) {
        if (!disposed && destination.getAndSet(target) != target) refresh()
    }

    private fun refresh() {
        if (disposed || project.isDisposed) return
        val application = ApplicationManager.getApplication()
        if (!application.isDispatchThread) {
            application.invokeLater({ refresh() }, ModalityState.any())
            return
        }
        val editor = selectedMainEditor(project)
        document = editor?.document
        val target = destination.get()
        publisher.publish(target?.file, target?.let { editorSelection(editor, it.workingDirectory) })
        listeners.forEach { it(editor) }
    }

    override fun dispose() {
        disposed = true
        Toolkit.getDefaultToolkit().removeAWTEventListener(mouseRelease)
        publisher.close()
        listeners.clear()
        mouseSelecting = null
        destination.set(null)
        document = null
    }
}

internal fun selectedMainEditor(project: Project): Editor? = FileEditorManager.getInstance(project).selectedTextEditor
    ?.takeIf { !it.isDisposed && it.editorKind == EditorKind.MAIN_EDITOR }

internal fun editorSelection(editor: Editor?, root: Path): EditorSelection? {
    if (editor == null) return null
    val model = editor.selectionModel
    if (!model.hasSelection()) return null
    val file = FileDocumentManager.getInstance().getFile(editor.document)
        ?.takeIf { it.isValid && it.isInLocalFileSystem } ?: return null
    return captureEditorSelection(root, Path.of(file.path), editor.document, model.selectionStart, model.selectionEnd)
}

internal data class EditorSelection(
    val path: String,
    val startOffset: Int,
    val endOffset: Int,
    val startLine: Int,
    val endLine: Int,
    val text: String,
    val startColumn: Int? = null,
    val endColumn: Int? = null,
) {
    fun hasSameRange(other: EditorSelection): Boolean =
        path == other.path && startOffset == other.startOffset && endOffset == other.endOffset
}

internal fun captureEditorSelection(root: Path, file: Path, document: Document, start: Int, end: Int): EditorSelection? {
    val normalizedRoot = root.toAbsolutePath().normalize()
    val normalizedFile = file.toAbsolutePath().normalize()
    if (normalizedFile == normalizedRoot || !normalizedFile.startsWith(normalizedRoot)) return null
    if (start < 0 || start >= end || end > document.textLength) return null

    val firstLine = document.getLineNumber(start)
    val lastLine = document.getLineNumber(end - 1)
    val firstOffset = document.getLineStartOffset(firstLine)
    val lastOffset = document.getLineStartOffset(lastLine)
    val lastLineEnd = document.getLineEndOffset(lastLine)
    val partialLines = start != firstOffset || end < lastLineEnd
    return EditorSelection(
        path = normalizedRoot.relativize(normalizedFile).joinToString("/"),
        startOffset = start,
        endOffset = end,
        startLine = firstLine + 1,
        endLine = lastLine + 1,
        text = document.immutableCharSequence.subSequence(start, end).toString(),
        startColumn = if (partialLines) start - firstOffset + 1 else null,
        endColumn = if (partialLines) (end - lastOffset).coerceAtMost(lastLineEnd - lastOffset).coerceAtLeast(1) else null,
    )
}

internal interface TerminalSelectionPublisher : AutoCloseable {
    fun publish(file: Path?, selection: EditorSelection?)
}

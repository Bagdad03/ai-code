package com.openai.codex.jetbrains.bridge

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.fileEditor.impl.EditorWindow
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile

internal class JavaRenameEditors(project: Project, private val source: VirtualFile) : AutoCloseable {
    private val manager = FileEditorManagerEx.getInstanceEx(project)
    private val activeWindow = manager.currentWindow
    private val panes = manager.windows.mapNotNull { window ->
        val editor = editorIn(window, source) ?: return@mapNotNull null
        Pane(window, window.selectedFile, window.isFilePinned(source), Position.capture(editor))
    }
    private val temporaryTabs = mutableListOf<VirtualFile>()

    fun keepEmptySplitsOpen() {
        if (manager.windowSplitCount < 2) return
        // IDEA can dispose a pane when refresh removes its last tab.
        for (pane in panes) {
            if (pane.window.tabCount != 1) continue
            val tab = LightVirtualFile("Java Rename", PlainTextFileType.INSTANCE, "")
            temporaryTabs += tab
            openInPane(tab, pane.window, pinned = false)
        }
        restoreActiveWindow()
    }

    fun restorePositions(file: VirtualFile) {
        for (pane in panes) {
            editorIn(pane.window, file)?.let { pane.position.restore(it) }
        }
    }

    fun restoreEditorState(file: VirtualFile) {
        for (pane in panes) {
            if (editorIn(pane.window, file) == null) openInPane(file, pane.window, pane.pinned)
            val editor = editorIn(pane.window, file)
                ?: renameProblem("IDEA could not reopen the Java editor for ${file.name} in its original pane.")
            pane.position.restore(editor)
            val selected = if (pane.selected == source) file else pane.selected
            if (selected != null && selected != pane.window.selectedFile && pane.window.getComposite(selected) != null) {
                pane.window.setSelectedComposite(selected, false)
            }
        }
        restoreActiveWindow()
    }

    override fun close() {
        if (temporaryTabs.isEmpty()) return
        for (window in manager.windows) {
            for (tab in temporaryTabs) {
                if (window.getComposite(tab) != null) window.closeFile(tab)
            }
        }
        restoreActiveWindow()
    }

    @Suppress("DEPRECATION_ERROR") // The pane-specific overload is available in both supported IDEA builds.
    private fun openInPane(file: VirtualFile, window: EditorWindow, pinned: Boolean) {
        val selected = window.selectedFile
        manager.openFileWithProviders(file, false, window)
        if (window.getComposite(file) == null) renameProblem("IDEA could not open ${file.name} in its original pane.")
        if (pinned) window.setFilePinned(file, true)
        if (selected != null && selected != window.selectedFile && window.getComposite(selected) != null) {
            window.setSelectedComposite(selected, false)
        }
    }

    private fun restoreActiveWindow() {
        if (activeWindow != null && activeWindow != manager.currentWindow && activeWindow in manager.windows) {
            activeWindow.setAsCurrentWindow(false)
        }
    }

    private fun editorIn(window: EditorWindow, file: VirtualFile): Editor? =
        (window.getComposite(file)?.selectedEditor as? TextEditor)?.editor

    private data class Pane(val window: EditorWindow, val selected: VirtualFile?, val pinned: Boolean, val position: Position)

    private data class Position(
        val offset: Int,
        val selectionStart: Int,
        val selectionEnd: Int,
        val horizontalScroll: Int,
        val verticalScroll: Int,
    ) {
        fun restore(editor: Editor) {
            val length = editor.document.textLength
            editor.selectionModel.setSelection(selectionStart.coerceAtMost(length), selectionEnd.coerceAtMost(length))
            editor.caretModel.moveToOffset(offset.coerceAtMost(length))
            editor.scrollingModel.scrollHorizontally(horizontalScroll)
            editor.scrollingModel.scrollVertically(verticalScroll)
        }

        companion object {
            fun capture(editor: Editor) = Position(
                editor.caretModel.offset,
                editor.selectionModel.selectionStart,
                editor.selectionModel.selectionEnd,
                editor.scrollingModel.horizontalScrollOffset,
                editor.scrollingModel.verticalScrollOffset,
            )
        }
    }
}

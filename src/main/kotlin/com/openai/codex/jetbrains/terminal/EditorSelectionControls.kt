package com.openai.codex.jetbrains.terminal

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.CheckedDisposable
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Font
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities

internal class EditorSelectionRow(private val lifetime: CheckedDisposable, private val compact: Boolean = false) {
    private val label = JBLabel()
    val preview = JButton("Preview").apply {
        accessibleContext.accessibleName = if (compact) "Terminal selected code" else "Preview selected code"
    }
    val remove = JButton(if (compact) "\u00d7" else "Remove").apply {
        accessibleContext.accessibleName = if (compact) "Remove terminal code attachment" else "Remove selected code"
    }
    private val buttons = JPanel(FlowLayout(FlowLayout.TRAILING, JBUI.scale(4), 0)).apply {
        isOpaque = false
        add(preview)
        add(remove)
    }
    val component = JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
        isOpaque = false
        isVisible = false
        border = JBUI.Borders.empty(2, 8)
        if (compact) {
            add(buttons, BorderLayout.LINE_START)
        } else {
            add(label, BorderLayout.CENTER)
            add(buttons, BorderLayout.LINE_END)
        }
    }
    private var popup: JBPopup? = null

    init {
        Disposer.register(lifetime) {
            if (SwingUtilities.isEventDispatchThread()) closePreview() else SwingUtilities.invokeLater(::closePreview)
        }
    }

    fun render(description: String?) {
        for (button in listOf(preview, remove)) {
            button.model.isArmed = false
            button.model.isPressed = false
        }
        closePreview()
        label.text = description?.let { "Selected code  \u00b7  $it" }.orEmpty()
        label.toolTipText = label.text.takeIf(String::isNotEmpty)
        if (compact) {
            preview.text = description.orEmpty()
            preview.toolTipText = label.toolTipText
        }
        component.isVisible = description != null
    }

    fun showPreview(contents: String) {
        if (lifetime.isDisposed || !component.isShowing) return
        closePreview()
        val text = JBTextArea(contents, 16, 72).apply {
            isEditable = false
            val editorFontName = EditorColorsManager.getInstance().globalScheme.editorFontName
            font = Font(editorFontName, Font.PLAIN, font.size)
            caretPosition = 0
            accessibleContext.accessibleName = if (compact) "Terminal selected code preview" else "Selected code preview"
        }
        popup = JBPopupFactory.getInstance().createComponentPopupBuilder(JBScrollPane(text), text)
            .setTitle("Selected code")
            .setResizable(true)
            .setMovable(true)
            .setRequestFocus(true)
            .createPopup()
            .also { it.showUnderneathOf(preview) }
    }

    fun closePreview() {
        popup?.cancel()
        popup = null
    }
}

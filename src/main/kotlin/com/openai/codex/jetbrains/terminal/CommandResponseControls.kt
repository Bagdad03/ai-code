package com.openai.codex.jetbrains.terminal

import com.intellij.icons.AllIcons
import com.intellij.openapi.util.CheckedDisposable
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.openai.codex.jetbrains.bridge.CodexCommandResponse
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Point
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.text.DefaultCaret

internal fun installCommandResponsePanel(
    response: CodexCommandResponse,
    lifetime: CheckedDisposable,
    wrapper: JPanel,
    returnFocus: () -> Unit,
) {
    var dismissed = false
    val panel = CommandResponsePanel(wrapper) {
        dismissed = true
        returnFocus()
    }.apply { isVisible = false }
    wrapper.add(panel, BorderLayout.EAST)

    fun render() {
        val text = response.text()
        val visible = !dismissed && text.isNotBlank()
        if (visible) panel.view.render(text)
        panel.isVisible = visible
    }
    val unsubscribe = response.onChange { reset ->
        SwingUtilities.invokeLater {
            if (lifetime.isDisposed) return@invokeLater
            if (reset) {
                dismissed = false
                panel.view.clear()
            }
            render()
        }
    }
    render()
    Disposer.register(lifetime) {
        unsubscribe()
        SwingUtilities.invokeLater {
            wrapper.remove(panel)
            wrapper.revalidate()
            wrapper.repaint()
        }
    }
}

private class CommandResponsePanel(
    private val wrapper: JPanel,
    onClose: () -> Unit,
) : JPanel(BorderLayout()) {
    val view = ResponseView()

    init {
        border = JBUI.Borders.emptyLeft(4)
        add(JPanel(BorderLayout()).apply {
            add(JBLabel(RESPONSE_TITLE).apply { border = JBUI.Borders.empty(0, 6) }, BorderLayout.CENTER)
            add(JButton(AllIcons.Actions.Close).apply {
                toolTipText = "Close current response"
                accessibleContext.accessibleName = toolTipText
                addActionListener {
                    this@CommandResponsePanel.isVisible = false
                    onClose()
                }
            }, BorderLayout.LINE_END)
        }, BorderLayout.NORTH)
        add(view, BorderLayout.CENTER)
    }

    override fun getPreferredSize(): Dimension = Dimension(minOf(JBUI.scale(360), wrapper.width / 2), 0)
}

private class ResponseView : JBScrollPane() {
    private var displayedText = ""
    private val textArea = JBTextArea(16, 32).apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        caretPosition = 0
        (caret as DefaultCaret).updatePolicy = DefaultCaret.NEVER_UPDATE
        accessibleContext.accessibleName = RESPONSE_TITLE
    }

    init {
        setViewportView(textArea)
    }

    fun render(text: String) {
        if (text == displayedText) return
        if (text.startsWith(displayedText)) {
            textArea.append(text.substring(displayedText.length))
        } else {
            val document = textArea.document
            val previousLength = document.length
            // Insert first so the caret clamps its selection against the new length when the old text is removed.
            textArea.append(text)
            document.remove(0, previousLength)
        }
        displayedText = text
    }

    fun clear() {
        render("")
        viewport.viewPosition = Point()
    }
}

private const val RESPONSE_TITLE = "Current response"

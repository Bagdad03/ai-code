package com.openai.codex.jetbrains.terminal

import com.intellij.openapi.util.CheckedDisposable
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.openai.codex.jetbrains.bridge.SubagentActivity
import com.openai.codex.jetbrains.bridge.SubagentRow
import com.openai.codex.jetbrains.bridge.SubagentState
import java.awt.BorderLayout
import java.awt.Dimension
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JToggleButton
import javax.swing.ScrollPaneConstants
import javax.swing.Scrollable
import javax.swing.SwingUtilities

internal fun createSubagentPanel(activity: SubagentActivity, lifetime: CheckedDisposable): JComponent {
    val header = JToggleButton().apply {
        isSelected = true
        horizontalAlignment = JToggleButton.LEFT
    }
    val rows = AgentRows()
    val scroll = JBScrollPane(rows, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
        ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER).apply {
        border = JBUI.Borders.empty()
        isOpaque = false
        viewport.isOpaque = false
    }
    val panel = JPanel(BorderLayout()).apply {
        name = "AI Code Subagents"
        isOpaque = false
        isVisible = false
        add(header, BorderLayout.NORTH)
        add(scroll, BorderLayout.CENTER)
    }
    val expandedRows = mutableSetOf<String>()
    val renderedRows = mutableMapOf<String, RenderedAgentRow>()
    var dialog: String? = null

    fun resize() {
        scroll.isVisible = header.isSelected
        scroll.preferredSize = Dimension(0, minOf(rows.preferredSize.height, JBUI.scale(180)))
        panel.revalidate()
        panel.repaint()
    }

    fun render() {
        if (lifetime.isDisposed) return
        val view = activity.view()
        if (dialog != view.threadId || view.rows.isEmpty()) {
            dialog = view.threadId
            expandedRows.clear()
            header.isSelected = true
        }
        expandedRows.retainAll(view.rows.filter { it.state != null }.map(SubagentRow::id).toSet())
        val active = view.rows.count { it.state != null }
        panel.isVisible = active > 0
        header.text = "Subagents ($active)"
        val visibleIds = view.rows.mapTo(mutableSetOf(), SubagentRow::id)
        renderedRows.entries.removeIf { (id, rendered) ->
            if (id in visibleIds) false else {
                rows.remove(rendered.component)
                true
            }
        }
        view.rows.forEachIndexed { index, row ->
            val rendered = renderedRows[row.id]
            if (rendered?.row == row) {
                if (rows.getComponentZOrder(rendered.component) != index) rows.setComponentZOrder(rendered.component, index)
            } else {
                rendered?.let { rows.remove(it.component) }
                val component = createAgentRow(row, row.id in expandedRows) { expanded ->
                    if (expanded) expandedRows.add(row.id) else expandedRows.remove(row.id)
                    resize()
                }
                renderedRows[row.id] = RenderedAgentRow(row, component)
                rows.add(component, index)
            }
        }
        resize()
    }

    header.addActionListener { resize() }
    // Status changes can originate on the WebSocket reader thread.
    val pending = AtomicBoolean()
    val unsubscribe = activity.onChange {
        if (pending.compareAndSet(false, true)) SwingUtilities.invokeLater {
            pending.set(false)
            render()
        }
    }
    Disposer.register(lifetime) { unsubscribe() }
    render()
    return panel
}

private data class RenderedAgentRow(val row: SubagentRow, val component: JComponent)

private fun createAgentRow(row: SubagentRow, expanded: Boolean, toggle: (Boolean) -> Unit): JComponent {
    val content = JPanel(BorderLayout()).apply {
        isOpaque = false
        border = JBUI.Borders.empty(0, 8 + row.depth * 14, 0, 6)
    }
    val state = row.state
    if (state == null) {
        content.add(JBLabel().apply {
            putClientProperty("html.disable", true)
            text = row.name.asHeading(88)
        })
        return content
    }
    val summary = row.task?.lineSequence()?.firstOrNull { it.isNotBlank() }?.asHeading(88)
    val heading = listOfNotNull(row.name.asHeading(88), state.label, row.model?.asHeading(64), summary)
        .joinToString(" \u00b7 ")
    var task: JBTextArea? = null
    fun showDetails(show: Boolean) {
        if (show && task == null) {
            val details = listOfNotNull(state.detail, row.task ?: "Task description unavailable.").joinToString("\n\n")
            task = JBTextArea(details, 0, 35).apply {
                name = "AI Code Subagent Details"
                isEditable = false
                isOpaque = false
                lineWrap = true
                wrapStyleWord = true
                border = JBUI.Borders.empty(2, 8, 4, 8)
            }.also { content.add(it, BorderLayout.CENTER) }
        }
        task?.isVisible = show
    }
    val button = JToggleButton().apply {
        putClientProperty("html.disable", true)
        text = heading
        isSelected = expanded
        horizontalAlignment = JToggleButton.LEFT
        addActionListener {
            showDetails(isSelected)
            toggle(isSelected)
        }
    }
    content.add(button, BorderLayout.NORTH)
    showDetails(expanded)
    return content
}

private fun String.asHeading(limit: Int): String {
    val line = take(limit + 1).map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
    return if (length <= limit) line else line.take(limit - 1) + "\u2026"
}

private val SubagentState.label: String
    get() = when (this) {
        SubagentState.WORKING -> "Working"
        SubagentState.WAITING_FOR_INPUT -> "Waiting for your input"
        SubagentState.WAITING_FOR_APPROVAL -> "Waiting for approval"
        SubagentState.WAITING_FOR_MESSAGE -> "Waiting for a message"
        SubagentState.WAITING_FOR_SUBAGENTS -> "Waiting for subagents"
    }

private val SubagentState.detail: String?
    get() = when (this) {
        SubagentState.WORKING -> null
        SubagentState.WAITING_FOR_INPUT -> "Codex has requested input for this subagent."
        SubagentState.WAITING_FOR_APPROVAL -> "Codex has requested approval for this subagent."
        SubagentState.WAITING_FOR_MESSAGE -> "The subagent is waiting for a message."
        SubagentState.WAITING_FOR_SUBAGENTS -> "The subagent is waiting for other subagents to finish."
    }

private class AgentRows : JPanel(), Scrollable {
    init {
        isOpaque = false
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
    }

    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableTracksViewportWidth(): Boolean = true
    override fun getScrollableTracksViewportHeight(): Boolean = false

    override fun getScrollableUnitIncrement(visibleRect: java.awt.Rectangle, orientation: Int, direction: Int): Int =
        JBUI.scale(22)

    override fun getScrollableBlockIncrement(visibleRect: java.awt.Rectangle, orientation: Int, direction: Int): Int =
        visibleRect.height
}

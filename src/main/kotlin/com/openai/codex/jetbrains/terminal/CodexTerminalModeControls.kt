package com.openai.codex.jetbrains.terminal

import com.intellij.ide.IdeEventQueue
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.Disposer
import com.intellij.terminal.ui.TerminalWidget
import com.intellij.ui.components.JBLabel
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.util.ui.JBUI
import com.openai.codex.jetbrains.bridge.CodexModeController
import com.openai.codex.jetbrains.bridge.CodexModeSnapshot
import com.openai.codex.jetbrains.bridge.CodexMode
import com.openai.codex.jetbrains.settings.AiCodeSettings
import com.openai.codex.jetbrains.settings.QuotaVisibilityListener
import java.awt.AWTEvent
import java.awt.BorderLayout
import java.awt.Component
import java.awt.KeyboardFocusManager
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.time.DateTimeException
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.SwingUtilities

internal fun installTerminalModeControls(
    widget: TerminalWidget,
    wrapper: JPanel,
    modes: CodexModeController,
    sessionLifetime: Disposable,
    profile: CodexAccountProfile,
    attachmentControls: JComponent? = null,
    nextPromptControls: JComponent? = null,
    subagentControls: JComponent? = null,
    restartButton: JButton? = null,
    updateButton: JButton? = null,
) {
    val lifetime = Disposer.newCheckedDisposable(sessionLifetime, "Codex terminal mode controls")
    val settings = service<AiCodeSettings>()
    val status = JBLabel().apply { border = JBUI.Borders.empty(3, 8) }
    val threadStatus = JBLabel().apply { border = JBUI.Borders.empty(3, 8, 0, 8) }
    var renderingMode = false
    val selector = ComboBox(CodexMode.entries.toTypedArray()).apply {
        accessibleContext.accessibleName = "AI Code Mode"
        renderer = object : SimpleListCellRenderer<CodexMode>() {
            override fun customize(
                list: JList<out CodexMode>,
                value: CodexMode?,
                index: Int,
                selected: Boolean,
                hasFocus: Boolean,
            ) {
                text = value?.displayName.orEmpty()
            }
        }
        addActionListener {
            if (renderingMode) return@addActionListener
            val selected = selectedItem as? CodexMode ?: return@addActionListener
            if (modes.choose(selected)) widget.requestFocus()
        }
    }
    val footer = JPanel(BorderLayout()).apply {
        isOpaque = false
        attachmentControls?.let { add(it, BorderLayout.NORTH) }
        nextPromptControls?.let { add(it, BorderLayout.CENTER) }
        add(JPanel(BorderLayout()).apply {
            isOpaque = false
            subagentControls?.let { add(it, BorderLayout.CENTER) }
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(threadStatus, BorderLayout.NORTH)
                add(status, BorderLayout.CENTER)
                add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.TRAILING, JBUI.scale(4), 0)).apply {
                    isOpaque = false
                    add(selector)
                    restartButton?.let(::add)
                    updateButton?.let(::add)
                }, BorderLayout.LINE_END)
            }, BorderLayout.SOUTH)
        }, BorderLayout.SOUTH)
    }

    fun render() {
        if (lifetime.isDisposed) return
        val snapshot = modes.snapshot()
        val threadText = terminalThreadText(snapshot)
        threadStatus.text = threadText
        threadStatus.toolTipText = threadText
        threadStatus.isVisible = threadText != null
        status.text = terminalStatusText(snapshot, profile, hideQuotas = settings.hideIdeaQuotas)
        status.toolTipText = when {
            snapshot.threadId == null -> "Mode switching is available when Codex connects."
            snapshot.planOnly -> "This dialog is limited to Plan because it cannot use IDEA editing tools."
            snapshot.rejectedModeGuidance != null -> "Codex could not switch the running request. The selected mode applies to the next request."
            !snapshot.canChange -> "Changing permissions interrupts and continues the request. Unfinished actions pause for your input."
            else -> "Shift+Tab switches to the next mode."
        }
        renderingMode = true
        try {
            selector.selectedItem = snapshot.nextMode ?: snapshot.mode
        } finally {
            renderingMode = false
        }
        selector.isEnabled = snapshot.canChoose
        selector.toolTipText = status.toolTipText
    }

    wrapper.add(footer, BorderLayout.SOUTH)
    fun refresh() {
        if (SwingUtilities.isEventDispatchThread()) render() else SwingUtilities.invokeLater(::render)
    }
    val removeListener = modes.onChange(::refresh)
    ApplicationManager.getApplication().messageBus.connect(lifetime)
        .subscribe(AiCodeSettings.QUOTA_VISIBILITY, QuotaVisibilityListener(::refresh))
    render()

    Disposer.register(lifetime) {
        removeListener()
        val remove = Runnable {
            wrapper.remove(footer)
            wrapper.revalidate()
            wrapper.repaint()
        }
        if (SwingUtilities.isEventDispatchThread()) remove.run() else SwingUtilities.invokeLater(remove)
    }
}

internal fun installTerminalModeShortcut(
    widget: TerminalWidget,
    modes: CodexModeController,
    lifetime: Disposable,
) {
    // Handle mode changes before terminal input and suggestion observers see the key.
    IdeEventQueue.getInstance().addDispatcher(object : IdeEventQueue.NonLockedEventDispatcher {
        override fun dispatch(e: AWTEvent): Boolean {
            if (e !is KeyEvent) return false
            val focusOwner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
            return handleModeShortcut(e, widget.component, focusOwner, modes)
        }
    }, lifetime)
}

internal fun terminalThreadText(snapshot: CodexModeSnapshot): String? {
    val thread = snapshot.threadId ?: return null
    val details = snapshot.details
    val model = details.model ?: return null
    val effort = details.effort?.let { " $it" }.orEmpty()
    val speed = if (details.fast) "  ·  Fast" else ""
    val context = details.contextUsedPercent?.let { "$it% used" } ?: "—"
    val name = details.name?.map { if (it.isISOControl()) ' ' else it }?.joinToString("") ?: thread.takeLast(8)
    return "Model: $model$effort$speed  ·  Context: $context  ·  Session: $name"
}

internal fun terminalStatusText(
    snapshot: CodexModeSnapshot,
    profile: CodexAccountProfile,
    now: ZonedDateTime = ZonedDateTime.now(),
    hideQuotas: Boolean = false,
): String {
    val account = snapshot.accountEmail ?: profile.displayName
    val next = when {
        snapshot.pausedAfterSwitch -> "  ·  Paused — check results and send a message to continue"
        snapshot.rejectedModeGuidance != null -> "  ·  ${snapshot.rejectedModeGuidance.displayName} applies to the next request only"
        else -> snapshot.nextMode?.let { "  ·  Next: ${it.displayName}" }.orEmpty()
    }
    val status = "Account: $account  ·  ${snapshot.mode.displayName} mode$next"
    if (hideQuotas) return status
    val usage = snapshot.usage
    val fiveHour = quotaStatusText(usage.fiveHourUsedPercent, usage.fiveHourResetsAt, now)
    val weekly = quotaStatusText(usage.weeklyUsedPercent, usage.weeklyResetsAt, now)
    return "$status  ·  5h $fiveHour  ·  Week $weekly"
}

private fun quotaStatusText(percent: Int?, resetsAt: Long?, now: ZonedDateTime): String {
    if (percent == null) return "—"
    val usage = "$percent% used"
    if (resetsAt == null) return usage
    val reset = try {
        Instant.ofEpochSecond(resetsAt).atZone(now.zone)
    } catch (_: DateTimeException) {
        return usage
    }
    val format = if (reset.toLocalDate() == now.toLocalDate()) RESET_CLOCK else RESET_DATE_AND_CLOCK
    return "$usage (resets ${reset.format(format)})"
}

private val RESET_CLOCK = DateTimeFormatter.ofPattern("HH:mm")
private val RESET_DATE_AND_CLOCK = DateTimeFormatter.ofPattern("d MMM HH:mm")

internal fun handleModeShortcut(
    event: KeyEvent,
    terminal: Component,
    focusOwner: Component?,
    modes: CodexModeController,
): Boolean {
    if (event.isConsumed || event.modifiersEx != InputEvent.SHIFT_DOWN_MASK) return false
    if (event.keyCode != KeyEvent.VK_TAB && !(event.id == KeyEvent.KEY_TYPED && event.keyChar == '\t')) return false
    if (focusOwner == null || modes.snapshot().threadId == null) return false
    if (!SwingUtilities.isDescendingFrom(focusOwner, terminal)) return false
    if (event.id == KeyEvent.KEY_PRESSED) modes.cycle()
    event.consume()
    return true
}

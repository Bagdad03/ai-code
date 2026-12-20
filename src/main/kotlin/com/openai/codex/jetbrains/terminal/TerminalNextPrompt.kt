package com.openai.codex.jetbrains.terminal

import com.intellij.ide.IdeEventQueue
import com.intellij.openapi.util.CheckedDisposable
import com.intellij.openapi.util.Disposer
import com.intellij.terminal.ui.TerminalWidget
import com.jediterm.terminal.model.TerminalModelListener
import com.openai.codex.jetbrains.bridge.CodexModeController
import com.openai.codex.jetbrains.bridge.IdeaPromptOffer
import com.openai.codex.jetbrains.bridge.IdeaPromptOffers
import com.openai.codex.jetbrains.bridge.WebSocketRelay
import java.awt.AWTEvent
import java.awt.Color
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.InputMethodEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JLayeredPane
import javax.swing.SwingUtilities
import javax.swing.Timer

internal class TerminalNextPrompt(
    private val widget: TerminalWidget,
    private val screen: CodexTerminalScreen,
    private val lifetime: CheckedDisposable,
    private val acceptOffer: (IdeaPromptOffer, () -> Boolean) -> Boolean,
    private val onPreviewChanged: (Boolean) -> Unit = {},
) {
    private val panel = screen.panel
    private val revision = AtomicLong()
    private var revisionBeforeInput = -1L
    private var offer: IdeaPromptOffer? = null
    private var tabHeld = false
    private val preview = object : JLabel() {
        override fun contains(x: Int, y: Int) = false

        override fun paintComponent(graphics: Graphics) {
            val drawing = graphics.create() as Graphics2D
            try {
                drawing.color = panel.background
                drawing.fillRect(0, 0, width, height)
                drawing.font = screen.font
                val metrics = drawing.fontMetrics
                val baseline = (height - metrics.height) / 2 + metrics.ascent
                val foreground = panel.foreground
                drawing.color = Color(foreground.red, foreground.green, foreground.blue, 150)
                drawing.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                drawing.drawString(accessibleContext.accessibleName.orEmpty(), 0, baseline)
            } finally {
                drawing.dispose()
            }
        }
    }.apply {
        name = "Terminal next prompt preview"
        isVisible = false
    }
    private val timer = Timer(65) { refreshPreview() }
    private val focusListener = object : FocusAdapter() {
        override fun focusGained(event: FocusEvent) = updatePolling()
        override fun focusLost(event: FocusEvent) {
            tabHeld = false
            timer.stop()
            hidePreview()
        }
    }
    val isPreviewVisible: Boolean get() = preview.isVisible

    init {
        val buffer = panel.terminalTextBuffer
        val modelListener = TerminalModelListener { revision.incrementAndGet() }
        buffer.addModelListener(modelListener)
        panel.addFocusListener(focusListener)
        IdeEventQueue.getInstance().addDispatcher(object : IdeEventQueue.NonLockedEventDispatcher {
            override fun dispatch(e: AWTEvent): Boolean = this@TerminalNextPrompt.dispatch(e)
        }, lifetime)
        Disposer.register(lifetime) {
            buffer.removeModelListener(modelListener)
            val remove = Runnable {
                timer.stop()
                panel.removeFocusListener(focusListener)
                val parent = preview.parent ?: return@Runnable
                val bounds = preview.bounds
                parent.remove(preview)
                parent.repaint(bounds.x, bounds.y, bounds.width, bounds.height)
            }
            if (SwingUtilities.isEventDispatchThread()) remove.run() else SwingUtilities.invokeLater(remove)
        }
    }

    fun showOffer(value: IdeaPromptOffer?) {
        val safe = value?.takeUnless { it.text.isBlank() || it.text.any(Char::isISOControl) }
        if (offer === safe) return
        offer = safe
        updatePolling()
    }

    private fun updatePolling() {
        // Poll only while a suggestion can be shown. Cursor moves can occur without a text change.
        if (offer != null && widget.hasFocus()) timer.start() else timer.stop()
        refreshPreview()
    }

    private fun dispatch(event: AWTEvent): Boolean {
        if (lifetime.isDisposed) return false
        if (event is KeyEvent && tabHeld && isTab(event)) {
            if (event.id == KeyEvent.KEY_RELEASED) tabHeld = false
            if (widget.hasFocus()) {
                event.consume()
                return true
            }
        }
        if (!widget.hasFocus()) return false
        if (event is InputMethodEvent || event is MouseEvent && event.id == MouseEvent.MOUSE_PRESSED &&
            (SwingUtilities.isMiddleMouseButton(event) || SwingUtilities.isRightMouseButton(event))
        ) {
            invalidateScreen()
            return false
        }
        if (event !is KeyEvent || event.isConsumed || event.id != KeyEvent.KEY_PRESSED) return false
        if (event.keyCode != KeyEvent.VK_TAB || event.modifiersEx != 0) {
            if (event.keyCode !in MODIFIER_KEYS) invalidateScreen()
            return false
        }
        val expected = offer ?: return false
        if (!isPreviewVisible) return false

        // Once Tab targets a visible suggestion, don't forward it as Codex's native queue key.
        tabHeld = true
        event.consume()
        val canPaste = currentBounds() != null
        invalidateScreen()
        if (canPaste && acceptOffer(expected) { paste(expected.text) }) {
            showOffer(null)
        }
        return true
    }

    private fun invalidateScreen() {
        // The TTY can still be drawing the old empty prompt when a keystroke arrives.
        revisionBeforeInput = revision.get()
        hidePreview()
    }

    fun paste(text: String): Boolean = pasteIntoTerminal(widget, text)

    private fun currentBounds(): Rectangle? {
        if (!widget.hasFocus() || revisionBeforeInput == revision.get()) return null
        return screen.emptyPromptBounds()
    }

    private fun refreshPreview() {
        if (lifetime.isDisposed) return
        val current = offer
        val bounds = if (current == null) null else currentBounds()
        val layers = SwingUtilities.getRootPane(panel)?.layeredPane
        if (current == null || bounds == null || layers == null) {
            hidePreview()
            return
        }
        if (preview.parent !== layers) layers.add(preview, JLayeredPane.PALETTE_LAYER)
        val origin = SwingUtilities.convertPoint(panel, bounds.location, layers)
        preview.bounds = Rectangle(origin, bounds.size)
        preview.accessibleContext.accessibleName = current.text + "   [Tab]"
        if (!isPreviewVisible) {
            preview.isVisible = true
            onPreviewChanged(true)
        }
        preview.repaint()
    }

    private fun hidePreview() {
        if (!isPreviewVisible) return
        preview.isVisible = false
        onPreviewChanged(false)
    }

    private fun isTab(event: KeyEvent) =
        event.keyCode == KeyEvent.VK_TAB || event.id == KeyEvent.KEY_TYPED && event.keyChar == '\t'

    private companion object {
        val MODIFIER_KEYS = setOf(KeyEvent.VK_SHIFT, KeyEvent.VK_CONTROL, KeyEvent.VK_ALT, KeyEvent.VK_META)
    }
}

internal fun pasteIntoTerminal(widget: TerminalWidget, text: String, editKeys: String = ""): Boolean {
    val connector = widget.ttyConnector?.takeIf { it.isConnected } ?: return false
    return try {
        connector.write("$editKeys\u001b[200~$text\u001b[201~")
        true
    } catch (_: IOException) {
        false
    }
}

internal fun installSystemCodexNextPrompt(
    widget: TerminalWidget,
    screen: CodexTerminalScreen,
    modes: CodexModeController,
    relay: WebSocketRelay,
    lifetime: CheckedDisposable,
    keys: SystemCodexTerminalKeys,
) {
    val offers = checkNotNull(relay.ideaPromptOffers)
    fun currentOffer(): IdeaPromptOffer? {
        val snapshot = modes.snapshot()
        if (relay.ideaPromptDisconnected || !snapshot.canSubmit) return null
        return offers.current()?.takeIf { it.key.threadId == snapshot.threadId }
    }

    val prompt = TerminalNextPrompt(widget, screen, lifetime, acceptOffer = { offer, paste ->
        val staged = currentOffer() === offer && offers.consume(offer, paste)
        if (staged) keys.protectStagedDraftFromTab()
        staged
    })
    val refresh = { if (!lifetime.isDisposed) prompt.showOffer(currentOffer()) }
    val unsubscribeOffers = offers.onChange { SwingUtilities.invokeLater(refresh) }
    val unsubscribeModes = modes.onChange { SwingUtilities.invokeLater(refresh) }
    Disposer.register(lifetime) {
        unsubscribeOffers()
        unsubscribeModes()
    }
    refresh()
}

internal fun createTerminalFallbackPrompt(
    widget: TerminalWidget,
    screen: CodexTerminalScreen,
    modes: CodexModeController,
    offers: IdeaPromptOffers,
    lifetime: CheckedDisposable,
): JButton {
    val button = JButton().apply { isVisible = false }
    fun currentOffer(): IdeaPromptOffer? {
        val snapshot = modes.snapshot()
        return offers.current()?.takeIf { snapshot.canSubmit && it.key.threadId == snapshot.threadId }
    }
    val terminal = TerminalNextPrompt(widget, screen, lifetime, { offer, paste ->
        currentOffer() === offer && offers.consume(offer, paste)
    }, { preview -> button.isVisible = !preview && currentOffer() != null })
    fun refresh() {
        if (lifetime.isDisposed) return
        val offer = currentOffer()
        button.text = offer?.text.orEmpty()
        terminal.showOffer(offer)
        button.isVisible = offer != null && !terminal.isPreviewVisible
    }
    button.addActionListener {
        val offer = currentOffer() ?: return@addActionListener
        if (screen.hasEmptyComposer() && offers.consume(offer) { terminal.paste(offer.text) }) {
            widget.requestFocus()
        }
    }
    val unsubscribeOffers = offers.onChange { SwingUtilities.invokeLater(::refresh) }
    val unsubscribeModes = modes.onChange { SwingUtilities.invokeLater(::refresh) }
    Disposer.register(lifetime) {
        unsubscribeModes()
        unsubscribeOffers()
    }
    return button
}

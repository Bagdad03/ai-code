package com.openai.codex.jetbrains.terminal

import com.openai.codex.jetbrains.bridge.CodexMode
import com.openai.codex.jetbrains.bridge.CodexModeController
import com.openai.codex.jetbrains.bridge.CodexQuotaUsage
import com.openai.codex.jetbrains.bridge.CodexThreadDetails
import com.openai.codex.jetbrains.bridge.ThreadAttachment
import java.awt.Component
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.swing.JPanel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexTerminalModeControlsTest {
    private val modes = CodexModeController()
    private val terminal = JPanel()
    private val input = JPanel().also(terminal::add)
    private val owner = Any()

    @Test
    fun `thread line keeps context and model ahead of a long session name`() {
        assertEquals(null, terminalThreadText(modes.snapshot()))
        connect()
        val details = CodexThreadDetails("test-model", "high", "Fix\nparser", 25)
        val snapshot = modes.snapshot().copy(details = details)
        assertEquals("Model: test-model high  ·  Context: 25% used  ·  Session: Fix parser", terminalThreadText(snapshot))
        val fast = snapshot.copy(details = details.copy(fast = true))
        assertEquals("Model: test-model high  ·  Fast  ·  Context: 25% used  ·  Session: Fix parser", terminalThreadText(fast))
        val unnamed = snapshot.copy(threadId = "abcdefgh-12345678", details = CodexThreadDetails("test-model"))
        assertEquals("Model: test-model  ·  Context: —  ·  Session: 12345678", terminalThreadText(unnamed))
    }

    @Test
    fun `footer distinguishes reported usage from unavailable limits`() {
        connect()
        assertEquals("Account: Primary account  ·  Manual mode  ·  5h —  ·  Week —", terminalStatusText(modes.snapshot(), CodexAccountProfile.PRIMARY))

        modes.updateUsage(owner) { CodexQuotaUsage(fiveHourUsedPercent = 0, weeklyUsedPercent = 38) }
        assertTrue(modes.select(CodexMode.AUTO))

        assertEquals("Account: Primary account  ·  Auto mode  ·  5h 0% used  ·  Week 38% used", terminalStatusText(modes.snapshot(), CodexAccountProfile.PRIMARY))
    }

    @Test
    fun `footer shows each quota reset in local time and includes the date for another day`() {
        val now = ZonedDateTime.of(2026, 12, 5, 15, 20, 0, 0, ZoneId.of("Asia/Irkutsk"))
        val today = now.withHour(18).withMinute(40)
        val later = today.plusDays(3).withHour(8).withMinute(15)
        val bucket = Json.parseToJsonElement("""
            {"primary":{"usedPercent":23,"windowDurationMins":300,"resetsAt":${today.toEpochSecond()}},
             "secondary":{"usedPercent":41,"windowDurationMins":10080,"resetsAt":${later.toEpochSecond()}}}
        """.trimIndent()).jsonObject
        connect()
        modes.updateUsage(owner) { it.merge(bucket) }

        val text = terminalStatusText(modes.snapshot(), CodexAccountProfile.PRIMARY, now)
        val laterDate = later.format(DateTimeFormatter.ofPattern("d MMM"))
        assertTrue(text, text.contains("5h 23% used (resets 18:40)"))
        assertTrue(text, text.contains("Week 41% used (resets $laterDate 08:15)"))
    }

    @Test
    fun `hiding quotas preserves the profile and both modes`() {
        connect()
        modes.updateUsage(owner) { CodexQuotaUsage(fiveHourUsedPercent = 23, weeklyUsedPercent = 38) }
        modes.beginTurn(owner, "thread")
        modes.cycle()

        assertEquals(
            "Account: Second account  ·  Manual mode  ·  Next: Auto edits",
            terminalStatusText(modes.snapshot(), CodexAccountProfile.SECONDARY, hideQuotas = true),
        )
    }

    @Test
    fun `footer shows when Codex rejected guidance for the active request`() {
        connect()
        modes.beginTurn(owner, "thread")
        assertTrue(modes.choose(CodexMode.PLAN))
        modes.rejectModeGuidance(owner, requireNotNull(modes.queuedMode()))

        val status = terminalStatusText(modes.snapshot(), CodexAccountProfile.PRIMARY, hideQuotas = true)
        assertTrue(status.contains("Manual mode"))
        assertTrue(status.contains("Plan applies to the next request only"))
    }

    @Test
    fun `footer names the selected account before Codex connects and after a mode change`() {
        val profile = CodexAccountProfile.SECONDARY
        val email = "second_profile&team@example.invalid"
        assertEquals(
            "Account: $email  ·  Manual mode  ·  5h —  ·  Week —",
            terminalStatusText(modes.snapshot().copy(accountEmail = email), profile),
        )

        connect()
        assertTrue(modes.select(CodexMode.PLAN))
        assertEquals(
            "Account: $email  ·  Plan mode  ·  5h —  ·  Week —",
            terminalStatusText(modes.snapshot().copy(accountEmail = email), profile),
        )
    }

    @Test
    fun `only the managed terminal consumes Shift Tab`() {
        assertFalse(handle(shiftTab(input)))
        connect()
        assertFalse(handle(shiftTab(input), focusOwner = JPanel()))
        assertFalse(handle(shiftTab(input), focusOwner = null))
        assertFalse(handle(shiftTab(input, modifiers = 0)))
        assertFalse(handle(shiftTab(input, modifiers = SHIFT or InputEvent.CTRL_DOWN_MASK)))
        assertEquals(CodexMode.MANUAL, modes.snapshot().mode)

        val pressed = shiftTab(JPanel())
        assertTrue(handle(pressed))
        assertTrue(pressed.isConsumed)
        assertTrue(handle(shiftTab(input, KeyEvent.KEY_RELEASED)))
        val typed = KeyEvent(input, KeyEvent.KEY_TYPED, 0, SHIFT, KeyEvent.VK_UNDEFINED, '\t')
        assertTrue(handle(typed))
        assertEquals(CodexMode.WORKSPACE, modes.snapshot().mode)
    }

    @Test
    fun `Shift Tab shows the queued mode while the current request runs`() {
        connect()
        modes.beginTurn(owner, "thread")

        assertTrue(handle(shiftTab(input)))
        assertEquals(CodexMode.MANUAL, modes.snapshot().mode)
        assertTrue(terminalStatusText(modes.snapshot(), CodexAccountProfile.PRIMARY).contains("Next: Auto edits"))

        assertTrue(handle(shiftTab(input)))
        assertTrue(terminalStatusText(modes.snapshot(), CodexAccountProfile.PRIMARY).contains("Next: Plan"))

        modes.finishTurn(owner)
        assertEquals(CodexMode.PLAN, modes.snapshot().mode)
        assertFalse(terminalStatusText(modes.snapshot(), CodexAccountProfile.PRIMARY).contains("Next:"))
    }

    @Test
    fun `indicator observer receives both menu and shortcut selections and can detach`() {
        connect()
        val selected = mutableListOf<CodexMode>()
        val unsubscribe = modes.onChange { selected += modes.snapshot().mode }

        assertTrue(modes.select(CodexMode.PLAN))
        assertTrue(handle(shiftTab(input)))
        unsubscribe()
        assertTrue(modes.select(CodexMode.MANUAL))

        assertEquals(listOf(CodexMode.PLAN, CodexMode.AUTO), selected)
    }

    private fun connect() {
        modes.connect(owner)
        assertEquals(ThreadAttachment.ACCEPTED, modes.beginThreadChange(owner, null))
        assertTrue(modes.finishThreadChange(owner, "thread"))
    }

    private fun shiftTab(component: Component, id: Int = KeyEvent.KEY_PRESSED, modifiers: Int = SHIFT) =
        KeyEvent(component, id, 0, modifiers, KeyEvent.VK_TAB, '\t')

    private fun handle(event: KeyEvent, focusOwner: Component? = input) =
        handleModeShortcut(event, terminal, focusOwner, modes)

    private companion object {
        const val SHIFT = InputEvent.SHIFT_DOWN_MASK
    }
}

// Modified for AI Code from Codex CLI Companion by lawlielt.

package com.openai.codex.jetbrains.terminal

import com.openai.codex.jetbrains.bridge.CodexMode
import com.openai.codex.jetbrains.bridge.CodexModeController
import com.openai.codex.jetbrains.bridge.ThreadAttachment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

class CodexTerminalControllerTest {
    private val root = Path.of("project")
    private val factory = FakeSessionFactory()
    private val controller = CodexTerminalController(factory)

    @Test
    fun `opens a new project-root terminal for each launch`() {
        controller.open(Path.of(".", "project"))
        val first = factory.created.single()
        first.connect("first")
        first.modes.select(CodexMode.PLAN)

        controller.open(root)

        val second = factory.created.last()
        assertEquals(listOf("AI Code 1 (Primary account)", "AI Code 2 (Primary account)"), factory.created.map { it.tabName })
        assertEquals(listOf(root.toAbsolutePath(), root.toAbsolutePath()), factory.created.map { it.workingDirectory })
        assertEquals(1, first.focusCount)
        assertEquals(1, second.focusCount)
        assertTrue(first.isOpen)
        assertEquals(CodexMode.PLAN, first.modes.snapshot().mode)
        assertEquals("first", first.modes.snapshot().threadId)
        assertSame(second.modes, controller.activeModes())
        assertEquals(CodexMode.MANUAL, second.modes.snapshot().mode)
        assertNull(second.modes.snapshot().threadId)
    }

    @Test
    fun `opening a second account tab keeps the first account tab available`() {
        controller.open(root, showAccountEmail = true)
        val first = factory.created.single().apply { connect("primary-thread") }

        controller.open(root, CodexAccountProfile.SECONDARY)
        val second = factory.created.last().apply { connect("secondary-thread") }

        assertEquals(CodexAccountProfile.PRIMARY, first.profile)
        assertEquals(CodexAccountProfile.SECONDARY, second.profile)
        assertTrue(first.modes.showAccountEmail)
        assertFalse(second.modes.showAccountEmail)
        assertNull(second.modes.snapshot().accountEmail)
        assertEquals("AI Code 2 (Second account)", second.tabName)
        assertSame(second.modes, controller.activeModes())
        first.select()
        assertSame(first.modes, controller.activeModes())
        assertEquals("primary-thread", first.modes.snapshot().threadId)
    }

    @Test
    fun `routes mode selection and editor references to the last selected tab`() {
        val first = openConnected("first")
        val second = openConnected("second")
        second.modes.select(CodexMode.AUTO)
        first.select()

        assertSame(first.modes, controller.activeModes())
        assertTrue(controller.activeModes()!!.select(CodexMode.PLAN))
        assertTrue(controller.hasLiveSession(root.resolve(".")))
        assertFalse(controller.hasLiveSession(Path.of("other-project")))
        assertTrue(controller.stage(root, "@src/Main.kt#L4-8 "))

        assertEquals(listOf("@src/Main.kt#L4-8 "), first.stagedText)
        assertEquals(emptyList<String>(), second.stagedText)
        assertEquals(CodexMode.PLAN, first.modes.snapshot().mode)
        assertEquals(CodexMode.AUTO, second.modes.snapshot().mode)
    }

    @Test
    fun `closing the selected tab falls back to the most recently selected open tab`() {
        val first = openConnected("first")
        val second = openConnected("second")
        val third = openConnected("third")
        first.select()
        second.select()

        second.close()
        assertSame(first.modes, controller.activeModes())
        assertTrue(controller.stage(root, "@README.md "))
        assertEquals(listOf("@README.md "), first.stagedText)

        first.close()
        assertSame(third.modes, controller.activeModes())
        third.close()
        assertNull(controller.activeModes())
        assertFalse(controller.hasLiveSession(root))
    }

    @Test
    fun `automatic editor context follows the selected tab and clears when the last tab closes`() {
        val selections = mutableListOf<EditorSelectionTarget?>()
        val routedController = CodexTerminalController(factory) { selections.add(it) }
        routedController.open(root)
        val first = factory.created.single()
        val nested = root.resolve("nested repository")
        routedController.open(nested)
        val second = factory.created.last()
        assertEquals(nested.toAbsolutePath(), routedController.activeWorkingDirectory())

        first.select()
        assertEquals(root.toAbsolutePath(), routedController.activeWorkingDirectory())
        first.select()
        first.close()
        second.close()

        val firstTarget = EditorSelectionTarget(checkNotNull(first.editorSelectionFile), root.toAbsolutePath())
        val secondTarget = EditorSelectionTarget(checkNotNull(second.editorSelectionFile), nested.toAbsolutePath())
        assertEquals(listOf(firstTarget, secondTarget, firstTarget, secondTarget, null), selections)
    }

    @Test
    fun `a failed launch keeps the previously selected session`() {
        val first = openConnected("first")
        factory.failNextLaunch = true

        assertThrows(IllegalStateException::class.java) { controller.open(root) }

        assertSame(first.modes, controller.activeModes())
        assertTrue(controller.hasLiveSession(root))
    }

    @Test
    fun `unconnected and idle selected tabs do not send references to another tab`() {
        assertFalse(controller.hasLiveSession(root))
        assertFalse(controller.stage(root, "@README.md "))
        assertTrue(factory.created.isEmpty())

        val first = openConnected("first")
        controller.open(root)
        val second = factory.created.last()

        second.state = TerminalCommandState.RUNNING
        assertFalse(controller.hasLiveSession(root))
        assertFalse(controller.stage(root, "@README.md "))

        second.connect("second")
        second.state = TerminalCommandState.IDLE
        assertFalse(controller.hasLiveSession(root))
        assertFalse(controller.stage(root, "@README.md "))

        second.state = TerminalCommandState.UNKNOWN
        assertFalse(controller.hasLiveSession(root))
        assertFalse(controller.stage(root, "@README.md "))

        assertTrue(first.stagedText.isEmpty())
        assertTrue(second.stagedText.isEmpty())
    }

    @Test
    fun `literal staging rejects empty text and line breaks without writing or submitting`() {
        val session = openConnected("first")

        assertFalse(controller.stage(root, ""))
        assertFalse(controller.stage(root, "@README.md\n"))
        assertFalse(controller.stage(root, "@README.md\r"))

        assertEquals(emptyList<String>(), session.stagedText)
        assertEquals(1, session.focusCount)
    }

    @Test
    fun `literal staging fails safely when the terminal cannot accept input`() {
        val session = openConnected("first")
        session.acceptsStaging = false

        assertFalse(controller.stage(root, "@README.md "))

        assertEquals(listOf("@README.md "), session.stageAttempts)
        assertEquals(emptyList<String>(), session.stagedText)
        assertEquals(1, factory.created.size)
    }

    private fun openConnected(threadId: String): FakeSession {
        controller.open(root)
        return factory.created.last().apply { connect(threadId) }
    }

    private class FakeSessionFactory : CodexTerminalSessionFactory {
        val created = mutableListOf<FakeSession>()
        var failNextLaunch = false

        override fun create(
            workingDirectory: Path,
            tabName: String,
            modes: CodexModeController,
            profile: CodexAccountProfile,
            onSelected: () -> Unit,
            onClosed: () -> Unit,
        ): CodexTerminalSession {
            check(!failNextLaunch) { "Could not start the terminal" }
            return FakeSession(workingDirectory, tabName, modes, profile, onSelected, onClosed).also(created::add)
        }
    }

    private class FakeSession(
        val workingDirectory: Path,
        val tabName: String,
        val modes: CodexModeController,
        val profile: CodexAccountProfile,
        private val onSelected: () -> Unit,
        private val onClosed: () -> Unit,
    ) : CodexTerminalSession {
        private val owner = Any()
        override val editorSelectionFile = workingDirectory.resolve(tabName).resolve("editor-selection.json")
        override var isOpen = true
            private set
        var state = TerminalCommandState.IDLE
        var focusCount = 0
        var acceptsStaging = true
        val stageAttempts = mutableListOf<String>()
        val stagedText = mutableListOf<String>()

        fun connect(threadId: String) {
            state = TerminalCommandState.RUNNING
            modes.connect(owner)
            assertEquals(ThreadAttachment.ACCEPTED, modes.beginThreadChange(owner, null))
            assertTrue(modes.finishThreadChange(owner, threadId))
        }

        fun select() = onSelected()

        fun close() {
            isOpen = false
            modes.disconnect(owner)
            onClosed()
        }

        override fun focus() {
            focusCount++
        }

        override fun commandState(): TerminalCommandState = state

        override fun stageText(text: String, selection: EditorSelection?): Boolean {
            stageAttempts += text
            if (!acceptsStaging) return false
            stagedText += text
            return true
        }
    }
}

package com.openai.codex.jetbrains.terminal

import com.openai.codex.jetbrains.bridge.TurnKey
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.AclFileAttributeView
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CodexUpdateExchangeTest {
    @get:Rule val folder = TemporaryFolder()
    private val request = TurnKey("thread", "running")
    private val active = CodexUpdateExitState("thread", 1, 2, 3, idle = false, turn = request)
    private val idle = active.copy(idle = true, turn = null)

    @Test
    fun `Windows participants use a directory limited to the local user`() {
        val directory = folder.root.toPath()
        assumeTrue(Files.getFileStore(directory).supportsFileAttributeView(AclFileAttributeView::class.java))
        val first = CodexUpdateExchange.forCurrentUser(directory)
        val second = CodexUpdateExchange.forCurrentUser(directory)
        val peer = CodexUpdatePeer(listOf(tab(directory, "Test", idle)), null)
        assertEquals(Unit, first.transact { publish(peer) })
        assertEquals(listOf(peer), second.transact { peers() })
        val mailbox = directory.resolve("AI-Code-System-Codex-Update-v1")
        val acl = Files.getFileAttributeView(mailbox, AclFileAttributeView::class.java).acl
        assertEquals(listOf(Files.getOwner(directory)), acl.map { it.principal() })
    }

    @Test
    fun `peers see distinct windows and cancellation withdraws only the coordinator's consent`() {
        val directory = folder.root.toPath()
        val prefix = directory.resolve("npm")
        val coordinator = CodexUpdateExchange(directory)
        val otherIdea = CodexUpdateExchange(directory)
        val first = tab(prefix, "First project", idle)
        val second = tab(prefix, "Second project", active)
        val draft = tab(prefix, "Draft", null)
        val otherInstall = tab(directory.resolve("other"), "Other installation", idle)
        val peer = CodexUpdatePeer(listOf(second, draft, otherInstall), null)
        val consent = CodexUpdateConsent(UUID.randomUUID(), prefix, mapOf(first.id to idle, second.id to active), true, false)

        assertEquals(Unit, otherIdea.transact { publish(peer) })
        assertEquals(listOf(peer), coordinator.transact { peers() })
        val coordinatorState = CodexUpdatePeer(listOf(first), consent)
        assertEquals(Unit, coordinator.transact { publish(coordinatorState) })
        assertEquals(listOf(coordinatorState), otherIdea.transact { peers() })

        assertEquals(Unit, otherIdea.transact {
            assertNull(coordinator.transact { publish(CodexUpdatePeer(listOf(first), null)) })
        })
        val cancelled = coordinatorState.copy(consent = null)
        assertEquals(Unit, coordinator.transact { publish(cancelled) })
        assertEquals(listOf(cancelled), otherIdea.transact { peers() })
    }

    @Test
    fun `launch registration requires the lock and publishes only outside an installation`() {
        val directory = folder.root.toPath()
        val prefix = directory.resolve("npm")
        val updater = CodexUpdateExchange(directory)
        val launcher = CodexUpdateExchange(directory)
        val starting = tab(prefix, "Starting", null)
        val registration = CodexUpdatePeer(listOf(starting), null)
        val consent = CodexUpdateConsent(UUID.randomUUID(), prefix, emptyMap(), false, true)

        updater.transact {
            assertNull(launcher.registerLaunch(starting.executable) { error("Launch proceeded without the lock") })
            publish(CodexUpdatePeer(emptyList(), consent))
        }
        assertEquals(false, launcher.registerLaunch(starting.executable) { registration })
        assertEquals(emptyList<CodexUpdatePeer>(), updater.transact { peers() })

        updater.transact { publish(CodexUpdatePeer(emptyList(), null)) }
        assertEquals(false, launcher.registerLaunch(starting.executable) { registration.copy(consent = consent) })
        assertEquals(true, launcher.registerLaunch(starting.executable) { registration })
        assertEquals(listOf(registration), updater.transact { peers() })
    }

    @Test
    fun `stop interrupts only the approved request and exits after it finishes`() {
        val log = mutableListOf<String>()
        var state = active
        val session = session({ state }, log)
        val exit = ExitProgress()
        repeat(2) { exit.advance(true, active, session) }
        assertEquals(listOf("interrupt"), log)
        state = idle
        repeat(2) { exit.advance(true, active, session) }
        assertEquals(listOf("interrupt", "exit"), log)
    }

    @Test
    fun `waiting leaves the request running until an empty idle prompt is available`() {
        val log = mutableListOf<String>()
        var state = active
        val session = session({ state }, log)
        val exit = ExitProgress()
        exit.advance(false, active, session)
        assertEquals(emptyList<String>(), log)
        state = idle
        exit.advance(false, active, session)
        assertEquals(listOf("exit"), log)
    }

    @Test
    fun `an observed draft or different request requires fresh consent`() {
        for (changed in listOf(
            CodexUpdateSnapshot(active.copy(turn = request.copy(turnId = "new")), true),
            CodexUpdateSnapshot(idle.copy(turnRevision = idle.turnRevision + 1), true),
            CodexUpdateSnapshot(idle.copy(inputRevision = idle.inputRevision + 1), null),
            CodexUpdateSnapshot(active, false),
        )) {
            val log = mutableListOf<String>()
            var state = changed
            val session = sessionWithSnapshot({ state }, log)
            val exit = ExitProgress()
            exit.advance(true, active, session)
            state = CodexUpdateSnapshot(idle, true)
            exit.advance(true, active, session)
            assertEquals(emptyList<String>(), log)
        }
    }

    @Test
    fun `a transient unreadable composer delays action until the approved state is visible`() {
        val log = mutableListOf<String>()
        var state = CodexUpdateSnapshot(active, null)
        val session = sessionWithSnapshot({ state }, log)
        val exit = ExitProgress()
        exit.advance(true, active, session)
        assertEquals(emptyList<String>(), log)
        state = CodexUpdateSnapshot(active, true)
        exit.advance(true, active, session)
        state = CodexUpdateSnapshot(idle, null)
        exit.advance(true, active, session)
        assertEquals(listOf("interrupt"), log)
        state = CodexUpdateSnapshot(idle, true)
        exit.advance(true, active, session)
        assertEquals(listOf("interrupt", "exit"), log)
    }

    private fun tab(prefix: Path, name: String, state: CodexUpdateExitState?) =
        CodexUpdateTab(UUID.randomUUID(), name, prefix.resolve("codex.cmd"), state)

    private fun session(state: () -> CodexUpdateExitState?, log: MutableList<String>) =
        sessionWithSnapshot({ state()?.let { CodexUpdateSnapshot(it, true) } }, log)

    private fun sessionWithSnapshot(state: () -> CodexUpdateSnapshot?, log: MutableList<String>) =
        CodexUpdateSession("test", { true }, state, { turn, revision ->
            assertEquals(request, turn)
            assertEquals(active.promptRevision, revision)
            log += "interrupt"
        }, { expected ->
            assertEquals(idle, expected)
            log += "exit"
            true
        })
}

package com.openai.codex.jetbrains.terminal

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.util.concurrency.AppExecutorUtil
import com.openai.codex.jetbrains.bridge.TurnKey
import java.io.IOException
import java.nio.file.Path
import java.util.UUID
import javax.swing.JButton
import javax.swing.SwingUtilities
import javax.swing.Timer

internal data class CodexUpdateExitState(
    val thread: String,
    val promptRevision: Long,
    val inputRevision: Long,
    val turnRevision: Long,
    val idle: Boolean,
    val turn: TurnKey?,
) {
    fun sameDraft(other: CodexUpdateExitState): Boolean =
        thread == other.thread && promptRevision == other.promptRevision &&
            inputRevision == other.inputRevision && turnRevision == other.turnRevision
}

internal data class CodexUpdateSnapshot(val state: CodexUpdateExitState, val composerEmpty: Boolean?)

internal class CodexUpdateSession(
    val name: String,
    val running: () -> Boolean,
    val snapshot: () -> CodexUpdateSnapshot?,
    val interrupt: (TurnKey, Long) -> Unit,
    val exit: (CodexUpdateExitState) -> Boolean,
) {
    val id: UUID = UUID.randomUUID()
}

/** Owns confirmed npm updates for the lifetime of IDEA, including when every originating tab closes. */
@Service(Service.Level.APP)
internal class SystemCodexUpdateControls : Disposable {
    private val watches = mutableMapOf<Path, Watch>()
    private val checks = Timer(15 * 60 * 1000) { watches.values.toList().forEach(::refresh) }
    private val waiting = Timer(2_000) { poll() }
    private val exchange by lazy { CodexUpdateExchange.forCurrentUser() }
    private val applied = mutableMapOf<Pair<UUID, UUID>, ExitProgress>()
    private var confirming = false
    private var pending: Pending? = null
    private var installing = false
    private var updateGeneration = 0L
    @Volatile private var disposed = false

    fun button(project: Project, executable: Path, lifetime: Disposable, session: CodexUpdateSession): JButton {
        val watch = watches.getOrPut(executable) { Watch(executable) }
        val button = JButton().apply {
            addActionListener {
                val update = pending
                if (update != null && watch.uses(update.offer)) cancel(update) else confirm(project, watch)
            }
        }
        watch.sessions[button] = session
        Disposer.register(lifetime) {
            onEdt {
                watch.sessions.remove(button)
                retireIfUnused(watch)
                if (watches.values.none { it.sessions.isNotEmpty() }) checks.stop()
                poll()
            }
        }
        when (exchange.registerLaunch(executable) { localPeer() }) {
            true -> Unit
            false -> error("System Codex is updating. Open a tab when the installation finishes.")
            null -> error("Could not check the other IDEA windows. Try opening the System Codex tab again.")
        }
        render(watch)
        if (watch.sessions.size == 1) refresh(watch)
        if (!checks.isRunning) checks.start()
        if (!waiting.isRunning) waiting.start()
        return button
    }

    fun isInstalling(executable: Path): Boolean =
        installing && pending?.offer?.let { executable.uses(it.prefix) } == true ||
            runCatching { exchange.transact { peers().any { it.consent?.let { plan ->
                plan.installing && executable.uses(plan.prefix)
            } == true } } }.getOrNull() == true

    private fun refresh(watch: Watch) {
        if (disposed || pending != null || watch.checking || watch.sessions.isEmpty()) return
        watch.checking = true
        val generation = updateGeneration
        val retry = watch.offer?.takeIf { it.needsRepair }
        AppExecutorUtil.getAppExecutorService().execute {
            val offer = runCatching { NpmCodexUpdate.fromPath()?.findOffer(watch.executable, retry) }.getOrNull()
            onEdt {
                watch.checking = false
                if (pending == null && generation == updateGeneration) {
                    watch.offer = offer
                    render(watch)
                } else if (pending == null) {
                    refresh(watch)
                }
                retireIfUnused(watch)
            }
        }
    }

    private fun confirm(project: Project, watch: Watch) {
        val offer = watch.offer ?: return
        if (pending != null || confirming || project.isDisposed) return
        val peers = runCatching { exchange.transact { peers() } }.getOrNull()
        if (peers == null) {
            coordinationUnavailable()
            return
        }
        val prefix = offer.prefix.canonicalUpdatePath()
        if (peers.any { it.consent?.prefix == prefix }) {
            notification("Another IDEA is already updating this System Codex installation.", NotificationType.INFORMATION).notify(null)
            return
        }
        val sessions = (localPeer().tabs + peers.flatMap { it.tabs }).filter { it.executable.uses(offer.prefix) }
        val candidates = sessions.mapNotNull { tab -> tab.state?.let { tab.id to it } }.toMap()
        val hasActiveRequests = candidates.values.any { it.turn != null }
        val description = buildString {
            appendLine("Update System Codex from ${offer.installed} to ${offer.version} through npm?")
            appendLine("Installation starts after all processes using this npm installation exit.")
            if (sessions.isNotEmpty()) {
                appendLine()
                appendLine("AI Code tabs using this installation:")
                for (session in sessions) {
                    val state = session.state
                    val status = when {
                        state == null -> "draft present or state unavailable; stays open"
                        state.idle -> "ready to exit"
                        else -> "active request; stops only if you choose Stop requests"
                    }
                    appendLine("• ${session.name} — $status")
                }
            }
        }
        val options = when {
            hasActiveRequests -> arrayOf("Wait for replies and close tabs", "Stop requests and close tabs", "Cancel")
            candidates.isNotEmpty() -> arrayOf("Close tabs and update", "Cancel")
            else -> arrayOf("Wait and update", "Cancel")
        }
        confirming = true
        val answer = try {
            Messages.showDialog(project, description, "Update System Codex", options, options.lastIndex, Messages.getWarningIcon())
        } finally {
            confirming = false
        }
        if (answer != 0 && !(hasActiveRequests && answer == 1)) return
        if (pending != null || watch.offer != offer || project.isDisposed) return
        val update = Pending(watch, offer, CodexUpdateConsent(UUID.randomUUID(), prefix, candidates, answer == 1, false))
        val started = runCatching {
            exchange.transact {
                if (peers().any { it.consent?.prefix == prefix }) return@transact false
                publish(localPeer(consent = update.consent))
                pending = update
                true
            }
        }.getOrNull()
        if (started != true) {
            if (started == null) coordinationUnavailable() else {
                notification("Another IDEA is already updating this System Codex installation.", NotificationType.INFORMATION).notify(null)
            }
            return
        }
        updateGeneration++
        val notice = notification(
            "Waiting to update Codex to ${offer.version}. Exit other sessions using this npm installation.",
            NotificationType.INFORMATION,
        ).addAction(NotificationAction.createSimple("Show Codex processes") {
            val processes = update.holders.joinToString().ifEmpty { "None found yet" }
            val tabs = update.openTabs.joinToString("\n") { tab ->
                "${tab.name} — " + when {
                    tab.state == null -> "draft present or state unavailable"
                    tab.id !in update.consent.approved -> "opened after confirmation or left open"
                    else -> "waiting for this tab to exit"
                }
            }
            Messages.showInfoMessage(
                "Codex processes using this npm installation (PID): $processes" +
                    if (tabs.isEmpty()) "" else "\n\nOpen AI Code tabs:\n$tabs",
                "System Codex Update",
            )
        }).addAction(NotificationAction.createSimple("Cancel Codex update") { onEdt { cancel(update) } })
        update.notice = notice
        notice.notify(null)
        watches.values.forEach(::render)
        waiting.start()
        poll()
    }

    private fun poll() {
        if (disposed) return
        val update = pending
        val coordinated = runCatching {
            exchange.transact {
                val peers = peers()
                val local = localPeer()
                publish(local)
                val consents = peers.mapNotNull { it.consent } + listOfNotNull(local.consent)
                val activeIds = consents.mapTo(mutableSetOf()) { it.id }
                applied.keys.retainAll { it.first in activeIds }
                consents.filterNot { it.installing }.forEach(::applyConsent)
                if (update != null) update.openTabs = (local.tabs + peers.flatMap { it.tabs })
                    .filter { it.executable.uses(update.offer.prefix) }
                true
            }
        }.getOrElse { error ->
            if (update != null && !installing) {
                fail(update, IOException("Could not coordinate System Codex across IDEA windows.", error))
            }
            return
        }
        if (coordinated != true) return
        if (update?.cancelRequested == true) {
            finish(update)
            return
        }
        if (update == null) {
            if (watches.values.none { it.sessions.isNotEmpty() }) waiting.stop()
            return
        }
        if (installing || update.checking) return
        val offer = update.offer
        update.checking = true
        AppExecutorUtil.getAppExecutorService().execute {
            val holders = runCatching { npmCodexHolders(offer.prefix) }
            onEdt {
                update.checking = false
                if (pending !== update) return@onEdt
                holders.fold(
                    onSuccess = { pids ->
                        update.holders = pids
                        watches.values.forEach(::render)
                        if (pids.isEmpty() && !update.cancelRequested) beginInstall(update, offer)
                    },
                    onFailure = { fail(update, IOException("Could not check for Codex sessions using this installation.", it)) },
                )
            }
        }
    }

    private fun localPeer(consent: CodexUpdateConsent? = pending?.takeUnless { it.cancelRequested }?.consent) =
        CodexUpdatePeer(watches.values.flatMap { watch ->
            watch.sessions.values.filter { it.running() }.map { session ->
                val state = session.snapshot()?.takeIf { it.composerEmpty == true }?.state
                    ?.takeIf { it.idle || it.turn != null }
                CodexUpdateTab(session.id, session.name, watch.executable, state)
            }
        }, consent)

    private fun applyConsent(consent: CodexUpdateConsent) {
        watches.values.filter { it.executable.uses(consent.prefix) }.flatMap { it.sessions.values }.forEach { session ->
            val expected = consent.approved[session.id] ?: return@forEach
            if (!session.running()) return@forEach
            val progress = applied.getOrPut(consent.id to session.id) { ExitProgress() }
            progress.advance(consent.interrupt, expected, session)
        }
    }

    private fun beginInstall(update: Pending, offer: NpmCodexUpdate.Offer) {
        val ready = runCatching {
            exchange.transact {
                val local = localPeer()
                val peers = peers()
                if (peers.any { it.consent?.prefix == update.consent.prefix } ||
                    (local.tabs + peers.flatMap { it.tabs }).any { it.executable.uses(offer.prefix) }
                ) {
                    return@transact false
                }
                val installingConsent = update.consent.copy(installing = true)
                publish(local.copy(consent = installingConsent))
                update.consent = installingConsent
                true
            }
        }.getOrNull()
        if (ready == true) install(update, offer)
    }

    private fun install(update: Pending, offer: NpmCodexUpdate.Offer) {
        installing = true
        watches.values.forEach(::render)
        AppExecutorUtil.getAppExecutorService().execute {
            val result = runCatching {
                val npm = NpmCodexUpdate.fromPath() ?: throw IOException("npm.cmd is no longer available on IDEA's PATH.")
                npm.install(offer) { npmCodexHolders(offer.prefix).isNotEmpty() }
            }
            onEdt {
                installing = false
                result.fold(
                    onSuccess = {
                        watches.values.filter { it.uses(offer) }.forEach { it.offer = null }
                        finish(update)
                        notification("System Codex ${offer.version} is installed. Start Codex again to use it.",
                            NotificationType.INFORMATION).notify(null)
                    },
                    onFailure = { error ->
                        if (error is NpmCodexUpdate.IncompleteInstall) update.offer = error.retry
                        val fileAccessError = error is NpmCodexUpdate.InstallFileAccessError ||
                            error.cause is NpmCodexUpdate.InstallFileAccessError
                        if (error is NpmCodexUpdate.InstallationInUse || fileAccessError && update.accessRetries++ < 2) {
                            update.consent = update.consent.copy(installing = false)
                            watches.values.forEach(::render)
                        } else {
                            fail(update, error)
                        }
                    },
                )
            }
        }
    }

    private fun fail(update: Pending, error: Throwable) {
        update.origin.offer = update.offer
        finish(update)
        val message = (error as? IOException)?.message ?: "Could not verify the selected npm installation."
        notification(message, NotificationType.ERROR).notify(null)
    }

    private fun cancel(update: Pending) {
        if (pending !== update || installing) return
        update.origin.offer = update.offer
        update.cancelRequested = true
        poll()
    }

    private fun finish(update: Pending) {
        pending = null
        update.notice?.expire()
        retireIfUnused(update.origin)
        watches.values.toList().forEach {
            render(it)
            refresh(it)
        }
        runCatching { exchange.transact { publish(localPeer()) } }
    }

    private fun render(watch: Watch) {
        val update = pending?.takeIf { watch.uses(it.offer) }
        val offer = watch.offer
        watch.sessions.keys.forEach { button ->
            button.isVisible = offer != null || update != null
            button.isEnabled = !installing && (pending == null && offer != null || update != null)
            button.text = when {
                update != null && installing -> "Updating Codex to ${update.offer.version}…"
                update != null -> "Cancel Codex update"
                else -> offer?.let { "Update Codex to ${it.version}" }.orEmpty()
            }
            button.toolTipText = update?.holders?.takeIf { it.isNotEmpty() }?.joinToString(
                prefix = "Waiting for Codex processes (PID): ",
            )
        }
    }

    private fun retireIfUnused(watch: Watch) {
        if (pending?.origin !== watch && watch.sessions.isEmpty() && !watch.checking) watches.remove(watch.executable)
    }

    private fun notification(message: String, type: NotificationType) =
        NotificationGroupManager.getInstance().getNotificationGroup("AI Code")
            .createNotification("System Codex Update", message, type)

    private fun coordinationUnavailable() =
        notification("Could not check the other IDEA windows. Try updating System Codex again.", NotificationType.WARNING).notify(null)

    private fun onEdt(action: () -> Unit) {
        val guarded = Runnable { if (!disposed) action() }
        if (SwingUtilities.isEventDispatchThread()) guarded.run() else SwingUtilities.invokeLater(guarded)
    }

    override fun dispose() {
        disposed = true
        checks.stop()
        waiting.stop()
        pending?.notice?.expire()
        runCatching { exchange.transact { publish(CodexUpdatePeer(emptyList(), null)) } }
    }

    private class Watch(val executable: Path) {
        val sessions = mutableMapOf<JButton, CodexUpdateSession>()
        var checking = false
        var offer: NpmCodexUpdate.Offer? = null

        fun uses(offer: NpmCodexUpdate.Offer) = executable == offer.executable || executable.uses(offer.prefix)
    }

    private class Pending(
        val origin: Watch,
        var offer: NpmCodexUpdate.Offer,
        var consent: CodexUpdateConsent,
    ) {
        var checking = false
        var holders: List<Long> = emptyList()
        var openTabs: List<CodexUpdateTab> = emptyList()
        var cancelRequested = false
        var accessRetries = 0
        var notice: Notification? = null
    }

}

internal class ExitProgress {
    private var interruptSent = false
    private var finished = false

    fun advance(interrupt: Boolean, expected: CodexUpdateExitState, session: CodexUpdateSession) {
        if (finished) return
        val snapshot = session.snapshot() ?: return
        val state = snapshot.state
        if (snapshot.composerEmpty == false || !expected.sameDraft(state) || state.turn != null && state.turn != expected.turn) {
            finished = true
        } else if (snapshot.composerEmpty == true) {
            if (state.idle && state.turn == null) {
                finished = session.exit(state)
            } else if (interrupt && !interruptSent && state.turn != null) {
                session.interrupt(state.turn, state.promptRevision)
                interruptSent = true
            }
        }
    }
}

private fun Path.canonicalUpdatePath(): Path = runCatching { toRealPath() }.getOrElse { normalize() }

internal fun Path.uses(prefix: Path): Boolean {
    val executable = canonicalUpdatePath()
    return (npmCodexImages(prefix) + listOf(prefix.resolve("codex.cmd"))).any { executable == it.canonicalUpdatePath() }
}


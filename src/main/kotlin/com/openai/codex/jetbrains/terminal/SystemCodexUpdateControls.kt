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
import javax.swing.JButton
import javax.swing.SwingUtilities
import javax.swing.Timer

internal data class CodexUpdateExitState(
    val thread: String,
    val promptRevision: Long,
    val inputRevision: Long,
    val idle: Boolean,
    val turn: TurnKey?,
) {
    fun sameDraft(other: CodexUpdateExitState): Boolean =
        thread == other.thread && promptRevision == other.promptRevision && inputRevision == other.inputRevision
}

internal class CodexUpdateSession(
    val name: String,
    val running: () -> Boolean,
    val exitState: () -> CodexUpdateExitState?,
    val interrupt: (TurnKey, Long) -> Unit,
    val exit: () -> Boolean,
)

/** Owns confirmed npm updates for the lifetime of IDEA, including when every originating tab closes. */
@Service(Service.Level.APP)
internal class SystemCodexUpdateControls : Disposable {
    private val watches = mutableMapOf<Path, Watch>()
    private val checks = Timer(15 * 60 * 1000) { watches.values.toList().forEach(::refresh) }
    private val waiting = Timer(2_000) { poll() }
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
        render(watch)
        if (watch.sessions.size == 1) refresh(watch)
        if (!checks.isRunning) checks.start()
        Disposer.register(lifetime) {
            onEdt {
                watch.sessions.remove(button)
                retireIfUnused(watch)
                if (watches.values.none { it.sessions.isNotEmpty() }) checks.stop()
            }
        }
        return button
    }

    fun isInstalling(executable: Path): Boolean =
        installing && pending?.offer?.let { executable.uses(it.prefix) } == true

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
        if (pending != null || project.isDisposed) return
        val sessions = watches.values.filter { it.uses(offer) }.flatMap { it.sessions.values }
            .filter { it.running() }
            .associateWith { it.exitState() }
        val description = buildString {
            appendLine("Update System Codex from ${offer.installed} to ${offer.version} through npm?")
            appendLine("Installation starts after all processes using this npm installation exit.")
            if (sessions.isNotEmpty()) {
                appendLine()
                appendLine("Sessions in this IDEA:")
                for ((session, state) in sessions) {
                    val status = when {
                        state == null -> "draft present or impossible to verify; exit manually"
                        state.idle -> "ready to exit"
                        else -> "request in progress"
                    }
                    appendLine("• ${session.name} — $status")
                }
            }
        }
        val candidates = sessions.filterValues { it != null }
        val canClose = candidates.isNotEmpty()
        val answer = if (canClose) {
            Messages.showYesNoCancelDialog(
                project, description, "Update System Codex", "Wait and update", "Exit IDEA sessions", "Cancel",
                Messages.getWarningIcon(),
            )
        } else {
            Messages.showOkCancelDialog(
                project, description, "Update System Codex", "Wait and update", "Cancel", Messages.getWarningIcon(),
            )
        }
        val close = canClose && answer == Messages.NO
        if (answer != Messages.YES && !close) return
        val active = if (close) candidates.filterValues { it?.turn != null }.keys else emptySet()
        val interrupt = active.isNotEmpty() && Messages.showYesNoDialog(
            project, active.joinToString("\n", "Stop the active requests in these sessions?\n\n") { it.name },
            "Stop Codex Requests", "Stop requests", "Wait for replies", Messages.getWarningIcon(),
        ) == Messages.YES
        if (pending != null || watch.offer != offer || project.isDisposed) return
        val exits = if (close) candidates.mapValues { (session, state) ->
            ExitRequest(checkNotNull(state), interrupt && session in active)
        }.toMutableMap() else mutableMapOf()
        val update = Pending(watch, offer, exits)
        pending = update
        updateGeneration++
        val notice = notification(
            "Waiting to update Codex to ${offer.version}. Exit other sessions using this npm installation.",
            NotificationType.INFORMATION,
        ).addAction(NotificationAction.createSimple("Show Codex processes") {
            val processes = update.holders.joinToString().ifEmpty { "None found yet" }
            Messages.showInfoMessage("Codex processes using this npm installation (PID): $processes", "System Codex Update")
        }).addAction(NotificationAction.createSimple("Cancel Codex update") { onEdt { cancel(update) } })
        update.notice = notice
        notice.notify(null)
        watches.values.forEach(::render)
        waiting.start()
        poll()
    }

    private fun poll() {
        val update = pending ?: return
        if (disposed || installing || update.checking) return
        val registered = watches.values.flatMap { it.sessions.values }.toSet()
        update.exits.entries.removeIf { (session, request) ->
            if (session !in registered || !session.running()) return@removeIf true
            val state = session.exitState()
            if (state == null || !request.state.sameDraft(state)) return@removeIf true
            if (state.idle) {
                if (session.exit()) return@removeIf true
            } else if (state.turn != null && state.turn != request.state.turn) {
                return@removeIf true
            } else if (request.interrupt && !request.interruptSent && state.turn != null) {
                session.interrupt(state.turn, state.promptRevision)
                request.interruptSent = true
            }
            false
        }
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
                        val localSessionRunning = watches.values.any { watch ->
                            watch.uses(offer) && watch.sessions.values.any { it.running() }
                        }
                        if (pids.isEmpty() && !localSessionRunning) install(update, offer)
                    },
                    onFailure = { fail(update, IOException("Could not check for Codex sessions using this installation.", it)) },
                )
            }
        }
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
        finish(update)
    }

    private fun finish(update: Pending) {
        pending = null
        waiting.stop()
        update.notice?.expire()
        retireIfUnused(update.origin)
        watches.values.toList().forEach {
            render(it)
            refresh(it)
        }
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

    private fun onEdt(action: () -> Unit) {
        val guarded = Runnable { if (!disposed) action() }
        if (SwingUtilities.isEventDispatchThread()) guarded.run() else SwingUtilities.invokeLater(guarded)
    }

    override fun dispose() {
        disposed = true
        checks.stop()
        waiting.stop()
        pending?.notice?.expire()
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
        val exits: MutableMap<CodexUpdateSession, ExitRequest>,
    ) {
        var checking = false
        var holders: List<Long> = emptyList()
        var accessRetries = 0
        var notice: Notification? = null
    }

    private class ExitRequest(val state: CodexUpdateExitState, val interrupt: Boolean) {
        var interruptSent = false
    }
}

private fun Path.uses(prefix: Path): Boolean = this == prefix.resolve("codex.cmd") || this in npmCodexImages(prefix)


package com.openai.codex.jetbrains.terminal

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.CheckedDisposable
import com.intellij.openapi.util.Disposer
import com.intellij.terminal.JBTerminalWidget
import com.intellij.terminal.ui.TerminalWidget
import com.intellij.ui.content.Content
import com.intellij.ui.content.ContentManagerEvent
import com.intellij.ui.content.ContentManagerListener
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.system.CpuArch
import com.intellij.util.system.OS
import com.openai.codex.jetbrains.bridge.BridgeSessionBundle
import com.openai.codex.jetbrains.bridge.BundledDraftTransfer
import com.openai.codex.jetbrains.bridge.BundledCodexLaunch
import com.openai.codex.jetbrains.bridge.BundledCodexUpdates
import com.openai.codex.jetbrains.bridge.CodexModeController
import com.openai.codex.jetbrains.settings.AiCodeSettings
import com.openai.codex.jetbrains.settings.AppServerSource
import com.openai.codex.jetbrains.update.LocalUpdateReservation
import org.jetbrains.plugins.terminal.ShellTerminalWidget
import org.jetbrains.plugins.terminal.TerminalToolWindowManager
import java.awt.Component
import java.awt.KeyboardFocusManager
import java.beans.PropertyChangeListener
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JButton
import javax.swing.SwingUtilities
import javax.swing.Timer

private const val MANAGED_READS_UNSUPPORTED = "This Windows AI Code package does not support profiles requiring managed HTTPS or GitLab access."

/** Loaded only through the optional Terminal plugin descriptor. */
internal class JetBrainsCodexReviewTerminalLauncher(private val project: Project) : CodexReviewTerminalLauncher, Disposable {
    private val disposed = AtomicBoolean(false)
    private val editorSelections = EditorSelectionMonitor(project).also { Disposer.register(this, it) }
    private val controller = CodexTerminalController(
        JetBrainsTerminalSessionFactory(project, this, editorSelections), editorSelections::routeTo,
    )

    override fun open(projectRoot: Path, profile: CodexAccountProfile, showAccountEmail: Boolean, systemExecutable: Path?) {
        checkPluginUpdateReservation()
        val settings = service<AiCodeSettings>()
        val selection = settings.appServerSelection(profile)
        if (selection.requiresBundled && BundledCodexLaunch.composer() == null) {
            val message = if (BundledCodexLaunch.systemOnly) MANAGED_READS_UNSUPPORTED
                else "This account requires Bundled Codex for managed HTTPS and GitLab. Install AI Code with its bundled runtime."
            officialNotification(message, NotificationType.WARNING)
                .notify(project)
            return
        }
        if (selection.source == AppServerSource.SYSTEM) {
            val executable = checkNotNull(systemExecutable) { "Codex CLI is unavailable." }
            if (OS.CURRENT == OS.Windows && CpuArch.isIntel64() &&
                service<SystemCodexUpdateControls>().isInstalling(executable)
            ) {
                officialNotification("System Codex is updating. Open a tab when the installation finishes.",
                    NotificationType.INFORMATION).notify(project)
                return
            }
            val factory = JetBrainsTerminalSessionFactory(
                project, this, editorSelections, executable, ::activeModes, controller::activeTabRevision,
            )
            controller.open(projectRoot, profile, factory, showAccountEmail)
            return
        }
        if (!BundledCodexUpdates.enabled) {
            controller.open(projectRoot, profile, showAccountEmail = showAccountEmail)
            return
        }

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Checking for a Codex Update", true) {
            override fun run(indicator: ProgressIndicator) {
                BundledCodexUpdates.refresh(indicator::checkCanceled)
            }

            override fun onSuccess() {
                if (project.isDisposed || disposed.get()) return
                runCatching {
                    checkPluginUpdateReservation()
                    controller.open(projectRoot, profile, showAccountEmail = showAccountEmail)
                }.onFailure { error ->
                    Logger.getInstance(JetBrainsCodexReviewTerminalLauncher::class.java)
                        .warn("Could not start the managed Codex terminal", error)
                    NotificationGroupManager.getInstance().getNotificationGroup(AI_CODE_NAME)
                        .createNotification("AI Code could not start its managed terminal session.", NotificationType.WARNING)
                        .notify(project)
                }
            }
        })
    }

    private fun officialNotification(message: String, type: NotificationType) =
        NotificationGroupManager.getInstance().getNotificationGroup(AI_CODE_NAME).createNotification(message, type)

    private fun checkPluginUpdateReservation() {
        if (OS.CURRENT == OS.Windows) {
            val updating = try {
                LocalUpdateReservation.isHeld(PathManager.getPluginsDir())
            } catch (_: IOException) {
                // A directory inaccessible to the updater cannot be used to acquire its reservation.
                false
            }
            check(!updating) { "AI Code is updating." }
        }
    }

    override fun hasLiveSession(projectRoot: Path): Boolean = controller.hasLiveSession(projectRoot)
    override fun hasOpenTabs(): Boolean = controller.hasOpenTabs()
    override fun activeWorkingDirectory(): Path? = controller.activeWorkingDirectory()

    override fun stage(projectRoot: Path, text: String, selection: EditorSelection?): Boolean =
        controller.stage(projectRoot, text, selection)

    override fun activeModes(): CodexModeController? = controller.activeModes()

    override fun dispose() {
        disposed.set(true)
    }
}

private class JetBrainsTerminalSessionFactory(
    private val project: Project,
    private val parentDisposable: Disposable,
    private val editorSelections: EditorSelectionMonitor,
    private val systemExecutable: Path? = null,
    private val activeModes: () -> CodexModeController? = { null },
    private val activeTabRevision: () -> Long = { 0 },
) : CodexTerminalSessionFactory {
    override fun create(
        workingDirectory: Path,
        tabName: String,
        modes: CodexModeController,
        profile: CodexAccountProfile,
        onSelected: () -> Unit,
        onClosed: () -> Unit,
    ): CodexTerminalSession {
        return RestartableCodexTerminal(project, modes, onSelected, onClosed) { recovery, restarted, restart, closed ->
            createGeneration(workingDirectory, tabName, modes, profile, onSelected, closed, recovery, restarted) {
                if (BundledCodexLaunch.systemOnly && service<AiCodeSettings>().appServerSelection(profile).requiresBundled) {
                    NotificationGroupManager.getInstance().getNotificationGroup(AI_CODE_NAME)
                        .createNotification(MANAGED_READS_UNSUPPORTED, NotificationType.WARNING).notify(project)
                } else {
                    restart()
                }
            }
        }.apply { start() }
    }

    private fun createGeneration(
        workingDirectory: Path,
        tabName: String,
        modes: CodexModeController,
        profile: CodexAccountProfile,
        onSelected: () -> Unit,
        onClosed: () -> Unit,
        recovery: CodexRestart?,
        restarted: (Boolean) -> Unit,
        restart: () -> Unit,
    ): JetBrainsTerminalSession {
        val manager = TerminalToolWindowManager.getInstance(project)
        val lifetime = Disposer.newCheckedDisposable(parentDisposable, "$tabName session")
        var widget: TerminalWidget? = null
        try {
            val settings = service<AiCodeSettings>()
            val selection = settings.appServerSelection(profile)
            val system = systemExecutable != null
            check(system == (selection.source == AppServerSource.SYSTEM)) { "The App Server setting changed." }
            val bridge = BridgeSessionBundle.create(
                project,
                workingDirectory,
                tabName,
                modes,
                profile.codexHome().toAbsolutePath().normalize(),
                profile,
                useSystemAppServer = system,
                requireBundledComposer = selection.requiresBundled,
                systemCodexExecutable = systemExecutable,
                onStartup = { ready -> SwingUtilities.invokeLater { if (!lifetime.isDisposed) restarted(ready) } },
                resumeThreadId = recovery?.threadId,
                restoreBundledDraftId = recovery?.bundledDraft?.id,
            )
            Disposer.register(lifetime, bridge)
            val terminal = manager.createShellWidget(workingDirectory.toString(), tabName, true, false)
            widget = terminal
            Disposer.register(terminal) {
                if (!lifetime.isDisposed) Disposer.dispose(lifetime)
            }
            // Per-widget message filters are available on the classic terminal.
            JBTerminalWidget.asJediTermWidget(terminal)?.addMessageFilter(CodexTerminalFileFilter(project, workingDirectory))
            val selectionFile = bridge.editorSelectionFile()
            val screen = CodexTerminalScreen.find(terminal)
            screen?.let { keepCodexScrollbackPosition(it, lifetime) }
            installTerminalModeShortcut(terminal, modes, lifetime)
            val systemKeys = if (system) SystemCodexTerminalKeys(terminal, modes, lifetime, screen) else null
            val restartButton = JButton("Restart Codex").apply {
                isEnabled = false
                addActionListener { restart() }
            }
            val nativeSelectionComposer = if (OS.CURRENT == OS.Windows && systemKeys != null && screen != null) {
                NativeSelectionComposer(
                    terminal, screen, modes, systemKeys, bridge.enableNativeSelectionReferences(),
                    { activeModes() === modes }, activeTabRevision, lifetime,
                )
            } else null
            val relay = bridge.ideaPromptRelay()
            val updateButton = systemExecutable?.takeIf { OS.CURRENT == OS.Windows && CpuArch.isIntel64() }?.let { executable ->
                fun updateSnapshot(): CodexUpdateSnapshot? {
                    if (relay == null || relay.ideaPromptDisconnected || systemKeys == null) return null
                    val snapshot = modes.snapshot()
                    val thread = snapshot.threadId ?: return null
                    return CodexUpdateSnapshot(
                        CodexUpdateExitState(
                            thread, snapshot.promptRevision, systemKeys.inputRevision, snapshot.turnRevision,
                            snapshot.canSubmit, relay.activeInterruptTarget(),
                        ),
                        screen?.referenceInput(requireShowing = false)?.empty,
                    )
                }
                val session = CodexUpdateSession(
                    "${project.name} / $tabName",
                    { !bridge.launchFinished() },
                    ::updateSnapshot,
                    { turn, revision -> relay?.interruptIdeaPrompt(turn, revision) },
                    exit = { expected ->
                        val connector = terminal.ttyConnector
                        if (updateSnapshot() == CodexUpdateSnapshot(expected, true) &&
                            expected.idle && connector?.isConnected == true
                        ) {
                            // Codex owns this quit shortcut and checks its composer before exiting.
                            runCatching { connector.write("\u0004\u0004") }.onSuccess {
                                val close = Timer(250, null)
                                close.addActionListener {
                                    if (systemKeys?.inputRevision != expected.inputRevision) {
                                        close.stop()
                                    } else if (bridge.launchFinished()) {
                                        close.stop()
                                        manager.getContainer(terminal)?.content?.let(manager::closeConfirmedCodexTab)
                                    }
                                }
                                Disposer.register(lifetime) { close.stop() }
                                close.start()
                            }.isSuccess
                        } else false
                    },
                )
                service<SystemCodexUpdateControls>().button(project, executable, lifetime, session)
            }
            manager.getContainer(terminal)?.wrapperPanel?.let { wrapper ->
                val selectionControls = if (relay != null && systemKeys != null) {
                    installSystemCodexSelection(
                        workingDirectory, modes, relay, lifetime, editorSelections, terminal, systemKeys,
                        nativeSelectionComposer, bridge::setTerminalSelection,
                    )
                } else null
                if (relay != null && screen != null && systemKeys != null) {
                    installSystemCodexNextPrompt(terminal, screen, modes, relay, lifetime, systemKeys)
                }
                installTerminalModeControls(
                    terminal, wrapper, modes, lifetime, profile,
                    attachmentControls = selectionControls,
                    subagentControls = createSubagentPanel(bridge.subagentActivity(), lifetime),
                    restartButton = restartButton,
                    updateButton = updateButton,
                    nextPromptControls = screen?.let { current ->
                        bridge.fallbackPromptOffers()?.let { createTerminalFallbackPrompt(terminal, current, modes, it, lifetime) }
                    },
                )
                installCommandResponsePanel(bridge.commandResponse(), lifetime, wrapper, terminal::requestFocus)
            }
            return JetBrainsTerminalSession(
                manager, terminal, lifetime, selectionFile, screen, systemKeys, nativeSelectionComposer,
                bridge, restartButton, modes, onSelected, onClosed,
            ).apply {
                start(bridge.launchCommand())
            }
        } catch (error: Throwable) {
            if (!lifetime.isDisposed) Disposer.dispose(lifetime)
            widget?.let { manager.getContainer(it)?.content }?.let(manager::closeTab)
            throw error
        }
    }
}

/** Keeps the logical tab and account while replacing its terminal process. */
private data class CodexRestart(
    val threadId: String,
    val bundledDraft: BundledDraftTransfer?,
)

private class RestartableCodexTerminal(
    private val project: Project,
    private val modes: CodexModeController,
    private val select: () -> Unit,
    private val onClosed: () -> Unit,
    private val launch: (CodexRestart?, (Boolean) -> Unit, () -> Unit, () -> Unit) -> JetBrainsTerminalSession,
) : CodexTerminalSession {
    @Volatile
    private lateinit var current: JetBrainsTerminalSession
    private var targetThread: String? = null
    private var attempt = 0
    private var activeGeneration = 0
    private var bundledDraft: BundledDraftTransfer? = null

    fun start() { current = open(null) }

    private fun open(recovery: CodexRestart?): JetBrainsTerminalSession {
        val generation = ++attempt
        return launch(recovery, { ready ->
            if (generation == activeGeneration && !project.isDisposed) {
                val restored = modes.snapshot().threadId
                if (ready && restored != null) {
                    targetThread = restored
                    val draft = recovery?.bundledDraft
                    if (draft == null) {
                        current.restartState(failed = false, enabled = true)
                    } else {
                        current.awaitBundledDraftRestore().whenComplete { applied, _ ->
                            SwingUtilities.invokeLater {
                                if (generation == activeGeneration && current.isOpen) {
                                    val readyWithDraft = applied == true || current.bundledDraftRestored()
                                    if (readyWithDraft) releaseBundledDraft()
                                    current.restartState(failed = !readyWithDraft, enabled = true)
                                }
                            }
                        }
                    }
                } else {
                    current.restartState(failed = recovery != null, enabled = targetThread != null)
                }
            }
        }, ::restart, {
            if (generation == activeGeneration) {
                releaseBundledDraft()
                onClosed()
            }
        }).also { activeGeneration = generation }
    }

    private fun restart() {
        val old = current
        if (!old.isOpen) return
        if (bundledDraft != null && old.bundledDraftRestored()) releaseBundledDraft()
        val snapshot = modes.snapshot()
        val thread = bundledDraft?.threadId ?: snapshot.threadId ?: old.lastThreadId() ?: targetThread ?: return
        val interrupted = bundledDraft == null && snapshot.threadId != null && !snapshot.canSubmit && !old.appServerReconnecting()
        if (interrupted && Messages.showYesNoDialog(
                project, "Stop the current request and restart Codex? Check the dialog before sending the request again.",
                "Restart Codex", "Stop and Restart", "Cancel", Messages.getWarningIcon(),
            ) != Messages.YES
        ) return
        targetThread = thread
        old.restartState(failed = false, enabled = false)
        if (old.restartAppServer(thread)) return
        if (old.canTransferBundledDraft && bundledDraft == null) {
            captureBundledDraft(old, thread)
        } else {
            replace(old, thread)
        }
    }

    private fun captureBundledDraft(old: JetBrainsTerminalSession, thread: String) {
        val transfer = runCatching { old.captureBundledDraft(thread) }.getOrElse { failure ->
            Logger.getInstance(RestartableCodexTerminal::class.java).warn("Could not request the Bundled Codex draft", failure)
            old.draftCaptureFailed()
            return
        }
        bundledDraft = transfer
        transfer.awaitCapture().whenComplete { saved, _ ->
            SwingUtilities.invokeLater {
                if (current !== old || !old.isOpen || bundledDraft !== transfer) return@invokeLater
                if (saved == true) {
                    replace(old, thread)
                } else {
                    old.cancelBundledDraftCapture()
                    releaseBundledDraft()
                    old.draftCaptureFailed()
                }
            }
        }
    }

    private fun releaseBundledDraft() {
        bundledDraft?.close()
        bundledDraft = null
    }

    private fun replace(old: JetBrainsTerminalSession, thread: String) {
        old.prepareReplacement()
        val recovery = CodexRestart(thread, bundledDraft)
        val source = old.content()
        val manager = source?.manager
        val index = if (source != null) manager?.getIndexOfContent(source) ?: -1 else -1
        val replacement = runCatching { open(recovery) }.getOrElse { failure ->
            Logger.getInstance(RestartableCodexTerminal::class.java).warn("Could not restart Codex", failure)
            old.restartState(failed = true, enabled = true)
            return
        }
        current = replacement
        old.closeReplaced()
        replacement.content()?.let { content ->
            if (manager != null && index >= 0 && content.manager === manager) manager.addContent(content, index)
        }
        select()
        replacement.focus()
    }

    override val isOpen: Boolean get() = current.isOpen
    override val editorSelectionFile: Path? get() = current.editorSelectionFile
    override fun focus() = current.focus()
    override fun commandState(): TerminalCommandState = current.commandState()
    override fun stageText(text: String, selection: EditorSelection?): Boolean = current.stageText(text, selection)
}

private class JetBrainsTerminalSession(
    private val manager: TerminalToolWindowManager,
    private val widget: TerminalWidget,
    private val lifetime: CheckedDisposable,
    override val editorSelectionFile: Path?,
    private val systemScreen: CodexTerminalScreen?,
    private val systemKeys: SystemCodexTerminalKeys?,
    private val nativeSelectionComposer: NativeSelectionComposer?,
    private val bridge: BridgeSessionBundle,
    private val restartButton: JButton,
    modes: CodexModeController,
    onSelected: () -> Unit,
    private val onClosed: () -> Unit,
) : CodexTerminalSession {
    private val terminated = AtomicBoolean(false)
    private var replaced = false
    private val lastThread = AtomicReference<String?>()
    private val commandState = TerminalCommandStateCache()
    private val commandStatePoll = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay(
        {
            if (terminated.get()) {
                commandState.markUnknown()
            } else {
                commandState.refresh {
                    val shellWidget = ShellTerminalWidget.asShellJediTermWidget(widget)
                        ?: return@refresh TerminalCommandState.UNKNOWN
                    if (shellWidget.hasRunningCommands()) TerminalCommandState.RUNNING else TerminalCommandState.IDLE
                }
            }
        },
        0,
        COMMAND_STATE_POLL_MILLIS,
        TimeUnit.MILLISECONDS,
    )

    init {
        val rememberThread = modes.onChange { modes.snapshot().threadId?.let(lastThread::set) }
        val contentManager = manager.toolWindow.contentManager
        val listener = object : ContentManagerListener {
            override fun selectionChanged(event: ContentManagerEvent) {
                if (event.operation == ContentManagerEvent.ContentOperation.add &&
                    event.content === manager.getContainer(widget)?.content
                ) {
                    onSelected()
                }
            }
        }
        val focusManager = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        val focusListener = PropertyChangeListener { event ->
            val focused = event.newValue as? Component
            if (focused != null && SwingUtilities.isDescendingFrom(focused, widget.component)) onSelected()
        }
        contentManager.addRecursiveContentManagerListener(listener)
        focusManager.addPropertyChangeListener("permanentFocusOwner", focusListener)
        Disposer.register(lifetime) {
            focusManager.removePropertyChangeListener("permanentFocusOwner", focusListener)
            contentManager.removeRecursiveContentManagerListener(listener)
            commandStatePoll.cancel(true)
            rememberThread()
            if (!replaced) onClosed()
        }
        widget.addTerminationCallback(
            {
                terminated.set(true)
                commandState.markUnknown()
                commandStatePoll.cancel(false)
                SwingUtilities.invokeLater {
                    if (!lifetime.isDisposed) Disposer.dispose(lifetime)
                }
            },
            lifetime,
        )
    }

    override val isOpen: Boolean
        get() = !lifetime.isDisposed && !terminated.get()

    fun lastThreadId(): String? = lastThread.get()

    fun content(): Content? = manager.getContainer(widget)?.content

    val canTransferBundledDraft: Boolean get() = bridge.canTransferBundledDraft

    fun captureBundledDraft(thread: String) = bridge.captureBundledDraft(thread)

    fun awaitBundledDraftRestore() = bridge.awaitBundledDraftRestore()

    fun bundledDraftRestored() = bridge.bundledDraftRestored()

    fun cancelBundledDraftCapture() = bridge.cancelBundledDraftCapture()

    fun draftCaptureFailed() = restartState(
        failed = true, enabled = true,
        failureMessage = "Could not save the native draft. Review it in this tab before retrying.",
    )

    fun restartState(failed: Boolean, enabled: Boolean, failureMessage: String? = null) {
        restartButton.isEnabled = enabled
        restartButton.text = if (failed) "Retry Codex restart" else "Restart Codex"
        restartButton.toolTipText = when {
            failureMessage != null -> failureMessage
            bridge.canRestartAppServer && failed -> "App Server has not reconnected. Retry while the Codex terminal is open."
            bridge.canRestartAppServer -> "Restart Codex App Server in this tab"
            failed -> "Could not restore the Codex dialog. Use Retry Codex restart to try again."
            else -> null
        }
        if (failed && !bridge.canRestartAppServer && !canTransferBundledDraft) {
            widget.writePlainMessage("\r\nCould not restore the Codex dialog. Use Retry Codex restart to try again.\r\n")
        }
    }

    fun appServerReconnecting(): Boolean = bridge.ideaPromptRelay()?.ideaPromptReconnecting == true

    fun restartAppServer(thread: String): Boolean {
        if (!bridge.canRestartAppServer) return false
        val restart = bridge.restartAppServer(thread)
        val waitingForReconnect = appServerReconnecting()
        restart.whenComplete { ready, _ ->
            if (ready != true) SwingUtilities.invokeLater {
                if (isOpen && (!waitingForReconnect || appServerReconnecting())) restartState(failed = true, enabled = true)
            }
        }
        widget.requestFocus()
        return true
    }

    fun prepareReplacement() {
        // Release this relay's reservation before the replacement attempts to open the saved dialog.
        bridge.dispose()
    }

    fun closeReplaced() {
        replaced = true
        if (!lifetime.isDisposed) Disposer.dispose(lifetime)
        // The replacement is already open, so the old tab can close without confirmation.
        content()?.let(manager::closeConfirmedCodexTab)
        runCatching { widget.ttyConnector?.close() }
    }

    override fun focus() = reveal(widget::requestFocus)

    private fun reveal(focusInput: () -> Unit) {
        manager.toolWindow.show {
            if (!isOpen) return@show
            manager.getContainer(widget)?.content?.let { content ->
                content.manager?.setSelectedContent(content, false)
            }
            focusInput()
        }
    }

    /** Action update/perform paths only read this cache; the Terminal probe runs outside their read actions. */
    override fun commandState(): TerminalCommandState = commandState.current()

    fun start(command: String) {
        widget.sendCommandToExecute(command)
        commandState.markRunning()
    }

    override fun stageText(text: String, selection: EditorSelection?): Boolean {
        if (selection != null && nativeSelectionComposer != null) {
            val staged = nativeSelectionComposer.stageExplicit(selection)
            if (staged) focus()
            return staged
        }
        if (systemKeys != null) {
            val input = systemScreen?.referenceInput(requireShowing = false) ?: return false
            if (text.any(Char::isISOControl)) return false
            val staged = pasteIntoTerminal(widget, if (input.empty) text else " $text")
            if (staged) {
                systemKeys.protectStagedDraftFromTab()
                focus()
            }
            return staged
        }
        focus()
        val connector = widget.ttyConnector?.takeIf { it.isConnected } ?: return false
        return runCatching {
            connector.write(text)
            true
        }.getOrDefault(false)
    }

    private companion object {
        const val COMMAND_STATE_POLL_MILLIS = 250L
    }
}

private fun TerminalToolWindowManager.closeConfirmedCodexTab(content: Content) {
    content.putUserData(Content.TEMPORARY_REMOVED_KEY, true)
    try {
        closeTab(content)
    } finally {
        content.putUserData(Content.TEMPORARY_REMOVED_KEY, null)
    }
}

/**
 * Separates action-system reads from Terminal's background/no-read-action probe.
 * A failed probe is deliberately UNKNOWN so editor context is never staged into an idle shell.
 */
internal class TerminalCommandStateCache(initial: TerminalCommandState = TerminalCommandState.UNKNOWN) {
    private val value = AtomicReference(initial)

    fun current(): TerminalCommandState = value.get()

    fun refresh(probe: () -> TerminalCommandState) {
        value.set(runCatching(probe).getOrDefault(TerminalCommandState.UNKNOWN))
    }

    fun markRunning() {
        value.set(TerminalCommandState.RUNNING)
    }

    fun markUnknown() {
        value.set(TerminalCommandState.UNKNOWN)
    }
}

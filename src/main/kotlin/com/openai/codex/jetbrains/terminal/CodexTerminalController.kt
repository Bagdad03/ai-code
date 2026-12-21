// Modified for AI Code from Codex CLI Companion by lawlielt.

package com.openai.codex.jetbrains.terminal

import com.openai.codex.jetbrains.bridge.CodexModeController
import com.openai.codex.jetbrains.bridge.ManagedCodexThreads
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong

internal const val AI_CODE_NAME = "AI Code"

internal enum class CodexAccountProfile(val displayName: String) {
    PRIMARY("Primary account"),
    SECONDARY("Second account"),
}

internal interface CodexReviewTerminalLauncher {
    fun open(projectRoot: Path, profile: CodexAccountProfile, showAccountEmail: Boolean = false, systemExecutable: Path? = null)

    fun hasLiveSession(projectRoot: Path): Boolean
    fun hasOpenTabs(): Boolean
    fun activeWorkingDirectory(): Path?

    fun stage(projectRoot: Path, text: String, selection: EditorSelection? = null): Boolean

    fun activeModes(): CodexModeController?
}

internal fun interface CodexTerminalSessionFactory {
    fun create(
        workingDirectory: Path,
        tabName: String,
        modes: CodexModeController,
        profile: CodexAccountProfile,
        onSelected: () -> Unit,
        onClosed: () -> Unit,
    ): CodexTerminalSession
}

internal interface CodexTerminalSession {
    val isOpen: Boolean
    val editorSelectionFile: Path? get() = null

    fun focus()

    fun commandState(): TerminalCommandState

    /** Stages literal text in this tab's input and reveals it. */
    fun stageText(text: String, selection: EditorSelection?): Boolean
}

internal enum class TerminalCommandState {
    RUNNING,
    IDLE,
    UNKNOWN,
}

internal data class EditorSelectionTarget(val file: Path, val workingDirectory: Path)

/** Tracks managed terminal tabs in order of selection, independently of editor focus. */
internal class CodexTerminalController(
    private val sessionFactory: CodexTerminalSessionFactory,
    private val onEditorSelectionTargetChanged: (EditorSelectionTarget?) -> Unit = {},
) {
    private val tabs = linkedMapOf<Long, SessionRecord>()
    private val threads = ManagedCodexThreads()
    private val nextTab = AtomicLong()
    private var selectionRevision = 0L
    private var editorSelectionTarget: EditorSelectionTarget? = null

    fun open(
        projectRoot: Path,
        profile: CodexAccountProfile = CodexAccountProfile.PRIMARY,
        factory: CodexTerminalSessionFactory = sessionFactory,
        showAccountEmail: Boolean = false,
    ) {
        val root = projectRoot.toAbsolutePath().normalize()
        val id = nextTab.incrementAndGet()
        val modes = CodexModeController(threads, showAccountEmail)
        val tabName = "$AI_CODE_NAME $id (${profile.displayName})"
        val session = factory.create(root, tabName, modes, profile, { select(id) }, { remove(id) })
        synchronized(this) {
            if (session.isOpen) {
                tabs[id] = SessionRecord(root, session, modes)
                selectionRevision++
                refreshEditorSelectionTarget()
            }
        }
        if (session.isOpen) session.focus()
    }

    fun hasLiveSession(projectRoot: Path): Boolean = liveSession(projectRoot) != null
    fun hasOpenTabs(): Boolean = activeTab() != null
    fun activeWorkingDirectory(): Path? = activeTab()?.projectRoot

    /**
     * Stages literal composer text in the selected running Codex session.
     * This path never creates a terminal and rejects line breaks defensively.
     */
    fun stage(projectRoot: Path, text: String, selection: EditorSelection? = null): Boolean {
        if (text.isEmpty() || text.any { it == '\n' || it == '\r' }) return false
        return liveSession(projectRoot)?.stageText(text, selection) == true
    }

    private fun liveSession(projectRoot: Path): CodexTerminalSession? {
        val normalizedRoot = projectRoot.toAbsolutePath().normalize()
        return activeTab()
            ?.takeIf { it.projectRoot == normalizedRoot && it.modes.snapshot().threadId != null }
            ?.session
            ?.takeIf { it.isOpen && it.commandState() == TerminalCommandState.RUNNING }
    }

    fun activeModes(): CodexModeController? = activeTab()?.modes

    @Synchronized
    fun activeTabRevision(): Long = selectionRevision

    @Synchronized
    private fun activeTab(): SessionRecord? = tabs.values.lastOrNull { it.session.isOpen }

    @Synchronized
    private fun select(id: Long) {
        val changed = tabs.keys.lastOrNull() != id
        val tab = tabs.remove(id) ?: return
        tabs[id] = tab
        if (changed) selectionRevision++
        refreshEditorSelectionTarget()
    }

    @Synchronized
    private fun remove(id: Long) {
        if (tabs.keys.lastOrNull() == id) selectionRevision++
        tabs.remove(id)
        refreshEditorSelectionTarget()
    }

    private fun refreshEditorSelectionTarget() {
        val tab = activeTab()
        val target = tab?.session?.editorSelectionFile?.let { EditorSelectionTarget(it, tab.projectRoot) }
        if (target == editorSelectionTarget) return
        editorSelectionTarget = target
        onEditorSelectionTargetChanged(target)
    }

    private data class SessionRecord(
        val projectRoot: Path,
        val session: CodexTerminalSession,
        val modes: CodexModeController,
    )
}

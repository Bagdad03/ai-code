package com.openai.codex.jetbrains.bridge

import java.util.concurrent.CopyOnWriteArrayList

internal enum class CodexMode(val displayName: String) {
    MANUAL("Manual"),
    WORKSPACE("Auto edits"),
    PLAN("Plan"),
    AUTO("Auto"),
}

internal data class IdeaPromptActivity(
    val key: TurnKey,
    val waitingInTerminal: Boolean,
    val stopping: Boolean,
    val stopFailed: Boolean,
)

internal data class CodexModeSnapshot(
    val mode: CodexMode,
    val canChange: Boolean,
    val threadId: String?,
    val usage: CodexQuotaUsage,
    val planOnly: Boolean,
    val nextMode: CodexMode?,
    val canSubmit: Boolean = false,
    val promptRevision: Long = 0,
    val ideaPromptActivity: IdeaPromptActivity? = null,
    val accountEmail: String? = null,
)

internal enum class ThreadAttachment {
    ACCEPTED,
    BUSY,
    VERIFY_ORIGIN,
    IN_USE,
}

/** Remembers which project dialogs have the editable diff tool and which relay owns each dialog. */
internal class ManagedCodexThreads {
    private val editableThreads = mutableSetOf<String>()
    private val owners = mutableMapOf<String, Any>()

    @Synchronized
    fun reserve(threadId: String, owner: Any): ThreadAttachment {
        if (!claim(threadId, owner)) return ThreadAttachment.IN_USE
        return if (threadId in editableThreads) ThreadAttachment.ACCEPTED else ThreadAttachment.VERIFY_ORIGIN
    }

    @Synchronized
    fun bind(threadId: String, owner: Any, editable: Boolean): Boolean {
        if (!claim(threadId, owner)) return false
        if (editable) editableThreads.add(threadId)
        return true
    }

    private fun claim(threadId: String, owner: Any): Boolean {
        val current = owners[threadId]
        if (current != null && current !== owner) return false
        owners[threadId] = owner
        return true
    }

    @Synchronized
    fun release(threadId: String?, owner: Any) {
        if (threadId != null && owners[threadId] === owner) owners.remove(threadId)
    }
}

/** State shared by one terminal tab, its relay, and the toolbar while the tab is selected. */
internal class CodexModeController(
    private val threads: ManagedCodexThreads = ManagedCodexThreads(),
    val showAccountEmail: Boolean = false,
) {
    private var session: Any? = null
    private var selection = CodexMode.MANUAL
    private var nextMode: CodexMode? = null
    private var planOnly = false
    private var threadId: String? = null
    private var threadChange: ThreadChange? = null
    private var reconnecting = false
    private var busy = false
    private var promptRevision = 0L
    private var ideaPromptActivity: IdeaPromptActivity? = null
    private var usage = CodexQuotaUsage()
    private var accountEmail: String? = null
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Synchronized
    fun snapshot(): CodexModeSnapshot = CodexModeSnapshot(
        selection, !busy && !planOnly, threadId, usage, planOnly, nextMode, threadId != null && !busy, promptRevision,
        ideaPromptActivity, accountEmail,
    )

    @Synchronized
    fun updateAccountEmail(owner: Any, email: String?) {
        if (!showAccountEmail || session !== owner || accountEmail == email) return
        accountEmail = email
        publishChange()
    }

    @Synchronized
    fun invalidatePromptInput(owner: Any) {
        if (session !== owner) return
        promptRevision++
        ideaPromptActivity = null
        publishChange()
    }

    @Synchronized
    fun updateIdeaPromptActivity(owner: Any, revision: Long, activity: IdeaPromptActivity) {
        if (session !== owner || promptRevision != revision || ideaPromptActivity == activity) return
        ideaPromptActivity = activity
        publishChange()
    }

    fun onChange(listener: () -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    @Synchronized
    fun select(mode: CodexMode): Boolean {
        if (busy || planOnly) return false
        if (selection == mode) return true
        selection = mode
        publishChange()
        return true
    }

    @Synchronized
    fun cycle(): Boolean {
        if (threadId == null || planOnly || threadChange != null || reconnecting) return false
        val modes = CodexMode.entries
        val mode = nextMode ?: selection
        val next = modes[(mode.ordinal + 1) % modes.size]
        if (!busy) return select(next)
        nextMode = next.takeUnless { it == selection }
        publishChange()
        return true
    }

    @Synchronized
    fun updateUsage(owner: Any, update: (CodexQuotaUsage) -> CodexQuotaUsage) {
        if (session !== owner) return
        val updated = update(usage)
        if (updated == usage) return
        usage = updated
        publishChange()
    }

    @Synchronized
    fun connect(owner: Any) {
        session?.let(::releaseThreads)
        session = owner
        selection = CodexMode.MANUAL
        nextMode = null
        planOnly = false
        threadId = null
        busy = false
        reconnecting = false
        ideaPromptActivity = null
        usage = CodexQuotaUsage()
        publishChange()
    }

    @Synchronized
    fun pauseForReconnect(owner: Any, dialog: String): Boolean {
        if (session !== owner || threadId != dialog) return false
        if (threadChange?.resumedThread != dialog) threads.release(threadChange?.resumedThread, owner)
        threadChange = null
        reconnecting = true
        busy = true
        ideaPromptActivity = null
        publishChange()
        return true
    }

    @Synchronized
    fun beginThreadChange(owner: Any, resumedThread: String?): ThreadAttachment {
        val restoring = reconnecting && resumedThread == threadId && threadChange == null
        if (session !== owner || busy && !restoring) return ThreadAttachment.BUSY
        val reservation = resumedThread?.let { threads.reserve(it, owner) } ?: ThreadAttachment.ACCEPTED
        if (reservation == ThreadAttachment.IN_USE) return reservation
        threadChange = ThreadChange(resumedThread)
        busy = true
        publishChange()
        return reservation
    }

    @Synchronized
    fun finishThreadChange(owner: Any, newThread: String?, planOnly: Boolean = false): Boolean {
        val pending = threadChange ?: return false
        if (session !== owner) return false
        val attached = newThread != null && threads.bind(newThread, owner, editable = !planOnly)
        if (attached) {
            if (threadId != newThread) threads.release(threadId, owner)
            threadId = newThread
            this.planOnly = planOnly
            selection = when {
                planOnly -> CodexMode.PLAN
                reconnecting -> nextMode ?: selection
                else -> CodexMode.MANUAL
            }
            if (reconnecting) nextMode = null
            reconnecting = false
        } else if (pending.resumedThread != threadId) {
            threads.release(pending.resumedThread, owner)
        }
        threadChange = null
        busy = reconnecting
        publishChange()
        return attached
    }

    @Synchronized
    fun beginTurn(owner: Any, requestedThread: String): CodexMode? {
        if (session !== owner || busy || threadId != requestedThread) return null
        busy = true
        publishChange()
        return selection
    }

    @Synchronized
    fun selectPlanExecutionMode(owner: Any, requestedThread: String, mode: CodexMode): Boolean {
        if (session !== owner || threadId != requestedThread || !busy || planOnly ||
            selection != CodexMode.PLAN || mode == CodexMode.PLAN
        ) return false
        selection = mode
        if (nextMode == mode) nextMode = null
        publishChange()
        return true
    }

    @Synchronized
    fun finishTurn(owner: Any) {
        if (session !== owner || !busy) return
        nextMode?.let { selection = it }
        nextMode = null
        busy = false
        ideaPromptActivity = null
        publishChange()
    }

    @Synchronized
    fun clearThread(owner: Any) {
        if (session !== owner) return
        if (threadId != threadChange?.resumedThread) threads.release(threadId, owner)
        threadId = null
        reconnecting = false
        selection = CodexMode.MANUAL
        nextMode = null
        planOnly = false
        ideaPromptActivity = null
        busy = threadChange != null
        publishChange()
    }

    @Synchronized
    fun disconnect(owner: Any) {
        if (session !== owner) return
        releaseThreads(owner)
        usage = CodexQuotaUsage()
        clearThread(owner)
        session = null
    }

    private fun releaseThreads(owner: Any) {
        threads.release(threadId, owner)
        threads.release(threadChange?.resumedThread, owner)
        threadChange = null
    }

    private fun publishChange() {
        listeners.forEach { it() }
    }

    private data class ThreadChange(val resumedThread: String?)
}

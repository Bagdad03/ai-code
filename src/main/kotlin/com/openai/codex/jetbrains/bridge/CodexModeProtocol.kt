package com.openai.codex.jetbrains.bridge

import com.intellij.openapi.diagnostic.Logger
import com.openai.codex.jetbrains.terminal.codexAccountEmail
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID
import kotlin.math.roundToInt

internal const val IDEA_INTERRUPT_PREFIX = "ai-code-idea-interrupt:"
internal const val MODE_STEER_PREFIX = "ai-code-mode-steer:"

internal data class TurnKey(val threadId: String, val turnId: String)

internal data class LocalGitReadTurn(val lease: ReviewLease, val reviewTarget: GitReviewTarget?)

internal class ActiveReadTurn(
    val mode: CodexMode,
    val lease: ReviewLease,
    val commit: (() -> Boolean) -> Boolean,
)

internal class ReviewLease {
    @Volatile
    var isActive = true
        private set

    @Synchronized
    fun cancel() { isActive = false }

    @Synchronized
    fun commitIfActive(mutate: () -> Boolean): Boolean = isActive && mutate()
}

internal data class ClientModeMessage(
    val replacement: JsonObject? = null,
    val error: JsonObject? = null,
    val cancelledTurn: TurnKey? = null,
    val localResponse: JsonObject? = null,
    val planImplementation: PlanImplementation? = null,
    val resetIdeaPromptOffers: Boolean = false,
)

internal class PlanImplementation(val id: JsonPrimitive, val message: JsonObject, val params: JsonObject)

internal data class ServerModeMessage(
    val error: JsonObject? = null,
    val cancelledTurn: TurnKey? = null,
    val resolvedRequest: JsonPrimitive? = null,
    val stopRelay: Boolean = false,
    val upstreamRequest: JsonObject? = null,
    val upstreamDelayMillis: Long = 0,
    val resetIdeaPromptOffers: Boolean = false,
    val resumedThread: Boolean = false,
    val replacement: JsonObject? = null,
)

/** Pins the project mode before starting an executable turn. */
internal class CodexModeProtocol(
    private val controller: CodexModeController,
    workspaceRoot: Path? = null,
    private val composerEnabled: Boolean = false,
    private val privateReadInstructions: String? = null,
    private val gitStatusMcpEnabled: Boolean = false,
    private val gitLabMcpEnabled: Boolean = false,
    private val ideaPromptEnabled: Boolean = false,
    projectRoot: Path? = workspaceRoot,
    private val terminalSelection: (thread: String, text: String) -> String? = { _, _ -> null },
    private var resumeThreadId: String? = null,
) {
    private val owner = Any()
    private val workspace = workspaceRoot?.toAbsolutePath()?.normalize()
    private val project = projectRoot?.toAbsolutePath()?.normalize()
    private val projectRealPath = project?.let { runCatching { it.toRealPath() }.getOrNull() }
    private val workspaceRealPath = if (workspace == project) projectRealPath else workspace?.let {
        runCatching { it.toRealPath() }.getOrNull()
    }
    private val pending = mutableMapOf<JsonPrimitive, Request>()
    private val reviews = mutableMapOf<JsonPrimitive, ReviewLease>()
    private val finishedTurns = mutableSetOf<TurnKey>()
    private var initialized = false
    private var closed = false
    private var thread: ThreadBinding? = null
    private var activeTurn: TurnBinding? = null
    private var planImplementation: PlanImplementation? = null
    private var resumeVerification: ResumeVerification? = null

    init {
        controller.connect(owner)
    }

    @Synchronized
    fun clientMessage(payload: RelayPayload): ClientModeMessage {
        val method = JsonRpcMethodScanner.find(payload)
        if (ideaPromptEnabled && method.changesCodexAccount()) {
            controller.invalidatePromptInput(owner)
            return ClientModeMessage(resetIdeaPromptOffers = true)
        }
        if (method == "account/read") {
            if (!closed && controller.showAccountEmail) {
                JsonRpcMethodScanner.requestId(payload)?.let { pending.putIfAbsent(it, Request.Account) }
            }
            return PASS_CLIENT
        }
        if (method == "account/rateLimits/read") {
            if (!closed) JsonRpcMethodScanner.requestId(payload)?.let { pending.putIfAbsent(it, Request.RateLimits) }
            return PASS_CLIENT
        }
        if (method == "turn/steer" && !composerEnabled && !ideaPromptEnabled) return PASS_CLIENT
        if (method == "thread/list" && project == null) return PASS_CLIENT
        if (method !in MANAGED_REQUESTS && method?.startsWith("process/") != true && method?.startsWith("command/exec/") != true) return PASS_CLIENT
        val message = checkNotNull(payload.jsonObjectOrNull()) { "malformed Codex mode request" }
        val id = (message["id"] as? JsonPrimitive)?.takeUnless { it == JsonNull }
        if (id == null) return reject(null, "This Codex mode request requires a request id.")
        val params = message.objectAt("params") ?: return reject(id, "This Codex mode request requires object parameters.")
        if (closed || id in pending || id == planImplementation?.id || id == resumeVerification?.clientId) {
            return reject(id, "This Codex mode request cannot be processed.")
        }
        return when (method) {
            "initialize" -> {
                val capabilities = params.objectAt("capabilities") ?: JsonObject(emptyMap())
                pending[id] = Request.Initialize
                rewrite(message, JsonObject(params + ("capabilities" to JsonObject(capabilities + ("experimentalApi" to JsonPrimitive(true))))))
            }
            "thread/start", "thread/resume" -> attachThread(id, message, params, resume = method == "thread/resume")
            "thread/list" -> {
                val scoped = JsonObject((params - "cwd") + ("currentAccountOnly" to JsonPrimitive(true)))
                val listRequest = JsonObject(message + ("params" to scoped))
                pending[id] = Request.ThreadList(listRequest, setOfNotNull(scoped.stringAt("cursor")))
                ClientModeMessage(replacement = listRequest)
            }
            "turn/start" -> startTurn(id, message, params)
            "review/start" -> startNativeReview(id, message, params)
            "turn/steer" -> {
                val turn = activeTurn
                val mode = turn?.mode
                if (mode != null && turn.matches(params.stringAt("threadId"), params.stringAt("expectedTurnId"))) {
                    rewrite(message, JsonObject(params + ("additionalContext" to turnContext(withTerminalSelection(params), mode))))
                } else {
                    PASS_CLIENT
                }
            }
            "thread/compact/start" -> compactThread(id, params)
            "turn/interrupt" -> {
                val key = params.turnKey()
                val turn = activeTurn
                if (key != null && key in finishedTurns) {
                    if (turn?.previous == key) {
                        // Esc may still refer to the old turn until the TUI receives turn/started.
                        revokeReviews(turn)
                        if (turn.turnId == null) {
                            turn.cancelOnStart = true
                            return ClientModeMessage(localResponse = acknowledged(id))
                        }
                        return ClientModeMessage(replacement = interrupt(turn, id))
                    }
                    return ClientModeMessage(localResponse = acknowledged(id))
                }
                if (key != null && turn != null && turn.threadId == key.threadId && (turn.turnId == null || turn.turnId == key.turnId)) {
                    turn.turnId = key.turnId
                    turn.change = null // Explicit cancellation must not resume the turn.
                    if (turn.interrupted) {
                        return ClientModeMessage(cancelledTurn = finishTurn(turn), localResponse = acknowledged(id))
                    }
                    revokeReviews(turn)
                    publishIdeaPromptActivity(turn)
                    ClientModeMessage(cancelledTurn = key)
                } else {
                    PASS_CLIENT
                }
            }
            "thread/settings/update", "turn/settings/update" -> updateSettings(method, id, message, params)
            else -> reject(id, "This Codex command bypasses the mode controls. Use the IntelliJ mode selector and submit the request in the dialog.")
        }
    }

    @Synchronized
    fun serverMessage(payload: RelayPayload, method: String? = JsonRpcMethodScanner.find(payload)): ServerModeMessage {
        if (closed) return PASS_SERVER
        return when (method) {
            null -> {
                if (pending.isEmpty() && resumeVerification == null) return PASS_SERVER
                val id = JsonRpcMethodScanner.requestId(payload) ?: return PASS_SERVER
                val verification = resumeVerification
                if (verification?.probeId == id) {
                    resumeVerification = null
                    return verifyResumeOrigin(verification, payload.jsonObjectOrNull()?.objectAt("result")?.objectAt("thread"))
                }
                val request = pending.remove(id) ?: return PASS_SERVER
                val response = payload.jsonObjectOrNull()
                val result = response?.objectAt("result")
                val error = response?.objectAt("error")
                if (request is Request.ThreadList && response != null && result != null) {
                    return filterThreads(id, request, response, result)
                }
                // A previous App Server can still hold the writer lock while it shuts down.
                if (result == null && error != null && request is Request.Attach && request.resume != null &&
                    request.retries < MAX_RESUME_RETRIES && error["code"] == JsonPrimitive(-32600) &&
                    error.stringAt("message") == "thread ${request.threadId} already has an active writer"
                ) {
                    pending[id] = request.copy(retries = request.retries + 1)
                    return ServerModeMessage(upstreamRequest = request.resume, upstreamDelayMillis = RESUME_RETRY_DELAY_MILLIS)
                }
                onResponse(id, request, result)
            }
            "turn/started", "turn/completed" -> {
                val params = payload.jsonObjectOrNull()?.objectAt("params") ?: return PASS_SERVER
                val threadId = params.stringAt("threadId") ?: return PASS_SERVER
                val turn = params.objectAt("turn") ?: return PASS_SERVER
                val turnId = turn.stringAt("id") ?: return PASS_SERVER
                if (method == "turn/started") onTurnStarted(threadId, turnId)
                else {
                    val decision = onTurnCompleted(threadId, turnId, turn.stringAt("status"))
                    if (decision.upstreamRequest != null) {
                        // A successful handoff is one visible reply. Restore the interruption on failure.
                        activeTurn?.deferredCompletion = payload.jsonObjectOrNull()
                    }
                    decision
                }
            }
            "item/started", "item/completed" -> {
                val turn = activeTurn ?: return PASS_SERVER
                if (payload.size > 1024 * 1024) {
                    if (method == "item/started") turn.unknownOperation = true
                    return PASS_SERVER
                }
                val params = payload.jsonObjectOrNull()?.objectAt("params") ?: return PASS_SERVER
                if (!turn.matches(params.stringAt("threadId"), params.stringAt("turnId"))) return PASS_SERVER
                val item = params.objectAt("item") ?: return PASS_SERVER
                val id = item.stringAt("id") ?: return PASS_SERVER
                if (method == "item/completed") {
                    turn.operations.remove(id)
                } else if (item.stringAt("type") !in PASSIVE_ITEMS) {
                    turn.operations.add(id)
                    if (turn.interruptId != null) turn.pause = true
                }
                PASS_SERVER
            }
            "thread/name/updated", "thread/tokenUsage/updated" -> {
                val params = payload.jsonObjectOrNull()?.objectAt("params") ?: return PASS_SERVER
                val id = params.stringAt("threadId") ?: return PASS_SERVER
                if (method == "thread/name/updated") {
                    controller.updateDetails(owner, id) { it.copy(name = params.stringAt("threadName")) }
                } else {
                    val usage = params.objectAt("tokenUsage") ?: return PASS_SERVER
                    controller.updateDetails(owner, id) { it.copy(contextUsedPercent = usage.contextUsedPercent()) }
                }
                PASS_SERVER
            }
            "thread/settings/updated" -> {
                val params = payload.jsonObjectOrNull()?.objectAt("params")
                val current = thread
                if (params?.stringAt("threadId") == current?.id && current != null) {
                    params?.objectAt("threadSettings")?.let { settings ->
                        // Late start and completion messages can accept the same turn again.
                        // Supersede only the pending settings explicitly updated by the server.
                        val turn = activeTurn?.takeIf { it.threadId == current.id }
                        settings.stringAt("model")?.let {
                            current.model = it
                            turn?.model = it
                        }
                        (settings["effort"] ?: settings["reasoningEffort"])?.let {
                            current.effort = it
                            turn?.effort = it
                        }
                        if ("serviceTier" in settings) {
                            current.fast = settings.stringAt("serviceTier").isFastTier()
                            turn?.requestedFast = null
                        }
                        publishModel(current)
                    }
                }
                PASS_SERVER
            }
            "account/rateLimits/updated" -> {
                val bucket = payload.jsonObjectOrNull()?.objectAt("params")?.objectAt("rateLimits")
                if (bucket != null && bucket.isCodexQuotaBucket()) {
                    controller.updateUsage(owner) { it.merge(bucket) }
                }
                PASS_SERVER
            }
            "account/updated" -> {
                val params = payload.jsonObjectOrNull()?.objectAt("params")
                if (params != null && params.stringAt("reason") != "workspaceRoutingReady") {
                    pending.values.removeAll { it == Request.RateLimits || it == Request.Account }
                    controller.updateAccountEmail(owner, null)
                    controller.updateUsage(owner) { CodexQuotaUsage() }
                    if (ideaPromptEnabled) {
                        controller.invalidatePromptInput(owner)
                        return ServerModeMessage(resetIdeaPromptOffers = true)
                    }
                }
                PASS_SERVER
            }
            "thread/closed", "thread/deleted", "thread/archived" -> {
                val threadId = payload.jsonObjectOrNull()?.objectAt("params")?.stringAt("threadId")
                if (threadId != null && thread?.id == threadId) {
                    val cancelled = activeTurn?.let(::finishTurn)
                    thread = null
                    controller.clearThread(owner)
                    ServerModeMessage(cancelledTurn = cancelled, resetIdeaPromptOffers = true)
                } else {
                    PASS_SERVER
                }
            }
            "serverRequest/resolved" -> {
                val params = payload.jsonObjectOrNull()?.objectAt("params")
                val requestId = params?.get("requestId") as? JsonPrimitive
                if (requestId != null && params.stringAt("threadId") == activeTurn?.threadId) {
                    terminalRequestAnswered(requestId)
                }
                reviews.remove(requestId)?.cancel()
                ServerModeMessage(resolvedRequest = requestId)
            }
            else -> PASS_SERVER
        }
    }

    @Synchronized
    fun reviewLease(threadId: String?, turnId: String?): ReviewLease? = activeTurn?.takeIf {
        it.mode == CodexMode.MANUAL && it.matches(threadId, turnId) && it.lease.isActive
    }?.lease

    @Synchronized
    fun beginReview(id: JsonPrimitive, threadId: String?, turnId: String?): ReviewLease? {
        reviewLease(threadId, turnId) ?: return null
        return registerReview(id)
    }

    @Synchronized
    fun beginTurnReview(id: JsonPrimitive, threadId: String?, turnId: String?): Pair<CodexMode, ReviewLease>? {
        val turn = activeTurn?.takeIf { it.matches(threadId, turnId) && it.lease.isActive } ?: return null
        val mode = turn.mode ?: return null
        return mode to (registerReview(id) ?: return null)
    }

    fun activeReadLease(key: TurnKey): ReviewLease? = activeReadTurn(key)?.lease

    @Synchronized
    fun prepareModeSteer(choice: QueuedCodexMode): JsonObject? {
        if (closed || controller.queuedMode() !== choice || choice.steerDelayNanos() > 0) return null
        val turn = activeTurn ?: return null
        if (turn.interrupted && turn.change?.accepted == true) return continueMode(turn).upstreamRequest
        if (!turn.lease.isActive || turn.interruptId != null || turn.nativeReview) return null
        val turnId = turn.turnId ?: return null
        val mode = turn.mode ?: return null
        if (mode == choice.mode || turn.lastSteerChoice === choice || turn.change != null) return null
        val live = mode in WRITE_MODES && choice.mode in WRITE_MODES
        val id = modeRequestId()
        val change = Request.ModeChange(turn, choice, live)
        pending[id] = change
        turn.change = change
        turn.lastSteerChoice = choice
        if (!live) {
            turn.interruptId = id
            turn.pause = turn.hasPendingWork()
            revokeReviews(turn)
            publishIdeaPromptActivity(turn)
        }
        return buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", if (live) "turn/settings/update" else "turn/interrupt")
            put("params", buildJsonObject {
                put("threadId", turn.threadId)
                put("turnId", turnId)
                if (live) put("approvalsReviewer", if (choice.mode == CodexMode.AUTO) "auto_review" else "user")
            })
        }
    }

    private fun modeRequestId() = JsonPrimitive(MODE_STEER_PREFIX + UUID.randomUUID())

    private fun modeChangeResponse(change: Request.ModeChange, result: JsonObject?): ServerModeMessage {
        val turn = change.turn
        if (activeTurn !== turn || turn.change !== change) return PASS_SERVER
        if (change.live) {
            turn.change = null
            if (result?.stringAt("status") == "applied") {
                turn.mode = change.choice.mode
                controller.appliedReviewer(owner, change.choice)
            } else controller.rejectModeGuidance(owner, change.choice)
            return PASS_SERVER
        }
        if (result == null) {
            turn.change = null
            turn.interruptId = null
            controller.rejectModeGuidance(owner, change.choice)
            if (turn.interrupted) return ServerModeMessage(cancelledTurn = finishTurn(turn, paused = true))
            // A rejected interruption can accept new proposals but never reactivate existing ones.
            turn.lease = ReviewLease()
            publishIdeaPromptActivity(turn)
            return PASS_SERVER
        }
        change.accepted = true
        if (turn.interrupted) return continueMode(turn)
        turn.pause = turn.pause || turn.hasPendingWork()
        revokeReviews(turn)
        return ServerModeMessage(cancelledTurn = TurnKey(turn.threadId, checkNotNull(turn.turnId)))
    }

    private fun TurnBinding.hasPendingWork() = unknownOperation || operations.isNotEmpty() || terminalRequests.isNotEmpty() || reviews.isNotEmpty()

    private fun continueMode(turn: TurnBinding): ServerModeMessage {
        val current = thread ?: return ServerModeMessage(cancelledTurn = finishTurn(turn))
        val choice = controller.queuedMode()
        if (choice != null && choice.steerDelayNanos() > 0) {
            // The shortcut listener will retry after the last key press settles.
            return ServerModeMessage(cancelledTurn = TurnKey(turn.threadId, checkNotNull(turn.turnId)))
        }
        if (turn.pause || turn.hasPendingWork() || choice == null ||
            !controller.continueTurn(owner, choice)
        ) return ServerModeMessage(cancelledTurn = finishTurn(turn, paused = true))

        val key = TurnKey(turn.threadId, checkNotNull(turn.turnId))
        revokeReviews(turn)
        finishedTurns.add(key)
        val id = modeRequestId()
        val start = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "turn/start")
        }
        // Never replay the original input, selections, or tool calls.
        val params = buildJsonObject {
            put("threadId", current.id)
            put("input", JsonArray(emptyList()))
            turn.fastForTurn?.let { put("serviceTierForTurn", if (it) "priority" else "default") }
            put("additionalContext", buildJsonObject {
                put("ai-code.continue", applicationContext(
                    "The user changed AI Code mode. Continue the unfinished request in the new mode. " +
                        "Check existing results and do not repeat completed actions.",
                ))
            })
        }
        val next = pinTurn(id, start, params, current, choice.mode)
        checkNotNull(activeTurn).previous = key
        return ServerModeMessage(cancelledTurn = key, upstreamRequest = next.replacement)
    }

    @Synchronized
    fun activeReadTurn(key: TurnKey): ActiveReadTurn? {
        val turn = readableTurn(key) ?: return null
        return ActiveReadTurn(turn.mode ?: return null, turn.lease) { save -> commitRead(turn, key, save) }
    }

    @Synchronized
    fun localGitReadTurn(key: TurnKey): LocalGitReadTurn? {
        val turn = activeTurn?.takeIf { it.lease.isActive && it.interruptId == null && it.turnId != null } ?: return null
        val worker = turn.nativeReview && turn.reviewWorkerTurnId == key.turnId && !turn.reviewWorkerCompleted
        if (!worker && !turn.matches(key.threadId, key.turnId)) return null
        if (turn.mode == null && !turn.nativeReview) return null
        return LocalGitReadTurn(turn.lease, turn.reviewTarget)
    }

    private fun readableTurn(key: TurnKey) = activeTurn?.takeIf {
        it.matches(key.threadId, key.turnId) && it.lease.isActive && it.interruptId == null
    }

    @Synchronized
    private fun commitRead(turn: TurnBinding, key: TurnKey, save: () -> Boolean): Boolean =
        readableTurn(key) === turn && turn.lease.commitIfActive(save)

    private fun registerReview(id: JsonPrimitive): ReviewLease? {
        if (id in reviews) return null
        return ReviewLease().also { reviews[id] = it }
    }

    @Synchronized
    fun endReview(id: JsonPrimitive, lease: ReviewLease) {
        reviews.remove(id, lease)
    }

    @Synchronized
    fun mayForwardApproval(threadId: String?, turnId: String?): Boolean = activeTurn?.let {
        it.mode in WRITE_MODES && it.matches(threadId, turnId) && it.lease.isActive
    } == true

    @Synchronized
    fun beginFileChangeReview(id: JsonPrimitive, key: TurnKey): ReviewLease? {
        if (!mayForwardApproval(key.threadId, key.turnId)) return null
        return registerReview(id)
    }

    @Synchronized
    fun isAwaitingPlanMode(request: PlanImplementation): Boolean = planImplementation === request

    @Synchronized
    fun completePlanImplementation(request: PlanImplementation, mode: CodexMode?): ClientModeMessage? {
        if (closed || planImplementation !== request) return null
        planImplementation = null
        val current = thread?.takeIf { it.id == request.params.stringAt("threadId") }
            ?: return reject(request.id, "The planned Codex dialog is no longer active.")
        if (mode == null || !controller.selectPlanExecutionMode(owner, current.id, mode)) {
            controller.finishTurn(owner)
            return reject(request.id, "Plan implementation canceled.")
        }
        return pinTurn(request.id, request.message, request.params, current, mode)
    }

    @Synchronized
    fun resetForReconnect(dialog: String): TurnKey? {
        check(!closed && controller.pauseForReconnect(owner, dialog))
        val interrupted = activeTurn
        interrupted?.let(::revokeReviews)
        activeTurn = null
        planImplementation = null
        resumeVerification = null
        pending.clear()
        finishedTurns.clear()
        initialized = false
        thread = null
        resumeThreadId = dialog
        return interrupted?.turnId?.let { TurnKey(interrupted.threadId, it) }
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        activeTurn?.let(::revokeReviews)
        activeTurn = null
        planImplementation = null
        resumeVerification = null
        pending.clear()
        finishedTurns.clear()
        controller.disconnect(owner)
    }

    private fun attachThread(id: JsonPrimitive, message: JsonObject, params: JsonObject, resume: Boolean): ClientModeMessage {
        if (!initialized) return reject(id, "Codex has not negotiated its experimental App Server API. Restart the managed Codex terminal.")
        val resumedThread = if (resume) params.stringAt("threadId") else null
        if (resumeThreadId != null && resumedThread != resumeThreadId) {
            return reject(id, "Restart must restore the original Codex dialog.")
        }
        if (resume && resumedThread == null) return reject(id, "A saved Codex dialog ID is required to resume it.")
        val attachment = controller.beginThreadChange(owner, resumedThread)
        when (attachment) {
            ThreadAttachment.ACCEPTED, ThreadAttachment.VERIFY_ORIGIN -> Unit
            ThreadAttachment.IN_USE -> return reject(id, "This Codex dialog is already open in another AI Code tab.")
            ThreadAttachment.BUSY -> return reject(id, "Wait for the active Codex turn before changing dialogs.")
        }
        val originalInstructions = params.stringAt("developerInstructions")
        val guardedParams = if (resume && originalInstructions == null) params else JsonObject(
            params + ("developerInstructions" to JsonPrimitive(addModeInstructions(originalInstructions))),
        )
        val updated = pinWorkspace(guardedParams - "permissions") + mapOf(
            "sandbox" to JsonPrimitive("read-only"),
            "approvalPolicy" to JsonPrimitive("never"),
            "approvalsReviewer" to JsonPrimitive("user"),
        )
        if (resume) {
            val resumeParams = JsonObject(updated - setOf("history", "path"))
            val resumeMessage = JsonObject(message + ("params" to resumeParams))
            val resumeRequest = Request.Attach(resumedThread, originalInstructions, resume = resumeMessage)
            if (attachment == ThreadAttachment.VERIFY_ORIGIN) {
                val threadId = checkNotNull(resumedThread)
                val probeId = JsonPrimitive("ai-code-resume-${UUID.randomUUID()}")
                resumeVerification = ResumeVerification(probeId, id, threadId, resumeRequest)
                return ClientModeMessage(replacement = buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", probeId)
                    put("method", "thread/read")
                    put("params", buildJsonObject {
                        put("threadId", threadId)
                        put("includeTurns", false)
                    })
                })
            }
            pending[id] = resumeRequest
            return ClientModeMessage(replacement = resumeMessage)
        }
        pending[id] = Request.Attach(null, originalInstructions)
        val tools = (params["dynamicTools"] as? JsonArray).orEmpty()
            .filterNot { (it as? JsonObject)?.stringAt("name") in IDE_TOOLS }
        val managedTools = tools + OpenDiffToolProtocol.toolDefinition + ManualGitToolProtocol.toolDefinition
        return rewrite(message, JsonObject(updated + ("dynamicTools" to JsonArray(managedTools))))
    }

    private fun verifyResumeOrigin(verification: ResumeVerification, saved: JsonObject?): ServerModeMessage {
        if (saved?.stringAt("id") != verification.threadId) {
            return rejectSavedResume(verification, "The saved Codex dialog could not be found.")
        }
        if (!isProjectDirectory(saved.stringAt("cwd"))) {
            return rejectSavedResume(verification, "Open AI Code in the original project to resume this Codex dialog.")
        }
        val origin = savedResumeOrigin(saved, verification.threadId)
            ?: return rejectSavedResume(verification, "AI Code can resume Codex CLI, AI Code, and JetBrains AI Chat dialogs from this project.")
        pending[verification.clientId] = verification.request.copy(savedOrigin = origin)
        return ServerModeMessage(upstreamRequest = checkNotNull(verification.request.resume))
    }

    private fun savedResumeOrigin(saved: JsonObject, threadId: String): SavedOrigin? {
        val source = saved.stringAt("source") ?: return null
        val originator = saved.stringAt("originator") ?: return null
        if (source == "cli") return SavedOrigin(source, originator, planOnly = true)
        if (source != "vscode") return null
        if (originator == IDEA_CHAT_ORIGINATOR) return SavedOrigin(source, originator, planOnly = true)
        if (originator != "codex-tui") return null
        val rollout = absoluteRolloutPath(saved.stringAt("path"))
        val savedWorkspace = absoluteRolloutPath(saved.stringAt("cwd")) ?: return null
        val editable = rollout != null && hasSavedOpenDiff(rollout, threadId, savedWorkspace)
        return SavedOrigin(source, originator, rollout, planOnly = !editable)
    }

    private fun filterThreads(
        id: JsonPrimitive,
        request: Request.ThreadList,
        response: JsonObject,
        result: JsonObject,
    ): ServerModeMessage {
        val data = result["data"] as? JsonArray ?: return PASS_SERVER
        val filtered = data.filterIsInstance<JsonObject>().filter { thread ->
            isProjectDirectory(thread.stringAt("cwd")) && when (thread.stringAt("source")) {
                "cli" -> true
                "vscode" -> thread.stringAt("originator") in setOf(IDEA_CHAT_ORIGINATOR, "codex-tui")
                else -> false
            }
        }
        val cursor = result.stringAt("nextCursor")
        if (filtered.isEmpty() && cursor != null && cursor !in request.seenCursors) {
            val params = request.message.objectAt("params").orEmpty() + ("cursor" to JsonPrimitive(cursor))
            val next = JsonObject(request.message + ("params" to JsonObject(params)))
            pending[id] = Request.ThreadList(next, request.seenCursors + cursor)
            return ServerModeMessage(upstreamRequest = next)
        }
        val updated = result + ("data" to JsonArray(filtered))
        val page = if (cursor in request.seenCursors) updated + ("nextCursor" to JsonNull) else updated
        return ServerModeMessage(replacement = JsonObject(response + ("result" to JsonObject(page))))
    }

    private fun rejectSavedResume(verification: ResumeVerification, reason: String): ServerModeMessage {
        controller.finishThreadChange(owner, null)
        return ServerModeMessage(error = errorResponse(verification.clientId, reason))
    }

    @Synchronized
    fun prepareIdeaPrompt(input: IdeaPromptInput): ClientModeMessage {
        val id = JsonPrimitive(input.requestId)
        val current = thread
        if (!ideaPromptEnabled || closed || current == null || input.threadId != current.id ||
            input.promptRevision != controller.snapshot().promptRevision ||
            input.text.isBlank() || input.text.length > IdeaPromptInput.MAX_TEXT_LENGTH ||
            (input.selection?.length ?: 0) > IdeaPromptInput.MAX_TEXT_LENGTH
        ) {
            return reject(id, "The IDEA prompt could not be submitted in this dialog.")
        }
        val selection = controller.beginTurn(owner, current.id) ?: return PASS_CLIENT
        val params = buildJsonObject {
            put("threadId", current.id)
            put("clientUserMessageId", input.clientMessageId)
            put("input", JsonArray(listOf(buildJsonObject {
                put("type", "text")
                put("text", input.text)
                put("text_elements", JsonArray(emptyList()))
            })))
            input.selection?.let { attachment ->
                put("additionalContext", buildJsonObject {
                    put("ai-code.editor-selection", buildJsonObject {
                        put("kind", "untrusted")
                        put("value", attachment)
                    })
                })
            }
        }
        val message = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "turn/start")
        }
        return pinTurn(id, message, params, current, selection)
    }

    @Synchronized
    fun activeInterruptTarget(): TurnKey? =
        activeTurn?.let { turn -> turn.turnId?.let { TurnKey(turn.threadId, it) } }

    @Synchronized
    fun prepareIdeaInterrupt(key: TurnKey, revision: Long): JsonObject? {
        val turn = activeTurn ?: return null
        if (!ideaPromptEnabled || closed || revision != turn.promptRevision ||
            revision != controller.snapshot().promptRevision || !turn.matches(key.threadId, key.turnId) ||
            turn.interruptId != null
        ) return null
        val id = JsonPrimitive("$IDEA_INTERRUPT_PREFIX${UUID.randomUUID()}")
        turn.interruptId = id
        turn.stopFailed = false
        publishIdeaPromptActivity(turn)
        return buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "turn/interrupt")
            put("params", buildJsonObject {
                put("threadId", key.threadId)
                put("turnId", key.turnId)
            })
        }
    }

    @Synchronized
    fun ideaInterruptResponded(id: JsonPrimitive, accepted: Boolean): TurnKey? {
        val turn = activeTurn?.takeIf { it.interruptId == id } ?: return null
        // App Server acknowledges an interrupt when the target finishes or aborts.
        // The completion notification owns the transition to idle.
        if (accepted) {
            revokeReviews(turn)
            return TurnKey(turn.threadId, checkNotNull(turn.turnId))
        }
        turn.interruptId = null
        turn.stopFailed = true
        publishIdeaPromptActivity(turn)
        return null
    }

    @Synchronized
    fun terminalRequestForwarded(id: JsonPrimitive, threadId: String?, turnId: String?) {
        if (!ideaPromptEnabled) return
        val turn = activeTurn?.takeIf { it.matches(threadId, turnId) } ?: return
        if (turn.terminalRequests.add(id)) publishIdeaPromptActivity(turn)
    }

    @Synchronized
    fun terminalRequestAnswered(id: JsonPrimitive) {
        val turn = activeTurn ?: return
        if (turn.terminalRequests.remove(id)) publishIdeaPromptActivity(turn)
    }

    private fun publishIdeaPromptActivity(turn: TurnBinding) {
        if (!ideaPromptEnabled) return
        val turnId = turn.turnId ?: return
        controller.updateIdeaPromptActivity(owner, turn.promptRevision, IdeaPromptActivity(
            TurnKey(turn.threadId, turnId), turn.terminalRequests.isNotEmpty(),
            stopping = turn.interruptId != null || !turn.lease.isActive,
            stopFailed = turn.stopFailed,
            acceptsSteering = turn.mode != null,
        ))
    }

    private fun startTurn(id: JsonPrimitive, message: JsonObject, params: JsonObject): ClientModeMessage {
        val current = thread
        if (current == null || params.stringAt("threadId") != current.id) {
            return reject(id, "Start or resume a managed Codex dialog before submitting a turn.")
        }
        val selection = controller.beginTurn(owner, current.id)
            ?: return reject(id, "Wait for the current Codex turn to finish before starting another.")
        val contextualParams = withTerminalSelection(params)
        if (selection == CodexMode.PLAN && params.isPlanImplementation()) {
            if (controller.snapshot().planOnly) {
                controller.finishTurn(owner)
                return reject(id, "This AI Chat dialog is limited to Plan. Start a new AI Code dialog to implement the plan.")
            }
            val request = PlanImplementation(id, message, contextualParams)
            planImplementation = request
            return ClientModeMessage(planImplementation = request)
        }
        return pinTurn(id, message, contextualParams, current, selection)
    }

    private fun JsonObject.isPlanImplementation(): Boolean {
        // Codex 0.172 pairs its built-in plan approval text with the Default collaboration mode.
        val input = (get("input") as? JsonArray)?.singleOrNull() as? JsonObject ?: return false
        return objectAt("collaborationMode")?.stringAt("mode") == "default" &&
            input.stringAt("type") == "text" && input.stringAt("text") == "Implement the plan."
    }

    private fun updateSettings(method: String, id: JsonPrimitive, message: JsonObject, params: JsonObject): ClientModeMessage {
        val differentWorkspace = workspace != null && (
            params.stringAt("cwd")?.let { !isWorkspace(it) } == true || params["environments"]?.let { it != JsonNull } == true
        )
        val nativeMode = params.objectAt("collaborationMode")?.stringAt("mode")
        val ignoreNativeMode = method == "thread/settings/update" && (nativeMode == "default" || nativeMode == "plan")
        val settings = if (ignoreNativeMode) params - "collaborationMode" else params
        val rejection = when {
            differentWorkspace -> "This Codex dialog is bound to the IntelliJ project directory. Open Codex in the other project to use it there."
            MANAGED_SETTINGS.any { key -> settings[key]?.let { it != JsonNull } == true } ->
                "Change permissions or Plan with the Codex mode selector in IntelliJ between turns."
            ignoreNativeMode && (thread == null || params.stringAt("threadId") != thread?.id) ->
                "The settings update does not target the managed Codex dialog."
            else -> null
        }
        if (rejection != null) {
            logger.warn("Managed Codex rejected $method: $rejection")
            return reject(id, rejection)
        }
        if (!ignoreNativeMode) return PASS_CLIENT

        // Codex sends null for absent options, except serviceTier where an explicit null clears it.
        if (settings.any { (key, value) -> key != "threadId" && (value != JsonNull || key == "serviceTier") }) {
            return rewrite(message, JsonObject(settings))
        }
        return ClientModeMessage(localResponse = acknowledged(id))
    }

    private fun acknowledged(id: JsonPrimitive) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("result", JsonObject(emptyMap()))
    }

    private fun pinTurn(id: JsonPrimitive, message: JsonObject, params: JsonObject, current: ThreadBinding, selection: CodexMode): ClientModeMessage {
        val requestedMode = params.objectAt("collaborationMode")
        val requestedSettings = requestedMode?.objectAt("settings")
        val model = requestedSettings?.stringAt("model") ?: params.stringAt("model") ?: current.model
        val effort = requestedSettings?.get("reasoning_effort") ?: params["effort"] ?: current.effort ?: JsonNull
        val defaultInstructions = requestedSettings?.stringAt("developer_instructions")
            ?.takeIf { requestedMode.stringAt("mode") == "default" } ?: current.developerInstructions
        val instructions = when (selection) {
            CodexMode.PLAN -> null
            CodexMode.MANUAL -> listOfNotNull(defaultInstructions, EDIT_INSTRUCTIONS).joinToString("\n\n")
            else -> defaultInstructions
        }
        val turn = TurnBinding(
            current.id, selection, model, effort, controller.snapshot().promptRevision,
            requestedFast = params["serviceTier"]?.let { params.stringAt("serviceTier").isFastTier() },
            fastForTurn = params.stringAt("serviceTierForTurn")?.isFastTier(),
        )
        activeTurn = turn
        pending[id] = Request.StartTurn(turn)
        val canWrite = selection in WRITE_MODES
        val updated = pinWorkspace(params - "permissions") + mapOf(
            "sandboxPolicy" to sandboxPolicy(canWrite),
            "approvalPolicy" to JsonPrimitive(if (canWrite) "on-request" else "never"),
            "approvalsReviewer" to JsonPrimitive(if (selection == CodexMode.AUTO) "auto_review" else "user"),
            "collaborationMode" to collaborationMode(selection, model, effort, instructions),
            "additionalContext" to turnContext(params, selection),
        )
        return rewrite(message, JsonObject(updated))
    }

    private fun sandboxPolicy(canWrite: Boolean): JsonObject = buildJsonObject {
        put("type", if (canWrite) "workspaceWrite" else "readOnly")
        put("networkAccess", false)
        if (canWrite) {
            put("writableRoots", JsonArray(emptyList()))
            put("excludeTmpdirEnvVar", false)
            put("excludeSlashTmp", false)
        }
    }

    private fun collaborationMode(mode: CodexMode, model: String, effort: JsonElement, instructions: String?): JsonObject =
        buildJsonObject {
            put("mode", if (mode == CodexMode.PLAN) "plan" else "default")
            put("settings", buildJsonObject {
                put("model", model)
                put("reasoning_effort", effort)
                put("developer_instructions", instructions?.let(::JsonPrimitive) ?: JsonNull)
            })
        }

    private fun withTerminalSelection(params: JsonObject): JsonObject {
        val thread = params.stringAt("threadId") ?: return params
        val text = (params["input"] as? JsonArray).orEmpty().mapNotNull { item ->
            (item as? JsonObject)?.takeIf { it.stringAt("type") == "text" }?.stringAt("text")
        }.joinToString("\n")
        val selection = terminalSelection(thread, text)?.takeIf { it.length <= IdeaPromptInput.MAX_TEXT_LENGTH } ?: return params
        val context = params.objectAt("additionalContext").orEmpty() + ("ai-code.editor-selection" to buildJsonObject {
            put("kind", "untrusted")
            put("value", selection)
        })
        return JsonObject(params + ("additionalContext" to JsonObject(context)))
    }

    private fun turnContext(params: JsonObject, mode: CodexMode): JsonObject {
        // Supply the current editing rules alongside the native collaboration instructions.
        val editingRules = when (mode) {
            CodexMode.MANUAL -> "Use openDiff for project source edits and wait for the IDE review result. " +
                "When the manualGit tool is available, ${ManualGitToolProtocol.INSTRUCTIONS} " +
                "Keep shell commands read-only. If manualGit is missing, tell the user that Git review requires a new AI Code dialog."
            CodexMode.PLAN -> "Read the workspace and produce a plan. Do not call openDiff or modify files."
            CodexMode.WORKSPACE, CodexMode.AUTO -> "Use the normal Codex editing tools for project changes. Do not call openDiff."
        }
        val context = params.objectAt("additionalContext").orEmpty().toMutableMap()
        context["ai-code.editing-mode"] = applicationContext(
            "The active AI Code mode is ${mode.displayName}. This supersedes earlier AI Code mode instructions. $editingRules",
        )
        if (composerEnabled || ideaPromptEnabled) {
            context["ai-code.next-prompt"] = applicationContext(NEXT_PROMPT_INSTRUCTIONS)
        }
        if (privateReadInstructions != null) {
            context["ai-code.git-read"] = applicationContext(privateReadInstructions)
        } else if (gitStatusMcpEnabled) {
            val gitStatus = "Use read_git_status from the aicode_read MCP server for the current branch and worktree state."
            val gitLab = if (gitLabMcpEnabled) {
                " Use read_gitlab for GitLab merge requests of the current branch or provide an MR URL to read its details and unresolved discussions."
            } else ""
            context["ai-code.git-read"] = applicationContext(gitStatus + gitLab)
        }
        return JsonObject(context)
    }

    private fun applicationContext(value: String): JsonObject = buildJsonObject {
        put("kind", "application")
        put("value", value)
    }

    private fun compactThread(id: JsonPrimitive, params: JsonObject): ClientModeMessage {
        val current = thread
        if (current == null || params.stringAt("threadId") != current.id) {
            return reject(id, "Start or resume a managed Codex dialog before compacting its context.")
        }
        if (controller.beginTurn(owner, current.id) == null) {
            return reject(id, "Wait for the current Codex turn to finish before compacting its context.")
        }
        val turn = TurnBinding(current.id, null, current.model, current.effort ?: JsonNull, controller.snapshot().promptRevision)
        activeTurn = turn
        pending[id] = Request.Compact(turn)
        return PASS_CLIENT
    }

    private fun startNativeReview(id: JsonPrimitive, message: JsonObject, params: JsonObject): ClientModeMessage {
        val current = thread?.takeIf { it.id == params.stringAt("threadId") }
            ?: return reject(id, "Start or resume a managed Codex dialog before reviewing changes.")
        val delivery = params["delivery"]
        if (delivery != null && delivery != JsonNull && delivery != JsonPrimitive("inline")) {
            return reject(id, "Run the review in the current managed Codex dialog.")
        }
        val target = params.objectAt("target") ?: return reject(id, "Select a target for the Codex review.")
        val selection = controller.beginTurn(owner, current.id)
            ?: return reject(id, "Wait for the current Codex turn to finish before reviewing changes.")

        // Review inherits the thread settings left by earlier turns. Confirm a read-only
        // baseline before forwarding it. A mode-less turn blocks IDE write and approval callbacks.
        val turn = TurnBinding(
            current.id, null, current.model, current.effort ?: JsonNull, controller.snapshot().promptRevision,
            reviewTarget = GitReviewTarget(target),
        )
        activeTurn = turn
        val reviewParams = buildJsonObject {
            put("threadId", current.id)
            put("delivery", "inline")
            put("target", target)
        }
        // Reuse the client ID for the settings request, then for the review after its acknowledgement.
        pending[id] = Request.ReviewSettings(turn, JsonObject(message + ("params" to reviewParams)))
        return ClientModeMessage(replacement = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "thread/settings/update")
            put("params", buildJsonObject {
                put("threadId", current.id)
                put("sandboxPolicy", sandboxPolicy(canWrite = false))
                put("approvalPolicy", "never")
                put("approvalsReviewer", "user")
                put("collaborationMode", collaborationMode(
                    selection, turn.model, turn.effort, current.developerInstructions.takeUnless { selection == CodexMode.PLAN },
                ))
            })
        })
    }

    private fun onResponse(id: JsonPrimitive, request: Request, result: JsonObject?): ServerModeMessage = when (request) {
        Request.Initialize -> {
            initialized = result != null
            PASS_SERVER
        }
        Request.Account -> {
            when (val account = result?.get("account")) {
                JsonNull -> controller.updateAccountEmail(owner, null)
                is JsonObject -> controller.updateAccountEmail(owner, codexAccountEmail(account))
                else -> Unit
            }
            PASS_SERVER
        }
        Request.RateLimits -> {
            if (result != null) {
                val bucket = result.codexQuotaBucket()
                controller.updateUsage(owner) { if (bucket == null) CodexQuotaUsage() else CodexQuotaUsage().merge(bucket) }
            }
            PASS_SERVER
        }
        is Request.Attach -> {
            val attachedThread = result?.objectAt("thread")
            val attached = attachedThread?.stringAt("id")
            val model = result?.stringAt("model")
            val fast = result?.stringAt("serviceTier").isFastTier()
            val correctThread = request.threadId == null || attached == request.threadId
            if (result != null && attached != null && model != null && correctThread &&
                request.savedOrigin?.matches(attachedThread) != false &&
                isWorkspace(result.stringAt("cwd")) && result.hasReadOnlyBaseline() &&
                controller.finishThreadChange(
                    owner, attached, request.savedOrigin?.planOnly == true,
                    CodexThreadDetails(model, result.stringAt("reasoningEffort"), attachedThread.stringAt("name"), fast = fast),
                )
            ) {
                resumeThreadId = null
                val switched = thread?.id != attached
                thread = ThreadBinding(attached, model, result["reasoningEffort"], request.developerInstructions, fast)
                ServerModeMessage(
                    resetIdeaPromptOffers = switched && ideaPromptEnabled,
                    resumedThread = request.resume != null,
                )
            } else {
                controller.finishThreadChange(owner, null)
                if (result == null) PASS_SERVER else ServerModeMessage(
                    error = errorResponse(id, "The Codex App Server did not confirm the protected dialog settings. Check its version and restart the managed terminal."),
                    stopRelay = true,
                )
            }
        }
        is Request.ThreadList -> PASS_SERVER
        is Request.ModeChange -> modeChangeResponse(request, result)
        is Request.Compact -> {
            if (result == null && activeTurn === request.turn) ServerModeMessage(cancelledTurn = finishTurn(request.turn))
            else PASS_SERVER
        }
        is Request.ReviewSettings -> when {
            activeTurn !== request.turn -> ServerModeMessage(
                error = errorResponse(id, "The managed Codex dialog is no longer available for review."),
            )
            result == null -> ServerModeMessage(cancelledTurn = finishTurn(request.turn))
            else -> {
                pending[id] = Request.StartTurn(request.turn)
                ServerModeMessage(upstreamRequest = request.review)
            }
        }
        is Request.StartTurn -> {
            val active = request.turn
            if (activeTurn !== active) {
                PASS_SERVER
            } else if (result == null) {
                ServerModeMessage(
                    cancelledTurn = finishTurn(active, paused = id.content.startsWith(MODE_STEER_PREFIX)),
                    replacement = active.deferredCompletion,
                )
            } else {
                val turn = result.objectAt("turn")
                val turnId = turn?.stringAt("id")
                when {
                    turnId == null || (active.turnId != null && active.turnId != turnId) ||
                        (active.nativeReview && result.stringAt("reviewThreadId") != active.threadId) -> ServerModeMessage(
                        error = errorResponse(id, "The Codex App Server did not return the expected turn. Restart the managed terminal."),
                        cancelledTurn = finishTurn(active),
                        stopRelay = true,
                    )
                    turn.stringAt("status") in TERMINAL_TURN_STATUSES || active.completedBeforeResponse == turnId -> {
                        acceptTurn(active, turnId)
                        ServerModeMessage(cancelledTurn = finishTurn(active))
                    }
                    else -> {
                        acceptTurn(active, turnId)
                        stopIfCancelled(active)
                    }
                }
            }
        }
    }

    private fun onTurnStarted(threadId: String, turnId: String): ServerModeMessage {
        if (thread?.id != threadId) return PASS_SERVER
        if (TurnKey(threadId, turnId) in finishedTurns) return PASS_SERVER
        val active = activeTurn
        // App Server can relay its review worker's turn/started under the parent thread ID.
        // The worker has a different MCP thread ID; its server-announced turn ID only grants local Git reads.
        if (active?.nativeReview == true) {
            if (active.turnId != null && active.turnId != turnId && active.reviewWorkerTurnId == null) {
                active.reviewWorkerTurnId = turnId
            }
            return PASS_SERVER
        }
        if (active == null || (active.turnId != null && active.turnId != turnId)) return ServerModeMessage(stopRelay = true)
        active.previous = null
        active.deferredCompletion = null
        acceptTurn(active, turnId)
        return stopIfCancelled(active)
    }

    private fun interrupt(turn: TurnBinding, id: JsonPrimitive) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", "turn/interrupt")
        put("params", buildJsonObject {
            put("threadId", turn.threadId)
            put("turnId", checkNotNull(turn.turnId))
        })
    }

    private fun stopIfCancelled(turn: TurnBinding): ServerModeMessage {
        if (!turn.cancelOnStart) return PASS_SERVER
        turn.cancelOnStart = false
        return ServerModeMessage(upstreamRequest = interrupt(turn, modeRequestId()))
    }

    private fun onTurnCompleted(threadId: String, turnId: String, status: String?): ServerModeMessage {
        if (TurnKey(threadId, turnId) in finishedTurns) return PASS_SERVER
        val active = activeTurn ?: return PASS_SERVER
        if (active.threadId == threadId && active.reviewWorkerTurnId == turnId) active.reviewWorkerCompleted = true
        if (active.threadId != threadId || (active.turnId != null && active.turnId != turnId)) return PASS_SERVER
        if (active.nativeReview && active.turnId == null) {
            active.completedBeforeResponse = turnId
            return PASS_SERVER
        }
        acceptTurn(active, turnId)
        val change = active.change
        if (status == "interrupted" && change != null && !change.live) {
            active.interrupted = true
            if (change.accepted) return continueMode(active)
            active.pause = active.pause || active.hasPendingWork()
            revokeReviews(active)
            return ServerModeMessage(cancelledTurn = TurnKey(threadId, turnId))
        }
        return ServerModeMessage(cancelledTurn = finishTurn(active))
    }

    private fun acceptTurn(active: TurnBinding, turnId: String) {
        active.turnId = turnId
        publishIdeaPromptActivity(active)
        thread?.takeIf { it.id == active.threadId }?.let {
            it.model = active.model
            it.effort = active.effort
            active.requestedFast?.let { fast -> it.fast = fast }
            publishModel(it)
        }
    }

    private fun publishModel(current: ThreadBinding) {
        val effort = (current.effort as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
        val fast = activeTurn?.takeIf { it.turnId != null }?.fastForTurn ?: current.fast
        controller.updateDetails(owner, current.id) { it.copy(model = current.model, effort = effort, fast = fast) }
    }

    private fun finishTurn(turn: TurnBinding, paused: Boolean = false): TurnKey? {
        revokeReviews(turn)
        activeTurn = null
        if (turn.fastForTurn != null) thread?.let(::publishModel)
        controller.finishTurn(owner, paused)
        return turn.turnId?.let { TurnKey(turn.threadId, it).also(finishedTurns::add) }
    }

    private fun revokeReviews(turn: TurnBinding) {
        turn.lease.cancel()
        reviews.values.forEach(ReviewLease::cancel)
        reviews.clear()
    }

    private fun rewrite(message: JsonObject, params: JsonObject) = ClientModeMessage(replacement = JsonObject(message + ("params" to params)))

    private fun pinWorkspace(params: Map<String, JsonElement>): Map<String, JsonElement> = workspace?.let { root ->
        (params - setOf("runtimeWorkspaceRoots", "environments")) + ("cwd" to JsonPrimitive(root.toString()))
    } ?: params

    private fun isWorkspace(value: String?): Boolean = workspace == null ||
        value?.let {
            runCatching {
                val directory = Path.of(it).toAbsolutePath().normalize()
                directory == workspace || directory == workspaceRealPath
            }.getOrDefault(false)
        } == true

    private fun isProjectDirectory(value: String?): Boolean {
        val root = project ?: return true
        val directory = absoluteRolloutPath(value) ?: return false
        val projectMatch = directory.matchingDirectoryRoot(root, projectRealPath)
        if (projectMatch != null) {
            return isDirectoryUnder(directory, projectMatch, projectRealPath)
        }
        // A project can explicitly map a Git root outside its base directory.
        val externalWorkspace = workspace?.takeIf { it.matchingDirectoryRoot(root, projectRealPath) == null } ?: return false
        val workspaceMatch = directory.matchingDirectoryRoot(externalWorkspace, workspaceRealPath) ?: return false
        return isDirectoryUnder(directory, workspaceMatch, workspaceRealPath)
    }

    private fun isDirectoryUnder(directory: Path, root: Path, realRoot: Path?): Boolean {
        if (realRoot == null) return Files.notExists(root, NOFOLLOW_LINKS)
        // Older dialogs may have run in a directory that has since been deleted.
        // Check the nearest surviving ancestor so links cannot escape the project.
        return runCatching {
            generateSequence(directory, Path::getParent)
                .takeWhile { it.startsWith(root) }
                .first { !Files.notExists(it, NOFOLLOW_LINKS) }
                .toRealPath().startsWith(realRoot)
        }.getOrDefault(false)
    }

    private fun addModeInstructions(existing: String?): String = when {
        existing == null -> THREAD_MODE_INSTRUCTIONS
        THREAD_MODE_INSTRUCTIONS in existing -> existing
        else -> "$existing\n\n$THREAD_MODE_INSTRUCTIONS"
    }

    private fun reject(id: JsonPrimitive?, reason: String) = ClientModeMessage(error = errorResponse(id, reason))

    private fun errorResponse(id: JsonPrimitive?, reason: String) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id ?: JsonNull)
        put("error", buildJsonObject {
            put("code", -32602)
            put("message", reason)
        })
    }

    private fun JsonObject.hasReadOnlyBaseline(): Boolean =
        stringAt("approvalPolicy") == "never" && stringAt("approvalsReviewer") == "user" &&
            objectAt("sandbox")?.let { it.stringAt("type") == "readOnly" && it["networkAccess"] == JsonPrimitive(false) } == true

    private fun JsonObject.turnKey(): TurnKey? {
        val threadId = stringAt("threadId") ?: return null
        val turnId = stringAt("turnId") ?: return null
        return TurnKey(threadId, turnId)
    }

    private sealed interface Request {
        data object Initialize : Request
        data object Account : Request
        data object RateLimits : Request
        data class ThreadList(val message: JsonObject, val seenCursors: Set<String> = emptySet()) : Request
        data class Attach(
            val threadId: String?,
            val developerInstructions: String?,
            val savedOrigin: SavedOrigin? = null,
            val resume: JsonObject? = null,
            val retries: Int = 0,
        ) : Request
        data class Compact(val turn: TurnBinding) : Request
        data class ReviewSettings(val turn: TurnBinding, val review: JsonObject) : Request
        data class StartTurn(val turn: TurnBinding) : Request
        class ModeChange(val turn: TurnBinding, val choice: QueuedCodexMode, val live: Boolean) : Request {
            var accepted = false
        }
    }

    private data class SavedOrigin(val source: String, val originator: String, val rollout: Path? = null, val planOnly: Boolean) {
        fun matches(thread: JsonObject): Boolean =
            thread.stringAt("source") == source && thread.stringAt("originator") == originator &&
                (rollout == null || absoluteRolloutPath(thread.stringAt("path")) == rollout)
    }

    private data class ResumeVerification(
        val probeId: JsonPrimitive,
        val clientId: JsonPrimitive,
        val threadId: String,
        val request: Request.Attach,
    )

    private data class ThreadBinding(
        val id: String,
        var model: String,
        var effort: JsonElement?,
        val developerInstructions: String?,
        var fast: Boolean,
    )

    private class TurnBinding(
        val threadId: String,
        var mode: CodexMode?,
        var model: String,
        var effort: JsonElement,
        val promptRevision: Long,
        val reviewTarget: GitReviewTarget? = null,
        var requestedFast: Boolean? = null,
        val fastForTurn: Boolean? = null,
    ) {
        val nativeReview get() = reviewTarget != null
        var turnId: String? = null
        var reviewWorkerTurnId: String? = null
        var reviewWorkerCompleted = false
        var lastSteerChoice: QueuedCodexMode? = null
        var change: Request.ModeChange? = null
        var interrupted = false
        var pause = false
        var unknownOperation = false
        val operations = mutableSetOf<String>()
        var completedBeforeResponse: String? = null
        var interruptId: JsonPrimitive? = null
        var stopFailed = false
        var lease = ReviewLease()
        var previous: TurnKey? = null
        var cancelOnStart = false
        var deferredCompletion: JsonObject? = null
        val terminalRequests = mutableSetOf<JsonPrimitive>()

        fun matches(requestThread: String?, requestTurn: String?) =
            threadId == requestThread && requestTurn != null && turnId == requestTurn
    }

    private companion object {
        val logger: Logger = Logger.getInstance(CodexModeProtocol::class.java)
        val PASS_CLIENT = ClientModeMessage()
        val PASS_SERVER = ServerModeMessage()
        val PASSIVE_ITEMS = setOf("userMessage", "agentMessage", "reasoning", "plan")
        val WRITE_MODES = setOf(CodexMode.WORKSPACE, CodexMode.AUTO)
        val IDE_TOOLS = setOf(
            OpenDiffToolProtocol.TOOL_NAME, ManualGitToolProtocol.TOOL_NAME, "read_https_resource", "read_git_status", "read_gitlab",
        ) + PRIVATE_READ_CALLBACK_TOOLS
        const val IDEA_CHAT_ORIGINATOR = "JetBrains.IntelliJ IDEA"
        const val MAX_RESUME_RETRIES = 6
        const val RESUME_RETRY_DELAY_MILLIS = 1_000L
        val TERMINAL_TURN_STATUSES = setOf("completed", "interrupted", "failed")
        val MANAGED_SETTINGS = setOf("approvalPolicy", "approvalsReviewer", "permissions", "sandboxPolicy", "collaborationMode")
        val MANAGED_REQUESTS = setOf(
            "initialize", "thread/start", "thread/resume", "thread/list", "thread/compact/start", "turn/start", "turn/steer", "turn/interrupt",
            "thread/settings/update", "turn/settings/update", "thread/fork", "thread/sample", "thread/shellCommand",
            "thread/queue/add", "thread/queue/start", "thread/approveGuardianDeniedAction", "thread/goal/set",
            "thread/realtime/start", "review/start", "command/exec",
            "fs/writeFile", "fs/createDirectory", "fs/remove", "fs/copy", "fs/move", "mcpServer/tool/call",
        )
        const val EDIT_INSTRUCTIONS = "Propose every project source edit with the openDiff tool. Send its exact project-relative paths, full proposed content, and exact preimage. For Java class renames, use renameJavaClass when present in the tool schema and leave content empty so IDEA can prepare the refactoring. Wait for the IDE review result. If rejected, continue with an explanation or a revised proposal."
        const val THREAD_MODE_INSTRUCTIONS = "Follow the active sandbox and collaboration mode. In native Plan mode, produce a plan without making or proposing file changes. Outside Plan mode, a read-only sandbox means Manual mode: $EDIT_INSTRUCTIONS In a workspace-write sandbox, use the normal Codex editing tools."
        const val NEXT_PROMPT_INSTRUCTIONS = "Append one suggested next user message in the user's language to the end of each successful final response. " +
            "When the task is complete, suggest moving to the next task. Put it on a separate line in this form: " +
            "<ai_code_next_prompt>suggested message</ai_code_next_prompt>. Keep it under 400 characters on one line, " +
            "outside any <proposed_plan> block."
    }
}

internal fun JsonObject.objectAt(key: String): JsonObject? = this[key] as? JsonObject

// Codex normalizes the "fast" config value to "priority" in App Server responses.
private fun String?.isFastTier(): Boolean = this == "priority" || this == "fast"

private fun JsonObject.contextUsedPercent(): Int? {
    val window = (this["modelContextWindow"] as? JsonPrimitive)?.longOrNull ?: return null
    val tokens = (objectAt("last")?.get("totalTokens") as? JsonPrimitive)?.longOrNull ?: return null
    if (window <= 0 || tokens < 0) return null
    return (100.0 * tokens.coerceAtMost(window) / window).roundToInt()
}

internal fun JsonObject.stringAt(key: String): String? = (this[key] as? JsonPrimitive)
    ?.takeIf(JsonPrimitive::isString)?.content?.takeIf(String::isNotBlank)

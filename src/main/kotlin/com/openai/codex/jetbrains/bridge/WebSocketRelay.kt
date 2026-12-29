// Modified for AI Code from Codex CLI Companion by lawlielt.

package com.openai.codex.jetbrains.bridge

import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.concurrency.AppExecutorUtil
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.intellij.DynamicBundle
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal const val HTTPS_CONFIRM_TOOL = "aiCodeConfirmHttps"
internal const val HTTPS_EXTRACT_TOOL = "aiCodeExtractHttps"
internal const val GITLAB_CONFIRM_TOOL = "aiCodeConfirmGitLab"
internal const val GIT_STATUS_TOOL = "aiCodeReadGitStatus"
internal const val GITLAB_RESOLVE_TOOL = "aiCodeResolveGitLab"
internal const val GITLAB_READ_TOOL = "aiCodeReadGitLab"
private const val PRIVATE_READ_CALLBACK_PREFIX = "ai-code-https:"
internal val PRIVATE_READ_CALLBACK_TOOLS = setOf(
    HTTPS_CONFIRM_TOOL, HTTPS_EXTRACT_TOOL, GITLAB_CONFIRM_TOOL, GIT_STATUS_TOOL, GITLAB_RESOLVE_TOOL, GITLAB_READ_TOOL,
)

private fun JsonPrimitive.isIdeaPromptId(): Boolean = isString && content.startsWith("ai-code-idea-prompt:")

private fun JsonPrimitive.isIdeaInterruptId(): Boolean = isString && content.startsWith(IDEA_INTERRUPT_PREFIX)

private fun JsonPrimitive.isModeSteerId(): Boolean = isString && content.startsWith(MODE_STEER_PREFIX)

private const val EDITOR_CONFIG_PREFIX = "ai-code-editor-config:"
private fun JsonPrimitive.isEditorConfigId(): Boolean = isString && content.startsWith(EDITOR_CONFIG_PREFIX)

private fun JsonPrimitive.isPrivateReadCallbackId(): Boolean = isString && content.startsWith(PRIVATE_READ_CALLBACK_PREFIX)

/**
 * A loopback-only WebSocket relay that pins permissions for managed turns and
 * handles editable file proposals from the Manual turn.
 */
internal class WebSocketRelay(
    private val appServerPort: Int,
    private val relayToken: String,
    private val appServerToken: String,
    private val failureMarker: Path,
    private val onClosed: () -> Unit,
    private val failureObserver: (Throwable) -> Unit = {},
    private val openDiffs: OpenDiffCoordinator = disabledOpenDiffCoordinator(),
    private val modeController: CodexModeController = CodexModeController(),
    workspaceRoot: Path? = null,
    private val choosePlanMode: (() -> Boolean, (CodexMode?) -> Unit) -> Unit = { _, complete -> complete(null) },
    composerEnabled: Boolean = false,
    private val gitReviews: ManualGitCoordinator? = null,
    private val privateReads: PrivateReadCallbacks? = null,
    gitRead: GitStatusRead? = null,
    gitStatusMcpToken: String? = null,
    gitLabRead: OfficialGitLabRead? = null,
    fileChangePresenter: FileChangeReviewPresenter? = null,
    ideaPromptEnabled: Boolean = false,
    private val onStartup: ((Boolean) -> Unit)? = null,
    projectRoot: Path? = workspaceRoot,
    terminalSelection: (thread: String, text: String) -> String? = { _, _ -> null },
    resumeThreadId: String? = null,
    private val restartMarker: Path? = null,
    private val onReconnected: () -> Unit = {},
) : AutoCloseable {
    private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    private val closed = AtomicBoolean(false)
    private val executor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "codex-native-approval-relay").apply { isDaemon = true }
    }
    private val sockets = mutableSetOf<Socket>()
    private val upstreamReady = AtomicBoolean(false)
    private val startupReported = AtomicBoolean(false)
    private val restartLock = Any()

    @Volatile
    private var restarting: AppServerRestart? = null
    private val modeProtocol = CodexModeProtocol(
        modeController, workspaceRoot, composerEnabled, privateReads?.instructions,
        gitStatusMcpEnabled = gitStatusMcpToken != null,
        gitLabMcpEnabled = gitStatusMcpToken != null && gitLabRead != null,
        ideaPromptEnabled = ideaPromptEnabled,
        projectRoot = projectRoot,
        terminalSelection = terminalSelection,
        resumeThreadId = resumeThreadId,
    )
    private val fileChangeReviews = fileChangePresenter?.let { presenter ->
        FileChangeReviews(presenter, modeProtocol) { action ->
            CompletableFuture.delayedExecutor(FILE_FEEDBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS).execute(action)
        }
    }
    private val gitStatusMcp = gitStatusMcpToken?.let { token ->
        try {
            val reader = requireNotNull(gitRead)
            ManagedReadMcp(
                token, modeProtocol::activeReadTurn, gitLabRead,
                modeProtocol::localGitReadTurn, reader::diff, reader::status,
            )
        } catch (error: Exception) {
            modeProtocol.close()
            server.close()
            throw error
        }
    }
    private val handledRequests = mutableSetOf<JsonPrimitive>()

    val endpoint: String = "ws://127.0.0.1:${server.localPort}"

    val gitStatusMcpEndpoint: String? = gitStatusMcp?.endpoint

    val subagents = SubagentActivity()
    val commandResponse = CodexCommandResponse()
    val ideaPromptOffers: IdeaPromptOffers? = if (ideaPromptEnabled || composerEnabled) IdeaPromptOffers(fallbackOnly = composerEnabled) {
        if (DynamicBundle.getLocale().language == "ru") "\u0427\u0442\u043e \u0434\u0430\u043b\u044c\u0448\u0435?" else "What next?"
    } else null
    private val ideaPromptTranscript = if (ideaPromptEnabled) IdeaPromptTranscript() else null
    val ideaPromptReconnecting: Boolean get() = restarting != null
    val ideaPromptDisconnected: Boolean get() = closed.get() || ideaPromptReconnecting
    private val pendingIdeaPrompt = AtomicReference<PendingIdeaPrompt?>()
    private val pendingEditorConfig = AtomicReference<PendingEditorConfig?>()
    private val ideaPromptDispatch = Any()

    @Volatile
    private var connectionUpstream: WebSocketFrames? = null

    private val removeModeQueueListener = modeController.onModeQueued { choice ->
        val upstream = connectionUpstream ?: return@onModeQueued
        CompletableFuture.delayedExecutor(choice.steerDelayNanos(), TimeUnit.NANOSECONDS, executor).execute {
            try {
                sendModeSteer(upstream, choice)
            } catch (error: IOException) {
                failConnection(upstream, error)
            }
        }
    }

    private fun sendModeSteer(upstream: WebSocketFrames, choice: QueuedCodexMode) {
        synchronized(ideaPromptDispatch) {
            if (ideaPromptDisconnected || connectionUpstream !== upstream) return
            val message = modeProtocol.prepareModeSteer(choice) ?: return
            if (message.stringAt("method") == "turn/interrupt") {
                modeProtocol.activeInterruptTarget()?.let(::dismissTurnReviews)
            }
            upstream.writeJson(message, masked = true)
        }
    }

    fun readTerminalEditorConfig(root: Path): CompletableFuture<JsonObject?> {
        val request = PendingEditorConfig(JsonPrimitive(EDITOR_CONFIG_PREFIX + UUID.randomUUID()), CompletableFuture())
        val upstream = connectionUpstream ?: return CompletableFuture.completedFuture(null)
        if (ideaPromptDisconnected || !pendingEditorConfig.compareAndSet(null, request)) {
            return CompletableFuture.completedFuture(null)
        }
        request.result.orTimeout(4, TimeUnit.SECONDS).whenComplete { _, _ ->
            pendingEditorConfig.compareAndSet(request, null)
        }
        try {
            executor.execute {
                if (ideaPromptDisconnected || connectionUpstream !== upstream || request.result.isDone) {
                    request.result.complete(null)
                    return@execute
                }
                try {
                    upstream.writeJson(buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("id", request.id)
                        put("method", "config/read")
                        put("params", buildJsonObject {
                            put("cwd", root.toString())
                            put("includeLayers", false)
                        })
                    }, masked = true)
                } catch (_: IOException) {
                    request.result.complete(null)
                }
            }
        } catch (_: RejectedExecutionException) {
            request.result.complete(null)
        }
        return request.result
    }

    fun submitIdeaPrompt(input: IdeaPromptInput, complete: (IdeaPromptResult) -> Unit) {
        try {
            executor.execute {
                val upstream = connectionUpstream
                if (ideaPromptDisconnected || upstream == null) {
                    complete(IdeaPromptResult.DISCONNECTED)
                    return@execute
                }
                val request = PendingIdeaPrompt(JsonPrimitive(input.requestId), complete)
                if (!pendingIdeaPrompt.compareAndSet(null, request)) {
                    complete(IdeaPromptResult.BUSY)
                    return@execute
                }
                try {
                    val deferred = synchronized(ideaPromptDispatch) {
                        if (ideaPromptDisconnected || connectionUpstream !== upstream) {
                            return@synchronized IdeaPromptResult.DISCONNECTED
                        }
                        val decision = modeProtocol.prepareIdeaPrompt(input)
                        val message = decision.replacement
                        when {
                            message != null -> {
                                upstream.writeJson(message, masked = true)
                                null
                            }
                            decision.error != null -> IdeaPromptResult.REJECTED
                            else -> IdeaPromptResult.BUSY
                        }
                    }
                    if (deferred != null) {
                        finishIdeaPrompt(request, deferred)
                        return@execute
                    }
                    CompletableFuture.delayedExecutor(20, TimeUnit.SECONDS).execute {
                        if (finishIdeaPrompt(request, IdeaPromptResult.DISCONNECTED)) {
                            failConnection(upstream, WebSocketProtocolException("IDEA prompt acknowledgement timed out"))
                        }
                    }
                } catch (error: Exception) {
                    finishIdeaPrompt(request, IdeaPromptResult.DISCONNECTED)
                    failConnection(upstream, error)
                }
            }
        } catch (_: RejectedExecutionException) {
            complete(IdeaPromptResult.DISCONNECTED)
        }
    }

    fun activeInterruptTarget(): TurnKey? = modeProtocol.activeInterruptTarget()

    fun interruptIdeaPrompt(key: TurnKey, revision: Long) {
        try {
            executor.execute {
                val upstream = connectionUpstream ?: return@execute
                if (ideaPromptDisconnected) return@execute
                try {
                    synchronized(ideaPromptDispatch) {
                        if (ideaPromptDisconnected || connectionUpstream !== upstream) return@synchronized
                        val request = modeProtocol.prepareIdeaInterrupt(key, revision) ?: return@synchronized
                        upstream.writeJson(request, masked = true)
                    }
                } catch (error: Exception) {
                    failConnection(upstream, error)
                }
            }
        } catch (_: RejectedExecutionException) {
            // The tab closed.
        }
    }

    private fun finishIdeaPrompt(request: PendingIdeaPrompt, result: IdeaPromptResult): Boolean {
        if (!pendingIdeaPrompt.compareAndSet(request, null)) return false
        request.complete(result)
        return true
    }

    private fun reportStartup(ready: Boolean) {
        onStartup?.let { observer ->
            if (startupReported.compareAndSet(false, true)) observer(ready)
        }
    }

    fun restartAppServer(dialog: String): CompletableFuture<Boolean> = synchronized(restartLock) {
        val marker = restartMarker ?: return@synchronized CompletableFuture.completedFuture(false)
        val previous = restarting
        if (closed.get() || !startupReported.get() || modeController.snapshot().threadId != dialog ||
            (previous != null && !previous.result.isDone)
        ) return@synchronized CompletableFuture.completedFuture(false)
        val attempt = AppServerRestart(dialog, CompletableFuture())
        restarting = attempt
        try {
            Files.createFile(marker)
        } catch (_: FileAlreadyExistsException) {
            // The supervisor still owns the previous request.
        } catch (error: IOException) {
            restarting = previous
            logger.warn("Could not request an App Server restart", error)
            return@synchronized CompletableFuture.completedFuture(false)
        }
        closeSockets()
        CompletableFuture.delayedExecutor(RECONNECT_FEEDBACK_SECONDS, TimeUnit.SECONDS).execute {
            attempt.result.complete(false)
        }
        attempt.result
    }

    private fun restoreConnection(attempt: AppServerRestart) = synchronized(restartLock) {
        if (closed.get() || restarting !== attempt) return@synchronized
        val snapshot = modeController.snapshot()
        if (snapshot.threadId == attempt.dialog && snapshot.canSubmit) {
            restarting = null
            attempt.result.complete(true)
            onReconnected()
        }
    }

    fun start(initialClientTimeoutMillis: Int = CONNECT_TIMEOUT_MILLIS) {
        gitStatusMcp?.start()
        executor.execute {
            try {
                do {
                    server.soTimeout = if (restarting == null) initialClientTimeoutMillis else 0
                    val client = server.accept()
                    try {
                        if (trackSocket(client)) runConnection(client, restarting)
                    } catch (error: Exception) {
                        if (!closed.get() && restarting == null) throw error
                    } finally {
                        releaseSocket(client)
                    }
                    synchronized(restartLock) {
                        restarting?.let { attempt ->
                            if (!closed.get()) resetConnection(attempt.dialog)
                        }
                    }
                } while (!closed.get() && restarting != null)
            } catch (error: Exception) {
                if (!closed.get()) recordFailure(error)
            } finally {
                if (!closed.get()) {
                    if (!upstreamReady.get()) markFailure()
                    reportStartup(false)
                }
                close()
            }
        }
    }

    private fun resetConnection(dialog: String) {
        modeProtocol.resetForReconnect(dialog)?.let(::cancelTurnReviews)
        handledRequests.clear()
        subagents.attach(null)
        pendingIdeaPrompt.getAndSet(null)?.complete?.invoke(IdeaPromptResult.DISCONNECTED)
        pendingEditorConfig.getAndSet(null)?.result?.complete(null)
        ideaPromptOffers?.clear()
    }

    private fun trackSocket(socket: Socket): Boolean = synchronized(sockets) {
        if (closed.get()) {
            runCatching { socket.close() }
            false
        } else {
            sockets.add(socket)
        }
    }

    private fun releaseSocket(socket: Socket) {
        synchronized(sockets) { sockets.remove(socket) }
        runCatching { socket.close() }
    }

    private fun closeSockets() {
        val toClose = synchronized(sockets) { sockets.toList().also { sockets.clear() } }
        toClose.forEach { runCatching { it.close() } }
    }

    private fun runConnection(client: Socket, attempt: AppServerRestart?) {
        client.soTimeout = CONNECT_TIMEOUT_MILLIS
        val clientInput = BufferedInputStream(client.getInputStream())
        val clientOutput = BufferedOutputStream(client.getOutputStream())
        val spoolDirectory = failureMarker.parent ?: Path.of(System.getProperty("java.io.tmpdir"))
        val clientFrames = WebSocketFrames(clientInput, clientOutput, spoolDirectory)
        val clientRequest = HttpUpgrade.read(clientInput)
        if (!clientRequest.startLine.startsWith("GET ") || !constantTimeEquals(clientRequest.headers["authorization"], "Bearer $relayToken")) return
        val clientKey = clientRequest.headers["sec-websocket-key"] ?: return
        if (!clientRequest.headers["upgrade"].equals("websocket", ignoreCase = true)) return
        if (restartMarker != null && Files.exists(restartMarker)) return

        val upstream = Socket()
        if (!trackSocket(upstream)) return
        try {
            upstream.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), appServerPort), CONNECT_TIMEOUT_MILLIS)
            upstream.soTimeout = CONNECT_TIMEOUT_MILLIS
            val upstreamInput = BufferedInputStream(upstream.getInputStream())
            val upstreamOutput = BufferedOutputStream(upstream.getOutputStream())
            val upstreamFrames = WebSocketFrames(upstreamInput, upstreamOutput, spoolDirectory)
            val upstreamKey = Base64.getEncoder().encodeToString(ByteArray(16).also(SecureRandom()::nextBytes))
            HttpUpgrade.request(upstreamOutput, appServerPort, upstreamKey, appServerToken)
            val upstreamResponse = HttpUpgrade.read(upstreamInput)
            if (!upstreamResponse.startLine.startsWith("HTTP/1.1 101") || upstreamResponse.headers["sec-websocket-accept"] != acceptKey(upstreamKey)) return
            HttpUpgrade.accept(clientOutput, clientKey)
            client.soTimeout = 0
            upstream.soTimeout = 0
            connectionUpstream = upstreamFrames
            upstreamReady.set(true)
            exchangeMessages(client, clientFrames, upstream, upstreamFrames, attempt)
        } finally {
            connectionUpstream = null
            releaseSocket(upstream)
        }
    }

    private fun exchangeMessages(
        client: Socket,
        clientFrames: WebSocketFrames,
        upstream: Socket,
        upstreamFrames: WebSocketFrames,
        attempt: AppServerRestart?,
    ) {
        val startup = if (onStartup != null && !startupReported.get()) {
            RelayStartupDeadline(
                scheduleTimeout = { task ->
                    AppExecutorUtil.getAppScheduledExecutorService()
                        .schedule(task, CONNECT_TIMEOUT_MILLIS.toLong(), TimeUnit.MILLISECONDS)
                },
                onTimeout = { upstream.close() },
            )
        } else null
        val clientExited = AtomicBoolean(false)
        val clientFailure = AtomicReference<Exception?>()
        val clientPump = executor.submit {
            try {
                pumpClient(clientFrames, upstreamFrames, startup) {
                    clientExited.set(true)
                    upstream.close()
                }
            } catch (error: Exception) {
                clientFailure.set(error)
                runCatching { upstream.close() }
            }
        }
        try {
            pumpUpstream(upstreamFrames, clientFrames, startup) {
                if (startup != null && !startupReported.get() &&
                    modeController.snapshot().threadId != null && startup.attached()
                ) {
                    reportStartup(true)
                }
                if (attempt != null && restarting === attempt) restoreConnection(attempt)
            }
            runCatching { clientPump.get(CLOSE_HANDSHAKE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS) }
        } catch (error: Exception) {
            if (startup?.expired == true) throw SocketTimeoutException("Codex did not complete startup")
            if (!clientExited.get() || error is WebSocketProtocolException) throw clientFailure.get() ?: error
        } finally {
            startup?.close()
            connectionUpstream = null
            runCatching { upstream.close() }
            runCatching { client.close() }
            // Drain the old client pump before resetting its pending RPCs and turn leases.
            clientPump.get()
        }
    }

    private fun pumpClient(
        client: WebSocketFrames,
        upstream: WebSocketFrames,
        startup: RelayStartupDeadline?,
        onExit: () -> Unit,
    ) {
        val fragments = FragmentedMessage(client.spoolDirectory)
        try {
            while (!closed.get()) {
                val frame = client.read()
                if (frame == null) {
                    if (fragments.incomplete) throw EOFException("remote TUI closed during a fragmented WebSocket message")
                    onExit()
                    return
                }
                when (frame.opcode) {
                    0x9 -> frame.use {
                        WebSocketFrame(true, 0xA, frame.payload.copy(125)).use { response ->
                            client.write(response, masked = false)
                        }
                    }
                    0x8 -> frame.use {
                        upstream.write(frame, masked = true)
                        return
                    }
                    0x0, 0x1, 0x2 -> fragments.accept(frame)?.use { message ->
                        if (message.opcode != 0x1) throw WebSocketProtocolException("remote TUI must use text JSON-RPC frames")
                        val pendingStartup = startup?.takeUnless { startupReported.get() }
                        if (ideaPromptOffers != null && JsonRpcMethodScanner.find(message.payload).changesCodexAccount()) {
                            synchronized(ideaPromptDispatch) { handleClientText(message, client, upstream, pendingStartup) }
                        } else {
                            handleClientText(message, client, upstream, pendingStartup)
                        }
                    }
                    0xA -> frame.use { upstream.write(frame, masked = true) }
                    else -> frame.close().also {
                        throw WebSocketProtocolException("unsupported remote TUI WebSocket opcode")
                    }
                }
            }
        } finally {
            fragments.close()
        }
    }

    private fun handleClientText(
        frame: WebSocketFrame,
        client: WebSocketFrames,
        upstream: WebSocketFrames,
        startup: RelayStartupDeadline?,
    ) {
        val id = JsonRpcMethodScanner.requestId(frame.payload)
        if (id?.let { it.isPrivateReadCallbackId() || it.isFileFeedbackId() || it.isIdeaPromptId() ||
                it.isIdeaInterruptId() || it.isModeSteerId() || it.isSubagentRequestId() || it.isEditorConfigId() } == true) return
        val decision = modeProtocol.clientMessage(frame.payload)
        if (decision.resetIdeaPromptOffers || JsonRpcMethodScanner.find(frame.payload).changesCodexAccount()) {
            ideaPromptOffers?.clear()
            commandResponse.clear()
        }
        decision.cancelledTurn?.let(::cancelTurnReviews)
        if (decision.error == null) {
            ideaPromptTranscript?.requested(frame.payload)
            if (startup != null && id != null) startup.requested(id, JsonRpcMethodScanner.find(frame.payload))
        }
        val plan = decision.planImplementation
        if (plan != null) {
            choosePlanMode({ !closed.get() && modeProtocol.isAwaitingPlanMode(plan) }) { mode ->
                completePlan(plan, mode, client, upstream)
            }
        } else if (!writeClientDecision(decision, client, upstream)) {
            upstream.write(frame, masked = true)
            if (ideaPromptOffers != null && id != null && JsonRpcMethodScanner.find(frame.payload) == null) {
                modeProtocol.terminalRequestAnswered(id)
            }
        }
    }

    private fun cancelTurnReviews(key: TurnKey) {
        ideaPromptOffers?.completed(key, false)
        dismissTurnReviews(key)
    }

    private fun dismissTurnReviews(key: TurnKey) {
        openDiffs.cancelTurn(key.threadId, key.turnId)
        gitReviews?.dismissInactive()
        privateReads?.dismissInactive()
        gitStatusMcp?.dismissInactive()
        fileChangeReviews?.dismissInactive()
    }

    private fun completePlan(plan: PlanImplementation, mode: CodexMode?, client: WebSocketFrames, upstream: WebSocketFrames) {
        try {
            executor.execute {
                if (closed.get() || connectionUpstream !== upstream) return@execute
                try {
                    val decision = modeProtocol.completePlanImplementation(plan, mode) ?: return@execute
                    writeClientDecision(decision, client, upstream)
                } catch (error: Exception) {
                    failConnection(upstream, error)
                }
            }
        } catch (_: RejectedExecutionException) {
            // Closing the relay invalidates any outstanding chooser.
        }
    }

    private fun writeClientDecision(decision: ClientModeMessage, client: WebSocketFrames, upstream: WebSocketFrames): Boolean {
        val response = decision.error ?: decision.localResponse
        when {
            response != null -> client.writeJson(response, masked = false)
            decision.replacement != null -> upstream.writeJson(decision.replacement, masked = true)
            else -> return false
        }
        return true
    }

    private fun pumpUpstream(
        upstream: WebSocketFrames,
        client: WebSocketFrames,
        startup: RelayStartupDeadline?,
        attached: () -> Unit,
    ) {
        val fragments = FragmentedMessage(upstream.spoolDirectory)
        try {
            while (!closed.get()) {
                val frame = upstream.read() ?: throw EOFException("app-server closed without a WebSocket close frame")
                when (frame.opcode) {
                    0x9 -> frame.use {
                        WebSocketFrame(true, 0xA, frame.payload.copy(125)).use { response ->
                            upstream.write(response, masked = true)
                        }
                    }
                    0x8 -> frame.use {
                        client.write(frame, masked = false)
                        return
                    }
                    0x0, 0x1, 0x2 -> fragments.accept(frame)?.use { message ->
                        if (message.opcode == 0x1) {
                            handleUpstreamText(message, upstream, client, startup?.takeUnless { startupReported.get() })
                            attached()
                        } else {
                            client.write(message, masked = false)
                        }
                    }
                    0xA -> frame.use { client.write(frame, masked = false) }
                    else -> frame.close().also {
                        throw WebSocketProtocolException("unsupported app-server WebSocket opcode")
                    }
                }
            }
        } finally {
            fragments.close()
        }
    }

    private fun handleUpstreamText(
        frame: WebSocketFrame,
        upstream: WebSocketFrames,
        client: WebSocketFrames,
        startup: RelayStartupDeadline?,
    ) {
        val method = JsonRpcMethodScanner.find(frame.payload)
        val responseId = if (method == null) JsonRpcMethodScanner.requestId(frame.payload) else null
        startup?.received(responseId, frame.payload)
        if (responseId?.isEditorConfigId() == true) {
            val request = pendingEditorConfig.get()
            if (request?.id == responseId) {
                request.result.complete(frame.payload.jsonObjectOrNull()?.objectAt("result")?.objectAt("config"))
            }
            return
        }
        if (responseId?.isSubagentRequestId() == true) {
            val result = frame.payload.jsonObjectOrNull()?.objectAt("result")
            subagents.reply(responseId, result).forEach { upstream.writeJson(it, masked = true) }
            return
        }
        if (responseId?.isIdeaInterruptId() == true) {
            val accepted = frame.payload.jsonObjectOrNull()?.objectAt("result") != null
            modeProtocol.ideaInterruptResponded(responseId, accepted)?.let(::cancelTurnReviews)
            return
        }
        if (fileChangeReviews != null && responseId?.isFileFeedbackId() == true) {
            fileChangeReviews.steerResponse(responseId, frame.payload.jsonObjectOrNull()) { upstream.writeJson(it, masked = true) }
            return
        }
        val previousThread = modeController.snapshot().threadId
        val decision = modeProtocol.serverMessage(frame.payload, method)
        if (!decision.stopRelay && (method == "turn/started" || responseId != null)) {
            modeController.queuedMode()?.let { sendModeSteer(upstream, it) }
        }
        if (previousThread != modeController.snapshot().threadId) {
            ideaPromptOffers?.clear()
            commandResponse.clear()
        }
        if (!decision.stopRelay) {
            if (responseId != null || method in SUBAGENT_THREAD_END_NOTIFICATIONS) {
                subagents.attach(modeController.snapshot().threadId, hydrate = decision.resumedThread)
                    ?.let { upstream.writeJson(it, masked = true) }
            }
            if (method != null && method in SUBAGENT_NOTIFICATIONS && frame.payload.size <= 1024 * 1024) {
                frame.payload.jsonObjectOrNull()?.objectAt("params")?.let { params ->
                    subagents.notification(method, params).forEach { upstream.writeJson(it, masked = true) }
                }
            }
        }
        if (decision.resetIdeaPromptOffers) ideaPromptOffers?.clear()
        observeResponse(method, frame.payload, decision.cancelledTurn)
        val ideaPromptResponse = responseId?.isIdeaPromptId() == true
        if (ideaPromptResponse) {
            val request = pendingIdeaPrompt.get()
            if (request != null && responseId == request.id) {
                val result = frame.payload.jsonObjectOrNull()?.objectAt("result")?.objectAt("turn")
                finishIdeaPrompt(request, if (result?.stringAt("id") != null && !decision.stopRelay) {
                    IdeaPromptResult.ACCEPTED
                } else {
                    IdeaPromptResult.REJECTED
                })
            }
        }
        fileChangeReviews?.observeItem(method, frame.payload)
        decision.cancelledTurn?.let(::dismissTurnReviews)
        decision.resolvedRequest?.let {
            openDiffs.withdraw(it)
            gitReviews?.dismissInactive()
            privateReads?.dismissInactive()
            fileChangeReviews?.dismissInactive()
            if (it.isPrivateReadCallbackId()) return
        }
        val privateModeResponse = responseId?.isModeSteerId() == true
        if (decision.error != null && !ideaPromptResponse && !privateModeResponse) client.writeJson(decision.error, masked = false)
        if (decision.stopRelay) throw WebSocketProtocolException("app server did not honor managed Codex modes")
        if (decision.error != null || ideaPromptResponse) return
        decision.upstreamRequest?.let { request ->
            if (method == "turn/started") client.write(frame, masked = false)
            if (decision.upstreamDelayMillis == 0L) {
                upstream.writeJson(request, masked = true)
            } else {
                CompletableFuture.delayedExecutor(decision.upstreamDelayMillis, TimeUnit.MILLISECONDS, executor).execute {
                    if (closed.get() || connectionUpstream !== upstream) return@execute
                    try {
                        upstream.writeJson(request, masked = true)
                    } catch (error: Exception) {
                        failConnection(upstream, error)
                    }
                }
            }
            return
        }
        decision.replacement?.let {
            client.writeJson(it, masked = false)
            return
        }
        if (privateModeResponse) return
        if (method == "item/tool/requestUserInput") {
            val message = frame.payload.jsonObjectOrNull()
            val params = message?.objectAt("params")
            val id = message?.get("id") as? JsonPrimitive
            if (id != null && id != JsonNull && params != null) {
                modeProtocol.terminalRequestForwarded(id, params.stringAt("threadId"), params.stringAt("turnId"))
            }
            if (message != null && params != null && params["isBlocking"] == JsonPrimitive(false)) {
                // Codex's terminal uses this flag to decide whether to auto-submit an empty answer.
                val blockingParams = JsonObject(params + ("isBlocking" to JsonPrimitive(true)))
                client.writeJson(JsonObject(message + ("params" to blockingParams)), masked = false)
                return
            }
        }
        if (method !in APPROVAL_REQUESTS && method != "item/tool/call") {
            when (val change = ideaPromptTranscript?.change(method, frame.payload)) {
                null -> client.write(frame, masked = false)
                IdeaPromptTranscript.Change.Drop -> Unit
                is IdeaPromptTranscript.Change.Replace -> {
                    WebSocketFrame(true, 0x1, change.message.spoolJson(failureMarker.parent)).use {
                        client.write(it, masked = false)
                    }
                }
            }
            return
        }
        val message = frame.payload.jsonObjectOrNull() ?: throw WebSocketProtocolException("malformed app-server approval or tool request")
        val id = message["id"] as? JsonPrimitive ?: throw WebSocketProtocolException("missing app-server approval or tool request id")
        val params = message.objectAt("params") ?: JsonObject(emptyMap())
        val tool = params.stringAt("tool")
        if (method == "item/tool/call" && tool in PRIVATE_READ_CALLBACK_TOOLS &&
            (params["namespace"] == null || params["namespace"] == JsonNull)) {
            if (privateReads == null || !id.isPrivateReadCallbackId()) {
                upstream.writeJson(dynamicToolResponse(id, false, "This read operation requires the private IDEA bridge."), masked = true)
            } else if (handledRequests.add(id)) {
                privateReads.handle(id, checkNotNull(tool), params, modeProtocol, { !closed.get() }) {
                    upstream.writeJson(it, masked = true)
                }
            }
            return
        }
        if (method == "item/tool/call" && tool != OpenDiffToolProtocol.TOOL_NAME && tool != ManualGitToolProtocol.TOOL_NAME) {
            client.write(frame, masked = false)
            return
        }
        if (!handledRequests.add(id)) return
        val threadId = params.stringAt("threadId")
        val turnId = params.stringAt("turnId")
        if (method != "item/tool/call") {
            if (!modeProtocol.mayForwardApproval(threadId, turnId)) {
                upstream.writeJson(declineApproval(checkNotNull(method), id), masked = true)
            } else if (method != FILE_CHANGE_APPROVAL || fileChangeReviews?.present(id, params, { action ->
                    dispatchFileChange(upstream, action)
                }) {
                    upstream.writeJson(it, masked = true)
                } != true) {
                modeProtocol.terminalRequestForwarded(id, threadId, turnId)
                client.write(frame, masked = false)
            }
            return
        }
        val lease = modeProtocol.beginReview(id, threadId, turnId)
        if (lease == null) {
            val code = if (tool == ManualGitToolProtocol.TOOL_NAME) "IDE_GIT_REJECTED" else "IDE_DIFF_REJECTED"
            upstream.writeJson(dynamicToolResponse(id, false, "$code: $tool is only available during an active Manual turn."), masked = true)
            return
        }
        val respond: (Boolean, String) -> Unit = { success, detail ->
            try {
                if (!closed.get() && lease.isActive) {
                    runCatching { upstream.writeJson(dynamicToolResponse(id, success, detail), masked = true) }
                }
            } finally {
                modeProtocol.endReview(id, lease)
            }
        }
        if (tool == ManualGitToolProtocol.TOOL_NAME) {
            if (gitReviews == null) respond(false, "IDE_GIT_REJECTED: Git review is unavailable in this tab.")
            else gitReviews.toolRequested(params, lease, { !closed.get() }, respond)
        } else {
            openDiffs.toolRequested(
                id,
                params,
                { !closed.get() && lease.isActive },
                { mutate -> lease.commitIfActive { !closed.get() && mutate() } },
                respond,
            )
        }
    }

    private fun dispatchFileChange(upstream: WebSocketFrames, action: () -> Unit) {
        try {
            executor.execute {
                if (closed.get() || connectionUpstream !== upstream) return@execute
                try {
                    action()
                } catch (error: Exception) {
                    failConnection(upstream, error)
                }
            }
        } catch (_: RejectedExecutionException) {
            // Closing the relay withdrew the pending approval.
        }
    }

    private fun WebSocketFrames.writeJson(message: JsonObject, masked: Boolean) {
        WebSocketFrame(true, 0x1, MemoryRelayPayload(message.toString().encodeToByteArray())).use {
            write(it, masked)
        }
    }

    private fun failConnection(upstream: WebSocketFrames, error: Exception) {
        synchronized(restartLock) {
            if (closed.get() || connectionUpstream !== upstream) return
            if (restarting != null) {
                closeSockets()
                return
            }
            recordFailure(error)
            close()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        restarting?.result?.complete(false)
        runCatching { server.close() }
        closeSockets()
        closeReviews()
        if (Thread.currentThread().name.startsWith(RELAY_THREAD_NAME)) {
            // The connection owner closes itself on a normal close frame or protocol fault.
            // Interrupting and awaiting this same worker produced the misleading 0.4.1
            // InterruptedException and can never complete until this method returns.
            executor.shutdown()
        } else {
            executor.shutdownNow()
            runCatching { executor.awaitTermination(1, TimeUnit.SECONDS) }
                .onFailure { Thread.currentThread().interrupt() }
        }
        onClosed()
    }

    private fun observeResponse(method: String?, payload: RelayPayload, completed: TurnKey?) {
        if (method == null || method !in OBSERVED_RESPONSE_EVENTS || payload.size > 256 * 1024) return
        val params = payload.jsonObjectOrNull()?.objectAt("params") ?: return
        val threadId = params.stringAt("threadId") ?: return
        val turn = params.objectAt("turn")
        val key = TurnKey(threadId, (turn?.stringAt("id") ?: params.stringAt("turnId")) ?: return)
        if (completed != key && modeProtocol.activeReadLease(key) == null) return
        commandResponse.observe(method, params, key)
        val offers = ideaPromptOffers ?: return
        when (method) {
            "turn/started" -> offers.started(key)
            "turn/completed" -> if (completed == key) offers.completed(key, turn?.stringAt("status") == "completed")
            "item/completed" -> {
                val item = params.objectAt("item") ?: return
                val phase = item.stringAt("phase")
                if (item.stringAt("type") == "agentMessage" && (phase == null || phase == "final_answer")) {
                    offers.message(key, item.stringAt("text").orEmpty())
                }
            }
        }
    }

    private data class AppServerRestart(val dialog: String, val result: CompletableFuture<Boolean>)

    private data class PendingIdeaPrompt(val id: JsonPrimitive, val complete: (IdeaPromptResult) -> Unit)

    private data class PendingEditorConfig(val id: JsonPrimitive, val result: CompletableFuture<JsonObject?>)

    private fun closeReviews() {
        removeModeQueueListener()
        modeProtocol.close()
        subagents.close()
        connectionUpstream = null
        pendingIdeaPrompt.getAndSet(null)?.complete?.invoke(IdeaPromptResult.DISCONNECTED)
        pendingEditorConfig.getAndSet(null)?.result?.complete(null)
        ideaPromptOffers?.clear()
        gitStatusMcp?.close()
        openDiffs.close()
        gitReviews?.dismissInactive()
        privateReads?.dismissInactive()
        fileChangeReviews?.dismissInactive()
        privateReads?.close()
    }

    private fun recordFailure(error: Throwable) {
        // Do not attach the throwable: parser exception messages may embed JSON-RPC content.
        logger.warn("Codex mode relay stopped before a clean close (${error.javaClass.simpleName})")
        runCatching { failureObserver(error) }
        markFailure()
    }

    private fun markFailure() {
        runCatching { Files.writeString(failureMarker, "Codex mode relay failed\n") }
    }

    private data class WebSocketFrame(
        val fin: Boolean,
        val opcode: Int,
        val payload: RelayPayload,
    ) : AutoCloseable {
        override fun close() = payload.close()
    }

    private class FragmentedMessage(private val spoolDirectory: Path) : AutoCloseable {
        private var opcode: Int? = null
        private var payload: RelayPayloadSpool? = null

        val incomplete get() = opcode != null

        fun accept(frame: WebSocketFrame): WebSocketFrame? {
            if (frame.opcode == 0x0) {
                val messageOpcode = opcode ?: throw WebSocketProtocolException("unexpected continuation frame")
                appendAndClose(frame)
                if (!frame.fin) return null
                val complete = WebSocketFrame(true, messageOpcode, payload!!.finish())
                opcode = null
                payload = null
                return complete
            }
            if (opcode != null) throw WebSocketProtocolException("new data frame before fragmented message completed")
            if (frame.fin) return frame
            opcode = frame.opcode
            payload = RelayPayloadSpool(spoolDirectory)
            appendAndClose(frame)
            return null
        }

        override fun close() {
            payload?.close()
            payload = null
            opcode = null
        }

        private fun appendAndClose(frame: WebSocketFrame) {
            frame.use {
                val output = payload ?: throw WebSocketProtocolException("missing fragmented message buffer")
                output.append(frame.payload)
            }
        }
    }

    private class WebSocketProtocolException(message: String) : IllegalStateException(message)

    /** Spool-backed RFC 6455 reader; payload size no longer determines JVM heap use. */
    private class WebSocketFrames(
        private val input: BufferedInputStream,
        private val output: BufferedOutputStream,
        val spoolDirectory: Path,
    ) {
        private val writeLock = Any()

        fun read(): WebSocketFrame? {
            val first = input.read()
            if (first < 0) return null
            val second = input.read()
            if (second < 0) throw EOFException("closed WebSocket frame header")
            if (first and 0x70 != 0) throw WebSocketProtocolException("unsupported WebSocket extension bits")
            val fin = first and 0x80 != 0
            val opcode = first and 0x0F
            if (opcode !in setOf(0x0, 0x1, 0x2, 0x8, 0x9, 0xA)) {
                throw WebSocketProtocolException("unsupported WebSocket opcode")
            }
            val length = when (val shortLength = second and 0x7F) {
                126 -> readUnsignedShort().toLong()
                127 -> readLong()
                else -> shortLength.toLong()
            }
            if (length < 0) throw WebSocketProtocolException("invalid WebSocket frame length")
            if (opcode >= 0x8 && (!fin || length > 125)) {
                throw WebSocketProtocolException("invalid WebSocket control frame")
            }
            val masked = second and 0x80 != 0
            val key = if (masked) readExact(4) else null
            val spool = RelayPayloadSpool(spoolDirectory)
            return try {
                val buffer = ByteArray(STREAM_BUFFER_BYTES)
                var remaining = length
                var payloadOffset = 0L
                while (remaining > 0) {
                    val requested = minOf(remaining, buffer.size.toLong()).toInt()
                    val count = input.read(buffer, 0, requested)
                    if (count < 0) throw EOFException("closed WebSocket frame payload")
                    if (key != null) {
                        repeat(count) { index ->
                            buffer[index] = (buffer[index].toInt() xor key[((payloadOffset + index) % 4).toInt()].toInt()).toByte()
                        }
                    }
                    spool.write(buffer, 0, count)
                    payloadOffset += count
                    remaining -= count
                }
                WebSocketFrame(fin, opcode, spool.finish())
            } catch (error: Exception) {
                spool.close()
                throw error
            }
        }

        fun write(frame: WebSocketFrame, masked: Boolean) = synchronized(writeLock) {
            val payload = frame.payload
            output.write((if (frame.fin) 0x80 else 0) or frame.opcode)
            when {
                payload.size < 126 -> output.write((if (masked) 0x80 else 0) or payload.size.toInt())
                payload.size <= 0xFFFF -> {
                    output.write((if (masked) 0x80 else 0) or 126)
                    output.write((payload.size ushr 8).toInt())
                    output.write(payload.size.toInt())
                }
                else -> {
                    output.write((if (masked) 0x80 else 0) or 127)
                    for (shift in 56 downTo 0 step 8) output.write((payload.size ushr shift).toInt())
                }
            }
            val key = if (masked) ByteArray(4).also(SecureRandom()::nextBytes).also(output::write) else null
            payload.openStream().use { stream ->
                val buffer = ByteArray(STREAM_BUFFER_BYTES)
                var written = 0L
                while (written < payload.size) {
                    val requested = minOf(payload.size - written, buffer.size.toLong()).toInt()
                    val count = stream.read(buffer, 0, requested)
                    if (count < 0) throw EOFException("payload ended before its declared size")
                    if (key != null) {
                        repeat(count) { index ->
                            buffer[index] = (buffer[index].toInt() xor key[((written + index) % 4).toInt()].toInt()).toByte()
                        }
                    }
                    output.write(buffer, 0, count)
                    written += count
                }
            }
            output.flush()
        }

        private fun readUnsignedShort(): Int {
            val high = input.read()
            val low = input.read()
            if (high < 0 || low < 0) throw EOFException("closed extended WebSocket frame length")
            return (high shl 8) or low
        }

        private fun readLong(): Long {
            val first = input.read()
            if (first < 0) throw EOFException("closed extended WebSocket frame length")
            if (first and 0x80 != 0) throw WebSocketProtocolException("invalid WebSocket frame length")
            return (1 until 8).fold(first.toLong()) { value, _ ->
                val next = input.read()
                if (next < 0) throw EOFException("closed extended WebSocket frame length")
                (value shl 8) or next.toLong()
            }
        }
        private fun readExact(length: Int): ByteArray {
            val result = ByteArray(length)
            var offset = 0
            while (offset < length) {
                val count = input.read(result, offset, length - offset)
                if (count < 0) throw IllegalStateException("closed WebSocket frame")
                offset += count
            }
            return result
        }
    }

    private data class Headers(val startLine: String, val headers: Map<String, String>)

    private object HttpUpgrade {
        fun read(input: BufferedInputStream): Headers {
            val bytes = ByteArrayOutputStream()
            var matched = 0
            while (bytes.size() < MAX_HEADERS_BYTES) {
                val value = input.read()
                if (value < 0) throw IllegalStateException("closed HTTP upgrade")
                bytes.write(value)
                matched = when {
                    matched == 0 && value == '\r'.code -> 1
                    matched == 1 && value == '\n'.code -> 2
                    matched == 2 && value == '\r'.code -> 3
                    matched == 3 && value == '\n'.code -> 4
                    value == '\r'.code -> 1
                    else -> 0
                }
                if (matched == 4) break
            }
            val lines = bytes.toString(Charsets.ISO_8859_1).split("\r\n")
            val headers = lines.drop(1).mapNotNull { line ->
                line.substringBefore(':', "").takeIf { it.isNotBlank() }?.lowercase()?.let { key -> key to line.substringAfter(':').trim() }
            }.toMap()
            return Headers(lines.firstOrNull().orEmpty(), headers)
        }

        fun accept(output: BufferedOutputStream, key: String) {
            output.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${acceptKey(key)}\r\n\r\n".encodeToByteArray())
            output.flush()
        }

        fun request(output: BufferedOutputStream, port: Int, key: String, token: String) {
            output.write("GET / HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\nAuthorization: Bearer $token\r\n\r\n".encodeToByteArray())
            output.flush()
        }
    }

    private companion object {
        val SUBAGENT_THREAD_END_NOTIFICATIONS = setOf("thread/closed", "thread/deleted", "thread/archived")
        val SUBAGENT_NOTIFICATIONS = SUBAGENT_THREAD_END_NOTIFICATIONS +
            setOf("thread/status/changed", "turn/completed", "item/started", "item/completed")
        val logger: Logger = Logger.getInstance(WebSocketRelay::class.java)
        const val RELAY_THREAD_NAME = "codex-native-approval-relay"
        val OBSERVED_RESPONSE_EVENTS = setOf("turn/started", "turn/completed", "item/started", "item/completed", "item/agentMessage/delta")
        const val RECONNECT_FEEDBACK_SECONDS = 20L
        const val CONNECT_TIMEOUT_MILLIS = 30_000
        const val CLOSE_HANDSHAKE_TIMEOUT_MILLIS = 1_000L
        const val FILE_FEEDBACK_TIMEOUT_SECONDS = 15L
        const val MAX_HEADERS_BYTES = 32 * 1024
        const val STREAM_BUFFER_BYTES = 64 * 1024
        val APPROVAL_REQUESTS = setOf(
            "item/commandExecution/requestApproval",
            FILE_CHANGE_APPROVAL,
            "item/permissions/requestApproval",
            "mcpServer/elicitation/request",
            "applyPatchApproval",
            "execCommandApproval",
        )

        fun acceptKey(key: String): String = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest("${key}258EAFA5-E914-47DA-95CA-C5AB0DC85B11".encodeToByteArray()),
        )

        fun constantTimeEquals(actual: String?, expected: String): Boolean = actual != null &&
            MessageDigest.isEqual(actual.encodeToByteArray(), expected.encodeToByteArray())

        private fun disabledOpenDiffCoordinator(): OpenDiffCoordinator = OpenDiffCoordinator(
            OpenDiffValidator(Path.of(".").toAbsolutePath(), object : OpenDiffSnapshotStore {
                override fun read(path: Path): String? = null
                override fun hasUnsavedDocument(path: Path): Boolean = false
            }),
            OpenDiffPresenter { _, complete -> complete(OpenDiffCompletion.Reject) },
            OpenDiffWriter { _, _ -> false },
        )
    }
}

internal fun declineApproval(method: String, id: JsonPrimitive): JsonObject = buildJsonObject {
    put("jsonrpc", "2.0")
    put("id", id)
    put("result", buildJsonObject {
        when (method) {
            "item/permissions/requestApproval" -> {
                put("permissions", JsonObject(emptyMap()))
                put("scope", "turn")
            }
            "mcpServer/elicitation/request" -> put("action", "decline")
            "applyPatchApproval", "execCommandApproval" -> put("decision", "abort")
            else -> put("decision", "decline")
        }
    })
}

internal fun dynamicToolResponse(
    id: kotlinx.serialization.json.JsonElement,
    success: Boolean,
    detail: String,
): JsonObject = buildJsonObject {
    put("jsonrpc", "2.0")
    put("id", id)
    put(
        "result",
        buildJsonObject {
            put("success", success)
            put(
                "contentItems",
                kotlinx.serialization.json.JsonArray(
                    listOf(buildJsonObject {
                        put("type", "inputText")
                        put("text", detail)
                    }),
                ),
            )
        },
    )
}

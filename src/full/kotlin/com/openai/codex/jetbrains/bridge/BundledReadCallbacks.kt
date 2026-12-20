package com.openai.codex.jetbrains.bridge

import com.intellij.openapi.project.Project
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Path
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal const val BUNDLED_READ_INSTRUCTIONS = "Use read_git_status for the current branch and worktree state. " +
    "Use read_gitlab for opened merge requests of the current branch or pass a GitLab MR URL for its details and unresolved discussions."

internal fun bundledReadCallbacks(
    project: Project,
    root: Path,
    tabName: String,
    composer: Path?,
): PrivateReadCallbacks? {
    if (composer == null) return null
    return BundledReadCallbacks(
        JetBrainsHttpsReadPresenter(project, tabName),
        JetBrainsHttpsReadPresenter(project, tabName, gitLab = true),
        IdeaGitReads(root)::read,
    )
}

internal class BundledReadCallbacks(
    private val httpsReads: HttpsReadPresenter?,
    private val gitLabConfirmations: HttpsReadPresenter?,
    private val gitRead: ((String, JsonObject, () -> Boolean) -> GitReadResult)?,
) : PrivateReadCallbacks {
    override val instructions: String = BUNDLED_READ_INSTRUCTIONS
    private val readTasks = ConcurrentHashMap<JsonPrimitive, PendingRead>()
    private val httpsExtractionExecutor = ThreadPoolExecutor(
        1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(4),
        { runnable -> Thread(runnable, "codex-https-document-reader").apply { isDaemon = true } },
    )
    private val gitReadExecutor = ThreadPoolExecutor(
        1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(4),
        { runnable -> Thread(runnable, "codex-idea-git-reader").apply { isDaemon = true } },
    )
    override fun handle(
        id: JsonPrimitive,
        tool: String,
        params: JsonObject,
        modeProtocol: CodexModeProtocol,
        relayOpen: () -> Boolean,
        send: (JsonObject) -> Unit,
    ) {
        val review = modeProtocol.beginTurnReview(id, params.stringAt("threadId"), params.stringAt("turnId"))
        if (review == null) {
            send(dynamicToolResponse(id, false, "This read operation requires an active AI Code turn."))
            return
        }
        val (mode, lease) = review
        val arguments = params.objectAt("arguments") ?: JsonObject(emptyMap())
        val pending = { relayOpen() && lease.isActive }
        val respond: (Boolean, String) -> Unit = { success, detail ->
            try {
                val claimed = lease.commitIfActive {
                    lease.cancel()
                    true
                }
                if (claimed && relayOpen()) {
                    runCatching { send(dynamicToolResponse(id, success, detail)) }
                }
            } finally {
                modeProtocol.endReview(id, lease)
            }
        }
        if (tool != HTTPS_CONFIRM_TOOL && tool != GITLAB_CONFIRM_TOOL) {
            val document = tool == HTTPS_EXTRACT_TOOL
            val worker = if (document) httpsExtractionExecutor else gitReadExecutor
            val task = FutureTask<Unit> {
                try {
                    if (pending()) {
                        if (document) {
                            val result = HttpsDocumentExtractor.extract(arguments)
                            respond(result.success, result.detail)
                        } else {
                            val result = gitRead?.invoke(tool, arguments, pending)
                                ?: GitReadResult(false, "Git and GitLab reading are unavailable in this IDEA tab.")
                            respond(result.success, result.detail)
                        }
                    }
                } catch (_: CancellationException) {
                    respond(false, "The read operation was cancelled.")
                } catch (_: Exception) {
                    respond(false, if (document) "The HTTPS document could not be decoded." else "The Git or GitLab data could not be read.")
                } finally {
                    readTasks.remove(id)
                }
            }
            readTasks[id] = PendingRead(lease, task, worker)
            try {
                if (pending()) worker.execute(task) else dismissInactive()
            } catch (_: RejectedExecutionException) {
                readTasks.remove(id)
                respond(false, "The IDEA reader is busy. Try again after pending reads finish.")
            }
            return
        }
        val presenter = if (tool == GITLAB_CONFIRM_TOOL) gitLabConfirmations else httpsReads
        val resource = if (tool == GITLAB_CONFIRM_TOOL) "GitLab" else "HTTPS"
        val address = arguments.stringAt("url")?.let(::httpsAddressForDisplay)
        val challenge = arguments.stringAt("challenge")?.takeIf { it.length <= 128 }
        if (address == null || challenge == null) {
            respond(false, "Invalid ${resource} confirmation request.")
            return
        }
        val approve: (Boolean) -> Unit = { accepted ->
            val detail = if (accepted) "IDE_HTTPS_APPROVED:$challenge" else "The user cancelled ${resource} confirmation in IDEA."
            respond(accepted, detail)
        }
        when {
            mode == CodexMode.AUTO -> approve(true)
            presenter == null -> respond(false, "${resource} confirmation is unavailable in this IDEA tab.")
            else -> presenter.present(address, pending, approve)
        }
    }

    override fun dismissInactive() {
        httpsReads?.dismissInactive()
        gitLabConfirmations?.dismissInactive()
        for ((id, read) in readTasks) {
            if (!read.lease.isActive && readTasks.remove(id, read)) {
                read.task.cancel(true)
                read.executor.remove(read.task)
            }
        }
    }

    private data class PendingRead(val lease: ReviewLease, val task: FutureTask<Unit>, val executor: ThreadPoolExecutor)

    override fun close() {
        httpsExtractionExecutor.shutdownNow()
        gitReadExecutor.shutdownNow()
    }
}

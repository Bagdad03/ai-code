package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal const val FILE_CHANGE_APPROVAL = "item/fileChange/requestApproval"
private const val STEER_ID_PREFIX = "ai-code-file-feedback:"
private const val MAX_PREVIEW_BYTES = 256 * 1024L
internal const val MAX_FILE_CHANGE_FEEDBACK_LENGTH = 16_384

internal fun JsonPrimitive.isFileFeedbackId(): Boolean = isString && content.startsWith(STEER_ID_PREFIX)

internal data class FileChangeReview(val preview: String, val reason: String?, val grantRoot: String?)

internal sealed interface FileChangeDecision {
    data object Apply : FileChangeDecision
    data object ApplyForSession : FileChangeDecision
    data object Reject : FileChangeDecision
    data class Feedback(val comment: String) : FileChangeDecision
}

internal fun interface FileChangeReviewPresenter {
    fun present(review: FileChangeReview, isPending: () -> Boolean, complete: (FileChangeDecision) -> Unit)
    fun dismissInactive() = Unit
    fun feedbackUnconfirmed(comment: String) = Unit
}

/** Owns native file-change approvals that this relay displays in IDEA. */
internal class FileChangeReviews(
    private val presenter: FileChangeReviewPresenter,
    private val modes: CodexModeProtocol,
    private val scheduleSteerTimeout: (() -> Unit) -> Unit,
) {
    private data class PatchKey(val turn: TurnKey, val item: String)
    private data class Approval(val id: JsonPrimitive, val turn: TurnKey, val lease: ReviewLease)
    private data class PendingSteer(val approval: Approval, val comment: String)

    // The preview cache is owned by the upstream pump.
    private val previews = LinkedHashMap<PatchKey, String>()
    private val steers = ConcurrentHashMap<JsonPrimitive, PendingSteer>()

    fun observeItem(method: String?, payload: RelayPayload) {
        // Streaming patch updates can contain partial edits. Review only the
        // canonical file-change item that the server emits before approval.
        if (method != "item/started" && method != "item/completed") return
        if (payload.size > MAX_PREVIEW_BYTES) {
            previews.clear()
            return
        }
        val params = payload.jsonObjectOrNull()?.objectAt("params") ?: return
        val turn = params.fileChangeTurn() ?: return
        if (!modes.mayForwardApproval(turn.threadId, turn.turnId)) return
        val item = params.objectAt("item")?.takeIf { it.stringAt("type") == "fileChange" } ?: return
        val key = PatchKey(turn, item.stringAt("id") ?: return)
        previews.remove(key)
        if (method == "item/completed") return
        val changes = item["changes"] as? JsonArray ?: return
        val preview = renderFileChanges(changes) ?: return
        if (previews.size >= 8) previews.remove(previews.keys.first())
        previews[key] = preview
    }

    fun present(
        id: JsonPrimitive,
        params: JsonObject,
        dispatch: (() -> Unit) -> Unit,
        send: (JsonObject) -> Unit,
    ): Boolean {
        val turn = params.fileChangeTurn() ?: return false
        val item = params.stringAt("itemId") ?: return false
        val preview = previews[PatchKey(turn, item)] ?: return false
        val lease = modes.beginFileChangeReview(id, turn) ?: return false
        val approval = Approval(id, turn, lease)
        val answered = AtomicBoolean(false)
        val review = FileChangeReview(preview, params.stringAt("reason"), params.stringAt("grantRoot")?.previewPath())
        presenter.present(review, { lease.isActive }) { decision ->
            if (answered.compareAndSet(false, true)) dispatch {
                when (decision) {
                    FileChangeDecision.Apply -> finish(approval, "accept", send)
                    FileChangeDecision.ApplyForSession -> finish(approval, "acceptForSession", send)
                    FileChangeDecision.Reject -> finish(approval, "cancel", send)
                    is FileChangeDecision.Feedback -> sendFeedback(approval, decision.comment.trim(), dispatch, send)
                }
            }
        }
        return true
    }

    private fun sendFeedback(
        approval: Approval,
        comment: String,
        dispatch: (() -> Unit) -> Unit,
        send: (JsonObject) -> Unit,
    ) {
        if (comment.isEmpty() || comment.length > MAX_FILE_CHANGE_FEEDBACK_LENGTH) {
            finish(approval, "cancel", send)
            presenter.feedbackUnconfirmed(comment)
            return
        }

        val steerId = JsonPrimitive(STEER_ID_PREFIX + UUID.randomUUID())
        // Put feedback into the active turn while the model is still waiting for the tool result.
        val sent = approval.lease.commitIfActive {
            steers[steerId] = PendingSteer(approval, comment)
            send(steerFileChangeFeedback(steerId, approval.turn, comment))
            true
        }
        if (sent) {
            scheduleSteerTimeout {
                if (steers.containsKey(steerId)) dispatch { steerResponse(steerId, null, send) }
            }
        } else {
            presenter.feedbackUnconfirmed(comment)
        }
    }

    fun steerResponse(id: JsonPrimitive, response: JsonObject?, send: (JsonObject) -> Unit) {
        val pending = steers.remove(id) ?: return
        val error = response?.get("error")
        val confirmed = (error == null || error == JsonNull) &&
            response?.objectAt("result")?.stringAt("turnId") == pending.approval.turn.turnId
        val replied = finish(pending.approval, if (confirmed) "decline" else "cancel", send)
        if (!confirmed || !replied) presenter.feedbackUnconfirmed(pending.comment)
    }

    fun dismissInactive() {
        for ((id, pending) in steers) {
            if (!pending.approval.lease.isActive && steers.remove(id, pending)) {
                presenter.feedbackUnconfirmed(pending.comment)
            }
        }
        presenter.dismissInactive()
    }

    private fun finish(approval: Approval, decision: String, send: (JsonObject) -> Unit): Boolean {
        return try {
            approval.lease.commitIfActive {
                send(fileChangeApprovalResponse(approval.id, decision))
                true
            }
        } finally {
            modes.endReview(approval.id, approval.lease)
        }
    }

    private fun JsonObject.fileChangeTurn(): TurnKey? {
        val thread = stringAt("threadId") ?: return null
        return TurnKey(thread, stringAt("turnId") ?: return null)
    }

    private fun renderFileChanges(changes: JsonArray): String? {
        if (changes.isEmpty()) return null
        val result = StringBuilder()
        for (element in changes) {
            val change = element as? JsonObject ?: return null
            val path = change.stringAt("path") ?: return null
            val kind = change.objectAt("kind") ?: return null
            val action = when (kind.stringAt("type")) {
                "add" -> "Add"
                "delete" -> "Delete"
                "update" -> "Update"
                else -> return null
            }
            val diff = (change["diff"] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content ?: return null
            if (result.isNotEmpty()) result.append("\n\n")
            result.append(action).append(" ").append(path.previewPath())
            kind.stringAt("move_path")?.let { result.append(" to ").append(it.previewPath()) }
            result.append("\n").append(diff)
        }
        return result.toString()
    }

    private fun String.previewPath(): String = replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t")
}

private fun fileChangeApprovalResponse(id: JsonPrimitive, decision: String): JsonObject = buildJsonObject {
    put("jsonrpc", "2.0")
    put("id", id)
    put("result", buildJsonObject { put("decision", decision) })
}

private fun steerFileChangeFeedback(id: JsonPrimitive, turn: TurnKey, comment: String): JsonObject = buildJsonObject {
    put("jsonrpc", "2.0")
    put("id", id)
    put("method", "turn/steer")
    put("params", buildJsonObject {
        put("threadId", turn.threadId)
        put("expectedTurnId", turn.turnId)
        put("input", JsonArray(listOf(buildJsonObject {
            put("type", "text")
            put("text", "I reject the proposed file changes. Revise the diff using this feedback and ask for approval again:\n$comment")
            put("text_elements", JsonArray(emptyList()))
        })))
    })
}

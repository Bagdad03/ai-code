package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Path
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

internal sealed interface ManualGitRequest {
    data class Commit(val files: List<String>, val message: String) : ManualGitRequest
    data object Push : ManualGitRequest
}

internal object ManualGitToolProtocol {
    const val TOOL_NAME = "manualGit"
    const val INSTRUCTIONS = "use manualGit to request a commit of files applied through openDiff in this dialog, " +
        "or to push the current branch to its existing upstream. Make separate calls for commit and push. " +
        "IDEA asks for confirmation of each operation. Stop if the user declines."

    val toolDefinition = buildJsonObject {
        put("type", "function")
        put("name", TOOL_NAME)
        put("description", "Request one Git operation for the current IDEA project while in Manual. " +
            "For commit, specify the project-relative files approved through openDiff and the exact message. " +
            "For push, omit files and message. IDEA chooses the current branch's configured upstream and asks for confirmation.")
        put("inputSchema", buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            put("required", JsonArray(listOf(JsonPrimitive("operation"))))
            put("properties", buildJsonObject {
                put("operation", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf(JsonPrimitive("commit"), JsonPrimitive("push"))))
                })
                put("files", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                })
                put("message", buildJsonObject { put("type", "string") })
            })
        })
    }

    fun parse(params: JsonObject): ManualGitRequest? {
        if (params.stringAt("tool") != TOOL_NAME || params["namespace"]?.let { it != JsonNull } == true) return null
        val args = params.objectAt("arguments") ?: return null
        return when (args.stringAt("operation")) {
            "commit" -> {
                if (args.keys != setOf("operation", "files", "message")) return null
                val files = (args["files"] as? JsonArray)?.map {
                    (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
                        ?.takeIf { path -> path.isNotBlank() && path.none(Char::isISOControl) } ?: return null
                } ?: return null
                if (files.isEmpty() || files.toSet().size != files.size) return null
                val message = args.stringAt("message")?.replace("\r\n", "\n") ?: return null
                if (message.any { it.isISOControl() && it !in "\n\t" }) return null
                ManualGitRequest.Commit(files, if (message.endsWith('\n')) message else "$message\n")
            }
            "push" -> ManualGitRequest.Push.takeIf { args.keys == setOf("operation") }
            else -> null
        }
    }
}

internal fun interface GitReviewPresenter {
    fun present(confirmation: GitConfirmation, isPending: () -> Boolean, complete: (Boolean) -> Unit)

    fun dismissInactive() {}
}

internal class ManualGitCoordinator(
    workspace: Path,
    private val presenter: GitReviewPresenter,
    private val executor: Executor,
    flushAppliedFile: (Path) -> Unit = {},
) {
    private val git = ManualGit(workspace, flushAppliedFile)
    private val busy = AtomicBoolean(false)

    fun rememberApplied(threadId: String, path: Path, content: String) = git.rememberApplied(threadId, path, content)

    fun toolRequested(
        params: JsonObject,
        lease: ReviewLease,
        isOpen: () -> Boolean = { true },
        respond: (Boolean, String) -> Unit,
    ) {
        val threadId = params.stringAt("threadId")
        val request = ManualGitToolProtocol.parse(params)
        if (threadId == null || request == null) {
            respond(false, "IDE_GIT_REJECTED: invalid commit or push request.")
            return
        }
        if (!busy.compareAndSet(false, true)) {
            respond(false, "IDE_GIT_REJECTED: wait for the pending Git operation.")
            return
        }
        val completed = AtomicBoolean(false)
        fun finish(success: Boolean, detail: String) {
            if (!completed.compareAndSet(false, true)) return
            busy.set(false)
            if (lease.isActive && isOpen()) respond(success, detail)
        }
        fun failure(error: Throwable) {
            val detail = (error as? ManualGitException)?.message ?: "IDEA could not complete the Git operation."
            finish(false, "IDE_GIT_REJECTED: $detail")
        }
        val answered = AtomicBoolean(false)
        runCatching {
            executor.execute {
                if (!lease.isActive || !isOpen()) {
                    finish(false, "")
                    return@execute
                }
                runCatching {
                    val operation = git.prepare(threadId, request)
                    presenter.present(operation.confirmation, { lease.isActive && isOpen() && !completed.get() }) { approved ->
                        if (!answered.compareAndSet(false, true)) return@present
                        if (!approved) {
                            finish(false, "IDE_GIT_REJECTED: user canceled the operation.")
                        } else {
                            runCatching {
                                executor.execute operation@{
                                    // A revoked turn cannot start a Git operation. A started operation
                                    // owns its Git transaction until it has a result.
                                    if (!lease.commitIfActive(isOpen)) {
                                        finish(false, "")
                                        return@operation
                                    }
                                    runCatching(operation.execute)
                                        .onSuccess { finish(true, "IDE_GIT_COMPLETED: $it") }
                                        .onFailure(::failure)
                                }
                            }.onFailure(::failure)
                        }
                    }
                }.onFailure(::failure)
            }
        }.onFailure(::failure)
    }

    fun dismissInactive() = presenter.dismissInactive()
}

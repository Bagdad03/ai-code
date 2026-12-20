// Modified for AI Code from Codex CLI Companion by lawlielt.

package com.openai.codex.jetbrains.bridge

import com.intellij.diff.comparison.ComparisonManager
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.nio.charset.Charset
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** The small, session-scoped dynamic-tool contract injected into Codex. */
internal object OpenDiffToolProtocol {
    const val TOOL_NAME = "openDiff"
    private const val OPERATION = "operation"
    private const val OLD_PATH = "oldPath"
    private const val NEW_PATH = "newPath"
    private const val CONTENT = "content"
    private const val PREIMAGE = "preimage"
    private val requiredKeys = setOf(OPERATION, OLD_PATH, NEW_PATH, CONTENT, PREIMAGE)

    val toolDefinition: JsonObject = JsonObject(
        mapOf(
            "type" to JsonPrimitive("function"),
            "name" to JsonPrimitive(TOOL_NAME),
            "description" to JsonPrimitive(
                "Only call this tool in the active AI Code Manual mode. " +
                    "For update or add, propose one UTF text file and use the same oldPath and newPath. " +
                    "For add, use an empty preimage. For renameJavaClass, send the original Java file in oldPath, " +
                    "the renamed Java file in the same project directory in newPath, its exact original text in preimage, " +
                    "and empty content. IDEA prepares the class, constructors and usages for one editable review.",
            ),
            "inputSchema" to JsonObject(
                mapOf(
                    "type" to JsonPrimitive("object"),
                    "additionalProperties" to JsonPrimitive(false),
                    "properties" to JsonObject(
                        mapOf(
                            OPERATION to enumSchema("update", "add", "renameJavaClass"),
                            OLD_PATH to stringSchema(1),
                            NEW_PATH to stringSchema(1),
                            CONTENT to stringSchema(),
                            PREIMAGE to stringSchema(),
                        ),
                    ),
                    "required" to kotlinx.serialization.json.JsonArray(requiredKeys.sorted().map(::JsonPrimitive)),
                ),
            ),
        ),
    )

    private val currentSchema = toolDefinition["inputSchema"] as JsonObject
    private val properties = currentSchema.objectAt("properties").orEmpty()
    private val legacySchema = JsonObject(currentSchema + ("properties" to JsonObject(
        properties + (OPERATION to enumSchema("update", "add")),
    )))

    fun supportsSavedSchema(schema: JsonElement?): Boolean = schema == currentSchema || schema == legacySchema

    fun parse(params: JsonObject): OpenDiffRequest? {
        if (params.string("tool") != TOOL_NAME) return null
        val arguments = params["arguments"] as? JsonObject ?: return null
        if (arguments.keys != requiredKeys) return null
        val operation = arguments.string(OPERATION) ?: return null
        val parsedOperation = OpenDiffOperation.entries.firstOrNull { it.wireName == operation && it.isSupported } ?: return null
        val oldPath = arguments.string(OLD_PATH)?.takeIf(String::isNotBlank) ?: return null
        val newPath = arguments.string(NEW_PATH)?.takeIf(String::isNotBlank) ?: return null
        val content = arguments.string(CONTENT) ?: return null
        if (parsedOperation == OpenDiffOperation.RENAME_JAVA_CLASS && content.isNotEmpty()) return null
        val preimage = arguments.string(PREIMAGE) ?: return null
        val callId = params.string("callId") ?: return null
        val threadId = params.string("threadId") ?: return null
        val turnId = params.string("turnId") ?: return null
        return OpenDiffRequest(
            callId = callId,
            threadId = threadId,
            turnId = turnId,
            operation = parsedOperation,
            oldPath = oldPath,
            newPath = newPath,
            content = content,
            preimage = preimage,
        )
    }

    private fun enumSchema(vararg values: String): JsonObject = JsonObject(
        mapOf("type" to JsonPrimitive("string"), "enum" to kotlinx.serialization.json.JsonArray(values.map(::JsonPrimitive))),
    )

    private fun stringSchema(minLength: Int? = null): JsonObject = JsonObject(
        buildMap {
            put("type", JsonPrimitive("string"))
            minLength?.let { put("minLength", JsonPrimitive(it)) }
        },
    )

    private fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)
        ?.takeIf(JsonPrimitive::isString)
        ?.contentOrNull
}

internal enum class OpenDiffOperation(val wireName: String) {
    UPDATE("update"),
    ADD("add"),
    RENAME_JAVA_CLASS("renameJavaClass"),
    DELETE("delete"),
    MOVE("move");

    val isSupported: Boolean get() = this == UPDATE || this == ADD || this == RENAME_JAVA_CLASS
}

internal data class OpenDiffRequest(
    val callId: String,
    val threadId: String,
    val turnId: String,
    val operation: OpenDiffOperation,
    val oldPath: String,
    val newPath: String,
    val content: String,
    val preimage: String,
)

internal data class PreparedOpenDiff(
    val request: OpenDiffRequest,
    val source: Path,
    val target: Path,
    val currentContent: String,
    val reviewBase: String = currentContent,
    val proposedContent: String = normalizeOpenDiffText(request.content),
    val sourceSnapshot: OpenDiffSourceSnapshot = OpenDiffSourceSnapshot(currentContent),
)

internal data class OpenDiffDiskFormat(val charset: Charset, val bom: List<Byte>, val lineSeparator: String?)

internal data class OpenDiffSourceSnapshot(
    val content: String,
    val diskContent: String = content,
    val unsaved: Boolean = false,
    val diskFormat: OpenDiffDiskFormat? = null,
    val backingFileChanged: Boolean = false,
)

internal interface OpenDiffSnapshotStore {
    fun read(path: Path): String?
    fun hasUnsavedDocument(path: Path): Boolean = false

    fun readSnapshot(path: Path): OpenDiffSourceSnapshot? = read(path)?.let {
        OpenDiffSourceSnapshot(it, unsaved = hasUnsavedDocument(path))
    }
}

internal class OpenDiffValidator(
    private val projectRoot: Path,
    private val snapshots: OpenDiffSnapshotStore,
    private val comparisonManager: () -> ComparisonManager = ComparisonManager::getInstance,
) {
    fun prepare(request: OpenDiffRequest): PreparedOpenDiff? = runCatching {
        if (request.operation !in setOf(OpenDiffOperation.UPDATE, OpenDiffOperation.ADD) ||
            !isOpenDiffText(request.content) || !isOpenDiffText(request.preimage)) return null
        val source = resolve(request.oldPath, request.operation) ?: return null
        val target = resolve(request.newPath, request.operation) ?: return null
        if (source != target) return null
        if (request.operation == OpenDiffOperation.ADD && request.preimage.isNotEmpty()) return null
        val current = read(source, request.operation) ?: return null
        val suppliedBase = normalizeOpenDiffText(request.preimage)
        val includesBom = suppliedBase != current.content && suppliedBase.startsWith('\uFEFF') &&
            current.diskFormat?.bom?.isNotEmpty() == true
        val base = if (includesBom) suppliedBase.removePrefix("\uFEFF") else suppliedBase
        val proposed = normalizeOpenDiffText(if (includesBom) request.content.removePrefix("\uFEFF") else request.content)
        val rebased = if (current.backingFileChanged) null else merge(base, current.content, proposed)
        PreparedOpenDiff(
            request, source, target, current.content,
            reviewBase = if (rebased == null) base else current.content,
            proposedContent = rebased ?: proposed,
            sourceSnapshot = current,
        )
    }.getOrNull()

    fun merge(base: String, live: String, proposed: String): String? =
        mergeOpenDiffLines(base, live, proposed, comparisonManager)

    fun current(prepared: PreparedOpenDiff): OpenDiffSourceSnapshot? = runCatching {
        val operation = prepared.request.operation
        if (resolve(prepared.request.oldPath, operation) != prepared.source ||
            resolve(prepared.request.newPath, operation) != prepared.target
        ) return null
        read(prepared.source, operation)
    }.getOrNull()

    private fun read(path: Path, operation: OpenDiffOperation): OpenDiffSourceSnapshot? {
        if (operation == OpenDiffOperation.ADD) {
            return OpenDiffSourceSnapshot("").takeIf { Files.notExists(path, NOFOLLOW_LINKS) && !snapshots.hasUnsavedDocument(path) }
        }
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
        val snapshot = snapshots.readSnapshot(path) ?: return null
        if (!isOpenDiffText(snapshot.content) || !isOpenDiffText(snapshot.diskContent)) return null
        return snapshot.copy(content = normalizeOpenDiffText(snapshot.content))
    }

    fun resolve(value: String, operation: OpenDiffOperation): Path? {
        val input = Path.of(value)
        val windows = FileSystems.getDefault().separator == "\\"
        if ((input.root != null && !input.isAbsolute) || input.any { it.toString() == ".." }) return null
        if (windows && input.any { invalidWindowsName(it.toString()) }) return null
        val root = projectRoot.toRealPath()
        val candidate = root.resolve(input).normalize()
        if (candidate.isGitMetadata(root)) return null
        val canonical = when (operation) {
            OpenDiffOperation.UPDATE -> candidate.toRealPath()
            OpenDiffOperation.ADD -> {
                if (!Files.notExists(candidate, NOFOLLOW_LINKS)) return null
                val ancestor = nearestExistingOpenDiffParent(candidate) ?: return null
                val realDirectory = ancestor.toRealPath().takeIf { Files.isDirectory(it, NOFOLLOW_LINKS) } ?: return null
                realDirectory.resolve(ancestor.relativize(candidate))
            }
            else -> return null
        }
        return canonical.takeIf { (input.isAbsolute || it.startsWith(root)) && !it.isGitMetadata(root) }
    }

    private fun Path.isGitMetadata(root: Path): Boolean {
        if (any { it.toString().equals(".git", ignoreCase = true) }) return true
        // Owners of a separate Git directory can live elsewhere in the project.
        if (generateSequence(parent, Path::getParent).any { directory ->
                Files.isRegularFile(directory.resolve("HEAD")) &&
                    (Files.isRegularFile(directory.resolve("commondir")) ||
                        (Files.isDirectory(directory.resolve("objects")) && Files.isDirectory(directory.resolve("refs"))))
            }
        ) return true
        // Protect a linked worktree's data even when it uses a nonstandard common directory.
        return generateSequence(root, Path::getParent).any { directory ->
            val marker = directory.resolve(".git")
            if (Files.isSymbolicLink(marker)) return@any startsWith(marker.toRealPath())
            if (!Files.isRegularFile(marker, NOFOLLOW_LINKS)) return@any false
            val pointer = Files.newBufferedReader(marker).use { it.readLine() }.orEmpty()
            if (!pointer.startsWith("gitdir: ")) return@any false
            val gitDir = directory.resolve(pointer.removePrefix("gitdir: ")).toRealPath()
            val common = gitDir.resolve("commondir")
            startsWith(gitDir) || (Files.isRegularFile(common, NOFOLLOW_LINKS) &&
                startsWith(gitDir.resolve(Files.readString(common).trimEnd()).toRealPath()))
        }
    }

    private fun invalidWindowsName(name: String): Boolean =
        name != "." && (name.endsWith('.') || name.endsWith(' ') || windowsDeviceName.matches(name.substringBefore('.')))

    private companion object {
        val windowsDeviceName = Regex("CON|PRN|AUX|NUL|COM[1-9\u00B9\u00B2\u00B3]|LPT[1-9\u00B9\u00B2\u00B3]", RegexOption.IGNORE_CASE)
    }
}

// A dangling symlink or inaccessible path must be validated, never treated as missing.
internal fun nearestExistingOpenDiffParent(target: Path): Path? =
    generateSequence(target.parent, Path::getParent).firstOrNull { !Files.notExists(it, NOFOLLOW_LINKS) }

internal sealed interface OpenDiffCompletion {
    data class Apply(val reviewerContent: String) : OpenDiffCompletion
    data class RejectWithFeedback(val comment: String) : OpenDiffCompletion
    data object Reject : OpenDiffCompletion
}

internal fun interface OpenDiffPresenter {
    /** Close must complete as [OpenDiffCompletion.Reject]; the callback is single-use. */
    fun present(proposal: PreparedOpenDiff, complete: (OpenDiffCompletion) -> Unit)

    fun present(proposal: PreparedOpenDiff, isActive: () -> Boolean, complete: (OpenDiffCompletion) -> Unit) {
        if (isActive()) present(proposal, complete)
    }

    fun merge(conflict: OpenDiffConflict, isActive: () -> Boolean, complete: (String?) -> Unit) = complete(null)

    fun dismiss(request: OpenDiffRequest) {}

    /** Releases outstanding native review surfaces during project/session disposal. */
    fun close() {}
}

internal fun interface OpenDiffWriter {
    /** Commits the reviewer-edited after-content through JetBrains APIs before returning. */
    fun apply(proposal: PreparedOpenDiff, reviewerContent: String): Boolean

    /** Runs the final validation and mutation under one coordinator gate inside the IDE write command. */
    fun applyChecked(proposal: PreparedOpenDiff, reviewerContent: String, commit: (() -> Boolean) -> Boolean): Boolean =
        commit { apply(proposal, reviewerContent) }
}

internal data class OpenDiffConflict(
    val proposal: PreparedOpenDiff,
    val live: OpenDiffSourceSnapshot,
    val reviewerContent: String,
)

/** Correlates dynamic calls and guarantees that each upstream request receives one result. */
internal class OpenDiffCoordinator(
    private val validator: OpenDiffValidator,
    private val presenter: OpenDiffPresenter,
    private val writer: OpenDiffWriter,
    private val onApplied: (String, Path, String) -> Unit = { _, _, _ -> },
    private val javaRenames: JavaRenameReview? = null,
) {
    private val active = mutableMapOf<String, ActiveRequest>()
    private val handledRequestIds = mutableSetOf<String>()
    private val seenCallIds = mutableSetOf<String>()
    private val canceledTurns = mutableSetOf<Pair<String, String>>()
    private var closed = false

    fun toolRequested(requestId: JsonElement, params: JsonObject, respond: (Boolean, String) -> Unit) =
        toolRequested(requestId, params, { true }, respond)

    fun toolRequested(
        requestId: JsonElement,
        params: JsonObject,
        canApply: () -> Boolean,
        respond: (Boolean, String) -> Unit,
    ) = toolRequested(requestId, params, canApply, { action -> if (canApply()) action() else false }, respond)

    fun toolRequested(
        requestId: JsonElement,
        params: JsonObject,
        canApply: () -> Boolean,
        commitWhileActive: (() -> Boolean) -> Boolean,
        respond: (Boolean, String) -> Unit,
    ) {
        val key = requestId.toString()
        val request = OpenDiffToolProtocol.parse(params)
        val pending = synchronized(this) {
            if (!handledRequestIds.add(key)) return
            if (closed || request == null) return@synchronized null
            if (request.threadId to request.turnId in canceledTurns || !canApply()) return
            if (!seenCallIds.add(request.callId)) return@synchronized null
            ActiveRequest(key, request, canApply, commitWhileActive, respond).also { active[key] = it }
        }
        if (pending == null) {
            respond(false, "IDE_DIFF_REJECTED: malformed or unavailable file proposal.")
            return
        }
        if (pending.request.operation == OpenDiffOperation.RENAME_JAVA_CLASS) {
            showJavaRename(pending)
            return
        }
        val proposal = validator.prepare(pending.request)
        when {
            proposal == null -> reject(pending, "The target must be one available UTF text file with a valid path.")
            proposal.sourceSnapshot.backingFileChanged -> reject(pending, BACKING_FILE_CHANGED)
            else -> showReview(pending, proposal)
        }
    }

    fun withdraw(requestId: JsonElement) {
        val key = requestId.toString()
        val pending = synchronized(this) {
            handledRequestIds.add(key)
            active.remove(key)
        }
        pending?.let(::dismiss)
    }

    fun cancelTurn(threadId: String, turnId: String) {
        val pending = synchronized(this) {
            canceledTurns.add(threadId to turnId)
            active.values.filter { it.request.threadId == threadId && it.request.turnId == turnId }
                .also { canceled -> canceled.forEach { active.remove(it.key) } }
        }
        pending.forEach(::dismiss)
    }

    fun close() {
        val pending = synchronized(this) {
            closed = true
            active.values.toList().also { active.clear() }
        }
        try {
            presenter.close()
            pending.filter { it.request.operation == OpenDiffOperation.RENAME_JAVA_CLASS }.forEach(::dismiss)
        } finally {
            pending.forEach { it.respond(false, "IDE_DIFF_REJECTED: project session closed before review.") }
        }
    }

    private fun dismiss(pending: ActiveRequest) {
        if (pending.request.operation == OpenDiffOperation.RENAME_JAVA_CLASS) javaRenames?.dismiss(pending.request)
        else presenter.dismiss(pending.request)
    }

    private fun showJavaRename(pending: ActiveRequest) {
        val service = javaRenames ?: return reject(pending, "Java rename requires IDEA's Java support.")
        var committed = false
        runCatching {
            service.review(pending.request, { synchronized(this) { isActive(pending) } }, { action ->
                synchronized(this) {
                    if (!isActive(pending)) return@synchronized false
                    pending.commitWhileActive {
                        if (!action()) return@commitWhileActive false
                        active.remove(pending.key)
                        committed = true
                        true
                    }
                }
            }) { applied, detail ->
                when {
                    applied -> pending.respond(true, "IDE_DIFF_APPLIED: $detail")
                    synchronized(this) { committed } -> pending.respond(false, "IDE_DIFF_REJECTED: $detail")
                    else -> reject(pending, detail)
                }
            }
        }.onFailure { reject(pending, "IDE could not open the Java rename review.") }
    }

    private fun showReview(pending: ActiveRequest, proposal: PreparedOpenDiff) {
        val stage = nextStage(pending) ?: return
        runCatching {
            presenter.present(proposal, { isCurrent(pending, stage) }) { completion ->
                if (!consumeStage(pending, stage)) return@present
                when (completion) {
                    OpenDiffCompletion.Reject -> reject(pending, "Reviewer rejected the source edit.")
                    is OpenDiffCompletion.RejectWithFeedback -> reject(
                        pending, "Reviewer rejected the source edit with feedback:\n${completion.comment}",
                    )
                    is OpenDiffCompletion.Apply -> runCatching { apply(pending, proposal, completion.reviewerContent) }
                        .onFailure { reject(pending, "IDE could not apply the review.") }
                }
            }
        }.onFailure {
            if (consumeStage(pending, stage)) reject(pending, "IDE could not open the review.")
        }
    }

    private fun showMerge(pending: ActiveRequest, conflict: OpenDiffConflict) {
        val stage = nextStage(pending) ?: return
        runCatching {
            presenter.merge(conflict, { isCurrent(pending, stage) }) { resolved ->
                if (!consumeStage(pending, stage)) return@merge
                if (resolved == null) {
                    reject(pending, "Reviewer canceled conflict resolution.")
                    return@merge
                }
                val live = conflict.live
                showReview(pending, conflict.proposal.copy(
                    currentContent = live.content,
                    reviewBase = live.content,
                    proposedContent = normalizeOpenDiffText(resolved),
                    sourceSnapshot = live,
                ))
            }
        }.onFailure {
            if (consumeStage(pending, stage)) reject(pending, "IDE could not open conflict resolution.")
        }
    }

    private fun apply(pending: ActiveRequest, proposal: PreparedOpenDiff, reviewerText: String) {
        if (!isOpenDiffText(reviewerText)) return reject(pending, "The reviewed content is not UTF text.")
        val reviewerContent = normalizeOpenDiffText(reviewerText)
        repeat(MAX_WRITE_ATTEMPTS) {
            if (!isActive(pending)) return
            val current = validator.current(proposal) ?: return reject(pending, "Source or target path changed during review.")
            val disk = normalizeOpenDiffText(current.diskContent)
            val previousDisk = normalizeOpenDiffText(proposal.sourceSnapshot.diskContent)
            if (current.backingFileChanged || (current.unsaved && disk != previousDisk && disk != current.content)) {
                return reject(pending, BACKING_FILE_CHANGED)
            }

            val merged = validator.merge(proposal.reviewBase, current.content, reviewerContent)
                ?: return showMerge(pending, OpenDiffConflict(proposal, current, reviewerContent))
            var changed = false
            var committed = false
            runCatching {
                val write = proposal.copy(currentContent = current.content, sourceSnapshot = current)
                writer.applyChecked(write, merged) { mutate ->
                    synchronized(this) {
                        if (!isActive(pending)) return@synchronized false
                        if (validator.current(proposal) != current) {
                            changed = true
                            return@synchronized false
                        }
                        pending.commitWhileActive accept@{
                            if (!pending.canApply() || !mutate()) return@accept false
                            active.remove(pending.key)
                            committed = true
                            true
                        }
                    }
                }
            }
            if (committed) {
                // The approval reads the disk after the IDE write action has ended.
                runCatching { onApplied(pending.request.threadId, proposal.target, merged) }
                pending.respond(true, "IDE_DIFF_APPLIED: reviewer-approved content was committed.")
                return
            }
            if (!changed) return reject(pending, "IDE could not commit the reviewed content.")
        }
        reject(pending, "Source kept changing while the IDE tried to commit the review.")
    }

    @Synchronized
    private fun nextStage(pending: ActiveRequest): Long? = if (isActive(pending)) ++pending.stage else null

    @Synchronized
    private fun isCurrent(pending: ActiveRequest, stage: Long): Boolean = isActive(pending) && stage == pending.stage

    @Synchronized
    private fun consumeStage(pending: ActiveRequest, stage: Long): Boolean {
        if (!isCurrent(pending, stage)) return false
        pending.stage++
        return true
    }

    @Synchronized
    private fun isActive(pending: ActiveRequest): Boolean = active[pending.key] === pending && pending.canApply()

    private fun reject(pending: ActiveRequest, detail: String) {
        val removed = synchronized(this) {
            if (active[pending.key] !== pending) return
            active.remove(pending.key)
            pending.canApply()
        }
        if (removed) pending.respond(false, "IDE_DIFF_REJECTED: $detail")
    }

    private class ActiveRequest(
        val key: String,
        val request: OpenDiffRequest,
        val canApply: () -> Boolean,
        val commitWhileActive: (() -> Boolean) -> Boolean,
        val respond: (Boolean, String) -> Unit,
    ) {
        var stage = 0L
    }

    private companion object {
        const val MAX_WRITE_ATTEMPTS = 3
        const val BACKING_FILE_CHANGED = "The file changed on disk while the editor had unsaved changes. Resolve the IDE reload first."
    }
}

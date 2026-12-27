// Modified for AI Code from Codex CLI Companion by lawlielt.

package com.openai.codex.jetbrains.bridge

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** A stateless Streamable HTTP MCP endpoint for a single AI Code tab. */
internal class ManagedReadMcp(
    token: String,
    private val activeTurn: (TurnKey) -> ActiveReadTurn?,
    private val readGitLab: OfficialGitLabRead? = null,
    private val activeGitTurn: (TurnKey) -> LocalGitReadTurn? = { key ->
        activeTurn(key)?.let { LocalGitReadTurn(it.lease, null) }
    },
    private val readGitDiff: ((GitReviewTarget, GitDiffQuery, () -> Boolean) -> GitReadResult)? = null,
    private val readGitStatus: (() -> Boolean) -> GitReadResult,
) : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 8)
    private val executor = ThreadPoolExecutor(
        2, 2, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(8),
        { task -> Thread(task, "ai-code-local-read-mcp").apply { isDaemon = true } },
    )
    private val authorization = "Bearer $token".toByteArray(Charsets.UTF_8)
    private val closed = AtomicBoolean()

    private val authority = "127.0.0.1:${server.address.port}"
    val endpoint = "http://$authority/mcp"

    init {
        server.executor = executor
        server.createContext("/mcp") { exchange ->
            exchange.use { handle(it) }
        }
    }

    fun start() = server.start()

    fun dismissInactive() = readGitLab?.dismissInactive()

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            server.stop(0)
            executor.shutdownNow()
            dismissInactive()
        }
    }

    private fun handle(exchange: HttpExchange) {
        val headers = exchange.requestHeaders
        val supplied = headers["Authorization"]?.singleOrNull().orEmpty().toByteArray(Charsets.UTF_8)
        val version = headers.getFirst("MCP-Protocol-Version")
        val httpError = when {
            headers["Host"]?.singleOrNull() != authority || headers.containsKey("Origin") -> 403
            !MessageDigest.isEqual(authorization, supplied) -> 401
            exchange.requestURI.rawPath != "/mcp" || exchange.requestURI.rawQuery != null -> 404
            exchange.requestMethod != "POST" -> 405
            version != null && version !in VERSIONS -> 400
            !headers.getFirst("Content-Type").orEmpty().substringBefore(';').trim().equals("application/json", ignoreCase = true) -> 415
            else -> null
        }
        if (httpError != null) {
            if (httpError == 405) exchange.responseHeaders.set("Allow", "POST")
            exchange.sendResponseHeaders(httpError, -1)
            return
        }

        val body = exchange.requestBody.readNBytes(MAX_REQUEST_BYTES + 1)
        if (body.size > MAX_REQUEST_BYTES) {
            exchange.sendResponseHeaders(413, -1)
            return
        }
        val request = runCatching { Json.parseToJsonElement(body.toString(Charsets.UTF_8)) as? JsonObject }.getOrNull()
        val method = request?.stringAt("method")
        if (request?.stringAt("jsonrpc") != "2.0" || method == null) {
            exchange.sendJson(rpcError(JsonNull, -32600, "Invalid JSON-RPC request."))
            return
        }
        val id = request["id"]
        if (id == null) {
            // The stateless transport has no notification-side work to do.
            exchange.sendResponseHeaders(202, -1)
            return
        }
        if (id !is JsonPrimitive || id == JsonNull || (!id.isString && id.content.toLongOrNull() == null)) {
            exchange.sendJson(rpcError(JsonNull, -32600, "Invalid JSON-RPC request id."))
            return
        }
        val params = request.objectAt("params")
        val response = when (method) {
            "initialize" -> rpcResult(id, initialize(params?.stringAt("protocolVersion"), readGitDiff != null))
            "ping" -> rpcResult(id, JsonObject(emptyMap()))
            "tools/list" -> rpcResult(id, tools)
            "tools/call" -> rpcResult(id, callTool(params))
            else -> rpcError(id, -32601, "Method not found.")
        }
        exchange.sendJson(response)
    }

    private fun callTool(params: JsonObject?): JsonObject {
        val name = params?.stringAt("name")
        val gitLab = name == GITLAB_TOOL_NAME && readGitLab != null
        val diff = name == DIFF_TOOL_NAME && readGitDiff != null
        if (name != STATUS_TOOL_NAME && !gitLab && !diff) return toolResult(false, "Unknown local read tool.")
        val args = params["arguments"]
        val query = if (diff) GitDiffQuery.from(args) ?: return toolResult(false,
            "Use path or paths for literal paths, namesOnly for a file list, and mergeBase for the full SHA from a base branch review prompt.") else null
        val url: String?
        if (gitLab) {
            val objectArgs = args as? JsonObject
            url = objectArgs?.stringAt("mrUrl")
            if ((args != null && objectArgs == null) ||
                objectArgs?.any { (key, _) -> key != "mrUrl" || url == null } == true
            ) return toolResult(false, "Provide only the optional GitLab merge request URL.")
        } else {
            if (!diff && args != null && args != JsonObject(emptyMap())) {
                return toolResult(false, "The Git tool takes no arguments.")
            }
            url = null
        }

        // Codex sets these transport fields itself, separately from model-supplied arguments.
        val meta = params.objectAt("_meta")
        val threadId = meta?.stringAt("threadId")
        val turnId = meta?.objectAt("x-codex-turn-metadata")?.stringAt("turn_id")
        if (threadId == null || turnId == null) {
            return toolResult(false, "System Codex did not supply the thread and turn IDs for this Git read.")
        }
        val key = TurnKey(threadId, turnId)
        val gitLabTurn = if (gitLab) activeTurn(key) else null
        val gitTurn = if (gitLab) null else activeGitTurn(key)
        val lease = gitLabTurn?.lease ?: gitTurn?.lease
            ?: return toolResult(false, "Git reading requires a matching active AI Code turn.")
        val pending = {
            !closed.get() && lease.isActive &&
                (if (gitLab) activeTurn(key)?.lease else activeGitTurn(key)?.lease) === lease
        }
        if (!pending()) return toolResult(false, "The Git read was cancelled.")
        val result = when {
            gitLabTurn != null ->
                checkNotNull(readGitLab).read(url, gitLabTurn.mode, { save -> gitLabTurn.commit { !closed.get() && save() } }, pending)
            query != null -> {
                val target = gitTurn?.reviewTarget ?: return toolResult(false, "Git diff is available during an active /review.")
                checkNotNull(readGitDiff)(target, query, pending)
            }
            else -> readGitStatus(pending).let { status ->
                if (status.success && gitTurn?.reviewTarget?.request?.stringAt("type") in GIT_DIFF_TARGETS) {
                    status.copy(detail = "${status.detail}\n\n$REVIEW_GIT_INSTRUCTIONS")
                } else status
            }
        }
        return if (pending()) toolResult(result.success, result.detail)
        else toolResult(false, "The Git read was cancelled.")
    }

    private fun HttpExchange.sendJson(response: JsonObject) {
        val bytes = response.toString().toByteArray(Charsets.UTF_8)
        responseHeaders.set("Content-Type", "application/json")
        sendResponseHeaders(200, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private val tools = buildJsonObject {
        putJsonArray("tools") {
            add(tool(STATUS_TOOL_NAME, "Read the current branch and working tree status of this IDEA tab's Git repository."))
            if (readGitDiff != null) {
                add(tool(DIFF_TOOL_NAME, "Read the patch for the active /review target from the Git root selected for this IDEA tab. " +
                    "For a base branch review, pass the full merge base SHA from the review prompt on every call. " +
                    "For current changes, returns staged and unstaged diffs and untracked files. Use namesOnly for large patches, then read one path or rename pair at a time."))
            }
            if (readGitLab != null) {
                add(tool(GITLAB_TOOL_NAME, "Read GitLab merge requests. IDEA asks for access the first time you use a host. " +
                    "Omit mrUrl to list open merge requests for the current branch, or provide a GitLab HTTPS merge request URL " +
                    "for its details and unresolved discussions."))
            }
        }
    }

    private companion object {
        const val MAX_REQUEST_BYTES = 16 * 1024
        const val STATUS_TOOL_NAME = "read_git_status"
        const val DIFF_TOOL_NAME = "read_git_diff"
        const val GITLAB_TOOL_NAME = "read_gitlab"
        val GIT_DIFF_TARGETS = setOf("uncommittedChanges", "baseBranch", "commit")
        const val REVIEW_GIT_INSTRUCTIONS = "Use read_git_diff in aicode_read for the selected review target. " +
            "In a base branch review pass mergeBase exactly as given in the review prompt on every call. If it differs, report the mismatch and ask to restart /review. " +
            "For a large patch, call it with namesOnly=true, then read the changed paths individually. Pass both paths of a rename in paths. " +
            "If you cannot read the patch, report the reason and leave the review unverified."
        val VERSIONS = setOf("2025-03-26", "2025-06-18", "2025-11-25")

        fun tool(name: String, description: String): JsonObject = buildJsonObject {
            val gitLab = name == GITLAB_TOOL_NAME
            put("name", name)
            put("description", description)
            putJsonObject("inputSchema") {
                put("type", "object")
                putJsonObject("properties") {
                    if (gitLab) putJsonObject("mrUrl") {
                        put("type", "string")
                        put("description", "HTTPS URL of a GitLab merge request.")
                    }
                    if (name == DIFF_TOOL_NAME) {
                        putJsonObject("namesOnly") {
                            put("type", "boolean")
                            put("description", "List changed paths without patch text for the selected target.")
                        }
                        putJsonObject("mergeBase") {
                            put("type", "string")
                            put("pattern", GitDiffQuery.OBJECT_ID_PATTERN)
                            put("description", "Required for base branch reviews. Copy the full merge base SHA from the Codex review prompt, including for namesOnly and per-file reads.")
                        }
                        putJsonObject("path") {
                            put("type", "string")
                            put("description", "Read a literal path relative to the selected Git root, using forward slashes.")
                        }
                        putJsonObject("paths") {
                            put("type", "array")
                            put("minItems", 2)
                            put("maxItems", 2)
                            put("description", "Previous and current repository-relative paths for a rename. Use instead of path.")
                            putJsonObject("items") { put("type", "string") }
                        }
                    }
                }
                put("additionalProperties", false)
            }
            putJsonObject("annotations") {
                put("readOnlyHint", true)
                put("openWorldHint", gitLab)
            }
        }

        fun initialize(requestedVersion: String?, hasReviewDiff: Boolean): JsonObject = buildJsonObject {
            put("protocolVersion", requestedVersion?.takeIf { it in VERSIONS } ?: VERSIONS.last())
            putJsonObject("capabilities") { putJsonObject("tools") {} }
            putJsonObject("serverInfo") {
                put("name", "AI Code")
                put("version", "1")
            }
            if (hasReviewDiff) put("instructions", "For native /review, read_git_status lists working tree changes and untracked files. $REVIEW_GIT_INSTRUCTIONS")
        }

        fun toolResult(success: Boolean, detail: String): JsonObject = buildJsonObject {
            put("isError", !success)
            putJsonArray("content") {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", detail)
                })
            }
        }

        fun rpcResult(id: JsonElement, result: JsonObject): JsonObject = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        }

        fun rpcError(id: JsonElement, code: Int, message: String): JsonObject = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            putJsonObject("error") {
                put("code", code)
                put("message", message)
            }
        }
    }
}

package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal const val NEXT_PROMPT_OPEN = "<ai_code_next_prompt>"
private const val NEXT_PROMPT_CLOSE = "</ai_code_next_prompt>"

internal data class IdeaPromptFooter(val visible: String, val suggestion: String?)

internal fun ideaPromptFooter(text: String): IdeaPromptFooter? {
    val end = text.trimEnd().length
    val start = text.lastIndexOfAny(charArrayOf('\n', '\r'), end - 1) + 1
    if (!text.startsWith(NEXT_PROMPT_OPEN, start) ||
        end - start < NEXT_PROMPT_OPEN.length + NEXT_PROMPT_CLOSE.length ||
        !text.startsWith(NEXT_PROMPT_CLOSE, end - NEXT_PROMPT_CLOSE.length)
    ) return null

    val visible = text.substring(0, start)
    val scope = FooterScope()
    visible.lineSequence().forEach { scope.line(it) }
    if (!scope.outsideBlocks) return null

    val body = text.substring(start + NEXT_PROMPT_OPEN.length, end - NEXT_PROMPT_CLOSE.length).trim()
    val suggestion = body.takeIf {
        it.isNotEmpty() && it.codePointCount(0, it.length) <= 400 && it.none(Char::isISOControl) &&
            '<' !in it && '>' !in it
    }
    return IdeaPromptFooter(visible, suggestion)
}

private class FooterScope {
    private var fence: String? = null
    private var inPlan = false

    val outsideBlocks: Boolean get() = fence == null && !inPlan

    fun line(line: CharSequence, complete: Boolean = true) {
        val trimmed = line.trim()
        val marker = trimmed.firstOrNull()
        val current = fence
        if (marker == '`' || marker == '~') {
            val run = trimmed.takeWhile { it == marker }
            if (run.length >= 3) {
                val suffix = trimmed.drop(run.length)
                if (current == null && (marker == '~' || '`' !in suffix)) {
                    fence = run.toString()
                } else if (current != null && run.startsWith(current) && suffix.isEmpty() && complete) {
                    fence = null
                }
                return
            }
        }
        if (current == null && complete) {
            when {
                trimmed.contentEquals("<proposed_plan>") -> inPlan = true
                trimmed.contentEquals("</proposed_plan>") -> inPlan = false
            }
        }
    }
}

/** A terminal-only projection. App Server history and the IDEA suggestion use the original message. */
internal class IdeaPromptTranscript {
    private val historyRequests = LinkedHashMap<JsonPrimitive, String>()
    private val streams = LinkedHashMap<StreamKey, FooterStream>()

    @Synchronized
    fun requested(payload: RelayPayload) {
        val method = JsonRpcMethodScanner.find(payload) ?: return
        if (method !in HISTORY_METHODS) return
        val id = JsonRpcMethodScanner.requestId(payload) ?: return
        if (historyRequests.size >= MAX_TRACKED) historyRequests.remove(historyRequests.keys.first())
        historyRequests[id] = method
    }

    @Synchronized
    private fun takeRequest(id: JsonPrimitive): String? = historyRequests.remove(id)

    sealed interface Change {
        data class Replace(val message: JsonObject) : Change
        data object Drop : Change
    }

    fun change(method: String?, payload: RelayPayload): Change? {
        val message = replacement(method, payload) ?: return null
        // An empty agent delta still starts an assistant stream in the stock terminal.
        return if (method == "item/agentMessage/delta" && message.objectAt("params")?.get("delta") == JsonPrimitive("")) {
            Change.Drop
        } else {
            Change.Replace(message)
        }
    }

    private fun replacement(method: String?, payload: RelayPayload): JsonObject? {
        if (method == null) {
            val id = JsonRpcMethodScanner.requestId(payload) ?: return null
            val request = takeRequest(id) ?: return null
            if (!payload.hasPromptMarker()) return null
            return payload.jsonObjectOrNull()?.rewriteObject("result") { history(request, it) }
        }
        if (method !in TRANSCRIPT_EVENTS) return null
        return payload.jsonObjectOrNull()?.rewriteObject("params") { params ->
            when (method) {
                "item/agentMessage/delta" -> delta(params)
                "item/completed" -> {
                    val item = params.objectAt("item")
                    streamKey(params, item?.stringAt("id"))?.let(streams::remove)
                    params.rewriteObject("item", ::agentMessage)
                }
                "item/started" -> params.rewriteObject("item", ::agentMessage)
                else -> {
                    if (method == "turn/completed") {
                        val threadId = params.stringAt("threadId")
                        val turnId = params.objectAt("turn")?.stringAt("id")
                        streams.keys.removeIf { it.threadId == threadId && it.turnId == turnId }
                    }
                    params.rewriteObject("turn", ::turn)
                }
            }
        }
    }

    private fun delta(params: JsonObject): JsonObject? {
        val key = streamKey(params, params.stringAt("itemId")) ?: return null
        val original = (params["delta"] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content ?: return null
        val stream = streams.getOrPut(key) {
            if (streams.size >= MAX_TRACKED) streams.remove(streams.keys.first())
            FooterStream()
        }
        val visible = stream.filter(original)
        return if (visible == original) null else JsonObject(params + ("delta" to JsonPrimitive(visible)))
    }

    private fun streamKey(params: JsonObject, itemId: String?): StreamKey? {
        val threadId = params.stringAt("threadId") ?: return null
        val turnId = params.stringAt("turnId") ?: return null
        return StreamKey(threadId, turnId, itemId ?: return null)
    }

    private fun history(method: String, result: JsonObject): JsonObject? = when (method) {
        "thread/items/list", "thread/items/read", "thread/timeline/list" ->
            result.rewriteArray("data") { it.rewriteObject("item", ::agentMessage) }
        "thread/turns/list" -> result.rewriteArray("data", ::turn)
        else -> {
            val thread = result.rewriteObject("thread") { it.rewriteArray("turns", ::turn) }
            val page = (thread ?: result).rewriteObject("initialTurnsPage") { it.rewriteArray("data", ::turn) }
            page ?: thread
        }
    }

    private fun turn(turn: JsonObject): JsonObject? = turn.rewriteArray("items", ::agentMessage)

    private fun agentMessage(item: JsonObject): JsonObject? {
        if (item.stringAt("type") != "agentMessage") return null
        val footer = item.stringAt("text")?.let(::ideaPromptFooter) ?: return null
        return JsonObject(item + ("text" to JsonPrimitive(footer.visible)))
    }

    private fun JsonObject.rewriteObject(key: String, rewrite: (JsonObject) -> JsonObject?): JsonObject? {
        val changed = objectAt(key)?.let(rewrite) ?: return null
        return JsonObject(this + (key to changed))
    }

    private fun JsonObject.rewriteArray(key: String, rewrite: (JsonObject) -> JsonObject?): JsonObject? {
        val original = this[key] as? JsonArray ?: return null
        var changed: MutableList<JsonElement>? = null
        original.forEachIndexed { index, value ->
            val replacement = (value as? JsonObject)?.let(rewrite)
            if (replacement != null) {
                val copy = changed ?: original.toMutableList().also { changed = it }
                copy[index] = replacement
            }
        }
        return changed?.let { JsonObject(this + (key to JsonArray(it))) }
    }

    private data class StreamKey(val threadId: String, val turnId: String, val itemId: String)

    private class FooterStream {
        // Zero marks a line start, null ordinary text, and a full match waits for item/completed.
        private var prefix: Int? = 0
        private val scope = FooterScope()
        private val line = StringBuilder()
        private var completeLine = true

        fun filter(delta: String): String {
            val visible = StringBuilder()
            for (character in delta) {
                val matched = prefix
                if (matched == NEXT_PROMPT_OPEN.length) break
                val lineEnd = character == '\n' || character == '\r'
                if (lineEnd) {
                    scope.line(line, completeLine)
                    line.setLength(0)
                    completeLine = true
                } else if (line.length < MAX_SCOPE_LINE) {
                    line.append(character)
                } else {
                    completeLine = false
                }
                if (scope.outsideBlocks && matched != null && character == NEXT_PROMPT_OPEN[matched]) {
                    prefix = matched + 1
                    continue
                }
                if (matched != null) visible.append(NEXT_PROMPT_OPEN, 0, matched)
                visible.append(character)
                prefix = if (lineEnd) 0 else null
            }
            // Stock Codex reconciles the stream with the canonical completed item if
            // a candidate later turns out to be ordinary text.
            return visible.toString()
        }
    }

    private companion object {
        const val MAX_TRACKED = 256
        const val MAX_SCOPE_LINE = 4096
        val TRANSCRIPT_EVENTS = setOf("item/agentMessage/delta", "item/started", "item/completed", "turn/started", "turn/completed")
        val HISTORY_METHODS = setOf(
            "thread/start", "thread/resume", "thread/read", "thread/turns/list",
            "thread/items/list", "thread/items/read", "thread/timeline/list",
        )
    }
}

// App Server emits the ASCII tag name literally. Scan file-backed history pages
// before parsing so ordinary command output does not need to be materialized.
private fun RelayPayload.hasPromptMarker(): Boolean {
    val marker = "ai_code_next_prompt".encodeToByteArray()
    return openStream().use { input ->
        val buffer = ByteArray(8192)
        var prefix = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            for (index in 0 until count) {
                val byte = buffer[index]
                prefix = when {
                    byte == marker[prefix] -> prefix + 1
                    byte == marker[0] -> 1
                    else -> 0
                }
                if (prefix == marker.size) return true
            }
        }
        false
    }
}

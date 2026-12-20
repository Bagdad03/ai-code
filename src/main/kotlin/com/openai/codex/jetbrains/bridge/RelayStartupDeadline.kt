package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.Future

/** Bounds server startup while allowing the user to review project trust and startup hooks at their own pace. */
internal class RelayStartupDeadline(
    private val scheduleTimeout: (Runnable) -> Future<*>,
    private val onTimeout: () -> Unit,
) : AutoCloseable {
    private val requests = mutableMapOf<JsonPrimitive, String>()
    private var waitingForStartupChoice = false
    private var attachingThread = false
    private var closed = false
    private var generation = 0L
    private var timeout: Future<*>? = null

    @Volatile
    var expired = false
        private set

    init {
        restartTimeout()
    }

    @Synchronized
    fun requested(id: JsonPrimitive, method: String?) {
        if (closed || method == null) return
        requests[id] = method
        if (method in threadMethods) attachingThread = true
        if (timeout == null) restartTimeout()
    }

    @Synchronized
    fun received(id: JsonPrimitive?, payload: RelayPayload) {
        if (closed) return
        val method = requests.remove(id)
        if (!attachingThread) {
            when {
                method == "hooks/list" && payload.hasHooksToReview() -> waitingForStartupChoice = true
                method == "config/read" && id?.content?.startsWith("tui-project-trust-read-") == true &&
                    payload.jsonObjectOrNull()?.objectAt("result")?.objectAt("config") != null -> {
                    waitingForStartupChoice = true
                }
            }
        }
        restartTimeout()
    }

    @Synchronized
    fun attached(): Boolean {
        if (closed) return false
        close()
        return true
    }

    @Synchronized
    override fun close() {
        closed = true
        timeout?.cancel(false)
        timeout = null
        requests.clear()
    }

    private fun restartTimeout() {
        val current = ++generation
        timeout?.cancel(false)
        // During review a list or trust request can still stall. Only pause between requests.
        timeout = if (waitingForStartupChoice && !attachingThread && requests.isEmpty()) null
        else scheduleTimeout(Runnable { expire(current) })
    }

    @Synchronized
    private fun expire(current: Long) {
        if (closed || generation != current) return
        expired = true
        close()
        onTimeout()
    }

    private fun RelayPayload.hasHooksToReview(): Boolean {
        val entries = jsonObjectOrNull()?.objectAt("result")?.get("data") as? JsonArray
        val hooks = (entries?.firstOrNull() as? JsonObject)?.get("hooks") as? JsonArray
        return hooks?.any { (it as? JsonObject)?.stringAt("trustStatus") in reviewStatuses } == true
    }

    private companion object {
        val threadMethods = setOf("thread/start", "thread/resume", "thread/fork")
        val reviewStatuses = setOf("untrusted", "modified")
    }
}

package com.openai.codex.jetbrains.bridge

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.JsonObject

/** Retains streamed assistant text when the terminal is drawing an active command. */
internal class CodexCommandResponse {
    private val published = AtomicReference("")
    private val listeners = CopyOnWriteArrayList<(reset: Boolean) -> Unit>()
    private val textByItem = linkedMapOf<String, StringBuilder>()
    private var turn: TurnKey? = null
    private var hasCommand = false

    fun text(): String = published.get()

    fun onChange(listener: (reset: Boolean) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    @Synchronized
    fun observe(method: String, params: JsonObject, key: TurnKey) {
        if (method == "turn/started" && turn != key) {
            clear()
            turn = key
        }
        if (turn != key) return
        when (method) {
            "item/agentMessage/delta" -> {
                val id = params.stringAt("itemId") ?: return
                val delta = params.stringAt("delta") ?: return
                append(id, delta)
            }
            "item/started", "item/completed" -> {
                val item = params.objectAt("item") ?: return
                if (item.stringAt("type") == "commandExecution") hasCommand = true
                if (method == "item/completed" && item.stringAt("type") == "agentMessage") {
                    val id = item.stringAt("id") ?: return
                    val text = item.stringAt("text") ?: return
                    textByItem[id]?.setLength(0)
                    append(id, ideaPromptFooter(text)?.visible ?: text)
                }
            }
        }
        if (hasCommand) {
            val response = textByItem.values.joinToString("\n\n")
            publish(response.trimEnd())
        }
        if (method == "turn/completed") turn = null
    }

    private fun append(id: String, text: String) {
        val remaining = MAX_LENGTH - textByItem.values.sumOf { it.length }
        if (remaining > 0) textByItem.getOrPut(id, ::StringBuilder).append(text.take(remaining))
    }

    @Synchronized
    fun clear() {
        turn = null
        hasCommand = false
        textByItem.clear()
        publish("", reset = true)
    }

    private fun publish(text: String, reset: Boolean = false) {
        if (published.getAndSet(text) != text || reset) listeners.forEach { it(reset) }
    }

    private companion object {
        const val MAX_LENGTH = 256 * 1024
    }
}

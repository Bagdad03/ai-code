package com.openai.codex.jetbrains.bridge

import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

internal data class IdeaPromptInput(
    val threadId: String,
    val text: String,
    val selection: String?,
    val clientMessageId: String = UUID.randomUUID().toString(),
    val promptRevision: Long = 0,
) {
    val requestId get() = "ai-code-idea-prompt:$clientMessageId"

    companion object {
        const val MAX_TEXT_LENGTH = 64 * 1024
    }
}

internal fun String?.changesCodexAccount(): Boolean = this == "account/login/start" || this == "account/logout"

internal enum class IdeaPromptResult {
    ACCEPTED, BUSY, REJECTED, DISCONNECTED,
}

internal data class IdeaPromptOffer(val key: TurnKey, val text: String)

/** Only the server stream updates the candidate. Swing can consume a published offer once. */
internal class IdeaPromptOffers(
    private val fallbackOnly: Boolean = false,
    private val fallback: () -> String = { "What next?" },
) {
    private val published = AtomicReference<IdeaPromptOffer?>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private var active: TurnKey? = null
    private var candidate: String? = null

    fun current(): IdeaPromptOffer? = published.get()

    @Synchronized
    fun consume(offer: IdeaPromptOffer, stage: () -> Boolean = { true }): Boolean {
        if (published.get() !== offer || !stage()) return false
        publish(null)
        return true
    }

    fun onChange(listener: () -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    @Synchronized
    fun started(key: TurnKey) {
        if (active == key) return
        active = key
        candidate = null
        publish(null)
    }

    @Synchronized
    fun message(key: TurnKey, text: String) {
        if (active == key) candidate = ideaPromptFooter(text)?.suggestion
    }

    @Synchronized
    fun completed(key: TurnKey, success: Boolean) {
        if (active != key) return
        val suggestion = candidate
        publish(when {
            !success -> null
            suggestion == null -> IdeaPromptOffer(key, fallback())
            fallbackOnly -> null
            else -> IdeaPromptOffer(key, suggestion)
        })
        active = null
        candidate = null
    }

    @Synchronized
    fun clear() {
        active = null
        candidate = null
        publish(null)
    }

    private fun publish(offer: IdeaPromptOffer?) {
        if (published.getAndSet(offer) != offer) listeners.forEach { it() }
    }
}

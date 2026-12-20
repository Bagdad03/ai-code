package com.openai.codex.jetbrains.bridge

/** The code snapshots that belong to one native draft, owned by a single terminal tab. */
internal class NativeSelectionReferences {
    private var threadId: String? = null
    private val snapshots = linkedMapOf<String, String>()

    @Synchronized
    fun stage(thread: String, reference: String, attachment: String, resetDraft: Boolean, paste: () -> Boolean): Boolean {
        val reset = resetDraft || threadId != thread
        val size = if (reset) 0 else snapshots.entries.sumOf { (key, value) ->
            if (key == reference) 0 else value.length + 2
        }
        if (attachment.length > IdeaPromptInput.MAX_TEXT_LENGTH - size || !paste()) return false
        if (reset) snapshots.clear()
        threadId = thread
        snapshots[reference] = attachment
        return true
    }

    @Synchronized
    fun containsReference(thread: String, text: String): Boolean =
        threadId == thread && snapshots.keys.any { it in text }

    @Synchronized
    fun attachments(thread: String, text: String): String? {
        if (threadId != thread) return null
        return snapshots.filterKeys { it in text }.values.joinToString("\n\n").takeIf { it.isNotEmpty() }
    }

    @Synchronized
    fun clear(thread: String) {
        if (threadId == thread) snapshots.clear()
    }

    @Synchronized
    fun takeForTurn(thread: String, text: String): String? = attachments(thread, text).also { clear(thread) }
}

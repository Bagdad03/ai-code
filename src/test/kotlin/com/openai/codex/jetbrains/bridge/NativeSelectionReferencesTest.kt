package com.openai.codex.jetbrains.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeSelectionReferencesTest {
    private val references = NativeSelectionReferences()

    @Test
    fun `only references still in the prompt attach their captured text`() {
        assertTrue(references.stage("thread", "`A.kt:2–3`", "unsaved A", resetDraft = true) { true })
        assertTrue(references.stage("thread", "`B.kt:5–6`", "unsaved B", resetDraft = false) { true })
        assertEquals("unsaved A\n\nunsaved B", references.takeForTurn("thread", "Compare `A.kt:2–3` and `B.kt:5–6`"))

        assertTrue(references.stage("thread", "`A.kt:2–3`", "changed A", resetDraft = true) { true })
        assertTrue(references.stage("thread", "`B.kt:5–6`", "changed B", resetDraft = false) { true })
        assertEquals("changed B", references.takeForTurn("thread", "Explain `B.kt:5–6`"))
        assertNull(references.takeForTurn("thread", "`A.kt:2–3` `B.kt:5–6`"))
    }

    @Test
    fun `a successful replacement supersedes the old snapshot`() {
        references.stage("thread", "`A.kt:2–3`", "unsaved A", resetDraft = true) { true }
        references.stage("thread", "`B.kt:5–6`", "unsaved B", resetDraft = true) { true }

        assertNull(references.takeForTurn("another-thread", "`B.kt:5–6`"))
        assertEquals("unsaved B", references.takeForTurn("thread", "`A.kt:2–3` `B.kt:5–6`"))
    }

    @Test
    fun `staging the same visible reference refreshes its snapshot`() {
        val reference = "`A.kt:2–2`"
        references.stage("thread", reference, "first fragment", resetDraft = true) { true }

        references.stage("thread", reference, "second fragment", resetDraft = false) { true }

        assertEquals("second fragment", references.takeForTurn("thread", reference))
    }

    @Test
    fun `a failed paste or oversized snapshot leaves the current selection intact`() {
        references.stage("thread", "`A.kt:2–3`", "unsaved A", resetDraft = true) { true }
        assertFalse(references.stage("thread", "`B.kt:5–6`", "unsaved B", resetDraft = true) { false })
        assertFalse(references.stage("thread", "`C.kt:8–9`", "a".repeat(IdeaPromptInput.MAX_TEXT_LENGTH + 1), resetDraft = true) {
            error("The reference would have no attachment")
        })
        assertEquals("unsaved A", references.takeForTurn("thread", "`A.kt:2–3` `B.kt:5–6`"))
    }
}

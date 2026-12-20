package com.openai.codex.jetbrains.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodexScrollbackTest {
    @Test
    fun `anchor finds the same text after more history and a changed wrap`() {
        val lines = listOf("earlier", "another entry", "some earlier text", "", "Reading this response after the line wraps", "more")
        val anchor = ScrollbackAnchor(oldIndex = 1, samples = listOf(1 to "Reading this response after the line wraps here"))
        assertEquals(-3, anchor.find(lines.size) { lines[it + lines.size] })
    }

    @Test
    fun `missing anchor does not scroll to an unrelated line`() {
        val anchor = ScrollbackAnchor(oldIndex = 0, samples = listOf(0 to "a previously visible line"))
        assertNull(anchor.find(1) { "a newly displayed line" })
    }
}

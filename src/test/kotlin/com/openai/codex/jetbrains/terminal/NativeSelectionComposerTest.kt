package com.openai.codex.jetbrains.terminal

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeSelectionComposerTest {
    @Test
    fun `native selection replacement uses backspace only with its stock meaning`() {
        fun config(keymap: String) = Json.parseToJsonElement("""{"tui":{"keymap":$keymap}}""").jsonObject

        assertTrue(config("""{"editor":{"kill_whole_line":"f7"}}""").allowsNativeReferenceReplacement())
        assertFalse(config("""{"composer":{"submit":"backspace"}}""").allowsNativeReferenceReplacement())
        assertFalse(config("""{"editor":{"delete_backward":"f7"}}""").allowsNativeReferenceReplacement())
    }
}

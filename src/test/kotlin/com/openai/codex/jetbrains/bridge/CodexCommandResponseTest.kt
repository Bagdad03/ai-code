package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class CodexCommandResponseTest {
    @Test
    fun `a temporarily empty answer does not signal a turn reset`() {
        val response = CodexCommandResponse()
        val key = TurnKey("thread", "turn")
        val resets = mutableListOf<Boolean>()
        response.onChange { reset -> resets.add(reset) }
        fun event(method: String, params: String = "{}") =
            response.observe(method, Json.parseToJsonElement(params).jsonObject, key)

        event("turn/started")
        event("item/started", """{"item":{"id":"command","type":"commandExecution"}}""")
        event("item/agentMessage/delta", """{"itemId":"answer","delta":"Draft"}""")
        event("item/completed", """{"item":{"id":"answer","type":"agentMessage","text":"<ai_code_next_prompt>Continue</ai_code_next_prompt>"}}""")
        assertEquals("", response.text())
        response.observe("turn/started", Json.parseToJsonElement("{}").jsonObject, TurnKey("thread", "next"))

        assertEquals(listOf(true, false, false, true), resets)
    }

    @Test
    fun `streamed answer remains available when a command starts and while it outputs`() {
        val response = CodexCommandResponse()
        val key = TurnKey("thread", "turn")
        fun event(method: String, params: String = "{}") =
            response.observe(method, Json.parseToJsonElement(params).jsonObject, key)

        event("turn/started")
        event("item/agentMessage/delta", """{"itemId":"before","delta":"Shown before the command"}""")
        event("item/started", """{"item":{"id":"command","type":"commandExecution"}}""")
        assertEquals("Shown before the command", response.text())
        event("item/commandExecution/outputDelta", """{"itemId":"command","delta":"tick 1"}""")
        assertEquals("Shown before the command", response.text())
        event("item/completed", """{"item":{"id":"command","type":"commandExecution"}}""")
        event("item/completed", """{"item":{"id":"after","type":"agentMessage","text":"After the command"}}""")
        event("turn/completed")
        assertEquals("Shown before the command\n\nAfter the command", response.text())
        response.observe("turn/started", Json.parseToJsonElement("{}").jsonObject, TurnKey("thread", "next"))
        assertEquals("", response.text())
    }
}

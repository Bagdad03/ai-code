// Modified for AI Code from Codex CLI Companion by lawlielt.

package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class ProtocolGoldenTest {
    @Test
    fun `command escalation decline preserves the numeric request id`() {
        val response = declineApproval("item/commandExecution/requestApproval", JsonPrimitive(42))

        assertEquals(JsonPrimitive(42), response["id"])
        assertEquals("decline", response["result"]?.jsonObject?.get("decision")?.jsonPrimitive?.content)
    }

    @Test
    fun `permission escalation decline grants no capabilities and preserves the string request id`() {
        val response = declineApproval("item/permissions/requestApproval", JsonPrimitive("request-7"))

        assertEquals(JsonPrimitive("request-7"), response["id"])
        assertEquals(JsonObject(emptyMap()), response["result"]?.jsonObject?.get("permissions"))
        assertEquals("turn", response["result"]?.jsonObject?.get("scope")?.jsonPrimitive?.content)
    }
}

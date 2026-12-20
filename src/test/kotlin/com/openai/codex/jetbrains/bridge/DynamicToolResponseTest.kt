package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class DynamicToolResponseTest {
    @Test
    fun `dynamic response keeps json rpc id and structured content`() {
        val response = dynamicToolResponse(JsonPrimitive("request-id"), false, "IDE_DIFF_REJECTED")
        val result = response["result"] as JsonObject
        assertEquals(JsonPrimitive("request-id"), response["id"])
        assertEquals(JsonPrimitive(false), result["success"])
        assertFalse((result["contentItems"] as JsonArray).isEmpty())
    }
}

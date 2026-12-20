package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileChangeReviewsTest {
    @Test
    fun `submits feedback before declining the exact approval`() {
        val fixture = Fixture()
        fixture.show()
        fixture.choose(FileChangeDecision.Feedback("Keep line one.\nChange line two."))
        fixture.choose(FileChangeDecision.Apply)

        val steer = fixture.sent.single()
        assertEquals("turn/steer", steer.stringAt("method"))
        val params = requireNotNull(steer.objectAt("params"))
        assertEquals("thread", params.stringAt("threadId"))
        assertEquals("turn", params.stringAt("expectedTurnId"))
        val input = (params["input"] as JsonArray).single() as JsonObject
        assertTrue(input.stringAt("text")!!.endsWith("Keep line one.\nChange line two."))

        fixture.acknowledge(JsonPrimitive("different-steer"), """{"result":{"turnId":"turn"}}""")
        assertEquals(1, fixture.sent.size)
        fixture.acknowledge(steer["id"] as JsonPrimitive, """{"result":{"turnId":"turn"}}""")
        fixture.acknowledge(steer["id"] as JsonPrimitive, """{"result":{"turnId":"turn"}}""")
        assertEquals(2, fixture.sent.size)
        assertEquals(fixture.approvalId, fixture.sent.last()["id"])
        assertEquals("decline", fixture.sent.last().objectAt("result")?.stringAt("decision"))
        assertTrue(fixture.unconfirmed.isEmpty())
    }

    @Test
    fun `cancels the patch when the server does not confirm feedback for that turn`() {
        for (response in listOf("""{"error":{"code":-32602}}""", """{"result":{"turnId":"other-turn"}}""")) {
            val fixture = Fixture()
            fixture.show()
            fixture.choose(FileChangeDecision.Feedback("Keep the original."))
            val steerId = fixture.sent.single()["id"] as JsonPrimitive
            fixture.acknowledge(steerId, response)
            assertEquals(fixture.approvalId, fixture.sent.last()["id"])
            assertEquals("cancel", fixture.sent.last().objectAt("result")?.stringAt("decision"))
            assertEquals(listOf("Keep the original."), fixture.unconfirmed)
        }
    }

    @Test
    fun `late feedback acknowledgement cannot resolve an interrupted approval`() {
        val fixture = Fixture()
        fixture.show()
        fixture.choose(FileChangeDecision.Feedback("Keep the original."))
        val steerId = fixture.sent.single()["id"] as JsonPrimitive
        fixture.interrupt()
        fixture.acknowledge(steerId, """{"result":{"turnId":"turn"}}""")
        assertFalse(fixture.pending())
        assertEquals(1, fixture.sent.size)
        assertEquals(listOf("Keep the original."), fixture.unconfirmed)
    }

    @Test
    fun `missing feedback acknowledgement cancels and retains the comment`() {
        val fixture = Fixture()
        fixture.show()
        fixture.choose(FileChangeDecision.Feedback("Keep the original."))
        val steerId = fixture.sent.single()["id"] as JsonPrimitive
        fixture.timeouts.single().invoke()
        fixture.acknowledge(steerId, """{"result":{"turnId":"turn"}}""")
        assertEquals(2, fixture.sent.size)
        assertEquals(fixture.approvalId, fixture.sent.last()["id"])
        assertEquals("cancel", fixture.sent.last().objectAt("result")?.stringAt("decision"))
        assertEquals(listOf("Keep the original."), fixture.unconfirmed)
    }

    @Test
    fun `ordinary approval and rejection answer without steering`() {
        for ((choice, expected) in listOf(
            FileChangeDecision.Apply to "accept", FileChangeDecision.ApplyForSession to "acceptForSession",
            FileChangeDecision.Reject to "cancel",
        )) {
            val fixture = Fixture()
            fixture.show()
            fixture.choose(choice)
            val response = fixture.sent.single()
            assertEquals(fixture.approvalId, response["id"])
            assertEquals(expected, response.objectAt("result")?.stringAt("decision"))
        }
    }

    @Test
    fun `only shows a preview for the matching file change and turn`() {
        val fixture = Fixture()
        assertFalse(fixture.present(fixture.params))
        fixture.observePatch()
        assertFalse(fixture.present(JsonObject(fixture.params + ("turnId" to JsonPrimitive("other-turn")))))
        assertFalse(fixture.present(JsonObject(fixture.params + ("itemId" to JsonPrimitive("other-item")))))
        assertTrue(fixture.present(fixture.params))
        assertTrue(fixture.pending())
        assertFalse(fixture.present(fixture.params))
    }

    @Test
    fun `streaming previews cannot substitute for large canonical patches`() {
        val fixture = Fixture()
        fixture.observeStreamingPatch()
        fixture.observePatch("x".repeat(300 * 1024))
        assertFalse(fixture.present(fixture.params))
    }

    private class Fixture {
        val approvalId = JsonPrimitive(7)
        val sent = mutableListOf<JsonObject>()
        val unconfirmed = mutableListOf<String>()
        val timeouts = mutableListOf<() -> Unit>()
        lateinit var pending: () -> Boolean
        lateinit var choose: (FileChangeDecision) -> Unit
        private val controller = CodexModeController()
        private val modes = CodexModeProtocol(controller)
        val params = json("""{"threadId":"thread","turnId":"turn","itemId":"patch","reason":"Request to edit a file."}""")
        private val reviews = FileChangeReviews(object : FileChangeReviewPresenter {
            override fun present(review: FileChangeReview, isPending: () -> Boolean, complete: (FileChangeDecision) -> Unit) {
                assertTrue(review.preview.contains("Update example.txt\n-old\n+new"))
                assertEquals("Request to edit a file.", review.reason)
                pending = isPending
                choose = complete
            }

            override fun feedbackUnconfirmed(comment: String) { unconfirmed += comment }
        }, modes) { timeouts += it }

        init {
            modes.clientMessage(payload("""{"id":1,"method":"initialize","params":{}}"""))
            modes.serverMessage(payload("""{"id":1,"result":{}}"""))
            modes.clientMessage(payload("""{"id":2,"method":"thread/start","params":{}}"""))
            modes.serverMessage(payload("""{"id":2,"result":{"thread":{"id":"thread"},"model":"model","sandbox":{"type":"readOnly","networkAccess":false},"approvalPolicy":"never","approvalsReviewer":"user"}}"""))
            assertTrue(controller.select(CodexMode.WORKSPACE))
            modes.clientMessage(payload("""{"id":3,"method":"turn/start","params":{"threadId":"thread","input":[]}}"""))
            modes.serverMessage(payload("""{"id":3,"result":{"turn":{"id":"turn","status":"inProgress"}}}"""))
        }

        fun observeStreamingPatch() {
            reviews.observeItem("item/fileChange/patchUpdated", payload("""
                {"method":"item/fileChange/patchUpdated","params":{"threadId":"thread","turnId":"turn","itemId":"patch",
                    "changes":[{"path":"example.txt","kind":{"type":"delete"},"diff":""}]}}
            """.trimIndent()))
        }

        fun observePatch(diff: String = """-old\n+new""") {
            reviews.observeItem("item/started", payload("""
                {"method":"item/started","params":{"threadId":"thread","turnId":"turn","item":{
                    "id":"patch","type":"fileChange","changes":[{"path":"example.txt","kind":{"type":"update"},
                    "diff":"$diff"}]}}}
            """.trimIndent()))
        }

        fun present(params: JsonObject): Boolean = reviews.present(approvalId, params, { it() }) { sent += it }

        fun show() {
            observePatch()
            assertTrue(present(params))
        }

        fun acknowledge(id: JsonPrimitive, response: String) {
            reviews.steerResponse(id, json(response)) { sent += it }
        }

        fun interrupt() {
            modes.clientMessage(payload("""{"method":"turn/interrupt","id":4,"params":{"threadId":"thread","turnId":"turn"}}"""))
            reviews.dismissInactive()
        }
    }
}

private fun payload(json: String): MemoryRelayPayload = MemoryRelayPayload(json.encodeToByteArray())
private fun json(text: String): JsonObject = requireNotNull(payload(text).jsonObjectOrNull())

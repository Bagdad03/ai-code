package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

class IdeaPromptInputTest {
    @Test
    fun `only a completed current turn offers a plain follow up once`() {
        val offers = IdeaPromptOffers()
        val key = TurnKey("thread", "turn")
        val other = TurnKey("thread", "other")
        val response = "Done.\n<ai_code_next_prompt>Check the tests</ai_code_next_prompt>"
        offers.started(key)
        offers.message(other, response)
        offers.completed(other, true)
        assertNull(offers.current())
        offers.message(key, response)
        offers.completed(key, false)
        assertNull(offers.current())

        offers.started(key)
        offers.message(key, response)
        offers.completed(key, true)
        val offer = requireNotNull(offers.current())
        assertEquals("thread", offer.key.threadId)
        assertEquals("Check the tests", offer.text)
        assertTrue(offers.consume(offer))
        assertFalse(offers.consume(offer))
    }

    @Test
    fun `Bundled uses its native suggestion when a valid footer is present`() {
        val offers = IdeaPromptOffers(fallbackOnly = true)
        val key = TurnKey("thread", "turn")
        offers.started(key)
        offers.message(key, "Answer\n<ai_code_next_prompt>Continue</ai_code_next_prompt>")
        offers.completed(key, true)
        assertNull(offers.current())

        offers.started(key)
        offers.message(key, "Answer")
        offers.completed(key, true)
        assertEquals("What next?", offers.current()?.text)
    }

    @Test
    fun `failed terminal paste leaves the same suggestion available to IDEA`() {
        val offers = IdeaPromptOffers()
        val key = TurnKey("thread", "turn")
        offers.started(key)
        offers.message(key, "<ai_code_next_prompt>Check the tests</ai_code_next_prompt>")
        offers.completed(key, true)
        val offer = requireNotNull(offers.current())

        assertFalse(offers.consume(offer) { false })
        assertTrue(offers.current() === offer)
        assertTrue(offers.consume(offer))
        assertFalse(offers.consume(offer) { error("An already used suggestion cannot be pasted") })
    }

    @Test
    fun `IDEA prompt uses the protected turn path and keeps selection untrusted`() {
        val modes = CodexModeController()
        val protocol = openIdeaDialog(modes)
        assertTrue(modes.select(CodexMode.PLAN))

        val stale = protocol.prepareIdeaPrompt(IdeaPromptInput("other", "do something", null))
        assertTrue(stale.error != null)
        assertTrue(modes.snapshot().canSubmit)
        val input = IdeaPromptInput("owned", "first", "selected code")
        val params = requireNotNull(protocol.prepareIdeaPrompt(input).replacement?.objectAt("params"))
        assertEquals("never", params.stringAt("approvalPolicy"))
        assertEquals("readOnly", params.objectAt("sandboxPolicy")?.stringAt("type"))
        assertEquals("plan", params.objectAt("collaborationMode")?.stringAt("mode"))
        val context = requireNotNull(params.objectAt("additionalContext"))
        val selection = requireNotNull(context.objectAt("ai-code.editor-selection"))
        assertEquals("untrusted", selection.stringAt("kind"))
        assertEquals("selected code", selection.stringAt("value"))
        assertTrue("ai-code.next-prompt" in context)
        assertFalse(modes.snapshot().canSubmit)
        val busy = protocol.prepareIdeaPrompt(IdeaPromptInput("owned", "second", null))
        assertNull(busy.replacement)
        assertNull(busy.error)

        protocol.serverMessage(rpc("""{"id":"${input.requestId}","result":{"turn":{"id":"a","status":"completed"}}}"""))
        val accountUpdate = protocol.serverMessage(rpc("""{"method":"account/updated","params":{}}"""))
        assertTrue(accountUpdate.resetIdeaPromptOffers)
        assertTrue(modes.snapshot().canSubmit)
        assertTrue(protocol.prepareIdeaPrompt(IdeaPromptInput("owned", "old draft", null)).error != null)
        val current = IdeaPromptInput("owned", "new draft", null, promptRevision = modes.snapshot().promptRevision)
        assertTrue(protocol.prepareIdeaPrompt(current).replacement != null)
    }

    @Test
    fun `rejected or stale interrupts cannot release or stop the next prompt`() {
        val modes = CodexModeController()
        val protocol = openIdeaDialog(modes)
        val first = TurnKey("owned", "first")
        val next = TurnKey("owned", "next")
        protocol.startIdeaTurn(first)
        val revision = modes.snapshot().promptRevision

        val lease = requireNotNull(protocol.activeReadLease(first))
        val request = requireNotNull(protocol.prepareIdeaInterrupt(first, revision))
        assertEquals("turn/interrupt", request.stringAt("method"))
        assertEquals("owned", request.objectAt("params")?.stringAt("threadId"))
        assertEquals("first", request.objectAt("params")?.stringAt("turnId"))
        assertTrue(modes.snapshot().ideaPromptActivity?.stopping == true)
        assertNull(protocol.prepareIdeaInterrupt(first, revision))

        protocol.ideaInterruptResponded(request.getValue("id") as JsonPrimitive, accepted = false)
        assertTrue(modes.snapshot().ideaPromptActivity?.stopFailed == true)
        assertTrue(lease.isActive)
        assertFalse(modes.snapshot().canSubmit)
        val retry = requireNotNull(protocol.prepareIdeaInterrupt(first, revision))
        protocol.ideaInterruptResponded(retry.getValue("id") as JsonPrimitive, accepted = true)
        assertFalse(modes.snapshot().canSubmit)
        protocol.serverMessage(rpc("""{"method":"turn/completed","params":{"threadId":"owned","turn":{"id":"first","status":"interrupted"}}}"""))
        assertTrue(modes.snapshot().canSubmit)
        assertNull(modes.snapshot().ideaPromptActivity)

        protocol.startIdeaTurn(next)
        assertNull(protocol.prepareIdeaInterrupt(first, revision))
        protocol.ideaInterruptResponded(retry.getValue("id") as JsonPrimitive, accepted = false)
        assertEquals(next, modes.snapshot().ideaPromptActivity?.key)
        assertFalse(requireNotNull(modes.snapshot().ideaPromptActivity).stopFailed)
        protocol.serverMessage(rpc("""{"method":"account/updated","params":{}}"""))
        assertNull(modes.snapshot().ideaPromptActivity)
        assertNull(protocol.prepareIdeaInterrupt(next, modes.snapshot().promptRevision))
    }

    @Test
    fun `waiting for terminal input ends only when the last matching request is resolved`() {
        val modes = CodexModeController()
        val protocol = openIdeaDialog(modes)
        protocol.startIdeaTurn(TurnKey("owned", "active"))
        val question = JsonPrimitive("question")
        val approval = JsonPrimitive(17)

        protocol.terminalRequestForwarded(approval, "other", "active")
        protocol.terminalRequestForwarded(question, "owned", "old")
        assertFalse(requireNotNull(modes.snapshot().ideaPromptActivity).waitingInTerminal)
        protocol.terminalRequestForwarded(question, "owned", "active")
        protocol.terminalRequestForwarded(approval, "owned", "active")
        assertTrue(requireNotNull(modes.snapshot().ideaPromptActivity).waitingInTerminal)

        protocol.terminalRequestAnswered(question)
        protocol.serverMessage(rpc("""{"method":"serverRequest/resolved","params":{"threadId":"other","requestId":17}}"""))
        assertTrue(requireNotNull(modes.snapshot().ideaPromptActivity).waitingInTerminal)
        protocol.serverMessage(rpc("""{"method":"serverRequest/resolved","params":{"threadId":"owned","requestId":17}}"""))
        assertFalse(requireNotNull(modes.snapshot().ideaPromptActivity).waitingInTerminal)
        assertFalse(modes.snapshot().canSubmit)
    }

    private fun openIdeaDialog(modes: CodexModeController): CodexModeProtocol =
        CodexModeProtocol(modes, ideaPromptEnabled = true).apply {
            clientMessage(rpc("""{"id":1,"method":"initialize","params":{}}"""))
            serverMessage(rpc("""{"id":1,"result":{}}"""))
            clientMessage(rpc("""{"id":2,"method":"thread/start","params":{}}"""))
            serverMessage(rpc("""{"id":2,"result":{"thread":{"id":"owned"},"model":"fixture","sandbox":{"type":"readOnly","networkAccess":false},"approvalPolicy":"never","approvalsReviewer":"user"}}"""))
        }

    private fun CodexModeProtocol.startIdeaTurn(key: TurnKey) {
        val input = IdeaPromptInput(key.threadId, "prompt", null)
        requireNotNull(prepareIdeaPrompt(input).replacement)
        serverMessage(rpc("""{"id":"${input.requestId}","result":{"turn":{"id":"${key.turnId}","status":"inProgress"}}}"""))
    }

    private fun rpc(json: String) = MemoryRelayPayload(json.encodeToByteArray())

    @Test
    fun `suggestion markup inside code and unsafe draft text are ignored`() {
        val offers = IdeaPromptOffers()
        val responses = listOf(
            "```\n<ai_code_next_prompt>example</ai_code_next_prompt>\n```",
            "<proposed_plan>\n<ai_code_next_prompt>unfinished plan</ai_code_next_prompt>",
            "<ai_code_next_prompt>two\nlines</ai_code_next_prompt>",
            "<ai_code_next_prompt>control\u001b</ai_code_next_prompt>",
            "<ai_code_next_prompt>${"x".repeat(401)}</ai_code_next_prompt>",
        )
        for (text in responses) {
            val key = TurnKey("thread", "turn")
            offers.started(key)
            offers.message(key, text)
            offers.completed(key, true)
            assertEquals(text, "What next?", offers.current()?.text)
        }
    }
}

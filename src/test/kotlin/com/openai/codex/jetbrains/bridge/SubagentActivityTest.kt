package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubagentActivityTest {
    private val activity = SubagentActivity()

    @Test
    fun liveDescendantsKeepTheirFinishedParentAsAHeading() {
        activity.attach("root")
        status("nested", "active", "waitingOnUserInput")
        start("parent", "nested", "/inspect/check", "worker-model")
        start("foreign", "unrelated", "/other", "other-model")
        assertTrue(activity.view().rows.isEmpty())

        val reads = start("root", "parent", "/inspect", "parent-model")
        assertEquals(setOf("parent", "nested"), reads.map { it.objectAt("params")?.stringAt("threadId") }.toSet())
        status("parent", "idle")
        val rows = activity.view().rows
        assertEquals(listOf("parent", "nested"), rows.map { it.id })
        assertNull(rows[0].state)
        assertEquals(1, rows[1].depth)
        assertEquals("worker-model", rows[1].model)
        assertEquals(SubagentState.WAITING_FOR_INPUT, rows[1].state)

        status("nested", "idle")
        assertTrue(activity.view().rows.isEmpty())
    }

    @Test
    fun hydrationPaginatesAndCannotUndoLiveStatusOrReplaceTheNewDialog() {
        val initial = checkNotNull(activity.attach("resumed"))
        assertEquals("thread/list", initial.stringAt("method"))
        assertEquals("resumed", initial.objectAt("params")?.stringAt("ancestorThreadId"))
        assertEquals(json("""{"k":["subAgentThreadSpawn"]}""")["k"], initial.objectAt("params")?.get("sourceKinds"))
        status("finished", "idle")
        val page = reply(initial, """{"data":[
          {"id":"finished","parentThreadId":"resumed","status":{"type":"active"}},
          {"id":"working","parentThreadId":"resumed","agentNickname":"Scout","model":"m","preview":"Find references",
          "status":{"type":"active","activeFlags":["waitingOnApproval"]}}
        ],"nextCursor":"more"}""").single()

        val row = activity.view().rows.single()
        assertEquals("Scout", row.name)
        assertEquals("Find references", row.task)
        assertEquals(SubagentState.WAITING_FOR_APPROVAL, row.state)
        assertEquals("more", page.objectAt("params")?.stringAt("cursor"))

        activity.attach("new")
        reply(page, """{"data":[{"id":"stale","parentThreadId":"resumed","status":{"type":"active"}}]}""")
        assertTrue(activity.view().rows.isEmpty())
        assertTrue(start("resumed", "stale", "/stale", "m").isEmpty())
    }

    @Test
    fun assignmentAndWaitingStatusUseTheReportedAgentAndClearAtTurnEnd() {
        activity.attach("root")
        val read = notify("item/completed", """{"threadId":"root","item":{
          "id":"spawn","type":"collabAgentToolCall","tool":"spawnAgent","senderThreadId":"root",
          "receiverThreadIds":["child"],"status":"completed","prompt":"Inspect the change\nReturn findings",
          "model":"requested","agentsStates":{"child":{"status":"running"}}}}""").single()
        assertNull(activity.view().rows.single().model)
        reply(read, """{"thread":{"id":"child","parentThreadId":"root","agentNickname":"Scout","model":"resolved",
          "status":{"type":"active"}}}""")
        assertEquals("resolved", activity.view().rows.single().model)
        assertEquals("Inspect the change\nReturn findings", activity.view().rows.single().task)

        notify("item/started", """{"threadId":"root","item":{"id":"r","type":"collabAgentToolCall",
          "tool":"wait","senderThreadId":"root","receiverThreadIds":["child"]}}""")
        assertEquals(SubagentState.WORKING, activity.view().rows.single().state)
        val childWait = """{"threadId":"child","turnId":"turn","item":{"id":"w","type":"collabAgentToolCall",
          "tool":"wait","senderThreadId":"child","receiverThreadIds":[]}}"""
        notify("item/started", childWait)
        assertEquals(SubagentState.WAITING_FOR_MESSAGE, activity.view().rows.single().state)
        notify("item/completed", childWait)
        assertEquals(SubagentState.WORKING, activity.view().rows.single().state)
        notify("item/started", childWait.replace("[]", """["grandchild"]"""))
        assertEquals(SubagentState.WAITING_FOR_SUBAGENTS, activity.view().rows.single().state)
        notify("turn/completed", """{"threadId":"child","turn":{"id":"turn","status":"interrupted"}}""")
        assertEquals(SubagentState.WORKING, activity.view().rows.single().state)
        status("child", "idle")
        assertTrue(activity.view().rows.isEmpty())
    }

    @Test
    fun lateParentCompletionCannotHideAChildWorkingOnAnotherTurn() {
        activity.attach("root")
        start("root", "child", "/check", "m")
        status("child", "active")
        notify("item/completed", """{"threadId":"root","item":{
          "type":"subAgentActivity","id":"subagent-completed-old","agentThreadId":"child","kind":"completed"}}""")

        assertEquals(SubagentState.WORKING, activity.view().rows.single().state)
        status("child", "idle")
        assertTrue(activity.view().rows.isEmpty())
    }

    @Test
    fun inheritedPreviewIsNotShownAsTheForkedChildAssignment() {
        val list = checkNotNull(activity.attach("root"))
        reply(list, """{"data":[{"id":"child","parentThreadId":"root","preview":"Parent prompt","forkedFromId":"root",
          "source":{"subAgent":{"thread_spawn":{"agent_path":"/inspect"}}},"status":{"type":"active"}}]}""")
        assertEquals("inspect", activity.view().rows.single().name)
        assertNull(activity.view().rows.single().task)
        activity.close()
        assertTrue(activity.view().rows.isEmpty())
        assertNull(activity.attach("new"))
    }

    private fun start(parent: String, id: String, path: String, model: String) = notify(
        "item/completed", """{"threadId":"$parent","item":{"type":"subAgentActivity","id":"spawn-$id",
          "agentThreadId":"$id","agentPath":"$path","kind":"started","model":"$model"}}""",
    )

    private fun status(id: String, type: String, vararg flags: String) = notify(
        "thread/status/changed", """{"threadId":"$id","status":{"type":"$type",
          "activeFlags":[${flags.joinToString(",") { "\"$it\"" }}]}}""",
    )

    private fun reply(request: JsonObject, result: String): List<JsonObject> {
        val id = request.getValue("id") as JsonPrimitive
        return activity.reply(id, json(result))
    }

    private fun notify(method: String, params: String) = activity.notification(method, json(params))

    private fun json(raw: String) = Json.parseToJsonElement(raw).jsonObject
}

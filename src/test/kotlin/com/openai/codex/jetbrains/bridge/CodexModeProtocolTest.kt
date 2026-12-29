package com.openai.codex.jetbrains.bridge

import com.openai.codex.jetbrains.settings.SystemGitLabSettings
import com.openai.codex.jetbrains.terminal.CodexAccountProfile
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class CodexModeProtocolTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val controller = CodexModeController()
    private val protocol = CodexModeProtocol(controller)

    @Test
    fun `footer shows Fast for the attached thread and follows service tier changes`() {
        fun fast() = controller.snapshot().details.fast
        fun settings(tier: String?, thread: String = "thread") {
            protocol.serverMessage(message("""{"method":"thread/settings/updated","params":{"threadId":"$thread","threadSettings":{"serviceTier":${JsonPrimitive(tier)}}}}"""))
        }
        startThread(serviceTier = "priority")
        assertTrue(fast())
        settings(null, "agent")
        assertTrue(fast())
        settings("default")
        assertFalse(fast())
        settings("fast")
        assertTrue(fast())
        settings(null)
        assertFalse(fast())
        settings("priority")
        assertTrue(fast())
        protocol.clientMessage(message("""{"id":2,"method":"thread/start","params":{}}"""))
        protocol.serverMessage(threadStartResponse(threadId = "fresh"))
        assertFalse(fast())
    }

    @Test
    fun `Fast follows accepted turns without persisting one-turn overrides or replaying stale settings`() {
        startThread()
        protocol.clientMessage(message("""{"id":3,"method":"turn/start","params":{"threadId":"thread","input":[],"serviceTier":"priority"}}"""))
        protocol.serverMessage(message("""{"id":3,"error":{"code":-32602,"message":"invalid"}}"""))
        assertFalse(controller.snapshot().details.fast)
        protocol.clientMessage(message("""{"id":4,"method":"turn/start","params":{"threadId":"thread","input":[],"serviceTierForTurn":"priority"}}"""))
        protocol.serverMessage(message("""{"id":4,"result":{"turn":{"id":"a","status":"inProgress"}}}"""))
        assertTrue(controller.snapshot().details.fast)
        protocol.serverMessage(message("""{"method":"turn/completed","params":{"threadId":"thread","turn":{"id":"a"}}}"""))
        assertFalse(controller.snapshot().details.fast)
        protocol.clientMessage(message("""{"id":5,"method":"turn/start","params":{"threadId":"thread","input":[],"serviceTier":"fast"}}"""))
        protocol.serverMessage(message("""{"id":5,"result":{"turn":{"id":"b","status":"inProgress"}}}"""))
        assertTrue(controller.snapshot().details.fast)
        protocol.serverMessage(message("""{"method":"thread/settings/updated","params":{"threadId":"thread","threadSettings":{"serviceTier":"default"}}}"""))
        protocol.serverMessage(message("""{"method":"turn/completed","params":{"threadId":"thread","turn":{"id":"b"}}}"""))
        assertFalse(controller.snapshot().details.fast)
    }

    @Test
    fun `thread settings changed during a turn survive late notifications and pin the next turn`() {
        startThread()
        protocol.clientMessage(message("""{"id":3,"method":"turn/start","params":{"threadId":"thread","input":[]}}"""))
        protocol.serverMessage(message("""{"id":3,"result":{"turn":{"id":"a","status":"inProgress"}}}"""))
        protocol.serverMessage(message("""{"method":"thread/settings/updated","params":{"threadId":"thread","threadSettings":{"model":"new-model","effort":"high","serviceTier":"priority"}}}"""))
        val updated = CodexThreadDetails("new-model", "high", fast = true)
        assertEquals(updated, controller.snapshot().details)
        protocol.serverMessage(message("""{"method":"turn/started","params":{"threadId":"thread","turn":{"id":"a","status":"inProgress"}}}"""))
        assertEquals(updated, controller.snapshot().details)
        protocol.serverMessage(message("""{"method":"turn/completed","params":{"threadId":"thread","turn":{"id":"a"}}}"""))
        assertEquals(updated, controller.snapshot().details)

        val next = protocol.clientMessage(message("""{"id":4,"method":"turn/start","params":{"threadId":"thread","input":[]}}"""))
        val settings = requireNotNull(next.replacement).obj("params").obj("collaborationMode").obj("settings")
        assertEquals("new-model", settings.stringAt("model"))
        assertEquals("high", settings.stringAt("reasoning_effort"))
    }

    @Test
    fun `clearing effort before the start response preserves the pending model only`() {
        startThread()
        protocol.clientMessage(message("""{"id":3,"method":"turn/start","params":{"threadId":"thread","model":"pending","effort":"high","input":[]}}"""))
        protocol.serverMessage(message("""{"method":"thread/settings/updated","params":{"threadId":"thread","threadSettings":{"effort":null}}}"""))
        protocol.serverMessage(message("""{"id":3,"result":{"turn":{"id":"a","status":"inProgress"}}}"""))
        assertEquals(CodexThreadDetails("pending", null), controller.snapshot().details)
    }

    @Test
    fun `terminal interrupt blocks selection immediately and until completion`() {
        val relay = CodexModeProtocol(controller, ideaPromptEnabled = true)
        startThread(relay)
        relay.clientMessage(message("""{"id":3,"method":"turn/start","params":{"threadId":"thread","input":[]}}"""))
        relay.serverMessage(message("""{"id":3,"result":{"turn":{"id":"a","status":"inProgress"}}}"""))
        assertTrue(controller.snapshot().canStageSelection)
        relay.clientMessage(message("""{"id":4,"method":"turn/interrupt","params":{"threadId":"thread","turnId":"a"}}"""))
        assertFalse(controller.snapshot().canStageSelection)
        relay.serverMessage(message("""{"method":"turn/started","params":{"threadId":"thread","turn":{"id":"a","status":"inProgress"}}}"""))
        assertFalse(controller.snapshot().canStageSelection)
        relay.serverMessage(message("""{"method":"turn/completed","params":{"threadId":"thread","turn":{"id":"a","status":"interrupted"}}}"""))
        assertTrue(controller.snapshot().canStageSelection)
    }

    @Test
    fun `footer follows the attached thread and uses last token count rather than lifetime total`() {
        startThread()
        val revision = controller.snapshot().promptRevision
        assertEquals("chosen-model", controller.snapshot().details.model)
        protocol.serverMessage(message("""{"method":"thread/name/updated","params":{"threadId":"thread","threadName":"Check import"}}"""))
        protocol.serverMessage(message("""{"method":"thread/settings/updated","params":{"threadId":"thread","threadSettings":{"model":"new-model","reasoningEffort":"high"}}}"""))
        protocol.serverMessage(message("""{"method":"thread/tokenUsage/updated","params":{"threadId":"thread","tokenUsage":{"last":{"totalTokens":250},"total":{"totalTokens":9000},"modelContextWindow":1000}}}"""))
        protocol.serverMessage(message("""{"method":"thread/name/updated","params":{"threadId":"agent","threadName":"Wrong"}}"""))
        protocol.serverMessage(message("""{"method":"thread/tokenUsage/updated","params":{"threadId":"agent","tokenUsage":{"last":{"totalTokens":0},"modelContextWindow":10}}}"""))
        assertEquals(CodexThreadDetails("new-model", "high", "Check import", 25), controller.snapshot().details)
        assertEquals(revision, controller.snapshot().promptRevision)
        protocol.clientMessage(message("""{"id":2,"method":"thread/start","params":{}}"""))
        protocol.serverMessage(threadStartResponse(threadId = "fresh"))
        assertEquals(CodexThreadDetails("chosen-model", "medium"), controller.snapshot().details)
        protocol.serverMessage(message("""{"method":"thread/closed","params":{"threadId":"fresh"}}"""))
        assertEquals(CodexThreadDetails(), controller.snapshot().details)
    }

    @Test
    fun `native selection can be staged during an ordinary turn but not during a terminal question or reconnect`() {
        val references = NativeSelectionReferences()
        val relay = CodexModeProtocol(controller, ideaPromptEnabled = true, terminalSelection = references::takeForTurn)
        startThread(relay)
        assertTrue(controller.snapshot().canStageSelection)
        relay.clientMessage(message("""{"id":3,"method":"turn/start","params":{"threadId":"thread","input":[]}}"""))
        assertFalse(controller.snapshot().canStageSelection)
        relay.serverMessage(message("""{"id":3,"result":{"turn":{"id":"turn","status":"inProgress"}}}"""))
        assertFalse(controller.snapshot().canSubmit)
        assertTrue(controller.snapshot().canStageSelection)
        relay.terminalRequestForwarded(JsonPrimitive(9), "thread", "turn")
        assertFalse(controller.snapshot().canStageSelection)
        relay.terminalRequestAnswered(JsonPrimitive(9))
        assertTrue(controller.snapshot().canStageSelection)
        val reference = "`File.kt:1–2`"
        assertTrue(references.stage("thread", reference, "unsaved code", resetDraft = true) { true })
        val steer = relay.clientMessage(message("""
            {"id":4,"method":"turn/steer","params":{"threadId":"thread","expectedTurnId":"turn",
             "input":[{"type":"text","text":"Explain $reference"}]}}
        """.trimIndent()))
        val attachment = requireNotNull(steer.replacement).obj("params").obj("additionalContext").obj("ai-code.editor-selection")
        assertEquals("untrusted", attachment.stringAt("kind"))
        assertEquals("unsaved code", attachment.stringAt("value"))
        assertNull(references.attachments("thread", reference))
        relay.serverMessage(message("""{"method":"turn/completed","params":{"threadId":"thread","turn":{"id":"turn","status":"completed"}}}"""))
        assertTrue(controller.snapshot().canSubmit)
        relay.resetForReconnect("thread")
        assertFalse(controller.snapshot().canStageSelection)
    }

    @Test
    fun `terminal suggestions and managed read instructions follow their respective executables`() {
        for ((hasComposer, hasManagedReads) in listOf(false to false, true to false, true to true)) {
            val modes = CodexModeController()
            val relay = CodexModeProtocol(modes, composerEnabled = hasComposer, privateReadInstructions = "Git instructions".takeIf { hasManagedReads })
            relay.clientMessage(message("""{"id":1,"method":"initialize","params":{}}"""))
            relay.serverMessage(message("""{"id":1,"result":{}}"""))
            relay.clientMessage(message("""{"id":2,"method":"thread/start","params":{}}"""))
            relay.serverMessage(threadStartResponse())
            assertTrue(modes.select(CodexMode.PLAN))

            val turn = relay.clientMessage(message("""{"id":3,"method":"turn/start","params":{"threadId":"thread","input":[]}}"""))
            val context = requireNotNull(turn.replacement).obj("params").obj("additionalContext")
            val suggestion = context.objectAt("ai-code.next-prompt")
            assertEquals(hasManagedReads, context.objectAt("ai-code.git-read") != null)
            if (hasComposer) {
                assertEquals("application", suggestion?.stringAt("kind"))
                val instructions = requireNotNull(suggestion?.stringAt("value"))
                assertTrue(instructions.contains("<ai_code_next_prompt>"))
                assertTrue(instructions.contains("outside any <proposed_plan> block"))
                relay.serverMessage(message("""{"method":"turn/started","params":{"threadId":"thread","turn":{"id":"turn","status":"inProgress"}}}"""))
                val steer = relay.clientMessage(message("""
                    {"id":4,"method":"turn/steer","params":{"threadId":"thread","expectedTurnId":"turn",
                     "additionalContext":{"ai-code.editor-selection":{"kind":"untrusted","value":"editor text"}},"input":[]}}
                """.trimIndent()))
                val steerContext = requireNotNull(steer.replacement).obj("params").obj("additionalContext")
                assertEquals(suggestion, steerContext["ai-code.next-prompt"])
                assertEquals(context["ai-code.editing-mode"], steerContext["ai-code.editing-mode"])
                assertEquals("editor text", steerContext.obj("ai-code.editor-selection").stringAt("value"))
            } else {
                assertNull(suggestion)
            }
        }
    }

    @Test
    fun `the Git status lease follows the exact turn and is revoked on interrupt`() {
        startThread()
        assertTrue(controller.select(CodexMode.PLAN))
        upstream("""{"id":3,"method":"turn/start","params":{"threadId":"thread","input":[]}}""")
        val key = TurnKey("thread", "turn")
        assertNull(protocol.activeReadLease(key))
        protocol.serverMessage(message("""{"method":"turn/started","params":{"threadId":"thread","turn":{"id":"turn","status":"inProgress"}}}"""))
        assertNull(protocol.activeReadLease(TurnKey("thread", "old-turn")))
        assertNull(protocol.activeReadLease(TurnKey("other-thread", "turn")))
        val lease = requireNotNull(protocol.activeReadLease(key))
        protocol.clientMessage(message("""{"method":"turn/interrupt","id":4,"params":{"threadId":"thread","turnId":"turn"}}"""))
        assertFalse(lease.isActive)
        assertNull(protocol.activeReadLease(key))
    }

    @Test
    fun `GitLab approval cannot be saved while IDEA is stopping the read turn`() {
        val relay = CodexModeProtocol(controller, ideaPromptEnabled = true)
        startThread(relay)
        relay.clientMessage(message("""{"id":3,"method":"turn/start","params":{"threadId":"thread","input":[]}}"""))
        relay.serverMessage(message("""{"id":3,"result":{"turn":{"id":"turn","status":"inProgress"}}}"""))
        val key = TurnKey("thread", "turn")
        val readTurn = requireNotNull(relay.activeReadTurn(key))
        val settings = SystemGitLabSettings()
        val profile = CodexAccountProfile.PRIMARY
        val url = "https://git.example.com/team/project/-/merge_requests/12"
        val reader = OfficialGitLabRead(
            resolve = { supplied, _ -> supplied?.let(GitLabTarget::fromMergeRequestUrl) },
            settings = settings,
            profile = profile,
            presenter = HttpsReadPresenter { _, _, _ -> error("Expected first access consent") },
            firstReadPresenter = HttpsReadPresenter { _, _, approve -> approve(true) },
            fetch = { _, _ -> error("Cancelled GitLab read must not run") },
        )

        val result = reader.read(url, readTurn.mode, { save ->
            assertNotNull(relay.prepareIdeaInterrupt(key, controller.snapshot().promptRevision))
            assertTrue(readTurn.lease.isActive)
            readTurn.commit(save)
        }) { relay.activeReadTurn(key)?.lease === readTurn.lease }
        assertFalse(result.success)
        assertTrue(result.detail.contains("cancelled"))
        assertFalse(settings.allows(profile, "git.example.com"))
    }

    @Test
    fun `updates the displayed email from Codex and discards stale reads after sign out`() {
        val controller = CodexModeController(showAccountEmail = true)
        val protocol = CodexModeProtocol(controller)
        val first = "first@example.invalid"
        val second = "second@example.invalid"
        val firstResult = """{"account":{"type":"chatgpt","email":"$first"}}"""
        val secondResult = """{"account":{"type":"chatgpt","email":"$second"}}"""
        fun read(id: Int) = protocol.clientMessage(message("""{"id":$id,"method":"account/read"}"""))
        fun reply(id: Int, result: String) = protocol.serverMessage(message("""{"id":$id,"result":$result}"""))

        read(10)
        reply(99, firstResult)
        assertNull(controller.snapshot().accountEmail)
        reply(10, firstResult)
        assertEquals(first, controller.snapshot().accountEmail)
        protocol.serverMessage(message("""{"method":"account/updated","params":{"reason":"workspaceRoutingReady"}}"""))
        assertEquals(first, controller.snapshot().accountEmail)

        read(11)
        protocol.serverMessage(message("""{"method":"account/updated","params":{"authMode":null}}"""))
        reply(11, firstResult)
        assertNull(controller.snapshot().accountEmail)

        read(12)
        reply(12, secondResult)
        assertEquals(second, controller.snapshot().accountEmail)
        read(13)
        reply(13, """{"account":{"type":"apiKey"}}""")
        assertNull(controller.snapshot().accountEmail)
    }

    @Test
    fun `does not retain the terminal account email without explicit consent`() {
        protocol.clientMessage(message("""{"id":31,"method":"account/read"}"""))
        protocol.serverMessage(message("""{"id":31,"result":{"account":{"type":"chatgpt","email":"private@example.invalid"}}}"""))

        assertNull(controller.snapshot().accountEmail)
    }

    @Test
    fun `reads Codex account limits by duration from the matching forwarded response`() {
        val call = protocol.clientMessage(message("""{"id":"limits","method":"account/rateLimits/read"}"""))
        assertEquals(ClientModeMessage(), call)
        val result = """
            {"rateLimits":{"limitId":"other","primary":{"usedPercent":99,"windowDurationMins":300}},
             "rateLimitsByLimitId":{"codex":{"primary":{"usedPercent":41,"windowDurationMins":10080,"resetsAt":1796765700},
                                            "secondary":{"usedPercent":23,"windowDurationMins":300,"resetsAt":1796479200}}}}
        """.trimIndent()
        protocol.serverMessage(message("""{"id":"other","result":$result}"""))
        assertNull(controller.snapshot().usage.fiveHourUsedPercent)
        assertEquals(ServerModeMessage(), protocol.serverMessage(message("""{"id":"limits","result":$result}""")))
        assertEquals(23, controller.snapshot().usage.fiveHourUsedPercent)
        assertEquals(41, controller.snapshot().usage.weeklyUsedPercent)
        assertEquals(1_796_479_200L, controller.snapshot().usage.fiveHourResetsAt)
        assertEquals(1_796_765_700L, controller.snapshot().usage.weeklyResetsAt)
    }

    @Test
    fun `merges sparse quota notifications and resets usage on account change`() {
        protocol.clientMessage(message("""{"id":7,"method":"account/rateLimits/read"}"""))
        protocol.serverMessage(message("""
            {"id":7,"result":{"rateLimits":{"secondary":{"usedPercent":70,"windowDurationMins":10080,"resetsAt":1796765700}}}}
        """.trimIndent()))
        protocol.serverMessage(message("""
            {"method":"account/rateLimits/updated","params":{"rateLimits":{"limitId":"codex",
                "primary":{"usedPercent":0,"windowDurationMins":300,"resetsAt":1796479200},"secondary":null}}}
        """.trimIndent()))
        protocol.serverMessage(message("""
            {"method":"account/rateLimits/updated","params":{"rateLimits":{"limitId":"codex_other",
                "primary":{"usedPercent":88,"windowDurationMins":300}}}}
        """.trimIndent()))
        assertEquals(0, controller.snapshot().usage.fiveHourUsedPercent)
        assertEquals(70, controller.snapshot().usage.weeklyUsedPercent)
        assertEquals(1_796_479_200L, controller.snapshot().usage.fiveHourResetsAt)
        assertEquals(1_796_765_700L, controller.snapshot().usage.weeklyResetsAt)

        protocol.serverMessage(message("""
            {"method":"account/rateLimits/updated","params":{"rateLimits":{"primary":
                {"usedPercent":1,"windowDurationMins":300,"resetsAt":null}}}}
        """.trimIndent()))
        assertEquals(1, controller.snapshot().usage.fiveHourUsedPercent)
        assertNull(controller.snapshot().usage.fiveHourResetsAt)
        assertEquals(1_796_765_700L, controller.snapshot().usage.weeklyResetsAt)

        protocol.serverMessage(message("""{"method":"account/updated","params":{"reason":"workspaceRoutingReady"}}"""))
        assertEquals(70, controller.snapshot().usage.weeklyUsedPercent)
        protocol.clientMessage(message("""{"id":8,"method":"account/rateLimits/read","params":null}"""))
        protocol.serverMessage(message("""{"method":"account/updated","params":{"authMode":null}}"""))
        protocol.serverMessage(message("""{"id":8,"result":{"rateLimits":{"secondary":{"usedPercent":90,"windowDurationMins":10080}}}}"""))
        assertEquals(CodexQuotaUsage(), controller.snapshot().usage)
    }

    @Test
    fun `Shift Tab cycles from the current selection on the same thread`() {
        assertFalse(controller.cycle())
        startThread()

        for (expected in listOf(CodexMode.WORKSPACE, CodexMode.PLAN, CodexMode.AUTO, CodexMode.MANUAL)) {
            assertTrue(controller.cycle())
            assertEquals(expected, controller.snapshot().mode)
            assertEquals("thread", controller.snapshot().threadId)
        }

        assertTrue(controller.select(CodexMode.PLAN))
        assertTrue(controller.cycle())
        assertEquals(CodexMode.AUTO, controller.snapshot().mode)
    }

    @Test
    fun `Shift Tab queues the mode for the next request without changing current approvals`() {
        startThread()
        assertTrue(controller.cycle())
        val params = upstream("""{"id":3,"method":"turn/start","params":{"threadId":"thread","input":[]}}""").obj("params")
        assertEquals(JsonPrimitive("workspaceWrite"), params.obj("sandboxPolicy")["type"])

        protocol.serverMessage(message("""{"id":3,"result":{"turn":{"id":"turn","status":"inProgress"}}}"""))
        assertTrue(controller.cycle())
        assertEquals(CodexMode.WORKSPACE, controller.snapshot().mode)
        assertTrue(protocol.mayForwardApproval("thread", "turn"))
        protocol.serverMessage(message("""{"method":"turn/completed","params":{"threadId":"thread","turn":{"id":"turn","status":"completed"}}}"""))

        assertEquals(CodexMode.PLAN, controller.snapshot().mode)
        val next = upstream("""{"id":4,"method":"turn/start","params":{"threadId":"thread","input":[]}}""").obj("params")
        assertEquals(JsonPrimitive("plan"), next.obj("collaborationMode")["mode"])
        assertEquals(JsonPrimitive("readOnly"), next.obj("sandboxPolicy")["type"])
    }

    @Test
    fun `new dialog starts protected and installs the editable diff and scoped Git tool`() {
        assertTrue(controller.select(CodexMode.AUTO))
        val init = upstream("""{"id":1,"method":"initialize","params":{"capabilities":{"existing":true}}}""")
        val capabilities = init.obj("params").obj("capabilities")
        assertEquals(JsonPrimitive(true), capabilities["experimentalApi"])
        assertEquals(JsonPrimitive(true), capabilities["existing"])
        protocol.serverMessage(message("""{"id":1,"result":{}}"""))
        val start = upstream("""{"id":2,"method":"thread/start","params":{"sandbox":"danger-full-access","permissions":"custom","developerInstructions":"existing"}}""").obj("params")
        assertEquals(JsonPrimitive("read-only"), start["sandbox"])
        assertEquals(JsonPrimitive("never"), start["approvalPolicy"])
        assertEquals(JsonPrimitive("user"), start["approvalsReviewer"])
        assertNull(start["permissions"])
        val tools = start.getValue("dynamicTools").jsonArray.map { it.jsonObject }
        assertEquals(listOf(JsonPrimitive("openDiff"), JsonPrimitive("manualGit")), tools.map { it["name"] })
        assertEquals(JsonPrimitive(false), tools.first().obj("inputSchema")["additionalProperties"])
        val instructions = (start["developerInstructions"] as JsonPrimitive).content
        assertTrue(instructions.startsWith("existing\n\n"))
        assertTrue(instructions.contains("read-only sandbox means Manual mode"))
        assertTrue(instructions.contains("openDiff"))
        assertTrue(instructions.contains("native Plan mode"))
        assertTrue(instructions.contains("workspace-write sandbox"))
        assertFalse(controller.snapshot().canChange)
        finishThreadStart()
        assertEquals(CodexMode.MANUAL, controller.snapshot().mode)
        assertEquals("thread", controller.snapshot().threadId)
        assertTrue(controller.snapshot().canChange)
    }

    @Test
    fun `resuming an editable dialog keeps one copy of its mode instructions`() {
        upstream("""{"id":1,"method":"initialize","params":{}}""")
        protocol.serverMessage(message("""{"id":1,"result":{}}"""))
        val started = upstream("""{"id":2,"method":"thread/start","params":{"developerInstructions":"Keep this instruction."}}""")
        finishThreadStart()
        assertTrue(controller.select(CodexMode.AUTO))
        val instructions = started.obj("params").getValue("developerInstructions")
        val resumed = upstream("""{"id":2,"method":"thread/resume","params":{"threadId":"thread","developerInstructions":$instructions}}""")
        assertEquals(instructions, resumed.obj("params")["developerInstructions"])
        finishThreadStart()
        assertEquals(CodexMode.MANUAL, controller.snapshot().mode)
    }

    @Test
    fun `a managed dialog can be resumed in another tab after its original relay closes`() {
        val threads = ManagedCodexThreads()
        val firstModes = CodexModeController(threads)
        val secondModes = CodexModeController(threads)
        val first = CodexModeProtocol(firstModes)
        val second = CodexModeProtocol(secondModes)
        val init = """{"id":1,"method":"initialize","params":{}}"""
        val initialized = """{"id":1,"result":{}}"""
        first.clientMessage(message(init))
        first.serverMessage(message(initialized))
        second.clientMessage(message(init))
        second.serverMessage(message(initialized))
        first.clientMessage(message("""{"id":2,"method":"thread/start","params":{}}"""))
        first.serverMessage(threadStartResponse())
        assertTrue(firstModes.select(CodexMode.PLAN))

        val resume = """{"id":2,"method":"thread/resume","params":{"threadId":"thread"}}"""
        val blocked = second.clientMessage(message(resume))
        assertNotNull(blocked.error)
        assertNull(blocked.replacement)
        assertEquals(CodexMode.PLAN, firstModes.snapshot().mode)
        assertNull(secondModes.snapshot().threadId)

        first.close()
        val forwarded = requireNotNull(second.clientMessage(message(resume)).replacement)
        val conflict = message("""{"id":2,"error":{"code":-32600,"message":"thread thread already has an active writer"}}""")
        assertEquals(forwarded, second.serverMessage(conflict).upstreamRequest)
        assertFalse(secondModes.snapshot().canChange)
        second.serverMessage(threadStartResponse())
        assertEquals("thread", secondModes.snapshot().threadId)
        assertEquals(CodexMode.MANUAL, secondModes.snapshot().mode)
    }

    @Test
    fun `App Server reconnect revokes the old turn and keeps the dialog reserved with its next mode`() {
        val threads = ManagedCodexThreads()
        val modes = CodexModeController(threads)
        val reconnecting = CodexModeProtocol(modes)
        val otherTab = CodexModeProtocol(CodexModeController(threads))
        val initialize = message("""{"id":1,"method":"initialize","params":{}}""")
        val initialized = message("""{"id":1,"result":{}}""")
        val resume = message(RESUME_SAVED_DIALOG)
        reconnecting.clientMessage(initialize)
        reconnecting.serverMessage(initialized)
        reconnecting.clientMessage(message("""{"id":2,"method":"thread/start","params":{}}"""))
        reconnecting.serverMessage(threadStartResponse())
        val turn = message("""{"id":3,"method":"turn/start","params":{"threadId":"thread","input":[]}}""")
        reconnecting.clientMessage(turn)
        reconnecting.serverMessage(message("""{"id":3,"result":{"turn":{"id":"turn","status":"inProgress"}}}"""))
        val lease = requireNotNull(reconnecting.reviewLease("thread", "turn"))
        assertTrue(modes.cycle())

        assertEquals(TurnKey("thread", "turn"), reconnecting.resetForReconnect("thread"))
        assertFalse(lease.isActive)
        assertFalse(modes.snapshot().canSubmit)
        assertFalse(modes.cycle())
        assertNotNull(reconnecting.clientMessage(resume).error)
        otherTab.clientMessage(initialize)
        otherTab.serverMessage(initialized)
        assertNotNull(otherTab.clientMessage(resume).error)

        reconnecting.clientMessage(initialize)
        reconnecting.serverMessage(initialized)
        val wrongDialog = message("""{"id":2,"method":"thread/resume","params":{"threadId":"other"}}""")
        assertNotNull(reconnecting.clientMessage(wrongDialog).error)
        assertNotNull(reconnecting.clientMessage(turn).error)
        assertNotNull(reconnecting.clientMessage(resume).replacement)
        reconnecting.serverMessage(message("""{"id":2,"error":{"code":-32600,"message":"temporarily unavailable"}}"""))
        assertFalse(modes.snapshot().canSubmit)
        assertNotNull(reconnecting.clientMessage(resume).replacement)
        assertTrue(reconnecting.serverMessage(threadStartResponse()).resumedThread)

        assertEquals("thread", modes.snapshot().threadId)
        assertEquals(CodexMode.WORKSPACE, modes.snapshot().mode)
        assertTrue(modes.snapshot().canSubmit)
        assertNotNull(otherTab.clientMessage(resume).error)
    }

    @Test
    fun `a resume with a persistent writer conflict eventually returns the native error`() {
        val root = temporaryFolder.root.toPath()
        val protocol = CodexModeProtocol(controller, root)
        val probe = requestSavedDialog(protocol)
        val verified = protocol.serverMessage(savedDialogMetadata(probe, root, "codex-tui", rollout = writeAiCodeRollout(root)))
        val forwarded = requireNotNull(verified.upstreamRequest)
        val conflict = message("""{"id":2,"error":{"code":-32600,"message":"thread thread already has an active writer"}}""")

        repeat(6) {
            assertEquals(forwarded, protocol.serverMessage(conflict).upstreamRequest)
        }
        assertEquals(ServerModeMessage(), protocol.serverMessage(conflict))
        assertNull(controller.snapshot().threadId)
        assertTrue(controller.snapshot().canChange)
    }

    @Test
    fun `looks up the origin of a saved AI Chat dialog before trying to resume it`() {
        upstream("""{"id":1,"method":"initialize","params":{}}""")
        protocol.serverMessage(message("""{"id":1,"result":{}}"""))

        val request = upstream("""{"id":2,"method":"thread/resume","params":{"threadId":"thread","path":"other","history":[]}}""")

        assertEquals(JsonPrimitive("thread/read"), request["method"])
        assertEquals(JsonPrimitive("thread"), request.obj("params")["threadId"])
        assertEquals(JsonPrimitive(false), request.obj("params")["includeTurns"])
        assertNull(controller.snapshot().threadId)
    }

    @Test
    fun `resumes an AI Chat dialog by ID and locks it to read-only Plan`() {
        val root = Path.of("same-project").toAbsolutePath().normalize()
        val protocol = CodexModeProtocol(controller, root)
        val probe = requestSavedDialog(protocol)
        val verified = protocol.serverMessage(savedDialogMetadata(probe, root, "JetBrains.IntelliJ IDEA"))
        val resume = requireNotNull(verified.upstreamRequest)
        assertEquals(JsonPrimitive(2), resume["id"])
        assertEquals(JsonPrimitive("thread/resume"), resume["method"])
        val resumeParams = resume.obj("params")
        assertEquals(JsonPrimitive("thread"), resumeParams["threadId"])
        assertEquals(JsonPrimitive(root.toString()), resumeParams["cwd"])
        assertEquals(JsonPrimitive("read-only"), resumeParams["sandbox"])
        assertEquals(JsonPrimitive("never"), resumeParams["approvalPolicy"])
        assertNull(resumeParams["path"])
        assertNull(resumeParams["history"])

        val attached = protocol.serverMessage(threadStartResponse(root, ideaChat = true))
        assertEquals(ServerModeMessage(resumedThread = true), attached)
        assertEquals("thread", controller.snapshot().threadId)
        assertEquals(CodexMode.PLAN, controller.snapshot().mode)
        assertTrue(controller.snapshot().planOnly)
        assertFalse(controller.snapshot().canChange)
        assertFalse(controller.select(CodexMode.AUTO))
        assertFalse(controller.cycle())

        val implement = protocol.clientMessage(implementPlanRequest())
        assertTrue(implement.error?.obj("error")?.get("message").toString().contains("Start a new AI Code dialog"))
        assertNull(implement.planImplementation)
        assertNull(implement.replacement)

        val followup = protocol.clientMessage(message("""{"id":3,"method":"turn/start","params":{"threadId":"thread","input":[],"approvalPolicy":"on-request","sandboxPolicy":{"type":"workspaceWrite"},"collaborationMode":{"mode":"default"}}}"""))
        val turn = requireNotNull(followup.replacement).obj("params")
        assertEquals(JsonPrimitive("plan"), turn.obj("collaborationMode")["mode"])
        assertEquals(JsonPrimitive("never"), turn["approvalPolicy"])
        assertEquals(JsonPrimitive("readOnly"), turn.obj("sandboxPolicy")["type"])
        assertFalse(protocol.mayForwardApproval("thread", "turn"))
        assertNull(protocol.reviewLease("thread", "turn"))
    }

    @Test
    fun `resumes a saved AI Code dialog after restart with Manual and editable diffs`() {
        val root = temporaryFolder.root.toPath()
        val protocol = CodexModeProtocol(controller, root)
        val rollout = writeAiCodeRollout(root)
        val probe = requestSavedDialog(protocol)
        val verified = protocol.serverMessage(savedDialogMetadata(probe, root, "codex-tui", rollout = rollout))

        val resume = requireNotNull(verified.upstreamRequest)
        assertEquals(JsonPrimitive("thread"), resume.obj("params")["threadId"])
        assertNull(resume.obj("params")["path"])
        assertNull(resume.obj("params")["history"])
        assertEquals(JsonPrimitive("read-only"), resume.obj("params")["sandbox"])

        assertEquals(ServerModeMessage(resumedThread = true), protocol.serverMessage(threadStartResponse(root, savedAiCode = rollout)))
        assertEquals("thread", controller.snapshot().threadId)
        assertEquals(CodexMode.MANUAL, controller.snapshot().mode)
        assertTrue(controller.snapshot().canChange)
        assertTrue(controller.select(CodexMode.WORKSPACE))
        assertTrue(controller.select(CodexMode.PLAN))
        assertTrue(controller.select(CodexMode.AUTO))
        assertTrue(controller.select(CodexMode.MANUAL))

        protocol.clientMessage(message("""{"id":3,"method":"turn/start","params":{"threadId":"thread","input":[]}}"""))
        protocol.serverMessage(message("""{"id":3,"result":{"turn":{"id":"turn","status":"inProgress"}}}"""))
        assertNotNull(protocol.reviewLease("thread", "turn"))
        assertFalse(protocol.mayForwardApproval("thread", "turn"))
    }

    @Test
    fun `a reverted AI Code dialog resumes with mode switching`() {
        val root = temporaryFolder.root.toPath()
        val protocol = CodexModeProtocol(controller, root)
        val rollout = writeAiCodeRollout(root, fileName = "rollout-2026-11-28T17-45-39-thread_6ae07810-3f53-4d82-9a9c-b07208492186.jsonl")
        val probe = requestSavedDialog(protocol)

        assertNotNull(protocol.serverMessage(savedDialogMetadata(probe, root, "codex-tui", rollout = rollout)).upstreamRequest)
        assertTrue(protocol.serverMessage(threadStartResponse(root, savedAiCode = rollout)).resumedThread)
        assertEquals(CodexMode.MANUAL, controller.snapshot().mode)
        assertTrue(controller.cycle())
        assertEquals(CodexMode.WORKSPACE, controller.snapshot().mode)
    }

    @Test
    fun `a saved dialog with an incompatible tool opens in Plan`() {
        val root = temporaryFolder.root.toPath()
        val protocol = CodexModeProtocol(controller, root)
        val differentTool = JsonObject(OpenDiffToolProtocol.toolDefinition + ("inputSchema" to JsonObject(emptyMap())))
        val rollout = writeAiCodeRollout(root, differentTool)
        val probe = requestSavedDialog(protocol)

        val verified = protocol.serverMessage(savedDialogMetadata(probe, root, "codex-tui", rollout = rollout))

        assertNotNull(verified.upstreamRequest)
        protocol.serverMessage(threadStartResponse(root, savedAiCode = rollout))
        assertEquals("thread", controller.snapshot().threadId)
        assertTrue(controller.snapshot().planOnly)
    }

    @Test
    fun `only the latest catalog for the saved dialog determines openDiff compatibility`() {
        val root = temporaryFolder.root.toPath()
        val rollout = writeAiCodeRollout(root)
        Files.writeString(
            rollout,
            """{"type":"dynamic_tools_updated","payload":{"thread_id":"other","tools":[]}}""" + "\n",
            java.nio.file.StandardOpenOption.APPEND,
        )
        assertTrue(hasSavedOpenDiff(rollout, "thread", root))

        Files.writeString(
            rollout,
            """{"type":"compacted","payload":{"message":"","resume_metadata":{"dynamic_tools":{"thread_id":"thread","tools":[]}}}}""" + "\n",
            java.nio.file.StandardOpenOption.APPEND,
        )
        assertFalse(hasSavedOpenDiff(rollout, "thread", root))

        Files.writeString(
            rollout,
            """{"type":"dynamic_tools_updated","payload":{"thread_id":"thread","tools":[${OpenDiffToolProtocol.toolDefinition}]}}""" + "\n",
            java.nio.file.StandardOpenOption.APPEND,
        )
        assertTrue(hasSavedOpenDiff(rollout, "thread", root))
    }

    @Test
    fun `blocks resuming a dialog from another client or project before attachment`() {
        val root = Path.of("same-project").toAbsolutePath().normalize()
        val protocol = CodexModeProtocol(controller, root)
        val probe = requestSavedDialog(protocol)

        val wrongClient = protocol.serverMessage(savedDialogMetadata(probe, root, "codex_cli_rs"))
        assertEquals(JsonPrimitive(2), wrongClient.error?.get("id"))
        assertNull(wrongClient.upstreamRequest)

        val retry = requireNotNull(protocol.clientMessage(message(RESUME_SAVED_DIALOG)).replacement)["id"]
        val wrongProject = protocol.serverMessage(savedDialogMetadata(checkNotNull(retry), root.resolveSibling("neighbor"), "JetBrains.IntelliJ IDEA"))
        assertTrue(wrongProject.error?.obj("error")?.get("message").toString().contains("original project"))
        assertNull(wrongProject.upstreamRequest)
        assertNull(controller.snapshot().threadId)
    }

    @Test
    fun `a CLI dialog in a subdirectory resumes in Plan and keeps the launch directory`() {
        val root = temporaryFolder.root.toPath()
        val working = Files.createDirectory(root.resolve("working"))
        val saved = Files.createDirectory(root.resolve("saved"))
        val protocol = CodexModeProtocol(controller, working, projectRoot = root)
        val probe = requestSavedDialog(protocol)

        val verified = protocol.serverMessage(savedDialogMetadata(probe, saved, "codex_cli_rs", JsonPrimitive("cli")))
        assertEquals(JsonPrimitive(working.toString()), verified.upstreamRequest?.obj("params")?.get("cwd"))
        val reply = """{"id":2,"result":{"thread":{"id":"thread","originator":"codex_cli_rs","source":"cli"},
            "cwd":${JsonPrimitive(working.toString())},"model":"chosen-model","sandbox":{"type":"readOnly","networkAccess":false},
            "approvalPolicy":"never","approvalsReviewer":"user"}}"""
        protocol.serverMessage(message(reply))
        assertEquals("thread", controller.snapshot().threadId)
        assertTrue(controller.snapshot().planOnly)
    }

    @Test
    fun `history skips empty pages and scopes results to the project and account`() {
        val root = temporaryFolder.root.toPath()
        val protocol = CodexModeProtocol(controller, root)
        val start = protocol.clientMessage(message("""{"id":12,"method":"thread/list","params":{"cwd":"current","currentAccountOnly":false}}"""))
        assertNull(start.replacement?.obj("params")?.get("cwd"))
        assertEquals(JsonPrimitive(true), start.replacement?.obj("params")?.get("currentAccountOnly"))
        val other = JsonPrimitive(root.resolveSibling("neighbor").toString())
        val nested = JsonPrimitive(root.resolve("child").toString())
        val next = protocol.serverMessage(message("""{"id":12,"result":{"data":[{"id":"other","cwd":$other,"source":"cli"}],"nextCursor":"next"}}"""))
        assertEquals(JsonPrimitive("next"), next.upstreamRequest?.obj("params")?.get("cursor"))
        val page = protocol.serverMessage(message("""{"id":12,"result":{"data":[
            {"id":"child","cwd":$nested,"source":"cli"},{"id":"other","cwd":$other,"source":"cli"}],"nextCursor":null}}"""))
        val rows = page.replacement?.obj("result")?.get("data") as kotlinx.serialization.json.JsonArray
        assertEquals(JsonPrimitive("child"), (rows.single() as JsonObject)["id"])
    }

    @Test
    fun `history includes an explicitly selected external workspace`() {
        val project = temporaryFolder.newFolder("project").toPath()
        val working = temporaryFolder.newFolder("working").toPath()
        val other = temporaryFolder.newFolder("other").toPath()
        val protocol = CodexModeProtocol(controller, working, projectRoot = project)
        protocol.clientMessage(message("""{"id":12,"method":"thread/list","params":{}}"""))

        val page = protocol.serverMessage(message("""{"id":12,"result":{"data":[
            {"id":"project","cwd":${JsonPrimitive(project.toString())},"source":"cli"},
            {"id":"working","cwd":${JsonPrimitive(working.toString())},"source":"cli"},
            {"id":"other","cwd":${JsonPrimitive(other.toString())},"source":"cli"}]}}"""))

        val rows = requireNotNull(page.replacement).obj("result").getValue("data").jsonArray
        assertEquals(listOf(JsonPrimitive("project"), JsonPrimitive("working")), rows.map { it.jsonObject["id"] })
    }

    @Test
    fun `resume keeps the project boundary for a nested workspace`() {
        val project = temporaryFolder.newFolder("project").toPath()
        val outside = temporaryFolder.newFolder("outside").toPath()
        val working = createLink(project.resolve("working"), outside)
        val projectAlias = createLink(temporaryFolder.root.toPath().resolve("project-alias"), project)

        for (root in listOf(project, projectAlias)) {
            val protocol = CodexModeProtocol(CodexModeController(), working, projectRoot = root)
            val probe = requestSavedDialog(protocol)

            val verified = protocol.serverMessage(savedDialogMetadata(probe, working, "codex_cli_rs", JsonPrimitive("cli")))

            assertTrue(verified.error?.obj("error")?.get("message").toString().contains("original project"))
            assertNull(verified.upstreamRequest)
        }
    }

    @Test
    fun `resume recognizes the real path of the selected external workspace`() {
        val project = temporaryFolder.newFolder("project").toPath()
        val outside = temporaryFolder.newFolder("outside").toPath().toRealPath()
        val working = createLink(temporaryFolder.root.toPath().resolve("working"), outside)
        val protocol = CodexModeProtocol(controller, working, projectRoot = project)
        val probe = requestSavedDialog(protocol)

        val verified = protocol.serverMessage(savedDialogMetadata(probe, outside, "codex_cli_rs", JsonPrimitive("cli")))

        assertNull(verified.error)
        assertEquals(JsonPrimitive(working.toString()), verified.upstreamRequest?.obj("params")?.get("cwd"))
        assertTrue(protocol.serverMessage(threadStartResponse(outside)).resumedThread)
    }

    @Test
    fun `restart refuses a fresh dialog or a different saved ID`() {
        val protocol = CodexModeProtocol(controller, resumeThreadId = "thread")
        protocol.clientMessage(message("""{"id":1,"method":"initialize","params":{}}"""))
        protocol.serverMessage(message("""{"id":1,"result":{}}"""))
        assertNotNull(protocol.clientMessage(message("""{"id":2,"method":"thread/start","params":{}}""")).error)
        assertNotNull(protocol.clientMessage(message("""{"id":3,"method":"thread/resume","params":{"threadId":"different"}}""")).error)
        assertNotNull(protocol.clientMessage(message(RESUME_SAVED_DIALOG)).replacement)
    }

    @Test
    fun `blocks an internal subagent thread created by JetBrains AI Chat`() {
        val root = Path.of("same-project").toAbsolutePath().normalize()
        val protocol = CodexModeProtocol(controller, root)
        val probe = requestSavedDialog(protocol)
        val source = JsonObject(mapOf("subAgent" to JsonObject(mapOf("other" to JsonPrimitive("guardian")))))

        val subagent = protocol.serverMessage(savedDialogMetadata(probe, root, "JetBrains.IntelliJ IDEA", source))

        assertEquals(JsonPrimitive(2), subagent.error?.get("id"))
        assertNull(subagent.upstreamRequest)
        assertNull(controller.snapshot().threadId)
    }

    @Test
    fun `a new dialog after AI Chat resume starts in editable Manual`() {
        val root = Path.of("same-project").toAbsolutePath().normalize()
        val protocol = CodexModeProtocol(controller, root)
        val probe = requestSavedDialog(protocol)
        assertNotNull(protocol.serverMessage(savedDialogMetadata(probe, root, "JetBrains.IntelliJ IDEA")).upstreamRequest)
        protocol.serverMessage(threadStartResponse(root, ideaChat = true))

        val fresh = protocol.clientMessage(message("""{"id":2,"method":"thread/start","params":{}}"""))
        assertNotNull(requireNotNull(fresh.replacement).obj("params")["dynamicTools"])
        protocol.serverMessage(threadStartResponse(root, threadId = "fresh"))

        assertEquals("fresh", controller.snapshot().threadId)
        assertEquals(CodexMode.MANUAL, controller.snapshot().mode)
        assertFalse(controller.snapshot().planOnly)
        assertTrue(controller.snapshot().canChange)
    }

    private fun requestSavedDialog(protocol: CodexModeProtocol): JsonElement {
        protocol.clientMessage(message("""{"id":1,"method":"initialize","params":{}}"""))
        protocol.serverMessage(message("""{"id":1,"result":{}}"""))
        return requireNotNull(protocol.clientMessage(message(RESUME_SAVED_DIALOG)).replacement?.get("id"))
    }

    private fun createLink(link: Path, target: Path): Path {
        try {
            Files.createSymbolicLink(link, target)
        } catch (error: IOException) {
            assumeNoException(error)
        }
        return link
    }

    private fun savedDialogMetadata(
        probe: JsonElement, cwd: Path, originator: String, source: JsonElement = JsonPrimitive("vscode"), rollout: Path? = null,
    ) = message("""{"id":$probe,"result":{"thread":{"id":"thread","originator":${JsonPrimitive(originator)},"source":$source,"cwd":${JsonPrimitive(cwd.toString())},"path":${rollout?.let { JsonPrimitive(it.toString()) } ?: JsonNull}}}}""")

    private fun writeAiCodeRollout(
        cwd: Path,
        tool: JsonObject = OpenDiffToolProtocol.toolDefinition,
        fileName: String = "rollout-2026-11-28T17-45-39-thread.jsonl",
    ): Path =
        temporaryFolder.newFile(fileName).toPath().also { rollout ->
            val meta = """{"type":"session_meta","payload":{"id":"thread","cwd":${JsonPrimitive(cwd.toString())},"originator":"codex-tui","source":"vscode","dynamic_tools":[$tool]}}"""
            Files.writeString(rollout, "$meta\n")
        }

    @Test
    fun `pins all modes on the same thread and preserves model settings`() {
        startThread()
        val expected = listOf(
            ExpectedMode(CodexMode.MANUAL, "readOnly", "never", "user", "default"),
            ExpectedMode(CodexMode.PLAN, "readOnly", "never", "user", "plan"),
            ExpectedMode(CodexMode.WORKSPACE, "workspaceWrite", "on-request", "user", "default"),
            ExpectedMode(CodexMode.AUTO, "workspaceWrite", "on-request", "auto_review", "default"),
            ExpectedMode(CodexMode.MANUAL, "readOnly", "never", "user", "default"),
        )
        for ((index, item) in expected.withIndex()) {
            assertTrue(controller.select(item.mode))
            val turn = """
                {"id":${index + 10},"method":"turn/start","params":{"threadId":"thread","permissions":"wider",
                  "collaborationMode":{"mode":"plan","settings":{"model":"chosen-model","reasoning_effort":"high","developer_instructions":"other mode"}},
                  "additionalContext":{"editor":{"kind":"untrusted","value":"editor context"},
                                       "ai-code.editing-mode":{"kind":"application","value":"stale instructions"}},"input":[]}}
            """.trimIndent()
            val params = upstream(turn).obj("params")
            assertEquals(JsonPrimitive("thread"), params["threadId"])
            assertNull(params["permissions"])
            assertEquals(JsonPrimitive(item.sandbox), params.obj("sandboxPolicy")["type"])
            assertEquals(JsonPrimitive(false), params.obj("sandboxPolicy")["networkAccess"])
            if (item.sandbox == "workspaceWrite") {
                assertEquals(JsonArray(emptyList()), params.obj("sandboxPolicy")["writableRoots"])
                assertEquals(JsonPrimitive(false), params.obj("sandboxPolicy")["excludeTmpdirEnvVar"])
                assertEquals(JsonPrimitive(false), params.obj("sandboxPolicy")["excludeSlashTmp"])
            }
            assertEquals(JsonPrimitive(item.policy), params["approvalPolicy"])
            assertEquals(JsonPrimitive(item.reviewer), params["approvalsReviewer"])
            val collaboration = params.obj("collaborationMode")
            assertEquals(JsonPrimitive(item.collaboration), collaboration["mode"])
            val settings = collaboration.obj("settings")
            assertEquals(JsonPrimitive("chosen-model"), settings["model"])
            assertEquals(JsonPrimitive("high"), settings["reasoning_effort"])
            if (item.mode == CodexMode.MANUAL) {
                assertTrue(settings.getValue("developer_instructions").toString().contains("openDiff"))
            } else {
                assertEquals(JsonNull, settings["developer_instructions"])
            }
            val context = params.obj("additionalContext")
            assertEquals("editor context", context.obj("editor").stringAt("value"))
            val modeContext = context.obj("ai-code.editing-mode")
            assertEquals("application", modeContext.stringAt("kind"))
            val guidance = requireNotNull(modeContext.stringAt("value"))
            assertTrue(guidance.contains("active AI Code mode is ${item.mode.displayName}."))
            if (item.mode == CodexMode.MANUAL) {
                assertTrue(guidance.contains("Use openDiff"))
            } else {
                assertTrue(guidance.contains("Do not call openDiff"))
                if (item.sandbox == "workspaceWrite") {
                    assertTrue(guidance.contains("Use the normal Codex editing tools"))
                }
            }
            assertFalse(controller.select(CodexMode.AUTO))
            protocol.serverMessage(message("""{"method":"turn/started","params":{"threadId":"thread","turn":{"id":"turn-$index","status":"inProgress"}}}"""))
            assertEquals(item.mode == CodexMode.MANUAL, protocol.reviewLease("thread", "turn-$index") != null)
            protocol.serverMessage(message("""{"method":"turn/completed","params":{"threadId":"thread","turn":{"id":"turn-$index","status":"completed"}}}"""))
            assertTrue(controller.snapshot().canChange)
            protocol.serverMessage(message("""{"id":${index + 10},"result":{"turn":{"id":"turn-$index","status":"inProgress"}}}"""))
            assertTrue(controller.snapshot().canChange)
        }
    }

    private fun activeMode(mode: CodexMode = CodexMode.AUTO) {
        startThread()
        assertTrue(controller.select(mode))
        upstream("""{"id":3,"method":"turn/start","params":{"threadId":"thread","input":[{"type":"text","text":"original"}],"serviceTierForTurn":"priority"}}""")
        protocol.serverMessage(message("""{"id":3,"result":{"turn":{"id":"turn","status":"inProgress"}}}"""))
    }

    private fun switch(mode: CodexMode): JsonObject {
        assertTrue(controller.choose(mode))
        return requireNotNull(protocol.prepareModeSteer(requireNotNull(controller.queuedMode())))
    }

    private fun reply(request: JsonObject, result: String = "{}") =
        protocol.serverMessage(message("""{"id":${request["id"]},"result":$result}"""))

    private fun complete(status: String = "interrupted") =
        protocol.serverMessage(message("""{"method":"turn/completed","params":{"threadId":"thread","turn":{"id":"turn","status":"$status"}}}"""))

    private fun item(event: String, kind: String = "commandExecution", turn: String = "turn") {
        protocol.serverMessage(message("""{"method":"item/$event","params":{"threadId":"thread","turnId":"$turn","item":{"id":"cmd","type":"$kind"}}}"""))
    }

    @Test
    fun `Manual continues an interrupted turn with fresh permissions and no user text`() {
        activeMode()
        item("started")
        item("completed")
        val stop = switch(CodexMode.MANUAL)
        assertEquals("turn/interrupt", stop.stringAt("method"))
        assertEquals("turn", stop.obj("params").stringAt("turnId"))
        reply(stop)
        assertFalse(protocol.mayForwardApproval("thread", "turn"))
        val next = requireNotNull(complete().upstreamRequest)
        assertNull(complete().upstreamRequest)
        assertEquals("turn/start", next.stringAt("method"))
        val params = next.obj("params")
        assertEquals("thread", params.stringAt("threadId"))
        assertTrue(params.getValue("input").jsonArray.isEmpty())
        assertFalse(params.toString().contains("original"))
        assertEquals("readOnly", params.obj("sandboxPolicy").stringAt("type"))
        assertEquals("never", params.stringAt("approvalPolicy"))
        assertEquals("priority", params.stringAt("serviceTierForTurn"))
        assertTrue(params.obj("additionalContext").toString().contains("openDiff"))
        assertFalse(controller.snapshot().canSubmit)
        reply(next, """{"turn":{"id":"next","status":"inProgress"}}""")
        assertNotNull(protocol.reviewLease("thread", "next"))
        assertNull(protocol.reviewLease("thread", "turn"))
    }

    @Test
    fun `live reviewer change waits for applied and never interrupts`() {
        activeMode()
        val change = switch(CodexMode.WORKSPACE)
        assertEquals("turn/settings/update", change.stringAt("method"))
        assertEquals("user", change.obj("params").stringAt("approvalsReviewer"))
        assertEquals(CodexMode.AUTO, controller.snapshot().mode)
        reply(change, """{"status":"applied"}""")
        assertEquals(CodexMode.WORKSPACE, controller.snapshot().mode)
        assertNull(controller.snapshot().nextMode)
        val reverse = switch(CodexMode.AUTO)
        assertEquals("auto_review", reverse.obj("params").stringAt("approvalsReviewer"))
        reply(reverse, """{"status":"targetUnavailable"}""")
        assertEquals(CodexMode.WORKSPACE, controller.snapshot().mode)
        assertEquals(CodexMode.AUTO, controller.snapshot().rejectedModeGuidance)
        assertNull(complete("completed").upstreamRequest)
    }

    @Test
    fun `an unresolved command pauses for user input instead of retrying`() {
        activeMode()
        item("started")
        val stop = switch(CodexMode.PLAN)
        item("completed")
        reply(stop)
        assertNull(complete().upstreamRequest)
        assertTrue(controller.snapshot().canSubmit)
        assertEquals(CodexMode.PLAN, controller.snapshot().mode)
        assertTrue(com.openai.codex.jetbrains.terminal.terminalStatusText(controller.snapshot(), CodexAccountProfile.PRIMARY).contains("Paused"))
    }

    @Test
    fun `superseded choice and unrelated activity do not affect a single continuation`() {
        activeMode(CodexMode.MANUAL)
        item("started", turn = "other")
        item("started", kind = "agentMessage")
        assertTrue(controller.choose(CodexMode.AUTO, fromShortcut = true))
        val first = requireNotNull(controller.queuedMode())
        val stop = switch(CodexMode.PLAN)
        assertNull(protocol.prepareModeSteer(first))
        assertNull(protocol.prepareModeSteer(requireNotNull(controller.queuedMode())))
        reply(stop)
        val params = requireNotNull(complete().upstreamRequest).obj("params")
        assertEquals("plan", params.obj("collaborationMode").stringAt("mode"))
    }

    @Test
    fun `a natural completion wins the race with a mode change`() {
        activeMode()
        val stop = switch(CodexMode.MANUAL)
        reply(stop)
        assertNull(complete("completed").upstreamRequest)
        assertTrue(controller.snapshot().canSubmit)
    }

    @Test
    fun `explicit terminal cancel overrides an in flight switch`() {
        activeMode()
        val stop = switch(CodexMode.MANUAL)
        protocol.clientMessage(message("""{"id":4,"method":"turn/interrupt","params":{"threadId":"thread","turnId":"turn"}}"""))
        reply(stop)
        assertNull(complete().upstreamRequest)
        assertTrue(controller.snapshot().canSubmit)
    }

    @Test
    fun `completion before interrupt acknowledgement continues only on success`() {
        activeMode()
        val stop = switch(CodexMode.MANUAL)
        assertNull(complete().upstreamRequest)
        assertFalse(controller.snapshot().canSubmit)
        val next = requireNotNull(reply(stop).upstreamRequest)
        assertNull(reply(stop).upstreamRequest)
        protocol.serverMessage(message("""{"id":${next["id"]},"error":{"code":-32600,"message":"invalid"}}"""))
        assertTrue(controller.snapshot().canSubmit)
        assertTrue(controller.snapshot().pausedAfterSwitch)
        upstream("""{"id":42,"method":"turn/start","params":{"threadId":"thread","input":[]}}""")
        assertFalse(controller.snapshot().pausedAfterSwitch)
    }

    @Test
    fun `a rejected interrupt leaves the active mode unchanged`() {
        activeMode()
        val stop = switch(CodexMode.PLAN)
        protocol.serverMessage(message("""{"id":${stop["id"]},"error":{"code":-32600,"message":"invalid"}}"""))
        assertTrue(protocol.mayForwardApproval("thread", "turn"))
        assertEquals(CodexMode.AUTO, controller.snapshot().mode)
        assertEquals(CodexMode.PLAN, controller.snapshot().rejectedModeGuidance)
        assertNull(complete().upstreamRequest)
    }

    @Test
    fun `a command starting while the interrupt is in flight also blocks continuation`() {
        activeMode()
        val stop = switch(CodexMode.PLAN)
        item("started", "dynamicToolCall")
        item("completed", "dynamicToolCall")
        reply(stop)
        assertNull(complete().upstreamRequest)
        assertTrue(controller.snapshot().pausedAfterSwitch)
    }

    @Test
    fun `interrupt cancels a pending editable review without resubmitting it`() {
        activeMode(CodexMode.MANUAL)
        val lease = requireNotNull(protocol.beginReview(JsonPrimitive("open"), "thread", "turn"))
        val stop = switch(CodexMode.AUTO)
        reply(stop)
        assertFalse(lease.isActive)
        assertNull(complete().upstreamRequest)
        assertTrue(controller.snapshot().pausedAfterSwitch)
    }

    private fun escape() = protocol.clientMessage(message(
        """{"id":44,"method":"turn/interrupt","params":{"threadId":"thread","turnId":"turn"}}""",
    ))

    @Test
    fun `escape after completion before acknowledgement releases the tab`() {
        activeMode()
        val stop = switch(CodexMode.MANUAL)
        complete()
        escape()
        assertTrue(controller.snapshot().canSubmit)
        assertNull(reply(stop).upstreamRequest)
    }

    @Test
    fun `escape during replacement start stops the replacement and never binds the old id`() {
        activeMode()
        reply(switch(CodexMode.MANUAL))
        val next = requireNotNull(complete().upstreamRequest)
        escape()
        val started = reply(next, """{"turn":{"id":"new","status":"inProgress"}}""")
        assertFalse(started.stopRelay)
        val stop = requireNotNull(started.upstreamRequest)
        assertEquals("turn/interrupt", stop.stringAt("method"))
        assertEquals("new", stop.obj("params").stringAt("turnId"))
        assertNull(protocol.reviewLease("thread","new"))
    }

    @Test
    fun `pending mode change blocks applying a diff even before acknowledgement`() {
        activeMode(CodexMode.MANUAL)
        val lease = requireNotNull(protocol.beginReview(JsonPrimitive("open"), "thread", "turn"))
        val stop = switch(CodexMode.AUTO)
        assertFalse(lease.isActive)
        assertNull(protocol.beginReview(JsonPrimitive("later"), "thread", "turn"))
        protocol.serverMessage(message("""{"id":${stop["id"]},"error":{"code":-32600,"message":"invalid"}}"""))
        assertFalse(lease.isActive)
        assertNotNull(protocol.reviewLease("thread", "turn"))
    }

    @Test
    fun `shortcut during interruption delays the continuation until the final choice`() {
        activeMode()
        val stop = switch(CodexMode.PLAN)
        reply(stop)
        assertTrue(controller.choose(CodexMode.MANUAL, fromShortcut = true))
        assertNull(complete().upstreamRequest)
        assertFalse(controller.snapshot().canSubmit)
        val choice = requireNotNull(controller.queuedMode())
        java.util.concurrent.TimeUnit.NANOSECONDS.sleep(choice.steerDelayNanos())
        val next = requireNotNull(protocol.prepareModeSteer(choice))
        assertEquals("turn/start", next.stringAt("method"))
        assertEquals(CodexMode.MANUAL, controller.snapshot().mode)
    }

    @Test
    fun `interrupt invalidates the editable review before re-enabling mode selection`() {
        startThread()
        upstream("""{"id":3,"method":"turn/start","params":{"threadId":"thread","input":[]}}""")
        protocol.serverMessage(message("""{"id":3,"result":{"turn":{"id":"turn","status":"inProgress"}}}"""))
        val lease = protocol.reviewLease("thread", "turn") ?: error("Manual turn must permit editable review")
        assertTrue(lease.isActive)
        assertNull(protocol.reviewLease("other-thread", "turn"))
        val interrupt = protocol.clientMessage(message("""{"id":4,"method":"turn/interrupt","params":{"threadId":"thread","turnId":"turn"}}"""))
        assertEquals(TurnKey("thread", "turn"), interrupt.cancelledTurn)
        assertFalse(lease.isActive)
        assertFalse(lease.commitIfActive { error("cancelled review cannot write") })
        assertNull(protocol.reviewLease("thread", "turn"))
        assertFalse(controller.snapshot().canChange)
        protocol.serverMessage(message("""{"method":"turn/completed","params":{"threadId":"thread","turn":{"id":"turn","status":"interrupted"}}}"""))
        assertTrue(controller.snapshot().canChange)
    }

    @Test
    fun `failed turn returns idle and an unattached or uninitialized request is blocked`() {
        assertNotNull(protocol.clientMessage(message("""{"id":2,"method":"thread/start","params":{}}""")).error)
        startThread()
        assertNotNull(protocol.clientMessage(message("""{"id":3,"method":"turn/start","params":{"threadId":"other","input":[]}}""")).error)
        upstream("""{"id":4,"method":"turn/start","params":{"threadId":"thread","input":[]}}""")
        protocol.serverMessage(message("""{"id":4,"error":{"code":-32602,"message":"configured mode rejected"}}"""))
        assertTrue(controller.snapshot().canChange)
        assertNull(protocol.reviewLease("thread", "unknown-turn"))
    }

    @Test
    fun `rejects thread attachment if the server did not honor the protected baseline`() {
        upstream("""{"id":1,"method":"initialize","params":{}}""")
        protocol.serverMessage(message("""{"id":1,"result":{}}"""))
        upstream("""{"id":2,"method":"thread/start","params":{}}""")
        val rejected = protocol.serverMessage(message("""{"id":2,"result":{"thread":{"id":"thread"},"model":"model","sandbox":{"type":"dangerFullAccess"},"approvalPolicy":"never","approvalsReviewer":"user"}}"""))
        assertNotNull(rejected.error)
        assertNull(controller.snapshot().threadId)
    }

    @Test
    fun `leaves unrelated requests streamable`() {
        val payload = message("""{"jsonrpc":"2.0","method":"model/list","params":{"catalog":"${"x".repeat(5 * 1024 * 1024)}"}}""")
        val forwarded = protocol.clientMessage(payload)
        assertNull(forwarded.replacement)
        assertNull(forwarded.error)
    }

    @Test
    fun `blocks direct writes and execution outside a pinned turn and preserves reads`() {
        startThread()
        val blocked = listOf("process/spawn", "command/exec", "fs/writeFile", "fs/createDirectory", "fs/remove", "fs/copy", "mcpServer/tool/call")
        for (method in blocked) {
            assertNotNull(method, protocol.clientMessage(message("""{"id":14,"method":"$method","params":{}}""")).error)
        }
        assertNull(protocol.clientMessage(message("""{"id":14,"method":"fs/readFile","params":{}}""")).error)
    }

    @Test
    fun `native plan approval mode sync does not change the managed mode or report an error`() {
        startThread()
        assertTrue(controller.select(CodexMode.PLAN))

        val update = protocol.clientMessage(message("""{
            "id":8,"method":"thread/settings/update","params":{
                "threadId":"thread","collaborationMode":{"mode":"default","settings":{"model":"gpt-test"}}
            }
        }"""))

        assertNull(update.error)
        assertNull(update.replacement)
        assertEquals(JsonObject(emptyMap()), update.localResponse?.get("result"))
        assertEquals(CodexMode.PLAN, controller.snapshot().mode)
    }

    @Test
    fun `accepting a plan waits for an execution mode before forwarding a turn`() {
        startThread()
        assertTrue(controller.select(CodexMode.PLAN))

        val implementation = protocol.clientMessage(implementPlanRequest())

        assertNull(implementation.error)
        assertNull(implementation.replacement)
        assertFalse(controller.snapshot().canChange)
        val request = requireNotNull(implementation.planImplementation)
        val forwarded = requireNotNull(protocol.completePlanImplementation(request, CodexMode.MANUAL)?.replacement).obj("params")
        assertEquals(JsonPrimitive("readOnly"), forwarded.obj("sandboxPolicy")["type"])
        assertEquals(JsonPrimitive("default"), forwarded.obj("collaborationMode")["mode"])
        assertEquals(CodexMode.MANUAL, controller.snapshot().mode)
        assertNull(protocol.completePlanImplementation(request, CodexMode.AUTO))
    }

    @Test
    fun `canceling plan implementation keeps Plan and releases the pending turn`() {
        startThread()
        assertTrue(controller.select(CodexMode.PLAN))
        val request = requireNotNull(protocol.clientMessage(implementPlanRequest()).planImplementation)
        assertFalse(controller.select(CodexMode.AUTO))

        val canceled = requireNotNull(protocol.completePlanImplementation(request, null))
        assertNotNull(canceled.error)
        assertNull(canceled.replacement)
        assertEquals(CodexMode.PLAN, controller.snapshot().mode)
        assertTrue(controller.snapshot().canChange)
        assertNotNull(protocol.clientMessage(implementPlanRequest()).planImplementation)
    }

    @Test
    fun `native settings keep model changes and reject permission changes`() {
        startThread()
        val update = upstream("""{"id":8,"method":"thread/settings/update","params":{
            "threadId":"thread","model":"other","serviceTier":null,"collaborationMode":{"mode":"default"}
        }}""").obj("params")
        assertNull(update["collaborationMode"])
        assertEquals(JsonPrimitive("other"), update["model"])
        assertEquals(JsonNull, update["serviceTier"])

        val blocked = protocol.clientMessage(message("""{"id":9,"method":"thread/settings/update","params":{
            "threadId":"thread","approvalPolicy":"on-request","collaborationMode":{"mode":"default"}
        }}"""))
        assertNotNull(blocked.error)
        assertNull(blocked.replacement)
    }

    private fun implementPlanRequest() = message("""{
        "id":9,"method":"turn/start","params":{
            "threadId":"thread","input":[{"type":"text","text":"Implement the plan.","text_elements":[]}],
            "collaborationMode":{"mode":"default","settings":{"model":"gpt-test"}}
        }
    }""")

    @Test
    fun `managed workspace overrides terminal cwd and alternate workspaces`() {
        val root = Path.of("ide-workspace").toAbsolutePath().normalize()
        val protocol = CodexModeProtocol(controller, root)
        protocol.clientMessage(message("""{"id":1,"method":"initialize","params":{}}"""))
        protocol.serverMessage(message("""{"id":1,"result":{}}"""))
        val start = protocol.clientMessage(message("""{"id":2,"method":"thread/start","params":{"cwd":"other","runtimeWorkspaceRoots":["other"],"environments":[{}]}}"""))
        val threadParams = start.replacement?.obj("params") ?: error("expected protected thread")
        assertEquals(JsonPrimitive(root.toString()), threadParams["cwd"])
        assertNull(threadParams["runtimeWorkspaceRoots"])
        assertNull(threadParams["environments"])
        protocol.serverMessage(threadStartResponse(root))
        assertNotNull(protocol.clientMessage(message("""{"id":8,"method":"thread/settings/update","params":{"threadId":"thread","cwd":"other"}}""")).error)
        val turn = protocol.clientMessage(message("""{"id":3,"method":"turn/start","params":{"threadId":"thread","cwd":"other","environments":[{}],"input":[]}}"""))
        val turnParams = turn.replacement?.obj("params") ?: error("expected protected turn")
        assertEquals(JsonPrimitive(root.toString()), turnParams["cwd"])
        assertNull(turnParams["environments"])
    }

    @Test
    fun `duplicate completion cannot complete the following turn`() {
        startThread()
        upstream("""{"id":3,"method":"turn/start","params":{"threadId":"thread","input":[]}}""")
        protocol.serverMessage(message("""{"id":3,"result":{"turn":{"id":"old","status":"inProgress"}}}"""))
        val completion = message("""{"method":"turn/completed","params":{"threadId":"thread","turn":{"id":"old","status":"completed"}}}""")
        protocol.serverMessage(completion)
        upstream("""{"id":4,"method":"turn/start","params":{"threadId":"thread","input":[]}}""")
        assertNull(protocol.serverMessage(completion).cancelledTurn)
        assertFalse(controller.snapshot().canChange)
        protocol.serverMessage(message("""{"id":4,"result":{"turn":{"id":"new","status":"inProgress"}}}"""))
        assertNotNull(protocol.reviewLease("thread", "new"))
    }

    @Test
    fun `native compact keeps the thread and mode while blocking edits until it finishes`() {
        startThread()
        assertTrue(controller.select(CodexMode.AUTO))
        val request = """{"id":8,"method":"thread/compact/start","params":{"threadId":"thread"}}"""
        assertNull(protocol.clientMessage(message(request)).error)
        protocol.serverMessage(message("""{"id":8,"result":{}}"""))
        assertFalse(controller.snapshot().canChange)
        val started = protocol.serverMessage(message("""{"method":"turn/started","params":{"threadId":"thread","turn":{"id":"compact-1","status":"inProgress"}}}"""))
        assertFalse(started.stopRelay)
        assertFalse(protocol.mayForwardApproval("thread", "compact-1"))
        assertNull(protocol.reviewLease("thread", "compact-1"))
        protocol.serverMessage(message("""{"method":"turn/completed","params":{"threadId":"thread","turn":{"id":"compact-1","status":"completed"}}}"""))
        assertTrue(controller.snapshot().canChange)
        assertEquals(CodexMode.AUTO, controller.snapshot().mode)
        assertEquals("thread", controller.snapshot().threadId)
        assertNull(protocol.clientMessage(message(request)).error)
        protocol.serverMessage(message("""{"id":8,"error":{"code":-32600,"message":"could not compact"}}"""))
        assertTrue(controller.snapshot().canChange)
    }

    @Test
    fun `native reviews require read-only settings before starting an inline turn`() {
        startThread()
        for (mode in CodexMode.entries) {
            assertTrue(controller.select(mode))
            val settings = upstream(REVIEW_START)
            assertEquals(JsonPrimitive("thread/settings/update"), settings["method"])
            assertEquals(JsonPrimitive(8), settings["id"])
            val params = checkNotNull(settings.obj("params"))
            assertEquals(JsonPrimitive("thread"), params["threadId"])
            assertEquals(JsonPrimitive("never"), params["approvalPolicy"])
            assertEquals(JsonPrimitive("user"), params["approvalsReviewer"])
            assertEquals(JsonPrimitive("readOnly"), params.obj("sandboxPolicy")?.get("type"))
            assertEquals(JsonPrimitive(false), params.obj("sandboxPolicy")?.get("networkAccess"))
            val expectedMode = if (mode == CodexMode.PLAN) "plan" else "default"
            assertEquals(JsonPrimitive(expectedMode), params.obj("collaborationMode")?.get("mode"))
            assertFalse(controller.snapshot().canSubmit)
            assertNotNull(protocol.clientMessage(message(REVIEW_START.replace("\"id\":8", "\"id\":9"))).error)

            val dispatch = protocol.serverMessage(message("""{"id":8,"result":{}}""")).upstreamRequest
            assertEquals(JsonPrimitive("review/start"), dispatch?.get("method"))
            assertEquals(JsonPrimitive("uncommittedChanges"), dispatch?.obj("params")?.obj("target")?.get("type"))
            val turnId = "review-" + mode.name
            val response = protocol.serverMessage(message(
                """{"id":8,"result":{"reviewThreadId":"thread","turn":{"id":"$turnId","status":"inProgress"}}}""",
            ))
            assertFalse(response.stopRelay)
            val workerKey = TurnKey("worker-thread", "review-worker")
            assertNull(protocol.localGitReadTurn(workerKey))
            val worker = protocol.serverMessage(message(
                """{"method":"turn/started","params":{"threadId":"thread","turn":{"id":"review-worker","status":"inProgress"}}}""",
            ))
            assertFalse(worker.stopRelay)
            val gitRead = requireNotNull(protocol.localGitReadTurn(workerKey))
            assertEquals(JsonPrimitive("uncommittedChanges"), gitRead.reviewTarget?.request?.get("type"))
            assertNull(protocol.activeReadTurn(workerKey))
            assertFalse(protocol.mayForwardApproval(workerKey.threadId, workerKey.turnId))
            assertNull(protocol.reviewLease(workerKey.threadId, workerKey.turnId))
            assertNull(protocol.localGitReadTurn(TurnKey("other-thread", turnId)))
            protocol.serverMessage(message("""{"method":"turn/completed","params":{"threadId":"thread","turn":{"id":"review-worker","status":"completed"}}}"""))
            assertNull(protocol.localGitReadTurn(workerKey))
            assertFalse(controller.snapshot().canSubmit)
            assertEquals(TurnKey("thread", turnId), protocol.activeInterruptTarget())
            assertFalse(protocol.mayForwardApproval("thread", turnId))
            assertNull(protocol.reviewLease("thread", turnId))
            assertNull(protocol.activeReadTurn(TurnKey("thread", turnId)))
            assertEquals(gitRead.lease, protocol.localGitReadTurn(TurnKey("thread", turnId))?.lease)
            protocol.serverMessage(message("""{"method":"turn/completed","params":{"threadId":"thread","turn":{"id":"$turnId","status":"completed"}}}"""))
            assertFalse(gitRead.lease.isActive)
            assertNull(protocol.localGitReadTurn(TurnKey("thread", turnId)))
            assertTrue(controller.snapshot().canSubmit)
            assertEquals(mode, controller.snapshot().mode)
        }
    }

    @Test
    fun `review errors release the active dialog and detached and foreign reviews are rejected`() {
        startThread()
        assertNotNull(protocol.clientMessage(message(REVIEW_START.replace("\"threadId\":\"thread\"", "\"threadId\":\"other\""))).error)
        assertNotNull(protocol.clientMessage(message(REVIEW_START.replace("\"delivery\":\"inline\"", "\"delivery\":\"detached\""))).error)
        upstream(REVIEW_START)
        val error = message("""{"id":8,"error":{"code":-32602,"message":"could not set review permissions"}}""")
        assertNull(protocol.serverMessage(error).upstreamRequest)
        assertTrue(controller.snapshot().canSubmit)
        upstream(REVIEW_START)
        assertNotNull(protocol.serverMessage(message("""{"id":8,"result":{}}""")).upstreamRequest)
        protocol.serverMessage(error)
        assertTrue(controller.snapshot().canSubmit)

        upstream(REVIEW_START)
        assertNotNull(protocol.serverMessage(message("""{"id":8,"result":{}}""")).upstreamRequest)
        protocol.serverMessage(message("""{"method":"turn/completed","params":{"threadId":"thread","turn":{"id":"early-review","status":"completed"}}}"""))
        assertFalse(controller.snapshot().canSubmit)
        protocol.serverMessage(message("""{"id":8,"result":{"reviewThreadId":"thread","turn":{"id":"early-review","status":"inProgress"}}}"""))
        assertTrue(controller.snapshot().canSubmit)
    }

    private fun startThread(relay: CodexModeProtocol = protocol, serviceTier: String? = null) {
        assertNotNull(relay.clientMessage(message("""{"id":1,"method":"initialize","params":{}}""")).replacement)
        relay.serverMessage(message("""{"id":1,"result":{}}"""))
        assertNotNull(relay.clientMessage(message("""{"id":2,"method":"thread/start","params":{}}""")).replacement)
        relay.serverMessage(threadStartResponse(serviceTier = serviceTier))
    }

    private fun finishThreadStart() {
        protocol.serverMessage(threadStartResponse())
    }

    private fun threadStartResponse(root: Path? = null, ideaChat: Boolean = false, threadId: String = "thread", savedAiCode: Path? = null, serviceTier: String? = null): RelayPayload {
        val originator = when {
            ideaChat -> "JetBrains.IntelliJ IDEA"
            savedAiCode != null -> "codex-tui"
            else -> "codex_cli_rs"
        }
        val source = if (ideaChat || savedAiCode != null) "vscode" else "cli"
        return message("""{"id":2,"result":{"thread":{"id":"$threadId","originator":"$originator","source":"$source","path":${savedAiCode?.let { JsonPrimitive(it.toString()) } ?: JsonNull}},"cwd":${root?.let { JsonPrimitive(it.toString()) } ?: JsonNull},"model":"chosen-model","serviceTier":${JsonPrimitive(serviceTier)},"reasoningEffort":"medium","sandbox":{"type":"readOnly","networkAccess":false},"approvalPolicy":"never","approvalsReviewer":"user"}}""")
    }

    private companion object {
        const val REVIEW_START = """{"id":8,"method":"review/start","params":{"threadId":"thread","delivery":"inline","target":{"type":"uncommittedChanges"}}}"""
        const val RESUME_SAVED_DIALOG = """{"id":2,"method":"thread/resume","params":{"threadId":"thread","path":"other","history":[]}}"""
    }

    private fun upstream(input: String): JsonObject = protocol.clientMessage(message(input)).replacement ?: error("expected rewrite")

    private fun message(input: String): RelayPayload = MemoryRelayPayload(input.encodeToByteArray())

    private fun JsonObject.obj(key: String) = getValue(key).jsonObject

    private data class ExpectedMode(val mode: CodexMode, val sandbox: String, val policy: String, val reviewer: String, val collaboration: String)
}

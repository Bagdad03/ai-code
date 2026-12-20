package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.FutureTask

class RelayStartupDeadlineTest {
    @Test
    fun waitsForHookChoiceAndRestoresDeadlineForServerRequests() {
        val timer = TestTimer()
        timer.deadline.use { deadline ->
            val listId = JsonPrimitive("hooks")
            val trustId = JsonPrimitive("trust")
            deadline.requested(listId, "hooks/list")
            deadline.received(listId, inventory("untrusted"))
            timer.fire()
            assertFalse(deadline.expired)

            deadline.requested(trustId, "config/batchWrite")
            assertFalse(timer.latest.isCancelled)
            deadline.received(trustId, payload("""{"result":{}}"""))
            timer.fire()
            assertFalse(deadline.expired)

            deadline.requested(JsonPrimitive(7), "thread/start")
            assertFalse(timer.latest.isCancelled)
            timer.fire()
            assertTrue(deadline.expired)
            assertFalse(deadline.attached())
            assertEquals(1, timer.expirations)
        }
    }

    @Test
    fun waitsForProjectTrustBeforeAttachingTheThread() {
        val timer = TestTimer()
        timer.deadline.use { deadline ->
            val configId = JsonPrimitive("tui-project-trust-read-test")
            deadline.requested(configId, "config/read")
            deadline.received(configId, payload("""{"result":{"config":{},"layers":[]}}"""))
            timer.fire()
            assertFalse(deadline.expired)

            deadline.requested(JsonPrimitive("resume"), "thread/resume")
            timer.fire()
            assertTrue(deadline.expired)
        }
    }

    @Test
    fun ordinaryStartupRetainsDeadlineWhenHooksAreAlreadyTrusted() {
        val timer = TestTimer()
        timer.deadline.use { deadline ->
            val listId = JsonPrimitive("hooks")
            deadline.requested(listId, "hooks/list")
            deadline.received(listId, inventory("trusted"))
            timer.fire()
            assertTrue(deadline.expired)
        }
    }

    @Test
    fun pendingServerReplyRetainsDeadlineDuringHookReview() {
        val timer = TestTimer()
        timer.deadline.use { deadline ->
            val listId = JsonPrimitive("hooks")
            deadline.requested(listId, "hooks/list")
            deadline.requested(JsonPrimitive(7), "config/read")
            deadline.received(listId, inventory("modified"))
            timer.fire()
            assertTrue(deadline.expired)
        }
    }

    @Test
    fun attachedThreadCancelsStartupTimer() {
        val timer = TestTimer()
        timer.deadline.use { deadline ->
            assertTrue(deadline.attached())
            timer.fire()
            assertFalse(deadline.expired)
        }
    }

    private fun inventory(trustStatus: String) =
        payload("""{"result":{"data":[{"hooks":[{"trustStatus":"$trustStatus"}]}]}}""")

    private fun payload(json: String) = MemoryRelayPayload(json.encodeToByteArray())

    private class TestTimer {
        lateinit var latest: FutureTask<Unit>
        var expirations = 0

        val deadline = RelayStartupDeadline(
            scheduleTimeout = { task -> FutureTask(task, Unit).also { latest = it } },
            onTimeout = { expirations++ },
        )

        fun fire() = latest.run()
    }
}

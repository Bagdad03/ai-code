package com.openai.codex.jetbrains.bridge

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun JsonPrimitive.isSubagentRequestId(): Boolean = isString && content.startsWith(SUBAGENT_REQUEST_PREFIX)

private const val SUBAGENT_REQUEST_PREFIX = "ai-code-subagents:"

internal enum class SubagentState {
    WORKING,
    WAITING_FOR_INPUT,
    WAITING_FOR_APPROVAL,
    WAITING_FOR_MESSAGE,
    WAITING_FOR_SUBAGENTS,
}

internal data class SubagentRow(
    val id: String,
    val depth: Int,
    val name: String,
    val state: SubagentState?,
    val model: String?,
    val task: String?,
)

internal data class SubagentView(val threadId: String?, val rows: List<SubagentRow>)

/** One relay's read-only view of the currently attached dialog's descendants. */
internal class SubagentActivity {
    private val agents = linkedMapOf<String, Agent>()
    private val unlinked = linkedMapOf<String, Agent>()
    private val requests = mutableMapOf<JsonPrimitive, MetadataRequest>()
    private val cursors = mutableSetOf<String>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private var threadId: String? = null
    private var revision = 0L
    private var closed = false

    @Volatile
    private var current = SubagentView(null, emptyList())

    fun view(): SubagentView = current

    fun onChange(listener: () -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    @Synchronized
    fun attach(id: String?, hydrate: Boolean = true): JsonObject? {
        if (closed || threadId == id) return null
        threadId = id
        agents.clear()
        unlinked.clear()
        requests.clear()
        cursors.clear()
        publish()
        return id?.takeIf { hydrate }?.let { listRequest(it, ++revision) }
    }

    @Synchronized
    fun notification(method: String, params: JsonObject): List<JsonObject> {
        val root = threadId ?: return emptyList()
        val id = params.stringAt("threadId") ?: return emptyList()
        val at = ++revision
        when (method) {
            "thread/status/changed" -> if (id != root) {
                params.objectAt("status")?.let { applyThreadStatus(agentForActivity(id), it, at) }
            }
            "turn/completed" -> {
                val turnId = params.objectAt("turn")?.stringAt("id") ?: return emptyList()
                (agents[id] ?: unlinked[id])?.waitItems?.values?.removeIf { it.turnId == turnId }
            }
            "thread/closed", "thread/deleted", "thread/archived" -> if (id != root) {
                setState(agentForActivity(id), null, at)
            }
            "item/started", "item/completed" -> {
                val item = params.objectAt("item") ?: return emptyList()
                if (item.stringAt("type") !in COLLAB_ITEMS) return emptyList()
                observeItem(root, id, params.stringAt("turnId"), item, method == "item/completed", at)
            }
            else -> return emptyList()
        }
        publish()
        return if (method == "item/completed") readNewChildren(root) else emptyList()
    }

    @Synchronized
    fun reply(id: JsonPrimitive, result: JsonObject?): List<JsonObject> {
        val root = threadId ?: return emptyList()
        val request = requests.remove(id) ?: return emptyList()
        if (result == null) return emptyList()
        val followUp = when (request) {
            is MetadataRequest.ListPage -> {
                (result["data"] as? JsonArray)?.forEach { value ->
                    (value as? JsonObject)?.let { applyMetadata(root, it, request.at) }
                }
                result.stringAt("nextCursor")?.takeIf(cursors::add)?.let { listRequest(root, request.at, it) }
            }
            is MetadataRequest.Read -> {
                val thread = result.objectAt("thread")
                if (thread?.stringAt("id") == request.child) applyMetadata(root, thread, request.at)
                null
            }
        }
        publish()
        return listOfNotNull(followUp) + readNewChildren(root)
    }

    @Synchronized
    fun close() {
        attach(null)
        closed = true
    }

    private fun observeItem(
        root: String,
        sender: String,
        turnId: String?,
        item: JsonObject,
        completed: Boolean,
        at: Long,
    ) {
        when (item.stringAt("type")) {
            "subAgentActivity" -> if (completed) {
                val id = item.stringAt("agentThreadId") ?: return
                // Parent telemetry can arrive after the child has started another turn.
                // Only the child's own status determines when it stops being active.
                if (item.stringAt("kind") == "started") link(root, id, sender)?.apply {
                    path = item.nonBlank("agentPath") ?: path
                    setModel(item.nonBlank("model"), at)
                    startIfUnknown(at)
                    needsRead = true
                }
            }
            "collabAgentToolCall" -> {
                if (item.stringAt("senderThreadId") != sender) return
                when (item.stringAt("tool")) {
                    "spawnAgent" -> if (completed && item.stringAt("status") == "completed") {
                        item.strings("receiverThreadIds").forEach { id ->
                            val child = link(root, id, sender) ?: return@forEach
                            child.assignment = item.nonBlank("prompt") ?: child.assignment
                            val state = item.objectAt("agentsStates")?.objectAt(id)?.stringAt("status")
                            if (state in FINISHED_COLLAB_STATES) setState(child, null, at) else child.startIfUnknown(at)
                            child.needsRead = true
                        }
                    }
                    "wait" -> if (sender != root) {
                        val itemId = item.stringAt("id") ?: return
                        val child = agentForActivity(sender)
                        if (completed) {
                            child.waitItems.remove(itemId)
                        } else {
                            val waiting = if (item.strings("receiverThreadIds").isEmpty()) {
                                SubagentState.WAITING_FOR_MESSAGE
                            } else {
                                SubagentState.WAITING_FOR_SUBAGENTS
                            }
                            child.waitItems[itemId] = AgentWait(turnId, waiting)
                            child.startIfUnknown(at)
                        }
                    }
                }
            }
        }
    }

    private fun applyMetadata(root: String, thread: JsonObject, at: Long) {
        val id = thread.stringAt("id") ?: return
        val parent = thread.stringAt("parentThreadId") ?: agents[id]?.parent ?: return
        val agent = link(root, id, parent) ?: return
        if (at >= agent.metadataAt) {
            agent.metadataAt = at
            agent.name = thread.nonBlank("agentNickname") ?: thread.nonBlank("name") ?: agent.name
            agent.role = thread.nonBlank("agentRole") ?: agent.role
            agent.path = thread.objectAt("source")?.objectAt("subAgent")?.objectAt("thread_spawn")
                ?.nonBlank("agent_path") ?: agent.path
            // A fork can carry its parent's opening message as its preview.
            agent.preview = if (thread.stringAt("forkedFromId") == null) thread.nonBlank("preview") else null
        }
        agent.setModel(thread.nonBlank("model"), at)
        thread.objectAt("status")?.let { applyThreadStatus(agent, it, at) }
    }

    private fun applyThreadStatus(agent: Agent, status: JsonObject, at: Long) {
        when (status.stringAt("type")) {
            "active" -> {
                val flags = status.strings("activeFlags")
                val state = when {
                    "waitingOnUserInput" in flags -> SubagentState.WAITING_FOR_INPUT
                    "waitingOnApproval" in flags -> SubagentState.WAITING_FOR_APPROVAL
                    else -> SubagentState.WORKING
                }
                setState(agent, state, at)
            }
            "idle", "notLoaded", "systemError" -> setState(agent, null, at)
        }
    }

    private fun setState(agent: Agent, state: SubagentState?, at: Long) {
        if (at < agent.stateAt) return
        agent.stateAt = at
        agent.state = state
        if (state == null) agent.waitItems.clear()
    }

    private fun agentForActivity(id: String): Agent = agents[id] ?: unlinked.getOrPut(id) {
        // Status broadcasts can arrive before the child relationship, or belong to an unrelated dialog.
        if (unlinked.size >= 256) unlinked.remove(unlinked.keys.first())
        Agent(id)
    }

    private fun link(root: String, id: String, parent: String): Agent? {
        if (id == root || id == parent) return null
        agents[id]?.let { return it.takeIf { agent -> agent.parent == parent } }
        return (unlinked.remove(id) ?: Agent(id)).apply {
            this.parent = parent
            agents[id] = this
        }
    }

    private fun readNewChildren(root: String): List<JsonObject> = buildList {
        val children = agents.values.groupBy(Agent::parent)
        fun collect(parent: String) {
            children[parent].orEmpty().forEach { child ->
                if (child.needsRead && !child.readRequested) {
                    child.readRequested = true
                    add(request("thread/read", MetadataRequest.Read(++revision, child.id), buildJsonObject {
                        put("threadId", child.id)
                        put("includeTurns", false)
                    }))
                }
                collect(child.id)
            }
        }
        collect(root)
    }

    private fun listRequest(root: String, at: Long, cursor: String? = null): JsonObject =
        request("thread/list", MetadataRequest.ListPage(at), buildJsonObject {
            put("ancestorThreadId", root)
            put("sourceKinds", JsonArray(listOf(JsonPrimitive("subAgentThreadSpawn"))))
            put("modelProviders", JsonArray(emptyList()))
            put("limit", 50)
            if (cursor != null) put("cursor", cursor)
        })

    private fun request(method: String, metadata: MetadataRequest, params: JsonObject): JsonObject {
        val id = JsonPrimitive(SUBAGENT_REQUEST_PREFIX + ++revision)
        requests[id] = metadata
        return buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", params)
        }
    }

    private fun publish() {
        val children = agents.values.groupBy(Agent::parent)
        fun visible(parent: String, depth: Int): List<SubagentRow> = buildList {
            children[parent].orEmpty().forEach { child ->
                val descendants = visible(child.id, depth + 1)
                val state = if (child.state == SubagentState.WORKING) {
                    child.waitItems.values.lastOrNull()?.state ?: child.state
                } else {
                    child.state
                }
                if (state != null || descendants.isNotEmpty()) {
                    val taskName = child.path?.substringAfterLast('/')?.takeIf(String::isNotBlank)
                    val name = child.name ?: taskName ?: child.role ?: "Subagent " + child.id.take(8)
                    add(SubagentRow(child.id, depth, name, state, child.model,
                        child.assignment ?: child.preview ?: taskName?.takeUnless { it == name }))
                    addAll(descendants)
                }
            }
        }
        val view = SubagentView(threadId, threadId?.let { visible(it, 0) }.orEmpty())
        if (view == current) return
        current = view
        listeners.forEach { it() }
    }

    private class Agent(val id: String) {
        var parent: String? = null
        var state: SubagentState? = null
        var stateAt = 0L
        val waitItems = linkedMapOf<String, AgentWait>()
        var name: String? = null
        var role: String? = null
        var path: String? = null
        var assignment: String? = null
        var preview: String? = null
        var model: String? = null
        var modelAt = 0L
        var metadataAt = 0L
        var needsRead = false
        var readRequested = false

        fun startIfUnknown(at: Long) {
            if (stateAt != 0L) return
            stateAt = at
            state = SubagentState.WORKING
        }

        fun setModel(model: String?, at: Long) {
            if (model == null || at < modelAt) return
            this.model = model
            modelAt = at
        }
    }

    private data class AgentWait(val turnId: String?, val state: SubagentState)

    private sealed interface MetadataRequest {
        val at: Long

        data class ListPage(override val at: Long) : MetadataRequest
        data class Read(override val at: Long, val child: String) : MetadataRequest
    }

    private companion object {
        val COLLAB_ITEMS = setOf("subAgentActivity", "collabAgentToolCall")
        val FINISHED_COLLAB_STATES = setOf("completed", "errored", "interrupted", "shutdown", "notFound")
        fun JsonObject.nonBlank(key: String) = stringAt(key)?.takeIf(String::isNotBlank)
        fun JsonObject.strings(key: String) =
            (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }.orEmpty()
    }
}

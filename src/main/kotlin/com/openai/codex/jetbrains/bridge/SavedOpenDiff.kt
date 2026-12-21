package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal fun absoluteRolloutPath(value: String?): Path? = value?.let {
    runCatching { Path.of(it).takeIf(Path::isAbsolute)?.normalize() }.getOrNull()
}

internal fun Path.matchingDirectoryRoot(root: Path, realRoot: Path?): Path? = when {
    startsWith(root) -> root
    realRoot != null && startsWith(realRoot) -> realRoot
    else -> null
}

/** Checks the saved tool contract using the local rollout returned by App Server. */
internal fun hasSavedOpenDiff(rollout: Path, threadId: String, workspace: Path): Boolean {
    val name = rollout.fileName?.toString() ?: return false
    val stem = name.removeSuffix(".jsonl")
    // Codex appends a distinct rollout ID after reverting a thread.
    val threadStem = if (ROLLOUT_ID.matches(stem.substringAfterLast('_', ""))) stem.substringBeforeLast('_') else stem
    if (!name.startsWith("rollout-") || !name.endsWith(".jsonl") || !threadStem.endsWith("-$threadId") ||
        !Files.isRegularFile(rollout, NOFOLLOW_LINKS)
    ) {
        return false
    }
    return runCatching {
        Files.newBufferedReader(rollout).use { reader ->
            val header = reader.readLine()?.removePrefix("\uFEFF")?.let(::rolloutRecord) ?: return@use false
            val meta = header.objectAt("payload") ?: return@use false
            if (header.stringAt("type") != "session_meta" || meta.stringAt("id") != threadId ||
                meta.stringAt("originator") != "codex-tui" || meta.stringAt("source") != "vscode" ||
                absoluteRolloutPath(meta.stringAt("cwd")) != workspace
            ) {
                return@use false
            }
            var tools = meta["dynamic_tools"] as? JsonArray
            // Codex applies later catalog updates and compaction snapshots over the creation metadata.
            for (line in reader.lineSequence()) {
                if ("\"dynamic_tools_updated\"" !in line && "\"resume_metadata\"" !in line) continue
                val record = rolloutRecord(line) ?: continue
                val payload = record.objectAt("payload") ?: continue
                val catalog = when (record.stringAt("type")) {
                    "dynamic_tools_updated" -> payload
                    "compacted" -> payload.objectAt("resume_metadata")?.objectAt("dynamic_tools")
                    else -> null
                }
                if (catalog?.stringAt("thread_id") == threadId) {
                    (catalog["tools"] as? JsonArray)?.let { tools = it }
                }
            }
            val openDiff = tools?.filterIsInstance<JsonObject>()?.singleOrNull {
                it.stringAt("name") == OpenDiffToolProtocol.TOOL_NAME &&
                    (it["namespace"] == null || it["namespace"] == JsonNull)
            }
            openDiff != null && OpenDiffToolProtocol.supportsSavedSchema(openDiff["inputSchema"])
        }
    }.getOrDefault(false)
}

private val ROLLOUT_ID = Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

private fun rolloutRecord(line: String): JsonObject? =
    runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull()

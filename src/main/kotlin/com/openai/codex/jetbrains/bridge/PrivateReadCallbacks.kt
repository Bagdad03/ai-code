package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal interface PrivateReadCallbacks : AutoCloseable {
    val instructions: String

    fun handle(
        id: JsonPrimitive,
        tool: String,
        params: JsonObject,
        modeProtocol: CodexModeProtocol,
        relayOpen: () -> Boolean,
        send: (JsonObject) -> Unit,
    )

    fun dismissInactive()
}

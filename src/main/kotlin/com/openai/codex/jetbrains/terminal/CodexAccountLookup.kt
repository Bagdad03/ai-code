package com.openai.codex.jetbrains.terminal

import com.intellij.util.EnvironmentUtil
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Path

internal fun CodexAccountProfile.codexHome(environment: Map<String, String> = EnvironmentUtil.getEnvironmentMap()): Path = when (this) {
    CodexAccountProfile.PRIMARY -> environment["CODEX_HOME"]?.takeIf(String::isNotBlank)?.let(Path::of)
        ?: Path.of(System.getProperty("user.home"), ".codex")
    CodexAccountProfile.SECONDARY -> Path.of(System.getProperty("user.home"), ".codex-ai-code-2")
}

internal fun codexAccountEmail(account: JsonObject): String? {
    if (account["type"] != JsonPrimitive("chatgpt")) return null
    return (account["email"] as? JsonPrimitive)
        ?.takeIf { it.isString }
        ?.content
        ?.takeIf { it.isNotBlank() && it.none(Char::isISOControl) }
}

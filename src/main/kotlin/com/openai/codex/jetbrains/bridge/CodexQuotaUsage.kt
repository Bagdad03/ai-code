package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

internal data class CodexQuotaUsage(
    val fiveHourUsedPercent: Int? = null,
    val weeklyUsedPercent: Int? = null,
    val fiveHourResetsAt: Long? = null,
    val weeklyResetsAt: Long? = null,
) {
    fun merge(bucket: JsonObject): CodexQuotaUsage {
        var combined = this
        for (key in listOf("primary", "secondary")) {
            val window = bucket.objectAt(key) ?: continue
            val used = window.numberAt("usedPercent")?.intOrNull?.takeIf { it >= 0 } ?: continue
            val resetsAt = window.numberAt("resetsAt")?.longOrNull?.takeIf { it > 0 }
            combined = when (window.numberAt("windowDurationMins")?.intOrNull) {
                300 -> combined.copy(fiveHourUsedPercent = used, fiveHourResetsAt = resetsAt)
                10_080 -> combined.copy(weeklyUsedPercent = used, weeklyResetsAt = resetsAt)
                else -> combined
            }
        }
        return combined
    }
}

internal fun JsonObject.codexQuotaBucket(): JsonObject? =
    objectAt("rateLimitsByLimitId")?.objectAt("codex") ?: objectAt("rateLimits")?.takeIf { it.isCodexQuotaBucket() }

internal fun JsonObject.isCodexQuotaBucket(): Boolean =
    when (this["limitId"]) {
        null, JsonNull, JsonPrimitive("codex") -> true
        else -> false
    }

private fun JsonObject.numberAt(key: String): JsonPrimitive? =
    (this[key] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)

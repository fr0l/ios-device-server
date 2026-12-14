package com.badoo.automation.isim.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/** Builds a JSON object from Kotlin values, dropping null entries. */
internal fun jsonOf(vararg pairs: Pair<String, Any?>): JsonObject =
    JsonObject(pairs.mapNotNull { (key, value) -> value?.let { key to toJson(it) } }.toMap())

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content

internal fun JsonObject.child(key: String): JsonObject? = this[key] as? JsonObject

internal fun JsonElement.stringOrNull(): String? = (this as? JsonPrimitive)?.takeUnless { it is JsonNull }?.jsonPrimitive?.content

private fun toJson(value: Any): JsonElement = when (value) {
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Map<*, *> -> JsonObject(value.entries.associate { (k, v) -> k.toString() to (v?.let(::toJson) ?: JsonNull) })
    is List<*> -> JsonArray(value.map { it?.let(::toJson) ?: JsonNull })
    else -> error("Unsupported JSON value ${value::class}")
}

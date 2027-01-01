package app.yond.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

// For what agents send: they vary, so whatever is missing or of another type is null, not an error.

internal fun JsonElement?.obj(name: String): JsonObject? = (this as? JsonObject)?.get(name) as? JsonObject
internal fun JsonElement?.text(name: String): String? = ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
internal fun JsonElement?.long(name: String): Long? = ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.longOrNull
internal fun JsonElement?.int(name: String): Int? = ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.intOrNull
internal fun JsonElement?.list(name: String): List<JsonElement>? = (this as? JsonObject)?.get(name) as? JsonArray

package dev.tear.host.json

/** An object from [pairs], in argument order; a duplicate or `__proto__` key is refused. */
fun jsonObj(vararg pairs: Pair<String, JsonValue>): JsonObject {
    val entries = LinkedHashMap<String, JsonValue>(pairs.size)
    for ((key, value) in pairs) {
        if (key == JSON_FORBIDDEN_KEY) {
            throw JsonParseException("forbidden object key \"$key\"")
        }
        if (entries.put(key, value) != null) {
            throw JsonParseException("duplicate object key ${JsonWriter.escapeString(key)}")
        }
    }
    return JsonObject(entries)
}

/** An object from [entries], keeping the map's order; a `__proto__` key is refused. */
fun jsonObj(entries: Map<String, JsonValue>): JsonObject {
    val copy = LinkedHashMap<String, JsonValue>(entries.size)
    for ((key, value) in entries) {
        if (key == JSON_FORBIDDEN_KEY) {
            throw JsonParseException("forbidden object key \"$key\"")
        }
        copy[key] = value
    }
    return JsonObject(copy)
}

/** An array of [items], in argument order. */
fun jsonArr(vararg items: JsonValue): JsonArray = JsonArray(items.toList())

/** An array of [items], in iteration order. */
fun jsonArr(items: Iterable<JsonValue>): JsonArray = JsonArray(items.toList())

/** A JSON string. */
fun jsonStr(value: String): JsonString = JsonString(value)

/** A JSON whole number from an `Int`. */
fun jsonInt(value: Int): JsonLong = JsonLong(value.toLong())

/** A JSON whole number from a `Long`. */
fun jsonLong(value: Long): JsonLong = JsonLong(value)

/** A JSON boolean. */
fun jsonBool(value: Boolean): JsonBool = JsonBool(value)

/** The JSON `null`. */
fun jsonNull(): JsonNull = JsonNull

/** This value's compact JSON text. */
fun JsonValue.toJsonString(): String = JsonWriter.write(this)
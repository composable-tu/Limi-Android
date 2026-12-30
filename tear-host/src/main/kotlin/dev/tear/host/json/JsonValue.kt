package dev.tear.host.json

import java.math.BigDecimal

/**
 * A JSON value as tear's host protocol models it.
 *
 * The model has eight variants: null, boolean, signed 64-bit integer, unsigned 64-bit integer,
 * finite double, string, array and object. Whole numbers keep their exact decimal digits; a number
 * written with a fraction or an exponent (or an integer too large for both 64-bit forms) becomes a
 * [JsonDouble].
 *
 * [JsonDouble] may hold a value the wire refuses (NaN, an infinity, negative zero) so a decoder can
 * reject it with a precise protocol error instead of failing inside a constructor. [JsonWriter] and
 * [JsonParser.validateRawJson] are the gates that enforce it.
 */
sealed interface JsonValue

/** The JSON literal `null`. */
data object JsonNull : JsonValue

/** The JSON literals `true` and `false`. */
data class JsonBool(val value: Boolean) : JsonValue

/** A whole number that fits a signed 64-bit integer. */
data class JsonLong(val value: Long) : JsonValue

/** A non-negative whole number above `Long.MAX_VALUE` that fits an unsigned 64-bit integer. */
data class JsonULong(val value: ULong) : JsonValue

/** A number written with a fraction or an exponent, or an integer too large for both 64-bit forms. */
data class JsonDouble(val value: Double) : JsonValue

/** A string. A value produced by [JsonParser] never contains an unpaired surrogate. */
data class JsonString(val value: String) : JsonValue

/** An array, in wire order. */
data class JsonArray(val items: List<JsonValue>) : JsonValue {
    val size: Int get() = items.size

    operator fun get(index: Int): JsonValue = items[index]

    companion object {
        val EMPTY: JsonArray = JsonArray(emptyList())

        fun of(vararg items: JsonValue): JsonArray = JsonArray(items.toList())

        fun of(items: Iterable<JsonValue>): JsonArray = JsonArray(items.toList())
    }
}

/**
 * An object whose keys keep insertion order (a [LinkedHashMap] when the parser built it); keys are
 * unique and are never `__proto__`.
 */
data class JsonObject(val entries: Map<String, JsonValue>) : JsonValue {
    val size: Int get() = entries.size

    val keys: Set<String> get() = entries.keys

    operator fun get(key: String): JsonValue? = entries[key]

    fun containsKey(key: String): Boolean = entries.containsKey(key)

    companion object {
        val EMPTY: JsonObject = JsonObject(emptyMap())
    }
}

/** Thrown when JSON text is not exactly what the protocol allows, or a value cannot be written. */
class JsonParseException(message: String) : IllegalArgumentException(message)

/** `__proto__` is refused in both directions so a JavaScript peer can never be poisoned. */
internal const val JSON_FORBIDDEN_KEY: String = "__proto__"

/** Whether this value is one of the three numeric variants. */
val JsonValue.isJsonNumber: Boolean
    get() = this is JsonLong || this is JsonULong || this is JsonDouble

/** This value as an object, or `null` for any other variant. */
val JsonValue.asObject: JsonObject?
    get() = this as? JsonObject

/** This value as an array, or `null` for any other variant. */
val JsonValue.asArray: JsonArray?
    get() = this as? JsonArray

/** This value as a string, or `null` for any other variant. */
val JsonValue.asString: String?
    get() = (this as? JsonString)?.value

/** This value as a boolean, or `null` for any other variant. */
val JsonValue.asBool: Boolean?
    get() = (this as? JsonBool)?.value

/** Whether this is the JSON `null`. */
val JsonValue.isJsonNull: Boolean
    get() = this === JsonNull

/** This value as an exact signed 64-bit integer, or `null` when it is not integral or out of range. */
val JsonValue.asLong: Long?
    get() = when (this) {
        is JsonLong -> value
        is JsonULong -> if (value <= Long.MAX_VALUE.toULong()) value.toLong() else null
        is JsonDouble -> exactLongOrNull(value)
        else -> null
    }

/** This value as an exact unsigned 64-bit integer, or `null` when it is negative, fractional or too large. */
val JsonValue.asULong: ULong?
    get() = when (this) {
        is JsonLong -> if (value >= 0L) value.toULong() else null
        is JsonULong -> value
        is JsonDouble -> exactULongOrNull(value)
        else -> null
    }

/** This value as a (possibly lossy) double, or `null` when it is not a number. */
val JsonValue.asDouble: Double?
    get() = when (this) {
        is JsonDouble -> value
        is JsonLong -> value.toDouble()
        is JsonULong -> value.toDouble()
        else -> null
    }

/** This value as an `Int`, or `null` when it is not an exact 32-bit integer. */
val JsonValue.asInt: Int?
    get() = asLong?.takeIf { it >= Int.MIN_VALUE && it <= Int.MAX_VALUE }?.toInt()

/**
 * Protocol equality: numeric variants compare by exact value, so `5`, `5u` and `5.0` are equal, and
 * objects compare by key set regardless of insertion order.
 */
fun JsonValue.equalTo(other: JsonValue): Boolean {
    if (this === other) return true
    return when (this) {
        JsonNull -> other === JsonNull
        is JsonBool -> other is JsonBool && value == other.value
        is JsonString -> other is JsonString && value == other.value
        is JsonLong, is JsonULong, is JsonDouble -> numericEquals(other)
        is JsonArray ->
            other is JsonArray &&
                items.size == other.items.size &&
                items.indices.all { items[it].equalTo(other.items[it]) }
        is JsonObject ->
            other is JsonObject &&
                entries.size == other.entries.size &&
                entries.all { (key, value) -> other.entries[key]?.let { value.equalTo(it) } ?: false }
    }
}

/** Whether both values are numbers with the same exact value. */
fun JsonValue.numericEquals(other: JsonValue): Boolean {
    if (!isJsonNumber || !other.isJsonNumber) return false
    if (this is JsonLong && other is JsonLong) return value == other.value
    if (this is JsonULong && other is JsonULong) return value == other.value
    if (this is JsonDouble && other is JsonDouble) return value == other.value
    val a = numberAsBigDecimal(this) ?: return false
    val b = numberAsBigDecimal(other) ?: return false
    return a.compareTo(b) == 0
}

private fun numberAsBigDecimal(value: JsonValue): BigDecimal? = when (value) {
    is JsonLong -> BigDecimal.valueOf(value.value)
    is JsonULong -> BigDecimal(value.value.toString())
    is JsonDouble -> if (value.value.isFinite()) BigDecimal(value.value.toString()) else null
    else -> null
}

internal fun exactLongOrNull(value: Double): Long? {
    if (!value.isFinite()) return null
    return try {
        BigDecimal(value).longValueExact()
    } catch (_: ArithmeticException) {
        null
    } catch (_: NumberFormatException) {
        null
    }
}

internal fun exactULongOrNull(value: Double): ULong? {
    if (!value.isFinite() || value < 0.0) return null
    return try {
        val text = BigDecimal(value).toBigIntegerExact().toString()
        if (text.length > 20) null else text.toULongOrNull()
    } catch (_: ArithmeticException) {
        null
    } catch (_: NumberFormatException) {
        null
    }
}
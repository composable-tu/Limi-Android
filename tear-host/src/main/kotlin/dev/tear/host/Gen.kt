package dev.tear.host

import dev.tear.host.json.JsonArray
import dev.tear.host.json.JsonBool
import dev.tear.host.json.JsonLong
import dev.tear.host.json.JsonObject
import dev.tear.host.json.JsonString
import dev.tear.host.json.JsonValue
import dev.tear.host.json.JsonWriter
import dev.tear.host.json.jsonBool
import dev.tear.host.json.jsonInt
import dev.tear.host.json.jsonLong
import dev.tear.host.json.jsonObj
import dev.tear.host.json.jsonStr

/**
 * A generator of action arguments, as the JSON description tear's engine draws from.
 *
 * It matches the TypeScript g.* descriptions, the Rust tear_host::g builders and the Swift
 * TearHost.g builders byte for byte, so a choice a Kotlin test offers draws the same action as
 * the same choice in any other language.
 */
public data class GenDesc(public val json: JsonValue) {
    /** The description as JSON text. */
    public fun toJson(): String = JsonWriter.write(json)

    override fun toString(): String = toJson()
}

/**
 * Builders for [GenDesc], named as the TypeScript g.* builders.
 *
 * Every builder validates its arguments and throws [IllegalArgumentException] on a mistake (an
 * empty set to draw from, a weight below 1, min past max): a broken description is a bug in the
 * test, not a failed trial.
 */
public object g {
    /** Every Unicode character, the default charset of [string]. */
    public const val UNICODE: String = "unicode"

    /** Letters and digits. */
    public const val ALPHANUMERIC: String = "alphanumeric"

    /** ASCII characters. */
    public const val ASCII: String = "ascii"

    /** Printable ASCII characters. */
    public const val ASCII_PRINTABLE: String = "ascii_printable"

    private val charsets: Set<String> = setOf(UNICODE, ALPHANUMERIC, ASCII, ASCII_PRINTABLE)
    private val integerLike = Regex("^(?:0|[1-9][0-9]*)$")

    /** Always draws [value]. */
    public fun constant(value: JsonValue): GenDesc =
        GenDesc(jsonObj("kind" to jsonStr("const"), "value" to value))

    /** Always draws a string. */
    public fun constant(value: String): GenDesc = constant(JsonString(value))

    /** Always draws a boolean. */
    public fun constant(value: Boolean): GenDesc = constant(JsonBool(value))

    /** Always draws an integer. */
    public fun constant(value: Long): GenDesc = constant(JsonLong(value))

    /** Always draws an integer. */
    public fun constant(value: Int): GenDesc = constant(JsonLong(value.toLong()))

    /** Draws true or false. */
    public fun bool(): GenDesc = GenDesc(jsonObj("kind" to jsonStr("bool")))

    /** Draws an integer between [min] and [max], both included. */
    public fun int(min: Long, max: Long): GenDesc {
        require(min <= max) { "g.int: min " + min + " is past max " + max }
        return GenDesc(jsonObj("kind" to jsonStr("int"), "min" to jsonLong(min), "max" to jsonLong(max)))
    }

    /** Draws an integer between [min] and [max], both included. */
    public fun int(min: Int, max: Int): GenDesc = int(min.toLong(), max.toLong())

    /**
     * Draws a string of [charset] characters, between [minLen] and [maxLen] long when given.
     * The engine defaults to 0 and 64.
     */
    public fun string(minLen: Int? = null, maxLen: Int? = null, charset: String = UNICODE): GenDesc {
        require(charset in charsets) { "g.string: unknown charset " + charset }
        require(minLen == null || minLen >= 0) { "g.string: minLen is 0 or more, not " + minLen }
        require(maxLen == null || maxLen >= 0) { "g.string: maxLen is 0 or more, not " + maxLen }
        require(minLen == null || maxLen == null || minLen <= maxLen) {
            "g.string: minLen " + minLen + " is past maxLen " + maxLen
        }
        val entries = LinkedHashMap<String, JsonValue>()
        entries["kind"] = jsonStr("string")
        entries["charset"] = jsonStr(charset)
        if (minLen != null) entries["minLen"] = jsonInt(minLen)
        if (maxLen != null) entries["maxLen"] = jsonInt(maxLen)
        return GenDesc(JsonObject(entries))
    }

    /** Draws an alphanumeric string. */
    public fun alphanumeric(minLen: Int? = null, maxLen: Int? = null): GenDesc =
        string(minLen, maxLen, ALPHANUMERIC)

    /** Draws an ASCII string. */
    public fun ascii(minLen: Int? = null, maxLen: Int? = null): GenDesc =
        string(minLen, maxLen, ASCII)

    /** Draws a printable ASCII string. */
    public fun asciiPrintable(minLen: Int? = null, maxLen: Int? = null): GenDesc =
        string(minLen, maxLen, ASCII_PRINTABLE)

    /** Draws one of [values]. */
    public fun element(values: List<JsonValue>): GenDesc {
        require(values.isNotEmpty()) { "g.element needs at least one value to draw from" }
        return GenDesc(jsonObj("kind" to jsonStr("element"), "values" to JsonArray(values)))
    }

    /** Draws one of [values]. */
    public fun element(vararg values: JsonValue): GenDesc = element(values.toList())

    /** Draws from one of [of], evenly. */
    public fun oneOf(vararg of: GenDesc): GenDesc = oneOf(of.toList())

    /** Draws from one of [of], evenly. */
    public fun oneOf(of: List<GenDesc>): GenDesc {
        require(of.isNotEmpty()) { "g.oneOf needs at least one generator to draw from" }
        return GenDesc(jsonObj("kind" to jsonStr("oneOf"), "of" to JsonArray(of.map { it.json })))
    }

    /** Draws from each generator in proportion to its weight (1 or more). */
    public fun frequency(vararg of: Pair<Int, GenDesc>): GenDesc {
        require(of.isNotEmpty()) { "g.frequency needs at least one generator to draw from" }
        val items = of.map { (weight, gen) ->
            require(weight >= 1) { "g.frequency: each weight must be a whole number >= 1, got " + weight }
            jsonObj("weight" to jsonInt(weight), "gen" to gen.json)
        }
        return GenDesc(jsonObj("kind" to jsonStr("frequency"), "of" to JsonArray(items)))
    }

    /** Draws null or a value from [of]. */
    public fun optional(of: GenDesc): GenDesc =
        GenDesc(jsonObj("kind" to jsonStr("option"), "of" to of.json))

    /** Draws null or a value from [of]; the same generator as [optional]. */
    public fun option(of: GenDesc): GenDesc = optional(of)

    /** Draws an array of values from [of], between [minLen] and [maxLen] long when given. */
    public fun arrayOf(of: GenDesc, minLen: Int? = null, maxLen: Int? = null): GenDesc {
        require(minLen == null || minLen >= 0) { "g.array: minLen is 0 or more, not " + minLen }
        require(maxLen == null || maxLen >= 0) { "g.array: maxLen is 0 or more, not " + maxLen }
        require(minLen == null || maxLen == null || minLen <= maxLen) {
            "g.array: minLen " + minLen + " is past maxLen " + maxLen
        }
        val entries = LinkedHashMap<String, JsonValue>()
        entries["kind"] = jsonStr("array")
        entries["of"] = of.json
        if (minLen != null) entries["minLen"] = jsonInt(minLen)
        if (maxLen != null) entries["maxLen"] = jsonInt(maxLen)
        return GenDesc(JsonObject(entries))
    }

    /** Draws an array of values from [of]; the same generator as [arrayOf]. */
    public fun array(of: GenDesc, minLen: Int? = null, maxLen: Int? = null): GenDesc =
        arrayOf(of, minLen, maxLen)

    /** Draws a fixed-length array, one value from each generator. */
    public fun tuple(vararg of: GenDesc): GenDesc {
        require(of.isNotEmpty()) { "g.tuple needs at least one generator" }
        return GenDesc(jsonObj("kind" to jsonStr("tuple"), "of" to JsonArray(of.map { it.json })))
    }

    /**
     * Draws an object field by field, in author order. Plain values become constants, and
     * [order] names the fields' order on the wire when it differs from the arguments' order.
     */
    public fun objectOf(vararg fields: Pair<String, GenDesc>, order: List<String>? = null): GenDesc {
        require(fields.isNotEmpty()) { "g.object needs at least one field" }
        val encoded = LinkedHashMap<String, JsonValue>()
        for ((key, gen) in fields) {
            require(key.isNotEmpty()) { "g.object: a field's name must not be empty" }
            require(!encoded.containsKey(key)) { "g.object: duplicate field \"" + key + "\"" }
            encoded[key] = gen.json
        }
        return objectDesc(encoded, order)
    }

    /** Draws an object field by field; the same generator as [objectOf], from a map. */
    public fun map(fields: Map<String, GenDesc>, order: List<String>? = null): GenDesc {
        require(fields.isNotEmpty()) { "g.object needs at least one field" }
        val encoded = LinkedHashMap<String, JsonValue>()
        for ((key, gen) in fields) {
            require(key.isNotEmpty()) { "g.object: a field's name must not be empty" }
            require(!encoded.containsKey(key)) { "g.object: duplicate field \"" + key + "\"" }
            encoded[key] = gen.json
        }
        return objectDesc(encoded, order)
    }

    private fun objectDesc(encoded: LinkedHashMap<String, JsonValue>, order: List<String>?): GenDesc {
        val keys = encoded.keys.toList()
        val resolved: List<String>? = when {
            order != null -> {
                require(order.size == keys.size) { "g.object: order must list every field" }
                require(order.toSet() == keys.toSet()) { "g.object: order names an unknown or missing field" }
                require(order.size == order.toSet().size) { "g.object: order names a field twice" }
                order
            }
            // JSON objects reorder integer-like keys, so their order must ride along.
            keys.any { integerLike.matches(it) } -> keys
            else -> null
        }
        val entries = LinkedHashMap<String, JsonValue>()
        entries["kind"] = jsonStr("object")
        entries["fields"] = JsonObject(encoded)
        if (resolved != null) entries["order"] = JsonArray(resolved.map { jsonStr(it) })
        return GenDesc(JsonObject(entries))
    }
}
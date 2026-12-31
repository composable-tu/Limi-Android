package dev.tear.host.json

/**
 * Strict recursive-descent JSON parser and validator for tear's host protocol (v4).
 *
 * The parser refuses everything the wire refuses: nesting deeper than [DEFAULT_MAX_DEPTH],
 * duplicate object keys, the `__proto__` key, negative zero, non-finite numbers, leading zeros,
 * trailing commas, trailing content, raw control characters in strings and unpaired unicode
 * surrogates. Errors are [JsonParseException] instances whose message names the JSON path
 * (`$.a[0].b`) and the offset in the input.
 */
object JsonParser {

    /** Deepest nesting of `{` and `[` the parser accepts. */
    const val DEFAULT_MAX_DEPTH: Int = 64

    /** Parses one JSON document, refusing anything after the top-level value. */
    fun parse(text: String, maxDepth: Int = DEFAULT_MAX_DEPTH): JsonValue {
        if (maxDepth < 1) throw JsonParseException("maxDepth must be at least 1, got $maxDepth")
        return Parser(text, maxDepth).parseDocument()
    }

    /**
     * Reads a decimal u64 string exactly: non-empty, ASCII digits only, `"0"` or no leading zero,
     * and no larger than `18446744073709551615`. [field] names the value in the error message.
     */
    fun parseDecimalU64(text: String, field: String): ULong {
        if (text.isEmpty()) {
            throw JsonParseException("$field must be a decimal u64 string, got an empty string")
        }
        for (index in text.indices) {
            val char = text[index]
            if (char !in '0'..'9') {
                throw JsonParseException(
                    "$field must be a decimal u64 string of ASCII digits, " +
                        "found ${describeChar(char)} at index $index (got ${preview(text)})"
                )
            }
        }
        if (text.length > 1 && text[0] == '0') {
            throw JsonParseException("$field must not have leading zeros (got ${preview(text)})")
        }
        if (text.length > 20) {
            throw JsonParseException("$field is larger than u64::MAX (got ${preview(text)})")
        }
        return text.toULongOrNull()
            ?: throw JsonParseException("$field is larger than u64::MAX (got ${preview(text)})")
    }

    /**
     * Validates a value the host built (a snapshot, a state, an action) before it goes on the wire:
     * nesting depth, `__proto__` keys, duplicate keys, unpaired surrogates, non-finite numbers and
     * negative zero. An object built as [JsonObject] cannot hold duplicate keys, so the duplicate
     * check only fires for a foreign [Map] implementation.
     */
    fun validateRawJson(value: JsonValue, maxDepth: Int = DEFAULT_MAX_DEPTH) {
        if (maxDepth < 1) throw JsonParseException("maxDepth must be at least 1, got $maxDepth")
        validateValue(value, 0, "$", maxDepth)
    }

    private fun validateValue(value: JsonValue, depth: Int, path: String, maxDepth: Int) {
        when (value) {
            JsonNull, is JsonBool, is JsonLong, is JsonULong -> Unit
            is JsonDouble -> {
                if (!value.value.isFinite()) {
                    throw JsonParseException("non-finite number is not allowed at $path")
                }
                if (value.value == 0.0 && 1.0 / value.value < 0.0) {
                    throw JsonParseException("negative zero is not allowed at $path")
                }
            }
            is JsonString -> validateString(value.value, path)
            is JsonArray -> {
                val inner = enter(depth, maxDepth, path)
                value.items.forEachIndexed { index, item ->
                    validateValue(item, inner, "$path[$index]", maxDepth)
                }
            }
            is JsonObject -> {
                val inner = enter(depth, maxDepth, path)
                val seen = HashSet<String>(value.entries.size)
                for ((key, child) in value.entries) {
                    val keyPath = childPath(path, key)
                    if (key == JSON_FORBIDDEN_KEY) {
                        throw JsonParseException("forbidden object key \"$key\" at $keyPath")
                    }
                    if (!seen.add(key)) {
                        throw JsonParseException(
                            "duplicate object key ${JsonWriter.escapeString(key)} at $keyPath"
                        )
                    }
                    validateString(key, keyPath)
                    validateValue(child, inner, keyPath, maxDepth)
                }
            }
        }
    }

    private fun enter(depth: Int, maxDepth: Int, path: String): Int {
        val inner = depth + 1
        if (inner > maxDepth) {
            throw JsonParseException("maximum nesting depth of $maxDepth exceeded at $path")
        }
        return inner
    }

    private fun validateString(text: String, path: String) {
        var index = 0
        while (index < text.length) {
            val char = text[index]
            if (Character.isHighSurrogate(char)) {
                if (index + 1 >= text.length || !Character.isLowSurrogate(text[index + 1])) {
                    throw JsonParseException(
                        "unpaired high surrogate U+${hex4(char.code)} in string at $path"
                    )
                }
                index += 2
            } else if (Character.isLowSurrogate(char)) {
                throw JsonParseException(
                    "unpaired low surrogate U+${hex4(char.code)} in string at $path"
                )
            } else {
                index += 1
            }
        }
    }
}

internal fun childPath(path: String, key: String): String {
    val simple = key.isNotEmpty() && key.all { it == '_' || it == '$' || it.isLetterOrDigit() }
    return if (simple) "$path.$key" else "$path[${JsonWriter.escapeString(key)}]"
}

internal fun describeChar(char: Char): String {
    val code = char.code
    return if (code < 0x20 || code in 0x7F..0x9F) "U+${hex4(code)}" else "'$char'"
}

internal fun hex4(code: Int): String = code.toString(16).uppercase().padStart(4, '0')

internal fun preview(text: String): String =
    if (text.length <= 80) JsonWriter.escapeString(text)
    else JsonWriter.escapeString(text.substring(0, 80)) + "…"

private class Parser(private val text: String, private val maxDepth: Int) {

    private var pos: Int = 0

    fun parseDocument(): JsonValue {
        if (text.isEmpty()) fail("unexpected end of input", "$", 0)
        if (text[0] == '\uFEFF') fail("a byte order mark is not allowed", "$", 0)
        skipWhitespace()
        if (pos >= text.length) fail("unexpected end of input", "$", 0)
        val value = parseValue("$", 0)
        skipWhitespace()
        if (pos < text.length) fail("unexpected content after the top-level value", "$")
        return value
    }

    private fun parseValue(path: String, depth: Int): JsonValue {
        if (pos >= text.length) fail("unexpected end of input", path)
        return when (val char = text[pos]) {
            '{' -> parseObject(path, depth)
            '[' -> parseArray(path, depth)
            '"' -> JsonString(parseString(path))
            't' -> {
                expectWord("true", path)
                JsonBool(true)
            }
            'f' -> {
                expectWord("false", path)
                JsonBool(false)
            }
            'n' -> {
                expectWord("null", path)
                JsonNull
            }
            else ->
                if (char == '-' || char in '0'..'9') parseNumber(path)
                else fail("unexpected character ${describeChar(char)}", path)
        }
    }

    private fun parseObject(path: String, depth: Int): JsonObject {
        val inner = enter(depth, path)
        pos += 1
        val entries = LinkedHashMap<String, JsonValue>()
        skipWhitespace()
        if (pos < text.length && text[pos] == '}') {
            pos += 1
            return JsonObject(entries)
        }
        while (true) {
            skipWhitespace()
            if (pos >= text.length) fail("unexpected end of input in object", path)
            if (text[pos] != '"') {
                fail("expected an object key string but found ${describeChar(text[pos])}", path)
            }
            val keyOffset = pos
            val key = parseString(path)
            val keyPath = childPath(path, key)
            if (key == JSON_FORBIDDEN_KEY) fail("forbidden object key \"$key\"", keyPath, keyOffset)
            if (entries.containsKey(key)) {
                fail("duplicate object key ${JsonWriter.escapeString(key)}", keyPath, keyOffset)
            }
            skipWhitespace()
            if (pos >= text.length || text[pos] != ':') {
                fail("expected ':' after object key ${JsonWriter.escapeString(key)}", path)
            }
            pos += 1
            skipWhitespace()
            entries[key] = parseValue(keyPath, inner)
            skipWhitespace()
            if (pos >= text.length) fail("unexpected end of input in object", path)
            when (text[pos]) {
                ',' -> {
                    pos += 1
                    skipWhitespace()
                    if (pos < text.length && text[pos] == '}') fail("trailing comma in object", path)
                }
                '}' -> {
                    pos += 1
                    return JsonObject(entries)
                }
                else -> fail("expected ',' or '}' but found ${describeChar(text[pos])}", path)
            }
        }
    }

    private fun parseArray(path: String, depth: Int): JsonArray {
        val inner = enter(depth, path)
        pos += 1
        val items = ArrayList<JsonValue>()
        skipWhitespace()
        if (pos < text.length && text[pos] == ']') {
            pos += 1
            return JsonArray(items)
        }
        while (true) {
            skipWhitespace()
            if (pos >= text.length) fail("unexpected end of input in array", path)
            items.add(parseValue("$path[${items.size}]", inner))
            skipWhitespace()
            if (pos >= text.length) fail("unexpected end of input in array", path)
            when (text[pos]) {
                ',' -> {
                    pos += 1
                    skipWhitespace()
                    if (pos < text.length && text[pos] == ']') fail("trailing comma in array", path)
                }
                ']' -> {
                    pos += 1
                    return JsonArray(items)
                }
                else -> fail("expected ',' or ']' but found ${describeChar(text[pos])}", path)
            }
        }
    }

    private fun enter(depth: Int, path: String): Int {
        val inner = depth + 1
        if (inner > maxDepth) fail("maximum nesting depth of $maxDepth exceeded", path)
        return inner
    }

    private fun parseString(path: String): String {
        val start = pos
        pos += 1
        val builder = StringBuilder()
        while (true) {
            if (pos >= text.length) fail("unterminated string literal", path, start)
            val char = text[pos]
            when {
                char == '"' -> {
                    pos += 1
                    return builder.toString()
                }
                char == '\\' -> {
                    pos += 1
                    parseEscape(builder, path, start)
                }
                char < ' ' -> fail(
                    "unescaped control character U+${hex4(char.code)} in string",
                    path
                )
                Character.isHighSurrogate(char) -> {
                    if (pos + 1 >= text.length || !Character.isLowSurrogate(text[pos + 1])) {
                        fail("unpaired high surrogate U+${hex4(char.code)} in string", path, start + 1)
                    }
                    builder.append(char).append(text[pos + 1])
                    pos += 2
                }
                Character.isLowSurrogate(char) ->
                    fail("unpaired low surrogate U+${hex4(char.code)} in string", path, start + 1)
                else -> {
                    builder.append(char)
                    pos += 1
                }
            }
        }
    }

    private fun parseEscape(builder: StringBuilder, path: String, start: Int) {
        if (pos >= text.length) fail("unterminated string escape", path, start)
        val offset = pos - 1
        when (val escape = text[pos]) {
            '"' -> {
                builder.append('"')
                pos += 1
            }
            '\\' -> {
                builder.append('\\')
                pos += 1
            }
            '/' -> {
                builder.append('/')
                pos += 1
            }
            'b' -> {
                builder.append('\b')
                pos += 1
            }
            'f' -> {
                builder.append('\u000C')
                pos += 1
            }
            'n' -> {
                builder.append('\n')
                pos += 1
            }
            'r' -> {
                builder.append('\r')
                pos += 1
            }
            't' -> {
                builder.append('\t')
                pos += 1
            }
            'u' -> {
                pos += 1
                parseUnicodeEscape(builder, path, offset)
            }
            else -> fail("invalid escape sequence \\${describeChar(escape)}", path, offset)
        }
    }

    private fun parseUnicodeEscape(builder: StringBuilder, path: String, escapeOffset: Int) {
        val high = readHex4(path, escapeOffset)
        if (high in 0xD800..0xDBFF) {
            if (pos + 1 >= text.length || text[pos] != '\\' || text[pos + 1] != 'u') {
                fail("unpaired high surrogate U+${hex4(high)} in string", path, escapeOffset)
            }
            pos += 2
            val low = readHex4(path, escapeOffset)
            if (low !in 0xDC00..0xDFFF) {
                fail("unpaired high surrogate U+${hex4(high)} in string", path, escapeOffset)
            }
            builder.append(high.toChar()).append(low.toChar())
        } else if (high in 0xDC00..0xDFFF) {
            fail("unpaired low surrogate U+${hex4(high)} in string", path, escapeOffset)
        } else {
            builder.append(high.toChar())
        }
    }

    private fun readHex4(path: String, escapeOffset: Int): Int {
        if (pos + 4 > text.length) fail("truncated \\u escape", path, escapeOffset)
        var value = 0
        var count = 0
        while (count < 4) {
            val digit = hexDigit(text[pos])
            if (digit < 0) fail("invalid \\u escape: expected four hex digits", path, escapeOffset)
            value = (value shl 4) or digit
            pos += 1
            count += 1
        }
        return value
    }

    private fun parseNumber(path: String): JsonValue {
        val start = pos
        val negative = text[pos] == '-'
        if (negative) pos += 1
        if (pos >= text.length) fail("incomplete number", path, start)

        val integerStart = pos
        if (text[pos] == '0') {
            pos += 1
            if (pos < text.length && text[pos].isAsciiDigit()) {
                fail("leading zeros are not allowed in numbers", path, start)
            }
        } else if (text[pos] in '1'..'9') {
            while (pos < text.length && text[pos].isAsciiDigit()) pos += 1
        } else {
            fail("invalid number: expected a digit", path, start)
        }
        val integerEnd = pos

        var fractionStart = pos
        var fractionEnd = pos
        var hasFraction = false
        if (pos < text.length && text[pos] == '.') {
            hasFraction = true
            pos += 1
            fractionStart = pos
            if (pos >= text.length || !text[pos].isAsciiDigit()) {
                fail("expected at least one digit after the decimal point", path, start)
            }
            while (pos < text.length && text[pos].isAsciiDigit()) pos += 1
            fractionEnd = pos
        }

        var hasExponent = false
        if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
            hasExponent = true
            pos += 1
            if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos += 1
            if (pos >= text.length || !text[pos].isAsciiDigit()) {
                fail("expected at least one digit in the exponent", path, start)
            }
            while (pos < text.length && text[pos].isAsciiDigit()) pos += 1
        }

        if (negative) {
            val integerDigits = text.substring(integerStart, integerEnd)
            val fractionDigits = if (hasFraction) text.substring(fractionStart, fractionEnd) else ""
            if (integerDigits.all { it == '0' } && fractionDigits.all { it == '0' }) {
                fail("negative zero is not allowed", path, start)
            }
        }

        val lexeme = text.substring(start, pos)
        if (!hasFraction && !hasExponent) {
            val asLong = lexeme.toLongOrNull()
            if (asLong != null) return JsonLong(asLong)
            if (!negative) {
                val asULong = lexeme.toULongOrNull()
                if (asULong != null) return JsonULong(asULong)
            }
            // Past both 64-bit forms a whole number is a double, as serde_json and JSON.parse
            // read it, so a raw app value with an id wider than 64 bits still crosses the wire.
        }
        return finiteDouble(lexeme, path, start)
    }

    private fun finiteDouble(lexeme: String, path: String, start: Int): JsonDouble {
        val value = lexeme.toDouble()
        if (!value.isFinite()) fail("number out of range", path, start)
        if (value == 0.0 && 1.0 / value < 0.0) fail("negative zero is not allowed", path, start)
        return JsonDouble(value)
    }

    private fun expectWord(word: String, path: String) {
        if (!text.startsWith(word, pos)) fail("invalid literal: expected \"$word\"", path)
        pos += word.length
    }

    private fun skipWhitespace() {
        while (pos < text.length) {
            when (text[pos]) {
                ' ', '\t', '\n', '\r' -> pos += 1
                else -> return
            }
        }
    }

    private fun fail(message: String, path: String, at: Int = pos): Nothing {
        throw JsonParseException("$message at $path (offset $at)")
    }
}

private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'

private fun hexDigit(char: Char): Int = when (char) {
    in '0'..'9' -> char - '0'
    in 'a'..'f' -> char - 'a' + 10
    in 'A'..'F' -> char - 'A' + 10
    else -> -1
}
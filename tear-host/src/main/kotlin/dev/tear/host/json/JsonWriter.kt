package dev.tear.host.json

/**
 * Compact, deterministic JSON writer.
 *
 * [write] keeps object keys in insertion order (what this host built) and refuses the values the
 * protocol refuses: non-finite numbers, negative zero and `__proto__` keys.
 *
 * Strings are escaped without escaping `/`, with the short escapes for `\b \f \n \r \t` and
 * lowercase `\u00xx` for the remaining control characters; an unpaired surrogate (which the parser
 * never produces) is written as `\uXXXX` instead of emitting invalid UTF-8.
 */
object JsonWriter {

    /** Writes [value] compactly, keeping object keys in insertion order. */
    fun write(value: JsonValue): String {
        val out = StringBuilder()
        appendValue(out, value)
        return out.toString()
    }

    /** [text] as a quoted JSON string literal, the wire form of a string. */
    fun escapeString(text: String): String = "\"" + escapeContent(text) + "\""

    /** Escapes [text] for a JSON string, without the surrounding quotes. */
    fun escapeContent(text: String): String {
        val out = StringBuilder(text.length + 8)
        var index = 0
        while (index < text.length) {
            val char = text[index]
            when {
                char == '"' -> out.append("\\\"")
                char == '\\' -> out.append("\\\\")
                char == '\b' -> out.append("\\b")
                char == '\u000C' -> out.append("\\f")
                char == '\n' -> out.append("\\n")
                char == '\r' -> out.append("\\r")
                char == '\t' -> out.append("\\t")
                char < ' ' -> appendUnicodeEscape(out, char.code)
                Character.isHighSurrogate(char) -> {
                    if (index + 1 < text.length && Character.isLowSurrogate(text[index + 1])) {
                        out.append(char).append(text[index + 1])
                        index += 1
                    } else {
                        appendUnicodeEscape(out, char.code)
                    }
                }
                Character.isLowSurrogate(char) -> appendUnicodeEscape(out, char.code)
                else -> out.append(char)
            }
            index += 1
        }
        return out.toString()
    }

    /** [text] as a quoted JSON string literal; the same as [escapeString], named for call sites. */
    fun quote(text: String): String = escapeString(text)

    private fun appendValue(out: StringBuilder, value: JsonValue) {
        when (value) {
            JsonNull -> out.append("null")
            is JsonBool -> out.append(if (value.value) "true" else "false")
            is JsonLong -> out.append(value.value)
            is JsonULong -> out.append(value.value)
            is JsonDouble -> out.append(formatDouble(value.value))
            is JsonString -> out.append(escapeString(value.value))
            is JsonArray -> {
                out.append('[')
                value.items.forEachIndexed { index, item ->
                    if (index > 0) out.append(',')
                    appendValue(out, item)
                }
                out.append(']')
            }
            is JsonObject -> {
                val keys = value.entries.keys
                out.append('{')
                keys.forEachIndexed { index, key ->
                    if (key == JSON_FORBIDDEN_KEY) {
                        throw JsonParseException("forbidden object key \"$key\" cannot be written")
                    }
                    if (index > 0) out.append(',')
                    out.append(escapeString(key)).append(':')
                    appendValue(out, value.entries.getValue(key))
                }
                out.append('}')
            }
        }
    }

    /**
     * The shortest decimal that parses back to [value], with a lowercase exponent. Java prints
     * `1.0E21`; the wire wants `1e21`, so an exponent form drops a trailing `.0` in the mantissa.
     */
    internal fun formatDouble(value: Double): String {
        if (!value.isFinite()) {
            throw JsonParseException("non-finite number ${value} cannot be written")
        }
        if (value == 0.0 && 1.0 / value < 0.0) {
            throw JsonParseException("negative zero cannot be written")
        }
        val text = value.toString()
        val exponentAt = text.indexOf('E')
        if (exponentAt < 0) return text
        var mantissa = text.substring(0, exponentAt)
        if (mantissa.endsWith(".0")) mantissa = mantissa.dropLast(2)
        var exponent = text.substring(exponentAt + 1)
        if (exponent.startsWith("+")) exponent = exponent.substring(1)
        return mantissa + "e" + exponent
    }

    private fun appendUnicodeEscape(out: StringBuilder, code: Int) {
        out.append("\\u")
        for (shift in intArrayOf(12, 8, 4, 0)) {
            out.append(HEX_DIGITS[(code shr shift) and 0xF])
        }
    }

    private const val HEX_DIGITS = "0123456789abcdef"
}

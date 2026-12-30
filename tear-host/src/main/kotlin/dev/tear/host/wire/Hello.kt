package dev.tear.host.wire

import dev.tear.host.json.JsonObject
import dev.tear.host.json.JsonParseException
import dev.tear.host.json.JsonParser
import dev.tear.host.json.JsonWriter

/**
 * A hello as one line: `{"v":4,"hello":"host","name":"<name>"}` and a newline, with
 * `,"token":"<token>"` when the run's token is present.
 */
fun encodeHello(hello: Hello): String {
    val out = StringBuilder()
    out.append("{\"v\":").append(hello.v)
    out.append(",\"hello\":").append(JsonWriter.escapeString(hello.hello))
    out.append(",\"name\":").append(JsonWriter.escapeString(hello.name))
    hello.token?.let { out.append(",\"token\":").append(JsonWriter.escapeString(it)) }
    out.append("}\n")
    return out.toString()
}

/**
 * Reads a hello line: a host's, in this protocol version. Strict JSON, `v` 4, `hello` `"host"`,
 * a non-empty name, and an optional non-empty token.
 */
fun decodeHello(line: String): Hello {
    val trimmed = checkFrame(line)
    val value = try {
        JsonParser.parse(trimmed, MAX_JSON_DEPTH)
    } catch (e: JsonParseException) {
        refuse(null, "invalid hello: " + (e.message ?: "malformed JSON"))
    } catch (e: IllegalArgumentException) {
        refuse(null, "invalid hello: " + (e.message ?: "malformed JSON"))
    }
    val obj = value.asObject() ?: refuse(null, "invalid hello: expected a JSON object")
    val version = obj.uint("v") ?: refuse(null, "invalid hello: 'v' must be a number")
    if (version != PROTOCOL_VERSION) {
        refuse(null, "hello for protocol version " + version + ", expected " + PROTOCOL_VERSION)
    }
    val hello = obj.string("hello") ?: refuse(null, "invalid hello: 'hello' must be a string")
    if (hello != "host") {
        refuse(null, "hello from a \"" + hello + "\", expected a host")
    }
    val name = obj.string("name") ?: refuse(null, "invalid hello: 'name' must be a string")
    if (name.isEmpty()) refuse(null, "hello: 'name' must not be empty")
    val token = if (obj.containsKey("token")) {
        obj.string("token") ?: refuse(null, "invalid hello: 'token' must be a string")
    } else {
        null
    }
    if (token != null && token.isEmpty()) refuse(null, "hello: 'token' must not be empty")
    return Hello(v = version, hello = hello, name = name, token = token)
}
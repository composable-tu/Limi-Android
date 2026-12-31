package dev.tear.host.wire

import dev.tear.host.json.JsonArray
import dev.tear.host.json.JsonBool
import dev.tear.host.json.JsonLong
import dev.tear.host.json.JsonObject
import dev.tear.host.json.JsonParseException
import dev.tear.host.json.JsonParser
import dev.tear.host.json.JsonString
import dev.tear.host.json.JsonULong
import dev.tear.host.json.JsonValue
import dev.tear.host.schedule.StepSchedules
import dev.tear.host.schedule.StreamDecisions

/** The protocol's version, sent as `v` in every frame. */
const val PROTOCOL_VERSION: Int = 4

/** The largest frame a host reads without chunking: one mebibyte, newline included. */
const val MAX_FRAME_BYTES: Int = 1_048_576

/** The deepest JSON nesting a frame may have. */
const val MAX_JSON_DEPTH: Int = 64

/** The largest id a JavaScript host reads exactly: 2^53 - 1. */
const val MAX_ID: Long = 9_007_199_254_740_991L

/** Default cap on a reassembled multi-chunk frame (64 MiB). */
const val DEFAULT_MAX_REASSEMBLED_BYTES: Int = 64 * 1024 * 1024

/** Maximum chunks permitted in a single reassembled frame. */
const val MAX_CHUNKS_PER_FRAME: Int = 4096

/** Maximum concurrent in-flight chunked streams tracked by a FrameReassembler. */
const val MAX_IN_FLIGHT_STREAMS: Int = 16

/** What kind of failure a host reports, and the kebab-case name it travels as. */
enum class HostErrorKind(val wire: String) {
    DEFECT("defect"),
    SETTLE_DID_WORK("settle-did-work"),
    NO_QUIET("no-quiet"),
    UNKNOWN_NODE("unknown-node"),
    NOT_OPEN("not-open"),
    UNHOOKED_TRAFFIC("unhooked-traffic"),
    UNHOOKED_TIME("unhooked-time"),
    PROTOCOL("protocol"),
    ASSERT("assert");

    companion object {
        fun fromWire(value: String): HostErrorKind? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * The first line a host sends when it dials tear's socket instead of being started on stdio.
 * [token] is the run's secret (`TEAR_SOCKET_TOKEN`), which a `--listen` listener requires;
 * it is left out of the line when null.
 */
data class Hello(
    val v: Int = PROTOCOL_VERSION,
    val hello: String = "host",
    val name: String = "main",
    val token: String? = null,
)

/** One coverage label a test requires: at least [minPercent] of passing trials must hit it. */
data class CoverRequirement(
    val label: String,
    val minPercent: Double,
)

/** What a host says about one test it serves (`describe`). */
data class TestInfo(
    val id: String,
    val description: String? = null,
    val maxSteps: Int? = null,
    val bug: String? = null,
    val services: List<String>? = null,
    val hosts: List<String>,
    val concurrency: Int? = null,
    val allowPending: Boolean? = null,
    val processes: Int? = null,
    val cover: List<CoverRequirement>? = null,
)

/**
 * One label a check collected. A null [category] means the default `events` category, which is
 * omitted on the wire; any other category travels as-is.
 */
data class LabelWire(
    val tag: String,
    val category: String? = null,
)

/** One weighted choice a test offers: an exact action, or a named generator the engine draws. */
sealed class ChoiceWire {
    abstract val weight: Int?

    data class Exact(val action: JsonValue, override val weight: Int? = null) : ChoiceWire()

    data class Generated(
        val name: String,
        val gen: JsonObject,
        override val weight: Int? = null,
    ) : ChoiceWire()
}

/** A test assertion as the host reports it. */
data class FailureWire(
    val name: String? = null,
    val message: String,
    val expected: JsonValue? = null,
    val observed: JsonValue? = null,
    val pattern: JsonValue? = null,
    val knownBug: Boolean = false,
    val issue: String? = null,
)

/** One header's values: a string sent once, or every string sent for it. */
sealed class HeaderValue {
    data class One(val value: String) : HeaderValue()

    data class Many(val values: List<String>) : HeaderValue()
}

/** A request the app made to a stand-in service, as the engine sees it. */
data class OpenCall(
    val id: String,
    val service: String,
    val method: String,
    val path: String,
    val headers: Map<String, HeaderValue>,
    val body: JsonValue,
    val started: Boolean,
)

/** A command a test's `act` recorded, for tear to perform before it settles. */
sealed class CommandWire {
    data class Send(val host: String, val action: JsonValue, val id: String) : CommandWire()

    data class ServiceReply(val service: String, val call: String, val part: JsonValue) : CommandWire()

    data class Env(val action: JsonObject) : CommandWire()
}

/** A history entry a node recorded, stamped in virtual time. */
data class WireEvent(
    val node: String,
    val name: String,
    val tNs: ULong,
    val data: JsonValue? = null,
)

/** Why a request failed. */
data class ReplyError(
    val kind: HostErrorKind,
    val message: String,
    val stack: String? = null,
    val phase: String? = null,
    val failure: FailureWire? = null,
)

/** How a reply ended. */
sealed class ReplyOutcome {
    data object Plain : ReplyOutcome()

    data class Result(val value: JsonValue) : ReplyOutcome()

    data class Failed(val error: ReplyError) : ReplyOutcome()
}

/**
 * A reply from a host: how it ended, and everything the request did.
 *
 * The Kotlin helper implements the synchronous single-node local-host subset: outcomes are
 * [ReplyOutcome.Plain], [ReplyOutcome.Result] or [ReplyOutcome.Failed], `idle` is always true,
 * and `out`, `done` and `nodes` are always written as empty arrays.
 */
data class ReplyPayload(
    val outcome: ReplyOutcome = ReplyOutcome.Plain,
    val nextTimerNs: ULong? = null,
    val timers: Map<String, ULong?> = emptyMap(),
    val events: List<WireEvent> = emptyList(),
    val decisions: StreamDecisions = StreamDecisions(),
    val commands: List<CommandWire> = emptyList(),
    val labels: List<LabelWire> = emptyList(),
    val nowNs: ULong? = null,
    val state: JsonValue? = null,
)

/** A request from tear to a host. */
sealed class WireRequest {
    data object Describe : WireRequest()

    data class Open(
        val seed: ULong,
        val nowNs: ULong,
        val nodes: List<String>,
        val urls: Map<String, String>,
        val dataDir: String,
        val sharedDir: String? = null,
        val recordDir: String? = null,
        val test: String? = null,
        val bug: String? = null,
        val restart: Boolean = false,
    ) : WireRequest()

    data class Choices(val nowNs: ULong, val calls: List<OpenCall>) : WireRequest()

    data class Act(
        val node: String,
        val nowNs: ULong,
        val action: JsonValue,
        val schedules: StepSchedules = StepSchedules(),
    ) : WireRequest()

    data class Turn(
        val node: String,
        val nowNs: ULong,
        val deliver: JsonValue? = null,
        val timers: Boolean = false,
        val schedules: StepSchedules = StepSchedules(),
    ) : WireRequest()

    data class Settle(val node: String, val nowNs: ULong) : WireRequest()

    data class Check(val nowNs: ULong, val calls: List<OpenCall>) : WireRequest()

    data class Reply(val node: String, val nowNs: ULong, val calls: List<OpenCall>) : WireRequest()

    data class Evict(val node: String, val nowNs: ULong) : WireRequest()

    data object Close : WireRequest()
}

/** A decoded request line: the request, and the id its reply answers. */
data class DecodedRequest(val id: Long, val request: WireRequest)

/** A request tear's host would refuse; `requestId` when it had a usable one. */
class WireProtocolException(
    val requestId: Long?,
    message: String,
) : IllegalArgumentException(message)

// ---------------------------------------------------------------------------------------------
// Shared strict-decoding helpers

internal fun refuse(id: Long?, message: String): Nothing = throw WireProtocolException(id, message)

internal fun JsonValue?.asString(): String? = (this as? JsonString)?.value

internal fun JsonValue?.asBoolean(): Boolean? = (this as? JsonBool)?.value

/** An exact integer, refused for fractions and out-of-range values like serde's u64 typing. */
internal fun JsonValue?.asLong(): Long? = when (this) {
    is JsonLong -> value
    is JsonULong -> if (value <= Long.MAX_VALUE.toULong()) value.toLong() else null
    else -> null
}

/** An exact integer in u32's range. */
internal fun JsonValue?.asUInt(): Int? {
    val value = asLong() ?: return null
    return if (value in 0..0xFFFF_FFFFL) value.toInt() else null
}

/** An exact integer in u64's range. */
internal fun JsonValue?.asULongValue(): ULong? = when (this) {
    is JsonULong -> value
    is JsonLong -> if (value >= 0) value.toULong() else null
    else -> null
}

internal fun JsonValue?.asArray(): List<JsonValue>? = (this as? JsonArray)?.items

internal fun JsonValue?.asObject(): JsonObject? = this as? JsonObject

internal fun JsonObject.string(name: String): String? = entries[name].asString()

internal fun JsonObject.boolean(name: String): Boolean? = entries[name].asBoolean()

internal fun JsonObject.long(name: String): Long? = entries[name].asLong()

internal fun JsonObject.uint(name: String): Int? = entries[name].asUInt()

internal fun JsonObject.objectValue(name: String): JsonObject? = entries[name].asObject()

internal fun JsonObject.arrayValue(name: String): List<JsonValue>? = entries[name].asArray()

internal fun JsonObject.has(name: String): Boolean = entries.containsKey(name)

/** A strict u64 decimal string: digits only, no sign, no leading zeros. */
internal fun parseDecimalField(text: String, field: String, requestId: Long?): ULong = try {
    JsonParser.parseDecimalU64(text, field)
} catch (e: JsonParseException) {
    refuse(requestId, e.message ?: "'" + field + "' must be a decimal u64 string")
} catch (e: IllegalArgumentException) {
    refuse(requestId, e.message ?: "'" + field + "' must be a decimal u64 string")
}

internal fun decimalField(
    obj: JsonObject,
    name: String,
    requestId: Long?,
    required: Boolean = true,
): ULong? {
    val entry = obj.entries[name]
    if (entry == null) {
        if (required) refuse(requestId, "missing field '" + name + "'")
        return null
    }
    val text = entry.asString()
        ?: refuse(requestId, "'" + name + "' must be a decimal u64 string")
    return parseDecimalField(text, name, requestId)
}

/**
 * Validates a test's cover requirements, returning the declaration error text when invalid.
 * Called both when tests are served (where maxSteps is checked) and by the describe encoder.
 */
internal fun validateCover(id: String, cover: List<CoverRequirement>?): String? {
    if (cover.isNullOrEmpty()) return null
    val seen = HashSet<String>()
    for (requirement in cover) {
        val label = requirement.label
        if (label.isEmpty() || label.toByteArray(Charsets.UTF_8).size > 1024) {
            return "describe result: test \"" + id + "\" cover label must be a non-empty string up to 1024 bytes"
        }
        if (!seen.add(label)) {
            return "describe result: test \"" + id + "\" cover label \"" + label + "\" is given twice"
        }
        val percent = requirement.minPercent
        if (!percent.isFinite() || percent < 0.0 || percent > 100.0) {
            return "describe result: test \"" + id + "\" cover label \"" + label +
                "\" minPercent must be finite and between 0 and 100"
        }
    }
    return null
}

internal fun checkId(id: Long, requestId: Long? = id) {
    if (id < 0 || id > MAX_ID) {
        refuse(requestId, "id " + id + " is past 2^53 - 1, which a JavaScript host can't read")
    }
}

/** Counts the maximum nesting depth of JSON objects and arrays, ignoring string literals. */
internal fun jsonDepth(text: String): Int {
    var inString = false
    var escaped = false
    var depth = 0
    var maxDepth = 0
    for (ch in text) {
        if (inString) {
            when {
                escaped -> escaped = false
                ch == '\\' -> escaped = true
                ch == '"' -> inString = false
            }
        } else {
            when (ch) {
                '"' -> inString = true
                '{', '[' -> {
                    depth += 1
                    if (depth > maxDepth) maxDepth = depth
                }
                '}', ']' -> if (depth > 0) depth -= 1
            }
        }
    }
    return maxDepth
}

private fun isAsciiSpace(ch: Char): Boolean =
    ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '\u000B' || ch == '\u000C'

internal fun trimAscii(text: String): String {
    var start = 0
    var end = text.length
    while (start < end && isAsciiSpace(text[start])) start += 1
    while (end > start && isAsciiSpace(text[end - 1])) end -= 1
    return text.substring(start, end)
}

/**
 * The frame checks every host applies before parsing: size, depth, and that the line is JSON at
 * all (not an app's stray output). Returns the trimmed line.
 */
internal fun checkFrame(
    line: String,
    maxFrameBytes: Int = MAX_FRAME_BYTES,
    maxDepth: Int = MAX_JSON_DEPTH,
): String {
    val bytes = line.toByteArray(Charsets.UTF_8).size
    if (bytes > maxFrameBytes) {
        refuse(null, "frame too large: " + bytes + " bytes exceeds limit " + maxFrameBytes)
    }
    if (jsonDepth(line) > maxDepth) {
        refuse(null, "frame too deep: nesting exceeds limit " + maxDepth)
    }
    val trimmed = trimAscii(line)
    if (!trimmed.startsWith("{")) {
        val snippet = trimmed.take(80)
        refuse(null, "stray output on the protocol channel: \"" + snippet + "\"")
    }
    return trimmed
}

/** Validates a raw app value: no negative zero, no `__proto__`, nothing JSON cannot carry. */
internal fun validateRaw(value: JsonValue?, requestId: Long? = null) {
    if (value == null) return
    try {
        JsonParser.validateRawJson(value, MAX_JSON_DEPTH)
    } catch (e: JsonParseException) {
        refuse(requestId, e.message ?: "invalid JSON value")
    } catch (e: IllegalArgumentException) {
        refuse(requestId, e.message ?: "invalid JSON value")
    }
}
package dev.tear.host.wire

import dev.tear.host.json.JsonNull
import dev.tear.host.json.JsonObject
import dev.tear.host.json.JsonParseException
import dev.tear.host.json.JsonParser
import dev.tear.host.json.JsonValue
import dev.tear.host.schedule.ReplayDecision
import dev.tear.host.schedule.Schedule
import dev.tear.host.schedule.ScheduleKind
import dev.tear.host.schedule.StepSchedules

/**
 * Decodes one request line, strictly (what a host reads). Every op takes exactly the fields the
 * TypeScript, Rust and Swift codecs take; an unknown field, a missing one, or a number where a
 * decimal string belongs is an error.
 */
object RequestCodec {
    fun decode(line: String, maxDepth: Int = MAX_JSON_DEPTH): DecodedRequest =
        decodeWithLimit(line, MAX_FRAME_BYTES, maxDepth)

    /** Decodes a frame already reassembled from validated chunks (skips the 1 MiB single-line cap). */
    fun decodeReassembled(line: String, maxDepth: Int = MAX_JSON_DEPTH): DecodedRequest =
        decodeWithLimit(line, Int.MAX_VALUE, maxDepth)

    private fun decodeWithLimit(
        line: String,
        maxFrameBytes: Int,
        maxDepth: Int,
    ): DecodedRequest {
        val trimmed = checkFrame(line, maxFrameBytes, maxDepth)
        val value = try {
            JsonParser.parse(trimmed, maxDepth)
        } catch (e: JsonParseException) {
            refuse(null, "invalid request: " + (e.message ?: "malformed JSON"))
        } catch (e: IllegalArgumentException) {
            refuse(null, "invalid request: " + (e.message ?: "malformed JSON"))
        }
        val obj = value.asObject() ?: refuse(null, "invalid request: expected a JSON object")

        val id = obj.entries["id"].asLong()
            ?: refuse(null, "request: 'id' must be an integer")
        checkId(id)

        val version = obj.uint("v")
            ?: refuse(id, "unsupported protocol version: " + render(obj.entries["v"]) + " (expected " + PROTOCOL_VERSION + ")")
        if (version != PROTOCOL_VERSION) {
            refuse(id, "unsupported protocol version: " + version + " (expected " + PROTOCOL_VERSION + ")")
        }

        val op = obj.string("op") ?: refuse(id, "request: 'op' must be a string")

        val request = when (op) {
            "describe" -> {
                only(obj, id, op)
                WireRequest.Describe
            }

            "open" -> {
                only(
                    obj, id, op,
                    "seed", "nowNs", "nodes", "urls", "dataDir", "sharedDir", "recordDir",
                    "test", "bug", "restart",
                )
                val seed = requiredDecimal(obj, "seed", id)
                val nowNs = requiredDecimal(obj, "nowNs", id)
                val nodes = requiredStringList(obj, "nodes", id)
                if (nodes.size != nodes.toSet().size) {
                    refuse(id, "open request: 'nodes' has duplicates")
                }
                val urls = requiredStringMap(obj, "urls", id)
                val dataDir = requiredString(obj, "dataDir", id)
                val sharedDir = optionalString(obj, "sharedDir", id)
                val recordDir = optionalString(obj, "recordDir", id)
                val test = optionalString(obj, "test", id)
                if (test != null && test.isEmpty()) {
                    refuse(id, "open request: 'test' must not be empty")
                }
                val bug = when {
                    !obj.has("bug") -> refuse(id, "open request: missing field 'bug'")
                    obj.entries["bug"] == JsonNull -> null
                    else -> {
                        val text = obj.string("bug")
                            ?: refuse(id, "open request: 'bug' must be a string or null")
                        if (text.isEmpty()) refuse(id, "open request: 'bug' must not be empty")
                        text
                    }
                }
                val restart = obj.boolean("restart")
                    ?: refuse(id, "open request: missing or non-boolean 'restart'")
                WireRequest.Open(
                    seed = seed,
                    nowNs = nowNs,
                    nodes = nodes,
                    urls = urls,
                    dataDir = dataDir,
                    sharedDir = sharedDir,
                    recordDir = recordDir,
                    test = test,
                    bug = bug,
                    restart = restart,
                )
            }

            "act" -> {
                only(obj, id, op, "node", "nowNs", "action", "schedules")
                val node = requiredNode(obj, op, id)
                val nowNs = requiredDecimal(obj, "nowNs", id)
                val action = obj.entries["action"]
                    ?: refuse(id, "act request: missing field 'action'")
                validateRaw(action, id)
                WireRequest.Act(
                    node = node,
                    nowNs = nowNs,
                    action = action,
                    schedules = requiredSchedules(obj, op, id),
                )
            }

            "turn" -> {
                only(obj, id, op, "node", "nowNs", "deliver", "timers", "schedules")
                val node = requiredNode(obj, op, id)
                val nowNs = requiredDecimal(obj, "nowNs", id)
                val schedules = requiredSchedules(obj, op, id)
                val hasDeliver = obj.has("deliver")
                val timersEntry = obj.entries["timers"]
                val timersPresent = timersEntry != null && timersEntry != JsonNull
                val timers = if (timersPresent) {
                    timersEntry.asBoolean()
                        ?: refuse(id, "turn request: 'timers' must be a boolean")
                } else {
                    false
                }
                if (hasDeliver && !timersPresent) {
                    val deliver = obj.entries["deliver"]
                    if (deliver == JsonNull) refuse(id, "turn request: 'deliver' must not be null")
                    validateRaw(deliver, id)
                    WireRequest.Turn(
                        node = node,
                        nowNs = nowNs,
                        deliver = deliver,
                        timers = false,
                        schedules = schedules,
                    )
                } else if (!hasDeliver && timersPresent) {
                    if (!timers) refuse(id, "turn request: 'timers' must be true")
                    WireRequest.Turn(
                        node = node,
                        nowNs = nowNs,
                        deliver = null,
                        timers = true,
                        schedules = schedules,
                    )
                } else {
                    refuse(id, "turn request: a turn has exactly one of 'deliver' or 'timers'")
                }
            }

            "settle", "evict" -> {
                only(obj, id, op, "node", "nowNs")
                val node = requiredNode(obj, op, id)
                val nowNs = requiredDecimal(obj, "nowNs", id)
                if (op == "settle") WireRequest.Settle(node, nowNs) else WireRequest.Evict(node, nowNs)
            }

            "choices" -> {
                only(obj, id, op, "nowNs", "calls")
                val nowNs = requiredDecimal(obj, "nowNs", id)
                val calls = requiredCalls(obj, op, id)
                WireRequest.Choices(nowNs, calls)
            }

            "check" -> {
                only(obj, id, op, "nowNs", "calls")
                val nowNs = requiredDecimal(obj, "nowNs", id)
                val calls = requiredCalls(obj, op, id)
                WireRequest.Check(nowNs, calls)
            }

            "reply" -> {
                only(obj, id, op, "node", "nowNs", "calls")
                val node = requiredNode(obj, op, id)
                val nowNs = requiredDecimal(obj, "nowNs", id)
                val calls = requiredCalls(obj, op, id)
                WireRequest.Reply(node, nowNs, calls)
            }

            "close" -> {
                only(obj, id, op)
                WireRequest.Close
            }

            else -> refuse(id, "unknown op: " + op)
        }
        return DecodedRequest(id, request)
    }

    private fun only(obj: JsonObject, id: Long, op: String, vararg allowed: String) {
        val names = HashSet<String>(allowed.size + 3)
        names.add("v")
        names.add("id")
        names.add("op")
        names.addAll(allowed)
        for (key in obj.entries.keys) {
            if (key !in names) refuse(id, op + " request: unknown field '" + key + "'")
        }
    }

    private fun render(value: JsonValue?): String = when (value) {
        null -> "none"
        else -> value.toString()
    }

    private fun requiredDecimal(obj: JsonObject, name: String, id: Long): ULong {
        if (!obj.has(name)) refuse(id, "missing field '" + name + "'")
        return decimalField(obj, name, id)!!
    }

    private fun requiredString(obj: JsonObject, name: String, id: Long): String {
        if (!obj.has(name)) refuse(id, "missing field '" + name + "'")
        return obj.string(name) ?: refuse(id, "'" + name + "' must be a string")
    }

    /** A string when present; `null` is refused, as `some_str` refuses it. */
    private fun optionalStringRaw(obj: JsonObject, name: String, id: Long): String? {
        val entry = obj.entries[name] ?: return null
        return entry.asString() ?: refuse(id, "'" + name + "' must be a string")
    }

    private fun optionalString(obj: JsonObject, name: String, id: Long): String? =
        optionalStringRaw(obj, name, id)

    private fun requiredStringList(obj: JsonObject, name: String, id: Long): List<String> {
        if (!obj.has(name)) refuse(id, "missing field '" + name + "'")
        val items = obj.arrayValue(name) ?: refuse(id, "'" + name + "' must be an array of strings")
        return items.map { item ->
            item.asString() ?: refuse(id, "'" + name + "' must be an array of strings")
        }
    }

    private fun requiredStringMap(obj: JsonObject, name: String, id: Long): Map<String, String> {
        if (!obj.has(name)) refuse(id, "missing field '" + name + "'")
        val entries = obj.objectValue(name) ?: refuse(id, "'" + name + "' must be an object of strings")
        val out = LinkedHashMap<String, String>()
        for ((key, value) in entries.entries) {
            out[key] = value.asString() ?: refuse(id, "'" + name + "' must be an object of strings")
        }
        return out
    }

    private fun requiredNode(obj: JsonObject, op: String, id: Long): String {
        if (!obj.has("node")) refuse(id, op + " request: missing field 'node'")
        val node = obj.string("node") ?: refuse(id, op + " request: 'node' must be a string")
        if (node.isEmpty()) refuse(id, op + " request: 'node' must not be empty")
        return node
    }

    private fun requiredCalls(obj: JsonObject, op: String, id: Long): List<OpenCall> {
        if (!obj.has("calls")) refuse(id, op + " request: missing field 'calls'")
        val items = obj.arrayValue("calls")
            ?: refuse(id, op + " request: 'calls' must be an array")
        val calls = ArrayList<OpenCall>(items.size)
        val seen = HashSet<String>()
        items.forEachIndexed { index, item ->
            val call = decodeOpenCall(item, "calls[" + index + "]", id)
            if (!seen.add(call.id)) {
                refuse(id, "calls[" + index + "]: open call id \"" + call.id + "\" is given twice")
            }
            calls.add(call)
        }
        return calls
    }

    private fun decodeOpenCall(value: JsonValue, at: String, id: Long): OpenCall {
        val obj = value.asObject() ?: refuse(id, at + " must be an object")
        for (key in obj.entries.keys) {
            if (key !in CALL_FIELDS) refuse(id, at + ": unknown field '" + key + "'")
        }
        fun text(field: String): String {
            if (!obj.has(field)) refuse(id, at + ": missing field '" + field + "'")
            val text = obj.string(field) ?: refuse(id, at + ": '" + field + "' must be a string")
            if (text.isEmpty()) refuse(id, at + ": an open call's '" + field + "' must not be empty")
            return text
        }
        val callId = text("id")
        val service = text("service")
        val method = text("method")
        val path = text("path")
        val headersValue = obj.entries["headers"]
            ?: refuse(id, at + ": missing field 'headers'")
        val headersObj = headersValue.asObject() ?: refuse(id, at + ": 'headers' must be an object")
        val headers = LinkedHashMap<String, HeaderValue>()
        for ((name, headerValue) in headersObj.entries) {
            if (name.isEmpty()) refuse(id, at + ": an open call's header name must not be empty")
            when (headerValue) {
                is dev.tear.host.json.JsonString -> headers[name] = HeaderValue.One(headerValue.value)
                is dev.tear.host.json.JsonArray -> {
                    if (headerValue.items.size < 2) {
                        refuse(id, at + ": header values are a string or an array of two or more strings")
                    }
                    val values = headerValue.items.map { item ->
                        item.asString()
                            ?: refuse(id, at + ": header values are a string or an array of two or more strings")
                    }
                    headers[name] = HeaderValue.Many(values)
                }
                else -> refuse(id, at + ": header values are a string or an array of two or more strings")
            }
        }
        val body = obj.entries["body"] ?: refuse(id, at + ": missing field 'body'")
        validateRaw(body, id)
        val started = obj.boolean("started")
            ?: refuse(id, at + ": 'started' must be a boolean")
        return OpenCall(
            id = callId,
            service = service,
            method = method,
            path = path,
            headers = headers,
            body = body,
            started = started,
        )
    }

    private fun requiredSchedules(obj: JsonObject, op: String, id: Long): StepSchedules {
        val entry = obj.entries["schedules"]
            ?: refuse(id, op + " request: missing field 'schedules'")
        val schedules = entry.asObject()
            ?: refuse(id, op + " request: 'schedules' must be an object")
        for (key in schedules.entries.keys) {
            if (key !in SCHEDULE_STREAMS) refuse(id, op + " request: unknown schedule stream '" + key + "'")
        }
        return StepSchedules(
            platform = decodeSchedule(schedules, "platform", id),
            runtime = decodeSchedule(schedules, "runtime", id),
            db = decodeSchedule(schedules, "db", id),
        )
    }

    private fun decodeSchedule(parent: JsonObject, stream: String, id: Long): Schedule? {
        val entry = parent.entries[stream] ?: return null
        if (entry == JsonNull) return null
        val field = "schedules." + stream
        val obj = entry.asObject() ?: refuse(id, "'" + field + "' must be an object")
        val hasStrategy = obj.has("strategy")
        val hasReplay = obj.has("replay")
        if (hasStrategy && hasReplay) {
            refuse(id, "'" + field + "' has 'strategy' and 'replay'; give one")
        }
        val calls = optionalPositive(obj, "calls", field, id)
        if (hasStrategy) {
            for (key in obj.entries.keys) {
                if (key !in STRATEGY_FIELDS) refuse(id, "'" + field + "' has unknown field '" + key + "'")
            }
            val strategyName = obj.string("strategy")
                ?: refuse(id, "'" + field + ".strategy' must be \"random\" or \"pct\"")
            val kind = ScheduleKind.fromWire(strategyName)
                ?: refuse(id, "'" + field + ".strategy' must be \"random\" or \"pct\"")
            if (!obj.has("seed")) refuse(id, "missing field '" + field + ".seed'")
            val seed = decimalField(obj, "seed", id)
                ?: refuse(id, "missing field '" + field + ".seed'")
            return Schedule.Strategy(
                strategy = kind,
                seed = seed,
                depth = optionalPositive(obj, "depth", field, id),
                points = optionalPositive(obj, "points", field, id),
                calls = calls,
            )
        }
        if (hasReplay) {
            for (key in obj.entries.keys) {
                if (key !in REPLAY_FIELDS) refuse(id, "'" + field + "' has unknown field '" + key + "'")
            }
            val replayItems = obj.arrayValue("replay")
                ?: refuse(id, "'" + field + ".replay' must be an array")
            val decisions = replayItems.mapIndexed { index, item ->
                decodeReplayDecision(item, field + ".replay[" + index + "]", id)
            }
            return Schedule.Replay(replay = decisions, calls = calls)
        }
        refuse(id, "'" + field + "' needs 'strategy' or 'replay'")
    }

    private fun decodeReplayDecision(value: JsonValue, at: String, id: Long): ReplayDecision {
        val obj = value.asObject() ?: refuse(id, "'" + at + "' must be an object")
        for (key in obj.entries.keys) {
            if (key !in REPLAY_DECISION_FIELDS) refuse(id, "'" + at + "' has unknown field '" + key + "'")
        }
        val atValue = obj.uint("at") ?: refuse(id, "'" + at + ".at' must be a non-negative integer")
        val pick = obj.uint("pick") ?: refuse(id, "'" + at + ".pick' must be a non-negative integer")
        val among = if (obj.has("among")) {
            val items = obj.arrayValue("among") ?: refuse(id, "'" + at + ".among' must be an array of strings")
            items.map { item ->
                item.asString() ?: refuse(id, "'" + at + ".among' must be an array of strings")
            }
        } else {
            null
        }
        val nth = if (obj.has("nth")) {
            val value = obj.entries["nth"].asLong()
            if (value == null || value < 1 || value > 0xFFFF_FFFFL) {
                refuse(id, "'" + at + ".nth' must be at least 1")
            }
            value.toInt()
        } else {
            null
        }
        return ReplayDecision(at = atValue, pick = pick, among = among, nth = nth)
    }

    private fun optionalPositive(obj: JsonObject, name: String, field: String, id: Long): Int? {
        val entry = obj.entries[name] ?: return null
        if (entry == JsonNull) return null
        val value = entry.asLong()
            ?: refuse(id, "'" + field + "." + name + "' must be an integer")
        if (value < 1 || value > 0xFFFF_FFFFL) {
            refuse(id, "'" + field + "." + name + "' must be at least 1")
        }
        return value.toInt()
    }

    private val CALL_FIELDS = setOf("id", "service", "method", "path", "headers", "body", "started")
    private val SCHEDULE_STREAMS = setOf("platform", "runtime", "db")
    private val STRATEGY_FIELDS = setOf("strategy", "seed", "depth", "points", "calls")
    private val REPLAY_FIELDS = setOf("replay", "calls")
    private val REPLAY_DECISION_FIELDS = setOf("at", "pick", "among", "nth")
}
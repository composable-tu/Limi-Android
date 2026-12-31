package dev.tear.host.wire

import dev.tear.host.json.JsonArray
import dev.tear.host.json.JsonBool
import dev.tear.host.json.JsonDouble
import dev.tear.host.json.JsonLong
import dev.tear.host.json.JsonNull
import dev.tear.host.json.JsonObject
import dev.tear.host.json.JsonString
import dev.tear.host.json.JsonULong
import dev.tear.host.json.JsonValue
import dev.tear.host.json.JsonWriter
import dev.tear.host.schedule.ScheduleDecision
import dev.tear.host.schedule.ScheduleLog

/**
 * Encodes a host reply, fields in the exact order every host writes them. Also carries the
 * encoders for `describe` and `choices` results, which validate the constraints Rust's encoder
 * enforces before a frame leaves the host.
 */
object ReplyCodec {
    fun encode(id: Long, payload: ReplyPayload): String {
        checkId(id)
        validateCommands(payload.commands, id)
        validateLabels(payload.labels, id)
        payload.state?.let { validateRaw(it, id) }

        val map = LinkedHashMap<String, JsonValue>()
        map["v"] = JsonLong(PROTOCOL_VERSION.toLong())
        map["id"] = JsonLong(id)
        when (val outcome = payload.outcome) {
            is ReplyOutcome.Plain -> {
                map["ok"] = JsonBool(true)
            }
            is ReplyOutcome.Result -> {
                map["ok"] = JsonBool(true)
                map["result"] = outcome.value
            }
            is ReplyOutcome.Failed -> {
                map["ok"] = JsonBool(false)
                map["error"] = encodeError(outcome.error, id)
            }
        }
        map["idle"] = JsonBool(true)
        map["out"] = JsonArray(emptyList())
        map["nextTimerNs"] = payload.nextTimerNs?.let { JsonString(it.toString()) } ?: JsonNull
        map["timers"] = encodeTimers(payload.timers)
        map["events"] = JsonArray(payload.events.map { encodeEvent(it) })
        map["done"] = JsonArray(emptyList())
        map["decisions"] = encodeDecisions(payload.decisions.platform, payload.decisions.runtime, payload.decisions.db)
        map["nodes"] = JsonArray(emptyList())
        if (payload.commands.isNotEmpty()) {
            map["commands"] = JsonArray(payload.commands.map { encodeCommand(it, id) })
        }
        payload.nowNs?.let { map["nowNs"] = JsonString(it.toString()) }
        payload.state?.let { map["state"] = it }
        if (payload.labels.isNotEmpty()) {
            map["labels"] = encodeLabels(payload.labels)
        }
        return JsonWriter.write(JsonObject(map)) + "\n"
    }

    /** One test as `describe` lists it; validates every constraint Rust's encoder checks. */
    fun encodeTestInfo(info: TestInfo): JsonObject {
        if (info.id.isEmpty()) refuse(null, "describe result: a test's 'id' must not be empty")
        val map = LinkedHashMap<String, JsonValue>()
        map["id"] = JsonString(info.id)
        info.description?.let { map["description"] = JsonString(it) }
        info.maxSteps?.let {
            if (it < 1) refuse(null, "describe result: test \"" + info.id + "\" has 'maxSteps' 0")
            map["maxSteps"] = JsonLong(it.toLong())
        }
        info.bug?.let {
            if (it.isEmpty()) refuse(null, "describe result: test \"" + info.id + "\" has an empty 'bug'")
            map["bug"] = JsonString(it)
        }
        info.services?.let { services ->
            if (services.any { it.isEmpty() }) {
                refuse(null, "describe result: test \"" + info.id + "\" names an empty service")
            }
            map["services"] = JsonArray(services.map { JsonString(it) })
        }
        if (info.hosts.isEmpty()) refuse(null, "describe result: test \"" + info.id + "\" names no hosts")
        val seen = HashSet<String>()
        for (host in info.hosts) {
            if (host.isEmpty()) refuse(null, "describe result: test \"" + info.id + "\" names an empty host")
            if (!seen.add(host)) {
                refuse(null, "describe result: test \"" + info.id + "\" names host \"" + host + "\" twice")
            }
        }
        map["hosts"] = JsonArray(info.hosts.map { JsonString(it) })
        info.concurrency?.let {
            if (it < 2 || it > 0xFFFF_FFFFL) {
                refuse(null, "describe result: test \"" + info.id + "\" has 'concurrency' below 2")
            }
            map["concurrency"] = JsonLong(it.toLong())
        }
        info.allowPending?.let { map["allowPending"] = JsonBool(it) }
        info.processes?.let {
            if (it < 1) refuse(null, "describe result: test \"" + info.id + "\" has 'processes' 0")
            map["processes"] = JsonLong(it.toLong())
        }
        info.cover?.let { cover ->
            if (cover.isNotEmpty()) {
                validateCover(info.id, cover)?.let { refuse(null, it) }
                map["cover"] = JsonArray(
                    cover.map { requirement ->
                        val percent = if (requirement.minPercent == 0.0) 0.0 else requirement.minPercent
                        JsonObject(
                            linkedMapOf(
                                "label" to JsonString(requirement.label),
                                "minPercent" to JsonDouble(percent),
                            ),
                        )
                    },
                )
            }
        }
        return JsonObject(map)
    }

    /** A `describe` reply's result: `{"tests":[…]}`; test ids must be unique. */
    fun encodeDescribeResult(tests: List<TestInfo>): JsonObject {
        val seen = HashSet<String>()
        val encoded = tests.map { info ->
            if (!seen.add(info.id)) {
                refuse(null, "describe result: test id \"" + info.id + "\" is given twice")
            }
            encodeTestInfo(info)
        }
        return JsonObject(linkedMapOf("tests" to JsonArray(encoded)))
    }

    /** One choice; validates the weight and generator constraints the wire requires. */
    fun encodeChoiceWire(choice: ChoiceWire): JsonObject {
        val map = LinkedHashMap<String, JsonValue>()
        choice.weight?.let { weight ->
            if (weight < 1) refuse(null, "a choice's 'weight' must be at least 1")
            map["weight"] = JsonLong(weight.toLong())
        }
        when (choice) {
            is ChoiceWire.Exact -> {
                validateRaw(choice.action)
                map["action"] = choice.action
            }
            is ChoiceWire.Generated -> {
                if (choice.name.isEmpty()) {
                    refuse(null, "a generated choice's 'name' must not be empty")
                }
                validateRaw(choice.gen)
                map["name"] = JsonString(choice.name)
                map["gen"] = choice.gen
            }
        }
        return JsonObject(map)
    }

    /** A `choices` reply's result: `{"choices":[…]}`. */
    fun encodeChoicesResult(choices: List<ChoiceWire>): JsonObject =
        JsonObject(linkedMapOf("choices" to JsonArray(choices.map { encodeChoiceWire(it) })))

    // ---------------------------------------------------------------------------------------

    private fun encodeLabels(labels: List<LabelWire>): JsonArray =
        JsonArray(
            labels.map { label ->
                val map = LinkedHashMap<String, JsonValue>()
                map["tag"] = JsonString(label.tag)
                val category = normalizedCategory(label.category)
                if (category != null) map["category"] = JsonString(category)
                JsonObject(map)
            },
        )

    private fun validateLabels(labels: List<LabelWire>, id: Long?) {
        if (labels.size > 64) refuse(id, "reply: more than 64 labels in one reply")
        val seen = HashSet<Pair<String?, String>>()
        for ((index, label) in labels.withIndex()) {
            if (label.tag.isEmpty() || utf8Bytes(label.tag) > 1024) {
                refuse(id, "reply: labels[" + index + "]: tag must be a non-empty string up to 1024 bytes")
            }
            val category = normalizedCategory(label.category)
            if (category != null && (category.isEmpty() || utf8Bytes(category) > 256)) {
                refuse(id, "reply: labels[" + index + "]: category must be a non-empty string up to 256 bytes")
            }
            if (!seen.add(category to label.tag)) {
                refuse(id, "reply: labels[" + index + "]: label is given twice")
            }
        }
    }

    private fun normalizedCategory(category: String?): String? =
        if (category == null || category == "events") null else category

    private fun utf8Bytes(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    private fun encodeError(error: ReplyError, id: Long): JsonObject {
        when (error.kind) {
            HostErrorKind.ASSERT -> {
                if (error.failure == null) {
                    refuse(id, "reply: an 'assert' error needs its 'failure'")
                }
            }
            else -> {
                if (error.failure != null) {
                    refuse(id, "reply: 'failure' comes only with an 'assert' error")
                }
            }
        }
        val map = LinkedHashMap<String, JsonValue>()
        map["kind"] = JsonString(error.kind.wire)
        map["message"] = JsonString(error.message)
        error.stack?.let { map["stack"] = JsonString(it) }
        error.phase?.let { map["phase"] = JsonString(it) }
        error.failure?.let { map["failure"] = encodeFailure(it, id) }
        return JsonObject(map)
    }

    private fun encodeFailure(failure: FailureWire, id: Long): JsonObject {
        failure.name?.let {
            if (it.isEmpty()) refuse(id, "reply error: a failure's 'name' must not be empty")
        }
        failure.issue?.let {
            if (it.isEmpty()) refuse(id, "reply error: a failure's 'issue' must not be empty")
        }
        validateRaw(failure.expected, id)
        validateRaw(failure.observed, id)
        validateRaw(failure.pattern, id)
        val map = LinkedHashMap<String, JsonValue>()
        failure.name?.let { map["name"] = JsonString(it) }
        map["message"] = JsonString(failure.message)
        failure.expected?.let { map["expected"] = it }
        failure.observed?.let { map["observed"] = it }
        failure.pattern?.let { map["pattern"] = it }
        if (failure.knownBug) map["knownBug"] = JsonBool(true)
        failure.issue?.let { map["issue"] = JsonString(it) }
        return JsonObject(map)
    }

    private fun encodeTimers(timers: Map<String, ULong?>): JsonObject {
        val map = LinkedHashMap<String, JsonValue>()
        for ((name, timer) in timers) {
            map[name] = timer?.let { JsonString(it.toString()) } ?: JsonNull
        }
        return JsonObject(map)
    }

    private fun encodeEvent(event: WireEvent): JsonObject {
        val map = LinkedHashMap<String, JsonValue>()
        map["node"] = JsonString(event.node)
        map["name"] = JsonString(event.name)
        map["tNs"] = JsonString(event.tNs.toString())
        event.data?.let { map["data"] = it }
        return JsonObject(map)
    }

    private fun encodeDecisions(platform: ScheduleLog, runtime: ScheduleLog, db: ScheduleLog): JsonObject {
        val map = LinkedHashMap<String, JsonValue>()
        map["platform"] = encodeScheduleLog(platform)
        map["runtime"] = encodeScheduleLog(runtime)
        if (!db.isEmpty()) map["db"] = encodeScheduleLog(db)
        return JsonObject(map)
    }

    private fun encodeScheduleLog(log: ScheduleLog): JsonObject {
        val map = LinkedHashMap<String, JsonValue>()
        map["decisions"] = JsonArray(log.decisions.map { encodeDecision(it) })
        if (log.labels.isNotEmpty()) {
            val labels = LinkedHashMap<String, JsonValue>()
            for (key in log.labels.keys.sorted()) {
                labels[key] = JsonString(log.labels.getValue(key))
            }
            map["labels"] = JsonObject(labels)
        }
        map["forced"] = unsigned(log.forced)
        return JsonObject(map)
    }

    private fun encodeDecision(decision: ScheduleDecision): JsonObject {
        val map = LinkedHashMap<String, JsonValue>()
        map["pick"] = JsonLong(decision.pick.toLong())
        map["runnable"] = JsonArray(decision.runnable.map { JsonString(it) })
        return JsonObject(map)
    }

    private fun unsigned(value: ULong): JsonValue =
        if (value <= Long.MAX_VALUE.toULong()) JsonLong(value.toLong()) else JsonULong(value)

    private fun encodeCommand(command: CommandWire, id: Long): JsonObject {
        return when (command) {
            is CommandWire.Send -> {
                if (command.host.isEmpty()) refuse(id, "commands: a send's 'host' must not be empty")
                if (command.id.isEmpty()) refuse(id, "commands: a send's 'id' must not be empty")
                validateRaw(command.action, id)
                val body = LinkedHashMap<String, JsonValue>()
                body["host"] = JsonString(command.host)
                body["action"] = command.action
                body["id"] = JsonString(command.id)
                JsonObject(linkedMapOf("send" to JsonObject(body)))
            }
            is CommandWire.ServiceReply -> {
                if (command.service.isEmpty()) refuse(id, "commands: a service reply's 'service' must not be empty")
                if (command.call.isEmpty()) refuse(id, "commands: a service reply's 'call' must not be empty")
                validateRaw(command.part, id)
                val body = LinkedHashMap<String, JsonValue>()
                body["service"] = JsonString(command.service)
                body["call"] = JsonString(command.call)
                body["part"] = command.part
                JsonObject(linkedMapOf("serviceReply" to JsonObject(body)))
            }
            is CommandWire.Env -> {
                validateRaw(command.action, id)
                val kind = command.action.entries["kind"].asString()
                if (kind.isNullOrEmpty()) {
                    refuse(id, "commands: an env command needs a non-empty 'kind'")
                }
                JsonObject(linkedMapOf("env" to command.action))
            }
        }
    }

    private fun validateCommands(commands: List<CommandWire>, id: Long) {
        val sends = HashSet<String>()
        commands.forEachIndexed { index, command ->
            if (command is CommandWire.Env) {
                validateRaw(command.action, id)
                val kind = command.action.entries["kind"].asString()
                if (kind.isNullOrEmpty()) {
                    refuse(id, "commands[" + index + "]: an env command needs a non-empty 'kind'")
                }
            }
            if (command is CommandWire.Send && !sends.add(command.id)) {
                refuse(id, "commands[" + index + "]: send id \"" + command.id + "\" is given twice")
            }
        }
    }
}
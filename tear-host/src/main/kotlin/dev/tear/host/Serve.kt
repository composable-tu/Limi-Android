package dev.tear.host

import dev.tear.host.json.JsonArray
import dev.tear.host.json.JsonNull
import dev.tear.host.json.JsonObject
import dev.tear.host.json.JsonString
import dev.tear.host.json.JsonValue
import dev.tear.host.json.equalTo
import dev.tear.host.json.jsonObj
import dev.tear.host.json.jsonStr
import dev.tear.host.schedule.Schedule
import dev.tear.host.schedule.ScheduleDecision
import dev.tear.host.schedule.ScheduleLog
import dev.tear.host.schedule.StepScheduler
import dev.tear.host.schedule.StreamDecisions
import dev.tear.host.wire.ChoiceWire
import dev.tear.host.wire.CommandWire
import dev.tear.host.wire.DecodedRequest
import dev.tear.host.wire.FailureWire
import dev.tear.host.wire.FrameReassembler
import dev.tear.host.wire.HostErrorKind
import dev.tear.host.wire.LabelWire
import dev.tear.host.wire.OpenCall
import dev.tear.host.wire.ReplyCodec
import dev.tear.host.wire.ReplyError
import dev.tear.host.wire.ReplyOutcome
import dev.tear.host.wire.ReplyPayload
import dev.tear.host.wire.RequestCodec
import dev.tear.host.wire.TestInfo
import dev.tear.host.wire.WireEvent
import dev.tear.host.wire.WireProtocolException
import dev.tear.host.wire.WireRequest
import dev.tear.host.wire.encodeChunkedFrame
import dev.tear.host.wire.validateCover

/** What tear's open tells a trial: the seed, the clock, the services and the directories. */
internal data class OpenParams(
    val seed: ULong,
    val nowNs: ULong,
    val bug: String?,
    val urls: Map<String, String>,
    val dataDir: String,
    val sharedDir: String?,
    val recordDir: String?,
    val clock: HostClock,
)

/** What one act did: its result (a single send's reply) and the commands tear performs. */
internal class ActOutcome(val result: JsonValue, val commands: List<CommandWire>)

/** A test with its state type erased: what the serve loop holds. */
internal class ErasedTest(val info: TestInfo, private val make: (OpenParams) -> Trial) {
    fun open(params: OpenParams): Trial = make(params)
}

/** A running trial: the hooks the serve loop drives, with the test's state type erased. */
internal interface Trial {
    val stateJson: JsonValue?

    fun choices(calls: List<OpenCall>, nowNs: ULong, step: Int, beginStep: Boolean): List<ChoiceWire>

    fun act(
        action: JsonValue,
        calls: List<OpenCall>,
        nowNs: ULong,
        step: Int,
        beginStep: Boolean,
        schedule: Schedule?,
    ): ActOutcome

    fun round(
        actions: List<JsonValue>,
        calls: List<OpenCall>,
        nowNs: ULong,
        step: Int,
        beginStep: Boolean,
        schedule: Schedule?,
    ): List<ActOutcome>

    fun turn(calls: List<OpenCall>, nowNs: ULong, step: Int, schedule: Schedule?)

    fun settle(calls: List<OpenCall>, nowNs: ULong, step: Int): JsonValue

    fun reply(calls: List<OpenCall>, nowNs: ULong, step: Int)

    fun check(calls: List<OpenCall>, nowNs: ULong, step: Int)

    /** The labels the most recent check collected, for the reply to that check or boot open. */
    fun lastCheckLabels(): List<LabelWire>

    fun takeEvents(): List<HostEvent>

    /** The scheduling decisions made since the last reply that carried them. */
    fun takeDecisions(): StreamDecisions

    fun nextTimerNs(): ULong?

    fun close()
}

/**
 * One trial of a [TearTest]: its state, its hosts' apps, its snapshots, the calls tear told it
 * about, the replies waiting for the test's reply hook, and the clock.
 *
 * Hooks run on the serve thread, one at a time. The recorder carries what an act recorded, the
 * step's events are cleared when a step begins, and each host's scheduler is begun with the
 * step's schedule so the work a read-only hook does can be caught.
 */
internal class GenericTrial<S>(
    private val test: TearTest<S>,
    params: OpenParams,
) : Trial {
    private var state: S = test.state()
    private val seed: ULong = params.seed
    private val bug: String? = params.bug
    private var now: ULong = params.nowNs
    private val clock: HostClock = params.clock
    private val ctx: HostCtx = HostCtx(
        seed = params.seed,
        nowNs = params.nowNs,
        bug = params.bug,
        urls = params.urls,
        dataDir = params.dataDir,
        sharedDir = params.sharedDir,
        recordDir = params.recordDir,
        clock = params.clock,
    )
    private val info: TestInfo = test.info()
    private val services: Set<String>
    private val entries: List<Pair<String, (HostCtx) -> TearHostApp>>
    private val apps: LinkedHashMap<String, TearHostApp> = LinkedHashMap()
    private var snapshots: Map<String, JsonValue> = emptyMap()
    private var calls: List<OpenCall> = emptyList()
    private val pendingReplies: ArrayList<Pair<Sent, JsonValue>> = ArrayList()
    private val recorder: Recorder = Recorder()
    private val labels: LabelCollector = LabelCollector()
    private var checkLabels: List<LabelWire> = emptyList()
    private var reportedDecisions: Int = 0
    private var reportedForced: ULong = 0uL
    private var observed: Boolean = false
    private var changedSinceObserve: Boolean = false

    init {
        val declared = test.hosts()
        if (declared.isEmpty()) {
            throw HostError.defect("test \"" + info.id + "\" has no hosts")
        }
        services = params.urls.keys.toSet() + (info.services ?: emptyList())
        val ordered = ArrayList<Pair<String, (HostCtx) -> TearHostApp>>(declared.size)
        for ((name, factory) in declared) {
            require(name.isNotEmpty()) { "a host's name must not be empty" }
            ordered.add(name to factory)
        }
        entries = ordered
        try {
            for ((name, factory) in entries) {
                apps[name] = factory(ctx)
            }
            settleHosts()
            observeHosts()
            checkOn(0)
        } catch (error: Throwable) {
            // The open failed after some apps were made, so the serve loop never gets a session to
            // close them with. Close what was created here, newest first, and fail the open with
            // the hook's own error.
            close()
            throw error
        }
    }

    override val stateJson: JsonValue?
        get() = try {
            test.encodeState(state)
        } catch (error: Throwable) {
            // A state that won't encode is an assertion named "state", the way the Rust helper
            // reports it, so it fails the reply instead of riding along as a missing state.
            throw TestFailure(FailureWire(name = "state", message = messageOf(error)))
        }

    override fun choices(calls: List<OpenCall>, nowNs: ULong, step: Int, beginStep: Boolean): List<ChoiceWire> {
        prepare(calls, nowNs, beginStep)
        recorder.end()
        beginSchedulers(null)
        val before = progress()
        val beforeTimer = clock.nextTimerNs()
        val world = world(step)
        val choices = test.choices(world)
        state = world.state
        recorder.error?.let { throw TestFailure(it) }
        if (progress() > before || clock.nextTimerNs() != beforeTimer) {
            throw HostError.settleDidWork("the app did work while its choices were read")
        }
        return choices.map { choiceWire(it) }
    }

    override fun act(
        action: JsonValue,
        calls: List<OpenCall>,
        nowNs: ULong,
        step: Int,
        beginStep: Boolean,
        schedule: Schedule?,
    ): ActOutcome {
        prepare(calls, nowNs, beginStep)
        recorder.begin()
        val world = world(step)
        try {
            test.act(world, action)
        } catch (error: Throwable) {
            state = world.state
            recorder.end()
            throw error
        }
        state = world.state
        recorder.end()
        recorder.error?.let { throw TestFailure(it) }
        val recorded = ArrayList(recorder.commands)
        recorder.commands.clear()
        checkCommandOrder(recorded, concurrent = false)
        beginSchedulers(schedule)
        val commands = ArrayList<CommandWire>()
        val performed = ArrayList<Pair<Sent, JsonValue>>()
        for (item in recorded) {
            when (item) {
                is Recorded.Send -> performed.add(
                    Sent(item.id, step, item.host, item.action) to perform(item.host, item.action),
                )
                is Recorded.Command -> commands.add(item.command)
            }
        }
        pendingReplies.addAll(performed)
        changedSinceObserve = true
        val result = if (performed.size == 1) performed[0].second else JsonNull
        return ActOutcome(result, commands)
    }

    override fun round(
        actions: List<JsonValue>,
        calls: List<OpenCall>,
        nowNs: ULong,
        step: Int,
        beginStep: Boolean,
        schedule: Schedule?,
    ): List<ActOutcome> {
        prepare(calls, nowNs, beginStep)
        recorder.begin()
        val world = world(step)
        val ranges = ArrayList<IntRange>(actions.size)
        try {
            for (action in actions) {
                val start = recorder.commands.size
                test.act(world, action)
                ranges.add(start until recorder.commands.size)
            }
        } catch (error: Throwable) {
            state = world.state
            recorder.end()
            throw error
        }
        state = world.state
        recorder.end()
        recorder.error?.let { throw TestFailure(it) }
        val recorded = ArrayList(recorder.commands)
        recorder.commands.clear()
        checkCommandOrder(recorded, concurrent = true)
        beginSchedulers(schedule)
        data class Queued(val host: String, val action: JsonValue, val id: String, val act: Int)

        val sends = ArrayList<Queued>()
        val commands = ArrayList<CommandWire>()
        recorded.forEachIndexed { index, item ->
            when (item) {
                is Recorded.Send -> {
                    val act = ranges.indexOfFirst { index in it }
                    sends.add(Queued(item.host, item.action, item.id, if (act < 0) 0 else act))
                }
                is Recorded.Command -> commands.add(item.command)
            }
        }
        val positions = HashMap<String, Int>(sends.size)
        sends.forEachIndexed { index, send ->
            if (!positions.containsKey(send.id)) positions[send.id] = index
        }
        val answered = ArrayList<Triple<Queued, Int, JsonValue>>(sends.size)
        val grouped = LinkedHashMap<String, MutableList<Int>>()
        sends.forEachIndexed { index, send ->
            grouped.getOrPut(send.host) { ArrayList() }.add(index)
        }
        for ((host, indexes) in grouped) {
            val app = apps[host] ?: throw HostError.defect("send names no host \"" + host + "\"")
            val groupActions = indexes.map { sends[it].action }
            val out = if (groupActions.size > 1) app.round(groupActions) else listOf(app.act(groupActions[0]))
            if (out.size != groupActions.size) {
                throw HostError.defect(
                    "the round returned " + out.size + " replies for " + groupActions.size + " actions",
                )
            }
            indexes.forEachIndexed { offset, sendIndex ->
                val send = sends[sendIndex]
                answered.add(Triple(send, send.act, out[offset]))
            }
        }
        answered.sortBy { positions[it.first.id] ?: 0 }
        val counts = IntArray(actions.size)
        val results = arrayOfNulls<JsonValue>(actions.size)
        for ((send, act, reply) in answered) {
            if (act in actions.indices) {
                results[act] = reply
                counts[act] = counts[act] + 1
            }
            pendingReplies.add(Sent(send.id, step, send.host, send.action) to reply)
        }
        val outcomes = ArrayList<ActOutcome>(actions.size)
        for (index in actions.indices) {
            outcomes.add(ActOutcome(if (counts[index] == 1) results[index] ?: JsonNull else JsonNull, emptyList()))
        }
        if (outcomes.isNotEmpty()) {
            outcomes[0] = ActOutcome(outcomes[0].result, commands)
        }
        changedSinceObserve = true
        return outcomes
    }

    override fun turn(calls: List<OpenCall>, nowNs: ULong, step: Int, schedule: Schedule?) {
        prepare(calls, nowNs, false)
        recorder.end()
        beginSchedulers(schedule, continuation = true)
        drainTimers()
        settleHosts()
        changedSinceObserve = true
    }

    override fun settle(calls: List<OpenCall>, nowNs: ULong, step: Int): JsonValue {
        prepare(calls, nowNs, false)
        recorder.end()
        settleHosts()
        observeHosts()
        return snapshot()
    }

    override fun reply(calls: List<OpenCall>, nowNs: ULong, step: Int) {
        prepare(calls, nowNs, false)
        recorder.end()
        val waiting = ArrayList(pendingReplies)
        pendingReplies.clear()
        finishReplies(waiting, step)
    }

    override fun check(calls: List<OpenCall>, nowNs: ULong, step: Int) {
        prepare(calls, nowNs, false)
        recorder.end()
        checkOn(step)
    }

    override fun lastCheckLabels(): List<LabelWire> = checkLabels

    override fun takeEvents(): List<HostEvent> = recorder.takeEvents()

    override fun takeDecisions(): StreamDecisions {
        val decisions = ArrayList<ScheduleDecision>()
        val labels = LinkedHashMap<String, String>()
        var forced = 0uL
        for ((name, _) in entries) {
            val app = apps[name] ?: continue
            val scheduler = app.scheduler() ?: continue
            val log = scheduler.log()
            decisions.addAll(log.decisions)
            labels.putAll(log.labels)
            forced += log.forced
        }
        val from = if (reportedDecisions > decisions.size) decisions.size else reportedDecisions
        val part = ScheduleLog(
            decisions = ArrayList(decisions.subList(from, decisions.size)),
            labels = labels,
            forced = if (forced > reportedForced) forced - reportedForced else 0uL,
        )
        reportedDecisions = decisions.size
        reportedForced = forced
        return StreamDecisions(runtime = part)
    }

    override fun nextTimerNs(): ULong? {
        var earliest: ULong? = null
        for ((name, _) in entries) {
            val app = apps[name] ?: continue
            val timer = app.nextTimerNs() ?: continue
            if (earliest == null || timer < earliest) earliest = timer
        }
        return earliest
    }

    override fun close() {
        for ((name, _) in entries.asReversed()) {
            val app = apps.remove(name) ?: continue
            try {
                app.close()
            } catch (_: Throwable) {
                // The trial is over either way; a close that throws has nothing left to fail.
            }
        }
    }

    // MARK: - internals

    private fun prepare(calls: List<OpenCall>, nowNs: ULong, beginStep: Boolean) {
        if (beginStep) {
            recorder.events.clear()
            recorder.reportedEvents = 0
        }
        this.calls = calls
        if (nowNs > now) now = nowNs
        advanceClock()
    }

    /**
     * Moves the trial's clock to the latest request's nowNs, running every timer that falls due on
     * the way.
     */
    private fun advanceClock() {
        if (now <= clock.nowNs) return
        clock.drainDue(now)
        clock.advanceTo(now)
    }

    /** Runs the timers already due at the trial's current time, as a turn begins. */
    private fun drainTimers() {
        clock.drainDue(now)
    }

    private fun world(step: Int, inCheck: Boolean = false): World<S> = World(
        state = state,
        step = step,
        seed = seed,
        bug = bug,
        nowNs = now,
        clock = clock,
        snapshots = snapshots,
        calls = calls,
        recorder = recorder,
        collector = labels,
        inCheck = inCheck,
        services = services,
        apps = apps,
    )

    private fun perform(host: String, action: JsonValue): JsonValue {
        val app = apps[host] ?: throw HostError.defect("send names no host \"" + host + "\"")
        return app.act(action)
    }

    private fun choiceWire(choice: Choice): ChoiceWire = when (choice) {
        is Choice.Exact -> {
            val weight = choice.weight
            if (weight != null && weight < 1) {
                throw TestFailure.assertion("choices", "a choice's weight must be at least 1")
            }
            ChoiceWire.Exact(choice.action, weight)
        }
        is Choice.Generated -> {
            val weight = choice.weight
            if (weight != null && weight < 1) {
                throw TestFailure.assertion("choices", "a choice's weight must be at least 1")
            }
            if (choice.name.isEmpty()) {
                throw TestFailure.assertion("choices", "a generated choice's name must not be empty")
            }
            val gen = choice.gen.json as? JsonObject
                ?: throw TestFailure.assertion("choices", "a generated choice's generator must be an object")
            ChoiceWire.Generated(choice.name, gen, weight)
        }
    }

    private fun finishReplies(waiting: List<Pair<Sent, JsonValue>>, step: Int) {
        for ((sent, reply) in waiting) {
            val world = world(step)
            try {
                test.reply(world, sent, reply)
            } catch (failure: TestFailure) {
                val tag = actionTag(sent.action) ?: sent.host
                val wire = failure.wire
                throw TestFailure(
                    FailureWire(
                        name = wire.name ?: tag,
                        message = "reply to " + sent.host + "/" + tag + " (sent in step " + sent.step + "): " + wire.message,
                        expected = wire.expected,
                        observed = wire.observed,
                        pattern = wire.pattern,
                        knownBug = wire.knownBug,
                        issue = wire.issue,
                    ),
                )
            } catch (error: HostError) {
                if (error.kind == HostErrorKind.DEFECT && error.message == COLLECT_ONLY_IN_CHECK) throw error
                throw HostError(
                    error.kind,
                    "reply to " + sent.host + " (sent in step " + sent.step + "): " + (error.message ?: ""),
                )
            } catch (error: Throwable) {
                throw HostError(
                    HostErrorKind.DEFECT,
                    "reply to " + sent.host + " (sent in step " + sent.step + "): " + messageOf(error),
                )
            }
            state = world.state
        }
        recorder.error?.let { throw TestFailure(it) }
    }

    private fun checkOn(step: Int) {
        beginSchedulers(null)
        labels.beginCheck()
        val before = progress()
        val beforeTimer = clock.nextTimerNs()
        val world = world(step, inCheck = true)
        test.check(world)
        recorder.error?.let { throw TestFailure(it) }
        if (progress() > before || clock.nextTimerNs() != beforeTimer) {
            throw HostError.settleDidWork("the app did work while it was checked")
        }
        checkLabels = labels.labels()
    }

    private fun settleHosts() {
        for ((name, _) in entries) {
            val app = apps[name] ?: continue
            try {
                app.settle()
            } catch (error: HostError) {
                throw HostError(
                    if (error.kind == HostErrorKind.DEFECT) HostErrorKind.NO_QUIET else error.kind,
                    error.message ?: "",
                )
            } catch (error: Throwable) {
                throw HostError(HostErrorKind.NO_QUIET, messageOf(error))
            }
        }
    }

    private fun observeHosts() {
        val before = progress()
        val beforeTimer = clock.nextTimerNs()
        val next = LinkedHashMap<String, JsonValue>()
        for ((name, _) in entries) {
            val app = apps[name] ?: continue
            val snapshot = app.observe()
            if (snapshot != JsonNull) next[name] = snapshot
        }
        if (progress() > before || clock.nextTimerNs() != beforeTimer) {
            throw HostError.settleDidWork("the app did work while it was only being observed")
        }
        // observe is read-only, so a snapshot that changed since the last quiet point while no
        // act ran in between means the app did work while it was only being observed.
        if (observed && !changedSinceObserve && !sameSnapshots(snapshots, next)) {
            throw HostError.settleDidWork("the app did work while it was only being observed")
        }
        snapshots = next
        observed = true
        changedSinceObserve = false
    }

    private fun sameSnapshots(left: Map<String, JsonValue>, right: Map<String, JsonValue>): Boolean {
        if (left.size != right.size) return false
        for ((key, value) in left) {
            val other = right[key] ?: return false
            if (!value.equalTo(other)) return false
        }
        return true
    }

    private fun snapshot(): JsonValue {
        if (entries.size == 1) return snapshots[entries[0].first] ?: JsonNull
        val values = LinkedHashMap<String, JsonValue>()
        for ((name, _) in entries) {
            snapshots[name]?.let { values[name] = it }
        }
        return JsonObject(values)
    }

    private fun beginSchedulers(schedule: Schedule?, continuation: Boolean = false) {
        reportedDecisions = 0
        reportedForced = 0uL
        for ((name, _) in entries) {
            val app = apps[name] ?: continue
            val scheduler: StepScheduler = app.scheduler() ?: continue
            scheduler.begin(schedule, continuation)
        }
    }

    /** How much work every host's scheduler has done so far: decisions plus forced picks. */
    private fun progress(): Long {
        var total = 0L
        for ((name, _) in entries) {
            val app = apps[name] ?: continue
            val scheduler = app.scheduler() ?: continue
            total += scheduler.progress()
        }
        return total
    }
}

/** An action's tag: its kind, op or type, or its one key ({"llm": ...} is llm). */
internal fun actionTag(action: JsonValue): String? {
    if (action is JsonString) return if (action.value.isEmpty()) null else action.value
    if (action !is JsonObject) return null
    for (key in listOf("kind", "op", "type")) {
        val value = action.entries[key]
        if (value is JsonString && value.value.isNotEmpty()) return value.value
    }
    if (action.entries.size == 1) {
        val key = action.entries.keys.first()
        if (key.isNotEmpty()) return key
    }
    return null
}

internal fun messageOf(error: Throwable): String = error.message ?: error.toString()

/**
 * Refuses command orders a local host can't keep: a concurrent round can't mix host sends with
 * service replies or environment changes, and a sequential step can't send after a service reply
 * or an environment change it returns to tear.
 */
private fun checkCommandOrder(recorded: List<Recorded>, concurrent: Boolean) {
    val lastSend = recorded.indexOfLast { it is Recorded.Send }
    if (lastSend < 0) return
    if (concurrent && recorded.any { it !is Recorded.Send }) {
        throw HostError.defect(
            "act: a concurrent step can't mix host sends with service replies or environment changes",
        )
    }
    val firstReply = recorded.indexOfFirst { it is Recorded.Command && it.command is CommandWire.ServiceReply }
    if (firstReply >= 0 && lastSend > firstReply) {
        throw HostError.defect(
            "act: a local-host step can't send to a host after replying to a service; send first, or split the action in two",
        )
    }
    val firstEnv = recorded.indexOfFirst { it is Recorded.Command && it.command is CommandWire.Env }
    if (firstEnv >= 0 && lastSend > firstEnv) {
        throw HostError.defect(
            "act: a local-host step can't send to a host after an environment change; send first, or split the action in two",
        )
    }
}

/** A queued act of a concurrent round, waiting for the rest of its acts to arrive. */
private class QueuedAct(val id: Long, val action: JsonValue, val nowNs: ULong)

/** What a reply carries besides its outcome, read through the trial's hooks as it is written. */
private class ReplyParts(
    val events: List<WireEvent> = emptyList(),
    val nextTimerNs: ULong? = null,
    val state: JsonValue? = null,
    val decisions: StreamDecisions = StreamDecisions(),
    val failure: Throwable? = null,
)

/** One open trial, as the serve loop keeps it: its step, clock, and pending round. */
private class Session(val test: Int, val trial: Trial, val node: String) {
    var nowNs: ULong = 0uL
    var step: Int = 0
    var stepOpen: Boolean = false
    val round: ArrayList<QueuedAct> = ArrayList()
    var roundExpected: Int = 0
    var roundSchedule: Schedule? = null

    fun beginStep(): Pair<Int, Boolean> {
        val opened = !stepOpen
        if (opened) step += 1
        stepOpen = false
        return step to opened
    }

    fun beginChoices(): Pair<Int, Boolean> {
        val opened = !stepOpen
        if (opened) step += 1
        stepOpen = true
        return step to opened
    }
}

/**
 * The host protocol's serve loop: reads one request frame at a time, drives the open trial, and
 * writes one reply for each.
 *
 * It is single-threaded: every hook runs on the thread that calls [run], so a trial's state needs
 * no locks. Chunked frames are reassembled on the way in and split on the way out.
 */
internal class ServeLoop(
    private val tests: List<ErasedTest>,
    private val readLine: () -> String?,
    private val write: (String) -> Unit,
) {
    private val reassembler = FrameReassembler()
    private var nextStreamId: Long = 1L
    private var session: Session? = null
    private var calls: List<OpenCall> = emptyList()

    fun run(): Boolean {
        while (true) {
            val raw = try {
                readLine()
            } catch (error: Throwable) {
                complain(error)
                return false
            } ?: break
            if (raw.isBlank()) continue
            val frame = try {
                reassembler.pushLine(raw)
            } catch (error: Throwable) {
                complain(error)
                return false
            } ?: continue
            val decoded = try {
                RequestCodec.decodeReassembled(frame)
            } catch (error: WireProtocolException) {
                val id = error.requestId
                if (id != null) {
                    send(bareFailure(id, HostErrorKind.PROTOCOL, messageOf(error)))
                }
                complain(error)
                return false
            } catch (error: Throwable) {
                complain(error)
                return false
            }
            try {
                handle(decoded)
            } catch (error: Throwable) {
                complain(error)
                return false
            }
        }
        session?.let { discardRound(it) }
        return try {
            reassembler.finish()
            true
        } catch (error: Throwable) {
            complain(error)
            false
        }
    }

    // MARK: - requests

    private fun handle(decoded: DecodedRequest) {
        val id = decoded.id
        val request = decoded.request
        if (request is WireRequest.Describe) {
            send(
                ReplyCodec.encode(
                    id,
                    ReplyPayload(outcome = ReplyOutcome.Result(ReplyCodec.encodeDescribeResult(tests.map { it.info }))),
                ),
            )
            return
        }
        if (request is WireRequest.Open) {
            open(id, request)
            return
        }
        val open = session
        if (open == null) {
            send(bareFailure(id, HostErrorKind.NOT_OPEN, "a trial starts with 'open' (got " + opName(request) + " id " + id + ")"))
            return
        }
        val addressed = nodeOf(request)
        if (addressed != null && addressed != open.node) {
            send(
                bareFailure(
                    id,
                    HostErrorKind.UNKNOWN_NODE,
                    "no node '" + addressed + "' on this host (it holds '" + open.node + "')",
                ),
            )
            return
        }
        if (request !is WireRequest.Act && open.round.isNotEmpty()) {
            val expected = open.roundExpected
            val got = open.round.size
            discardRound(open)
            val message = "a round of " + expected + " acts got only " + got + " before " + opName(request)
            if (request is WireRequest.Close) {
                session = null
                calls = emptyList()
                try {
                    open.trial.close()
                } catch (_: Throwable) {
                    // The trial is over either way; the protocol error is what the request gets.
                }
            }
            send(bareFailure(id, HostErrorKind.PROTOCOL, message))
            return
        }
        when (request) {
            is WireRequest.Act -> act(id, open, request)
            is WireRequest.Choices -> {
                flushRound(open)
                choices(id, open, request)
            }
            is WireRequest.Reply -> {
                flushRound(open)
                deliverReplies(id, open, request)
            }
            is WireRequest.Check -> {
                flushRound(open)
                check(id, open, request)
            }
            is WireRequest.Turn -> {
                flushRound(open)
                turn(id, open, request)
            }
            is WireRequest.Settle -> {
                flushRound(open)
                settle(id, open, request)
            }
            is WireRequest.Evict -> {
                flushRound(open)
                send(bareFailure(id, HostErrorKind.PROTOCOL, "a single-node host's node isn't evicted"))
            }
            is WireRequest.Close -> {
                flushRound(open)
                close(id, open)
            }
            is WireRequest.Open, is WireRequest.Describe -> {
                // Handled above; kept so the when stays exhaustive.
            }
        }
    }

    private fun open(id: Long, request: WireRequest.Open) {
        if (session != null) {
            send(bareFailure(id, HostErrorKind.PROTOCOL, "the trial is already open"))
            return
        }
        if (request.nodes.size != 1) {
            send(
                bareFailure(
                    id,
                    HostErrorKind.UNKNOWN_NODE,
                    "a single-node host holds one node, but open names " + request.nodes.size,
                ),
            )
            return
        }
        val names = tests.joinToString(", ") { it.info.id }
        val test = when {
            !request.test.isNullOrEmpty() ->
                tests.firstOrNull { it.info.id == request.test } ?: run {
                    send(
                        bareFailure(
                            id,
                            HostErrorKind.PROTOCOL,
                            "no test named '" + request.test + "' (this host serves: " + names + ")",
                        ),
                    )
                    return
                }
            tests.size == 1 -> tests[0]
            else -> {
                send(
                    bareFailure(
                        id,
                        HostErrorKind.PROTOCOL,
                        "the host serves " + tests.size + " tests: open must name one with 'test' (" + names + ")",
                    ),
                )
                return
            }
        }
        val node = request.nodes[0]
        val params = OpenParams(
            seed = request.seed,
            nowNs = request.nowNs,
            bug = request.bug,
            urls = request.urls,
            dataDir = request.dataDir,
            sharedDir = request.sharedDir,
            recordDir = request.recordDir,
            clock = VirtualHostClock(request.nowNs),
        )
        val trial = try {
            test.open(params)
        } catch (error: Throwable) {
            send(
                ReplyCodec.encode(
                    id,
                    ReplyPayload(
                        outcome = failureOutcome(error),
                        timers = emptyMap(),
                        nowNs = request.nowNs,
                    ),
                ),
            )
            return
        }
        val opened = Session(tests.indexOf(test), trial, node)
        opened.nowNs = request.nowNs
        session = opened
        calls = emptyList()
        reply(opened, id, ReplyOutcome.Plain, decisions = false, labels = trial.lastCheckLabels())
    }

    private fun act(id: Long, open: Session, request: WireRequest.Act) {
        val schedule = request.schedules.runtime
        val wanted = schedule?.calls ?: 1
        val concurrency = openConcurrency(open)
        if (wanted > 1 && concurrency < 2) {
            send(bareFailure(id, HostErrorKind.PROTOCOL, "host doesn't support concurrent rounds"))
            return
        }
        if (wanted > 1 && wanted > concurrency) {
            send(
                bareFailure(
                    id,
                    HostErrorKind.PROTOCOL,
                    "a round of " + wanted + " acts exceeds test \"" + info(open).id + "\"'s concurrency: " + concurrency,
                ),
            )
            return
        }
        open.nowNs = maxOf(open.nowNs, request.nowNs)
        if (wanted > 1 || open.round.isNotEmpty()) {
            if (open.round.isEmpty()) {
                open.roundExpected = maxOf(1, wanted)
                open.roundSchedule = schedule
            }
            open.round.add(QueuedAct(id, request.action, request.nowNs))
            if (open.round.size >= open.roundExpected) flushRound(open)
            return
        }
        flushRound(open)
        runAct(id, open, request.action, schedule)
    }

    private fun runAct(id: Long, open: Session, action: JsonValue, schedule: Schedule?) {
        val (step, beginStep) = open.beginStep()
        try {
            val outcome = open.trial.act(action, calls, open.nowNs, step, beginStep, schedule)
            reply(open, id, ReplyOutcome.Result(outcome.result), commands = outcome.commands)
        } catch (error: Throwable) {
            reply(open, id, failureOutcome(error))
        }
    }

    /** Drops the acts of a round that never got all the acts its scheduler announced. */
    private fun discardRound(open: Session) {
        open.round.clear()
        open.roundExpected = 0
        open.roundSchedule = null
    }

    private fun flushRound(open: Session? = session) {
        val current = open ?: return
        if (current.round.isEmpty()) return
        val acts = ArrayList(current.round)
        current.round.clear()
        current.roundExpected = 0
        val schedule = current.roundSchedule
        current.roundSchedule = null
        var latest = current.nowNs
        for (act in acts) if (act.nowNs > latest) latest = act.nowNs
        current.nowNs = latest
        val (step, beginStep) = current.beginStep()
        try {
            val outcomes = current.trial.round(acts.map { it.action }, calls, current.nowNs, step, beginStep, schedule)
            if (outcomes.size != acts.size) {
                throw HostError.defect(
                    "the round returned " + outcomes.size + " replies for " + acts.size + " actions",
                )
            }
            for ((index, queued) in acts.withIndex()) {
                reply(
                    current,
                    queued.id,
                    ReplyOutcome.Result(outcomes[index].result),
                    commands = if (index == 0) outcomes[index].commands else emptyList(),
                    events = index == 0,
                    decisions = index == 0,
                )
            }
        } catch (error: Throwable) {
            val outcome = failureOutcome(error)
            for ((index, queued) in acts.withIndex()) {
                reply(current, queued.id, outcome, events = index == 0, decisions = index == 0)
            }
        }
    }

    private fun choices(id: Long, open: Session, request: WireRequest.Choices) {
        open.nowNs = maxOf(open.nowNs, request.nowNs)
        calls = request.calls
        val (step, opened) = open.beginChoices()
        try {
            val list = open.trial.choices(request.calls, open.nowNs, step, opened)
            reply(open, id, ReplyOutcome.Result(ReplyCodec.encodeChoicesResult(list)))
        } catch (error: Throwable) {
            reply(open, id, failureOutcome(error))
        }
    }

    private fun check(id: Long, open: Session, request: WireRequest.Check) {
        open.nowNs = maxOf(open.nowNs, request.nowNs)
        calls = request.calls
        try {
            open.trial.check(request.calls, open.nowNs, open.step)
            reply(open, id, ReplyOutcome.Plain, labels = open.trial.lastCheckLabels())
        } catch (error: Throwable) {
            reply(open, id, failureOutcome(error))
        }
    }

    private fun deliverReplies(id: Long, open: Session, request: WireRequest.Reply) {
        open.nowNs = maxOf(open.nowNs, request.nowNs)
        calls = request.calls
        try {
            open.trial.reply(request.calls, open.nowNs, open.step)
            reply(open, id, ReplyOutcome.Plain)
        } catch (error: Throwable) {
            reply(open, id, failureOutcome(error))
        }
    }

    private fun turn(id: Long, open: Session, request: WireRequest.Turn) {
        if (request.deliver != null) {
            send(bareFailure(id, HostErrorKind.PROTOCOL, "a single-node host takes no messages"))
            return
        }
        open.nowNs = maxOf(open.nowNs, request.nowNs)
        try {
            open.trial.turn(calls, open.nowNs, open.step, request.schedules.runtime)
            reply(open, id, ReplyOutcome.Plain)
        } catch (error: Throwable) {
            val outcome = if (error is TestFailure) {
                failureOutcome(error)
            } else {
                val kind = if (error is HostError && error.kind != HostErrorKind.DEFECT) {
                    error.kind
                } else {
                    HostErrorKind.NO_QUIET
                }
                ReplyOutcome.Failed(ReplyError(kind, messageOf(error)))
            }
            reply(open, id, outcome)
        }
    }

    private fun settle(id: Long, open: Session, request: WireRequest.Settle) {
        open.nowNs = maxOf(open.nowNs, request.nowNs)
        try {
            val snapshot = open.trial.settle(calls, open.nowNs, open.step)
            reply(open, id, ReplyOutcome.Result(snapshot))
        } catch (error: Throwable) {
            reply(open, id, failureOutcome(error))
        }
    }

    private fun close(id: Long, open: Session) {
        session = null
        calls = emptyList()
        // The reply carries the trial's state and events as they were before close ran.
        val parts = finish(open, events = true, decisions = true)
        try {
            open.trial.close()
            reply(open, id, ReplyOutcome.Plain, parts = parts)
        } catch (error: Throwable) {
            reply(open, id, failureOutcome(error), parts = parts)
        }
    }

    // MARK: - replies

    /**
     * Answers a request. Besides its outcome a reply carries the trial's state, this step's
     * events, the host's next timer and the request's scheduling decisions, each read through a
     * hook: a hook that throws turns an ok reply into that failure (its own kind and message),
     * the way the Rust helper reports a state it can't encode. A broken test model or app fails
     * its request, never passing silently on a field that quietly went missing.
     */
    private fun reply(
        open: Session,
        id: Long,
        outcome: ReplyOutcome,
        commands: List<CommandWire> = emptyList(),
        events: Boolean = true,
        decisions: Boolean = true,
        parts: ReplyParts = finish(open, events, decisions),
        labels: List<LabelWire> = emptyList(),
    ) {
        var final = outcome
        val failure = parts.failure
        if (failure != null && (final is ReplyOutcome.Result || final is ReplyOutcome.Plain)) {
            final = failureOutcome(failure)
        }
        val payload = ReplyPayload(
            outcome = final,
            nextTimerNs = parts.nextTimerNs,
            timers = mapOf(open.node to parts.nextTimerNs),
            events = parts.events,
            decisions = parts.decisions,
            commands = commands,
            labels = if (final is ReplyOutcome.Failed) emptyList() else labels,
            nowNs = open.nowNs,
            state = parts.state,
        )
        val frame = try {
            ReplyCodec.encode(id, payload)
        } catch (error: Throwable) {
            ReplyCodec.encode(
                id,
                ReplyPayload(
                    outcome = ReplyOutcome.Failed(
                        ReplyError(HostErrorKind.PROTOCOL, "the reply couldn't be encoded: " + messageOf(error)),
                    ),
                    timers = mapOf(open.node to parts.nextTimerNs),
                    nowNs = open.nowNs,
                ),
            )
        }
        send(frame)
    }

    /**
     * Reads what a reply carries besides its outcome. The first hook that throws is kept, so its
     * reply fails with it even when the request's own hook already succeeded.
     */
    private fun finish(open: Session, events: Boolean, decisions: Boolean): ReplyParts {
        var failure: Throwable? = null
        fun note(error: Throwable) {
            if (failure == null) failure = error
        }
        var wireEvents: List<WireEvent> = emptyList()
        if (events) {
            try {
                wireEvents = open.trial.takeEvents().map { event ->
                    WireEvent(
                        node = open.node,
                        name = event.name,
                        tNs = open.nowNs,
                        data = if (event.data == JsonNull) null else event.data,
                    )
                }
            } catch (error: Throwable) {
                note(error)
            }
        }
        var nextTimerNs: ULong? = null
        try {
            nextTimerNs = open.trial.nextTimerNs()
        } catch (error: Throwable) {
            note(error)
        }
        var state: JsonValue? = null
        try {
            state = open.trial.stateJson
        } catch (error: Throwable) {
            note(error)
        }
        var taken: StreamDecisions = StreamDecisions()
        if (decisions) {
            try {
                taken = open.trial.takeDecisions()
            } catch (error: Throwable) {
                note(error)
            }
        }
        return ReplyParts(wireEvents, nextTimerNs, state, taken, failure)
    }

    private fun bareFailure(id: Long, kind: HostErrorKind, message: String): String {
        val frame = ReplyCodec.encode(
            id,
            ReplyPayload(outcome = ReplyOutcome.Failed(ReplyError(kind, message)), timers = emptyMap()),
        )
        return frame
    }

    private fun failureOutcome(error: Throwable): ReplyOutcome = when (error) {
        is TestFailure -> {
            val wire = error.wire
            ReplyOutcome.Failed(
                ReplyError(
                    kind = HostErrorKind.ASSERT,
                    message = wire.name?.let { it + ": " + wire.message } ?: wire.message,
                    failure = wire,
                ),
            )
        }
        is HostError -> ReplyOutcome.Failed(ReplyError(error.kind, messageOf(error)))
        else -> ReplyOutcome.Failed(
            ReplyError(HostErrorKind.DEFECT, messageOf(error), stack = error.stackTraceToString()),
        )
    }

    private fun send(frame: String) {
        val streamId = nextStreamId
        nextStreamId += 1
        val lines = encodeChunkedFrame(frame, streamId)
        for (line in lines) write(line)
    }

    // MARK: - helpers

    private fun info(open: Session): TestInfo = tests[open.test].info

    private fun openConcurrency(open: Session): Int = info(open).concurrency ?: 0

    private fun nodeOf(request: WireRequest): String? = when (request) {
        is WireRequest.Act -> request.node
        is WireRequest.Turn -> request.node
        is WireRequest.Settle -> request.node
        is WireRequest.Reply -> request.node
        is WireRequest.Evict -> request.node
        else -> null
    }

    private fun opName(request: WireRequest): String = when (request) {
        is WireRequest.Describe -> "describe"
        is WireRequest.Open -> "open"
        is WireRequest.Act -> "act"
        is WireRequest.Turn -> "turn"
        is WireRequest.Settle -> "settle"
        is WireRequest.Evict -> "evict"
        is WireRequest.Choices -> "choices"
        is WireRequest.Check -> "check"
        is WireRequest.Reply -> "reply"
        is WireRequest.Close -> "close"
    }

    private fun complain(error: Throwable) {
        System.err.println("tear host: " + messageOf(error))
    }
}

// MARK: - serving

private fun eraseAll(tests: List<TearTest<*>>): List<ErasedTest> {
    require(tests.isNotEmpty()) { "serveTests needs at least one test" }
    val seen = HashSet<String>(tests.size)
    val erased = ArrayList<ErasedTest>(tests.size)
    for (test in tests) {
        val info = test.info()
        require(info.id.isNotEmpty()) { "a test needs a non-empty id" }
        require(seen.add(info.id)) { "two tests share the id \"" + info.id + "\"" }
        val hosts = test.hosts()
        require(hosts.isNotEmpty()) { "test \"" + info.id + "\" has no hosts" }
        info.maxSteps?.let { require(it > 0) { "test \"" + info.id + "\": maxSteps is 1 or more" } }
        validateCover(info.id, info.cover)?.let { throw IllegalArgumentException(it) }
        erased.add(eraseTest(test, info.copy(hosts = hosts.keys.toList())))
    }
    return erased
}

private fun <S> eraseTest(test: TearTest<S>, info: TestInfo): ErasedTest =
    ErasedTest(info) { params -> GenericTrial(test, params) }

/**
 * Serves the tests on the channel tear gave this process, until tear hangs up.
 *
 * The channel is chosen in the protocol's order (see [Transports]); stdio is untouched on every
 * path but the last. The process is never exited and stdout is never redirected, so an embedded
 * host (an instrumentation test, say) keeps its own log and lifetime.
 */
public fun serveTests(tests: List<TearTest<*>>) {
    val erased = eraseAll(tests)
    val side = Transports.openEnvironment()
    try {
        ServeLoop(
            erased,
            { side.readLine() },
            { frame ->
                side.write(frame)
                side.flush()
            },
        ).run()
    } finally {
        runCatching { side.close() }
    }
}

/** Serves one test. */
public fun serveTests(test: TearTest<*>): Unit = serveTests(listOf(test))

/** Serves tests of one concrete type. */
public fun <S> serveTests(vararg tests: TearTest<S>): Unit = serveTests(tests.toList())

/**
 * Serves the tests over any line source and frame sink, in memory: the form a test drives a
 * host with, and what [serveTests] runs on a real channel.
 */
public fun serveTestsOn(
    tests: List<TearTest<*>>,
    readLine: () -> String?,
    write: (String) -> Unit,
) {
    ServeLoop(eraseAll(tests), readLine, write).run()
}

/** Serves one test over any line source and frame sink. */
public fun serveTestsOn(test: TearTest<*>, readLine: () -> String?, write: (String) -> Unit): Unit =
    serveTestsOn(listOf(test), readLine, write)

/**
 * The name a dialing host says hello as: `TEAR_HOST` from [env] when it is set, else `main` —
 * the same default tear's own hosts use, so a test that names its node `api` finds this host.
 */
public fun dialedHostName(env: (String) -> String? = { System.getenv(it) }): String =
    env("TEAR_HOST") ?: "main"

/**
 * Connects to tear at [target] (a TCP address or a Unix socket path) and serves the tests on it,
 * saying hello as [hostName] when [sendHello] is true. The hello carries the run's token: [token]
 * when given, else `TEAR_SOCKET_TOKEN` from the environment.
 *
 * This is the embedding path: an Android instrumentation test, a desktop app, or a host started
 * by hand against `tear test --listen`. It never exits the process and closes the connection when
 * tear hangs up or the loop stops.
 */
public fun connectAndServe(
    tests: List<TearTest<*>>,
    target: String,
    hostName: String = dialedHostName(),
    sendHello: Boolean = true,
    token: String? = null,
) {
    val erased = eraseAll(tests)
    val side = Transports.dial(target, hostName, sendHello, token)
    try {
        ServeLoop(
            erased,
            { side.readLine() },
            { frame ->
                side.write(frame)
                side.flush()
            },
        ).run()
    } finally {
        runCatching { side.close() }
    }
}

/** Connects to tear and serves one test there. */
public fun connectAndServe(
    test: TearTest<*>,
    target: String,
    hostName: String = dialedHostName(),
    sendHello: Boolean = true,
): Unit = connectAndServe(listOf(test), target, hostName, sendHello)

/**
 * A host a test drives from inside a runner: connect to tear, serve until tear hangs up, and stop
 * from another thread when the runner ends.
 *
 * [stop] closes the connection, which unblocks the serving thread; it never kills the process and
 * never touches stdout.
 */
public class TearHostClient(public val tests: List<TearTest<*>>) {
    @Volatile
    private var side: Duplex? = null

    @Volatile
    private var stopped: Boolean = false

    /**
     * Connects to [target] and serves until tear hangs up or [stop] is called. The hello carries
     * [token] when given, else `TEAR_SOCKET_TOKEN` from the environment.
     */
    public fun connectAndServe(
        target: String,
        hostName: String = dialedHostName(),
        sendHello: Boolean = true,
        token: String? = null,
    ) {
        val erased = eraseAll(tests)
        stopped = false
        val connection = Transports.dial(target, hostName, sendHello, token)
        side = connection
        try {
            ServeLoop(
                erased,
                {
                    if (stopped) {
                        null
                    } else {
                        try {
                            connection.readLine()
                        } catch (error: java.io.IOException) {
                            // stop() closes the connection under the reader; that's an ending, not a fault.
                            if (stopped) null else throw error
                        }
                    }
                },
                { frame ->
                    connection.write(frame)
                    connection.flush()
                },
            ).run()
        } finally {
            side = null
            runCatching { connection.close() }
        }
    }

    /** Stops serving and closes the connection. Safe from any thread, and repeated. */
    public fun stop() {
        stopped = true
        val connection = side
        if (connection != null) runCatching { connection.close() }
    }
}
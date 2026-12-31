package dev.tear.host

import dev.tear.host.json.JsonNull
import dev.tear.host.json.JsonObject
import dev.tear.host.json.JsonValue
import dev.tear.host.json.jsonArr
import dev.tear.host.json.jsonInt
import dev.tear.host.json.jsonLong
import dev.tear.host.json.jsonObj
import dev.tear.host.json.jsonStr
import dev.tear.host.wire.CommandWire
import dev.tear.host.wire.FailureWire
import dev.tear.host.wire.OpenCall
import dev.tear.host.wire.TestInfo

/** A history entry a test recorded with [World.emit]. tear stamps it with its clock. */
public data class HostEvent(public val name: String, public val data: JsonValue = JsonNull)

/**
 * One send a test made, as its [TearTest.reply] hook receives it.
 *
 * [id] is `host#n`, unique in the trial: it counts every send to that host since the trial
 * opened, so two sends are `phone#1` and `phone#2` whether in one act or across steps.
 */
public data class Sent(
    public val id: String,
    public val step: Int,
    public val host: String,
    public val action: JsonValue,
) {
    /** The action again, as this host received it. */
    public fun decode(): JsonValue = action
}

/**
 * One choice a test offers for the next step: an exact action, or a named generator tear draws
 * from.
 *
 * A weight of null means 1; a weight below 1 is refused when choices are read.
 */
public sealed class Choice {
    /** How much more often than a weight of 1 this choice is drawn, or null for 1. */
    public abstract val weight: Int?

    /** Offers exactly [action]. */
    public data class Exact(public val action: JsonValue, public override val weight: Int? = null) : Choice()

    /** Offers values drawn from [gen], listed under [name]. */
    public data class Generated(
        public val name: String,
        public val gen: GenDesc,
        public override val weight: Int? = null,
    ) : Choice()

    public companion object {
        /** Offers exactly [action]. */
        public fun exact(action: JsonValue, weight: Int? = null): Choice = Exact(action, weight)

        /** Offers values drawn from [gen], listed under [name]. */
        public fun generated(name: String, gen: GenDesc, weight: Int? = null): Choice =
            Generated(name, gen, weight)
    }
}

/** What one act recorded, shared by the world: its commands, its failure and this step's events. */
internal sealed class Recorded {
    internal data class Send(val host: String, val action: JsonValue, val id: String) : Recorded()

    internal data class Command(val command: CommandWire) : Recorded()
}

/**
 * The state a hook records through: whether an act is running, the commands it recorded, the
 * first failure it hit, the send counters, and the step's events.
 *
 * It is only correct while every hook runs on the thread that serves the trial, which is how the
 * serve loop calls them.
 */
internal class Recorder {
    private enum class Mode { IDLE, ACT }

    private var mode: Mode = Mode.IDLE
    internal val commands: ArrayList<Recorded> = ArrayList()
    internal var error: FailureWire? = null
    internal val sends: HashMap<String, Int> = HashMap()
    internal val events: ArrayList<HostEvent> = ArrayList()
    internal var reportedEvents: Int = 0

    internal fun begin() {
        mode = Mode.ACT
        commands.clear()
        error = null
    }

    internal fun end() {
        mode = Mode.IDLE
    }

    internal fun fail(failure: FailureWire) {
        if (error == null) error = failure
    }

    internal fun actOnly(what: String): Boolean {
        if (mode == Mode.ACT) return true
        fail(FailureWire(name = "act", message = what + " is only for act"))
        return false
    }

    internal fun takeEvents(): List<HostEvent> {
        val out = events.subList(reportedEvents, events.size).toList()
        reportedEvents = events.size
        return out
    }
}

/**
 * The environment changes a test's act can record: holding or releasing a link, advancing time,
 * cutting a link, restarting or evicting a host. tear performs them before it settles.
 */
public class EnvPort internal constructor(private val recorder: Recorder) {
    /** Holds a link, so traffic queues instead of arriving ("a>b" or "a"). */
    public fun hold(link: String) {
        record("hold", "link" to jsonStr(link))
    }

    /** Releases a held link. */
    public fun release(link: String) {
        record("release", "link" to jsonStr(link))
    }

    /**
     * Moves the trial's clock forward by [ms], as tear's recorded `advance` command. This is the
     * only way a test moves time, matching the Rust and Swift helpers: tear advances the trial
     * clock and the host's clock follows the next request's `nowNs`.
     */
    public fun advance(ms: Long) {
        require(ms >= 0) { "env.advance: ms is 0 or more, not " + ms }
        record("advance", "by" to jsonObj("ms" to jsonLong(ms)))
    }

    /** Cuts the link "from>to". */
    public fun cut(link: String) {
        val at = link.indexOf('>')
        val from = if (at >= 0) link.substring(0, at) else link
        val to = if (at >= 0) link.substring(at + 1) else ""
        record("cut", "between" to jsonArr(jsonStr(from), jsonStr(to)))
    }

    /** Restarts a host of a system. */
    public fun restart(host: String) {
        record("restart", "host" to jsonStr(host))
    }

    /** Evicts a node of a system. */
    public fun evict(node: String) {
        record("evict", "node" to jsonStr(node))
    }

    private fun record(kind: String, vararg fields: Pair<String, JsonValue>) {
        if (!recorder.actOnly("env")) return
        val entries = LinkedHashMap<String, JsonValue>()
        entries["kind"] = jsonStr(kind)
        for ((key, value) in fields) entries[key] = value
        recorder.commands.add(Recorded.Command(CommandWire.Env(JsonObject(entries))))
    }
}

/**
 * What a test sees of the trial: its state, step, seed, planted bug, clock, snapshots, open
 * calls, this step's events, and the handles an act records commands with.
 *
 * The world is rebuilt for every hook call. In [TearTest.choices] and [TearTest.check] it is
 * read-only: [send], [replyService] and [env] fail the step rather than doing anything. Tests
 * move time with [env]'s [EnvPort.advance]; the trial advances [clock] to each request's [nowNs].
 */
public class World<S> internal constructor(
    /** The test's own state, written back to the trial after the hook returns. */
    public var state: S,
    /** The step the request belongs to: 1 for the first. */
    public val step: Int,
    /** The trial's seed: the only source of randomness a test may use. */
    public val seed: ULong,
    /** The planted bug, when the test has one. */
    public val bug: String?,
    /** The trial's clock when the request arrived, in Unix-epoch nanoseconds. */
    public val nowNs: ULong,
    /** The trial's clock. */
    public val clock: HostClock,
    /** The last snapshots, by host, read at quiet before this request. */
    public val snapshots: Map<String, JsonValue>,
    /** The open calls tear told this host about before the request. */
    public val calls: List<OpenCall>,
    internal val recorder: Recorder,
    internal val collector: LabelCollector,
    internal val inCheck: Boolean,
    internal val services: Set<String>,
    private val apps: Map<String, TearHostApp>,
) {
    /** Every event this step has recorded so far. */
    public val events: List<HostEvent>
        get() = recorder.events.toList()

    /** The last snapshot a host returned, or null when it has none. */
    public fun snapshot(host: String): JsonValue? = snapshots[host]

    /** Records a history entry for the current step. */
    public fun emit(name: String, data: JsonValue = JsonNull) {
        require(name.isNotEmpty()) { "emit needs a non-empty name" }
        recorder.events.add(HostEvent(name, data))
    }

    /**
     * Reports that this check hit coverage label [tag] in [category]. Only available in
     * [TearTest.check]; calling it from any other hook fails the trial as a defect.
     */
    public fun collect(tag: String, category: String = "events") {
        if (!inCheck) throw HostError.defect(COLLECT_ONLY_IN_CHECK)
        collector.collect(tag, category)
    }

    /**
     * Sends [action] to [host]; its reply arrives in [TearTest.reply] after the step's acts
     * performed. Act only.
     */
    public fun send(host: String, action: JsonValue): Sent {
        if (!recorder.actOnly("send")) return Sent("", step, host, JsonNull)
        if (!apps.containsKey(host)) {
            recorder.fail(FailureWire(name = "act", message = "send: no host \"" + host + "\""))
            return Sent("", step, host, JsonNull)
        }
        val n = (recorder.sends[host] ?: 0) + 1
        recorder.sends[host] = n
        val sent = Sent(host + "#" + n, step, host, action)
        recorder.commands.add(Recorded.Send(host, action, sent.id))
        return sent
    }

    /** Answers the open stand-in call [call] of [service] with one reply part. Act only. */
    public fun replyService(service: String, call: String, part: JsonValue) {
        if (!recorder.actOnly("reply_service")) return
        if (service !in services) {
            recorder.fail(
                FailureWire(name = "act", message = "reply_service: \"" + service + "\" is not a declared service"),
            )
            return
        }
        if (call.isEmpty()) {
            recorder.fail(FailureWire(name = "act", message = "reply_service: the call id must not be empty"))
            return
        }
        recorder.commands.add(Recorded.Command(CommandWire.ServiceReply(service, call, part)))
    }

    /** The live app a host opened. */
    public fun hostApp(host: String): TearHostApp =
        apps[host] ?: throw HostError.defect("no host \"" + host + "\" in this trial")

    /**
     * The live app a host opened, as its own type, for read-only use in choices and check.
     * A miss is a [HostError], not a crash: a typo fails the trial, it doesn't kill the process.
     */
    public inline fun <reified T : Any> app(host: String): T {
        val app = hostApp(host)
        if (app !is T) throw HostError.defect("host \"" + host + "\" isn't a " + T::class.simpleName)
        return app
    }

    /** The environment changes this act may record. */
    public val env: EnvPort
        get() = EnvPort(recorder)
}

/**
 * A test a Kotlin host serves: it composes named local hosts, offers choices, records sends and
 * service replies, receives each host's reply, and checks invariants.
 *
 * [state] is the test's own reference model, made once at open and sent to tear after every
 * request when [encodeState] returns a value. Actions are JSON: the same value tear chose, so a
 * test decodes them the way its app does.
 */
public interface TearTest<S> {
    /** How tear lists and opens this test. Its hosts are filled from [hosts]. */
    public fun info(): TestInfo

    /** The local hosts this test composes, by name, in declaration order. */
    public fun hosts(): Map<String, (HostCtx) -> TearHostApp>

    /** The trial's initial state, made once at open. */
    public fun state(): S

    /** The choices for the next step; synchronous, and read-only. */
    public fun choices(w: World<S>): List<Choice>

    /** Records the sends, service replies and environment changes that carry [action] out. */
    public fun act(w: World<S>, action: JsonValue)

    /** One call per host reply; may update the state and assert. */
    public fun reply(w: World<S>, sent: Sent, reply: JsonValue) {}

    /** Read-only invariants at quiet after boot and after every step. */
    public fun check(w: World<S>) {}

    /**
     * The state as JSON, or null when the test keeps none. Called after every request; object
     * keys are written in the order the state's map holds them.
     */
    public fun encodeState(state: S): JsonValue? = null
}
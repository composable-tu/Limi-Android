package dev.tear.host

import dev.tear.host.json.JsonNull
import dev.tear.host.json.JsonValue
import dev.tear.host.schedule.StepScheduler
import dev.tear.host.wire.HostErrorKind

/**
 * One real app this process starts and drives, as a trial's local host.
 *
 * A minimal app implements [act] alone: [round], [observe], [settle], [scheduler],
 * [nextTimerNs] and [close] do nothing by default.
 *
 * Every hook runs on the thread that serves the trial, one call at a time, so an app needs no
 * locks of its own; a host that runs work on other threads awaits it in [settle] before it
 * counts as quiet.
 */
public interface TearHostApp {
    /**
     * Performs one action and returns its reply. A thrown [HostError] keeps its kind on the
     * wire; a thrown [TestFailure] becomes an assertion; anything else is a defect.
     */
    public fun act(action: JsonValue): JsonValue

    /**
     * Performs a concurrent step's actions in one go and returns one reply for each, in order.
     * The default acts on each in turn, in the same step.
     */
    public fun round(actions: List<JsonValue>): List<JsonValue> = actions.map { act(it) }

    /**
     * The app's snapshot at quiet, or [JsonNull] when it has none. Read-only: it runs after
     * every settle.
     */
    public fun observe(): JsonValue = JsonNull

    /**
     * Awaits work tear can't see (a frame, a timer thread, an I/O callback) before the app
     * counts as quiet. Throw [HostError.noQuiet] when it never settles.
     */
    public fun settle() {}

    /**
     * The scheduler this host's own tasks are picked through, when it has one. tear begins it
     * with the step's schedule and reports the decisions it made.
     */
    public fun scheduler(): StepScheduler? = null

    /** The earliest pending virtual timer on this host, in Unix-epoch nanoseconds, if any. */
    public fun nextTimerNs(): ULong? = null

    /** Ends a trial. */
    public fun close() {}
}

/**
 * What a host's hooks see of a trial: its seed, the planted bug, the stand-in services'
 * addresses, the directories tear gave it, and the trial's clock.
 *
 * It is built once per trial and handed to every hook; [nowNs] is tear's clock when the trial
 * opened, and the world carries the current time.
 */
public data class HostCtx(
    /** The trial's seed: the only source of randomness a host may use. */
    public val seed: ULong,
    /** tear's clock when the trial opened, in Unix-epoch nanoseconds. */
    public val nowNs: ULong,
    /** The planted bug to turn on, when the test has one. */
    public val bug: String?,
    /** The stand-in services' base URLs, by name. */
    public val urls: Map<String, String>,
    /** A directory the app may keep files in; empty when tear gave it none. */
    public val dataDir: String,
    /** In a system, the directory every host of the trial shares; null outside a system. */
    public val sharedDir: String?,
    /** Where the host may write a recording of the trial; null when tear isn't recording. */
    public val recordDir: String?,
    /** The trial's clock: read it instead of the system clock so a trial replays. */
    public val clock: HostClock,
)

/**
 * An error a host raises with a kind tear acts on.
 *
 * A [TestFailure] is an assertion; any other thrown value is a defect with its stack, and a
 * [settle] that throws anything but a [HostError] is rewritten as `no-quiet`.
 */
public class HostError(
    public val kind: HostErrorKind = HostErrorKind.DEFECT,
    message: String,
) : RuntimeException(message) {
    /** A defect, with [message]. */
    public constructor(message: String) : this(HostErrorKind.DEFECT, message)

    public companion object {
        /** A defect: the host is broken, not the app under test. */
        public fun defect(message: String): HostError = HostError(HostErrorKind.DEFECT, message)

        /** The app never went quiet. */
        public fun noQuiet(message: String): HostError = HostError(HostErrorKind.NO_QUIET, message)

        /** The app moved time nobody hooked. */
        public fun unhookedTime(message: String): HostError = HostError(HostErrorKind.UNHOOKED_TIME, message)

        /** The app made traffic nobody hooked. */
        public fun unhookedTraffic(message: String): HostError =
            HostError(HostErrorKind.UNHOOKED_TRAFFIC, message)

        /** tear sent something this host can't take. */
        public fun protocol(message: String): HostError = HostError(HostErrorKind.PROTOCOL, message)

        /** The request names a node this host doesn't hold. */
        public fun unknownNode(message: String): HostError = HostError(HostErrorKind.UNKNOWN_NODE, message)

        /** The app did work while it was only being observed. */
        public fun settleDidWork(message: String): HostError =
            HostError(HostErrorKind.SETTLE_DID_WORK, message)
    }
}
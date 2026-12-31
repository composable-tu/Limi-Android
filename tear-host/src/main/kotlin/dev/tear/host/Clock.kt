package dev.tear.host

import java.util.PriorityQueue

/**
 * A handle to a timer a [HostClock] scheduled.
 *
 * Cancelling an already run or already cancelled timer does nothing.
 */
public interface TimerHandle {
    /** Stops the timer running, if it hasn't run yet. */
    public fun cancel()
}

/**
 * The clock a trial runs on.
 *
 * A host's app reads [nowNs] instead of the system clock, so a trial replays byte for byte.
 * [VirtualHostClock] moves only when the trial moves it, following tear's request `nowNs`.
 *
 * Times are Unix-epoch nanoseconds.
 */
public interface HostClock {
    /** The clock's current time, in Unix-epoch nanoseconds. */
    public val nowNs: ULong

    /**
     * Moves the clock forward to [ns], running every timer that falls due on the way in due
     * order. A clock never rewinds.
     */
    public fun advanceTo(ns: ULong)

    /**
     * Schedules [task] to run [delayNs] from now, and returns a handle that can cancel it.
     * The task runs on the thread that advances the clock.
     */
    public fun schedule(delayNs: ULong, task: () -> Unit): TimerHandle

    /** The earliest pending timer's due time, or null when nothing is pending. */
    public fun nextTimerNs(): ULong?

    /**
     * Runs every timer due at or before [nowNs] and returns how many ran. Unlike [advanceTo],
     * a time before the clock's now is allowed: the timers due by then run anyway.
     */
    public fun drainDue(nowNs: ULong): Int
}

/**
 * A clock that moves only when the trial moves it: the default for a deterministic host.
 *
 * Timers due at the same time run in the order they were scheduled, and a timer scheduled by a
 * timer that falls due in the same step runs in that step too.
 */
public class VirtualHostClock(startNs: ULong = 0u) : HostClock {
    private class Timer(val due: ULong, val seq: Long, val task: () -> Unit) {
        @Volatile
        var cancelled: Boolean = false
    }

    private var current: ULong = startNs
    private var nextSeq: Long = 0L
    private val timers: PriorityQueue<Timer> =
        PriorityQueue(Comparator { a, b -> if (a.due != b.due) a.due.compareTo(b.due) else a.seq.compareTo(b.seq) })

    public override val nowNs: ULong
        get() = current

    public override fun schedule(delayNs: ULong, task: () -> Unit): TimerHandle {
        val due = if (ULong.MAX_VALUE - current < delayNs) ULong.MAX_VALUE else current + delayNs
        val timer = Timer(due, nextSeq++, task)
        timers.add(timer)
        return object : TimerHandle {
            public override fun cancel() {
                timer.cancelled = true
            }
        }
    }

    public override fun nextTimerNs(): ULong? {
        purge()
        return timers.peek()?.due
    }

    public override fun drainDue(nowNs: ULong): Int = runUntil(nowNs)

    public override fun advanceTo(ns: ULong) {
        require(ns >= current) { "a virtual clock doesn't rewind: " + ns + " is before " + current }
        runUntil(ns)
    }

    /** How many timers are waiting to run. */
    public fun pending(): Int {
        purge()
        return timers.size
    }

    private fun runUntil(target: ULong): Int {
        var ran = 0
        while (true) {
            purge()
            val next = timers.peek() ?: break
            if (next.due > target) break
            timers.poll()
            if (next.cancelled) continue
            if (next.due > current) current = next.due
            ran++
            next.task()
        }
        if (target > current) current = target
        return ran
    }

    private fun purge() {
        while (true) {
            val head = timers.peek() ?: return
            if (head.cancelled) timers.poll() else return
        }
    }
}

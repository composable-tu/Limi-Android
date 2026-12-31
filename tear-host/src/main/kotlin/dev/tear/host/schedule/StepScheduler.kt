package dev.tear.host.schedule

/**
 * A runnable task as the host's runtime reports it: an opaque id, and an optional label that
 * stays the same across code changes (saved schedules address tasks by it).
 */
data class Task(
    val id: String,
    val label: String? = null,
) {
    /** The task's name on the wire: its label, or its id. */
    fun name(): String = label ?: id
}

/** Swift's name for a step's runnable task; the same type. */
typealias StepTask = Task

/** Defaults for strategies that don't say. */
data class StepSchedulerOptions(
    /** PCT: choice points to expect when the schedule has no `points` (default 8). */
    val pctExpectedPoints: Int = 8,
    /** PCT depth when the schedule has no `depth` (default 2: one change point). */
    val pctDepth: Int = 2,
)

/** SplitMix64, bit for bit the generator the other hosts use. */
private class SplitMix64(private var state: ULong) {
    fun nextU64(): ULong {
        state += 0x9E37_79B9_7F4A_7C15uL
        var z = state
        z = (z xor (z shr 30)) * 0xBF58_476D_1CE4_E5B9uL
        z = (z xor (z shr 27)) * 0x94D0_49BB_1331_11EBuL
        return z xor (z shr 31)
    }

    fun below(width: ULong): ULong {
        if (width <= 1uL) return 0uL
        val threshold = (0uL - width) % width
        while (true) {
            val x = nextU64()
            if (x >= threshold) return x % width
        }
    }

    fun chance(p: Double): Boolean {
        val scale = 1uL shl 53
        return below(scale).toDouble() < p * SCALE_AS_DOUBLE
    }

    companion object {
        private const val SCALE_AS_DOUBLE = 9007199254740992.0
    }
}

private data class LabelKey(val names: List<String>, val nth: Int)

private class ReplayIndex(
    val byAt: HashMap<Int, MutableList<Int>>,
    val byLabel: HashMap<LabelKey, MutableList<Int>>,
    val hasLabels: Boolean,
)

private sealed class IdKey {
    data class Numeric(val trimmed: String, val rawLength: Int) : IdKey()
    data class Text(val bytes: ByteArray) : IdKey()
}

private data class KeyedTask(val task: Task, val rank: Int, val key: IdKey)

private fun isAsciiDigitsId(value: String): Boolean =
    value.isNotEmpty() && value.all { it in '0'..'9' }

private fun idKey(value: String): IdKey =
    if (isAsciiDigitsId(value)) {
        IdKey.Numeric(value.trimStart('0'), value.length)
    } else {
        IdKey.Text(value.toByteArray(Charsets.UTF_8))
    }

private fun compareIdKeys(a: IdKey, b: IdKey): Int = when {
    a is IdKey.Numeric && b is IdKey.Numeric -> {
        val byValue = a.trimmed.length.compareTo(b.trimmed.length)
        if (byValue != 0) {
            byValue
        } else {
            val byDigits = a.trimmed.compareTo(b.trimmed)
            if (byDigits != 0) byDigits else a.rawLength.compareTo(b.rawLength)
        }
    }
    a is IdKey.Numeric -> -1
    b is IdKey.Numeric -> 1
    else -> {
        val ab = (a as IdKey.Text).bytes
        val bb = (b as IdKey.Text).bytes
        val limit = minOf(ab.size, bb.size)
        var result = 0
        for (i in 0 until limit) {
            val x = ab[i].toInt() and 0xFF
            val y = bb[i].toInt() and 0xFF
            if (x != y) {
                result = x.compareTo(y)
                break
            }
        }
        if (result != 0) result else ab.size.compareTo(bb.size)
    }
}

/**
 * Decides which runnable task runs at each scheduling point of one step and records the
 * decisions. The rule every strategy shares: runnable tasks in ascending id order (numeric ids
 * numerically), demoted tasks last in the order they were demoted. Pick 0 runs the first; a pick
 * `i > 0` runs the `i`-th and demotes the one that would have run, so one deviation is a priority
 * change point that lasts for the rest of the step.
 */
class StepScheduler(
    private val opts: StepSchedulerOptions = StepSchedulerOptions(),
) {
    private var schedule: Schedule? = null
    private var rng: SplitMix64? = null
    private val changePoints = HashSet<ULong>()
    private var used: BooleanArray = BooleanArray(0)
    private val occurrences = HashMap<List<String>, Int>()
    private val demoted = ArrayList<String>()
    private val demotedRanks = HashMap<String, Int>()
    private var replayIndex: ReplayIndex? = null
    private val decisions = ArrayList<ScheduleDecision>()
    private val labels = LinkedHashMap<String, String>()
    private var forced: ULong = 0uL
    private var totalChoices: ULong = 0uL

    /**
     * Starts a request with tear's schedule (`null`: the default order). A step has several
     * requests, its act and then its turn; the turn is a `continuation`. A continuation keeps
     * the step's demotions, so a replay's turn orders its statements as the recorded one did,
     * and under the same strategy it also keeps the PCT change points, choice counter and PRNG:
     * the turn must not re-apply a change point the act already spent. Only the request's own
     * decision log starts over. The engine's `points` estimate may grow between the act and the
     * turn; that is the same step, so a continuation never compares it.
     */
    @JvmOverloads
    fun begin(schedule: Schedule?, continuation: Boolean = false) {
        if (continuation) {
            val current = this.schedule as? Schedule.Strategy
            val next = schedule as? Schedule.Strategy
            if (current != null && next != null && current.strategy == next.strategy) {
                this.schedule = schedule
                decisions.clear()
                labels.clear()
                forced = 0uL
                return
            }
            val savedDemoted = ArrayList(demoted)
            reset(schedule)
            demoted.addAll(savedDemoted)
            demoted.forEachIndexed { rank, id -> demotedRanks[id] = rank }
            return
        }
        reset(schedule)
    }

    private fun reset(schedule: Schedule?) {
        this.schedule = null
        rng = null
        changePoints.clear()
        used = BooleanArray(0)
        occurrences.clear()
        demoted.clear()
        demotedRanks.clear()
        replayIndex = null
        decisions.clear()
        labels.clear()
        forced = 0uL
        totalChoices = 0uL

        val strategy = schedule as? Schedule.Strategy
        if (strategy != null) {
            // One generator, seeded once: the PCT change points are its first draws, exactly as
            // in the Rust and TypeScript schedulers.
            val random = SplitMix64(strategy.seed)
            if (strategy.strategy == ScheduleKind.PCT) {
                val depth = (strategy.depth ?: opts.pctDepth).coerceAtLeast(1)
                val points = (strategy.points ?: opts.pctExpectedPoints).coerceAtLeast(1)
                for (i in 1 until depth) {
                    changePoints.add(random.below(points.toULong()))
                }
            }
            rng = random
        }
        val replay = schedule as? Schedule.Replay
        if (replay != null) {
            used = BooleanArray(replay.replay.size)
            val byAt = HashMap<Int, MutableList<Int>>()
            val byLabel = HashMap<LabelKey, MutableList<Int>>()
            var hasLabels = false
            replay.replay.forEachIndexed { i, decision ->
                val among = decision.among
                if (among != null) {
                    hasLabels = true
                    val key = LabelKey(among.sorted(), decision.nth ?: 1)
                    byLabel.getOrPut(key) { ArrayList() }.add(i)
                } else {
                    byAt.getOrPut(decision.at) { ArrayList() }.add(i)
                }
            }
            replayIndex = ReplayIndex(byAt, byLabel, hasLabels)
        }
        this.schedule = schedule
    }

    /** The runnable tasks in the default order. */
    fun order(runnable: List<Task>): List<Task> {
        val keyed = runnable.map { task ->
            KeyedTask(task, demotedRanks[task.id] ?: -1, idKey(task.id))
        }
        return keyed.sortedWith { a, b ->
            val ra = a.rank
            val rb = b.rank
            when {
                ra < 0 && rb < 0 -> compareIdKeys(a.key, b.key)
                ra < 0 -> -1
                rb < 0 -> 1
                else -> ra.compareTo(rb)
            }
        }.map { it.task }
    }

    /**
     * Picks the task to run among `runnable` (which must not be empty) and records the decision.
     * Returns its index in `runnable`. A single runnable task is only counted.
     */
    fun pick(runnable: List<Task>): Int {
        require(runnable.isNotEmpty()) { "pick needs a runnable task" }
        if (runnable.size == 1) {
            forced += 1uL
            return 0
        }
        val ordered = order(runnable)
        val n = ordered.size
        val point = totalChoices
        totalChoices += 1uL
        var index = 0

        when (val active = schedule) {
            is Schedule.Replay -> {
                val indexState = replayIndex
                var labelHit = false
                if (indexState != null && indexState.hasLabels) {
                    val names = ordered.map { it.name() }
                    val key = names.sorted()
                    val nth = (occurrences[key] ?: 0) + 1
                    occurrences[key] = nth
                    val byLabel = indexState.byLabel[LabelKey(key, nth)]?.firstOrNull { !used[it] }
                    if (byLabel != null) {
                        used[byLabel] = true
                        index = resolveLabel(active.replay[byLabel], names)
                        labelHit = true
                    }
                }
                if (!labelHit) {
                    val byAtKey = if (point <= Int.MAX_VALUE.toULong()) point.toInt() else null
                    val byIndex = byAtKey?.let { indexState?.byAt?.get(it) }?.firstOrNull { !used[it] }
                    if (byIndex != null) {
                        used[byIndex] = true
                        index = active.replay[byIndex].pick.coerceIn(0, n - 1)
                    }
                }
            }
            is Schedule.Strategy -> {
                val random = rng ?: SplitMix64(active.seed).also { rng = it }
                when (active.strategy) {
                    ScheduleKind.RANDOM -> {
                        if (!random.chance(0.5)) {
                            index = 1 + random.below((n - 1).toULong()).toInt()
                        }
                    }
                    ScheduleKind.PCT -> {
                        if (changePoints.contains(point)) {
                            index = 1 + random.below((n - 1).toULong()).toInt()
                        }
                    }
                }
            }
            null -> Unit
        }

        if (index > 0) {
            val leader = ordered[0].id
            demoted.removeAll { it == leader }
            demoted.add(leader)
            demotedRanks.clear()
            demoted.forEachIndexed { rank, id -> demotedRanks[id] = rank }
        }
        for (task in ordered) {
            val label = task.label
            if (label != null && labels[task.id] != label) labels[task.id] = label
        }
        decisions.add(ScheduleDecision(pick = index, runnable = ordered.map { it.id }))
        val chosen = ordered[index]
        return runnable.indexOfFirst { it === chosen }.takeIf { it >= 0 } ?: runnable.indexOf(chosen)
    }

    /** The step's log so far. */
    fun log(): ScheduleLog = ScheduleLog(
        decisions = decisions.toList(),
        labels = LinkedHashMap(labels),
        forced = forced,
    )

    /** The number of choice points recorded so far. */
    fun decisionCount(): Int = decisions.size

    /** The number of forced (single-runnable) points counted so far. */
    fun forcedCount(): ULong = forced

    /** How much scheduling work has been recorded, without copying the log. */
    fun progress(): Long = decisions.size.toLong() + forced.toLong()

    private fun resolveLabel(decision: ReplayDecision, names: List<String>): Int {
        val among = decision.among ?: return 0
        if (among.isEmpty()) return 0
        val pick = decision.pick.coerceIn(0, among.size - 1)
        val target = among[pick]
        var duplicate = 0
        for (i in 0 until pick) {
            if (among[i] == target) duplicate += 1
        }
        var seen = 0
        names.forEachIndexed { index, name ->
            if (name == target) {
                if (seen == duplicate) return index
                seen += 1
            }
        }
        return names.indexOfFirst { it == target }.takeIf { it >= 0 } ?: 0
    }

}

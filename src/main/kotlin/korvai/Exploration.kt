package korvai

import java.util.concurrent.CopyOnWriteArrayList
import java.util.random.RandomGenerator
import java.util.random.RandomGeneratorFactory
import kotlinx.collections.immutable.persistentListOf

internal fun generator(seed: Long) = RandomGeneratorFactory.of<RandomGenerator>("L64X128MixRandom").create(seed)

/**
 * The decisions of a run that a program cannot control: which fiber goes next, how long a message takes, and what its
 * generated inputs are. Decision 0 is always the dull one, so a run is simplified by replacing decisions with 0 and is
 * replayed by listing them. If nobody will ask for the list, a long run need not [keep][keeps] it in memory.
 */
class Decisions(private val keeps: Boolean = true, private val forced: ((Int) -> Long)? = null) {
    private val made = ArrayList<Long>()
    private val offered = ArrayList<Long>()
    private val inputs = ArrayList<Boolean>()

    /** Without the dull ones at the end. */
    val list get() = made.subList(0, made.indexOfLast { it != 0L } + 1).toLongArray()

    constructor(list: LongArray) : this(forced = { list.getOrElse(it) { 0 } })

    fun choose(options: Int, random: RandomGenerator) = decide(options.toLong(), false) { random.nextInt(options).toLong() }.toInt()

    /** Decides about an input, with [likely] to pick one of the [options] where nothing is forced. */
    fun draw(options: Long, likely: () -> Long) = decide(options, true, likely)

    // Synchronized, as fibers outside a simulation run at the same time.
    @Synchronized
    private fun decide(options: Long, input: Boolean, pick: () -> Long): Long {
        if (options <= 1) return 0
        if (!keeps) return pick()
        val choice = if (forced == null) pick() else forced(made.size).let { if (it < options) it else 0 }
        made += choice
        offered += options
        inputs += input
        return choice
    }

    fun isInput(at: Int) = inputs[at]
    val hasInputs get() = true in inputs

    /** How many choices about the schedule were not dull. */
    val scheduled get() = made.indices.count { made[it] != 0L && !inputs[it] }

    /** The choices that were not dull, for a [SavedSchedule]. */
    fun saved(seed: Long) = SavedSchedule(seed, made.indices.filter { made[it] != 0L }.map { SavedSchedule.Choice(it, made[it], offered[it]) })

    /** Whether the run came to all the decisions of [s], with as many options as when it was saved. */
    fun fits(s: SavedSchedule) = s.choices.all { offered.getOrNull(it.at) == it.options }
}

/** A schedule and its inputs as text: `seed:at=choice/options,...`, where `at` counts the decisions and those left out are 0. */
class SavedSchedule(val seed: Long, val choices: List<Choice>) {
    class Choice(val at: Int, val choice: Long, val options: Long)

    fun decisions(): Decisions {
        val forced = choices.associate { it.at to it.choice }
        return Decisions { forced[it] ?: 0 }
    }

    override fun toString() = "$seed:" + choices.joinToString(",") { "${it.at}=${it.choice}/${it.options}" }

    companion object {
        private val FORM = Regex("(-?\\d{1,18}):((\\d{1,9}=\\d{1,19}/\\d{1,19}(,(?=\\d)|$))*)")

        /** Null if [text] is not a schedule. */
        fun of(text: String): SavedSchedule? {
            val (seed, choices) = FORM.matchEntire(text)?.destructured ?: return null
            return SavedSchedule(seed.toLong(), choices.split(',').filter { it != "" }.map { c ->
                val (at, choice, options) = c.split('=', '/')
                Choice(at.toInt(), choice.toLongOrNull() ?: return null, options.toLongOrNull() ?: return null)
            })
        }
    }
}

/** Set while `forAllSeeds` runs its body, for the simulations in it to use, and for its inputs. */
class Exploration private constructor(
    val decisions: Decisions, val trace: Boolean, val events: ArrayList<Event>, val faults: ArrayList<Fault>, val random: RandomGenerator,
    private val drawn: MutableList<Input>, private val nested: Boolean,
) {
    class Input(val value: Any?, val pos: Pos)

    /** The fiber or actor [strand] did [what]. */
    class Event(val strand: String, val what: String, val pos: Pos)

    /** What went wrong in a simulated cluster, that many nanoseconds after its start. */
    class Fault(val at: Long, val what: String)

    constructor(seed: Long, decisions: Decisions, trace: Boolean) :
        this(decisions, trace, ArrayList(), ArrayList(), generator(seed xor 0x47656E), CopyOnWriteArrayList(), false)

    val inputs: List<Input> get() = drawn

    /** For what is only part of an input, and so is not one of the [inputs]. */
    fun parts() = Exploration(decisions, trace, events, faults, random, drawn, true)

    fun <A> input(value: A, pos: Pos): A {
        if (trace && !nested) drawn += Input(value, pos)
        return value
    }

    /** What a run in the body has done. There may be several at once. */
    @Synchronized
    fun happened(all: List<Event>, wrong: List<Fault>) {
        events += all
        faults += wrong
    }

    // ---- Generated inputs ----

    fun number(from: Long, to: Long, pos: Pos) = input(genInt(from, to, pos), pos)
    fun bool(pos: Pos) = input(genOneOf(listOf(false, true), pos), pos)
    fun oneOf(all: List<*>, pos: Pos) = input(genOneOf(all, pos), pos)
    fun string(max: Long, pos: Pos): String {
        val characters = Items(max, pos)
        while (characters.more()) characters.add(genOneOf(CHARACTERS, pos))
        return input(characters.list().joinToString(""), pos)
    }

    /** From 0 it goes up to [to], then down from -1 to [from]; without a 0, away from it. So smaller choices are simpler numbers. */
    private fun genInt(from: Long, to: Long, pos: Pos): Long {
        if (from > to) throw Panic("Gen.int needs a range, but $from is more than $to", pos)
        val options = to - from + 1
        if (options <= 0) throw Panic("the range of Gen.int is too wide", pos)
        val r = random
        val both = from < 0 && to >= 0
        val choice = decisions.draw(options) {
            // Bugs like small numbers and the ends of a range.
            when (r.nextInt(8)) {
                0 -> 0
                1 -> options - 1
                2 -> if (both) to else options - 1
                3 -> r.nextLong(minOf(options, 10))
                4 -> if (both) to + 1 + r.nextLong(minOf(-from, 10)) else r.nextLong(minOf(options, 10))
                else -> r.nextLong(options)
            }
        }
        return if (from > 0) from + choice else if (to < 0 || choice > to) to - choice else choice
    }

    /** The items of a list, or the characters of a string. */
    inner class Items(private val max: Long, pos: Pos) {
        init {
            if (max < 0) throw Panic("the longest length must not be negative, but it is $max", pos)
        }

        // Picked by the first decision, as only one fiber decides at a time and all of them share the generator.
        private val length by lazy(LazyThreadSafetyMode.NONE) { random.nextLong(minOf(max, Long.MAX_VALUE - 1) + 1) }
        private val items = persistentListOf<Any?>().builder()

        /** Before each item there is a decision whether there is one, so an item can be taken out together with its own. */
        fun more() = items.size < max && decisions.draw(2) { if (items.size < length) 1 else 0 } == 1L
        fun add(item: Any?) { items.add(item) }
        fun list() = items.build()
    }

    private fun <A> genOneOf(all: List<A>, pos: Pos): A {
        if (all.isEmpty()) throw Panic("Gen.oneOf needs at least one value", pos)
        return all[decisions.draw(all.size.toLong()) { random.nextLong(all.size.toLong()) }.toInt()]
    }

    private companion object {
        /** For a string, the plainest first: also what programs forget to quote, and what takes more than one `Char`. */
        private val CHARACTERS = (('a'..'z') + ('A'..'Z') + ('0'..'9') + " .,:;-_/\\\"'<>&%$\n\t\u0000\u00e9\u6f22".toList()).map { it.toString() } + "\uD83D\uDE00"
    }
}

// ---- forAllSeeds and replay ----

/** The decisions for one run of the body of `forAllSeeds` or `replay`. Whoever runs it says in [exit] how it failed, if it did. */
class Attempt(val seed: Long, val exploration: Exploration) {
    var exit: Exit? = null
}

private suspend fun SequenceScope<Attempt>.attempt(seed: Long, x: Exploration): Exit? {
    val a = Attempt(seed, x)
    yield(a)
    return a.exit
}

/**
 * What `forAllSeeds` has to run, one after the other, each before the next is asked for: the body with each seed until one fails, and
 * then with simpler inputs and a simpler schedule, as long as the failure is the same. Ends with a [Panic] that describes that.
 * After [seconds] it takes the simplest that it has found.
 */
fun forAllSeeds(seeds: Iterable<Long>, seconds: Int = 5): Iterator<Attempt> = iterator {
    for (seed in seeds) {
        val first = Decisions()
        val problem = attempt(seed, Exploration(seed, first, false)) ?: continue
        val search = Shrinking(seed, first, problem, seconds)
        val simplest = search.run { shrink() }
        val x = Exploration(seed, Decisions(simplest), true)
        val exit = attempt(seed, x) ?: problem
        val parts = listOf(
            "seed $seed failed: ${Natives.describe(exit)}", inputs(x, "simplest inputs found:"), faults(x),
            schedule(x.events, "simplest schedule found, with ${x.decisions.scheduled} forced choice(s):"),
            if (search.stopped) "the search was stopped after $seconds seconds, so there may be a simpler one" else null,
            "to keep it as a test: replay(\"${x.decisions.saved(seed)}\") { seed -> ... }",
        )
        throw Panic(parts.filterNotNull().joinToString("\n"), null, isReport = true)
    }
}

/** The same for `replay`: runs the body with the schedule that [text] stands for, which a failure of [forAllSeeds] printed. */
fun replay(text: String, pos: Pos, report: (String) -> Unit): Iterator<Attempt> = iterator {
    val saved = SavedSchedule.of(text) ?: throw Panic("this is not a schedule that forAllSeeds has printed: ${show(text)}", pos)
    val x = Exploration(saved.seed, saved.decisions(), true)
    val exit = attempt(saved.seed, x)
    val fits = x.decisions.fits(saved)
    if (exit != null) {
        val changed = "the program has changed since it was saved, so this is another"
        val parts = listOf(
            "the saved schedule failed: ${Natives.describe(exit)}", inputs(x, if (fits) "the inputs:" else "$changed set of inputs:"), faults(x),
            schedule(x.events, if (fits) "the schedule:" else "$changed schedule:"),
        )
        throw Panic(parts.filterNotNull().joinToString("\n"), null, isReport = true)
    }
    // Not a failure, because whoever fixes the bug may well change what there is to decide.
    if (!fits) report("note: the program has changed since the schedule at $pos was saved, so it no longer tests the same one")
}

/** Whether two runs failed in the same way. With other [inputs], a message may well speak of other values. */
private fun alike(a: Exit, b: Exit, inputs: Boolean) = when {
    !inputs -> Natives.describe(a) == Natives.describe(b)
    a is Panic && b is Panic -> if (a.pos == null) b.pos == null && a.msg == b.msg else a.pos == b.pos
    a is Failure && b is Failure -> if (a.error is DataV && b.error is DataV) a.error.ctor === b.error.ctor else a.pos == b.pos
    else -> false
}

/**
 * Looks for a simpler run than [start], which failed with [problem]. Every step makes the list of decisions shorter or one of its
 * numbers smaller, so this comes to an end.
 */
private class Shrinking(private val seed: Long, private val start: Decisions, private val problem: Exit, seconds: Int) {
    private var run = start
    private var best = start.list
    private val end = System.nanoTime() + seconds * 1_000_000_000L

    /** Whether there was no time to try everything. */
    var stopped = false
        private set

    private fun late(): Boolean {
        if (System.nanoTime() >= end) stopped = true
        return stopped
    }

    /** Whether it fails too with these decisions, which are then the best so far. */
    private suspend fun SequenceScope<Attempt>.works(list: LongArray): Boolean {
        if (late()) return false
        val d = Decisions(list)
        val exit = attempt(seed, Exploration(seed, d, false)) ?: return false
        if (!alike(exit, problem, start.hasInputs)) return false
        run = d
        best = d.list
        return true
    }

    /** Replaces as many decisions as it can by 0, in ever smaller chunks. */
    private suspend fun SequenceScope<Attempt>.clear() {
        var size = best.size
        while (size > 0 && !late()) {
            var changed = false
            for (from in 0 until best.size step size) {
                val to = minOf(from + size, best.size)
                if (from >= to || (from until to).all { best[it] == 0L }) continue
                if (works(best.copyOf().also { it.fill(0, from, to) })) changed = true
            }
            if (size > 1) size /= 2 else if (!changed) break
        }
    }

    /** Takes out decisions that begin with one about an input, such as all those about an item of a list. */
    private suspend fun SequenceScope<Attempt>.cut(): Boolean {
        var changed = false
        var size = best.size
        while (size > 0 && !late()) {
            var from = 0
            while (from < best.size) {
                val to = minOf(from + size, best.size)
                if (run.isInput(from) && works(best.copyOfRange(0, from) + best.copyOfRange(to, best.size))) changed = true else from++
            }
            size = if (size > 8) size / 2 else size - 1
        }
        return changed
    }

    /** Makes the numbers behind inputs smaller. */
    private suspend fun SequenceScope<Attempt>.lower(): Boolean {
        var changed = false
        var at = 0
        while (at < best.size && !late()) {
            var low = 0L
            while (at < best.size && run.isInput(at) && best[at] - low > 1) {
                val middle = low + (best[at] - low) / 2
                if (works(best.copyOf().also { it[at] = middle })) changed = true else low = middle
            }
            at++
        }
        return changed
    }

    /** Two choices can cancel each other out, so that neither can go without the other. */
    private suspend fun SequenceScope<Attempt>.pairs(): Boolean {
        val at = best.indices.filter { best[it] != 0L }
        if (at.size > 30) return false
        for (i in at) for (j in at) if (i < j && works(best.copyOf().also { it[i] = 0; it[j] = 0 })) return true
        return false
    }

    suspend fun SequenceScope<Attempt>.shrink(): LongArray {
        do clear() while (!late() && (start.hasInputs && (cut() or lower()) || pairs()))
        return best
    }
}

private fun inputs(x: Exploration, title: String): String? {
    if (x.inputs.isEmpty()) return null
    val shown = x.inputs.take(40).map { (if (it.pos.file == Natives.PRELUDE) "" else "${it.pos.line}:${it.pos.col}") to brief(it.value, true) }
    val width = shown.maxOf { it.first.length }
    val more = if (x.inputs.size > shown.size) listOf("  ... ${x.inputs.size - shown.size} more") else emptyList()
    return (listOf(title) + shown.map { (at, value) -> "  ${at.padEnd(width)}  $value" } + more).joinToString("\n")
}

private fun faults(x: Exploration): String? {
    if (x.faults.isEmpty()) return null
    val shown = x.faults.take(40).map { "%.1fs".format(java.util.Locale.ROOT, it.at / 1e9).replace(".0s", "s") to it.what }
    val width = shown.maxOf { it.first.length }
    val more = if (x.faults.size > shown.size) listOf("  ... ${x.faults.size - shown.size} more") else emptyList()
    return (listOf("what went wrong in the cluster:") + shown.map { (at, what) -> "  ${at.padStart(width)}  $what" } + more).joinToString("\n")
}

private fun schedule(events: List<Exploration.Event>, title: String): String? {
    if (events.isEmpty()) return null
    val turns = ArrayList<Pair<String, ArrayList<String>>>()
    for (e in events) {
        if (turns.lastOrNull()?.first != e.strand) turns += e.strand to ArrayList()
        turns.last().second += if (e.pos.file == Natives.PRELUDE) e.what else "${e.what} ${e.pos.line}:${e.pos.col}"
    }
    val width = turns.maxOfOrNull { it.first.length } ?: 0
    val lines = turns.map { (name, ops) ->
        "  ${name.padEnd(width)}  " + if (ops.size <= 8) ops.joinToString(", ") else ops.take(4).joinToString(", ") + ", ... " + ops.takeLast(3).joinToString(", ")
    }
    val shown = if (lines.size <= 40) lines else lines.take(10) + "  ... ${lines.size - 40} more ..." + lines.takeLast(30)
    return "$title\n" + shown.joinToString("\n")
}

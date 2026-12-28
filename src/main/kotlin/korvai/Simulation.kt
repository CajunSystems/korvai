package korvai

import java.util.PriorityQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Semaphore
import java.util.random.RandomGenerator
import java.util.random.RandomGeneratorFactory
import kotlin.concurrent.withLock

/**
 * The decisions of a run that a program cannot control: which fiber goes next, how long a message takes, and what its
 * generated inputs are. Decision 0 is always the dull one, so a run is simplified by replacing decisions with 0 and is
 * replayed by listing them.
 */
class Decisions(private val forced: ((Int) -> Long)? = null) {
    private val made = ArrayList<Long>()
    private val offered = ArrayList<Long>()
    private val inputs = ArrayList<Boolean>()

    /** Without the dull ones at the end. */
    val list get() = made.subList(0, made.indexOfLast { it != 0L } + 1).toLongArray()

    constructor(list: LongArray) : this({ list.getOrElse(it) { 0 } })

    fun choose(options: Int, random: RandomGenerator) = decide(options.toLong(), false) { random.nextInt(options).toLong() }.toInt()

    /** Decides about an input, with [likely] to pick one of the [options] where nothing is forced. */
    fun draw(options: Long, likely: () -> Long) = decide(options, true, likely)

    // Synchronized, as fibers outside a simulation run at the same time.
    @Synchronized
    private fun decide(options: Long, input: Boolean, pick: () -> Long): Long {
        if (options <= 1) return 0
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
        private val FORM = Regex("(-?\\d{1,18}):((\\d{1,7}=\\d{1,19}/\\d{1,19}(,(?=\\d)|$))*)")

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
    val decisions: Decisions, val trace: Boolean, val events: ArrayList<Simulation.Event>, val random: RandomGenerator,
    private val drawn: MutableList<Input>, private val nested: Boolean,
) {
    class Input(val value: Any?, val pos: Pos)

    constructor(seed: Long, decisions: Decisions, trace: Boolean) :
        this(decisions, trace, ArrayList(), Simulation.generator(seed xor 0x47656E), CopyOnWriteArrayList(), false)

    val inputs: List<Input> get() = drawn

    /** For what is only part of an input, and so is not one of the [inputs]. */
    fun parts() = Exploration(decisions, trace, events, random, drawn, true)

    fun <A> input(value: A, pos: Pos): A {
        if (trace && !nested) drawn += Input(value, pos)
        return value
    }
}

/** What the nodes of a simulated cluster have come to. */
internal class ClusterRun(val network: SimulatedNetwork) {
    val results = HashMap<ClusterNode, Any?>()
    val closed = HashSet<ClusterNode>()
    val changed = WaitQueue()
    var failure: Exit? = null
    fun done(n: ClusterNode) = n in results || network.isCrashed(n)
}

/** A thread of a [Simulation]. [node] is the simulated machine it is on, if any. */
class Strand(val sim: Simulation, val name: String, val node: ClusterNode?) {
    internal val turn = Semaphore(0)
    internal var runnable = true
    internal var deadline: Long? = null
    internal var doom: Exit? = null
}

/**
 * The deterministic runtime. Exactly one strand runs at a time and gives up its turn only in [point] and [await], so a
 * run depends on nothing but the program, the seed and the [decisions]. Time is virtual: it moves only when every strand
 * is waiting, and then straight to the next timer.
 */
class Simulation(seed: Long, private val decisions: Decisions, private val trace: Boolean) {
    class Event(val strand: String, val what: String, val pos: Pos)
    private class Timer(val at: Long, val order: Long, val run: () -> Unit)

    private val schedule = generator(seed)

    /** What the program's own `Random` draws from; separate, so that changing the schedule does not change it. */
    val random = generator(seed.inv())
    val events = ArrayList<Event>()
    var now = 0L
        private set

    /** The simulated cluster, if this run is one. */
    internal var cluster: ClusterRun? = null

    // Only the running strand changes this, but one that failed may end the run at the same time.
    private val strands = CopyOnWriteArrayList<Strand>()
    private val timers = PriorityQueue<Timer>(compareBy({ it.at }, { it.order }))
    private var timerCount = 0L
    private var forks = 0
    private var steps = 0
    private lateinit var root: Strand
    private var running: Strand? = null
    private var lastWoken: Strand? = null
    private val dead = CopyOnWriteArrayList<Strand>()

    @Volatile
    private var over = false

    /** A strand could not be suspended, which is how the run ends. */
    @Volatile
    private var tooDeep = false
    private var result: Result<Any?>? = null
    private val ended = WaitQueue()

    /** Runs [body] as the first strand and returns when it does; whatever is still running then is dropped. */
    fun <A> run(body: () -> A): A {
        ensureRoom(REGION_ROOM)
        Worker.current.share()
        root = add("main", null) { end(runCatching(body)) }
        running = root
        root.turn.release()
        // Handlers from outside this run belong to the caller, which serves them while it waits.
        CancelToken(null).await(ended, outside = true) { result }
        @Suppress("UNCHECKED_CAST")
        return result!!.getOrElse { throw toExit(it) } as A
    }

    /** Ends the run, unless it has ended already: [run] returns [r] and all strands stop where they are. */
    private fun end(r: Result<Any?>) {
        locked {
            // First, as strands that notice that it is over have nothing to say about how it ended.
            if (result == null) result = if (tooDeep) Result.failure(Panic("stack overflow: a fiber of a deterministic run is too deep to be suspended", null)) else r
            over = true
            ended.signalAll()
        }
        (strands + dead).forEach { it.turn.release() }
    }

    fun launch(name: String?, node: ClusterNode? = running!!.node, body: () -> Unit) {
        add((if (node == null) "" else node.name + "/") + (name ?: "fiber ${++forks}"), node, body)
    }

    /** Starts another strand of the running fiber. */
    fun launchPart(body: () -> Unit) {
        running!!.let { add(it.name, it.node, body) }
    }

    private fun add(name: String, node: ClusterNode?, body: () -> Unit): Strand {
        val s = Strand(this, name, node)
        strands += s
        if (over) throw Killed()
        Thread.startVirtualThread {
            local.set(s)
            s.turn.acquireUninterruptibly()
            if (over) return@startVirtualThread
            try {
                body()
            } catch (_: Exit) {
                // Whoever started the strand has already been told.
            }
            if (tooDeep) end(Result.failure(Killed())) else if (!over) finish(s)
        }
        return s
    }

    private fun finish(s: Strand) {
        strands -= s
        give(next(null))
    }

    /** Stops every strand of [node] for good, without running its `finally` blocks. */
    fun kill(node: ClusterNode) {
        val gone = strands.filter { it.node === node }
        strands -= gone.toSet()
        dead += gone // they stay parked until the end, so that they cannot interfere
        val self = self()
        if (self in gone) switch(self, next(null))
    }

    private fun self(): Strand {
        if (over) throw Killed()
        return running!!
    }

    /** The running strand is about to do something others can observe, so any of them may go first. */
    fun point(what: String, pos: Pos) {
        val me = self()
        lastWoken = null
        if (++steps > MAX_STEPS) {
            // Only the whole run can fail with this: a supervisor would go on, or the test would never look at the actor.
            end(Result.failure(Panic("still running after $MAX_STEPS steps", pos)))
            throw Killed()
        }
        val to = next(me)
        if (to !== me) ensureRoom(LOCK_ROOM)
        switch(me, to)
        if (trace) events += Event(me.name, what, pos)
    }

    fun wake(s: Strand) {
        if (over) return
        s.runnable = true
        lastWoken = s
    }

    fun after(nanos: Long, run: () -> Unit) {
        timers += Timer(now + nanos, timerCount++, run)
    }

    fun choose(options: Int) = decisions.choose(options, schedule)

    /** See [CancelToken.await]. */
    fun await(token: CancelToken, on: WaitQueue, timeoutNanos: Long?, handOff: Boolean, poll: () -> Any?): Any? {
        ensureRoom(LOCK_ROOM)
        val me = self()
        val deadline = timeoutNanos?.let { if (it > Long.MAX_VALUE - now) Long.MAX_VALUE else now + it }
        on += token
        token.strand = me
        try {
            while (true) {
                token.check()
                runtimeLock.withLock(poll)?.let { return it }
                if (deadline != null && now >= deadline) return null
                me.runnable = false
                me.deadline = deadline
                // A handler and its body take turns; letting others in between would only add noise.
                val partner = lastWoken?.takeIf { handOff && it !== me && it.runnable && it in strands }
                switch(me, partner ?: next(null))
                me.deadline = null
            }
        } finally {
            token.strand = null
            on -= token
        }
    }

    private fun next(current: Strand?): Strand {
        while (true) {
            val ready = ArrayList<Strand>()
            if (current != null) ready += current
            for (s in strands) if (s.runnable && s !== current) ready += s
            if (ready.isNotEmpty()) return ready[choose(ready.size)]
            val at = listOfNotNull(timers.peek()?.at, strands.mapNotNull { it.deadline }.minOrNull()).minOrNull()
            if (at == null) {
                val names = strands.map { it.name }.distinct().joinToString()
                root.doom = Panic("deadlock: everything is waiting ($names)", null)
                return root
            }
            now = maxOf(now, at)
            while (timers.isNotEmpty() && timers.peek().at <= now) timers.poll().run()
            for (s in strands) if (s.deadline.let { it != null && it <= now }) s.runnable = true
        }
    }

    private fun give(to: Strand) {
        running = to
        to.turn.release()
    }

    private fun switch(me: Strand, to: Strand) {
        if (to !== me) {
            try {
                give(to)
                me.turn.acquireUninterruptibly()
            } catch (e: StackOverflowError) {
                // See CancelToken.awaitLive. The next strand may be running already, so this one cannot go on by itself.
                // Ending the run takes stack, so that is left to the bottom of this strand.
                tooDeep = true
                over = true
                throw Killed()
            }
        }
        if (over) throw Killed()
        me.runnable = true
        me.doom?.let {
            me.doom = null
            throw it
        }
    }

    companion object {
        private const val MAX_STEPS = 1_000_000
        private val local = ThreadLocal<Strand?>()

        /** The simulation that the calling thread belongs to, or null in the live runtime. */
        val current: Simulation? get() = local.get()?.sim

        internal fun generator(seed: Long) = RandomGeneratorFactory.of<RandomGenerator>("L64X128MixRandom").create(seed)
    }
}

/** Starts a thread of the current runtime. In a simulation a null [name] makes one up. */
fun launch(name: String?, body: () -> Unit) {
    val sim = Worker.current.also { it.share() }.sim
    if (sim == null) Thread.startVirtualThread(body) else sim.launch(name, body = body)
}

/** The same, on a [node] of a cluster, which need not be the one that is running. */
fun launch(name: String?, node: ClusterNode?, body: () -> Unit) {
    val sim = Worker.current.also { it.share() }.sim
    if (sim == null) Thread.startVirtualThread(body) else sim.launch(name, node, body)
}

/** Starts a thread that works for the calling fiber, as the body of a handler does. */
fun launchPart(body: () -> Unit) {
    val sim = Worker.current.also { it.share() }.sim
    if (sim == null) Thread.startVirtualThread(body) else sim.launchPart(body)
}

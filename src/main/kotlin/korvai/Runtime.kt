package korvai

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

// ---- Control flow out of a computation ----

sealed class Exit(message: String?) : RuntimeException(message, null, false, false)

/** The computation was cancelled or its handler discarded it. Only `finally` blocks see this. */
open class Unwind : Exit(null)

/** `fail(error)` that no handler in the fiber caught; it ends the fiber. */
class Failure(val error: Any?, val pos: Pos) : Exit(null)

/** A bug in the program, such as a failed match. Handlers cannot catch it; supervisors see it. */
class Panic @JvmOverloads constructor(
    val msg: String, val pos: Pos?,
    /** Where in Java it comes from, line by line, if it does. */
    val trace: List<String> = emptyList(),
    /** [msg] says itself where the problem is, so it needs no [pos]. */
    val isReport: Boolean = false,
) : Exit(msg) {
    fun text() = if (pos == null) msg else "$msg (at $pos)"
}

/** The simulated machine this ran on is gone, so not even `finally` blocks run. */
class Killed : Exit(null)

fun toExit(t: Throwable, pos: Pos? = null): Exit {
    // An overflow may have come between a message and the wake-up for it, and there is more stack here.
    Worker.current.settle()
    return when (t) {
        is Exit -> t
        is StackOverflowError -> Panic("stack overflow", pos)
        else -> Panic("internal error: $t", pos)
    }
}

/** Whether this is a native executable, which cannot load classes that were compiled after it was built. */
val isNative = System.getProperty("org.graalvm.nativeimage.imagecode") != null

// ---- Cancellation and blocking ----

/** Guards all fiber and actor state. Never held while Korvai code runs. */
val runtimeLock = ReentrantLock()

/** Runs [block] with the [runtimeLock], or not at all if the stack is too full to get through it. */
inline fun <A> locked(block: () -> A): A {
    if (!runtimeLock.isHeldByCurrentThread) ensureRoom(LOCK_ROOM)
    return runtimeLock.withLock(block)
}

/**
 * The same, for what runs only a few frames below an [ensureRoom] of [REGION_ROOM], as whatever has a region does. That
 * one is enough, and even this takes longer than much of what it is for.
 */
inline fun <A> lockedInRoom(block: () -> A): A = runtimeLock.withLock(block)

/**
 * Overflows the stack now if [frames] large frames do not fit. An overflow inside the JDK's locks and conditions can
 * leave them broken, with a thread that nobody will ever wake, so nothing that uses them may start on a full stack.
 */
fun ensureRoom(frames: Int) {
    StackRoom.ensure(frames)
}

const val LOCK_ROOM = 13

/** For what has to clean up after itself, which must not fail once it has begun. */
const val REGION_ROOM = 2 * LOCK_ROOM

/**
 * Cancels a region of one fiber (its whole body, a `scope` or a handled computation) and everything
 * nested in it. Cancellation is seen at the next effect operation, including one already blocked.
 *
 * Whoever makes one with a [parent], or closes it, has [REGION_ROOM].
 */
class CancelToken(private val parent: CancelToken?) {
    private val sleepers = ArrayList<Thread>(1)
    private val children = LinkedHashSet<CancelToken>()
    private val foreign = ArrayList<Foreign>(0)

    /** The simulated thread blocked in [await], if any. */
    internal var strand: Strand? = null

    @Volatile
    var cancelled = false
        private set

    init {
        if (parent != null) lockedInRoom {
            parent.children += this
            cancelled = parent.cancelled
        }
    }

    fun cancel(): Unit = locked {
        cancelled = true
        signal()
        // Not here, as that can run code of Java, such as what closes a socket.
        foreign.forEach { Thread.startVirtualThread(it::interrupt) }
        children.forEach { it.cancel() }
    }

    fun close() {
        if (parent != null) lockedInRoom { parent.children -= this }
    }

    fun check() {
        if (cancelled) throw Unwind()
    }

    /**
     * Blocks until [poll] (run under the lock) returns non-null; null means [timeoutNanos] passed. Everything that
     * blocks does so here. [handOff] says that whoever this thread woke last is the one it waits for, and [outside]
     * that a thread outside the current simulation is.
     */
    fun <A : Any> await(
        on: WaitQueue, timeoutNanos: Long? = null, handOff: Boolean = false, outside: Boolean = false, poll: () -> A?,
    ): A? {
        val me = Worker.current
        val sim = if (outside) null else me.sim
        fun now() = sim?.now ?: System.nanoTime()
        val deadline = timeoutNanos?.let { now() + it }
        while (true) {
            val left = deadline?.let { it - now() }
            // While this thread waits, others may need the handlers it is inside of.
            val found = me.waitAs(this) {
                if (sim == null) awaitLive(on, left) { poll() ?: me.pending() } else sim.await(this, on, left, handOff) { poll() ?: me.pending() }
            }
            if (found is Handler) {
                found.suspend()
                continue
            }
            @Suppress("UNCHECKED_CAST")
            return found as A?
        }
    }

    /**
     * Sleeps without the lock. A thread that has used half of its stack may fail to: suspending a virtual thread takes
     * stack for every frame it has. Here that is an overflow like any other, where a `Condition` would be left broken.
     */
    private fun awaitLive(on: WaitQueue, timeoutNanos: Long?, poll: () -> Any?): Any? {
        val deadline = timeoutNanos?.let { System.nanoTime() + it }
        val me = Thread.currentThread()
        locked {
            check()
            poll()?.let { return it }
            on += this
            sleepers += me
            // Again, for who adds something without the lock and then looks whether anybody waits.
            poll()?.let {
                on -= this
                sleepers -= me
                return it
            }
        }
        try {
            while (true) {
                if (deadline == null) LockSupport.park(this)
                else {
                    val left = deadline - System.nanoTime()
                    if (left <= 0) return null
                    LockSupport.parkNanos(this, left)
                }
                // There is room, as there was at this same depth before.
                runtimeLock.withLock {
                    check()
                    poll()?.let { return it }
                }
            }
        } finally {
            runtimeLock.withLock {
                on -= this
                sleepers -= me
            }
        }
    }

    /**
     * Runs [block], which may block in ways that are not [await], in the fiber of the worker [w]. Cancelling interrupts it
     * and waits for it to end; then the fiber is cancelled, whatever [block] came to.
     */
    fun <A> foreign(w: Worker, block: () -> A): A {
        ensureRoom(REGION_ROOM)
        check()
        val f = Foreign()
        // In a simulation the others have to wait anyway.
        if (!w.isShared || w.sim != null) {
            runtimeLock.withLock {
                check()
                foreign += f
            }
            try {
                return f.run(block)
            } finally {
                runtimeLock.withLock { foreign -= f }
                check()
            }
        }
        // This may not come to wait below, however often it is called.
        w.serve()
        check()
        val call = HelperCall<A>()
        Thread.startVirtualThread {
            call.result = runCatching { f.run(block) }
            // Whoever starts to wait says so before it looks for the result again, so one of the two sees the other.
            if (call.awaited) runtimeLock.withLock { call.ended.signalAll() }
        }
        // Most calls are short, and over once this thread gets its turn again. Then nobody has to be woken.
        Thread.yield()
        if (call.result == null) {
            call.awaited = true
            try {
                await(call.ended) { if (call.result == null) null else Unit }
            } catch (e: Throwable) {
                f.interrupt()
                awaitUncancellable(call.ended) { call.result != null }
                throw e
            }
        }
        check()
        return call.result!!.getOrThrow()
    }

    internal fun signal() {
        sleepers.forEach(LockSupport::unpark)
        strand?.let { it.sim.wake(it) }
    }
}

/** A call that a helper thread makes for a fiber. */
private class HelperCall<A> {
    val ended = WaitQueue()

    @Volatile
    var result: Result<A>? = null

    /** The fiber sleeps, or is about to, until it hears that the call has [ended]. */
    @Volatile
    var awaited = false
}

/** Code that knows nothing of [CancelToken]s, so that all one can do is to interrupt its thread. */
private class Foreign {
    private val lock = ReentrantLock()
    private var thread: Thread? = null
    private var interrupted = false

    fun <A> run(block: () -> A): A {
        lock.withLock {
            thread = Thread.currentThread()
            if (interrupted) thread!!.interrupt()
        }
        try {
            return block()
        } finally {
            lock.withLock { thread = null }
            // Whoever set it, it is not meant for what the thread does next.
            Thread.interrupted()
        }
    }

    /** Only once, so as not to disturb how it cleans up. */
    fun interrupt() = lock.withLock {
        if (!interrupted) {
            interrupted = true
            thread?.interrupt()
        }
    }
}

class WaitQueue {
    private val waiting = ArrayList<CancelToken>()

    /** Whether anybody waits. Unlike all else here this can be read without the [runtimeLock]. */
    @Volatile
    @JvmField
    internal var busy = false

    internal operator fun plusAssign(t: CancelToken) {
        waiting += t
        busy = true
    }

    internal operator fun minusAssign(t: CancelToken) {
        waiting -= t
        busy = waiting.isNotEmpty()
    }

    fun signalAll() = waiting.forEach { it.signal() }
}

/** The time in nanoseconds that timeouts go by, from any starting point. */
fun clock() = Simulation.current?.now ?: System.nanoTime()

/** Waits for something that is certain to happen, ignoring cancellation. */
private fun awaitUncancellable(on: WaitQueue, done: () -> Boolean) {
    CancelToken(null).await(on) { if (done()) Unit else null }
}

// ---- Dynamic context ----

/** What an effect operation needs to know about where it is performed. */
data class Ctx(
    val handlers: HandlerNode?,
    val token: CancelToken,
    val group: Group,
    val actor: ActorCell,
    /** False in forked fibers, which share the actor's address but may not read its mailbox. */
    val ownsMailbox: Boolean,
    /** True in `finally` blocks, which cancellation does not interrupt. */
    val masked: Boolean,
    val node: ClusterNode?,
    /** The thread that this runs on. */
    val worker: Worker,
    val natives: Natives,
    /** Set inside `forAllSeeds`, for the simulations in its body to use. */
    val exploring: Exploration? = null,
    /** In a deterministic run. A handler around the run is not, even when the run uses it. */
    val simulated: Boolean = false,
) {
    /** A new token each time: inside a `finally` block, a `scope` or a `timeout` has one that can be cancelled. */
    fun masked() = copy(token = CancelToken(null), masked = true)
}

// ---- Fibers ----

class TaskV(val group: Group, val token: CancelToken) {
    var done = false
    var value: Any? = null
    var exit: Exit? = null
    val waiters = WaitQueue()
}

/** Owns the tasks and actors started in a `scope`, an actor body or a runtime. None of them outlives it. */
class Group(val token: CancelToken, val isScope: Boolean, /** Those around the scope. */ val handlers: HandlerNode? = null) {
    private var live = 0
    private val changed = WaitQueue()
    /** The latest last. A set, as there may be many and they end in any order. */
    private val actors = LinkedHashSet<ActorCell>()
    private var closed = false
    var failure: Exit? = null
        private set

    /** Runs [run] in a new fiber. Its panic goes to [unheard] if another failure came first, as only that one counts. */
    fun fork(unheard: (Panic) -> Unit, run: (CancelToken) -> Any?): TaskV {
        ensureRoom(REGION_ROOM)
        val task = TaskV(this, CancelToken(token))
        locked { live++ }
        launch(null) {
            var value: Any? = null
            var exit: Exit? = null
            try {
                value = run(task.token)
            } catch (t: Throwable) {
                exit = toExit(t)
            }
            if (exit is Killed) return@launch
            task.token.close()
            // Before the task is done, as nobody waits for this fiber after that.
            if (exit != null && exit !is Unwind && !locked { fail(exit) } && exit is Panic) unheard(exit)
            locked {
                task.done = true
                task.value = value
                task.exit = exit
                live--
                changed.signalAll()
                task.waiters.signalAll()
            }
        }
        return task
    }

    /** Whether [exit] is the first failure, which cancels the others. */
    internal fun fail(exit: Exit): Boolean {
        if (failure != null) return false
        failure = exit
        token.cancel()
        return true
    }

    fun join(task: TaskV, by: CancelToken, pos: Pos): Exit? {
        if (locked { task.group.closed }) throw Panic("this Task has escaped the scope that created it", pos)
        by.await(task.waiters) { if (task.done) Unit else null }
        return task.exit
    }

    /** Whether all of its tasks have ended. */
    fun isIdle() = locked { live == 0 }

    fun joinAll() {
        token.await(changed) { if (live == 0) Unit else null }
    }

    fun close() {
        if (isScope) awaitUncancellable(changed) { live == 0 }
        while (true) {
            val last = locked {
                if (actors.isEmpty()) {
                    closed = true
                    null
                } else actors.getLast() // Kotlin's `last` would go through all of them
            } ?: break
            last.stop()
        }
        token.close()
    }

    internal fun add(a: ActorCell) {
        if (!tryAdd(a)) throw Unwind()
    }

    internal fun tryAdd(a: ActorCell): Boolean = locked { !closed && actors.add(a) }

    internal fun remove(a: ActorCell) = locked { actors -= a }
}

// ---- Actors ----

/** Builds the messages that the runtime itself sends; the constructors come from the prelude. */
interface SystemMessages {
    fun down(reason: Any?): Any?
    val restarted: Any?
    fun childDown(ref: ActorCell, incarnation: Long, reason: Any?): Any?
    val nodeLost: Any?
    val normal: Any?
    val stopped: Any?
    fun failed(exit: Exit): Any?
    fun crashed(text: String): Any?
    fun report(name: String, exit: Exit)
    fun report(problem: String)

    /** The program's constructor of that name and type, if it has one. */
    fun constructor(type: String, name: String): Ctor?

    /** The program's entry of that name, if it has one. */
    fun entry(name: String): EntryV?
}

/** How many messages a mailbox holds, and what becomes of others. The names are those of the constructors of `OnFull`. */
class Bound(val capacity: Long, val onFull: OnFull)
enum class OnFull(val ctor: String) { BLOCK("Block"), DROP_NEWEST("DropNewest"), DROP_OLDEST("DropOldest") }

/**
 * An actor's address and mailbox; this is what a `Ref` is. It outlives any one run ("incarnation") of the
 * body, so a supervised actor keeps its reference and queued messages across restarts.
 */
class ActorCell(
    val name: String, private val owner: Group?, private val supervisor: ActorCell?, private val sys: SystemMessages,
    val node: ClusterNode? = null, val bound: Bound? = null,
) {
    /** The mailbox if it has no limit. It works without the [runtimeLock], which all actors share. */
    private val open = if (bound == null) ConcurrentLinkedQueue<Any>() else null

    /** The mailbox if it is [bound]. */
    private val mailbox = ArrayDeque<Any?>(0)

    /** How many [Counted] messages are in the [mailbox]. */
    private var held = 0L

    /** Those for which there was no room, in the order in which they get in. Empty unless the mailbox is full. */
    private val waiting = ArrayDeque<Waiting>()
    private val arrived = WaitQueue()
    private val ended = WaitQueue()
    private val watchers = LinkedHashSet<Watcher>()
    private val closing = LinkedHashSet<OnClose>()
    private var token: CancelToken? = null
    private var running = false
    private var halting = false

    @Volatile
    private var closed = false
    private var reason: Any? = null

    @Volatile
    var incarnation = 0L
        private set

    private class Box(val msg: Any?)

    /** Hears of what happens to an actor until [cancel] is called. A crash that only [quiet] ones see is still reported. */
    inner class Watcher(val quiet: Boolean, val tell: (event: Any?, last: Boolean) -> Unit) {
        fun cancel(): Unit = locked { watchers -= this }
    }

    /** Runs when the actor ends, unless [cancel] is called before that. */
    inner class OnClose(val run: () -> Unit) {
        fun cancel(): Unit = locked { closing -= this }
    }

    /** A mailbox entry that becomes a message when it is received, so Korvai code runs in the receiver. */
    class Event(val event: Any?, val toMessage: Any?)

    /** A message that takes up room in a bounded mailbox. */
    private class Counted(val msg: Any?)

    /** A message that is not in the mailbox yet. [onDone] is called once it got in, was dropped, or the actor has ended. */
    class Waiting(val msg: Any?, private val onDone: () -> Unit) {
        val changed = WaitQueue()
        var done = false
            private set

        fun done() {
            done = true
            onDone()
            changed.signalAll()
        }
    }

    /** For what the runtime sends, which is never held up. */
    fun send(msg: Any?) = locked { if (open != null) put(open, msg) else if (!closed) add(msg) }

    private fun add(msg: Any?) {
        mailbox.addLast(msg)
        arrived.signalAll()
    }

    /** Needs [LOCK_ROOM], or a worker that owes the wake-up. */
    private fun put(open: ConcurrentLinkedQueue<Any>, msg: Any?) {
        if (closed) return
        open.add(msg ?: NULL)
        // Who starts to wait says so before it looks into the mailbox for the last time, so one of the two sees the other.
        if (arrived.busy) wake()
        // It may have been closed, and emptied, in between.
        if (closed) open.clear()
    }

    internal fun wake() = locked { arrived.signalAll() }

    /**
     * Sends an actor's message without the [runtimeLock] if the mailbox has no limit; false means that it has one. An
     * overflow of the stack can come at any point in here, and then [w] still knows whom to wake.
     */
    fun tell(msg: Any?, w: Worker): Boolean {
        if (open == null) return false
        // If there is no stack for that, there is none for this message either, and the other is still owed.
        w.owed?.let {
            it.wake()
            w.owed = null
        }
        w.owed = this
        put(open, msg)
        w.owed = null
        return true
    }

    /** Sends an actor's message without waiting. If it has to wait for room, the result says when it is [Waiting.done]. */
    fun post(msg: Any?, onDone: () -> Unit = {}): Waiting? = locked {
        when {
            closed -> Unit
            open != null -> put(open, msg)
            bound == null -> Unit
            held < bound.capacity -> count(msg)
            bound.onFull == OnFull.BLOCK -> return Waiting(msg, onDone).also(waiting::addLast)
            bound.onFull == OnFull.DROP_OLDEST -> {
                mailbox.removeAt(mailbox.indexOfFirst { it is Counted })
                held--
                count(msg)
            }
        }
        onDone()
        null
    }

    private fun count(msg: Any?) {
        held++
        add(Counted(msg))
    }

    /** Sends an actor's message and waits for room if it has to. False means that it was not sent in time. */
    fun send(msg: Any?, by: CancelToken, timeoutNanos: Long?): Boolean {
        val w = post(msg) ?: return true
        try {
            by.await(w.changed, timeoutNanos) { if (w.done) Unit else null }
        } finally {
            locked { if (!w.done) waiting -= w }
        }
        return w.done
    }

    /** Whether no message waits to be received. */
    internal fun isEmpty() = open?.isEmpty() ?: locked { mailbox.isEmpty() }

    /** Whether a sender would have to wait. */
    fun isFull() = bound?.onFull == OnFull.BLOCK && locked { !closed && held >= bound.capacity }

    private fun poll(): Box? {
        if (open != null) return open.poll()?.let { Box(unmask(it)) }
        return if (mailbox.isEmpty()) null else Box(take())
    }

    private fun unmask(m: Any) = if (m === NULL) null else m

    private fun take(): Any? {
        val m = mailbox.removeFirst()
        if (m !is Counted) return m
        held--
        waiting.removeFirstOrNull()?.let {
            count(it.msg)
            it.done()
        }
        return m.msg
    }

    /** Its number on its [node], once another node has heard of it. */
    internal var id: Long? = null

    /**
     * Lets others run before this thread waits, as one of them may be about to send. Then it need not be woken, which
     * takes several times longer, most of all if it has to go through another thread of the operating system.
     */
    private fun pollAgain(open: ConcurrentLinkedQueue<Any>, by: CancelToken): Any? {
        // In a simulation only the schedule decides who runs.
        if (Worker.current.sim != null) return null
        // Yielding suspends the thread as waiting does.
        ensureRoom(LOCK_ROOM)
        // That took long enough for another processor to have sent something.
        open.poll()?.let { return it }
        val start = if (isNative) System.nanoTime() else 0
        do {
            repeat(YIELDS) {
                Thread.yield()
                by.check()
                open.poll()?.let { return it }
            }
        } while (isNative && System.nanoTime() - start < PATIENCE)
        return null
    }

    /**
     * Calls [onMessage] with a message that is there already, or comes while others run, and says whether there was one.
     * Only for a mailbox without a limit.
     */
    fun receiveSoon(by: CancelToken, onMessage: (Any?) -> Unit): Boolean {
        by.check()
        val m = open!!.poll() ?: pollAgain(open, by) ?: return false
        onMessage(unmask(m))
        return true
    }

    /** Null means the timeout passed. */
    fun receive(by: CancelToken, timeoutNanos: Long?, onTimeout: () -> Any?, onMessage: (Any?) -> Any?): Any? {
        if (open != null) {
            by.check()
            (open.poll() ?: pollAgain(open, by))?.let { return onMessage(unmask(it)) }
        }
        val box = by.await(arrived, timeoutNanos, poll = ::poll)
        return if (box == null) onTimeout() else onMessage(box.msg)
    }

    /** Calls [tell] with each event about this actor and whether it is the last. */
    fun watchedBy(quiet: Boolean = false, tell: (Any?, Boolean) -> Unit): Watcher = locked {
        Watcher(quiet, tell).also { if (closed) tell(sys.down(reason), true) else watchers += it }
    }

    /** Sends the events about this actor to [by] for as long as both are there. Neither keeps the other in memory. */
    fun watchedBy(by: ActorCell, toMessage: Any?, quiet: Boolean = false): Unit = locked {
        if (by.closed) return
        var end: OnClose? = null
        val w = watchedBy(quiet) { event, last ->
            by.send(Event(event, toMessage))
            if (last) end?.cancel()
        }
        if (!closed) end = by.onClose(w::cancel)
    }

    fun onClose(run: () -> Unit): OnClose = locked {
        OnClose(run).also { if (closed) run() else closing += it }
    }

    fun start(body: (CancelToken) -> Unit) {
        val t = CancelToken(null)
        locked {
            check(!running && !closed) { "actor $name cannot be started now" }
            token = t
            running = true
            halting = false
            if (++incarnation > 1) watchers.toList().forEach { it.tell(sys.restarted, false) }
            else if (node != null) node.running++
        }
        launch(name, node) {
            val exit = try {
                body(t)
                null
            } catch (e: Throwable) {
                toExit(e)
            }
            ended(exit)
        }
    }

    private fun ended(exit: Exit?) {
        val why = when (exit) {
            null -> sys.normal
            is Killed -> return
            is Unwind -> sys.stopped
            else -> sys.failed(exit)
        }
        val unseen = locked {
            running = false
            ended.signalAll()
            when {
                // Nobody asks why it ended, but a crash is a bug all the same.
                halting -> true
                supervisor != null -> {
                    supervisor.send(sys.childDown(this, incarnation, why))
                    false
                }
                else -> watchers.all { it.quiet }.also { close(why) }
            }
        }
        if (unseen && exit != null && exit !is Unwind) sys.report(name, exit)
    }

    /** Ends the current incarnation, `finally` blocks included, and keeps the mailbox. */
    fun halt() {
        locked {
            halting = true
            token?.cancel()
        }
        awaitUncancellable(ended) { !running }
    }

    fun stop() {
        halt()
        close(sys.stopped)
    }

    /** Closes the mailbox for good and tells the watchers. */
    fun close(why: Any?) = locked {
        if (!closed) {
            closed = true
            reason = why
            if (node != null && incarnation > 0) node.running--
            open?.clear()
            mailbox.clear()
            waiting.forEach { it.done() }
            waiting.clear()
            val (told, last) = watchers.toList() to closing.toList()
            watchers.clear()
            closing.clear()
            told.forEach { it.tell(sys.down(why), true) }
            last.forEach { it.run() }
        }
        owner?.remove(this)
    }

    private companion object {
        /** How often others may run before a thread waits. On a JVM more than this made some programs slower. */
        const val YIELDS = 4

        /**
         * An executable goes on with that for so many nanoseconds, as it gets through its turns long before most answers
         * come. This is a time and not a number of turns, as how long those take changes with all the code around them.
         * 3,000 were too few for an `ask` on 4 cores.
         */
        const val PATIENCE = 10_000L

        /** Stands for null, which the queue does not take. */
        val NULL = Any()

        // Its class is loaded and linked here, as an overflow in the middle of that would break it for good.
        init {
            ConcurrentLinkedQueue<Any>().run {
                add(NULL)
                poll()
                clear()
            }
        }
    }
}

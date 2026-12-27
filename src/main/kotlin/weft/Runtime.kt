package weft

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

// ---- Control flow out of a computation ----

sealed class Exit(message: String?) : RuntimeException(message, null, false, false)

/** The computation was cancelled or its handler discarded it. Only `finally` blocks see this. */
class Unwind : Exit(null)

/** `fail(error)` that no handler in the fiber caught; it ends the fiber. */
class Failure(val error: Any?) : Exit(null)

/** A bug in the program, such as a failed match. Handlers cannot catch it; supervisors see it. */
class Panic(val msg: String, val pos: Pos?) : Exit(msg) {
    fun text() = if (pos == null) msg else "$msg (at $pos)"
}

/** The simulated machine this ran on is gone, so not even `finally` blocks run. */
class Killed : Exit(null)

fun toExit(t: Throwable, pos: Pos? = null): Exit = when (t) {
    is Exit -> t
    is StackOverflowError -> Panic("stack overflow", pos)
    else -> Panic("internal error: $t", pos)
}

// ---- Cancellation and blocking ----

/** Guards all fiber and actor state. Never held while Weft code runs. */
val runtimeLock = ReentrantLock()

/**
 * Cancels a region of one fiber (its whole body, a `scope` or a handled computation) and everything
 * nested in it. Cancellation is seen at the next effect operation, including one already blocked.
 */
class CancelToken(private val parent: CancelToken?) {
    private val wake = runtimeLock.newCondition()
    private val children = LinkedHashSet<CancelToken>()

    /** The simulated thread blocked in [await], if any. */
    internal var strand: Strand? = null

    @Volatile
    var cancelled = false
        private set

    init {
        if (parent != null) runtimeLock.withLock {
            parent.children += this
            cancelled = parent.cancelled
        }
    }

    fun cancel(): Unit = runtimeLock.withLock {
        cancelled = true
        signal()
        children.forEach { it.cancel() }
    }

    fun close() {
        if (parent != null) runtimeLock.withLock { parent.children -= this }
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
        val sim = Simulation.current
        return if (sim == null || outside) awaitLive(on, timeoutNanos, poll) else sim.await(this, on, timeoutNanos, handOff, poll)
    }

    private fun <A : Any> awaitLive(on: WaitQueue, timeoutNanos: Long?, poll: () -> A?): A? = runtimeLock.withLock {
        val deadline = timeoutNanos?.let { System.nanoTime() + it }
        on.waiting += this
        try {
            while (true) {
                check()
                poll()?.let { return it }
                if (deadline == null) wake.await()
                else {
                    val left = deadline - System.nanoTime()
                    if (left <= 0) return null
                    wake.awaitNanos(left)
                }
            }
            @Suppress("UNREACHABLE_CODE")
            null
        } finally {
            on.waiting -= this
        }
    }

    internal fun signal() {
        wake.signalAll()
        strand?.let { it.sim.wake(it) }
    }
}

class WaitQueue {
    internal val waiting = ArrayList<CancelToken>()
    fun signalAll() = waiting.forEach { it.signal() }
}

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
    val masked: Boolean = false,
    val node: ClusterNode? = null,
) {
    fun masked() = if (masked) this else copy(token = CancelToken(null), masked = true)
}

/** The enclosing handlers, innermost first. Past the end are the default handlers of `main`. */
sealed class HandlerNode {
    @Volatile
    var next: HandlerNode? = null
}

/** The edge of a fiber or actor: a `fail` that gets here ends it instead of reaching the parent's handlers. */
class FiberBoundary(outer: HandlerNode?) : HandlerNode() {
    init {
        next = outer
    }
}

// ---- Handlers ----

/**
 * An installed `handle ... with`; [ctx] is where it was installed. The handled body runs on its own virtual
 * thread and sends operations to the thread that called `handle`, which runs the clauses one at a time.
 *
 * A tail-resumptive clause runs in the performing fiber instead, so one that blocks holds up nobody else.
 * The exception is a handler that assigns a captured `var`: two fibers could then race on it.
 */
class Handler(val source: Handle, val env: Env?, val bodyToken: CancelToken, val ctx: Ctx) : HandlerNode() {
    sealed interface Event

    /** An event whose sender waits for an answer. */
    sealed class Request : Event {
        private val answered = WaitQueue()
        private var done = false
        private var value: Any? = null
        private var exit: Exit? = null

        protected fun answer(v: Any?, e: Exit?) = runtimeLock.withLock {
            if (!done) {
                done = true
                value = v
                exit = e
                answered.signalAll()
            }
        }

        fun abort(e: Exit = Unwind()) = answer(null, e)

        /** [handler] always answers in the end, so cancellation does not interrupt this. */
        fun await(handler: Handler): Any? {
            CancelToken(null).await(answered, handOff = true, outside = handler.home !== Simulation.current) { if (done) Unit else null }
            exit?.let { throw it }
            return value
        }
    }
    class Op(val op: OpDecl, val args: List<Any?>, val masked: Boolean) : Request() {
        fun resume(v: Any?) = answer(v, null)
    }

    /** A clause that ran in the performing fiber failed, which ends the whole `handle`. */
    class Raise(val exit: Exit) : Request()
    class Done(val value: Any?) : Event
    class Threw(val exit: Exit) : Event

    internal val home = Simulation.current
    private val events = ArrayDeque<Event>()
    private val arrived = WaitQueue()

    @Volatile
    var finished = false
        private set

    init {
        next = ctx.handlers
    }

    fun send(e: Event) = runtimeLock.withLock {
        if (finished && e is Request) e.abort(exited()) else {
            events.addLast(e)
            arrived.signalAll()
        }
    }

    fun take(): Event {
        val e = CancelToken(null).await(arrived, handOff = true) { events.removeFirstOrNull() }!!
        if (e !is Request) runtimeLock.withLock {
            finished = true
            events.forEach { (it as? Request)?.abort(exited()) }
        }
        return e
    }

    fun exited() = Panic("the handler for ${source.effect} has already returned", null)
}

class Resumption(val handler: Handler, val op: Handler.Op) {
    private val called = java.util.concurrent.atomic.AtomicBoolean()

    @Volatile
    var clauseDone = false
    val used get() = called.get()

    fun use(pos: Pos) {
        if (clauseDone && !used) throw Panic("resume was called after its handler clause returned", pos)
        if (!called.compareAndSet(false, true)) throw Panic("resume was called twice", pos)
    }
}

// ---- Fibers ----

class TaskV(val group: Group, val token: CancelToken) {
    var done = false
    var value: Any? = null
    var exit: Exit? = null
    val waiters = WaitQueue()
}

/** Owns the tasks and actors started in a `scope`, an actor body or a runtime. None of them outlives it. */
class Group(val token: CancelToken, val isScope: Boolean) {
    private var live = 0
    private val changed = WaitQueue()
    private val actors = ArrayList<ActorCell>()
    private var closed = false
    var failure: Exit? = null
        private set

    fun fork(run: (CancelToken) -> Any?): TaskV {
        val task = TaskV(this, CancelToken(token))
        runtimeLock.withLock { live++ }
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
            runtimeLock.withLock {
                task.done = true
                task.value = value
                task.exit = exit
                if (exit != null && exit !is Unwind && failure == null) {
                    failure = exit
                    token.cancel()
                }
                live--
                changed.signalAll()
                task.waiters.signalAll()
            }
        }
        return task
    }

    fun join(task: TaskV, by: CancelToken, pos: Pos): Exit? {
        if (runtimeLock.withLock { task.group.closed }) throw Panic("this Task has escaped the scope that created it", pos)
        by.await(task.waiters) { if (task.done) Unit else null }
        return task.exit
    }

    fun joinAll() {
        token.await(changed) { if (live == 0) Unit else null }
    }

    fun close() {
        if (isScope) awaitUncancellable(changed) { live == 0 }
        while (true) {
            val last = runtimeLock.withLock {
                if (actors.isEmpty()) closed = true
                actors.lastOrNull()
            } ?: break
            last.stop()
        }
        token.close()
    }

    internal fun add(a: ActorCell) = runtimeLock.withLock {
        if (closed) throw Unwind()
        actors += a
    }

    internal fun remove(a: ActorCell) = runtimeLock.withLock { actors -= a }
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
    fun report(name: String, exit: Exit)
}

/**
 * An actor's address and mailbox; this is what a `Ref` is. It outlives any one run ("incarnation") of the
 * body, so a supervised actor keeps its reference and queued messages across restarts.
 */
class ActorCell(
    val name: String, private val owner: Group?, private val supervisor: ActorCell?, private val sys: SystemMessages,
    val node: ClusterNode? = null,
) {
    private val mailbox = ArrayDeque<Any?>()
    private val arrived = WaitQueue()
    private val ended = WaitQueue()
    private val watchers = ArrayList<(Any?, Boolean) -> Unit>()
    private val closing = ArrayList<() -> Unit>()
    private var token: CancelToken? = null
    private var running = false
    private var halting = false
    private var closed = false
    private var reason: Any? = null

    @Volatile
    var incarnation = 0L
        private set

    private class Box(val msg: Any?)

    /** A mailbox entry that becomes a message when it is received, so Weft code runs in the receiver. */
    class Event(val event: Any?, val toMessage: Any?)

    fun send(msg: Any?) = runtimeLock.withLock {
        if (!closed) {
            mailbox.addLast(msg)
            arrived.signalAll()
        }
    }

    /** Null means the timeout passed. */
    fun receive(by: CancelToken, timeoutNanos: Long?, onTimeout: () -> Any?, onMessage: (Any?) -> Any?): Any? {
        val box = by.await(arrived, timeoutNanos) { if (mailbox.isEmpty()) null else Box(mailbox.removeFirst()) }
        return if (box == null) onTimeout() else onMessage(box.msg)
    }

    /** Calls [tell] with each event about this actor and whether it is the last. */
    fun watchedBy(tell: (Any?, Boolean) -> Unit): Unit = runtimeLock.withLock {
        if (closed) tell(sys.down(reason), true) else watchers += tell
    }

    fun onClose(run: () -> Unit): Unit = runtimeLock.withLock {
        if (closed) run() else closing += run
    }

    fun start(body: (CancelToken) -> Unit) {
        val t = CancelToken(null)
        runtimeLock.withLock {
            check(!running && !closed) { "actor $name cannot be started now" }
            token = t
            running = true
            halting = false
            if (++incarnation > 1) watchers.forEach { it(sys.restarted, false) }
        }
        launch(name) {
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
        val unseen = runtimeLock.withLock {
            running = false
            ended.signalAll()
            when {
                halting -> false
                supervisor != null -> {
                    supervisor.send(sys.childDown(this, incarnation, why))
                    false
                }
                else -> watchers.isEmpty().also { close(why) }
            }
        }
        if (unseen && exit != null && exit !is Unwind) sys.report(name, exit)
    }

    /** Ends the current incarnation, `finally` blocks included, and keeps the mailbox. */
    fun halt() {
        runtimeLock.withLock {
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
    fun close(why: Any?) = runtimeLock.withLock {
        if (!closed) {
            closed = true
            reason = why
            mailbox.clear()
            watchers.forEach { it(sys.down(why), true) }
            watchers.clear()
            closing.forEach { it() }
            closing.clear()
        }
        owner?.remove(this)
    }
}

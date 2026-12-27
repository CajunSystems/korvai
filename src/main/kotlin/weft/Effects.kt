package weft

import kotlin.concurrent.withLock

// ---- Threads ----

/** What one thread is doing. A fiber or actor has a thread of its own, and with it a worker. */
class Worker private constructor() {
    val sim = Simulation.current

    /** The handlers whose bodies this thread is inside of and that it has to serve, innermost first. */
    internal var handlers: Handler? = null

    /** Where this thread is blocked, if it is. */
    @Volatile
    internal var waiting: CancelToken? = null

    internal inline fun <A> waitAs(token: CancelToken, block: () -> A): A {
        waiting = token
        try {
            return block()
        } finally {
            waiting = null
        }
    }

    /** A handler of this thread that other fibers want something from. */
    internal fun pending(): Handler? {
        var h = handlers
        while (h != null) {
            if (h.wanted) return h
            h = h.outer
        }
        return null
    }

    companion object {
        private val local = ThreadLocal.withInitial { Worker() }
        val current: Worker get() = local.get()
    }
}

// ---- Handlers ----

/**
 * One clause of a handler, for operation [op]. Its function takes the operation's arguments. One that is not
 * [tailResumptive] takes `resume` after them; one that is returns what it resumes with.
 */
class ClauseDef(
    val op: Op,
    /** Every path ends in `resume(x)` or a failure, and `resume` is used in no other way. */
    val tailResumptive: Boolean,
    /** Calls nothing that could block or perform an effect. */
    val simple: Boolean,
    val pos: Pos,
)

/** A `handle ... with` as written. [clauses] are in the order of the effect's operations. */
class HandlerDef(
    val effect: EffectTag,
    /** A clause assigns a `var` from outside itself, so clauses must not overlap when the body forks. */
    val serial: Boolean,
    /** `resume` is only ever called by the thread that runs the clause. */
    val local: Boolean,
    val clauses: Array<ClauseDef>,
)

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

/**
 * An installed handler; [ctx] is where it was installed. Clauses run one at a time on the thread that called `handle`,
 * its *owner*. The handled body is a [Coroutine] of that same thread, which an operation suspends. Other fibers the
 * body started put their operations in a queue, which the owner serves whenever the body performs or waits.
 *
 * If `resume` might be called by another thread, the body cannot be a coroutine and gets a thread of its own.
 *
 * Tail-resumptive clauses are plain calls in the performing fiber instead, unless they have to be [HandlerDef.serial].
 */
class Handler(
    val def: HandlerDef, private val clauses: Array<Fn>, private val ret: Fn?, val ctx: Ctx, private val pos: Pos,
) : HandlerNode() {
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

        fun result(): Any? {
            check(done) { "a handled computation went on without an answer" }
            exit?.let { throw it }
            return value
        }

        /** [handler] always answers in the end, so cancellation does not interrupt this. */
        fun await(handler: Handler): Any? {
            CancelToken(null).await(answered, handOff = true, outside = handler.owner.sim !== Simulation.current) { if (done) Unit else null }
            return result()
        }
    }
    class Perform(val op: Op, val args: Array<Any?>, val masked: Boolean) : Request() {
        fun resume(v: Any?) = answer(v, null)
    }

    /** A clause that ran in the performing fiber failed, which ends the whole `handle`. */
    class Raise(val exit: Exit) : Request()
    class Done(val value: Any?) : Event
    class Threw(val exit: Exit) : Event

    val owner = ctx.worker
    private val bodyToken = CancelToken(ctx.token)
    private var coroutine: Coroutine? = null
    private val events = ArrayDeque<Event>()
    private val arrived = WaitQueue()

    /** What the coroutine suspended or ended with. */
    private var mine: Event? = null

    /** The handler that was mounted on the owner when this one last was. */
    internal var outer: Handler? = null

    /** Other fibers wait in [events], and the owner may not know. */
    @Volatile
    internal var wanted = false

    @Volatile
    var finished = false
        private set

    init {
        next = ctx.handlers
    }

    fun handle(body: Fn): Any? {
        fun run(worker: Worker): Event = try {
            Done(call(body, ctx.copy(handlers = this, token = bodyToken, worker = worker), pos))
        } catch (t: Throwable) {
            Threw(toExit(t, pos))
        }
        if (def.local && Coroutine.AVAILABLE) coroutine = Coroutine { mine = run(owner) }
        else launchPart { send(run(Worker.current)) }
        try {
            return drive(ctx)
        } finally {
            bodyToken.close()
        }
    }

    // ---- From the body ----

    /** Whether [w] is the thread that serves this handler, and so may run its clauses at once. */
    private fun ownedBy(w: Worker) = w === owner && coroutine != null

    fun perform(op: Op, args: Array<Any?>, ctx: Ctx): Any? {
        val c = def.clauses[op.index]
        return if (c.tailResumptive && (!def.serial || c.simple && ownedBy(ctx.worker))) direct(c, args, ctx)
        else request(Perform(op, args, ctx.masked), ctx.worker)
    }

    private fun request(r: Request, w: Worker): Any? {
        if (!ownedBy(w)) {
            send(r)
            return r.await(this)
        }
        if (finished) throw exited()
        mine = r
        suspend()
        return r.result()
    }

    /** Leaves the body to the owner's [take], which comes back once it has dealt with what the body or others want. */
    internal fun suspend() {
        val inside = owner.handlers
        coroutine!!.suspend()
        owner.handlers = inside
    }

    /** Runs a tail-resumptive clause as a plain call in the performing fiber. */
    private fun direct(c: ClauseDef, args: Array<Any?>, ctx: Ctx): Any? {
        if (finished) throw exited()
        val inner = this.ctx.copy(
            handlers = next, token = ctx.token, masked = ctx.masked, ownsMailbox = ctx.ownsMailbox && this.ctx.ownsMailbox,
            worker = ctx.worker,
        )
        try {
            return force(clauses[c.op.index].enter(inner, args, c.pos), inner)
        } catch (t: Throwable) {
            val exit = toExit(t, c.pos)
            if (exit is Unwind || exit is Killed) throw exit
            // The clause belongs to the `handle` expression, so that is where its failure surfaces.
            return request(Raise(exit), ctx.worker)
        }
    }

    private fun send(e: Event) = runtimeLock.withLock {
        if (finished && e is Request) e.abort(exited()) else {
            events.addLast(e)
            arrived.signalAll()
            if (coroutine != null) {
                wanted = true
                owner.waiting?.signal()
            }
        }
    }

    private fun exited() = Panic("the handler for ${def.effect.name} has already returned", null)

    // ---- On the owner ----

    /** Lets the body run until something needs attention. All that the body asked for before must be answered. */
    private fun take(): Event {
        val c = coroutine
        val e = if (c == null) CancelToken(null).await(arrived, handOff = true) { events.removeFirstOrNull() }!!
        else runtimeLock.withLock { events.removeFirstOrNull().also { wanted = events.isNotEmpty() } } ?: resumeBody(c)
        if (e !is Request) runtimeLock.withLock {
            finished = true
            events.forEach { (it as? Request)?.abort(exited()) }
            events.clear()
            wanted = false
        }
        return e
    }

    private fun resumeBody(c: Coroutine): Event {
        while (true) {
            outer = owner.handlers
            owner.handlers = this
            c.run()
            owner.handlers = outer
            mine?.let {
                mine = null
                return it
            }
            // Suspended because of the queue.
            runtimeLock.withLock { events.removeFirstOrNull().also { wanted = events.isNotEmpty() } }?.let { return it }
        }
    }

    /** Runs clauses for the body's operations until it is over; returns the result of the `handle`. */
    internal fun drive(ctx: Ctx): Any? {
        while (true) when (val ev = take()) {
            is Done -> return if (ret == null) ev.value else call(ret, ev.value, ctx, pos)
            is Threw -> throw ev.exit
            is Raise -> {
                discard(ev, ctx)
                throw ev.exit
            }
            is Perform -> {
                val result = try {
                    clause(ev, Resumption(this, ev), ctx)
                } catch (t: Throwable) {
                    if (!finished) discard(ev, ctx)
                    throw t
                }
                if (result === RESUMED) continue
                if (!finished) discard(ev, ctx)
                return result
            }
        }
    }

    /** Runs one clause. A tail call of `resume` is made here, without growing the stack, and gives [RESUMED]. */
    private fun clause(ev: Perform, res: Resumption, ctx: Ctx): Any? {
        val c = def.clauses[ev.op.index]
        val fn = clauses[ev.op.index]
        val inner = if (ev.masked) ctx.masked() else ctx
        if (c.tailResumptive) {
            ev.resume(force(fn.enter(inner, ev.args, c.pos), inner))
            res.used = true
            return RESUMED
        }
        try {
            var r = fn.enter(inner, arrayOf(*ev.args, res), c.pos)
            while (r is TailCall) {
                if (r.fn === res) {
                    res.use(r.pos)
                    ev.resume(r.args[0])
                    return RESUMED
                }
                r = r.fn.enter(inner, r.args, r.pos)
            }
            return r
        } finally {
            res.clauseDone = true
        }
    }

    /** Unwinds a body whose continuation was dropped, still answering operations its `finally` blocks perform. */
    private fun discard(cause: Request, ctx: Ctx) {
        bodyToken.cancel()
        cause.abort() // no effect if it was already resumed
        while (!finished) {
            val ev = take() as? Request ?: return
            if (ev !is Perform || !ev.masked) {
                ev.abort()
                continue
            }
            val r = Resumption(this, ev)
            try {
                clause(ev, r, ctx)
            } catch (_: Exit) {
                // The body is already being discarded, so there is nobody to tell.
            }
            if (!r.used) ev.abort()
        }
    }

    private companion object {
        val RESUMED = Any()
    }
}

/** What `resume` is in a clause that is not tail-resumptive. */
class Resumption(private val handler: Handler, private val op: Handler.Perform) : Fn {
    private val called = java.util.concurrent.atomic.AtomicBoolean()

    @Volatile
    var clauseDone = false
    var used
        get() = called.get()
        set(v) = called.set(v)

    fun use(pos: Pos) {
        if (clauseDone && !used) throw Panic("resume was called after its handler clause returned", pos)
        if (!called.compareAndSet(false, true)) throw Panic("resume was called twice", pos)
    }

    override fun enter(ctx: Ctx, args: Array<Any?>, pos: Pos): Any? {
        use(pos)
        // From here on, effects the body performs that this handler does not catch go to the resumer's handlers.
        handler.next = ctx.handlers
        op.resume(args[0])
        return handler.drive(ctx)
    }
}

/** Performs an operation: the innermost handler of its effect decides what that means. */
fun perform(op: Op, args: Array<Any?>, ctx: Ctx, pos: Pos): Any? {
    val w = ctx.worker
    if (!op.isFail) w.sim?.point(op.name, pos)
    while (true) (w.pending() ?: break).suspend()
    ctx.token.check()
    var n = ctx.handlers
    while (n != null) {
        if (n is Handler && n.def.effect === op.effect) return n.perform(op, args, ctx)
        if (n is FiberBoundary && op.isFail) throw Failure(args[0])
        n = n.next
    }
    return ctx.natives.default(op, pos)(ctx, args, pos)
}

fun handle(def: HandlerDef, body: Fn, clauses: Array<Fn>, ret: Fn?, ctx: Ctx, pos: Pos): Any? =
    Handler(def, clauses, ret, ctx, pos).handle(body)

/** `try ... finally`: [cleanup] always runs, and cancellation does not interrupt it. */
fun tryFinally(body: Fn, cleanup: Fn, ctx: Ctx, pos: Pos): Any? {
    val v = try {
        call(body, ctx, pos)
    } catch (t: Throwable) {
        val exit = toExit(t, pos)
        if (exit is Killed) throw exit
        try {
            call(cleanup, ctx.masked(), pos)
        } catch (_: Exit) {
            // The first problem is the one worth reporting.
        }
        throw exit
    }
    call(cleanup, ctx.masked(), pos)
    return v
}

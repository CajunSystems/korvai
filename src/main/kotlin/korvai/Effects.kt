package korvai


// ---- Threads ----

/** What one thread is doing. A fiber or actor has a thread of its own, and with it a worker. */
class Worker private constructor() {
    val sim = Simulation.current

    /** How often this thread called `resume` in a way that takes stack, see [Resumption]. */
    internal var resumes = 0

    /** The handlers whose bodies this thread is inside of and that it has to serve, innermost first. */
    internal var handlers: Handler? = null

    /** Where this thread is blocked, if it is. */
    @Volatile
    internal var waiting: CancelToken? = null

    /** The actor that this thread sends to just now, or that still has to be woken because the stack overflowed then. */
    @JvmField
    internal var owed: ActorCell? = null

    /** Wakes the actor that is [owed] it, if there is enough stack here. Otherwise somebody further up the stack does. */
    internal fun settle() {
        val a = owed ?: return
        try {
            a.wake()
            owed = null
        } catch (_: StackOverflowError) {
        }
    }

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

    /** Gives other fibers what they want by now, for code that goes on for long without waiting. In a simulation they have to wait. */
    internal fun serve() {
        if (sim == null) while (true) (pending() ?: return).suspend()
    }

    /** Called before another thread gets to know the handlers that this one is inside of. */
    internal fun share() = generateSequence(handlers) { it.outer }.forEach { it.shared = true }

    /** Whether another thread may want something from this one. */
    internal val isShared get() = generateSequence(handlers) { it.outer }.any { it.shared }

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
    /** Goes on after `resume` returns. */
    val waits: Boolean,
    val pos: Pos,
)

/** A `handle ... with` as written. [clauses] are in the order of the effect's operations. */
class HandlerDef(
    val effect: EffectTag,
    /** A clause assigns a `var` from outside itself, or a function that it calls may, so clauses must not overlap when the body forks. */
    val serial: Boolean,
    /** `resume` is only ever called by the clause itself, not by functions or handled computations in it. */
    val local: Boolean,
    val clauses: Array<ClauseDef>,
)

/** The enclosing handlers, innermost first. Past the end are the default handlers of `main`. */
sealed class HandlerNode {
    @Volatile
    var next: HandlerNode? = null
}

/**
 * The edge of a fiber or runtime. If it [ends], a `fail` that gets here ends the fiber instead of reaching the parent's
 * handlers. If it has a [mailbox] or [inputs] of its own, `Actor` or `Gen` means that one, whatever handles it outside.
 */
class Boundary(outer: HandlerNode?, val ends: Boolean, val mailbox: Boolean, val inputs: Boolean = false) : HandlerNode() {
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

        protected fun answer(v: Any?, e: Exit?) = locked {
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

    /** Threads other than the owner may perform its operations. Only the owner uses this. */
    internal var shared = false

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

    private fun send(e: Event) = locked {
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

    // ---- On the owner, which has made sure of REGION_ROOM before it drives the body ----

    /** Lets the body run until something needs attention. All that the body asked for before must be answered. */
    private fun take(): Event {
        val c = coroutine
        val e = try {
            if (c == null) CancelToken(null).await(arrived, handOff = true) { events.removeFirstOrNull() }!!
            else nextEvent() ?: resumeBody(c)
        } catch (e: StackOverflowError) {
            // The owner's own, as the body turns its into a panic. Nobody will serve the body from here on.
            bodyToken.cancel()
            over()
            throw e
        }
        if (e !is Request) over()
        return e
    }

    /** What another fiber has asked for. */
    private fun nextEvent(): Event? = lockedInRoom { events.removeFirstOrNull().also { wanted = events.isNotEmpty() } }

    private fun over() = lockedInRoom {
        finished = true
        events.forEach { (it as? Request)?.abort(exited()) }
        events.clear()
        wanted = false
    }

    private fun resumeBody(c: Coroutine): Event {
        while (true) {
            outer = owner.handlers
            owner.handlers = this
            try {
                c.run()
            } finally {
                owner.handlers = outer
            }
            mine?.let {
                mine = null
                return it
            }
            // Suspended because of the queue.
            nextEvent()?.let { return it }
        }
    }

    /** Runs clauses for the body's operations until it is over; returns the result of the `handle`. */
    internal fun drive(ctx: Ctx, first: Event = take()): Any? {
        // Clauses that wait for `resume` to return, innermost last.
        val waiting = ArrayList<Waiting>()
        var ev = first
        while (true) {
            var result = runCatching {
                when (ev) {
                    is Done -> ev.value.let { if (ret == null) it else call(ret, it, ctx, pos) }
                    is Threw -> throw ev.exit
                    is Raise -> throw ev.exit
                    is Perform -> {
                        val p = ev
                        if (coroutine != null && def.clauses[p.op.index].waits) Waiting(p, ctx).also(waiting::add).proceed(null)
                        else clause(p, Resumption(this, p), ctx)
                    }
                }
            }
            while (true) {
                if (result.getOrNull() === RESUMED) {
                    if (waiting.lastOrNull()?.op === ev) waiting.removeLast()
                    break
                }
                if (result.getOrNull() === WAITS) {
                    (ev as Perform).resume(waiting.last().resumedWith)
                    break
                }
                // This is what the last `resume` returns, or the `handle` if there is none left.
                if (!finished) result = runCatching {
                    discard(ev as Request, ctx)
                    result.getOrThrow()
                }
                if (waiting.lastOrNull()?.op === ev) waiting.removeLast()
                val w = waiting.lastOrNull() ?: return result.getOrThrow()
                ev = w.op
                result = runCatching { w.proceed(result) }
            }
            ev = take()
        }
    }

    /**
     * A clause that goes on after `resume` returns. It is a coroutine too, so while it waits it is not on the stack:
     * a body can be resumed any number of times, and always from the same depth.
     */
    private inner class Waiting(val op: Perform, ctx: Ctx) {
        var resumedWith: Any? = null
        private var answer: Result<Any?>? = null
        private var result: Result<Any?>? = null
        private val self: Coroutine = Coroutine {
            val resume = Resumption(this@Handler, op) { v ->
                resumedWith = v
                suspendSelf()
                answer!!.getOrThrow()
            }
            result = runCatching { clause(op, resume, ctx) }
        }

        private fun suspendSelf() = self.suspend()

        /** Runs the clause until it is over or gives [WAITS]. [resumed] is what its `resume` returns. */
        fun proceed(resumed: Result<Any?>?): Any? {
            answer = resumed
            self.run()
            return result.let { if (it == null) WAITS else it.getOrThrow() }
        }
    }

    /** Runs one clause. A tail call of `resume` is made here, without growing the stack, and gives [RESUMED]. */
    private fun clause(ev: Perform, res: Resumption, ctx: Ctx): Any? {
        val c = def.clauses[ev.op.index]
        val fn = clauses[ev.op.index]
        val inner = if (ev.masked) ctx.masked() else ctx
        if (c.tailResumptive) {
            ev.resume(force(fn.enter(inner, ev.args, c.pos), inner))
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
            val ev = take()
            if (ev is Threw) unheard(ev.exit, ctx)
            if (ev !is Request) return
            if (ev is Perform && ev.masked) try {
                drive(ctx, ev)
            } catch (e: Exit) {
                unheard(e, ctx)
            } else ev.abort()
        }
    }

    /** The body is being discarded, so nobody waits for how it ends, but a crash is a bug. */
    private fun unheard(exit: Exit, ctx: Ctx) {
        if (exit is Panic) ctx.natives.report("the body of a handler that did not resume it crashed: ${Natives.describe(exit)}")
    }

    private companion object {
        val RESUMED = Any()
        val WAITS = Any()
    }
}

/** What `resume` is in a clause that is not tail-resumptive. [wait] makes a call that is not a tail call. */
class Resumption(
    private val handler: Handler, private val op: Handler.Perform, private val wait: ((Any?) -> Any?)? = null,
) : Fn {
    private val used = java.util.concurrent.atomic.AtomicBoolean()

    @Volatile
    var clauseDone = false

    fun use(pos: Pos) {
        if (clauseDone && !used.get()) throw Panic("resume was called after its handler clause returned", pos)
        if (!used.compareAndSet(false, true)) throw Panic("resume was called twice", pos)
    }

    override fun enter(ctx: Ctx, args: Array<Any?>, pos: Pos): Any? {
        if (wait == null) {
            ensureRoom(REGION_ROOM)
            // The body may resume again from inside of this, any number of times. Whenever a virtual thread stops, its frames
            // move to the heap and only the last few come back, but it does not stop if the body is quick enough to answer.
            if (++ctx.worker.resumes % RESUMES_ON_STACK == 0) Thread.yield()
        }
        use(pos)
        if (wait != null) return wait(args[0])
        // From here on, effects the body performs that this handler does not catch go to the resumer's handlers.
        ctx.worker.share()
        handler.next = ctx.handlers
        op.resume(args[0])
        return handler.drive(ctx)
    }

    private companion object {
        /** Some 1,000 fit in the JVM's default stack of 1 MB. */
        const val RESUMES_ON_STACK = 64
    }
}

/** Performs an operation: the innermost handler of its effect decides what that means. */
fun perform(op: Op, args: Array<Any?>, ctx: Ctx, pos: Pos): Any? {
    val w = ctx.worker
    if (!op.isFail && !op.isGen) w.sim?.point(op.name, pos)
    while (true) (w.pending() ?: break).suspend()
    ctx.token.check()
    var n = ctx.handlers
    while (n != null) {
        if (n is Handler && n.def.effect === op.effect) return n.perform(op, args, ctx)
        if (n is Boundary) {
            if (n.ends && op.isFail) throw Failure(args[0], pos)
            if (n.mailbox && op.isActor || n.inputs && op.isGen) break
        }
        n = n.next
    }
    return ctx.natives.default(op, pos)(ctx, args, pos)
}

fun handle(def: HandlerDef, body: Fn, clauses: Array<Fn>, ret: Fn?, ctx: Ctx, pos: Pos): Any? {
    ensureRoom(REGION_ROOM)
    return Handler(def, clauses, ret, ctx, pos).handle(body)
}

/** `try ... finally`: [cleanup] always runs, and cancellation does not interrupt it. */
fun tryFinally(body: Fn, cleanup: Fn, ctx: Ctx, pos: Pos): Any? {
    val v = try {
        call(body, ctx, pos)
    } catch (t: Throwable) {
        val exit = toExit(t, pos)
        if (exit is Killed) throw exit
        try {
            call(cleanup, ctx.masked(), pos)
        } catch (e: Exit) {
            // The first problem is the one that counts, but nobody else would hear of this one.
            if (e is Panic || e is Failure) ctx.natives.report("a 'finally' block crashed: ${Natives.describe(e)}")
        }
        throw exit
    }
    call(cleanup, ctx.masked(), pos)
    return v
}

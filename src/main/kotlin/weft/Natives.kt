package weft

import java.io.PrintStream
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toPersistentList

/** The outside world, replaceable in tests. */
class Host(val out: PrintStream = System.out, val err: PrintStream = System.err, private val readLine: () -> String? = ::readlnOrNull) {
    private val requests = LinkedBlockingQueue<(String?) -> Unit>()
    private val reader by lazy {
        // A blocking read cannot be interrupted, so it gets a thread of its own that cancellation can abandon.
        thread(isDaemon = true, name = "weft-stdin") { while (true) requests.take()(readLine()) }
    }

    fun requestLine(callback: (String?) -> Unit) {
        requests.put(callback)
        reader
    }
}

/** Default handlers, built-in functions and methods. The rest of the library is prelude.weft. */
class Natives(private val interp: Interpreter) : SystemMessages {
    private val prelude = interp.prelude
    private val random = SecureRandom()
    val failOp: OpDecl = prelude.effects.getValue("Fail").op("fail")!!

    // ---- System messages ----

    private fun data(ctor: String, vararg fields: Any?) = DataV(prelude.ctors.getValue(ctor), fields.toList())

    override fun down(ref: ActorCell, reason: Any?) = data("Down", ref, reason)
    override fun restarted(ref: ActorCell) = data("Restarted", ref)
    override fun childDown(ref: ActorCell, incarnation: Long, reason: Any?) = data("ChildDown", ref, incarnation, reason)
    override val normal get() = data("Normal")
    override val stopped get() = data("Stopped")
    override fun failed(exit: Exit) = data("Failed", if (exit is Failure) exit.error else data("Panic", (exit as Panic).text()))
    override fun report(name: String, exit: Exit) = interp.host.err.println("actor '$name' crashed: ${describe(exit)}")

    // ---- Runtimes and scopes ----

    /** Runs [body] in a fresh runtime on a virtual thread and waits for it. Throws what it throws. */
    fun root(body: (Ctx) -> Any?): Any? {
        var result: Any? = null
        var exit: Exit? = null
        Thread.startVirtualThread {
            try {
                val token = CancelToken(null)
                result = runtime(FiberBoundary(null), token, false, body)
            } catch (t: Throwable) {
                exit = toExit(t)
            }
        }.join()
        exit?.let { throw it }
        return result
    }

    private fun runtime(handlers: HandlerNode?, parent: CancelToken, masked: Boolean, body: (Ctx) -> Any?): Any? {
        val group = Group(CancelToken(parent), isScope = false)
        val cell = ActorCell("main", null, null, this)
        try {
            return body(Ctx(handlers, group.token, group, cell, true, masked))
        } finally {
            group.close()
            cell.close(normal)
        }
    }

    private fun scope(ctx: Ctx, body: Any?, pos: Pos): Any? {
        val group = Group(CancelToken(ctx.token), isScope = true)
        var result: Any? = null
        var exit: Exit? = null
        try {
            result = interp.call(body, emptyList(), ctx.copy(token = group.token, group = group), pos)
            group.joinAll()
        } catch (t: Throwable) {
            exit = toExit(t, pos)
            group.token.cancel()
        }
        group.close()
        ctx.token.check()
        val first = group.failure ?: exit ?: return result
        // A task's failure becomes the scope's own, so handlers around the scope get to see it.
        if (first is Failure) return interp.perform(failOp, listOf(first.error), ctx, pos)
        throw first
    }

    private fun startActor(cell: ActorCell, body: Any?, ctx: Ctx, pos: Pos) {
        val boundary = FiberBoundary(ctx.handlers)
        cell.start { token ->
            val group = Group(token, isScope = false)
            try {
                interp.call(body, emptyList(), Ctx(boundary, token, group, cell, true), pos)
            } finally {
                group.close()
            }
        }
    }

    private fun spawn(ctx: Ctx, name: String, body: Any?, supervisor: ActorCell?, pos: Pos): ActorCell {
        val cell = ActorCell(name, ctx.group, supervisor, this)
        ctx.group.add(cell)
        startActor(cell, body, ctx, pos)
        return cell
    }

    // ---- Default handlers ----

    private val defaults = HashMap<String, NativeFn>()

    private fun op(name: String, run: (Ctx, List<Any?>, Pos) -> Any?) {
        defaults[name] = NativeFn(name, null, run)
    }

    fun default(op: OpDecl, pos: Pos): NativeFn {
        val name = op.effect.name
        val known = if (prelude.effects[name] === op.effect) defaults["$name.${op.name}"] else null
        return known ?: throw Panic("no handler for effect $name (performing '${op.name}')", pos)
    }

    private fun some(v: Any?) = data("Some", v)
    private val none get() = data("None")

    private fun mailbox(ctx: Ctx, pos: Pos) = if (ctx.ownsMailbox) ctx.actor
    else throw Panic("a forked fiber cannot receive; only the actor's own body reads its mailbox", pos)

    init {
        op("Console.println") { _, a, pos ->
            interp.host.out.println(string(a[0], pos))
        }
        op("Console.readLine") { ctx, _, _ ->
            val inbox = ActorCell("stdin", null, null, this)
            interp.host.requestLine { inbox.send(it) }
            inbox.receive(ctx.token, null, { null }) { it ?: "" }
        }
        op("Fail.fail") { _, a, _ -> throw Failure(a[0]) }
        op("Clock.now") { _, _, _ -> DurationV(System.currentTimeMillis() * 1_000_000) }
        op("Clock.sleep") { ctx, a, pos ->
            ctx.token.await(WaitQueue(), duration(a[0], pos).nanos) { null }
            Unit
        }
        op("Random.nextInt") { _, a, pos ->
            val bound = int(a[0], pos)
            if (bound <= 0) throw Panic("the bound of nextInt must be positive", pos)
            random.nextLong(bound)
        }

        op("Fiber.fork") { ctx, a, pos ->
            if (!ctx.group.isScope) throw Panic("fork can only be used inside a scope", pos)
            val boundary = FiberBoundary(ctx.handlers)
            ctx.group.fork { token ->
                interp.call(a[0], emptyList(), ctx.copy(handlers = boundary, token = token, ownsMailbox = false, masked = false), pos)
            }
        }
        op("Fiber.join") { ctx, a, pos ->
            val t = task(a[0], pos)
            when (val exit = t.group.join(t, ctx.token, pos)) {
                null -> t.value
                is Unwind -> interp.perform(failOp, listOf(data("Cancelled")), ctx, pos)
                else -> throw Unwind() // the scope is being cancelled and re-raises the failure itself
            }
        }
        op("Fiber.cancel") { _, a, pos -> task(a[0], pos).token.cancel() }
        op("Fiber.yield") { _, _, _ -> Thread.yield() }

        op("Actor.receive") { ctx, _, pos -> mailbox(ctx, pos).receive(ctx.token, null, { null }) { it } }
        op("Actor.receiveWithin") { ctx, a, pos ->
            mailbox(ctx, pos).receive(ctx.token, duration(a[0], pos).nanos, { none }) { some(it) }
        }
        op("Actor.self") { ctx, _, _ -> ctx.actor }
        op("Actor.send") { _, a, pos -> ref(a[0], pos).send(a[1]) }
        op("Actor.spawn") { ctx, a, pos -> spawn(ctx, string(a[0], pos), a[1], null, pos) }
        op("Actor.watch") { ctx, a, pos ->
            ref(a[0], pos).watchedBy(ctx.actor)
            Unit
        }

        op("Supervision.startChild") { ctx, a, pos -> spawn(ctx, string(a[0], pos), a[1], ctx.actor, pos) }
        op("Supervision.haltChild") { _, a, pos -> ref(a[0], pos).halt() }
        op("Supervision.restartChild") { ctx, a, pos -> startActor(ref(a[0], pos), a[1], ctx, pos) }
        op("Supervision.releaseChild") { _, a, pos -> ref(a[0], pos).close(a[1]) }
        op("Supervision.incarnation") { _, a, pos -> ref(a[0], pos).incarnation }
    }

    // ---- Built-in functions ----

    val builtins: Map<String, Any?> = listOf(
        NativeFn("scope", 1) { ctx, a, pos -> scope(ctx, a[0], pos) },
        NativeFn("spawnTemp", 0) { _, _, _ -> ReplySlot(ActorCell("reply", null, null, this)) },
        NativeFn("emptyMap", 0) { _, _, _ -> persistentMapOf<Any?, Any?>() },
        NativeFn("assert", null) { _, a, pos ->
            if (a.size !in 1..2) throw Panic("assert takes a condition and an optional message", pos)
            if (a[0] !is Boolean) throw Panic("expected Boolean but found ${typeName(a[0])}", pos)
            if (a[0] == false) throw Panic("assertion failed" + if (a.size == 2) ": ${show(a[1])}" else "", pos)
        },
    ).associateBy { it.name } + ("Runtime" to RuntimeV)

    /** The one-message actor behind `ask`. */
    private class ReplySlot(val ref: ActorCell)

    // ---- Fields and methods ----

    fun field(v: Any?, name: String): Any? = when {
        v is DataV && v.ctor.isRecord -> v.ctor.params.indexOfFirst { it.name == name }.let { if (it < 0) null else v.fields[it] }
        v is ReplySlot && name == "ref" -> v.ref
        v === RuntimeV && name == "live" -> RuntimeStackV("live")
        else -> null
    }

    /** `value.name` with no argument list: a field, or a method of no arguments such as `1.second`. */
    fun member(v: Any?, name: String, ctx: Ctx, pos: Pos): Any? {
        field(v, name)?.let { return it }
        val m = method(v, name) ?: throw Panic("${typeName(v)} has no field or method '$name'", pos)
        if (m.arity != 1) throw Panic("'$name' needs arguments", pos)
        return m.run(ctx, listOf(v), pos)
    }

    fun method(v: Any?, name: String): NativeFn? = when (v) {
        is Long -> ints[name]
        is Double -> doubles[name]
        is String -> strings[name]
        is PersistentList<*> -> lists[name]
        is PersistentMap<*, *> -> maps[name]
        is ActorCell -> refs[name]
        is ReplySlot -> replies[name]
        is RuntimeStackV -> stacks[name]
        RuntimeV -> runtimes[name]
        else -> null
    } ?: if (name == "toString") toStringMethod else null

    private val toStringMethod = NativeFn("toString", 1) { _, a, _ -> show(a[0]) }

    private fun table(vararg fns: NativeFn) = fns.associateBy { it.name }

    /** [args] does not count the receiver, which is `a[0]`. */
    private fun m(name: String, args: Int, run: (Ctx, List<Any?>, Pos) -> Any?) = NativeFn(name, args + 1, run)

    private fun unit(name: String, nanos: Long) = m(name, 0) { _, a, pos ->
        try {
            DurationV(Math.multiplyExact(a[0] as Long, nanos))
        } catch (_: ArithmeticException) {
            throw Panic("duration out of range", pos)
        }
    }

    private val ints = table(
        unit("millis", 1_000_000), unit("second", 1_000_000_000), unit("seconds", 1_000_000_000),
        unit("minute", 60_000_000_000), unit("minutes", 60_000_000_000),
        m("toDouble", 0) { _, a, _ -> (a[0] as Long).toDouble() },
    )
    private val doubles = table(m("toInt", 0) { _, a, _ -> (a[0] as Double).toLong() })
    private val strings = table(
        m("size", 0) { _, a, _ -> (a[0] as String).length.toLong() },
        m("isEmpty", 0) { _, a, _ -> (a[0] as String).isEmpty() },
    )

    @Suppress("UNCHECKED_CAST")
    private fun Any?.items() = this as PersistentList<Any?>

    @Suppress("UNCHECKED_CAST")
    private fun Any?.entries() = this as PersistentMap<Any?, Any?>

    private val lists = table(
        m("size", 0) { _, a, _ -> a[0].items().size.toLong() },
        m("isEmpty", 0) { _, a, _ -> a[0].items().isEmpty() },
        m("reverse", 0) { _, a, _ -> a[0].items().reversed().toPersistentList() },
        m("first", 0) { _, a, _ -> a[0].items().let { if (it.isEmpty()) none else some(it[0]) } },
        m("drop", 1) { _, a, pos -> a[0].items().drop(int(a[1], pos).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()).toPersistentList() },
        m("append", 1) { _, a, _ -> a[0].items().add(a[1]) },
        m("map", 1) { ctx, a, pos -> a[0].items().map { interp.call(a[1], listOf(it), ctx, pos) }.toPersistentList() },
        m("filter", 1) { ctx, a, pos -> a[0].items().filter { bool(interp.call(a[1], listOf(it), ctx, pos), pos) }.toPersistentList() },
        m("forEach", 1) { ctx, a, pos -> a[0].items().forEach { interp.call(a[1], listOf(it), ctx, pos) } },
        m("fold", 2) { ctx, a, pos -> a[0].items().fold(a[1]) { acc, x -> interp.call(a[2], listOf(acc, x), ctx, pos) } },
        m("find", 1) { ctx, a, pos ->
            val i = a[0].items().indexOfFirst { bool(interp.call(a[1], listOf(it), ctx, pos), pos) }
            if (i < 0) none else some(a[0].items()[i])
        },
    )
    private val maps = table(
        m("size", 0) { _, a, _ -> a[0].entries().size.toLong() },
        m("put", 2) { _, a, _ -> a[0].entries().put(a[1], a[2]) },
        m("remove", 1) { _, a, _ -> a[0].entries().remove(a[1]) },
        m("get", 1) { _, a, _ -> a[0].entries().let { if (it.containsKey(a[1])) some(it[a[1]]) else none } },
        m("contains", 1) { _, a, _ -> a[0].entries().containsKey(a[1]) },
        m("keys", 0) { _, a, _ -> a[0].entries().keys.toPersistentList() },
        m("values", 0) { _, a, _ -> a[0].entries().values.toPersistentList() },
    )
    private val refs = table(m("narrow", 0) { _, a, _ -> a[0] }) // only the type changes
    private val replies = table(
        m("await", 1) { ctx, a, pos ->
            val cell = (a[0] as ReplySlot).ref
            ctx.token.check()
            cell.receive(ctx.token, duration(a[1], pos).nanos, {
                cell.close(stopped)
                interp.perform(failOp, listOf(data("Timeout")), ctx, pos)
            }) {
                cell.close(normal)
                it
            }
        },
    )
    private val stacks = table(
        m("run", 1) { ctx, a, pos -> runtime(ctx.handlers, ctx.token, ctx.masked) { interp.call(a[1], emptyList(), it, pos) } },
    )
    private val runtimes = table(
        NativeFn("deterministic", null) { _, _, pos -> throw Panic("Runtime.deterministic is not implemented yet (phase 3)", pos) },
        NativeFn("cluster", null) { _, _, pos -> throw Panic("Runtime.cluster is not implemented yet", pos) },
    )

    // ---- Checked casts ----

    private fun expected(what: String, v: Any?, pos: Pos): Nothing = throw Panic("expected $what but found ${typeName(v)}", pos)
    private fun string(v: Any?, pos: Pos) = v as? String ?: expected("String", v, pos)
    private fun int(v: Any?, pos: Pos) = v as? Long ?: expected("Int", v, pos)
    private fun bool(v: Any?, pos: Pos) = v as? Boolean ?: expected("Boolean", v, pos)
    private fun duration(v: Any?, pos: Pos) = v as? DurationV ?: expected("Duration", v, pos)
    private fun ref(v: Any?, pos: Pos) = v as? ActorCell ?: expected("Ref", v, pos)
    private fun task(v: Any?, pos: Pos) = v as? TaskV ?: expected("Task", v, pos)

    companion object {
        val NAMES = setOf("scope", "spawnTemp", "emptyMap", "assert", "Runtime")

        fun describe(exit: Exit) = when (exit) {
            is Failure -> "uncaught failure: ${show(exit.error, true)}"
            is Panic -> exit.text()
            is Unwind -> "cancelled"
        }
    }
}

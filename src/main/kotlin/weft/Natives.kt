package weft

import java.io.PrintStream
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toPersistentList

/** The outside world, replaceable in tests. */
class Host(
    val out: PrintStream = System.out, val err: PrintStream = System.err,
    /** The only seed for `forAllSeeds` to try, to replay a failure. */
    val seed: Long? = null,
    private val readLine: () -> String? = ::readlnOrNull,
) {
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

    override fun down(reason: Any?) = data("Down", reason)
    override val restarted get() = data("Restarted")
    override fun childDown(ref: ActorCell, incarnation: Long, reason: Any?) = data("ChildDown", ref, incarnation, reason)
    override val nodeLost get() = data("NodeLost")
    override val normal get() = data("Normal")
    override val stopped get() = data("Stopped")
    override fun failed(exit: Exit) = if (exit is Failure) data("Failed", exit.error) else data("Crashed", (exit as Panic).text())
    override fun report(name: String, exit: Exit) = interp.host.err.println("actor '$name' crashed: ${describe(exit)}")

    // ---- Runtimes and scopes ----

    /** Runs [body] in a fresh runtime on a virtual thread and waits for it. Throws what it throws. */
    fun root(body: (Ctx) -> Any?): Any? {
        var result: Any? = null
        var exit: Exit? = null
        Thread.startVirtualThread {
            try {
                val token = CancelToken(null)
                result = runtime(FiberBoundary(null), token, false, body = body)
            } catch (t: Throwable) {
                exit = toExit(t)
            }
        }.join()
        exit?.let { throw it }
        return result
    }

    private fun runtime(handlers: HandlerNode?, parent: CancelToken, masked: Boolean, node: ClusterNode? = null, body: (Ctx) -> Any?): Any? {
        val group = Group(CancelToken(parent), isScope = false)
        val cell = ActorCell("main", null, null, this, node)
        try {
            return body(Ctx(handlers, group.token, group, cell, true, masked, node))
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
                interp.call(body, emptyList(), Ctx(boundary, token, group, cell, true, node = ctx.node), pos)
            } finally {
                group.close()
            }
        }
    }

    private fun spawn(ctx: Ctx, name: String, body: Any?, supervisor: ActorCell?, pos: Pos): ActorCell {
        val cell = ActorCell(name, ctx.group, supervisor, this, ctx.node)
        ctx.group.add(cell)
        startActor(cell, body, ctx, pos)
        return cell
    }

    // ---- Default handlers ----

    private val defaults = HashMap<String, Native>()

    private fun op(name: String, run: Native) {
        defaults[name] = run
    }

    fun default(op: OpDecl, pos: Pos): Native {
        val name = op.effect.name
        val known = if (prelude.effects[name] === op.effect) defaults["$name.${op.name}"] else null
        return known ?: throw Panic("no handler for effect $name (performing '${op.name}')", pos)
    }

    private fun some(v: Any?) = data("Some", v)
    private val none get() = data("None")

    private fun mailbox(ctx: Ctx, pos: Pos) = if (ctx.ownsMailbox) ctx.actor
    else throw Panic("a forked fiber cannot receive; only the actor's own body reads its mailbox", pos)

    private fun join(ctx: Ctx, task: Any?, pos: Pos, onCancelled: () -> Any?): Any? {
        val t = task(task, pos)
        return when (t.group.join(t, ctx.token, pos)) {
            null -> t.value
            is Unwind -> onCancelled()
            else -> throw Unwind() // the scope is being cancelled and re-raises the failure itself
        }
    }

    private fun isRemote(c: ActorCell, ctx: Ctx) = ctx.node != null && c.node != null && c.node !== ctx.node
    private fun node(ctx: Ctx, pos: Pos) = ctx.node ?: throw Panic("this is not running in a cluster", pos)

    private fun message(m: Any?, ctx: Ctx, pos: Pos) =
        if (m is ActorCell.Event) interp.call(m.toMessage, listOf(m.event), ctx, pos) else m

    init {
        op("Console.println") { _, a, pos ->
            interp.host.out.println(string(a[0], pos))
        }
        op("Console.readLine") { ctx, _, pos ->
            if (Simulation.current != null) throw Panic("a deterministic run cannot read the terminal; handle Console", pos)
            val inbox = ActorCell("stdin", null, null, this)
            interp.host.requestLine { inbox.send(it) }
            inbox.receive(ctx.token, null, { null }) { it ?: "" }
        }
        op("Fail.fail") { _, a, _ -> throw Failure(a[0]) }
        op("Clock.now") { _, _, _ -> DurationV(Simulation.current?.now ?: (System.currentTimeMillis() * 1_000_000)) }
        op("Clock.sleep") { ctx, a, pos ->
            ctx.token.await(WaitQueue(), duration(a[0], pos).nanos) { null }
            Unit
        }
        op("Random.nextInt") { _, a, pos ->
            val bound = int(a[0], pos)
            if (bound <= 0) throw Panic("the bound of nextInt must be positive", pos)
            (Simulation.current?.random ?: random).nextLong(bound)
        }

        op("Fiber.fork") { ctx, a, pos ->
            if (!ctx.group.isScope) throw Panic("fork can only be used inside a scope", pos)
            val boundary = FiberBoundary(ctx.handlers)
            ctx.group.fork { token ->
                interp.call(a[0], emptyList(), ctx.copy(handlers = boundary, token = token, ownsMailbox = false, masked = false), pos)
            }
        }
        op("Fiber.join") { ctx, a, pos ->
            join(ctx, a[0], pos) { throw Panic("joined a task that was cancelled; use joinOption", pos) }
        }
        op("Fiber.joinOption") { ctx, a, pos ->
            var cancelled = false
            val v = join(ctx, a[0], pos) { cancelled = true }
            if (cancelled) none else some(v)
        }
        op("Fiber.cancel") { _, a, pos -> task(a[0], pos).token.cancel() }
        op("Fiber.yield") { _, _, _ -> if (Simulation.current == null) Thread.yield() }

        op("Actor.receive") { ctx, _, pos -> mailbox(ctx, pos).receive(ctx.token, null, { null }) { message(it, ctx, pos) } }
        op("Actor.receiveWithin") { ctx, a, pos ->
            mailbox(ctx, pos).receive(ctx.token, duration(a[0], pos).nanos, { none }) { some(message(it, ctx, pos)) }
        }
        op("Actor.self") { ctx, _, _ -> ctx.actor }
        op("Actors.send") { ctx, a, pos ->
            val to = ref(a[0], pos)
            if (isRemote(to, ctx)) ctx.node!!.send(to.node!!, Deliver(to, a[1])) else to.send(a[1])
        }
        op("Actors.spawn") { ctx, a, pos -> spawn(ctx, string(a[0], pos), a[1], null, pos) }
        op("Actor.watch") { ctx, a, pos ->
            val target = ref(a[0], pos)
            val me = ctx.actor
            if (isRemote(target, ctx)) ctx.node!!.watch(target, me, a[1])
            else target.watchedBy { event, _ -> me.send(ActorCell.Event(event, a[1])) }
        }

        op("Cluster.node") { ctx, _, pos -> nodeData(node(ctx, pos).name) }
        op("Cluster.nodes") { ctx, _, pos -> node(ctx, pos).reachable().map(::nodeData).toPersistentList() }
        op("Cluster.lookup") { ctx, a, pos -> node(ctx, pos).lookup(a[0] as ActorNameV, pos)?.let(::some) ?: none }
        op("Cluster.members") { ctx, a, pos -> node(ctx, pos).members(a[0] as ActorNameV).toPersistentList() }
        op("Cluster.register") { ctx, a, pos -> node(ctx, pos).register(a[0] as ActorNameV, ctx.actor, a[1], pos) }
        op("Cluster.joinGroup") { ctx, a, pos -> node(ctx, pos).join(a[0] as ActorNameV, ctx.actor) }

        op("Network.partition") { _, a, pos -> network(pos).partition(peer(a[0], pos), peer(a[1], pos)) }
        op("Network.heal") { _, a, pos -> network(pos).heal(peer(a[0], pos), peer(a[1], pos)) }
        op("Network.crash") { _, a, pos -> crash(peer(a[0], pos), pos) }

        op("Supervision.startChild") { ctx, a, pos -> spawn(ctx, string(a[0], pos), (a[1] as BootV).start, ctx.actor, pos) }
        op("Supervision.haltChild") { _, a, pos -> ref(a[0], pos).halt() }
        op("Supervision.restartChild") { ctx, a, pos -> startActor(ref(a[0], pos), (a[1] as BootV).start, ctx, pos) }
        op("Supervision.releaseChild") { _, a, pos -> ref(a[0], pos).close(a[1]) }
        op("Supervision.incarnation") { _, a, pos -> ref(a[0], pos).incarnation }
    }

    // ---- Extern functions of the prelude ----

    fun externVal(d: ValDecl): Any? = if (d.name == "Runtime") RuntimesV else error("extern val ${d.name} is not implemented")

    fun extern(d: FunDecl): Native = externs[d.fullName] ?: error("extern fun ${d.fullName} is not implemented")

    /** The mailbox behind `ask`, which holds one message. */
    private class ReplySlot(val ref: ActorCell)

    @Suppress("UNCHECKED_CAST")
    private fun list(v: Any?) = v as PersistentList<Any?>

    @Suppress("UNCHECKED_CAST")
    private fun map(v: Any?) = v as PersistentMap<Any?, Any?>

    private fun duration(nanos: Long): Native = { _, a, pos ->
        try {
            DurationV(Math.multiplyExact(int(a[0], pos), nanos))
        } catch (_: ArithmeticException) {
            throw Panic("duration out of range", pos)
        }
    }

    private val externs: Map<String, Native> = mapOf(
        "Any.toString" to { _, a, _ -> show(a[0]) },

        "Int.toDouble" to { _, a, pos -> int(a[0], pos).toDouble() },
        "Int.millis" to duration(1_000_000),
        "Int.second" to duration(1_000_000_000),
        "Int.seconds" to duration(1_000_000_000),
        "Int.minute" to duration(60_000_000_000),
        "Int.minutes" to duration(60_000_000_000),
        "Double.toInt" to { _, a, _ -> (a[0] as Double).toLong() },
        "String.size" to { _, a, pos -> string(a[0], pos).length.toLong() },
        "String.isEmpty" to { _, a, pos -> string(a[0], pos).isEmpty() },

        "List.size" to { _, a, _ -> list(a[0]).size.toLong() },
        "List.isEmpty" to { _, a, _ -> list(a[0]).isEmpty() },
        "List.first" to { _, a, _ -> list(a[0]).let { if (it.isEmpty()) none else some(it[0]) } },
        "List.drop" to { _, a, pos -> list(a[0]).drop(int(a[1], pos).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()).toPersistentList() },
        "List.append" to { _, a, _ -> list(a[0]).add(a[1]) },
        "List.reverse" to { _, a, _ -> list(a[0]).reversed().toPersistentList() },
        "List.map" to { ctx, a, pos -> list(a[0]).map { interp.call(a[1], listOf(it), ctx, pos) }.toPersistentList() },
        "List.filter" to { ctx, a, pos -> list(a[0]).filter { bool(interp.call(a[1], listOf(it), ctx, pos), pos) }.toPersistentList() },
        "List.find" to { ctx, a, pos ->
            val i = list(a[0]).indexOfFirst { bool(interp.call(a[1], listOf(it), ctx, pos), pos) }
            if (i < 0) none else some(list(a[0])[i])
        },
        "List.forEach" to { ctx, a, pos -> list(a[0]).forEach { interp.call(a[1], listOf(it), ctx, pos) } },
        "List.fold" to { ctx, a, pos -> list(a[0]).fold(a[1]) { acc, x -> interp.call(a[2], listOf(acc, x), ctx, pos) } },

        "emptyMap" to { _, _, _ -> persistentMapOf<Any?, Any?>() },
        "Map.size" to { _, a, _ -> map(a[0]).size.toLong() },
        "Map.put" to { _, a, _ -> map(a[0]).put(a[1], a[2]) },
        "Map.remove" to { _, a, _ -> map(a[0]).remove(a[1]) },
        "Map.get" to { _, a, _ -> map(a[0]).let { if (it.containsKey(a[1])) some(it[a[1]]) else none } },
        "Map.contains" to { _, a, _ -> map(a[0]).containsKey(a[1]) },
        "Map.keys" to { _, a, _ -> map(a[0]).keys.toPersistentList() },
        "Map.values" to { _, a, _ -> map(a[0]).values.toPersistentList() },

        "assert" to { _, a, pos -> if (!bool(a[0], pos)) throw Panic(string(a[1], pos), pos) },

        "Runtimes.live" to { _, _, _ -> RuntimeStackV("live") },
        "Runtimes.deterministic" to { _, a, pos -> SeedV(int(a[1], pos)) },
        "DeterministicRuntime.run" to { ctx, a, pos ->
            simulate(a[0] as SeedV, pos) {
                runtime(ctx.handlers, CancelToken(null), false) { interp.call(a[1], emptyList(), it, pos) }
            }
        },
        "DeterministicRuntime.cluster" to { ctx, a, pos ->
            simulate(a[0] as SeedV, pos) { cluster(list(a[1]).map { string(it, pos) }, a[2], ctx, pos) }
        },
        "forAllSeeds" to { ctx, a, pos -> forAllSeeds(int(a[0], pos), a[1], ctx, pos) },
        "RuntimeStack.run" to { ctx, a, pos ->
            runtime(ctx.handlers, ctx.token, ctx.masked) { interp.call(a[1], emptyList(), it, pos) }
        },
        "scope" to { ctx, a, pos -> scope(ctx, a[0], pos) },

        "replySlot" to { ctx, _, _ -> ReplySlot(ActorCell("reply", null, null, this, ctx.node)) },
        "ReplySlot.ref" to { _, a, _ -> (a[0] as ReplySlot).ref },
        "ReplySlot.await" to { ctx, a, pos ->
            val cell = (a[0] as ReplySlot).ref
            cell.receive(ctx.token, duration(a[1], pos).nanos, {
                cell.close(stopped)
                interp.perform(failOp, listOf(data("Timeout")), ctx, pos)
            }) {
                cell.close(normal)
                it
            }
        },

        "actorName" to { _, _, pos -> throw Panic("actorName must be called directly", pos) },
        "childKey" to { _, a, pos -> ChildKeyV(string(a[0], pos)) },
        "ChildKey.name" to { _, a, _ -> (a[0] as ChildKeyV).name },
        // These two only change the static type.
        "ChildKey.any" to { _, a, _ -> a[0] },
        "ChildKey.claim" to { _, a, _ -> a[1] },
        "boot" to { _, a, _ -> BootV(a[0], a[1]) },
        "Boot.decide" to { ctx, a, pos -> interp.call((a[0] as BootV).decide, listOf(a[1]), ctx, pos) },
    )

    // ---- Deterministic runs ----

    private class SeedV(val seed: Long)

    /** Set while `forAllSeeds` runs its body, for the simulations in it to use. */
    private class Exploration(val decisions: Decisions, val trace: Boolean) {
        val events = ArrayList<Simulation.Event>()
    }

    private var exploring: Exploration? = null

    // ---- Simulated clusters ----

    private class ClusterRun(val network: SimulatedNetwork) {
        val results = HashMap<ClusterNode, Any?>()
        val closed = HashSet<ClusterNode>()
        val changed = WaitQueue()
        var failure: Exit? = null
        fun done(n: ClusterNode) = n in results || network.isCrashed(n)
    }

    private var clusterRun: ClusterRun? = null

    private fun nodeData(name: String) = data("Node", name)
    private fun network(pos: Pos) = clusterRun?.network ?: throw Panic("this is not running in a simulated cluster", pos)
    private fun peer(v: Any?, pos: Pos): ClusterNode {
        val name = (v as DataV).fields[0]
        return network(pos).nodes.firstOrNull { it.name == name } ?: throw Panic("there is no node '$name'", pos)
    }

    /** Runs [body] on every node. The nodes stay up until all bodies have returned, then stop. */
    private fun cluster(names: List<String>, body: Any?, ctx: Ctx, pos: Pos): Any? {
        if (names.isEmpty() || names.toSet().size != names.size) throw Panic("a cluster needs one or more nodes with different names", pos)
        val sim = Simulation.current!!
        val run = ClusterRun(SimulatedNetwork(sim, names, this))
        val nodes = run.network.nodes
        clusterRun = run
        fun update(change: () -> Unit) = runtimeLock.withLock {
            change()
            run.changed.signalAll()
        }
        for (n in nodes) sim.launch("main", n) {
            try {
                runtime(ctx.handlers, CancelToken(null), false, n) {
                    val v = interp.call(body, listOf(nodeData(n.name)), it, pos)
                    update { run.results[n] = v }
                    it.token.await(run.changed) { if (run.failure != null || nodes.all(run::done)) Unit else null }
                }
            } catch (t: Throwable) {
                val exit = toExit(t, pos)
                if (exit is Killed) throw exit
                update { if (run.failure == null) run.failure = exit }
            }
            update { run.closed += n }
        }
        CancelToken(null).await(run.changed) {
            if (run.failure != null || nodes.all { it in run.closed || run.network.isCrashed(it) }) Unit else null
        }
        run.failure?.let { throw it }
        return nodes.map { if (it in run.results) some(run.results[it]) else none }.toPersistentList()
    }

    private fun crash(n: ClusterNode, pos: Pos) {
        val run = clusterRun!!
        network(pos) // checks that there is one
        runtimeLock.withLock { run.changed.signalAll() }
        run.network.crash(n)
    }

    fun namer(d: FunDecl, type: String) = ExternV(d) { _, a, pos -> ActorNameV(string(a[0], pos), type) }

    private fun simulate(seed: SeedV, pos: Pos, body: () -> Any?): Any? {
        if (Simulation.current != null) throw Panic("a deterministic run cannot start another one", pos)
        val x = exploring
        val sim = Simulation(seed.seed, x?.decisions ?: Decisions(), x?.trace == true)
        try {
            return sim.run(body)
        } finally {
            x?.events?.addAll(sim.events)
        }
    }

    /** Runs [body] for each seed until one fails, then looks for a simpler schedule with the same failure. */
    private fun forAllSeeds(count: Long, body: Any?, ctx: Ctx, pos: Pos) {
        val inner = ctx.copy(handlers = FiberBoundary(ctx.handlers))
        fun attempt(seed: Long, x: Exploration): Exit? {
            exploring = x
            try {
                interp.call(body, listOf(seed), inner, pos)
                return null
            } catch (t: Throwable) {
                return toExit(t, pos).also { if (it is Unwind || it is Killed) throw it }
            } finally {
                exploring = null
            }
        }

        for (seed in if (interp.host.seed != null) listOf(interp.host.seed) else 0 until count) {
            val decisions = Decisions()
            val problem = describe(attempt(seed, Exploration(decisions, false)) ?: continue)
            val simplest = shrink(decisions.list) { attempt(seed, Exploration(Decisions(it), false))?.let(::describe) == problem }
            val x = Exploration(Decisions(simplest), true)
            attempt(seed, x)
            throw Panic("seed $seed failed: $problem\n${schedule(x.events, simplest.count { it != 0 })}", null)
        }
    }

    /** Replaces as many decisions as it can by 0, in ever smaller chunks, while [fails] holds. */
    private fun shrink(start: IntArray, fails: (IntArray) -> Boolean): IntArray {
        var best = start
        val end = System.nanoTime() + 5_000_000_000
        var size = best.size
        while (size > 0) {
            var changed = false
            for (from in 0 until best.size step size) {
                if (System.nanoTime() > end) return best
                val to = minOf(from + size, best.size)
                if ((from until to).all { best[it] == 0 }) continue
                val next = best.copyOf()
                next.fill(0, from, to)
                if (fails(next)) {
                    best = next
                    changed = true
                }
            }
            if (size > 1) size /= 2 else if (!changed) break
        }
        return best
    }

    private fun schedule(events: List<Simulation.Event>, choices: Int): String {
        val turns = ArrayList<Pair<String, ArrayList<String>>>()
        for (e in events) {
            if (turns.lastOrNull()?.first != e.strand) turns += e.strand to ArrayList()
            turns.last().second += if (e.pos.file == PRELUDE) e.what else "${e.what} ${e.pos.line}:${e.pos.col}"
        }
        val width = turns.maxOfOrNull { it.first.length } ?: 0
        val lines = turns.map { (name, ops) ->
            "  ${name.padEnd(width)}  " + if (ops.size <= 8) ops.joinToString(", ") else ops.take(4).joinToString(", ") + ", ... " + ops.takeLast(3).joinToString(", ")
        }
        val shown = if (lines.size <= 40) lines else lines.take(10) + "  ... ${lines.size - 40} more ..." + lines.takeLast(30)
        return "simplest schedule found, with $choices forced choice(s):\n" + shown.joinToString("\n")
    }

    // ---- Checked casts, which only fail if the type checker has let something wrong through ----

    private fun expected(what: String, v: Any?, pos: Pos): Nothing = throw Panic("expected $what but found ${typeName(v)}", pos)
    private fun string(v: Any?, pos: Pos) = v as? String ?: expected("String", v, pos)
    private fun int(v: Any?, pos: Pos) = v as? Long ?: expected("Int", v, pos)
    private fun bool(v: Any?, pos: Pos) = v as? Boolean ?: expected("Boolean", v, pos)
    private fun duration(v: Any?, pos: Pos) = v as? DurationV ?: expected("Duration", v, pos)
    private fun ref(v: Any?, pos: Pos) = v as? ActorCell ?: expected("Ref", v, pos)
    private fun task(v: Any?, pos: Pos) = v as? TaskV ?: expected("Task", v, pos)

    companion object {
        const val PRELUDE = "prelude.weft"

        fun describe(exit: Exit) = when (exit) {
            is Failure -> "uncaught failure: ${show(exit.error, true)}"
            is Panic -> exit.text()
            is Unwind, is Killed -> "cancelled"
        }
    }
}

package korvai

import java.io.PrintStream
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toPersistentList

/** The outside world, replaceable in tests. */
class Host(
    val out: PrintStream = System.out, val err: PrintStream = System.err,
    /** The only seed for `forAllSeeds` to try, to replay a failure. */
    val seed: Long? = null,
    /** Makes the program's main function run as a node of a cluster. */
    val cluster: ClusterConfig? = null,
    private val readLine: () -> String? = ::readlnOrNull,
) {
    /** Those that wait for a line, and lines that nobody waited for any more once they came. Guarded by [input]. */
    private val waiting = ArrayDeque<(String?) -> Unit>()
    private val unread = ArrayDeque<String?>()
    private val input = ReentrantLock()
    private val wanted = input.newCondition()
    private val reader by lazy {
        // A blocking read cannot be interrupted, so it gets a thread of its own. Its line is for whoever waits by then.
        thread(isDaemon = true, name = "korvai-stdin") {
            while (true) {
                input.withLock { while (waiting.isEmpty()) wanted.await() }
                val line = readLine()
                input.withLock { deliver(line, last = true) }
            }
        }
    }

    private fun deliver(line: String?, last: Boolean) {
        val next = waiting.removeFirstOrNull()
        if (next != null) next(line) else if (last) unread.addLast(line) else unread.addFirst(line)
    }

    /** Reads a line for [receive], which gets it from [callback] and may be cancelled while it waits. */
    fun <A> readLine(callback: (String?) -> Unit, receive: () -> A): A {
        var given: List<String?>? = null
        val request = { line: String? ->
            given = listOf(line)
            callback(line)
        }
        input.withLock {
            waiting.addLast(request)
            if (unread.isNotEmpty()) deliver(unread.removeFirst(), last = false)
            wanted.signal()
        }
        reader
        try {
            return receive()
        } catch (t: Throwable) {
            input.withLock {
                waiting.remove(request)
                given?.let { deliver(it.single(), last = false) }
            }
            throw t
        }
    }
}

/**
 * Default handlers, built-in functions and methods. The rest of the library is prelude.krv, whose constructors
 * [prelude] and `fail` operation the program was built with; [all] are the constructors of the whole program.
 */
class Natives(prelude: List<Ctor>, all: List<Ctor>, private val failOp: Op, private val host: Host, internal val libraries: LibraryLoader? = null) : SystemMessages {
    private val ctors = prelude.associateBy { it.name }
    private val byType = all.associateBy { it.type to it.name }
    private val random = SecureRandom()

    /** Complete once the program's top-level vals have their values. */
    private val entries = HashMap<String, EntryV>()

    fun entry(body: Any?, mailbox: Any?, name: String, type: String, pos: Pos) = EntryV(name, type, body, bound(mailbox, pos)).also { entries[name] = it }

    // ---- System messages ----

    private fun data(ctor: String, vararg fields: Any?) = DataV(ctors.getValue(ctor), arrayOf(*fields))

    /** [v] as an `Option`, where null is `None`. */
    fun option(v: Any?) = if (v == null) none else some(v)

    /** Fails with a `JavaError`. */
    fun failWith(kinds: List<String>, message: String, ctx: Ctx, pos: Pos) = perform(failOp, arrayOf(data("JavaError", kinds.toPersistentList(), message)), ctx, pos)

    override fun down(reason: Any?) = data("Down", reason)
    override val restarted get() = data("Restarted")
    override fun childDown(ref: ActorCell, incarnation: Long, reason: Any?) = data("ChildDown", ref, incarnation, reason)
    override val nodeLost get() = data("NodeLost")
    override val normal get() = data("Normal")
    override val stopped get() = data("Stopped")
    override fun crashed(text: String) = data("Crashed", text)
    override fun constructor(type: String, name: String) = byType[type to name]
    override fun entry(name: String) = entries[name]
    override fun failed(exit: Exit) = if (exit is Failure) data("Failed", exit.error) else data("Crashed", (exit as Panic).text())
    override fun report(name: String, exit: Exit) = report("actor '$name' crashed: ${describe(exit)}")
    override fun report(problem: String) = host.err.println(problem)

    // ---- Runtimes and scopes ----

    /** Runs [body] in a fresh runtime on a virtual thread and waits for it. Throws what it throws. */
    fun root(node: ClusterNode? = null, body: (Ctx) -> Any?): Any? {
        var result: Any? = null
        var exit: Exit? = null
        Thread.startVirtualThread {
            try {
                val token = CancelToken(null)
                result = runtime(null, token, false, node, body = body)
            } catch (t: Throwable) {
                exit = toExit(t)
            }
        }.join()
        exit?.let { throw it }
        return result
    }

    fun root(body: Fn, pos: Pos): Any? = root { ctx -> call(body, ctx, pos) }

    /** Runs the program's main function. */
    fun main(body: Fn, pos: Pos) {
        val cluster = host.cluster?.let { LiveCluster(it, this) }
        if (cluster == null) {
            root(body, pos)
            return
        }
        // Without this the node would leave its file behind when it is interrupted.
        val hook = Thread(cluster::stop)
        Runtime.getRuntime().addShutdownHook(hook)
        val visitors = visitors(cluster.node, null, pos)
        cluster.start()
        report("node ${cluster.node.name} of cluster ${host.cluster.cluster} listens on ${cluster.address}")
        try {
            root(cluster.node) { ctx -> call(body, ctx, pos) }
        } finally {
            visitors.close()
            cluster.stop()
            try {
                Runtime.getRuntime().removeShutdownHook(hook)
            } catch (_: IllegalStateException) {
                // It is running already.
            }
        }
    }

    /** The actors that other nodes start on [node], which run with the [handlers]. Until this is closed they can. */
    private fun visitors(node: ClusterNode, handlers: HandlerNode?, pos: Pos, exploring: Exploration? = null): Group {
        val group = Group(CancelToken(null), isScope = false)
        val simulated = Simulation.current != null
        node.starter = { e, arg ->
            val cell = ActorCell(e.name.substringAfterLast('.'), group, null, this, node, e.bound)
            val ctx = Ctx(handlers, group.token, group, cell, true, false, node, Worker.current, this, exploring, simulated)
            // In one step, or closing the group could come in between.
            locked {
                if (!group.tryAdd(cell)) null
                else cell.also { startActor(it, ctx, pos) { inner -> call(e.body, arg, inner, pos) } }
            }
        }
        return group
    }

    /** [outer] are the handlers around it. */
    private fun runtime(outer: HandlerNode?, parent: CancelToken, masked: Boolean, node: ClusterNode? = null, exploring: Exploration? = null, body: (Ctx) -> Any?): Any? {
        ensureRoom(REGION_ROOM)
        val group = Group(CancelToken(parent), isScope = false)
        val cell = ActorCell("main", null, null, this, node)
        try {
            return body(Ctx(Boundary(outer, ends = outer == null, mailbox = true), group.token, group, cell, true, masked, node, Worker.current, this, exploring, Simulation.current != null))
        } finally {
            group.close()
            cell.close(normal)
        }
    }

    /**
     * Runs [body] with a [Group] of its own in [ctx], and ends that before it returns: with what the body gives, or with
     * the exit that came first.
     */
    private fun region(ctx: Ctx, pos: Pos, body: (Ctx) -> Any?): Pair<Any?, Exit?> {
        ensureRoom(REGION_ROOM)
        val group = Group(CancelToken(ctx.token), isScope = true, ctx.handlers)
        var result: Any? = null
        var exit: Exit? = null
        try {
            result = body(ctx.copy(token = group.token, group = group))
        } catch (t: Throwable) {
            exit = toExit(t, pos)
            // Before the others are cancelled, as what they fail with because of that comes second.
            if (exit is Panic || exit is Failure) locked { group.fail(exit) }
            group.token.cancel()
        }
        group.close()
        val first = group.failure ?: exit
        if (exit is Panic && exit !== first) unheard(exit)
        return result to first
    }

    /** The first failure is the one that counts, but a crash is a bug, and nobody else would hear of this one. */
    private fun unheard(exit: Panic) = report("a fiber crashed, but its scope already had another result: ${describe(exit)}")

    /** Goes on in [ctx] with how a [region] ended. */
    private fun leave(end: Pair<Any?, Exit?>, ctx: Ctx, pos: Pos): Any? {
        val (result, exit) = end
        // A bug counts even if nobody waits for the result any more.
        if (exit is Panic) throw exit
        ctx.token.check()
        // A task's failure becomes the scope's own, so handlers around the scope get to see it.
        if (exit is Failure) return perform(failOp, arrayOf(exit.error), ctx, pos)
        return if (exit == null) result else throw exit
    }

    private fun scope(ctx: Ctx, body: Any?, pos: Pos) = leave(
        region(ctx, pos) { c -> call(body, c, pos).also { c.group.joinAll() } }, ctx, pos,
    )

    private fun fork(ctx: Ctx, pos: Pos, body: (Ctx) -> Any?): TaskV {
        val boundary = Boundary(ctx.handlers, ends = true, mailbox = false)
        val caught = ctx.group.isScope && failsInside(ctx.group, ctx.handlers)
        return ctx.group.fork(::unheard) { token ->
            try {
                body(ctx.copy(handlers = boundary, token = token, ownsMailbox = false, masked = false, worker = Worker.current))
            } catch (e: Failure) {
                // The scope would fail with an error that its row does not have, and that the handlers around it may not expect.
                throw if (caught) Panic("a forked fiber failed inside a handler for Fail that is inside its scope: ${describe(e)}", pos) else e
            }
        }
    }

    /** Whether there is a handler for `Fail` between [from] and the scope of [group]. That is the one that the checker takes a failure to be for. */
    private fun failsInside(group: Group, from: HandlerNode?): Boolean {
        var h = from
        while (h != null && h !== group.handlers) {
            if (h is Handler && h.def.effect === failOp.effect) return true
            h = h.next
        }
        return false
    }

    /** The first of [bodies] to end decides, however it ends. Each is a scope. */
    private fun race(ctx: Ctx, bodies: List<*>, pos: Pos): Any? {
        if (bodies.isEmpty()) throw Panic("race needs at least one function", pos)
        var won = false
        var result: Any? = null
        val (_, exit) = region(ctx, pos) { c ->
            for (b in bodies) fork(c, pos) { inner ->
                val v = scope(inner, b, pos)
                locked {
                    if (!won && c.group.failure == null) {
                        won = true
                        result = v
                        c.group.token.cancel()
                    }
                }
            }
            c.group.joinAll()
        }
        // What the others came to after that does not count. The group has told of all their panics but the first.
        if (won && exit is Panic) unheard(exit)
        return leave(result to if (won) null else exit, ctx, pos)
    }

    /** Runs [body] like a scope in this same fiber, unless [timer], in a fiber of its own, returns before it has ended. */
    private fun timeLimit(ctx: Ctx, timer: Any?, body: Any?, pos: Pos): Any? {
        // The outer region is for the timer, and only the inner one is cancelled when the time is up.
        val (inside, broken) = region(ctx, pos) { outer ->
            val limited = CancelToken(outer.token)
            fork(outer, pos) { c ->
                call(timer, c, pos)
                limited.cancel()
            }
            val end = region(outer.copy(token = limited), pos) { c ->
                // If it is done after all, a result is not thrown away: it may be a message that nobody else gets.
                call(body, c, pos).also { if (!c.group.isIdle()) c.group.joinAll() }
            }
            limited.close()
            outer.group.token.cancel()
            end
        }
        if (broken != null) return leave(null to broken, ctx, pos)
        val (result, exit) = inside as Pair<*, *>
        // Only the timer cancels the body and nothing around it. Any other exit is the body's own, whenever it came.
        return if (exit is Unwind) leave(none to null, ctx, pos) else some(leave(result to exit as Exit?, ctx, pos))
    }

    private fun startActor(cell: ActorCell, body: Any?, ctx: Ctx, pos: Pos) = startActor(cell, ctx, pos) { call(body, it, pos) }

    private fun startActor(cell: ActorCell, ctx: Ctx, pos: Pos, run: (Ctx) -> Any?) {
        val boundary = Boundary(ctx.handlers, ends = true, mailbox = true)
        cell.start { token ->
            val group = Group(token, isScope = false)
            try {
                run(Ctx(boundary, token, group, cell, true, false, ctx.node, Worker.current, this, ctx.exploring, ctx.simulated))
            } finally {
                group.close()
            }
        }
    }

    private fun bound(mailbox: Any?, pos: Pos): Bound? {
        val fields = (mailbox as DataV).fields
        if (fields.isEmpty()) return null
        val capacity = int(fields[0], pos)
        if (capacity < 1) throw Panic("a mailbox needs a capacity of at least 1", pos)
        val name = (fields[1] as DataV).ctor.name
        return Bound(capacity, OnFull.entries.first { it.ctor == name })
    }

    private fun spawn(ctx: Ctx, name: String, body: Any?, bound: Bound?, supervisor: ActorCell?, pos: Pos): ActorCell {
        ensureRoom(REGION_ROOM)
        val cell = ActorCell(name, ctx.group, supervisor, this, ctx.node, bound)
        ctx.group.add(cell)
        startActor(cell, body, ctx, pos)
        return cell
    }

    // ---- Default handlers ----

    private val defaults = HashMap<String, Native>()
    private val defaultOf = ConcurrentHashMap<Op, Native>()

    private fun op(name: String, run: Native) {
        defaults[name] = run
    }

    fun default(op: Op, pos: Pos): Native = defaultOf[op] ?: run {
        val name = op.effect.name
        val known = if (op.effect.builtin) defaults["$name.${op.name}"] else null
        known?.also { defaultOf[op] = it } ?: throw Panic("no handler for effect $name (performing '${op.name}')", pos)
    }

    private fun some(v: Any?) = data("Some", v)
    private val none get() = data("None")

    private fun mailbox(ctx: Ctx, pos: Pos) = if (ctx.ownsMailbox) ctx.actor
    else throw Panic("a forked fiber cannot receive; only the actor's own body reads its mailbox", pos)

    private fun join(ctx: Ctx, task: Any?, pos: Pos, onCancelled: (why: String) -> Any?): Any? {
        val t = task(task, pos)
        return when (t.group.join(t, ctx.token, pos)) {
            null -> t.value
            is Unwind -> onCancelled("was cancelled")
            else -> {
                ctx.token.check() // the scope is being cancelled, and raises the failure itself
                // A `finally` block goes on, and there is no value for it.
                onCancelled("has failed")
            }
        }
    }

    /** [r], which is a `Ref`, as seen from another node than its own, or null if it is an actor right here. */
    private fun remote(r: Any?, ctx: Ctx, pos: Pos): RemoteRef? = when (r) {
        is RemoteRef -> r
        // In a simulation, code on one node can hold a value of another that never was in a message.
        is ActorCell -> if (ctx.node == null || r.node == null || r.node === ctx.node) null else r.node.address(r)
        else -> expected("Ref", r, pos)
    }
    private fun node(ctx: Ctx, pos: Pos) = ctx.node ?: throw Panic("this is not running in a cluster; start it with --node <name>", pos)

    /** False means that the message was not sent in time. */
    private fun send(ctx: Ctx, to: Any?, message: Any?, timeoutNanos: Long?, pos: Pos): Boolean {
        val far = remote(to, ctx, pos)
        if (far != null) try {
            return node(ctx, pos).deliver(far, message, ctx.token, timeoutNanos, wait = !ctx.masked)
        } catch (e: Panic) {
            throw Panic(e.msg, pos)
        }
        val cell = to as ActorCell
        if (cell.tell(message, ctx.worker)) return true
        // Whoever has to end before a `finally` block has room may be waiting for the block itself.
        if (ctx.masked) cell.post(message)
        else if (timeoutNanos == null && cell === ctx.actor && ctx.ownsMailbox) locked {
            // In one step, or others could fill it in between.
            if (cell.isFull()) throw Panic("actor '${cell.name}' would wait forever: its own mailbox is full, and only it can make room", pos)
            cell.post(message)
        } else return cell.send(message, ctx.token, timeoutNanos)
        return true
    }

    private fun message(m: Any?, ctx: Ctx, pos: Pos) =
        if (m is ActorCell.Event) call(m.toMessage, m.event, ctx, pos) else m

    init {
        op("Console.println") { _, a, pos ->
            host.out.println(string(a[0], pos))
        }
        op("Console.readLine") { ctx, _, pos ->
            if (Simulation.current != null) throw Panic("a deterministic run cannot read the terminal; handle Console", pos)
            val inbox = ActorCell("stdin", null, null, this)
            host.readLine({ inbox.send(it) }) { inbox.receive(ctx.token, null, { null }) { it ?: "" } }
        }
        op("Fail.fail") { _, a, pos -> throw Failure(a[0], pos) }
        op("Clock.now") { _, _, _ -> DurationV(Simulation.current?.now ?: (System.currentTimeMillis() * 1_000_000)) }
        op("Clock.sleep") { ctx, a, pos ->
            ctx.token.await(WaitQueue(), duration(a[0], pos).nanos) { null }
            Unit
        }
        op("Gen.int") { ctx, a, pos -> exploring(ctx, pos).let { it.input(genInt(it, int(a[0], pos), int(a[1], pos), pos), pos) } }
        op("Gen.bool") { ctx, _, pos -> exploring(ctx, pos).let { it.input(genOneOf(it, listOf(false, true), pos), pos) } }
        op("Gen.oneOf") { ctx, a, pos -> exploring(ctx, pos).let { it.input(genOneOf(it, a[0] as List<*>, pos), pos) } }
        op("Gen.string") { ctx, a, pos ->
            exploring(ctx, pos).let { x -> x.input(genList(x, int(a[0], pos), pos) { genOneOf(x, CHARACTERS, pos) }.joinToString(""), pos) }
        }
        op("Gen.list") { ctx, a, pos ->
            val x = exploring(ctx, pos)
            val inner = ctx.copy(exploring = x.parts())
            x.input(genList(x, int(a[0], pos), pos) { call(a[1], inner, pos) }, pos)
        }

        op("Random.nextInt") { _, a, pos ->
            val bound = int(a[0], pos)
            if (bound <= 0) throw Panic("the bound of nextInt must be positive", pos)
            (Simulation.current?.random ?: random).nextLong(bound)
        }

        op("Fiber.fork") { ctx, a, pos ->
            if (!ctx.group.isScope) throw Panic("fork can only be used inside a scope", pos)
            fork(ctx, pos) { call(a[0], it, pos) }
        }
        op("Fiber.join") { ctx, a, pos ->
            join(ctx, a[0], pos) { why -> throw Panic("joined a task that $why; use joinOption", pos) }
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
            send(ctx, a[0], a[1], null, pos)
            Unit
        }
        op("Actors.sendWithin") { ctx, a, pos ->
            if (send(ctx, a[0], a[1], duration(a[2], pos).nanos, pos)) Unit else perform(failOp, arrayOf(data("Timeout")), ctx, pos)
        }
        op("Actors.spawn") { ctx, a, pos -> spawn(ctx, string(a[0], pos), a[1], bound(a[2], pos), null, pos) }
        op("Actor.watch") { ctx, a, pos ->
            val target = remote(a[0], ctx, pos)
            val me = ctx.actor
            if (target != null) node(ctx, pos).watch(target, me, a[1])
            else (a[0] as ActorCell).watchedBy(me, a[1])
        }

        op("Cluster.node") { ctx, _, pos -> nodeData(node(ctx, pos).name) }
        op("Cluster.nodes") { ctx, _, pos -> node(ctx, pos).reachable().map(::nodeData).toPersistentList() }
        op("Cluster.lookup") { ctx, a, pos -> 
            when (val found = node(ctx, pos).lookup(a[0] as ActorNameV)) {
                null -> data("NotFound")
                is NodeId -> data("OtherType", nodeData(found.name))
                else -> data("Found", found)
            }
        }
        op("Cluster.members") { ctx, a, pos -> node(ctx, pos).members(a[0] as ActorNameV).toPersistentList() }
        op("Cluster.register") { ctx, a, pos -> node(ctx, pos).register(a[0] as ActorNameV, ctx.actor, a[1]) }
        op("Cluster.joinGroup") { ctx, a, pos -> node(ctx, pos).join(a[0] as ActorNameV, ctx.actor) }
        op("Cluster.spawnOn") { ctx, a, pos ->
            val name = string((a[0] as DataV).fields[0], pos)
            val answer = try {
                node(ctx, pos).spawnOn(name, a[1] as EntryV, a[2], ctx.token)
            } catch (e: Panic) {
                throw Panic(e.msg, e.pos ?: pos)
            }
            if (answer is SpawnProblem) perform(failOp, arrayOf(data(answer.ctor)), ctx, pos) else answer
        }

        op("Network.partition") { _, a, pos -> network(pos).partition(peer(a[0], pos), peer(a[1], pos)) }
        op("Network.heal") { _, a, pos -> network(pos).heal(peer(a[0], pos), peer(a[1], pos)) }
        op("Network.crash") { _, a, pos -> crash(peer(a[0], pos), pos) }

        op("Supervision.startChild") { ctx, a, pos -> (a[1] as BootV).let { spawn(ctx, string(a[0], pos), it.start, it.bound, ctx.actor, pos) } }
        op("Supervision.haltChild") { _, a, pos -> ref(a[0], pos).halt() }
        op("Supervision.restartChild") { ctx, a, pos -> startActor(ref(a[0], pos), (a[1] as BootV).start, ctx, pos) }
        op("Supervision.releaseChild") { _, a, pos -> ref(a[0], pos).close(a[1]) }
        op("Supervision.incarnation") { _, a, pos -> ref(a[0], pos).incarnation }
    }

    // ---- Extern functions of the prelude ----

    fun externVal(name: String): Any? = if (name == "Runtime") RuntimesV else error("extern val $name is not implemented")

    /** [name] is that of a function, or `Type.method`. */
    fun extern(name: String): Native = externs[name] ?: error("extern fun $name is not implemented")

    /** The mailbox behind `ask`, which holds one message. */
    private class ReplySlot(val ref: ActorCell) {
        private val made = clock()
        fun left(nanos: Long) = nanos - (clock() - made)
    }

    @Suppress("UNCHECKED_CAST")
    private fun list(v: Any?) = v as PersistentList<Any?>

    /** An empty [separator] splits [s] into its characters, and leaves those whole that take two places. */
    private fun split(s: String, separator: String): List<String> =
        if (separator.isEmpty()) s.codePoints().toArray().map(Character::toString) else s.split(separator)

    @Suppress("UNCHECKED_CAST")
    private fun map(v: Any?) = v as PersistentMap<Any?, Any?>

    private fun duration(nanos: Long) = Native { _, a, pos ->
        try {
            DurationV(Math.multiplyExact(int(a[0], pos), nanos))
        } catch (_: ArithmeticException) {
            throw Panic("duration out of range", pos)
        }
    }

    private val externs: Map<String, Native> = mapOf<String, Native>(
        "Any.toString" to Native { _, a, _ -> show(a[0]) },

        "Int.toDouble" to Native { _, a, pos -> int(a[0], pos).toDouble() },
        "Int.millis" to duration(1_000_000),
        "Int.second" to duration(1_000_000_000),
        "Int.seconds" to duration(1_000_000_000),
        "Int.minute" to duration(60_000_000_000),
        "Int.minutes" to duration(60_000_000_000),
        "Double.toInt" to Native { _, a, _ -> (a[0] as Double).toLong() },
        "String.size" to Native { _, a, pos -> string(a[0], pos).length.toLong() },
        "String.isEmpty" to Native { _, a, pos -> string(a[0], pos).isEmpty() },
        "String.contains" to Native { _, a, pos -> string(a[1], pos) in string(a[0], pos) },
        "String.startsWith" to Native { _, a, pos -> string(a[0], pos).startsWith(string(a[1], pos)) },
        "String.endsWith" to Native { _, a, pos -> string(a[0], pos).endsWith(string(a[1], pos)) },
        "String.trim" to Native { _, a, pos -> string(a[0], pos).trim() },
        "String.substring" to Native { _, a, pos ->
            val s = string(a[0], pos)
            val start = int(a[1], pos).coerceIn(0, s.length.toLong()).toInt()
            s.substring(start, int(a[2], pos).coerceIn(start.toLong(), s.length.toLong()).toInt())
        },
        "String.replace" to Native { _, a, pos -> string(a[0], pos).replace(string(a[1], pos), string(a[2], pos)) },
        "String.split" to Native { _, a, pos -> split(string(a[0], pos), string(a[1], pos)).toPersistentList() },
        "String.toInt" to Native { _, a, pos ->
            // Kotlin would take the digits of other scripts too.
            string(a[0], pos).takeIf { s -> s.all { it in '0'..'9' || it == '-' || it == '+' } }?.toLongOrNull()?.let(::some) ?: none
        },
        "String.toDouble" to Native { _, a, pos ->
            // The JVM would also take white space, hexadecimal digits and "1.0f".
            string(a[0], pos).takeIf(DOUBLE::matches)?.let { some(oneZero(it.toDouble())) } ?: none
        },

        "List.size" to Native { _, a, _ -> list(a[0]).size.toLong() },
        "List.isEmpty" to Native { _, a, _ -> list(a[0]).isEmpty() },
        "List.first" to Native { _, a, _ -> list(a[0]).let { if (it.isEmpty()) none else some(it[0]) } },
        "List.drop" to Native { _, a, pos -> list(a[0]).drop(int(a[1], pos).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()).toPersistentList() },
        "List.append" to Native { _, a, _ -> list(a[0]).adding(a[1]) },
        "List.reverse" to Native { _, a, _ -> list(a[0]).reversed().toPersistentList() },
        "List.map" to Native { ctx, a, pos -> list(a[0]).map { call(a[1], it, ctx, pos) }.toPersistentList() },
        "List.filter" to Native { ctx, a, pos -> list(a[0]).filter { bool(call(a[1], it, ctx, pos), pos) }.toPersistentList() },
        "List.find" to Native { ctx, a, pos ->
            val i = list(a[0]).indexOfFirst { bool(call(a[1], it, ctx, pos), pos) }
            if (i < 0) none else some(list(a[0])[i])
        },
        "List.forEach" to Native { ctx, a, pos -> list(a[0]).forEach { call(a[1], it, ctx, pos) } },
        "List.fold" to Native { ctx, a, pos -> list(a[0]).fold(a[1]) { acc, x -> call(a[2], acc, x, ctx, pos) } },

        "emptyMap" to Native { _, _, _ -> persistentMapOf<Any?, Any?>() },
        "Map.size" to Native { _, a, _ -> map(a[0]).size.toLong() },
        "Map.put" to Native { _, a, _ -> map(a[0]).putting(a[1], a[2]) },
        "Map.remove" to Native { _, a, _ -> map(a[0]).removing(a[1]) },
        "Map.get" to Native { _, a, _ -> map(a[0]).let { if (it.containsKey(a[1])) some(it[a[1]]) else none } },
        "Map.contains" to Native { _, a, _ -> map(a[0]).containsKey(a[1]) },
        "Map.keys" to Native { _, a, _ -> map(a[0]).keys.toPersistentList() },
        "Map.values" to Native { _, a, _ -> map(a[0]).values.toPersistentList() },

        "assert" to Native { _, a, pos -> if (!bool(a[0], pos)) throw Panic(string(a[1], pos), pos) },

        "Runtimes.live" to Native { _, _, _ -> RuntimeStackV("live") },
        "Runtimes.deterministic" to Native { _, a, pos -> SeedV(int(a[1], pos)) },
        "DeterministicRuntime.run" to Native { ctx, a, pos ->
            simulate(a[0] as SeedV, ctx, pos) {
                runtime(ctx.handlers, CancelToken(null), false, exploring = ctx.exploring) { call(a[1], it, pos) }
            }
        },
        "DeterministicRuntime.cluster" to Native { ctx, a, pos ->
            simulate(a[0] as SeedV, ctx, pos) { cluster(list(a[1]).map { string(it, pos) }, a[2], ctx, pos) }
        },
        "forAllSeeds" to Native { ctx, a, pos -> forAllSeeds(int(a[0], pos), a[1], ctx, pos) },
        "replay" to Native { ctx, a, pos -> replay(string(a[0], pos), a[1], ctx, pos) },
        "RuntimeStack.run" to Native { ctx, a, pos ->
            runtime(ctx.handlers, ctx.token, ctx.masked, ctx.node, ctx.exploring) { call(a[1], it, pos) }
        },
        "scope" to Native { ctx, a, pos -> scope(ctx, a[0], pos) },
        "race" to Native { ctx, a, pos -> race(ctx, a[0] as List<*>, pos) },
        "timeLimit" to Native { ctx, a, pos -> timeLimit(ctx, a[0], a[1], pos) },

        "replySlot" to Native { ctx, _, _ -> ReplySlot(ActorCell("reply", null, null, this, ctx.node)) },
        "ReplySlot.ref" to Native { _, a, _ -> (a[0] as ReplySlot).ref },
        "ReplySlot.await" to Native { ctx, a, pos ->
            val slot = a[0] as ReplySlot
            val within = duration(a[2], pos).nanos
            // Most answers come soon, and then there is no need to watch the actor.
            var soon: Any? = null
            if (slot.ref.receiveSoon(ctx.token) { soon = it }) return@Native soon
            // Whatever an actor sent before it ended is in the slot before the news of its end.
            val far = remote(a[1], ctx, pos)
            if (far != null) node(ctx, pos).watch(far, slot.ref, null, quiet = true)
            else (a[1] as ActorCell).watchedBy(slot.ref, null, quiet = true)
            var error: Any? = null
            var answer: Any? = null
            do {
                // It may have been restarted with the request still in its mailbox.
                answer = slot.ref.receive(ctx.token, slot.left(within), { error = data("TimedOut"); null }) { it }
                val end = (answer as? ActorCell.Event)?.event as DataV?
                if (end?.ctor?.name == "Down") error = data("Gone", end.fields[0])
            } while (error == null && end != null)
            if (error == null) answer else perform(failOp, arrayOf(error), ctx, pos)
        },

        "ReplySlot.close" to Native { _, a, _ -> (a[0] as ReplySlot).ref.close(normal) },

        "actorName" to Native { _, _, pos -> throw Panic("actorName must be called directly", pos) },
        "entry" to Native { _, a, pos ->
            if (a.size == 2) throw Panic("entry must be called directly", pos)
            entry(a[0], a[1], a[2] as String, a[3] as String, pos)
        },
        "childKey" to Native { _, a, pos -> ChildKeyV(string(a[0], pos)) },
        "ChildKey.name" to Native { _, a, _ -> (a[0] as ChildKeyV).name },
        // These two only change the static type.
        "ChildKey.any" to Native { _, a, _ -> a[0] },
        "ChildKey.claim" to Native { _, a, _ -> a[1] },
        "boot" to Native { _, a, pos -> BootV(a[0], a[1], bound(a[2], pos)) },
        "Boot.decide" to Native { ctx, a, pos -> call((a[0] as BootV).decide, a[1], ctx, pos) },
    )

    // ---- Deterministic runs ----

    private class SeedV(val seed: Long)

    // ---- Simulated clusters ----

    private fun nodeData(name: String) = data("Node", name)
    private fun network(pos: Pos) = Simulation.current?.cluster?.network ?: throw Panic("this is not running in a simulated cluster", pos)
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
        sim.cluster = run
        fun update(change: () -> Unit) = locked {
            change()
            run.changed.signalAll()
        }
        // All of them first, since a node can be asked before its own body starts.
        val visitors = nodes.associateWith { visitors(it, ctx.handlers, pos, ctx.exploring) }
        for (n in nodes) sim.launch("main", n) {
            try {
                runtime(ctx.handlers, CancelToken(null), false, n, ctx.exploring) {
                    val v = call(body, nodeData(n.name), it, pos)
                    update { run.results[n] = v }
                    it.token.await(run.changed) { if (run.failure != null || nodes.all(run::done)) Unit else null }
                }
            } catch (t: Throwable) {
                val exit = toExit(t, pos)
                if (exit is Killed) throw exit
                update { if (run.failure == null) run.failure = exit }
            }
            visitors.getValue(n).close()
            update { run.closed += n }
        }
        CancelToken(null).await(run.changed) {
            if (run.failure != null || nodes.all { it in run.closed || run.network.isCrashed(it) }) Unit else null
        }
        run.failure?.let { throw it }
        return nodes.map { if (it in run.results) some(run.results[it]) else none }.toPersistentList()
    }

    private fun crash(n: ClusterNode, pos: Pos) {
        network(pos) // checks that there is one
        val run = Simulation.current!!.cluster!!
        locked { run.changed.signalAll() }
        run.network.crash(n)
    }

    private fun simulate(seed: SeedV, ctx: Ctx, pos: Pos, body: () -> Any?): Any? {
        if (Simulation.current != null) throw Panic("a deterministic run cannot start another one", pos)
        val x = ctx.exploring
        val sim = Simulation(seed.seed, x?.decisions ?: Decisions(), x?.trace == true)
        try {
            return sim.run(body)
        } finally {
            x?.events?.addAll(sim.events)
        }
    }

    /** How [body] fails with [seed], or null if it does not. */
    private fun attempt(body: Any?, seed: Long, x: Exploration, ctx: Ctx, pos: Pos): Exit? {
        try {
            call(body, seed, ctx.copy(handlers = Boundary(ctx.handlers, ends = true, mailbox = false, inputs = true), exploring = x), pos)
            return null
        } catch (t: Throwable) {
            return toExit(t, pos).also { if (it is Unwind || it is Killed) throw it }
        }
    }

    /** Runs [body] with the schedule that [text] stands for, which a failure of [forAllSeeds] printed. */
    private fun replay(text: String, body: Any?, ctx: Ctx, pos: Pos) {
        val saved = SavedSchedule.of(text) ?: throw Panic("this is not a schedule that forAllSeeds has printed: ${show(text)}", pos)
        val x = Exploration(saved.seed, saved.decisions(), true)
        val exit = attempt(body, saved.seed, x, ctx, pos)
        val fits = x.decisions.fits(saved)
        if (exit != null) {
            val changed = "the program has changed since it was saved, so this is another"
            val parts = listOf(
                "the saved schedule failed: ${describe(exit)}", inputs(x, if (fits) "the inputs:" else "$changed set of inputs:"),
                schedule(x.events, if (fits) "the schedule:" else "$changed schedule:"),
            )
            throw Panic(parts.filterNotNull().joinToString("\n"), null)
        }
        // Not a failure, because whoever fixes the bug may well change what there is to decide.
        if (!fits) report("note: the program has changed since the schedule at $pos was saved, so it no longer tests the same one")
    }

    /** Runs [body] for each seed until one fails, then looks for simpler inputs and a simpler schedule with the same failure. */
    private fun forAllSeeds(count: Long, body: Any?, ctx: Ctx, pos: Pos) {
        for (seed in if (host.seed != null) listOf(host.seed) else 0 until count) {
            val first = Decisions()
            val problem = attempt(body, seed, Exploration(seed, first, false), ctx, pos) ?: continue
            val simplest = shrink(first) { list ->
                Decisions(list).takeIf { d -> attempt(body, seed, Exploration(seed, d, false), ctx, pos)?.let { alike(it, problem, first.hasInputs) } == true }
            }
            val x = Exploration(seed, Decisions(simplest), true)
            val exit = attempt(body, seed, x, ctx, pos) ?: problem
            val parts = listOf(
                "seed $seed failed: ${describe(exit)}", inputs(x, "simplest inputs found:"),
                schedule(x.events, "simplest schedule found, with ${x.decisions.scheduled} forced choice(s):"),
                "to keep it as a test: replay(\"${x.decisions.saved(seed)}\") { seed -> ... }",
            )
            throw Panic(parts.filterNotNull().joinToString("\n"), null)
        }
    }

    /** Whether two runs failed in the same way. With other [inputs], a message may well speak of other values. */
    private fun alike(a: Exit, b: Exit, inputs: Boolean) = when {
        !inputs -> describe(a) == describe(b)
        a is Panic && b is Panic -> if (a.pos == null) b.pos == null && a.msg == b.msg else a.pos == b.pos
        a is Failure && b is Failure -> if (a.error is DataV && b.error is DataV) a.error.ctor === b.error.ctor else a.pos == b.pos
        else -> false
    }

    /**
     * Looks for a simpler run than [start], which failed. [fails] runs a list of decisions, and gives those that were
     * made if it fails too. Every step makes the list shorter or one of its numbers smaller, so this comes to an end.
     */
    private fun shrink(start: Decisions, fails: (LongArray) -> Decisions?): LongArray {
        var run = start
        var best = start.list
        val end = System.nanoTime() + 5_000_000_000
        fun late() = System.nanoTime() > end
        fun works(list: LongArray): Boolean {
            run = (if (late()) null else fails(list)) ?: return false
            best = run.list
            return true
        }

        /** Replaces as many decisions as it can by 0, in ever smaller chunks. */
        fun clear() {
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
        fun cut(): Boolean {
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
        fun lower(): Boolean {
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
        fun pairs(): Boolean {
            val at = best.indices.filter { best[it] != 0L }
            if (at.size > 30) return false
            for (i in at) for (j in at) if (i < j && works(best.copyOf().also { it[i] = 0; it[j] = 0 })) return true
            return false
        }

        do clear() while (!late() && (start.hasInputs && (cut() or lower()) || pairs()))
        return best
    }

    private fun inputs(x: Exploration, title: String): String? {
        if (x.inputs.isEmpty()) return null
        val shown = x.inputs.take(40).map { (if (it.pos.file == PRELUDE) "" else "${it.pos.line}:${it.pos.col}") to brief(it.value, true) }
        val width = shown.maxOf { it.first.length }
        val more = if (x.inputs.size > shown.size) listOf("  ... ${x.inputs.size - shown.size} more") else emptyList()
        return (listOf(title) + shown.map { (at, value) -> "  ${at.padEnd(width)}  $value" } + more).joinToString("\n")
    }

    // ---- Generated inputs ----

    private fun exploring(ctx: Ctx, pos: Pos) = ctx.exploring ?: throw Panic("Gen can only be used inside forAllSeeds or replay", pos)

    /** From 0 it goes up to [to], then down from -1 to [from]; without a 0, away from it. So smaller choices are simpler numbers. */
    private fun genInt(x: Exploration, from: Long, to: Long, pos: Pos): Long {
        if (from > to) throw Panic("Gen.int needs a range, but $from is more than $to", pos)
        val options = to - from + 1
        if (options <= 0) throw Panic("the range of Gen.int is too wide", pos)
        val r = x.random
        val both = from < 0 && to >= 0
        val choice = x.decisions.draw(options) {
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

    /** Before each item there is a decision whether there is one, so an item can be taken out together with its own. */
    private fun genList(x: Exploration, max: Long, pos: Pos, item: () -> Any?): List<Any?> {
        if (max < 0) throw Panic("the longest length must not be negative, but it is $max", pos)
        // Picked by the first decision, as only one fiber decides at a time and all of them share the generator.
        val length by lazy(LazyThreadSafetyMode.NONE) { x.random.nextLong(minOf(max, Long.MAX_VALUE - 1) + 1) }
        val items = persistentListOf<Any?>().builder()
        while (items.size < max && x.decisions.draw(2) { if (items.size < length) 1 else 0 } == 1L) items += item()
        return items.build()
    }

    private fun <A> genOneOf(x: Exploration, all: List<A>, pos: Pos): A {
        if (all.isEmpty()) throw Panic("Gen.oneOf needs at least one value", pos)
        return all[x.decisions.draw(all.size.toLong()) { x.random.nextLong(all.size.toLong()) }.toInt()]
    }

    private fun schedule(events: List<Simulation.Event>, title: String): String? {
        if (events.isEmpty()) return null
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
        return "$title\n" + shown.joinToString("\n")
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
        const val PRELUDE = "prelude.krv"

        /** For `Gen.string`, the plainest first: also what programs forget to quote, and what takes more than one `Char`. */
        private val CHARACTERS = (('a'..'z') + ('A'..'Z') + ('0'..'9') + " .,:;-_/\\\"'<>&%$\n\t\u0000\u00e9\u6f22".toList()).map { it.toString() } + "\uD83D\uDE00"

        /** What `String.toDouble` takes: decimal digits, and all that a Double is printed as. */
        private val DOUBLE = Regex("[+-]?([0-9]+([.][0-9]+)?([eE][+-]?[0-9]+)?|Infinity)|NaN")

        fun describe(exit: Exit) = when (exit) {
            is Failure -> "uncaught failure: ${brief(exit.error, true, 10_000)}"
            is Panic -> exit.text() + exit.trace.joinToString("") { "\n  $it" }
            is Unwind, is Killed -> "cancelled"
        }
    }
}

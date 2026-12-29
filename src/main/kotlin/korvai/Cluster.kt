package korvai

import java.util.TreeMap
import java.util.TreeSet

/** A name for actors that means the same on every node. [type] identifies the message type by its structure. */
data class ActorNameV(val name: String, val type: String)

/** [uid] tells a node from an earlier one that had the same name. */
data class NodeId(val name: String, val uid: Long) : Comparable<NodeId> {
    override fun compareTo(other: NodeId) = compareValuesBy(this, other, { it.name }, { it.uid })
}

/**
 * An actor on another node, or one on this node that has ended. [name] is only for people. If senders have
 * to wait for room there, a node may have [window] messages to it on the way or waiting; otherwise that is 0.
 */
class RemoteRef @JvmOverloads constructor(val node: NodeId, val id: Long, val name: String, val window: Long = 0) : korvai.rt.Recipient {
    override fun equals(other: Any?) = other is RemoteRef && node == other.node && id == other.id
    override fun hashCode() = 31 * node.hashCode() + id.hashCode()
}

/** An actor on this node watching [target] on another. */
private class RemoteWatch(val target: RemoteRef, val by: ActorCell, val toMessage: Any?) {
    var end: ActorCell.OnClose? = null
}

/** [ref] holds [name] since [since]. */
private data class Claim(val name: ActorNameV, val ref: RemoteRef, val since: Long) {
    /** Every node has to pick the same winner: the older claim, then the first node by name. */
    fun beats(o: Claim) = compareValuesBy(this, o, { it.since }, { it.ref.node }) < 0
}

/** The actor behind a claim of this node's own. If another claim beats it, it is sent [lost] applied to the winner. */
private class Holder(val actor: ActorCell, val lost: Any?)

/** A [body] that other nodes can start by its [name]. [type] identifies the types of its argument and messages, and [mailbox] is for the runtime. */
class EntryV @JvmOverloads constructor(val name: String, val type: String, val body: Any?, val mailbox: Any?, val pos: Pos? = null)

/** Why an actor was not started on another node, by the name of the constructor of `SpawnError`. */
enum class SpawnProblem(val ctor: String) { UNREACHABLE("Unreachable"), NO_ENTRY("NoEntry") }

/** How a node reaches the others. Messages between two nodes arrive in order or not at all. */
interface Transport {
    /** Never waits. */
    fun send(from: ClusterNode, to: NodeId, message: ByteArray)

    /** Null if [to] keeps up with what is sent to it. If not, this is signalled once it does, or is lost. */
    fun busy(to: NodeId): WaitQueue? = null
    fun now(): Long
}

/**
 * One member of a cluster: which others it can reach, and its own copy of the names and groups. Every node tells the
 * others about its own actors only, so when a node is lost everything it said is dropped, and when it is back it says
 * it all again.
 */
class ClusterNode(val id: NodeId, private val transport: Transport, private val sys: SystemMessages) : Directory {
    val name get() = id.name
    private val peers = TreeSet<NodeId>()

    /** Every claim heard of, not only the winning one, because the winner may go away. */
    private val claims = ArrayList<Claim>()
    private val holders = HashMap<Claim, Holder>()
    private val groups = LinkedHashMap<ActorNameV, LinkedHashSet<RemoteRef>>()
    private val watches = HashMap<Long, RemoteWatch>()
    private var watchCount = 0L

    /** Those that other nodes asked for, by the number that they gave them. */
    private val watchers = TreeMap<NodeId, HashMap<Long, ActorCell.Watcher>>()

    fun reachable(): List<String> = locked { (peers.map { it.name } + name).sorted() }

    // ---- Addresses ----

    /** The actors that other nodes may know of, by [ActorCell.id]. */
    private val actors = HashMap<Long, ActorCell>()
    private var actorCount = 0L

    /** Some that have ended, to tell who asks late how they did. */
    private val ended = object : LinkedHashMap<Long, ActorCell>() {
        override fun removeEldestEntry(eldest: Map.Entry<Long, ActorCell>) = size > REMEMBER
    }

    /** What other nodes call [a]. */
    override fun address(v: Any?): RemoteRef? = (v as? ActorCell)?.let(::address)
    fun address(a: ActorCell): RemoteRef = locked {
        if (a.node !== this) return a.node?.address(a) ?: throw Panic("an actor started outside the cluster cannot be known on other nodes", null)
        val n = a.id ?: ++actorCount
        if (a.id == null) {
            a.id = n
            actors[n] = a
            a.onClose {
                actors -= n
                ended[n] = a
                for ((p, taken) in intakes) taken.remove(n)?.let { accept(p, n, it) }
            }
        }
        RemoteRef(id, n, a.name, window(a))
    }

    /** What [r] is on this node: the actor itself, if it is one of this node's. */
    override fun actorAt(r: RemoteRef): Any = if (r.node != id) r else locked { actors[r.id] ?: ended[r.id] ?: r }

    override fun constructor(type: String, name: String) = sys.constructor(type, name)
    override fun entry(name: String) = sys.entry(name)

    // ---- Status ----

    /** How many actors run on this node. */
    internal var running = 0

    fun ownNames(): Map<String, String> = locked { holders.entries.associate { (c, h) -> c.name.name to h.actor.name }.toSortedMap() }
    fun ownGroups(): Map<String, Int> = locked {
        groups.entries.map { (g, ms) -> g.name to ms.count { it.node == id } }.filter { it.second > 0 }.toMap().toSortedMap()
    }

    // ---- Starting actors elsewhere ----

    /** Starts an actor on this node, or gives null if the node is stopping. Set while the node takes requests. */
    @Volatile
    var starter: ((EntryV, Any?) -> ActorCell?)? = null

    private class Request(val to: NodeId, val answer: ActorCell)

    private val requests = HashMap<Long, Request>()
    private var requestCount = 0L

    /** Starts [e] on the node called [name] and waits for its `Ref`, or a [SpawnProblem]. */
    fun spawnOn(name: String, e: EntryV, arg: Any?, by: CancelToken): Any {
        if (name == this.name) return starter?.invoke(e, arg) ?: SpawnProblem.UNREACHABLE
        val slot = ActorCell("spawnOn", null, null, sys)
        val n = locked { ++requestCount }
        val m = message(Kind.SPAWN) { long(n); entry(e); value(arg) }
        try {
            val (to, busy) = locked {
                val to = peers.firstOrNull { it.name == name } ?: return SpawnProblem.UNREACHABLE
                requests[n] = Request(to, slot)
                to to transport.busy(to).also { if (it == null) transport.send(this, to, m) }
            }
            // If the node is lost before there is room, that is the answer.
            if (busy != null) sendTo(to, m, busy, by, null)
            return slot.receive(by, null, { null }) { it }!!
        } finally {
            locked { requests -= n }
        }
    }

    private fun spawnAsked(from: NodeId, d: Decoder, current: () -> Boolean) {
        val n = d.long()
        fun answer(a: Any) = locked {
            if (from in peers && current()) transport.send(this, from, message(Kind.SPAWNED) {
                long(n)
                bool(a is ActorCell)
                if (a is ActorCell) ref(address(a)) else byte((a as SpawnProblem).ordinal)
            })
        }
        try {
            val e = d.entry()
            val arg = d.value()
            if (locked(current)) answer(starter?.invoke(e, arg) ?: SpawnProblem.UNREACHABLE)
        } catch (e: Undecodable) {
            answer(SpawnProblem.NO_ENTRY)
        }
    }

    // ---- Names and groups ----

    /** The actor with the name, the [NodeId] of one with that name but another message type, or null. */
    fun lookup(n: ActorNameV): Any? = locked { holder(n.name)?.let { if (it.name.type == n.type) actorAt(it.ref) else it.ref.node } }

    private fun holder(name: String) = claims.filter { it.name.name == name }.reduceOrNull { a, b -> if (b.beats(a)) b else a }

    fun register(n: ActorNameV, actor: ActorCell, lost: Any?): Boolean = locked {
        val ref = address(actor)
        val held = holder(n.name)
        if (held != null) return held.name == n && held.ref == ref
        val claim = Claim(n, ref, transport.now())
        claims += claim
        holders[claim] = Holder(actor, lost)
        tellAll(claimed(claim))
        actor.onClose { giveUp(claim) }
        true
    }

    private fun giveUp(c: Claim): Holder? {
        val h = holders.remove(c) ?: return null
        claims -= c
        tellAll(message(Kind.RELEASED) { claim(c) })
        return h
    }

    private fun heardClaim(c: Claim) {
        claims += c
        for (mine in holders.keys.filter { it.name.name == c.name.name && c.beats(it) }) {
            val h = giveUp(mine)!!
            // An actor with another message type cannot be told who won, so it only loses the name.
            if (mine.name == c.name) h.actor.send(ActorCell.Event(c.ref, h.lost))
        }
    }

    fun join(group: ActorNameV, actor: ActorCell): Unit = locked {
        val ref = address(actor)
        if (!groups.getOrPut(group) { LinkedHashSet() }.add(ref)) return
        tellAll(joined(group, ref))
        actor.onClose {
            left(group, ref)
            tellAll(message(Kind.LEFT) { name(group); ref(ref) })
        }
    }

    private fun left(group: ActorNameV, ref: RemoteRef) {
        val members = groups[group] ?: return
        members -= ref
        if (members.isEmpty()) groups -= group
    }

    /** By node, so that the order is the same in every run. */
    fun members(group: ActorNameV): List<Any> = locked { groups[group].orEmpty().sortedBy { it.node }.map(::actorAt) }

    // ---- Messages and watching ----

    /**
     * Sends [message], once the connection and the actor's mailbox have room if it is to [wait]. False means that they
     * had none in time. Throws a [Panic] if it cannot be sent. Nobody is told if it does not arrive.
     */
    fun deliver(to: RemoteRef, message: Any?, by: CancelToken, timeoutNanos: Long?, wait: Boolean): Boolean {
        if (to.node == id) return true // it has ended, or [actorAt] would have found it
        val start = clock()
        val counted = wait && to.window > 0
        if (counted && !reserve(to, by, timeoutNanos)) return false
        var sent = false
        try {
            val m = message(Kind.DELIVER) { long(to.id); bool(counted); value(message) }
            sent = put(to.node, m, by, timeoutNanos?.let { it - (clock() - start) }, wait)
            return sent
        } finally {
            if (counted && !sent) locked { accepted(to, 1) }
        }
    }

    private fun put(to: NodeId, m: ByteArray, by: CancelToken, timeoutNanos: Long?, wait: Boolean): Boolean {
        val busy = locked {
            if (to !in peers) return true
            transport.busy(to).takeIf { wait } ?: return true.also { transport.send(this, to, m) }
        }
        return sendTo(to, m, busy, by, timeoutNanos)
    }

    /** Sends [m] once the connection that [busy] is of has room. False means that it had none in time. */
    private fun sendTo(to: NodeId, m: ByteArray, busy: WaitQueue, by: CancelToken, timeoutNanos: Long?): Boolean = by.await(busy, timeoutNanos) {
        if (to in peers) when (transport.busy(to)) {
            null -> transport.send(this, to, m)
            busy -> return@await null
            else -> Unit // a new connection, and what was sent before it may be lost
        }
    } != null

    // An actor that is slow must not hold up the others on its node, so the connection never waits for a mailbox. Instead,
    // each node may have a limited number of messages to one actor under way, and hears when they get into its mailbox.

    /** Messages to one actor of another node. */
    private class Flow {
        /** How many are on the way or waiting for room, as far as is known here. */
        var open = 0L
        var senders = 0
        var lost = false
        val changed = WaitQueue()
    }

    private val flows = HashMap<RemoteRef, Flow>()

    /** For each node, how many of its messages to an actor got in that it was not told of yet. */
    private val intakes = TreeMap<NodeId, HashMap<Long, Long>>()

    private fun window(a: ActorCell) = a.bound?.takeIf { it.onFull == OnFull.BLOCK }?.let { minOf(it.capacity, WINDOW) } ?: 0

    /** Waits until one more message may be on its way to [to], and counts it. */
    private fun reserve(to: RemoteRef, by: CancelToken, timeoutNanos: Long?): Boolean {
        val flow = locked {
            if (to.node !in peers) return true
            val f = flows.getOrPut(to) { Flow() }
            if (f.open < to.window) {
                f.open++
                return true
            }
            f.also { it.senders++ }
        }
        try {
            return by.await(flow.changed, timeoutNanos) { if (flow.lost || flow.open < to.window) Unit.also { flow.open++ } else null } != null
        } finally {
            locked {
                flow.senders--
                release(to, flow)
            }
        }
    }

    private fun accepted(to: RemoteRef, count: Long) {
        val f = flows[to] ?: return
        f.open = maxOf(0, f.open - count)
        f.changed.signalAll()
        release(to, f)
    }

    private fun release(to: RemoteRef, f: Flow) {
        if (f.open == 0L && f.senders == 0 && flows[to] === f) flows -= to
    }

    private fun accept(from: NodeId, actor: Long, count: Long) = transport.send(this, from, message(Kind.ACCEPTED) { long(actor); long(count) })

    private fun arrived(from: NodeId, to: Long, counted: Boolean, message: Any?) {
        val a = actors[to]
        val taken = intakes[from]
        when {
            !counted || taken == null -> a?.post(message)
            a == null -> accept(from, to, 1)
            else -> a.post(message) {
                // The connection that it came by may be gone by now.
                if (intakes[from] === taken) {
                    val n = (taken[to] ?: 0) + 1
                    if (n >= window(a) / 4) {
                        taken -= to
                        accept(from, to, n)
                    } else taken[to] = n
                }
            }
        }
    }

    fun watch(target: RemoteRef, by: ActorCell, toMessage: Any?, quiet: Boolean = false): Unit = locked {
        val w = ++watchCount
        val watch = RemoteWatch(target, by, toMessage)
        watches[w] = watch
        when (target.node) {
            id -> tell(w, sys.down(sys.stopped), last = true)
            in peers -> transport.send(this, target.node, message(Kind.WATCH) { long(w); long(target.id); bool(quiet) })
            else -> tell(w, sys.down(sys.nodeLost), last = true)
        }
        if (w in watches) watch.end = by.onClose {
            watches -= w
            if (target.node in peers) transport.send(this, target.node, message(Kind.UNWATCH) { long(w) })
        }
    }

    private fun tell(watch: Long, event: Any?, last: Boolean) {
        val w = (if (last) watches.remove(watch) else watches[watch]) ?: return
        w.by.send(ActorCell.Event(event, w.toMessage))
        if (last) w.end?.cancel()
    }

    private fun watched(from: NodeId, watch: Long, target: Long, quiet: Boolean) {
        val known = watchers[from] ?: return
        fun answer(event: Any?, last: Boolean) {
            if (last) known -= watch
            // The node may have been lost, and be back since.
            if (watchers[from] === known) transport.send(this, from, message(Kind.WATCH_EVENT) { long(watch); bool(last); blob(event(event)) })
        }
        val a = actors[target] ?: ended[target]
        if (a == null) return answer(sys.down(sys.stopped), true)
        var over = false
        val w = a.watchedBy(quiet) { event, last ->
            over = last
            answer(event, last)
        }
        if (!over) known[watch] = w
    }

    /** An actor can fail with a value that cannot be sent, but its watchers have to be told all the same. */
    private fun event(e: Any?): ByteArray {
        val sent = try {
            Encoder(this).also { it.value(e) }.toByteArray()
        } catch (_: Panic) {
            null
        } catch (_: StackOverflowError) {
            null
        }
        if (sent != null && sent.size <= MAX_EVENT) return sent
        return Encoder(this).also { it.value(sys.down(sys.crashed("it failed with a value that cannot be sent to another node: ${brief(e)}"))) }.toByteArray()
    }

    private fun event(from: NodeId, bytes: ByteArray): Any? = try {
        Decoder(bytes, this).value()
    } catch (e: Undecodable) {
        sys.down(sys.crashed("it ended on ${from.name}, which runs another version of the program: ${e.message}"))
    }

    // ---- What nodes say to each other ----

    private enum class Kind { DELIVER, WATCH, WATCH_EVENT, CLAIMED, RELEASED, JOINED, LEFT, SPAWN, SPAWNED, ACCEPTED, UNWATCH }

    private inline fun message(kind: Kind, write: Encoder.() -> Unit) = Encoder(this).also { it.byte(kind.ordinal); it.write() }.toByteArray()
    private fun tellAll(m: ByteArray) = peers.forEach { transport.send(this, it, m) }

    private fun Encoder.claim(c: Claim) {
        name(c.name)
        ref(c.ref)
        long(c.since)
    }
    private fun Decoder.claim() = Claim(name(), ref(), long())
    private fun claimed(c: Claim) = message(Kind.CLAIMED) { claim(c) }
    private fun joined(group: ActorNameV, ref: RemoteRef) = message(Kind.JOINED) { name(group); ref(ref) }

    /**
     * Handles a message, or says why it cannot and drops it. It counts only while the connection that it came through is
     * the [current] one, which is asked with the lock: [peerLost] has forgotten all that came before.
     */
    fun receive(from: NodeId, message: ByteArray, current: () -> Boolean = { true }) {
        fun apply(change: () -> Unit) = locked { if (current()) change() }
        val d = Decoder(message, this)
        try {
            when (Kind.entries.getOrNull(d.byte()) ?: throw Undecodable("a message of an unknown kind")) {
                Kind.DELIVER -> {
                    val to = d.long()
                    val counted = d.bool()
                    val m = try {
                        d.value()
                    } catch (e: Undecodable) {
                        if (counted) apply { if (from in peers) accept(from, to, 1) }
                        throw e
                    }
                    apply { arrived(from, to, counted, m) }
                }
                Kind.ACCEPTED -> apply { accepted(RemoteRef(from, d.long(), ""), d.long()) }
                Kind.WATCH -> apply { watched(from, d.long(), d.long(), d.bool()) }
                Kind.UNWATCH -> apply { watchers[from]?.remove(d.long())?.cancel() }
                Kind.WATCH_EVENT -> {
                    val w = d.long()
                    val last = d.bool()
                    val e = event(from, d.blob())
                    apply { tell(w, e, last) }
                }
                Kind.CLAIMED -> apply { heardClaim(d.claim()) }
                Kind.RELEASED -> apply { claims -= d.claim() }
                Kind.JOINED -> apply { groups.getOrPut(d.name()) { LinkedHashSet() } += d.ref() }
                Kind.LEFT -> apply { left(d.name(), d.ref()) }
                Kind.SPAWN -> spawnAsked(from, d, current)
                Kind.SPAWNED -> {
                    val n = d.long()
                    val a = if (d.bool()) d.ref() else SpawnProblem.entries.getOrNull(d.byte()) ?: throw Undecodable("an unknown answer")
                    apply { requests[n]?.takeIf { it.to == from }?.answer?.send(a) }
                }
            }
        } catch (e: Undecodable) {
            sys.report("$name dropped a message from ${from.name}, which may run another version of the program: ${e.message}")
        }
    }

    // ---- Membership ----

    fun peerUp(p: NodeId): Unit = locked {
        if (!peers.add(p)) return
        intakes[p] = HashMap()
        watchers[p] = HashMap()
        claims.filter { it in holders }.forEach { transport.send(this, p, claimed(it)) }
        for ((g, ms) in groups) ms.filter { it.node == id }.forEach { transport.send(this, p, joined(g, it)) }
    }

    /** Messages to or from [p] may have been lost, so nothing it said counts any more. */
    fun peerLost(p: NodeId): Unit = locked {
        if (!peers.remove(p)) return
        intakes -= p
        watchers.remove(p)!!.values.toList().forEach { it.cancel() }
        for (f in flows.filterKeys { it.node == p }.also { flows -= it.keys }.values) {
            f.lost = true
            f.changed.signalAll()
        }
        claims.removeIf { it.ref.node == p }
        groups.values.forEach { ms -> ms.removeIf { it.node == p } }
        groups.values.removeIf { it.isEmpty() }
        requests.values.forEach { if (it.to == p) it.answer.send(SpawnProblem.UNREACHABLE) }
        watches.filter { it.value.target.node == p }.keys.sorted().forEach { tell(it, sys.down(sys.nodeLost), last = true) }
    }

    private companion object {
        const val REMEMBER = 1_000
        const val MAX_EVENT = 1 shl 20

        /** Enough that a sender need not wait for answers to come back, unless the mailbox is full. */
        const val WINDOW = 256L
    }
}

/** Connects the nodes of a [Simulation]. Delays come from its decisions; links break only when the program says so. */
class SimulatedNetwork(private val sim: Simulation, names: List<String>, sys: SystemMessages) : Transport {
    private class Link(var up: Boolean = true) {
        /** Counts connections, so that messages of an old one can be told apart. */
        var connection = 0
        val busyUntil = HashMap<ClusterNode, Long>()
    }

    val nodes = names.map { ClusterNode(NodeId(it, 0), this, sys) }
    private val byId = nodes.associateBy { it.id }
    private val links = HashMap<Set<ClusterNode>, Link>()
    private val crashed = HashSet<ClusterNode>()

    init {
        for (a in nodes) for (b in nodes) if (a !== b) {
            links.getOrPut(setOf(a, b)) { Link() }
            a.peerUp(b.id)
        }
    }

    override fun now() = sim.now

    override fun send(from: ClusterNode, to: NodeId, message: ByteArray) = send(from, byId.getValue(to), message)

    private fun send(from: ClusterNode, to: ClusterNode, message: ByteArray) {
        val link = links.getValue(setOf(from, to))
        if (!link.up) return
        val at = maxOf(link.busyUntil[to] ?: 0, sim.now + DELAYS[sim.choose(DELAYS.size)] * MILLI)
        link.busyUntil[to] = at
        val connection = link.connection
        sim.after(at - sim.now) { if (link.connection == connection) to.receive(from.id, message) }
    }

    fun partition(a: ClusterNode, b: ClusterNode) {
        val link = links[setOf(a, b)] ?: return
        if (!link.up) return
        link.up = false
        val connection = ++link.connection
        for ((x, y) in listOf(a to b, b to a))
            sim.after((SUSPECT_AFTER + 500L * sim.choose(3)) * MILLI) { if (link.connection == connection) x.peerLost(y.id) }
    }

    fun heal(a: ClusterNode, b: ClusterNode) {
        val link = links[setOf(a, b)] ?: return
        if (link.up || a in crashed || b in crashed) return
        link.up = true
        link.connection++
        link.busyUntil.clear()
        for ((x, y) in listOf(a to b, b to a)) x.peerLost(y.id)
        for ((x, y) in listOf(a to b, b to a)) x.peerUp(y.id)
    }

    /** Stops [n] without warning. The caller must not count on returning, since it may be on that node. */
    fun crash(n: ClusterNode) {
        if (!crashed.add(n)) return
        nodes.forEach { if (it !== n) partition(n, it) }
        sim.kill(n)
    }

    fun isCrashed(n: ClusterNode) = n in crashed

    private companion object {
        const val MILLI = 1_000_000L
        val DELAYS = longArrayOf(1, 3, 10, 40)

        /** How long a node goes unheard before the others give it up, in milliseconds. */
        const val SUSPECT_AFTER = 5_000L
    }
}

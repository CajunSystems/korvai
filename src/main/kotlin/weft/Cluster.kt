package weft

import java.util.TreeMap

/** A name for actors that means the same on every node. [type] identifies the message type by its structure. */
data class ActorNameV(val name: String, val type: String)

/** What one node says to another. */
sealed interface NodeMessage
class Deliver(val to: ActorCell, val message: Any?) : NodeMessage
class WatchRequest(val watch: RemoteWatch) : NodeMessage
class WatchEvent(val watch: RemoteWatch, val event: Any?, val last: Boolean) : NodeMessage
class Claimed(val claim: Claim) : NodeMessage
class Released(val claim: Claim) : NodeMessage
class Joined(val group: ActorNameV, val member: ActorCell) : NodeMessage
class Left(val group: ActorNameV, val member: ActorCell) : NodeMessage

/** An actor on this node watching [target] on another. */
class RemoteWatch(val target: ActorCell, val by: ActorCell, val toMessage: Any?) {
    var over = false
}

/** [ref] holds [name] since [since]. If another claim beats it, [ref] is sent [lost] applied to the winner. */
class Claim(val name: ActorNameV, val ref: ActorCell, val since: Long, val lost: Any?) {
    val node get() = ref.node!!

    /** Every node has to pick the same winner: the older claim, then the first node by name. */
    fun beats(o: Claim) = compareValuesBy(this, o, { it.since }, { it.node.name }) < 0
}

/** How a node reaches the others. Messages between two nodes arrive in order or not at all. */
interface Transport {
    fun send(from: ClusterNode, to: ClusterNode, m: NodeMessage)
    fun now(): Long
}

/**
 * One member of a cluster: which others it can reach, and its own copy of the names and groups. Every node tells the
 * others about its own actors only, so when a node is lost everything it said is dropped, and when it is back it says
 * it all again.
 */
class ClusterNode(val name: String, private val transport: Transport, private val sys: SystemMessages) {
    private val peers = TreeMap<String, ClusterNode>()
    /** Every claim heard of, not only the winning one, because the winner may go away. */
    private val claims = ArrayList<Claim>()
    private val groups = LinkedHashMap<ActorNameV, LinkedHashSet<ActorCell>>()
    private val watches = ArrayList<RemoteWatch>()

    fun reachable(): List<String> = (peers.keys + name).sorted()

    fun send(to: ClusterNode, m: NodeMessage) = transport.send(this, to, m)
    private fun tellAll(m: NodeMessage) = peers.values.forEach { send(it, m) }

    // ---- Names and groups ----

    fun lookup(n: ActorNameV, pos: Pos): ActorCell? = claimOf(n, pos)?.ref

    private fun holder(name: String) = claims.filter { it.name.name == name }.reduceOrNull { a, b -> if (b.beats(a)) b else a }

    private fun claimOf(n: ActorNameV, pos: Pos): Claim? {
        val c = holder(n.name) ?: return null
        if (c.name.type != n.type) throw Panic("the name '${n.name}' belongs to an actor on ${c.node.name} with a different message type", pos)
        return c
    }

    fun register(n: ActorNameV, ref: ActorCell, lost: Any?, pos: Pos): Boolean {
        val held = claimOf(n, pos)
        if (held != null) return held.ref === ref
        val claim = Claim(n, ref, transport.now(), lost)
        claims += claim
        tellAll(Claimed(claim))
        ref.onClose { giveUp(claim) }
        return true
    }

    private fun giveUp(c: Claim) {
        if (claims.remove(c)) tellAll(Released(c))
    }

    private fun claimed(c: Claim) {
        claims += c
        for (mine in claims.filter { it.node === this && it.name.name == c.name.name && c.beats(it) }) {
            giveUp(mine)
            // An actor with another message type cannot be told who won, so it only loses the name.
            if (mine.name == c.name) mine.ref.send(ActorCell.Event(c.ref, mine.lost))
        }
    }

    fun join(group: ActorNameV, ref: ActorCell) {
        if (!groups.getOrPut(group) { LinkedHashSet() }.add(ref)) return
        tellAll(Joined(group, ref))
        ref.onClose {
            groups[group]?.remove(ref)
            tellAll(Left(group, ref))
        }
    }

    /** Members on this node first come first, then the others by node, so that the order is the same in every run. */
    fun members(group: ActorNameV): List<ActorCell> = groups[group].orEmpty().sortedBy { it.node!!.name }

    // ---- Watching ----

    fun watch(target: ActorCell, by: ActorCell, toMessage: Any?) {
        val w = RemoteWatch(target, by, toMessage)
        watches += w
        if (target.node!!.name in peers) send(target.node, WatchRequest(w)) else lost(w)
    }

    private fun tell(w: RemoteWatch, event: Any?, last: Boolean) {
        if (w.over) return
        w.over = last
        if (last) watches -= w
        w.by.send(ActorCell.Event(event, w.toMessage))
    }

    private fun lost(w: RemoteWatch) = tell(w, sys.down(sys.nodeLost), last = true)

    // ---- Membership ----

    fun receive(from: ClusterNode, m: NodeMessage) {
        when (m) {
            is Deliver -> m.to.send(m.message)
            is WatchRequest -> m.watch.target.watchedBy { event, last -> send(from, WatchEvent(m.watch, event, last)) }
            is WatchEvent -> tell(m.watch, m.event, m.last)
            is Claimed -> claimed(m.claim)
            is Released -> claims -= m.claim
            is Joined -> groups.getOrPut(m.group) { LinkedHashSet() } += m.member
            is Left -> groups[m.group]?.remove(m.member)
        }
    }

    fun peerUp(p: ClusterNode) {
        if (peers.put(p.name, p) != null) return
        claims.filter { it.node === this }.forEach { send(p, Claimed(it)) }
        for ((g, ms) in groups) ms.filter { it.node === this }.forEach { send(p, Joined(g, it)) }
    }

    /** Messages to or from [p] may have been lost, so nothing it said counts any more. */
    fun peerLost(p: ClusterNode) {
        if (peers.remove(p.name) == null) return
        claims.removeIf { it.node === p }
        groups.values.forEach { ms -> ms.removeIf { it.node === p } }
        watches.filter { it.target.node === p }.forEach(::lost)
    }
}

/** Connects the nodes of a [Simulation]. Delays come from its decisions; links break only when the program says so. */
class SimulatedNetwork(private val sim: Simulation, names: List<String>, sys: SystemMessages) : Transport {
    private class Link(var up: Boolean = true) {
        /** Counts connections, so that messages of an old one can be told apart. */
        var connection = 0
        val busyUntil = HashMap<ClusterNode, Long>()
    }

    val nodes = names.map { ClusterNode(it, this, sys) }
    private val links = HashMap<Set<ClusterNode>, Link>()
    private val crashed = HashSet<ClusterNode>()

    init {
        for (a in nodes) for (b in nodes) if (a !== b) {
            links.getOrPut(setOf(a, b)) { Link() }
            a.peerUp(b)
        }
    }

    override fun now() = sim.now

    override fun send(from: ClusterNode, to: ClusterNode, m: NodeMessage) {
        val link = links.getValue(setOf(from, to))
        if (!link.up) return
        val at = maxOf(link.busyUntil[to] ?: 0, sim.now + DELAYS[sim.choose(DELAYS.size)] * MILLI)
        link.busyUntil[to] = at
        val connection = link.connection
        sim.after(at - sim.now) { if (link.connection == connection) to.receive(from, m) }
    }

    fun partition(a: ClusterNode, b: ClusterNode) {
        val link = links[setOf(a, b)] ?: return
        if (!link.up) return
        link.up = false
        val connection = ++link.connection
        for ((x, y) in listOf(a to b, b to a))
            sim.after((SUSPECT_AFTER + 500L * sim.choose(3)) * MILLI) { if (link.connection == connection) x.peerLost(y) }
    }

    fun heal(a: ClusterNode, b: ClusterNode) {
        val link = links[setOf(a, b)] ?: return
        if (link.up || a in crashed || b in crashed) return
        link.up = true
        link.connection++
        link.busyUntil.clear()
        for ((x, y) in listOf(a to b, b to a)) x.peerLost(y)
        for ((x, y) in listOf(a to b, b to a)) x.peerUp(y)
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

package korvai

import java.io.IOException
import java.io.PrintStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** What a node says about what runs there, with its [fullest] mailboxes. */
class NodeMetrics(val waiting: Long, val failures: Long, val restarts: Long, val fullest: List<Pair<String, Long>>)

/** What a node says about itself. The others it is connected to come with the address at which it reaches them. */
class NodeStatus(
    val id: NodeId, val cluster: String, val address: Address, val upMillis: Long, val actors: Int, val peers: Map<NodeId, Address?>,
    /** The names that its actors hold, with those actors. */
    val names: Map<String, String>,
    /** The groups that its actors are in, with how many are. */
    val groups: Map<String, Int>,
    /** Null if the node or whoever asks it is older than these. */
    val metrics: NodeMetrics?,
) {
    fun toByteArray() = Output().run {
        fun at(a: Address) {
            string(a.host)
            count(a.port)
        }
        string(id.name)
        fixed(id.uid)
        string(cluster)
        at(address)
        long(upMillis)
        count(actors)
        count(peers.size)
        for ((p, a) in peers) {
            string(p.name)
            fixed(p.uid)
            bool(a != null)
            if (a != null) at(a)
        }
        count(names.size)
        for ((n, a) in names) { string(n); string(a) }
        count(groups.size)
        for ((g, n) in groups) { string(g); count(n) }
        if (metrics != null) {
            long(metrics.waiting)
            long(metrics.failures)
            long(metrics.restarts)
            count(metrics.fullest.size)
            for ((a, n) in metrics.fullest) { string(a); long(n) }
        }
        toByteArray()
    }

    companion object {
        /** What a [Hello] that asks for this has for its port, since 0.6. Without that it gets no [metrics], as it would not expect them. */
        const val WITH_METRICS = 1

        fun read(bytes: ByteArray) = Input(bytes).run {
            fun at() = Address(string(), long().toInt())
            fun <A, B> map(key: () -> A, value: () -> B): Map<A, B> {
                val n = count()
                return buildMap { repeat(n) { put(key(), value()) } }
            }
            NodeStatus(
                NodeId(string(), fixed()), string(), at(), long(), long().toInt(), map({ NodeId(string(), fixed()) }) { if (bool()) at() else null },
                map(::string, ::string), map(::string) { long().toInt() },
                if (atEnd()) null else NodeMetrics(long(), long(), long(), List(count()) { string() to long() }),
            ).also { if (!atEnd()) throw Undecodable("there is more than expected") }
        }
    }
}

/** What was found out about the clusters that could be asked. */
class StatusReport(val silent: List<Silent>, val clusters: List<Cluster>) {
    /** An address where nobody answered as a node should. */
    class Silent(val address: Address, val problem: String)

    /** [status] is null for a node that is only known from others, and [address] if none of them can say where it is. */
    class Node(val name: String, val address: Address?, val status: NodeStatus?) {
        val connectedTo get() = status?.peers?.keys?.sorted()?.map { it.name }
    }

    class Name(val name: String, val actor: String, val node: String)
    class Group(val name: String, val node: String, val actors: Int)
    class Cluster(val name: String, val nodes: List<Node>, val names: List<Name>, val groups: List<Group>, val problems: List<String>, val notes: List<String>)

    val well get() = clusters.isNotEmpty() && silent.isEmpty() && clusters.all { it.problems.isEmpty() }

    /** For people. [nobody] is what to say if there is nothing else. */
    fun print(out: PrintStream, nobody: String) {
        for (s in silent) out.println("${s.address} does not answer: ${s.problem}")
        if (clusters.isEmpty() && silent.isEmpty()) out.println(nobody)
        for (c in clusters) print(c, out)
    }

    private fun print(c: Cluster, out: PrintStream) {
        out.println("cluster ${c.name}: ${c.nodes.size} node${if (c.nodes.size == 1) "" else "s"}")
        val rows = listOf(listOf("NODE", "ADDRESS", "UP", "ACTORS", "WAITING", "FAILURES", "RESTARTS", "CONNECTED TO")) + c.nodes.map { n ->
            listOf(
                n.name, "${n.address ?: "?"}", n.status?.let { time(it.upMillis) } ?: "?", "${n.status?.actors ?: "?"}",
                "${n.status?.metrics?.waiting ?: "?"}", "${n.status?.metrics?.failures ?: "?"}", "${n.status?.metrics?.restarts ?: "?"}",
                n.connectedTo?.let { it.joinToString().ifEmpty { "-" } } ?: "?",
            )
        }
        val widths = rows[0].indices.map { i -> rows.maxOf { it[i].length } }
        for (r in rows) out.println("  " + r.withIndex().joinToString("  ") { (i, cell) -> cell.padEnd(widths[i]) }.trimEnd())
        val full = c.nodes.filter { !it.status?.metrics?.fullest.isNullOrEmpty() }
        if (full.isNotEmpty()) out.println("fullest mailboxes")
        for (n in full) out.println("  ${n.name}: ${n.status!!.metrics!!.fullest.joinToString { (a, w) -> "$a $w" }}")
        if (c.names.isNotEmpty()) out.println("names")
        for ((n, held) in c.names.groupBy { it.name }) out.println("  $n: ${held.joinToString { "${it.actor} on ${it.node}" }}")
        if (c.groups.isNotEmpty()) out.println("groups")
        for ((g, at) in c.groups.groupBy { it.name }) out.println("  $g: ${at.joinToString { if (it.actors == 1) it.node else "${it.node} (${it.actors})" }}")
        for (p in c.problems) out.println("problem: $p")
        for (n in c.notes) out.println("note: $n")
    }

    private fun time(millis: Long): String {
        val s = millis / 1_000
        return when {
            s < 60 -> "${s}s"
            s < 3_600 -> "${s / 60}m ${s % 60}s"
            s < 86_400 -> "${s / 3_600}h ${s / 60 % 60}m"
            else -> "${s / 86_400}d ${s / 3_600 % 24}h"
        }
    }

    /** For programs. What is not known is null. */
    fun json(): String {
        fun list(items: List<String>) = items.joinToString(", ", "[", "]")
        fun obj(vararg fields: Pair<String, Any?>) = fields.joinToString(", ", "{", "}") { (k, v) -> "\"$k\": $v" }
        fun text(s: Any?) = s?.let { json("$it") }
        return obj(
            "ok" to well,
            "unreachable" to list(silent.map { obj("address" to text(it.address), "problem" to text(it.problem)) }),
            "clusters" to list(clusters.map { c ->
                obj(
                    "name" to text(c.name),
                    "nodes" to list(c.nodes.map { n ->
                        obj(
                            "name" to text(n.name), "address" to text(n.address), "upMillis" to n.status?.upMillis, "actors" to n.status?.actors,
                            "waiting" to n.status?.metrics?.waiting, "failures" to n.status?.metrics?.failures, "restarts" to n.status?.metrics?.restarts,
                            "fullest" to n.status?.metrics?.fullest?.let { l -> list(l.map { (a, w) -> obj("actor" to text(a), "waiting" to w) }) },
                            "connectedTo" to n.connectedTo?.let { l -> list(l.map(::json)) },
                        )
                    }),
                    "names" to list(c.names.map { obj("name" to text(it.name), "actor" to text(it.actor), "node" to text(it.node)) }),
                    "groups" to list(c.groups.map { obj("name" to text(it.name), "node" to text(it.node), "actors" to it.actors) }),
                    "problems" to list(c.problems.map(::json)),
                    "notes" to list(c.notes.map(::json)),
                )
            }),
        )
    }
}

/** Asks the nodes of the clusters that can be found how they are doing, without joining. */
class ClusterStatus(private val home: ClusterHome) {
    private class Asked(val at: Address, val status: NodeStatus?, val problem: String?, val gone: Boolean = false)

    private val tls by lazy { Tls(home.secret) }

    private fun ask(at: Address): Asked = try {
        Socket().use { s ->
            s.connect(InetSocketAddress(at.host, at.port), TIMEOUT_MILLIS)
            s.soTimeout = TIMEOUT_MILLIS
            val c = Channel(tls, s, client = true, Hello(Purpose.STATUS, "", NodeId("", 0), false, "", NodeStatus.WITH_METRICS), home.secretFile)
            Asked(at, NodeStatus.read(c.read(MAX_STATUS)), null)
        }
    } catch (e: IOException) {
        Asked(at, null, e.message ?: "no answer", e is ConnectException)
    } catch (e: Refused) {
        Asked(at, null, e.message)
    } catch (e: Undecodable) {
        Asked(at, null, "it does not speak like a node: ${e.message}")
    }

    /**
     * What the nodes at [known] and those they are connected to say, or without any the nodes on this machine. Only of the
     * cluster called [only], if given.
     */
    fun report(known: List<Address>, only: String?): StatusReport {
        val asked = HashMap<Address, Asked>()
        val found = LinkedHashMap<NodeId, Asked>()
        val pool = Executors.newVirtualThreadPerTaskExecutor()
        var next: Collection<Address> = known.ifEmpty { home.nodes(only) }
        while (next.isNotEmpty()) {
            val answers = pool.invokeAll(next.map { Callable { ask(it) } }).map { it.get() }
            next = LinkedHashSet<Address>().apply {
                for (a in answers) {
                    asked[a.at] = a
                    val s = a.status ?: continue
                    if (only != null && s.cluster != only || found.putIfAbsent(s.id, a) != null) continue
                    // An address on this machine means nothing if it comes from another.
                    for (p in s.peers.values) if (p != null && (!isLocal(p) || isLocal(a.at))) add(p)
                }
                removeAll(asked.keys)
            }
        }
        pool.shutdown()

        val met = found.values.flatMap { it.status!!.peers.values }.toSet()
        // A node that was killed leaves its file behind.
        val silent = asked.values.filter { it.status == null && !(known.isEmpty() && it.gone && it.at !in met) }
        return StatusReport(
            silent.map { StatusReport.Silent(it.at, it.problem!!) },
            found.values.groupBy { it.status!!.cluster }.toSortedMap().map { (name, nodes) -> cluster(name, nodes) },
        )
    }

    private fun isLocal(a: Address) = InetAddress.getByName(a.host).isLoopbackAddress

    private fun cluster(name: String, asked: List<Asked>): StatusReport.Cluster {
        val nodes = asked.sortedBy { it.status!!.id }
        val all = nodes.map { it.status!! }
        val silent = all.flatMap { it.peers.keys }.toSortedSet() - all.map { it.id }.toSet()
        val names = all.flatMap { s -> s.names.map { (n, actor) -> StatusReport.Name(n, actor, s.id.name) } }.sortedBy { it.name }
        val problems = ArrayList<String>()
        all.forEachIndexed { i, a ->
            for (b in all.drop(i + 1)) if (b.id !in a.peers || a.id !in b.peers) problems += "${a.id.name} and ${b.id.name} are not connected"
        }
        for ((n, held) in names.groupBy { it.name }) if (held.size > 1) problems += "the name '$n' is held twice"
        return StatusReport.Cluster(
            name,
            nodes.map { n ->
                val s = n.status!!
                // Where others reach it says more than an address that only works on its own machine.
                StatusReport.Node(s.id.name, all.mapNotNull { it.peers[s.id] }.firstOrNull { !isLocal(it) } ?: n.at, s)
            } + silent.map { p -> StatusReport.Node(p.name, all.firstNotNullOfOrNull { it.peers[p] }, null) },
            names,
            all.flatMap { s -> s.groups.map { (g, n) -> StatusReport.Group(g, s.id.name, n) } }.sortedBy { it.name },
            problems,
            silent.filter { p -> all.all { it.peers[p]?.let(::isLocal) != false } }.map { "${it.name} can only be asked on its own machine" },
        )
    }

    companion object {
        private const val TIMEOUT_MILLIS = 3_000
        private const val MAX_STATUS = 16 shl 20

        /** Runs `cluster status` with the options [args]. */
        fun main(args: List<String>, home: ClusterHome = ClusterHome.ofUser(), out: PrintStream = System.out): Boolean {
            val options = ClusterOptions()
            var json = false
            var i = 0
            while (i < args.size) {
                if (args[i] == "--json") {
                    json = true
                    i++
                    continue
                }
                if (args[i] !in setOf("--cluster", "--join", "--discover") || !options.take(args[i], args.getOrNull(i + 1)))
                    throw Panic("cluster status does not take ${args[i]}", null)
                i += 2
            }
            val (known, only) = options.places()
            // Without an address that --discover found, there is nobody to ask.
            val report = if (known != null && known.isEmpty()) StatusReport(emptyList(), emptyList()) else ClusterStatus(home).report(known.orEmpty(), only)
            if (json) out.println(report.json())
            else report.print(out, if (known == null) "no nodes are running on this machine" + (only?.let { " in cluster $it" } ?: "") else "no nodes found")
            return report.well
        }
    }
}

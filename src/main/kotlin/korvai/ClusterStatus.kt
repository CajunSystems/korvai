package korvai

import java.io.IOException
import java.io.PrintStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** What a node says about itself. The others it is connected to come with the address at which it reaches them. */
class NodeStatus(
    val id: NodeId, val cluster: String, val address: Address, val upMillis: Long, val actors: Int, val peers: Map<NodeId, Address?>,
    /** The names that its actors hold, with those actors. */
    val names: Map<String, String>,
    /** The groups that its actors are in, with how many are. */
    val groups: Map<String, Int>,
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
        toByteArray()
    }

    companion object {
        fun read(bytes: ByteArray) = Input(bytes).run {
            fun at() = Address(string(), long().toInt())
            fun <A, B> map(key: () -> A, value: () -> B): Map<A, B> {
                val n = count()
                return buildMap { repeat(n) { put(key(), value()) } }
            }
            NodeStatus(
                NodeId(string(), fixed()), string(), at(), long(), long().toInt(), map({ NodeId(string(), fixed()) }) { if (bool()) at() else null },
                map(::string, ::string), map(::string) { long().toInt() },
            ).also { if (!atEnd()) throw Undecodable("there is more than expected") }
        }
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
            val c = Channel(tls, s, client = true, Hello(Purpose.STATUS, "", NodeId("", 0), false, "", 0), home.secretFile)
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
     * Prints what the nodes at [known] and those they are connected to say, or without any the nodes on this machine.
     * Only of the cluster called [only], if given. Returns whether all is well.
     */
    fun print(known: List<Address>, only: String?, out: PrintStream): Boolean {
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

        var well = true
        val met = found.values.flatMap { it.status!!.peers.values }.toSet()
        for (a in asked.values) {
            // A node that was killed leaves its file behind.
            if (a.status != null || known.isEmpty() && a.gone && a.at !in met) continue
            out.println("${a.at} does not answer: ${a.problem}")
            well = false
        }
        if (found.isEmpty()) {
            if (well) out.println(if (known.isEmpty()) "no nodes are running on this machine" + (only?.let { " in cluster $it" } ?: "") else "no nodes found")
            return false
        }
        for ((name, nodes) in found.values.groupBy { it.status!!.cluster }.toSortedMap()) if (!print(name, nodes, out)) well = false
        return well
    }

    private fun isLocal(a: Address) = InetAddress.getByName(a.host).isLoopbackAddress

    private fun print(cluster: String, asked: List<Asked>, out: PrintStream): Boolean {
        val nodes = asked.sortedBy { it.status!!.id }
        val all = nodes.map { it.status!! }
        val ids = all.map { it.id }.toSet()
        val silent = all.flatMap { it.peers.keys }.toSortedSet() - ids
        out.println("cluster $cluster: ${count(ids.size + silent.size, "node")}")

        val rows = arrayListOf(listOf("NODE", "ADDRESS", "UP", "ACTORS", "CONNECTED TO"))
        for (n in nodes) {
            val s = n.status!!
            // Where others reach it says more than an address that only works on its own machine.
            val at = all.mapNotNull { it.peers[s.id] }.firstOrNull { !isLocal(it) } ?: n.at
            rows += listOf(s.id.name, "$at", time(s.upMillis), "${s.actors}", s.peers.keys.sorted().joinToString(", ") { it.name }.ifEmpty { "-" })
        }
        for (p in silent) rows += listOf(p.name, "${all.firstNotNullOfOrNull { it.peers[p] } ?: "?"}", "?", "?", "?")
        val widths = rows[0].indices.map { i -> rows.maxOf { it[i].length } }
        for (r in rows) out.println("  " + r.withIndex().joinToString("  ") { (i, c) -> c.padEnd(widths[i]) }.trimEnd())

        val names = all.flatMap { s -> s.names.map { (n, actor) -> n to "$actor on ${s.id.name}" } }.groupBy({ it.first }, { it.second }).toSortedMap()
        if (names.isNotEmpty()) out.println("names")
        for ((n, at) in names) out.println("  $n: ${at.joinToString()}")
        val groups = all.flatMap { s -> s.groups.map { (g, n) -> g to if (n == 1) s.id.name else "${s.id.name} ($n)" } }.groupBy({ it.first }, { it.second }).toSortedMap()
        if (groups.isNotEmpty()) out.println("groups")
        for ((g, at) in groups) out.println("  $g: ${at.joinToString()}")

        val problems = ArrayList<String>()
        all.forEachIndexed { i, a ->
            for (b in all.drop(i + 1)) if (b.id !in a.peers || a.id !in b.peers) problems += "${a.id.name} and ${b.id.name} are not connected"
        }
        for ((n, at) in names) if (at.size > 1) problems += "the name '$n' is held twice"
        for (p in problems) out.println("problem: $p")
        for (p in silent) if (all.all { it.peers[p]?.let(::isLocal) != false }) out.println("note: ${p.name} can only be asked on its own machine")
        return problems.isEmpty()
    }

    private fun count(n: Int, what: String) = "$n $what" + if (n == 1) "" else "s"

    private fun time(millis: Long): String {
        val s = millis / 1_000
        return when {
            s < 60 -> "${s}s"
            s < 3_600 -> "${s / 60}m ${s % 60}s"
            s < 86_400 -> "${s / 3_600}h ${s / 60 % 60}m"
            else -> "${s / 86_400}d ${s / 3_600 % 24}h"
        }
    }

    companion object {
        private const val TIMEOUT_MILLIS = 3_000
        private const val MAX_STATUS = 16 shl 20

        /** Runs `cluster status` with the options [args]. */
        fun main(args: List<String>, home: ClusterHome = ClusterHome.ofUser(), out: PrintStream = System.out): Boolean {
            val options = ClusterOptions()
            for (i in args.indices step 2) if (args[i] !in setOf("--cluster", "--join", "--discover") || !options.take(args[i], args.getOrNull(i + 1)))
                throw Panic("cluster status does not take ${args[i]}", null)
            val (known, only) = options.places()
            if (known != null && known.isEmpty()) {
                out.println("no nodes found")
                return false
            }
            return ClusterStatus(home).print(known.orEmpty(), only, out)
        }
    }
}

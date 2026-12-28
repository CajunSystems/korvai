package korvai

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

data class Address(val host: String, val port: Int) {
    override fun toString() = if (':' in host) "[$host]:$port" else "$host:$port"
}

/** What a node was started with. */
class ClusterConfig(
    val node: String,
    /** Nodes only talk to those of the same cluster. */
    val cluster: String,
    /** Where to take connections; port 0 is any free one. */
    val listen: Address,
    /** Members to look for besides those on this machine. */
    val join: List<Address>,
    val home: ClusterHome,
    val discover: Discovery? = null,
)

/** Finds members by a [name] that stands for the addresses of all of them, as that of a headless service in Kubernetes. */
class Discovery(val name: String, val port: Int, private val resolve: (String) -> List<String> = ::lookUp) {
    /** None if there is no such name, which is so until the first node is up. */
    fun find(): List<Address> = resolve(name).map { Address(it, port) }

    private companion object {
        fun lookUp(name: String) = try {
            InetAddress.getAllByName(name).map { it.hostAddress }
        } catch (_: UnknownHostException) {
            emptyList()
        }
    }
}

/**
 * A member of a cluster of processes. Every two nodes have one connection, whichever of them made it, and a node that
 * hears of others connects to them too.
 *
 * Whether two nodes are connected is for the one with the lower [NodeId] to decide, the arbiter. Otherwise two that call
 * each other at the same time could each drop the connection that the other kept.
 */
class LiveCluster(private val config: ClusterConfig, private val sys: SystemMessages) : Transport {
    private val id = NodeId(config.node, SecureRandom().nextLong())
    val node = ClusterNode(id, this, sys)
    private val tls = Tls(config.home.secret)
    private val server = ServerSocket()

    /** Where this node takes connections. */
    lateinit var address: Address
        private set

    // All of these are guarded by the runtimeLock.
    private val links = HashMap<NodeId, Link>()
    private val targets = LinkedHashMap<Address, Target>()
    private var settled = false
    private var stopping = false
    private val complaints = HashSet<String>()

    /** Addresses that turned out to be this node's. */
    private val own = HashSet<Address>()

    /** Whether the first search for members is still going on. */
    private var searching = config.discover != null
    private val started = System.nanoTime()

    /** An address that a member may have. */
    private class Target {
        var id: NodeId? = null
        var calling = false
        var failures = 0
        var next = 0L

        /** When it was last known to be of use. */
        var seen = System.nanoTime()
        var complaint: String? = null
        var refusal: Refused? = null

        /** Nobody was reached yet, though somebody may be there. */
        val untried get() = failures == 0 && id == null
    }

    // ---- Life ----

    /** Joins the cluster. Returns once every member known so far has been tried, or throws a [Panic]. */
    fun start() {
        try {
            server.bind(InetSocketAddress(config.listen.host, config.listen.port))
        } catch (e: IOException) {
            throw Panic("cannot listen on ${config.listen}: ${e.message}", null)
        }
        // Numeric, since a name could mean something else on another machine.
        address = Address(server.inetAddress.hostAddress, server.localPort)
        // The name first, so that of two nodes that start at once at least one sees the other.
        val others = config.home.announce(config.cluster, id, if (server.inetAddress.isAnyLocalAddress) Address(LOOPBACK, address.port) else address)
        locked { (config.join + others).forEach { targets[it] = Target() } }
        thread(isDaemon = true, name = "korvai-accept") { accept() }
        thread(isDaemon = true, name = "korvai-connect") { connect() }
        config.discover?.let { thread(isDaemon = true, name = "korvai-discover") { discover(it) } }

        val deadline = System.nanoTime() + START_WAIT
        while (true) {
            val refusal = locked {
                val refusal = targets.values.firstNotNullOfOrNull { it.refusal }
                // Of nodes that start at once with one name, the first by id stays. Otherwise, one that has just died can
                // seem to hold its name for a while.
                val final = refusal?.holder?.let { it.settled || it.id < id } ?: false
                val over = System.nanoTime() >= deadline
                if (!final && !over && (refusal != null || searching || targets.values.any { it.untried })) return@locked null to false
                settled = refusal == null
                refusal to true
            }
            if (!refusal.second) {
                Thread.sleep(5)
                continue
            }
            val why = refusal.first ?: return
            stop()
            throw Panic(why.message!!, null)
        }
    }

    /** Leaves the cluster, once what was sent is on its way. */
    fun stop() {
        val open = locked {
            stopping = true
            links.values.toList()
        }
        config.home.withdraw(config.cluster, id)
        closeQuietly(server)
        open.forEach { it.goodbye() }
        val deadline = System.nanoTime() + STOP_WAIT
        open.forEach { it.awaitEnd(deadline) }
    }

    // ---- Transport ----

    override fun now() = System.currentTimeMillis() * 1_000_000

    override fun send(from: ClusterNode, to: NodeId, message: ByteArray) = locked { links[to]?.send(Frame.MESSAGE, message) ?: Unit }

    override fun busy(to: NodeId) = links[to]?.let { l -> l.room.takeIf { l.full } }

    // ---- Finding others ----

    /** Those that have called and not shown yet that they know the secret, the first one first. */
    private val strangers = LinkedHashSet<Socket>()

    /**
     * Notes that [s] has called. If there are too many, the one that has waited longest has to go, of the address that has
     * the most. So whoever only occupies places cannot keep a member out.
     */
    private fun met(s: Socket) {
        val dropped = synchronized(strangers) {
            strangers += s
            if (strangers.size <= MAX_STRANGERS) null
            else strangers.groupBy { it.inetAddress }.values.maxBy { it.size }.first().also { strangers -= it }
        }
        dropped?.let(::closeQuietly)
    }

    private fun known(s: Socket) = synchronized(strangers) { strangers -= s }

    private fun accept() {
        while (true) {
            val s = try {
                server.accept()
            } catch (_: IOException) {
                if (server.isClosed) return
                Thread.sleep(100) // such as when there are too many open files
                continue
            }
            met(s)
            thread(isDaemon = true, name = "korvai-greet") {
                try {
                    greet(s, client = false)
                } catch (_: IOException) {
                    // Whoever called finds out from its own side.
                } catch (e: Refused) {
                    val text = "node ${id.name} turned away ${s.inetAddress.hostAddress}: ${e.message}"
                    // Whoever it is will keep trying.
                    if (e.report && locked { complaints.size < MAX_COMPLAINTS && complaints.add(text) }) sys.report(text)
                } finally {
                    known(s)
                }
            }
        }
    }

    /** Calls the members that this node is not connected to. */
    private fun connect() {
        while (true) {
            val due = locked {
                if (stopping) return
                val now = System.nanoTime()
                targets.filterValues { !it.calling && it.next <= now && it.id !in links }.onEach { it.value.calling = true }
            }
            for ((a, t) in due) thread(isDaemon = true, name = "korvai-call-$a") { call(a, t) }
            Thread.sleep(20)
        }
    }

    /** Looks for members again and again, since they come and go. */
    private fun discover(by: Discovery) {
        var before = emptySet<Address>()
        while (true) {
            val found = by.find().toSet()
            val alone = locked {
                if (stopping) return
                for (a in found) if (a !in own) targets.getOrPut(a) { Target() }.seen = System.nanoTime()
                // A node that is not in the list any more is gone for good, unless it is still connected.
                targets.entries.removeIf { (a, t) -> a in before && a !in found && t.id !in links && a !in config.join }
                searching = false
                links.isEmpty()
            }
            before = found
            Thread.sleep(if (alone) 1_000 else 5_000)
        }
    }

    private fun call(a: Address, t: Target) {
        var complaint: String? = null
        var gone = false
        var refusal: Refused? = null
        val found = try {
            val s = Socket()
            try {
                s.connect(InetSocketAddress(a.host, a.port), HANDSHAKE_MILLIS)
            } catch (e: IOException) {
                // Nodes on this machine take connections for as long as they run.
                gone = e is ConnectException && a !in config.join && InetAddress.getByName(a.host).isLoopbackAddress
                closeQuietly(s)
                throw e
            }
            greet(s, client = true)
        } catch (e: Refused) {
            if (e.report) complaint = e.message
            if (e.nameTaken) refusal = e
            e.peer
        } catch (e: IOException) {
            if (a in config.join) complaint = if (e is UnknownHostException) "there is no host '${a.host}' yet" else e.message ?: "no answer"
            null
        }
        val news = locked {
            t.calling = false
            if (found == id) own += a // which a node can come across
            val useless = System.nanoTime() - t.seen > FORGET && a !in config.join
            if (gone || found == id || useless) targets -= a
            if (found != null) t.id = found
            t.refusal = refusal
            t.failures = if (found != null && found in links) 0 else t.failures + 1
            if (found != null) t.seen = System.nanoTime()
            t.next = System.nanoTime() + minOf(RETRY_MIN shl minOf(t.failures, 10), RETRY_MAX)
            complaint?.takeIf { it != t.complaint && !stopping && (settled || refusal == null) }.also { t.complaint = complaint }
        }
        if (gone) config.home.forget(config.cluster, a)
        if (news != null) sys.report("node ${id.name} cannot join $a, and keeps trying: $news")
    }

    private enum class Verdict { WELCOME, CONNECTED, NAME_TAKEN, OTHER_CLUSTER }

    /** Finds out who is at the other end of [plain] and makes it a [Link] if the two nodes want one. */
    private fun greet(plain: Socket, client: Boolean): NodeId? {
        var kept = false
        try {
            plain.soTimeout = HANDSHAKE_MILLIS
            plain.tcpNoDelay = true
            // The timeout is for one read, and a stranger may send a byte at a time.
            val watchdog = timer.schedule({ closeQuietly(plain) }, 3L * HANDSHAKE_MILLIS, TimeUnit.MILLISECONDS)
            try {
                val mine = Hello(Purpose.MEMBER, config.cluster, id, locked { settled }, address.host, address.port)
                val c = Channel(tls, plain, client, mine, config.home.secretFile)
                known(plain)
                val hello = c.theirs
                if (hello.purpose == Purpose.STATUS) {
                    c.write(status().toByteArray())
                    return null
                }

                val peer = hello.id
                if (peer == id) throw Refused("it is this node", peer)
                val link = Link(peer, plain, c.socket, c.input, c.output, seenAt(hello, plain))
                fun verdict() = when {
                    hello.cluster != config.cluster -> Verdict.OTHER_CLUSTER
                    peer.name == id.name || links.keys.any { it.name == peer.name && it != peer } -> Verdict.NAME_TAKEN
                    else -> Verdict.WELCOME
                }
                fun tell(v: Verdict) = c.write(byteArrayOf(v.ordinal.toByte()))
                fun hear() = Verdict.entries.getOrNull(c.read().firstOrNull()?.toInt() ?: -1) ?: throw Refused("it does not speak like a node")
                if (id < peer) {
                    // The arbiter hears first whether the other has anything against it.
                    refuse(hear(), hello, mine = false)
                    val v = locked { if (peer in links) Verdict.CONNECTED else verdict().also { if (it == Verdict.WELCOME) open(link) } }
                    try {
                        tell(v)
                    } catch (e: IOException) {
                        if (v == Verdict.WELCOME) link.lost()
                        throw e
                    }
                    refuse(v, hello, mine = true)
                } else {
                    val v = locked(::verdict)
                    tell(v)
                    refuse(v, hello, mine = true)
                    refuse(hear(), hello, mine = false)
                    refuse(locked {
                        links[peer]?.lost() // the arbiter knows that it is dead
                        verdict().also { if (it == Verdict.WELCOME) open(link) }
                    }, hello, mine = true)
                }
                plain.soTimeout = SILENCE_MILLIS
                link.run()
                kept = true
                return peer
            } finally {
                watchdog.cancel(false)
            }
        } catch (e: Undecodable) {
            throw Refused("it does not speak like a node: ${e.message}")
        } finally {
            if (!kept) closeQuietly(plain)
        }
    }

    private fun status(): NodeStatus = locked {
        NodeStatus(
            id, config.cluster, address, (System.nanoTime() - started) / 1_000_000, node.running, links.values.associate { it.peer to it.address }.toSortedMap(),
            node.ownNames(), node.ownGroups(),
        )
    }

    /** Where this node reaches the sender of [hello], if it can. */
    private fun seenAt(hello: Hello, s: Socket): Address? {
        val host = InetAddress.getByName(hello.host)
        return when {
            host.isAnyLocalAddress -> Address(s.inetAddress.hostAddress, hello.port)
            host.isLoopbackAddress && !sameMachine(s) -> null
            else -> Address(hello.host, hello.port)
        }
    }

    private fun sameMachine(s: Socket) = s.inetAddress.isLoopbackAddress || s.inetAddress == s.localAddress

    private fun refuse(v: Verdict, by: Hello, mine: Boolean) {
        val peer = by.id
        when (v) {
            Verdict.WELCOME -> return
            Verdict.CONNECTED -> throw Refused("already connected", peer)
            Verdict.OTHER_CLUSTER -> throw Refused("it belongs to another cluster", peer, report = true)
            Verdict.NAME_TAKEN -> {
                val same = peer.name == id.name
                val name = if (same || !mine) id.name else peer.name
                throw Refused("the cluster already has a node named '$name'", peer, true, same || !mine, by.takeIf { same })
            }
        }
    }

    // ---- Connections ----

    private enum class Frame { HEARTBEAT, MESSAGE, MEMBERS, GOODBYE }

    /** Makes [l] the connection to its node. Called with the lock. */
    private fun open(l: Link) {
        if (stopping) throw Refused("this node is stopping", l.peer)
        links[l.peer] = l
        // An earlier node of that name is gone.
        targets.entries.removeIf { (a, t) -> t.id?.name == l.peer.name && t.id != l.peer && a !in config.join }
        // Either side can call again when the connection is lost.
        l.address?.let { a -> targets.getOrPut(a) { Target() }.id = l.peer }
        node.peerUp(l.peer)
        for (o in links.values) if (o !== l) {
            introduce(l, o)
            introduce(o, l)
        }
    }

    /** Tells the node at [to] about [other]. An address on this machine means nothing on another one. */
    private fun introduce(to: Link, other: Link) {
        val at = other.address ?: return
        if (InetAddress.getByName(at.host).isLoopbackAddress && !to.isLocal) return
        to.send(Frame.MEMBERS, Encoder(node).run {
            string(at.host)
            count(at.port)
            toByteArray()
        })
    }

    private inner class Link(
        val peer: NodeId, private val plain: Socket, private val tls: SSLSocket,
        private val input: DataInputStream, private val output: DataOutputStream, val address: Address?,
    ) {
        private val queue = LinkedBlockingQueue<Pair<Frame, ByteArray>>()
        private val queued = AtomicLong()
        val isLocal = sameMachine(plain)

        /** Whether more is queued than is good, so that actors have to wait before they send more. */
        @Volatile
        var full = false
            private set

        /** Signalled when this is no longer [full], or lost. */
        val room = WaitQueue()
        private lateinit var reader: Thread
        private lateinit var writer: Thread

        /** Called with the lock. */
        fun send(kind: Frame, bytes: ByteArray) {
            if (bytes.size > MAX_FRAME) throw Panic("a message of ${bytes.size} bytes is too large to be sent to another node", null)
            val before = queued.getAndAdd(bytes.size.toLong())
            if (before > MAX_QUEUED) return // it is being dropped
            if (before + bytes.size > HIGH) full = true
            queue += kind to bytes
            if (before + bytes.size > MAX_QUEUED) {
                sys.report("node ${id.name} drops its connection to ${peer.name}, which does not keep up")
                closeQuietly(plain) // the reader notices
            }
        }

        fun run() {
            // Receiving decodes values, which can be nested.
            writer = Thread(null, ::write, "korvai-to-${peer.name}").apply { isDaemon = true; start() }
            reader = Thread(null, ::read, "korvai-from-${peer.name}", READER_STACK).apply { isDaemon = true; start() }
        }

        private fun write() = try {
            while (true) {
                val next = queue.poll() ?: run {
                    output.flush()
                    queue.poll(HEARTBEAT_MILLIS, TimeUnit.MILLISECONDS)
                } ?: (Frame.HEARTBEAT to ByteArray(0))
                val (kind, bytes) = next
                if (queued.addAndGet(-bytes.size.toLong()) <= LOW && full) locked {
                    full = false
                    room.signalAll()
                }
                output.writeInt(bytes.size)
                output.writeByte(kind.ordinal)
                output.write(bytes)
                if (kind == Frame.GOODBYE) break
            }
            output.flush()
            tls.shutdownOutput()
        } catch (_: IOException) {
            closeQuietly(plain) // the reader notices
        }

        private fun read() {
            try {
                while (true) {
                    val n = input.readInt()
                    if (n !in 0..MAX_FRAME) throw IOException("bad frame")
                    val kind = Frame.entries.getOrNull(input.readUnsignedByte()) ?: throw IOException("bad frame")
                    val bytes = ByteArray(n).also(input::readFully)
                    when (kind) {
                        Frame.HEARTBEAT -> Unit
                        // After a reconnect there may still be some here from before.
                        Frame.MESSAGE -> node.receive(peer, bytes) { links[peer] === this }
                        Frame.MEMBERS -> Decoder(bytes, node).run { Address(string(), long().toInt()) }.let { a -> locked { targets.getOrPut(a) { Target() } } }
                        Frame.GOODBYE -> {
                            locked { targets.entries.removeIf { (a, t) -> t.id == peer && a !in config.join } }
                            // It waits for what this node still had to say.
                            goodbye()
                            detach()
                            writer.join(STOP_WAIT / 1_000_000)
                            break
                        }
                    }
                }
            } catch (_: IOException) {
                // Broken, or silent for too long.
            } catch (e: Undecodable) {
                sys.report("node ${id.name} drops its connection to ${peer.name}: ${e.message}")
            } finally {
                lost()
            }
        }

        fun goodbye() = locked { send(Frame.GOODBYE, ByteArray(0)) }

        fun awaitEnd(deadline: Long) {
            if (::reader.isInitialized) reader.join(maxOf(1, (deadline - System.nanoTime()) / 1_000_000))
        }

        private fun detach() = locked {
            if (links[peer] === this) {
                links -= peer
                node.peerLost(peer)
                room.signalAll()
                for (t in targets.values) if (t.id == peer) t.seen = System.nanoTime()
            }
        }

        fun lost() {
            detach()
            closeQuietly(plain) // closing the TLS socket could block
        }
    }

    private companion object {
        val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "korvai-timer").apply { isDaemon = true } }
        const val LOOPBACK = "127.0.0.1"
        const val MAX_COMPLAINTS = 100
        const val HANDSHAKE_MILLIS = 5_000
        const val HEARTBEAT_MILLIS = 1_000L

        /** How long a node goes unheard before it is given up. */
        const val SILENCE_MILLIS = 5_000
        const val START_WAIT = 8_000_000_000
        const val STOP_WAIT = 2_000_000_000L
        const val FORGET = 86_400_000_000_000L
        const val RETRY_MIN = 50_000_000L
        const val RETRY_MAX = 5_000_000_000
        const val MAX_STRANGERS = 64
        const val MAX_FRAME = 16 shl 20

        /** Actors wait from [HIGH] bytes on until there are only [LOW]. That keeps the connection busy, and what comes after them is soon sent. */
        const val HIGH = 1L shl 20
        const val LOW = HIGH / 2

        /** What nodes say among themselves does not wait, so there is a point where a connection has to be given up. */
        const val MAX_QUEUED = 64L shl 20
        const val READER_STACK = 16L shl 20
    }
}

private fun closeQuietly(c: java.io.Closeable) = try {
    c.close()
} catch (_: IOException) {
    // It is of no use any more, which is all that was wanted.
}

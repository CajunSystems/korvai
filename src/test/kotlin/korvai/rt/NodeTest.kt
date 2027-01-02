package korvai.rt

import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import korvai.ActorNameV
import korvai.DataN
import korvai.DataV
import korvai.Decoder
import korvai.DurationV
import korvai.Encoder
import korvai.EntryV
import korvai.Korvai
import korvai.MAX_MESSAGE
import korvai.Natives
import korvai.NodeId
import korvai.Output
import korvai.Panic
import korvai.ProgramLoader
import korvai.RemoteRef
import korvai.SpawnProblem
import korvai.TupleV
import korvai.Undecodable
import korvai.inOrder
import korvai.nativesFor
import korvai.show
import korvai.typeId
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toPersistentList
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively

/** A [Transport] with nothing behind it. */
private open class Wire : Transport {
    override fun send(from: ClusterNode, to: NodeId, message: ByteArray, by: Worker?) = Unit
    override fun busy(to: NodeId): ClusterNode.Waiters? = null
    override fun now() = 0L
}

private fun prelude() = Natives(Korvai.prelude.ctors.values.map { it.tag }, emptyList(), korvai.Host())

/** Runs [block] on [node] with real threads. */
private fun on(node: ClusterNode, block: suspend Do.() -> Any?): Any? {
    val rt = Live(2, prelude())
    try {
        return assertTimeoutPreemptively(Duration.ofSeconds(20), org.junit.jupiter.api.function.ThrowingSupplier { rt.run(body(block), node) })
    } finally {
        rt.shutdown()
    }
}

class CodecTest {

    /** A node that runs the given program. */
    private fun node(source: String, name: String = "a"): ClusterNode {
        val ctors = listOf(Korvai.prelude, Korvai.load("test.krv", source)).map { m -> m.ctors.values.map { it.tag } }
        return ClusterNode(NodeId(name, 1), Wire(), Natives(ctors[0], ctors.flatten(), korvai.Host()), 0)
    }

    private fun encode(v: Any?, by: ClusterNode) = Encoder(by).also { it.value(v) }.toByteArray()

    private val shapes = "type Shape = Dot | Box(w: Int, inner: Option[Shape])\nfun main() = ()"

    private fun example(n: ClusterNode): Any? {
        val dot = DataV(n.constructor("Shape", "Dot")!!, emptyArray())
        fun box(w: Long, inner: Any?) = DataV(n.constructor("Shape", "Box")!!, arrayOf(w, DataV(n.constructor("prelude.Option", "Some")!!, arrayOf(inner))))
        return TupleV(
            arrayOf(
                Unit, true, false, 0L, -1L, Long.MIN_VALUE, Long.MAX_VALUE, 300L, 1.5, Double.NaN, -0.0, "", "h\u00e9 \uD83D\uDE00\u0000", DurationV(-5),
                korvai.BytesV(byteArrayOf()), korvai.BytesV(byteArrayOf(0, -1, 7, 9)).part(1, 3),
                persistentListOf<Any?>(1L, 2L), persistentMapOf<Any?, Any?>("k" to dot, "l" to persistentListOf<Any?>()),
                DataV(n.constructor("prelude.Date", "Date")!!, arrayOf(2026L, 12L, 30L)),
                DataV(n.constructor("prelude.Instant", "Instant")!!, arrayOf(5L, 7L)),
                DataV(n.constructor("prelude.HttpResponse", "HttpResponse")!!, arrayOf(200L, persistentListOf<Any?>(TupleV(arrayOf<Any?>("a", "b"))), korvai.BytesV(byteArrayOf(1)), "u")),
                box(1, box(2, dot)), RemoteRef(NodeId("b", -7), 9, "x"), ActorNameV("n", "00ff"),
            ),
        )
    }

    @Test
    fun `values survive the trip`() {
        val n = node(shapes)
        val v = example(n)
        val back = Decoder(encode(v, n), n)
        assertEquals(show(v), show(back.value()))
        assertTrue(back.atEnd())
        assertEquals(v, Decoder(encode(v, n), node(shapes, "b")).value().let { Decoder(encode(it, n), n).value() })
    }

    @Test
    fun `an error of a type that a node does not have arrives as its text`() {
        val shapes = "$shapes\nvalue Give(n: Int) where n > 1 else Dot"
        fun problem(n: ClusterNode, error: Any?) = DataV(n.constructor("prelude.Problem", "Problem")!!, arrayOf("a.b", error))
        val n = node(shapes)
        fun box(w: Long) = DataV(n.constructor("Shape", "Box")!!, arrayOf(w, DataV(n.constructor("prelude.Option", "None")!!, emptyArray())))
        val day = DataV(n.constructor("prelude.BuiltinError", "MissingField")!!, emptyArray())
        val v = DataV(n.constructor("prelude.Invalid", "Invalid")!!, arrayOf(persistentListOf<Any?>(problem(n, box(1)), problem(n, day), problem(n, box(2))), "Give"))
        fun read(by: ClusterNode) = Decoder(encode(TupleV(arrayOf(v, 7L)), n), by).let { d -> show(d.value()).also { assertTrue(d.atEnd()) } }
        assertEquals("prelude.Invalid[Give]", typeId((Decoder(encode(TupleV(arrayOf(v)), n), node("fun main() = ()", "b")).value() as TupleV).items[0]))
        assertEquals("(Invalid([Problem(\"a.b\", Box(1, None)), Problem(\"a.b\", MissingField), Problem(\"a.b\", Box(2, None))]), 7)", read(node(shapes, "b")))
        val text = "(Invalid([Problem(\"a.b\", Unreadable(\"Box(1, None)\")), Problem(\"a.b\", MissingField), Problem(\"a.b\", Unreadable(\"Box(2, None)\"))]), 7)"
        assertEquals(text, read(node("fun main() = ()", "b")))
        assertEquals(text, read(node("type Shape = Box(w: Int, inner: Option[Int])\nvalue Give(n: Int) where n > 1 else Box(1, None)\nfun main() = ()", "b")))
        // It has the type, but nothing there gives it as an error, so no `match` has a case for it.
        assertEquals(text, read(node(this.shapes, "b")))
    }

    @Test
    fun `an actor is itself again on its own node`() {
        val n = node(shapes)
        val (actor, there) = on(n) {
            val a = spawn("x") { forever() }
            val there = Decoder(encode(a, n), node(shapes, "b")).value()
            assertEquals("Ref(a/x)", show(there))
            assertTrue(Decoder(encode(there, node(shapes, "b")), n).value() === a)
            listOf(a, there)
        } as List<*>
        // It has ended by now.
        assertTrue(Decoder(encode(there, n), n).value() === actor)
    }

    @Test
    fun `data of a compiled program survives the trip, and a field of the wrong type is noticed`() {
        val prelude = Korvai.prelude
        val module = Korvai.load("test.krv", "$shapes\nrecord Mixed(d: Double, b: Boolean, i: Int)")
        val modules = inOrder(module, prelude).map { it.compiled }
        val loader = ProgramLoader(modules.flatMap { it.classes.entries }.associate { it.toPair() })
        val natives = nativesFor(modules.map { Class.forName(it.className, true, loader) }, korvai.Host())
        val n = ClusterNode(NodeId("a", 1), Wire(), natives, 0)
        val box = n.constructor("Shape", "Box")!!
        val dot = DataV(n.constructor("Shape", "Dot")!!, emptyArray())
        var v = DataV(box, arrayOf(Long.MIN_VALUE, dot))
        repeat(1000) { v = DataV(box, arrayOf(it.toLong(), v)) }
        assertTrue(v !is DataN)
        val back = Decoder(encode(v, n), n).value()
        assertEquals(v, back)
        assertEquals(v.hashCode(), back.hashCode())
        assertTrue(back !is DataN)
        val mixed = n.constructor("Mixed", "Mixed")!!
        assertEquals("Mixed(-1.5, true, 7)", show(Decoder(encode(DataV(mixed, arrayOf(-1.5, true, 7L)), n), n).value()))
        for (fields in listOf(arrayOf<Any?>(1L, true, 7L), arrayOf<Any?>(1.5, "true", 7L), arrayOf<Any?>(1.5, true, 7.0))) {
            val wrong = encode(DataN(mixed, fields), n)
            assertContains(assertFailsWith<Undecodable> { Decoder(wrong, n).value() }.message!!, "a field of Mixed has a value of the wrong type")
        }
    }

    @Test
    fun `a date that does not exist is not taken`() {
        val n = node(shapes)
        fun fields(vararg n: Long) = n.toList()
        fun sent(type: String, fields: List<Long>) = encode(DataV(n.constructor("prelude.$type", type)!!, arrayOf<Any?>(*fields.toTypedArray())), n)
        assertEquals("2028-02-29", show(Decoder(sent("Date", fields(2028, 2, 29)), n).value()))
        assertEquals("23:59:59.999999999", show(Decoder(sent("Time", fields(23, 59, 59, 999_999_999)), n).value()))
        assertEquals("9999-12-31T23:59:59.999999999Z", show(Decoder(sent("Instant", fields(253402300799, 999_999_999)), n).value()))
        val wrong = listOf(
            sent("Instant", fields(253402300800, 0)), sent("Instant", fields(-62167219201, 0)), sent("Instant", fields(0, -1)), sent("Instant", fields(0, 1_000_000_000)),
            sent("Date", fields(2026, 13, 45)), sent("Date", fields(2026, 2, 29)), sent("Date", fields(1L.shl(32), 1, 1)),
            sent("Time", fields(24, 0, 0, 0)), sent("Time", fields(0, -1, 0, 0)), sent("Time", fields(0, 0, 0, 1_000_000_000)),
        )
        for (w in wrong) assertContains(assertFailsWith<Undecodable> { show(Decoder(w, n).value()) }.message!!, "that does not exist")
    }

    @Test
    fun `another version of a type is noticed`() {
        val v = encode(example(node(shapes)), node(shapes))
        assertContains(assertFailsWith<Undecodable> { Decoder(v, node("fun main() = ()")).value() }.message!!, "of type Shape is unknown")
        val changed = node("type Shape = Dot | Box(width: Int, inner: Option[Shape])\nfun main() = ()")
        assertContains(assertFailsWith<Undecodable> { Decoder(v, changed).value() }.message!!, "of type Shape is declared differently")
    }

    @Test
    fun `a node with other rules does not take the data`() {
        fun mail(rule: String) = node("value Email(text: String) $rule\nfun main() = ()")
        val n = mail("where text.size > 3")
        val v = encode(DataN(n.constructor("Email", "Email")!!, arrayOf("abcd")), n)
        assertEquals("Email(\"abcd\")", show(Decoder(v, mail("where text.size > 3")).value()))
        for (rule in listOf("", "where text.size > 4", "where text.size > 3 where text.size > 4"))
            assertContains(assertFailsWith<Undecodable> { Decoder(v, mail(rule)).value() }.message!!, "of type Email is declared differently")
    }

    @Test
    fun `what cannot be sent is refused`() {
        val n = node(shapes)
        assertContains(assertFailsWith<Panic> { encode(persistentListOf<Any?>(Fn { _, _, _ -> null }), n) }.msg, "a function cannot be sent")
        // It ends before all is written, which may be more than fits into an array.
        val much = "x".repeat(1 shl 20)
        assertContains(assertFailsWith<Panic> { encode(List(5_000) { much }.toPersistentList(), n) }.msg, "a message to another node can have up to 16 MB, and this is larger")
        val rest = MAX_MESSAGE - encode("x".repeat(MAX_MESSAGE / 2), n).size + MAX_MESSAGE / 2
        assertEquals(MAX_MESSAGE, encode("x".repeat(rest), n).size)
        assertFailsWith<Panic> { encode("x".repeat(rest + 1), n) }
        // Also in what is no value, such as a name, which has no byte for its type.
        assertFailsWith<Panic> { Encoder(n).also { it.string("x".repeat(rest + 2)) }.toByteArray() }
    }

    @Test
    fun `values can be nested as deeply as any`() {
        val n = node(shapes)
        val box = n.constructor("Shape", "Box")!!
        fun box(first: Any?) = DataV(box, arrayOf(first, 1L))
        // A type that contains itself always has a constructor in between.
        val ways = listOf<(Any?) -> Any?>(
            { box(persistentListOf(it, 1L)) }, { box(persistentMapOf(1L to it, 2L to 1L)) }, { box(TupleV(arrayOf(it, "a"))) },
            { box(it) }, { DataV(box, arrayOf(1L, it)) },
        )
        for (makes in ways.map { listOf(it) } + listOf(ways)) {
            var v: Any? = 0L
            repeat(50_000) { v = makes[it % makes.size](v) }
            val back = Decoder(encode(v, n), n)
            assertEquals(show(v), show(back.value()))
            assertTrue(back.atEnd())
        }
        // The library asks for the hash of a key each time that it comes to it, so there is no use in going deep here.
        var v: Any? = 0L
        repeat(8) { v = box(persistentMapOf(v to 2L, 1L to 1L)) }
        assertEquals(v, Decoder(encode(v, n), n).value())
    }

    @Test
    fun `there is an end to errors inside each other`() {
        val n = node("$shapes\nvalue Give(n: Int) where n > 1 else Box(1, None)")
        val problem = n.constructor("prelude.Problem", "Problem")!!
        fun errors(count: Int): Any? {
            var v: Any? = 0L
            repeat(count) { v = DataV(problem, arrayOf("", DataV(n.constructor("Shape", "Box")!!, arrayOf(1L, v)))) }
            return v
        }
        assertEquals(show(errors(20)), show(Decoder(encode(errors(20), n), n).value()))
        assertContains(assertFailsWith<Panic> { encode(errors(101), n) }.msg, "too many errors inside each other")
        // A node that sends them anyway gets no further with it.
        val dot = DataV(n.constructor("Shape", "Dot")!!, emptyArray())
        fun error(bytes: ByteArray) = Output().apply { string("Dot"); blob(bytes) }.toByteArray()
        val one = encode(DataV(problem, arrayOf("", dot)), n)
        val start = one.copyOf(one.size - error(encode(dot, n)).size)
        for (count in listOf(1, 100, 101, 5_000)) {
            var all = encode(7L, n)
            repeat(count) { all = start + error(all) }
            assertEquals("Problem(\"\", Unreadable(\"Dot\"))", show(Decoder(all, n).value()))
        }
    }

    @Test
    fun `garbage is only ever undecodable`() {
        val n = node(shapes)
        val good = encode(example(n), n)
        val random = java.util.Random(1)
        var refused = 0
        repeat(200_000) {
            val bytes = if (it % 2 == 0) good.copyOf(random.nextInt(good.size + 1)) else ByteArray(random.nextInt(60)).also(random::nextBytes)
            repeat(if (it % 2 == 0) random.nextInt(4) else 0) { if (bytes.isNotEmpty()) bytes[random.nextInt(bytes.size)] = random.nextInt().toByte() }
            try {
                Decoder(bytes, n).value()
            } catch (_: Undecodable) {
                refused++
            }
        }
        assertTrue(refused > 100_000)
    }
}

/** One [ClusterNode], or two, without a network. */
class NodeTest {
    @Test
    fun `starting actors on another node waits for room in the connection`() {
        val sent = CopyOnWriteArrayList<ByteArray>()
        var room: ClusterNode.Waiters? = ClusterNode.Waiters()
        val a = ClusterNode(NodeId("a", 1), object : Wire() {
            override fun send(from: ClusterNode, to: NodeId, message: ByteArray, by: Worker?) { sent += message }
            override fun busy(to: NodeId) = room
        }, prelude(), 0)
        val b = NodeId("b", 1)
        a.peerUp(b, null)
        val answers = on(a) {
            suspend fun start() = fork { call { a.spawnOn(it, "b", EntryV("e", "t", null, null), 1L) } }
            scope {
                val first = start()
                sleep(200)
                assertEquals(0, sent.size)
                synchronized(a) { room.also { room = null }!!.signalAll(null) }
                while (sent.isEmpty()) sleep(5)
                // One that still waits when the node is lost is not sent at all.
                val lost = ClusterNode.Waiters()
                synchronized(a) { room = lost }
                val second = start()
                sleep(200)
                synchronized(a) {
                    a.peerLost(b, null)
                    lost.signalAll(null)
                }
                listOf(join(first), join(second))
            }
        }
        assertEquals(listOf(SpawnProblem.UNREACHABLE, SpawnProblem.UNREACHABLE), answers)
        assertEquals(1, sent.size)
    }

    @Test
    fun `what an old connection still has does not count`() {
        val sent = CopyOnWriteArrayList<ByteArray>()
        val wire = object : Wire() {
            override fun send(from: ClusterNode, to: NodeId, message: ByteArray, by: Worker?) { sent += message }
        }
        val (a, b) = listOf("a", "b").map { ClusterNode(NodeId(it, 1), wire, prelude(), 0) }
        a.peerUp(b.id, null)
        b.peerUp(a.id, null)
        val name = ActorNameV("leader", "t")
        on(a) {
            val holder = self()
            assertTrue(a.register(name, holder, null, null))
            val claim = sent.single()
            b.receive(a.id, claim, { false }, null)
            assertEquals(null, b.lookup(name))
            b.receive(a.id, claim, { true }, null)
            assertEquals("Ref(a/main)", show(b.lookup(name)))
        }
        b.receive(a.id, sent.last(), { true }, null)
        assertEquals(null, b.lookup(name))
    }

    /** How many there are in a map, or in the maps in it. Other threads change these, but only with the lock. */
    private fun size(of: ClusterNode, field: String) = synchronized(of) {
        (of.javaClass.getDeclaredField(field).also { it.isAccessible = true }.get(of) as Map<*, *>).values.sumOf { (it as? Map<*, *>)?.size ?: 1 }
    }

    @Test
    fun `watching on another node keeps nobody in memory`() {
        val nodes = HashMap<NodeId, ClusterNode>()
        val wire = object : Wire() {
            override fun send(from: ClusterNode, to: NodeId, message: ByteArray, by: Worker?) = nodes.getValue(to).receive(from.id, message, { true }, by)
        }
        val (a, b) = listOf("a", "b").map { ClusterNode(NodeId(it, 1), wire, prelude(), 0).also { n -> nodes[n.id] = n } }
        a.peerUp(b.id, null)
        b.peerUp(a.id, null)
        fun left() = listOf(size(a, "watches"), size(b, "watchers"))
        val target = java.util.concurrent.LinkedBlockingQueue<Actor>()
        val over = java.util.concurrent.CountDownLatch(1)
        val other = kotlin.concurrent.thread {
            on(b) {
                val t = self()
                target += t
                receive()
            }
            over.countDown()
        }
        on(a) {
            val it = target.take()
            val far = b.address(it)!!
            suspend fun watcher() = spawn("by") { receive() }.also { w -> a.watch(far, w, null, null) }
            val by = List(3) { watcher() }
            assertEquals(listOf(3, 3), left())
            send(by[0], 1)
            while (left() != listOf(2, 2)) sleep(1)
            b.peerLost(a.id, null)
            assertEquals(listOf(2, 0), left())
            a.peerLost(b.id, null)
            assertEquals(listOf(0, 0), left())
            a.peerUp(b.id, null)
            b.peerUp(a.id, null)
            watcher()
            assertEquals(listOf(1, 1), left())
            it.deliver(1, null)
            over.await()
            assertEquals(listOf(0, 0), left())
        }
        other.join()
    }
}

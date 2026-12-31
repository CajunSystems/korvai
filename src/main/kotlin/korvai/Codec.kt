package korvai

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toPersistentList

/** What arrived does not make sense here, most likely because the nodes run different versions of the program. */
class Undecodable(message: String) : RuntimeException(message)

/**
 * Values nested deeper than this are not sent, so that reading them cannot overflow the stack. The last field of a
 * constructor does not count, so a list made of data can have any length.
 */
private const val MAX_DEPTH = 1_000

/** What a node knows that values need on their way between nodes. */
interface Directory {
    /** What other nodes call [v], which is known to them from now on, or null if it is not something that they can send to. */
    fun address(v: Any?): RemoteRef?

    /** What [r] is on this node: the actor itself, if it is one of this node's. */
    fun actorAt(r: RemoteRef): Any

    /** The program's constructor of that name and type, if it has one. */
    fun constructor(type: String, name: String): Ctor?

    /** The program's entry of that name, if it has one. */
    fun entry(name: String): EntryV?
}

/** The type whose last field is a `RuleError`, of which nodes have not compared the type. */
private const val PROBLEM = "prelude.Problem"

private enum class Tag { UNIT, FALSE, TRUE, INT, DOUBLE, STRING, DURATION, LIST, MAP, TUPLE, DATA, REF, ACTOR_NAME, ENTRY, BYTES, ERROR }

/** Collects bytes. */
open class Output {
    private val bytes = ByteArrayOutputStream()
    private val out = DataOutputStream(bytes)

    fun toByteArray(): ByteArray = bytes.toByteArray()

    @JvmName("writeByte")
    fun byte(b: Int) = out.writeByte(b)
    fun fixed(n: Long) = out.writeLong(n)
    fun bool(b: Boolean) = out.writeBoolean(b)

    /** Small numbers of either sign take few bytes. */
    @JvmName("writeLong")
    fun long(n: Long) {
        var rest = (n shl 1) xor (n shr 63)
        while (rest and 0x7f.inv() != 0L) {
            byte((rest and 0x7f or 0x80).toInt())
            rest = rest ushr 7
        }
        byte(rest.toInt())
    }

    fun count(n: Int) = long(n.toLong())

    fun blob(b: ByteArray) {
        count(b.size)
        out.write(b)
    }

    fun string(s: String) = blob(s.toByteArray())
}

/**
 * Writes values for another node to read. Every value says what it is, and data names its constructor, so this needs no
 * types. [node] is where the actors that a value refers to become known to others.
 */
class Encoder(private val node: Directory) : Output() {
    private val ctors = HashMap<Ctor, Int>()

    fun ref(r: RemoteRef) {
        string(r.node.name)
        fixed(r.node.uid)
        long(r.id)
        string(r.name)
        long(r.window)
    }

    fun name(n: ActorNameV) {
        string(n.name)
        string(n.type)
    }

    fun entry(e: EntryV) {
        string(e.name)
        string(e.type)
    }

    private fun tag(t: Tag) = byte(t.ordinal)

    /** Throws a [Panic] if [v] holds something that means nothing on another node. */
    fun value(v: Any?, depth: Int = 0) {
        if (depth > MAX_DEPTH) throw Panic("this value is nested too deeply to be sent to another node", null)
        var last = v
        while (last is DataV) {
            tag(Tag.DATA)
            ctor(last.ctor)
            val size = last.size
            if (size == 0) return
            for (i in 0 until size - 1) value(last[i], depth + 1)
            if (last.ctor.type == PROBLEM) return error(last[size - 1], depth)
            last = last[size - 1]
        }
        plain(last, depth)
    }

    /** Writes the error of a `Problem` by itself and with its text, which is what is left of it where nobody knows its type. */
    private fun error(v: Any?, depth: Int) {
        tag(Tag.ERROR)
        string(errorText(v))
        blob(Encoder(node).also { it.value(v, depth + 1) }.toByteArray())
    }

    /** Writes anything but data. */
    private fun plain(v: Any?, depth: Int) {
        when (v) {
            Unit -> tag(Tag.UNIT)
            false -> tag(Tag.FALSE)
            true -> tag(Tag.TRUE)
            is Long -> { tag(Tag.INT); long(v) }
            is Double -> { tag(Tag.DOUBLE); fixed(v.toRawBits()) }
            is String -> { tag(Tag.STRING); string(v) }
            is DurationV -> { tag(Tag.DURATION); long(v.nanos) }
            is BytesV -> { tag(Tag.BYTES); blob(v.copy()) }
            is PersistentList<*> -> { tag(Tag.LIST); count(v.size); v.forEach { value(it, depth + 1) } }
            is PersistentMap<*, *> -> {
                tag(Tag.MAP)
                count(v.size)
                for ((k, x) in v) { value(k, depth + 1); value(x, depth + 1) }
            }
            is TupleV -> { tag(Tag.TUPLE); count(v.items.size); v.items.forEach { value(it, depth + 1) } }
            is RemoteRef -> { tag(Tag.REF); ref(v) }
            is ActorNameV -> { tag(Tag.ACTOR_NAME); name(v) }
            is EntryV -> { tag(Tag.ENTRY); entry(v) }
            else -> node.address(v)?.let { tag(Tag.REF); ref(it) } ?: throw Panic("${typeName(v)} cannot be sent to another node", null)
        }
    }

    /** Written out the first time and as a number after that. */
    private fun ctor(c: Ctor) {
        val known = ctors[c]
        count(known ?: ctors.size)
        if (known != null) return
        ctors[c] = ctors.size
        string(c.type)
        string(c.name)
        string(c.shape)
    }
}

/** Reads what an [Output] collected, or throws [Undecodable]. */
open class Input(bytes: ByteArray) {
    private val input = ByteBuffer.wrap(bytes)

    private inline fun <A> read(take: ByteBuffer.() -> A): A = try {
        input.take()
    } catch (_: BufferUnderflowException) {
        throw Undecodable("a message ends too early")
    }

    @JvmName("readByte")
    fun byte(): Int = read { get().toInt() and 0xff }
    fun fixed(): Long = read { long }
    fun bool() = byte() != 0
    fun atEnd() = !input.hasRemaining()

    @JvmName("readLong")
    fun long(): Long {
        var n = 0L
        var shift = 0
        while (true) {
            val b = byte()
            if (shift > 63) throw Undecodable("a number is too long")
            n = n or ((b and 0x7f).toLong() shl shift)
            if (b and 0x80 == 0) return (n ushr 1) xor -(n and 1)
            shift += 7
        }
    }

    /** Of things that take a byte or more each, so that nonsense cannot ask for more memory than was sent. */
    fun count(): Int {
        val n = long()
        if (n < 0 || n > input.remaining()) throw Undecodable("a length is out of range")
        return n.toInt()
    }

    fun blob(): ByteArray {
        val b = ByteArray(count())
        read { get(b) }
        return b
    }

    fun string() = String(blob())
}

/** Reads what an [Encoder] on another node wrote, or throws [Undecodable]. */
class Decoder(bytes: ByteArray, private val node: Directory) : Input(bytes) {
    private val ctors = ArrayList<Ctor>()

    fun ref() = RemoteRef(NodeId(string(), fixed()), long(), string(), long())
    fun name() = ActorNameV(string(), string())

    fun entry(): EntryV {
        val name = string()
        val type = string()
        val e = node.entry(name)
        if (e == null || e.type != type) throw Undecodable("the entry '$name' is ${if (e == null) "unknown" else "declared differently"} here")
        return e
    }

    fun value(depth: Int = 0): Any? {
        if (depth > MAX_DEPTH) throw Undecodable("a value is nested too deeply")
        val tag = tag()
        return if (tag == Tag.DATA) data(depth) else plain(tag, depth)
    }

    private fun tag() = Tag.entries.getOrNull(byte()) ?: throw Undecodable("a value of an unknown kind")

    private fun data(depth: Int): DataV {
        // Those of which each is the last field of the one before, as a long list has them. They are made from the inside out.
        val open = ArrayList<Pair<Ctor, Array<Any?>>>()
        while (true) {
            val c = ctor()
            val fields = arrayOfNulls<Any?>(c.arity)
            open += c to fields
            if (fields.isEmpty()) break
            for (i in 0 until fields.size - 1) fields[i] = value(depth + 1)
            val tag = tag()
            if (tag != Tag.DATA) {
                fields[fields.size - 1] = plain(tag, depth)
                break
            }
        }
        var made = make(open.removeLast())
        while (open.isNotEmpty()) made = make(open.removeLast().also { it.second[it.second.size - 1] = made })
        return made
    }

    private fun make(data: Pair<Ctor, Array<Any?>>) = try {
        // The rules of a program are not asked again, but the runtime itself counts on these.
        data.first.make(data.second).also { if (!Dates.exists(it)) throw Undecodable("a ${data.first.name} that does not exist") }
    } catch (_: ClassCastException) {
        throw Undecodable("a field of ${data.first.name} has a value of the wrong type")
    }

    private fun plain(tag: Tag, depth: Int): Any? = when (tag) {
        Tag.UNIT -> Unit
        Tag.FALSE -> false
        Tag.TRUE -> true
        Tag.INT -> long()
        Tag.DOUBLE -> Double.fromBits(fixed())
        Tag.STRING -> string()
        Tag.DURATION -> DurationV(long())
        Tag.LIST -> items(depth).toPersistentList()
        Tag.MAP -> {
            val m = persistentMapOf<Any?, Any?>().builder()
            repeat(count()) { m[value(depth + 1)] = value(depth + 1) }
            m.build()
        }
        Tag.TUPLE -> TupleV(items(depth).toTypedArray())
        Tag.DATA -> data(depth)
        Tag.REF -> node.actorAt(ref())
        Tag.ACTOR_NAME -> name()
        Tag.ENTRY -> entry()
        Tag.BYTES -> BytesV(blob())
        Tag.ERROR -> error(depth)
    }

    private fun error(depth: Int): DataV {
        val text = string()
        val error = Decoder(blob(), node)
        return try {
            // A `match` here has no case for a type that only other programs give as an error.
            (error.value(depth + 1) as? DataV)?.takeIf { it.ctor.isError }
        } catch (_: Undecodable) {
            null
        } ?: DataV(node.constructor("prelude.BuiltinError", "Unreadable")!!, arrayOf(text))
    }

    /** Grows as items arrive, since the count is only a claim. */
    private fun items(depth: Int): List<Any?> {
        val items = ArrayList<Any?>()
        repeat(count()) { items += value(depth + 1) }
        return items
    }

    private fun ctor(): Ctor {
        val i = long()
        if (i in ctors.indices) return ctors[i.toInt()]
        if (i != ctors.size.toLong()) throw Undecodable("a constructor out of order")
        val type = string()
        val name = string()
        val shape = string()
        val c = node.constructor(type, name)
        if (c == null || c.shape != shape) throw Undecodable("'$name' of type $type is ${if (c == null) "unknown" else "declared differently"} here")
        ctors += c
        return c
    }
}

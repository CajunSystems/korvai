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

/** So many bytes may be in one message, for whatever carries it. A node that gets it has to have room for all of it at once. */
const val MAX_MESSAGE = 16 shl 20

/** So many errors may be inside each other, each in a `Problem` of the one before. These take some of the stack, and no other values do. */
private const val MAX_ERRORS = 100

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

    val size get() = bytes.size()
    open fun toByteArray(): ByteArray = bytes.toByteArray()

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
class Encoder private constructor(private val node: Directory, private val errors: Int) : Output() {
    constructor(node: Directory) : this(node, 0)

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

    /** The error of a `Problem`. */
    private class Error(val error: Any?)

    /** Throws a [Panic] if [v] holds something that means nothing on another node, or is too large. It can be nested as deeply as any value. */
    fun value(v: Any?) {
        // What is still to be written of the values that the present one is in.
        val open = ArrayList<Iterator<Any?>>()
        var x = v
        while (true) {
            parts(x)?.let { if (it.hasNext()) open += it }
            checkSize()
            val all = open.lastOrNull() ?: return
            x = all.next()
            if (!all.hasNext()) open.removeLast()
        }
    }

    /** Before all of a value that is much too large is here. */
    private fun checkSize() {
        if (size > MAX_MESSAGE)
            throw Panic("a message to another node can have up to ${MAX_MESSAGE shr 20} MB, and this is larger: send it in parts, or send where to find it", null)
    }

    override fun toByteArray(): ByteArray {
        checkSize()
        return super.toByteArray()
    }

    /** Writes [v] up to the values in it, and gives those. */
    private fun parts(v: Any?): Iterator<Any?>? {
        when (v) {
            Unit -> tag(Tag.UNIT)
            false -> tag(Tag.FALSE)
            true -> tag(Tag.TRUE)
            is Long -> { tag(Tag.INT); long(v) }
            is Double -> { tag(Tag.DOUBLE); fixed(v.toRawBits()) }
            is String -> { tag(Tag.STRING); string(v) }
            is DurationV -> { tag(Tag.DURATION); long(v.nanos) }
            is BytesV -> { tag(Tag.BYTES); blob(v.copy()) }
            is DataV -> {
                tag(Tag.DATA)
                ctor(v.ctor)
                return if (v.ctor.type == PROBLEM) listOf(v[0], Error(v[1])).iterator() else v.fields.iterator()
            }
            is PersistentList<*> -> { tag(Tag.LIST); count(v.size); return v.iterator() }
            is PersistentMap<*, *> -> { tag(Tag.MAP); count(v.size); return keysAndValues(v) }
            is TupleV -> { tag(Tag.TUPLE); count(v.items.size); return v.items.iterator() }
            is Error -> error(v.error)
            is RemoteRef -> { tag(Tag.REF); ref(v) }
            is ActorNameV -> { tag(Tag.ACTOR_NAME); name(v) }
            is EntryV -> { tag(Tag.ENTRY); entry(v) }
            else -> node.address(v)?.let { tag(Tag.REF); ref(it) } ?: throw Panic("${typeName(v)} cannot be sent to another node", null)
        }
        return null
    }

    /** Writes the error of a `Problem` by itself and with its text, which is what is left of it where nobody knows its type. */
    private fun error(v: Any?) {
        if (errors == MAX_ERRORS) throw Panic("this value has too many errors inside each other to be sent to another node", null)
        tag(Tag.ERROR)
        string(errorText(v))
        blob(Encoder(node, errors + 1).also { it.value(v) }.toByteArray())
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
class Decoder private constructor(bytes: ByteArray, private val node: Directory, private val errors: Int) : Input(bytes) {
    constructor(bytes: ByteArray, node: Directory) : this(bytes, node, 0)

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

    /** A value with [size] others in it, which are read next. The list grows as they arrive, since the size is only a claim. */
    private class Open(val tag: Tag, val size: Int, val ctor: Ctor? = null) {
        val parts = ArrayList<Any?>(minOf(size, 10))
    }

    /** It can be nested as deeply as any value. */
    fun value(): Any? {
        val open = ArrayList<Open>()
        while (true) {
            val tag = Tag.entries.getOrNull(byte()) ?: throw Undecodable("a value of an unknown kind")
            val next = open(tag)
            if (next != null && next.size > 0) {
                open += next
                continue
            }
            var v = if (next == null) plain(tag) else made(next)
            while (true) {
                val o = open.lastOrNull() ?: return v
                o.parts += v
                if (o.parts.size < o.size) break
                open.removeLast()
                v = made(o)
            }
        }
    }

    /** Null for what has no values in it. */
    private fun open(tag: Tag): Open? = when (tag) {
        Tag.LIST, Tag.TUPLE -> Open(tag, count())
        Tag.MAP -> Open(tag, count() * 2)
        Tag.DATA -> ctor().let { Open(tag, it.arity, it) }
        else -> null
    }

    private fun made(o: Open): Any? = when (o.tag) {
        Tag.LIST -> o.parts.toPersistentList()
        Tag.TUPLE -> TupleV(o.parts.toTypedArray())
        Tag.MAP -> persistentMapOf<Any?, Any?>().builder().also { for (i in 0 until o.size step 2) it[o.parts[i]] = o.parts[i + 1] }.build()
        else -> data(o.ctor!!, o.parts.toTypedArray())
    }

    private fun data(c: Ctor, fields: Array<Any?>) = try {
        // The rules of a program are not asked again, but the runtime itself counts on these.
        c.make(fields).also { if (!Dates.exists(it)) throw Undecodable("a ${c.name} that does not exist") }
    } catch (_: ClassCastException) {
        throw Undecodable("a field of ${c.name} has a value of the wrong type")
    }

    private fun plain(tag: Tag): Any = when (tag) {
        Tag.UNIT -> Unit
        Tag.FALSE -> false
        Tag.TRUE -> true
        Tag.INT -> long()
        Tag.DOUBLE -> Double.fromBits(fixed())
        Tag.STRING -> string()
        Tag.DURATION -> DurationV(long())
        Tag.REF -> node.actorAt(ref())
        Tag.ACTOR_NAME -> name()
        Tag.ENTRY -> entry()
        Tag.BYTES -> BytesV(blob())
        Tag.ERROR -> error()
        Tag.LIST, Tag.TUPLE, Tag.MAP, Tag.DATA -> error("unreachable")
    }

    private fun error(): DataV {
        if (errors == MAX_ERRORS) throw Undecodable("too many errors inside each other")
        val text = string()
        val error = Decoder(blob(), node, errors + 1)
        return try {
            // A `match` here has no case for a type that only other programs give as an error.
            (error.value() as? DataV)?.takeIf { it.ctor.isError }
        } catch (_: Undecodable) {
            null
        } ?: DataV(node.constructor("prelude.BuiltinError", "Unreadable")!!, arrayOf(text))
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

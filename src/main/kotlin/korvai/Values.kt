package korvai

import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentListOf

// Int is Long, Double, String, Boolean and Unit are themselves; List and Map are persistent collections.

// ---- What is left of declarations at run time ----

/**
 * [type] is the type with its module, and [shape] identifies the structure of that type, for nodes to tell whether they
 * mean the same.
 */
class Ctor(
    val name: String, val arity: Int, val type: String, val shape: String,
    /** Makes its values in a compiled program, where it is number [index] of its module. */
    private val maker: Maker? = null, private val index: Int = 0,
    /** Whether something in the program gives its type as an error, so that a `match` has a case for it. Known when all modules are. */
    var isError: Boolean = false,
) {
    /** The only way to get the class that compiled code expects of its values. */
    fun make(args: Array<Any?>): DataV = maker?.make(index, args) ?: DataN(this, args)
}

/** Implemented by each compiled module. */
fun interface Maker {
    fun make(index: Int, args: Array<Any?>): DataV
}

/** [builtin] effects are those that the prelude has for programs, which may have default handlers. */
class EffectTag(val name: String, val builtin: Boolean)

/** An operation; [index] is its place in the effect's declaration. */
class Op(val effect: EffectTag, val name: String, val index: Int) {
    val isFail = effect.builtin && name == "fail"
    val isActor = effect.builtin && effect.name == "Actor"
    val isGen = effect.builtin && effect.name == "Gen"
}

/**
 * One clause of a handler, for operation [op]. Its function takes the operation's arguments. One that is not
 * [tailResumptive] takes `resume` after them; one that is returns what it resumes with.
 */
class ClauseDef(
    val op: Op,
    /** Every path ends in `resume(x)` or a failure, and `resume` is used in no other way. */
    val tailResumptive: Boolean,
    /** Calls nothing that could block or perform an effect. */
    val simple: Boolean,
    val pos: Pos,
)

/** A `handle ... with` as written. [clauses] are in the order of the effect's operations. */
class HandlerDef(
    val effect: EffectTag,
    /** A clause assigns a `var` from outside itself, or a function that it calls may, so clauses must not overlap when the body forks. */
    val serial: Boolean,
    val clauses: Array<ClauseDef>,
    /** For a handler of `Fail` that only takes errors of some types: their ids, with `|` between them. All others pass it. */
    val only: String? = null,
    /**
     * The variables from outside that the clauses change, or functions that these call may, if a handler around this one could do that too.
     * Then the clauses of both take turns.
     */
    val changes: Array<String> = emptyArray(),
) {
    private val types = only?.let { TheseErrors(it.split('|').toSet()) }

    fun sharesWith(other: HandlerDef) = changes.any { it in other.changes }

    fun takes(error: Any?) = types == null || types.has(error)
}

/** Errors of the types with these [ids]. */
class TheseErrors(private val ids: Set<String>) {
    fun has(error: Any?) = typeId(error) in ids || ANY_INVALID in ids && isOf(error, ANY_INVALID)
}

// ---- Data ----

class TupleV(@JvmField val items: Array<Any?>) {
    override fun equals(other: Any?) = other is TupleV && same(this, other)
    override fun hashCode() = hash(this, 0)
}

data class DurationV(val nanos: Long)

/**
 * A value of an algebraic data type or record. The compiler makes a class for each constructor, with a field for each
 * parameter. The interpreter uses [DataN].
 */
abstract class DataV {
    abstract val ctor: Ctor
    abstract operator fun get(i: Int): Any?
    val size get() = ctor.arity

    /** All of them, maybe as a copy. */
    open val fields: Array<Any?> get() = Array(size, ::get)

    override fun equals(other: Any?) = other is DataV && same(this, other)
    override fun hashCode() = hash(this, 0)
}

/** Whether two values of the same type are equal. However deeply they are nested, this takes no more of the stack. */
private fun same(l: Any?, r: Any?): Boolean {
    var todo: ArrayList<Any?>? = null   // pairs of values with others in them
    /** False if they are not the same. Otherwise they are, or it is known later. */
    fun compare(a: Any?, b: Any?): Boolean {
        if (a === b) return true
        if (a !is DataV && a !is TupleV && a !is PersistentList<*> && a !is PersistentMap<*, *>) return a == b
        val all = todo ?: ArrayList<Any?>().also { todo = it }
        all += a
        all += b
        return true
    }
    var a = l
    var b = r
    while (true) {
        when (a) {
            is DataV -> {
                if (b !is DataV || a.ctor !== b.ctor) return false
                for (i in 0 until a.size) if (!compare(a[i], b[i])) return false
            }
            is TupleV -> {
                if (b !is TupleV || a.items.size != b.items.size) return false
                for (i in a.items.indices) if (!compare(a.items[i], b.items[i])) return false
            }
            is PersistentList<*> -> {
                if (b !is PersistentList<*> || a.size != b.size) return false
                val others = b.iterator()
                for (x in a) if (!compare(x, others.next())) return false
            }
            is PersistentMap<*, *> -> {
                if (b !is PersistentMap<*, *> || a.size != b.size) return false
                for ((k, x) in a) if (!b.containsKey(k) || !compare(x, b[k])) return false
            }
        }
        val rest = todo
        if (rest.isNullOrEmpty()) return true
        b = rest.removeLast()
        a = rest.removeLast()
    }
}

/** What is nested deeper than this has no part in a hash. That is as right for values that are equal, and takes little of the stack. */
private const val HASHED = 200

private fun hash(value: Any?, depth: Int): Int {
    if (depth > HASHED) return 0
    var v = value
    var h = 1
    // The last field is not nested deeper, as a long list is made of those.
    while (v is DataV) {
        h = 31 * h + v.ctor.name.hashCode()
        if (v.size == 0) return h
        for (i in 0 until v.size - 1) h = 31 * h + hash(v[i], depth + 1)
        v = v[v.size - 1]
    }
    return 31 * h + when (v) {
        is TupleV -> v.items.fold(1) { all, x -> 31 * all + hash(x, depth + 1) }
        is PersistentList<*> -> v.fold(1) { all, x -> 31 * all + hash(x, depth + 1) }
        is PersistentMap<*, *> -> v.entries.sumOf { (k, x) -> hash(k, depth + 1) xor hash(x, depth + 1) }
        else -> v.hashCode()
    }
}

/** One with its fields in an array, whatever its constructor. */
class DataN(override val ctor: Ctor, override val fields: Array<Any?>) : DataV() {
    override fun get(i: Int) = fields[i]
}

fun DataV(ctor: Ctor, fields: Array<Any?>) = ctor.make(fields)

/** An object of Java, which has the `extern` type of the class [type]. */
class JavaV(@JvmField val value: Any, val type: String) {
    // What the class says about equality could run anything, and change.
    override fun equals(other: Any?) = other is JavaV && value === other.value
    override fun hashCode() = System.identityHashCode(value)
    override fun toString() = "<$type>"
}

data object RuntimesV

/** A value of the runtime that programs cannot look into. */
interface Opaque {
    /** What it is printed as. */
    val shown: String
    val typeName: String
}

/** A child's key; every one is different, whatever its name. */
class ChildKeyV(val name: String)
class RuntimeStackV(val name: String)

/** `Runtime.deterministic(seed, maxSteps)`. */
class DeterministicV(val seed: Long, val maxSteps: Long)

/** A `var` that a function captures, which other fibers may see. */
class Cell(@Volatile @JvmField var value: Any?)

// ---- For compiled code ----

fun listOf(items: Array<Any?>): Any = persistentListOf(*items)

// ---- Printing ----

fun show(v: Any?, nested: Boolean = false): String = StringBuilder().also { print(v, nested, it, Int.MAX_VALUE) }.toString()

/** The start of what [show] gives. */
fun brief(v: Any?, nested: Boolean = false, limit: Int = 1_000): String {
    val out = StringBuilder()
    print(v, nested, out, limit)
    return if (out.length < limit) out.toString() else out.take(limit).toString() + "..."
}

/** Each key of [map] and then its value. */
fun keysAndValues(map: Map<*, *>) = object : Iterator<Any?> {
    private val entries = map.entries.iterator()
    private var of: Map.Entry<*, *>? = null

    override fun hasNext() = of != null || entries.hasNext()
    override fun next(): Any? {
        val e = of ?: return entries.next().also { of = it }.key
        of = null
        return e.value
    }
}

/** What is still to be printed of a value: its [items], and then [end]. Those of a map are its keys and values in turn. */
private class Open(val items: Iterator<Any?>, val end: String, val isMap: Boolean = false) {
    var printed = 0
}

/** Stops soon after [limit] characters. However deeply [v] is nested, this takes no more of the stack. */
private fun print(v: Any?, nested: Boolean, out: StringBuilder, limit: Int) {
    val open = ArrayList<Open>()
    fun start(text: String, items: Iterator<Any?>, end: String, isMap: Boolean = false) {
        out.append(text)
        open += Open(items, end, isMap)
    }
    fun value(v: Any?, nested: Boolean) {
        when (v) {
            is TupleV -> start("(", v.items.iterator(), ")")
            is DataV -> Dates.text(v)?.let { out.append(it) } ?: run {
                out.append(v.ctor.name)
                if (v.size > 0) start("(", if (v.ctor.type == INVALID) listOf(v[0]).iterator() else v.fields.iterator(), ")")
            }
            is PersistentList<*> -> start("[", v.iterator(), "]")
            is PersistentMap<*, *> -> start("Map(", keysAndValues(v), ")", isMap = true)
            else -> out.append(plain(v, nested))
        }
    }
    value(v, nested)
    while (open.isNotEmpty() && out.length < limit) {
        val o = open.last()
        if (o.items.hasNext()) {
            if (o.printed++ > 0) out.append(if (o.isMap && o.printed % 2 == 0) " -> " else ", ")
            value(o.items.next(), true)
        } else {
            out.append(o.end)
            open.removeLast()
        }
    }
}

private fun plain(v: Any?, nested: Boolean): String = when (v) {
    is String -> if (nested) "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"" else v
    Unit -> "()"
    is DurationV -> when {
        v.nanos % 1_000_000_000 == 0L -> "${v.nanos / 1_000_000_000}s"
        v.nanos % 1_000_000 == 0L -> "${v.nanos / 1_000_000}ms"
        else -> "${v.nanos}ns"
    }
    is EntryV -> "Entry(${v.name})"
    is Opaque -> v.shown
    else -> v.toString()
}

fun typeName(v: Any?): String = when (v) {
    is Long -> "Int"
    is Double -> "Double"
    is String -> "String"
    is Boolean -> "Boolean"
    Unit -> "Unit"
    is TupleV -> "a tuple"
    is DurationV -> "Duration"
    is BytesV -> "Bytes"
    is DataV -> v.ctor.name
    is PersistentList<*> -> "List"
    is PersistentMap<*, *> -> "Map"
    is EntryV -> "Entry"
    is Opaque -> v.typeName
    is JavaV -> "an object of the Java class ${v.type}"
    else -> v?.javaClass?.simpleName ?: "null"
}

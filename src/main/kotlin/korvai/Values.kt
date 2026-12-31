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
) {
    private val types = only?.let { TheseErrors(it.split('|').toSet()) }

    fun takes(error: Any?) = types == null || types.has(error)
}

/** Errors of the types with these [ids]. */
class TheseErrors(private val ids: Set<String>) {
    fun has(error: Any?) = typeId(error) in ids || ANY_INVALID in ids && isOf(error, ANY_INVALID)
}

// ---- Data ----

class TupleV(@JvmField val items: Array<Any?>) {
    override fun equals(other: Any?) = other is TupleV && items.contentEquals(other.items)
    override fun hashCode() = items.contentHashCode()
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

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DataV || ctor !== other.ctor) return false
        for (i in 0 until size) if (this[i] != other[i]) return false
        return true
    }

    override fun hashCode(): Int {
        var h = 1
        for (i in 0 until size) h = 31 * h + this[i].hashCode()
        return 31 * ctor.name.hashCode() + h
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

fun show(v: Any?, nested: Boolean = false): String = StringBuilder().also { Printer(it, Int.MAX_VALUE).print(v, nested) }.toString()

/** The start of what [show] gives. However deeply [v] is nested, this does not run out of stack. */
fun brief(v: Any?, nested: Boolean = false, limit: Int = 1_000): String {
    val out = StringBuilder()
    Printer(out, limit).print(v, nested)
    return if (out.length < limit) out.toString() else out.take(limit).toString() + "..."
}

/** Stops soon after [limit] characters, and with that also limits the depth, as every level prints something. */
private class Printer(private val out: StringBuilder, private val limit: Int) {
    private fun all(vs: Iterable<Any?>, start: String, end: String, each: (Any?) -> Unit = { print(it, true) }) {
        out.append(start)
        var first = true
        for (v in vs) {
            if (out.length >= limit) return
            if (!first) out.append(", ")
            first = false
            each(v)
        }
        out.append(end)
    }

    fun print(v: Any?, nested: Boolean) {
        when (v) {
            is TupleV -> all(v.items.asIterable(), "(", ")")
            is DataV -> {
                Dates.text(v)?.let { out.append(it); return }
                out.append(v.ctor.name)
                if (v.fields.isNotEmpty()) all(if (v.ctor.type == INVALID) listOf(v[0]) else v.fields.asIterable(), "(", ")")
            }
            is PersistentList<*> -> all(v, "[", "]")
            is PersistentMap<*, *> -> all(v.entries, "Map(", ")") {
                it as Map.Entry<*, *>
                print(it.key, true)
                out.append(" -> ")
                print(it.value, true)
            }
            else -> out.append(plain(v, nested))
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

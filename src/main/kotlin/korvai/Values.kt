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
) {
    /** The only way to get the class that compiled code expects of its values. */
    fun make(args: Array<Any?>): DataV = maker?.make(index, args) ?: DataN(this, args)
}

/** Implemented by each compiled module. */
fun interface Maker {
    fun make(index: Int, args: Array<Any?>): DataV
}

/** [builtin] effects are those of the prelude, which may have default handlers. */
class EffectTag(val name: String, val builtin: Boolean)

/** An operation; [index] is its place in the effect's declaration. */
class Op(val effect: EffectTag, val name: String, val index: Int) {
    val isFail = effect.builtin && name == "fail"
    val isActor = effect.builtin && effect.name == "Actor"
    val isGen = effect.builtin && effect.name == "Gen"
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

/** A value of the runtime `korvai.rt` that programs cannot look into. */
interface Opaque {
    /** What it is printed as. */
    val shown: String
    val typeName: String
}

/** A child's key; every one is different, whatever its name. */
class ChildKeyV(val name: String)
class BootV(val start: Any?, val decide: Any?, val bound: Bound?)
class RuntimeStackV(val name: String)

/** `Runtime.deterministic(seed)`. */
class SeedV(val seed: Long)

/** A `var` that a function captures, which other fibers may see. */
class Cell(@Volatile @JvmField var value: Any?)

// ---- Functions ----

/**
 * A function value. `enter` performs a call up to the function's own tail call, which it returns as a [TailCall]
 * instead of making; [force] then makes it. So tail calls never grow the stack, whoever they call.
 */
interface Fn {
    fun enter(ctx: Ctx, args: Array<Any?>, pos: Pos): Any?
    fun enter0(ctx: Ctx, pos: Pos): Any? = enter(ctx, emptyArray(), pos)
    fun enter1(ctx: Ctx, a: Any?, pos: Pos): Any? = enter(ctx, arrayOf(a), pos)
    fun enter2(ctx: Ctx, a: Any?, b: Any?, pos: Pos): Any? = enter(ctx, arrayOf(a, b), pos)
    fun enter3(ctx: Ctx, a: Any?, b: Any?, c: Any?, pos: Pos): Any? = enter(ctx, arrayOf(a, b, c), pos)
}

// Compiled functions by number of parameters; the compiled code itself is `run`.

fun interface Fn0 : Fn {
    fun run(ctx: Ctx): Any?
    override fun enter(ctx: Ctx, args: Array<Any?>, pos: Pos) = run(ctx)
    override fun enter0(ctx: Ctx, pos: Pos) = run(ctx)
}

fun interface Fn1 : Fn {
    fun run(ctx: Ctx, a: Any?): Any?
    override fun enter(ctx: Ctx, args: Array<Any?>, pos: Pos) = run(ctx, args[0])
    override fun enter1(ctx: Ctx, a: Any?, pos: Pos) = run(ctx, a)
}

fun interface Fn2 : Fn {
    fun run(ctx: Ctx, a: Any?, b: Any?): Any?
    override fun enter(ctx: Ctx, args: Array<Any?>, pos: Pos) = run(ctx, args[0], args[1])
    override fun enter2(ctx: Ctx, a: Any?, b: Any?, pos: Pos) = run(ctx, a, b)
}

fun interface Fn3 : Fn {
    fun run(ctx: Ctx, a: Any?, b: Any?, c: Any?): Any?
    override fun enter(ctx: Ctx, args: Array<Any?>, pos: Pos) = run(ctx, args[0], args[1], args[2])
    override fun enter3(ctx: Ctx, a: Any?, b: Any?, c: Any?, pos: Pos) = run(ctx, a, b, c)
}

fun interface FnN : Fn {
    fun run(ctx: Ctx, args: Array<Any?>): Any?
    override fun enter(ctx: Ctx, args: Array<Any?>, pos: Pos) = run(ctx, args)
}

class TailCall(@JvmField val fn: Fn, @JvmField val args: Array<Any?>, @JvmField val pos: Pos)

fun force(v: Any?, ctx: Ctx): Any? {
    var r = v
    while (r is TailCall) r = r.fn.enter(ctx, r.args, r.pos)
    return r
}

/** For compiled code. */
fun tailCall(fn: Fn, args: Array<Any?>, pos: Pos) = TailCall(fn, args, pos)
fun listOf(items: Array<Any?>): Any = persistentListOf(*items)
fun concat(parts: Array<Fn>, ctx: Ctx, pos: Pos): Any =
    persistentListOf<Any?>().builder().also { all -> parts.forEach { all.addAll(call(it, ctx, pos) as PersistentList<*>) } }.build()

fun call(fn: Any?, ctx: Ctx, pos: Pos): Any? = force((fn as Fn).enter0(ctx, pos), ctx)
fun call(fn: Any?, a: Any?, ctx: Ctx, pos: Pos): Any? = force((fn as Fn).enter1(ctx, a, pos), ctx)
fun call(fn: Any?, a: Any?, b: Any?, ctx: Ctx, pos: Pos): Any? = force((fn as Fn).enter2(ctx, a, b, pos), ctx)

/** A function implemented in Kotlin. */
fun interface Native {
    operator fun invoke(ctx: Ctx, args: Array<Any?>, pos: Pos): Any?
}

class NativeFn(private val run: Native) : Fn {
    override fun enter(ctx: Ctx, args: Array<Any?>, pos: Pos) = run(ctx, args, pos)
}

class CtorFn(private val ctor: Ctor) : Fn {
    override fun enter(ctx: Ctx, args: Array<Any?>, pos: Pos) = DataV(ctor, args)
}

class OpFn(private val op: Op) : Fn {
    override fun enter(ctx: Ctx, args: Array<Any?>, pos: Pos) = perform(op, args, ctx, pos)
}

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
                out.append(v.ctor.name)
                if (v.fields.isNotEmpty()) all(v.fields.asIterable(), "(", ")")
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
    is ActorCell -> "Ref(${v.node?.let { it.name + "/" } ?: ""}${v.name})"
    is EntryV -> "Entry(${v.name})"
    is RemoteRef -> "Ref(${v.node.name}/${v.name})"
    is TaskV -> "Task"
    is Fn -> "<function>"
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
    is DataV -> v.ctor.name
    is PersistentList<*> -> "List"
    is PersistentMap<*, *> -> "Map"
    is ActorCell, is RemoteRef -> "Ref"
    is EntryV -> "Entry"
    is TaskV -> "Task"
    is Fn -> "a function"
    is Opaque -> v.typeName
    is JavaV -> "an object of the Java class ${v.type}"
    else -> v?.javaClass?.simpleName ?: "null"
}

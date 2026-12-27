package weft

import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentMap

// Int is Long, Double, String, Boolean and Unit are themselves; List and Map are persistent collections.

data class TupleV(val items: List<Any?>)
data class DurationV(val nanos: Long)

/** A value of an algebraic data type or record. */
class DataV(val ctor: CtorDecl, val fields: List<Any?>) {
    override fun equals(other: Any?) = other is DataV && ctor === other.ctor && fields == other.fields
    override fun hashCode() = 31 * ctor.name.hashCode() + fields.hashCode()
}

class Closure(val params: List<Param>, val body: Expr, val env: Env?, val name: String)
class OpV(val op: OpDecl)

typealias Native = (Ctx, List<Any?>, Pos) -> Any?

/** An `extern` function; the declaration gives it parameter names and defaults. */
class ExternV(val decl: FunDecl, val run: Native)

data object RuntimesV

/** A child's key; every one is different, whatever its name. */
class ChildKeyV(val name: String)
class BootV(val start: Any?, val decide: Any?)
class RuntimeStackV(val name: String)

/** One local binding; environments are linked lists of them, so closures share `var`s. */
class Env(val name: String, @Volatile var value: Any?, val next: Env?)

fun Env?.cell(name: String): Env {
    var e = this
    while (e != null) {
        if (e.name == name) return e
        e = e.next
    }
    error("unresolved local '$name'")
}

fun show(v: Any?, nested: Boolean = false): String = when (v) {
    is String -> if (nested) "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"" else v
    Unit -> "()"
    is TupleV -> v.items.joinToString(", ", "(", ")") { show(it, true) }
    is DataV -> v.ctor.name + if (v.fields.isEmpty()) "" else v.fields.joinToString(", ", "(", ")") { show(it, true) }
    is PersistentList<*> -> v.joinToString(", ", "[", "]") { show(it, true) }
    is PersistentMap<*, *> -> v.entries.joinToString(", ", "Map(", ")") { "${show(it.key, true)} -> ${show(it.value, true)}" }
    is DurationV -> when {
        v.nanos % 1_000_000_000 == 0L -> "${v.nanos / 1_000_000_000}s"
        v.nanos % 1_000_000 == 0L -> "${v.nanos / 1_000_000}ms"
        else -> "${v.nanos}ns"
    }
    is ActorCell -> "Ref(${v.node?.let { it.name + "/" } ?: ""}${v.name})"
    is TaskV -> "Task"
    is Closure, is ExternV, is OpV, is CtorDecl, is Resumption -> "<function>"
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
    is ActorCell -> "Ref"
    is TaskV -> "Task"
    is Closure, is ExternV, is OpV, is CtorDecl, is Resumption -> "a function"
    else -> v?.javaClass?.simpleName ?: "null"
}

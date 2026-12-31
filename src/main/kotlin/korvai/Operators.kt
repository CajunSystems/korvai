@file:JvmName("Operators")

package korvai

fun noMatch(v: Any?, pos: Pos) = Panic("no pattern matches ${brief(v, true)}", pos)

/** Whether the error [v] is of the type with the id [type]. */
fun isOf(v: Any?, type: String) = typeId(v).let { it == type || type == ANY_INVALID && it?.startsWith("$INVALID[") == true }

const val INVALID = "prelude.Invalid"
const val ANY_INVALID = "$INVALID[prelude.Any]"

inline fun runtimeName(type: String, shape: () -> String) = if (type.startsWith("prelude.")) type else type + "#" + shape()

/** The id of the type of an error that can be in a `Fail` with others. */
fun typeId(v: Any?): String? = when (v) {
    is DataV -> v.ctor.type.let { if (it == INVALID) "$it[${v[1]}]" else it }
    is Long -> "prelude.Int"
    is String -> "prelude.String"
    else -> null
}

/**
 * Korvai has one zero, so that a Double equals another wherever they are held: `==`, `<=`, patterns and the keys of maps
 * agree. This turns the JVM's -0.0 into it, and leaves all else as it is.
 */
fun oneZero(x: Double) = x + 0.0

fun negate(v: Any?): Any = when (v) {
    is Boolean -> !v
    is Long -> -v
    is Double -> oneZero(-v)
    else -> DurationV(-(v as DurationV).nanos)
}

fun divide(l: Long, r: Long, pos: Pos): Long = if (r == 0L) throw Panic("division by zero", pos) else l / r
fun remainder(l: Long, r: Long, pos: Pos): Long = if (r == 0L) throw Panic("division by zero", pos) else l % r

/** Applies any operator but `&&` and `||`. The checker has made sure that both sides have the same, suitable type. */
fun binary(op: String, l: Any?, r: Any?, pos: Pos): Any = when (op) {
    "==" -> l == r
    "!=" -> l != r
    "<", ">", "<=", ">=" -> if (l is Double && r is Double) when (op) { "<" -> l < r; ">" -> l > r; "<=" -> l <= r; else -> l >= r }
    else compare(l, r).let { c -> when (op) { "<" -> c < 0; ">" -> c > 0; "<=" -> c <= 0; else -> c >= 0 } }
    else -> when {
        l is Long && r is Long -> when (op) {
            "+" -> l + r
            "-" -> l - r
            "*" -> l * r
            "/" -> divide(l, r, pos)
            else -> remainder(l, r, pos)
        }
        l is Double && r is Double -> when (op) { "+" -> l + r; "-" -> l - r; "*" -> oneZero(l * r); "/" -> oneZero(l / r); else -> oneZero(l % r) }
        l is DurationV && r is DurationV -> DurationV(if (op == "+") l.nanos + r.nanos else l.nanos - r.nanos)
        l is DataV -> if (r is DurationV) Dates.later(l, if (op == "+") r.nanos else negated(r.nanos, pos), pos) else between(l, r as DataV, pos)
        l is DurationV -> scaled(op, l.nanos, r as Long, pos)
        else -> l as String + r as String
    }
}

private fun negated(nanos: Long, pos: Pos) = if (nanos == Long.MIN_VALUE) throw Panic("duration out of range", pos) else -nanos

/** From the instant [r] to [l]. */
private fun between(l: DataV, r: DataV, pos: Pos) = try {
    DurationV(Math.subtractExact((l[0] as DurationV).nanos, (r[0] as DurationV).nanos))
} catch (_: ArithmeticException) {
    throw Panic("duration out of range", pos)
}

private fun scaled(op: String, nanos: Long, by: Long, pos: Pos): DurationV = try {
    DurationV(if (op == "*") Math.multiplyExact(nanos, by) else if (by == -1L) Math.negateExact(nanos) else divide(nanos, by, pos))
} catch (_: ArithmeticException) {
    throw Panic("duration out of range", pos)
}

/** What lists are sorted by: as [compare], and also Doubles, where NaN comes last, and tuples. */
fun order(l: Any?, r: Any?): Int = when (l) {
    is Double -> l.compareTo(r as Double)
    is TupleV -> l.items.indices.firstNotNullOfOrNull { i -> order(l.items[i], (r as TupleV).items[i]).takeIf { it != 0 } } ?: 0
    else -> compare(l, r)
}

/** Orders two values of the same type, which is Int, String, Duration or a date or time, whose largest part is their first field. */
fun compare(l: Any?, r: Any?): Int = when (l) {
    is Long -> l.compareTo(r as Long)
    is String -> l.compareTo(r as String)
    is DataV -> (0 until l.size).firstNotNullOfOrNull { i -> compare(l[i], (r as DataV)[i]).takeIf { it != 0 } } ?: 0
    else -> (l as DurationV).nanos.compareTo((r as DurationV).nanos)
}

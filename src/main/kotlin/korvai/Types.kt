package korvai

/** Types and effect rows. A row is a chain of [RExt] ending in [REmpty] or a [Var] row. */
sealed class Ty
class TCon(val decl: TypeDecl, val args: List<Ty>) : Ty()
class TTuple(val items: List<Ty>) : Ty()
class TFun(val params: List<Ty>, val result: Ty, val row: Ty) : Ty()

/**
 * A type or row parameter, seen from inside the declaration that has it. A handler clause has its own for each parameter
 * of its operation, whose [declared] one is then set. [has] is what a function says about one that it writes, and null for all others, which cannot say anything.
 */
class Rigid(val name: String, val isRow: Boolean, val declared: Rigid? = null, val has: Set<Constraint>? = null) : Ty() {
    fun asType(): Ty = if (isRow) RExt(this, emptyList(), REmpty) else this
}

/** A type or row that inference has yet to find. */
class Var(val isRow: Boolean, var open: Boolean = false) : Ty() {
    /**
     * [open] marks the tail of a row that belongs to a known function: it stands for effects the function
     * does not have, so performing the row can ignore it, but it lets the function be used where more
     * effects are allowed. Without the mark, a tail stands for real effects that are not known yet.
     */
    var link: Ty? = null
}
object REmpty : Ty()

/**
 * What a `Fail` can be: [first], or what [rest] can be, which is another [Errors], [REmpty], or a [Var] row if there can be more.
 * With nothing else it is the same as [first], see [prune]. No value has such a type.
 */
class Errors(val first: TCon, val rest: Ty) : Ty()

/**
 * Stands in a row for the use of one `var`, [name], from outside of the function that uses it. Where the block of that `var`
 * ends this turns into the effect `Mutation`, so no program can write it or see it.
 */
class VarLabel(val name: String) {
    /** Where a function first uses it that is further in than it is. */
    var usedAt: Pos? = null

    /** The block of the `var` has ended, and nothing outside has this in its type. The row of the function around it may, where it means nothing. */
    var over = false
}

/** One member of a row: an [EffectDecl], a [VarLabel], or a [Rigid] row variable that stands for a set of effects. */
class RExt(val key: Any, val args: List<Ty>, val tail: Ty) : Ty() {
    val name get() = when (key) {
        is EffectDecl -> key.name
        is VarLabel -> "Mutation"
        else -> (key as Rigid).name
    }
}

fun prune(t: Ty): Ty {
    var r = t
    while (r is Var) r = r.link ?: return r
    return if (r is Errors && prune(r.rest) === REmpty) r.first else r
}

/** The types in a set of errors, and its end: a [Var] if there can be more. Null if [t] is no set, not even one of a single type. */
fun errorsIn(t: Ty): Pair<List<TCon>, Ty>? {
    val out = ArrayList<TCon>()
    var r = prune(t)
    while (r is Errors) {
        out += r.first
        r = prune(r.rest)
    }
    if (r is TCon && (r.decl.ctors.isNotEmpty() || r.decl.name in setOf("String", "Int"))) return out + r to REmpty
    return if (out.isEmpty()) null else out to r
}

/** What tells the `Invalid[T]` of one `T` from that of another: [of], which says [text]. */
class InvalidId(val of: Any, val text: String) {
    /** That of `Invalid[Any]`, which is for all of them. */
    val isAny get() = (of as? TypeDecl)?.id == "prelude.Any"

    /** Whether it does not depend on a type parameter. */
    val isKnown get() = known(of)
    private fun known(x: Any?): Boolean = if (x is List<*>) x.all(::known) else x !is Rigid

    /** The name of the `T` at run time, once its module has been checked. A type of the program that is declared differently on another node is another one. */
    val name get() = name(of)
    private fun name(x: Any?): String = when (x) {
        is TypeDecl -> runtimeName(x.id) { x.shape }
        is List<*> -> x.drop(1).joinToString(",", (x[0] as? TypeDecl)?.id.orEmpty() + "(", ")") { name(it) }
        else -> error("$text depends on a type parameter")
    }

    /** The [name] in pieces, where a number stands for that of one of the [gaps]. */
    fun pieces(gaps: List<Rigid>): List<Any> {
        val out = ArrayList<Any>()
        val text = StringBuilder()
        fun visit(x: Any?) {
            when (x) {
                is Rigid -> {
                    out += text.toString()
                    text.clear()
                    out += gaps.indexOf(x).toLong()
                }
                is List<*> -> {
                    text.append((x[0] as? TypeDecl)?.id.orEmpty()).append('(')
                    x.drop(1).forEachIndexed { i, a -> if (i > 0) text.append(','); visit(a) }
                    text.append(')')
                }
                else -> text.append(name(x))
            }
        }
        visit(of)
        return out + text.toString()
    }

    /** What [typeId] gives for it. */
    val id get() = "$INVALID[$name]"

    override fun equals(other: Any?) = other is InvalidId && other.of == of
    override fun hashCode() = of.hashCode()
}

/** The name of the parameter with the `T` of an `Invalid[T]`, which programs do not see. */
const val HIDDEN = "the type"

/** What tells the error [t] from others in a set: its declaration, or an [InvalidId]. Null as long as nothing says of what an `Invalid` is. */
fun idOf(t: TCon): Any? {
    if (t.decl.id != INVALID) return t.decl
    // While the program runs, a value of a generic type of the program does not know what the arguments of that are.
    fun key(t: Ty): Any? = when (val p = prune(t)) {
        is TCon -> if (p.args.isEmpty() || !p.decl.id.startsWith("prelude.")) p.decl else keys(p.decl, p.args, ::key)
        is TTuple -> keys("tuple", p.items, ::key)
        is Rigid -> p
        else -> null
    }
    return key(t.args[0])?.let { InvalidId(it, TypePrinter().show(t)) }
}

private fun keys(of: Any, ts: List<Ty>, key: (Ty) -> Any?): Any? = ts.map(key).takeIf { null !in it }?.let { listOf(of) + it }

/** Whether a case for the type with the id [own] gets each error with the id [error]. */
fun covers(own: Any, error: Any) = own == error || own is InvalidId && own.isAny && error is InvalidId

fun errors(ts: List<TCon>, end: Ty): Ty = ts.foldRight(end) { t, rest -> Errors(t, rest) }

fun labels(row: Ty): Pair<List<RExt>, Ty> {
    val out = ArrayList<RExt>()
    var r = prune(row)
    while (r is RExt) {
        if ((r.key as? VarLabel)?.over != true) out += r
        r = prune(r.tail)
    }
    return out to r
}

fun any(t: Ty, test: (Ty) -> Boolean): Boolean {
    val p = prune(t)
    return test(p) || when (p) {
        is TCon -> p.args.any { any(it, test) }
        is TTuple -> p.items.any { any(it, test) }
        is TFun -> p.params.any { any(it, test) } || any(p.result, test) || any(p.row, test)
        is RExt -> p.args.any { any(it, test) } || any(p.tail, test)
        is Errors -> any(p.first, test) || any(p.rest, test)
        else -> false
    }
}

fun subst(t: Ty, map: Map<Rigid, Ty>): Ty = when (val p = prune(t)) {
    is Rigid -> map[p] ?: p
    is TCon -> if (p.args.isEmpty()) p else TCon(p.decl, p.args.map { subst(it, map) })
    is TTuple -> TTuple(p.items.map { subst(it, map) })
    is TFun -> TFun(p.params.map { subst(it, map) }, subst(p.result, map), subst(p.row, map))
    is Errors -> Errors(subst(p.first, map) as TCon, subst(p.rest, map))
    is RExt -> {
        val tail = subst(p.tail, map)
        val row = map[p.key]
        if (row == null) RExt(p.key, p.args.map { subst(it, map) }, tail) else append(tail, row)
    }
    else -> p
}

/** The effects of both rows. Two unknown tails become one. */
private fun append(a: Ty, b: Ty): Ty {
    val (ls, end) = labels(a)
    val (_, endB) = labels(b)
    if (end is Var && endB is Var && end !== endB) {
        endB.open = endB.open && end.open
        end.link = endB
    }
    return ls.foldRight(b) { l, t -> RExt(l.key, l.args, t) }
}

/** Prints types the way they are written, naming unknowns `?1`, `?2` in order of appearance. */
class TypePrinter {
    private val names = HashMap<Var, String>()

    fun show(t: Ty): String = when (val p = prune(t)) {
        is TCon -> name(p.decl.name, p.args)
        is TTuple -> p.items.joinToString(", ", "(", ")") { show(it) }
        is TFun -> {
            val row = row(p.row)
            p.params.joinToString(", ", "(", ")") { show(it) } + " -> " + show(p.result) + if (row == "{}") "" else " / $row"
        }
        is Rigid -> p.name
        is Var -> names.getOrPut(p) { "?${names.size + 1}" }
        is Errors -> errorsIn(p)!!.first.map { show(it) }.sorted().joinToString(" | ")
        is RExt, REmpty -> row(p)
    }

    private fun name(n: String, args: List<Ty>) = n + if (args.isEmpty()) "" else args.joinToString(", ", "[", "]") { show(it) }

    fun row(t: Ty): String {
        val (ls, tail) = labels(t)
        // A function and one that is passed to it can fail with different things.
        val fails = ls.filter { (it.key as? EffectDecl)?.tag?.name == "Fail" }.flatMap { it.args }.takeIf { it.size > 1 }?.map(::errorsIn)?.takeIf { null !in it }
        val all = fails?.flatMap { it!!.first }?.map(::show)?.distinct()?.sorted()?.joinToString(" | ")
        val effects = ls.filter { it.key !is Rigid }.map { if (all != null && (it.key as? EffectDecl)?.tag?.name == "Fail") "Fail[$all]" else name(it.name, it.args) }.distinct().joinToString(", ")
        val tails = ls.filter { it.key is Rigid }.map { it.name }.distinct() + if (tail is Var && !tail.open) listOf(show(tail)) else emptyList()
        return when {
            tails.isEmpty() -> "{$effects}"
            effects.isEmpty() -> tails.joinToString(" | ")
            else -> "{$effects | ${tails.joinToString(" | ")}}"
        }
    }
}

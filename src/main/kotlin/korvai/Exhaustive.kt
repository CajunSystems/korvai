package korvai

/** Pattern-match coverage (Maranget's usefulness check). [errors] gives all types that a `RuleError` can have, or null if they are not known yet. */
class Exhaustive(private val errors: (TypePat) -> List<Any>? = { null }) {
    /** An error that no case with a type can be for. */
    object Other

    /** An example value that no row of [rows] matches, or null if there is none. */
    fun missing(rows: List<Pattern>): String? = witness(rows.map { listOf(it) }, 1)?.single()

    /** Whether [p] can match something that [earlier] do not. */
    fun useful(earlier: List<Pattern>, p: Pattern) = useful(earlier.map { listOf(it) }, listOf(p))

    /** The lists with [size] items, or with that many or [more]. Patterns that look at fewer items see no difference between the latter. */
    private data class Length(val size: Int, val more: Boolean)

    /** The constructor at the head of a pattern: a [CtorDecl], a tuple size or a literal; null for a variable. A [TypePat] has its [TypeDecl]. Lists have none, see [cases]. */
    private fun head(p: Pattern): Any? = when (p) {
        is CtorPat -> p.ctor
        is TypePat -> p.id ?: p.decl
        is TuplePat -> p.items.size
        is LitPat -> listOf(p.value)
        else -> null
    }

    private fun isOpen(p: Pattern) = p is WildPat || p is VarPat

    /** Patterns for the parts of a value with the head [h], or null if [p] does not match any of these. */
    private fun args(p: Pattern, h: Any): List<Pattern>? = when {
        isOpen(p) -> List(arity(h)) { WildPat(p.pos) }
        p is ListPat -> {
            val more = (h as Length).size - p.items.size
            if (if (p.rest == null) h.more || more != 0 else more < 0) null else p.items + List(more) { WildPat(p.pos) }
        }
        p is TypePat && p.id != null && covers(p.id!!, h) -> emptyList()
        head(p) != h -> null
        p is CtorPat -> p.args
        p is TuplePat -> p.items
        else -> emptyList()
    }

    private fun arity(h: Any) = when (h) {
        is CtorDecl -> h.params.size
        is Int -> h
        is Length -> h.size
        else -> 0
    }

    private fun specialize(rows: List<List<Pattern>>, h: Any) = rows.mapNotNull { r -> args(r[0], h)?.plus(r.drop(1)) }

    private fun defaults(rows: List<List<Pattern>>) = rows.filter { isOpen(it[0]) }.map { it.drop(1) }

    /** Every head a value of this column can have, or null if there is no finite list. */
    private fun allHeads(rows: List<List<Pattern>>): List<Any>? {
        val p = rows.map { it[0] }.firstOrNull { !isOpen(it) } ?: return null
        return when (p) {
            is CtorPat -> if (rows.any { (it[0] as? CtorPat)?.onAny == true }) null else p.ctor.type.ctors
            is TypePat -> errors(p)
            is TuplePat -> listOf(p.items.size)
            is ListPat -> {
                // From here on no pattern asks for an exact length, or for more items.
                val last = rows.maxOf { (it[0] as? ListPat)?.run { if (rest == null) items.size + 1 else items.size } ?: 0 }
                List(last) { Length(it, false) } + Length(last, true)
            }
            is LitPat -> if (p.onAny) null else when (p.value) {
                is Boolean -> listOf(listOf(true), listOf(false))
                Unit -> listOf(listOf(Unit))
                else -> null
            }
            else -> null
        }
    }

    private fun describe(h: Any, args: List<String>) = when (h) {
        is CtorDecl -> h.name + args.filterIndexed { i, _ -> h.params[i].name != HIDDEN }.let { if (it.isEmpty()) "" else it.joinToString(", ", "(", ")") }
        Other -> "_"
        is TypeDecl -> "_: ${h.name}"
        is InvalidId -> "_: ${h.text}"
        is Int -> args.joinToString(", ", "(", ")")
        is Length -> (if (h.more) args + ".." else args).joinToString(", ", "[", "]")
        else -> show((h as List<*>)[0], true)
    }

    private fun witness(rows: List<List<Pattern>>, width: Int): List<String>? {
        if (width == 0) return if (rows.isEmpty()) emptyList() else null
        val heads = allHeads(rows)
        if (heads == null) return witness(defaults(rows), width - 1)?.let { listOf("_") + it }
        for (h in heads) {
            val n = arity(h)
            val w = witness(specialize(rows, h), n + width - 1) ?: continue
            return listOf(describe(h, w.take(n))) + w.drop(n)
        }
        return null
    }

    private fun useful(rows: List<List<Pattern>>, p: List<Pattern>): Boolean {
        if (p.isEmpty()) return rows.isEmpty()
        val h = head(p[0])
        val heads = if (h != null) listOf(h) else allHeads(rows + listOf(p)) ?: return useful(defaults(rows), p.drop(1))
        return heads.any { args(p[0], it)?.let { a -> useful(specialize(rows, it), a + p.drop(1)) } == true }
    }
}

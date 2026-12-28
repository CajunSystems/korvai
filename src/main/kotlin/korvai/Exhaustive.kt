package korvai

/** Pattern-match coverage (Maranget's usefulness check). */
object Exhaustive {
    /** An example value that no row of [rows] matches, or null if there is none. */
    fun missing(rows: List<Pattern>): String? = witness(rows.map { listOf(it) }, 1)?.single()

    /** Whether [p] can match something that [earlier] do not. */
    fun useful(earlier: List<Pattern>, p: Pattern) = useful(earlier.map { listOf(it) }, listOf(p))

    /** The constructor at the head of a pattern: a [CtorDecl], a tuple size or a literal; null for a variable. */
    private fun head(p: Pattern): Any? = when (p) {
        is CtorPat -> p.ctor
        is TuplePat -> p.items.size
        is LitPat -> listOf(p.value)
        else -> null
    }

    private fun args(p: Pattern) = when (p) {
        is CtorPat -> p.args
        is TuplePat -> p.items
        else -> emptyList()
    }

    private fun arity(h: Any) = when (h) {
        is CtorDecl -> h.params.size
        is Int -> h
        else -> 0
    }

    private fun specialize(rows: List<List<Pattern>>, h: Any) = rows.mapNotNull { r ->
        when (head(r[0])) {
            null -> List(arity(h)) { WildPat(r[0].pos) } + r.drop(1)
            h -> args(r[0]) + r.drop(1)
            else -> null
        }
    }

    private fun defaults(rows: List<List<Pattern>>) = rows.filter { head(it[0]) == null }.map { it.drop(1) }

    /** Every head a value of this column can have, or null if there is no finite list. */
    private fun allHeads(rows: List<List<Pattern>>): List<Any>? {
        val p = rows.map { it[0] }.firstOrNull { head(it) != null } ?: return null
        return when (p) {
            is CtorPat -> if (rows.any { (it[0] as? CtorPat)?.onAny == true }) null else p.ctor.type.ctors
            is TuplePat -> listOf(p.items.size)
            is LitPat -> if (p.onAny) null else when (p.value) {
                is Boolean -> listOf(listOf(true), listOf(false))
                Unit -> listOf(listOf(Unit))
                else -> null
            }
            else -> null
        }
    }

    private fun describe(h: Any, args: List<String>) = when (h) {
        is CtorDecl -> h.name + if (args.isEmpty()) "" else args.joinToString(", ", "(", ")")
        is Int -> args.joinToString(", ", "(", ")")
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
        if (h != null) return useful(specialize(rows, h), args(p[0]) + p.drop(1))
        val heads = allHeads(rows) ?: return useful(defaults(rows), p.drop(1))
        return heads.any { useful(specialize(rows, it), List(arity(it)) { _ -> WildPat(p[0].pos) } + p.drop(1)) }
    }
}

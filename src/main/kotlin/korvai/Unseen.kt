package korvai

/** Where a program goes on after any error without a look at it, and where it says `/ _` for no effects: `korvai check --warn` lists both. That can be right, so it is no error. */
internal object Unseen {
    /** What to say about [module], in the order of its text. */
    fun find(module: Module): List<KorvaiError> {
        val found = LinkedHashMap<Pos, KorvaiError>()
        fun look(e: Expr) {
            if (e is Call) dropped(e)?.let { (pos, msg) -> found[pos] = KorvaiError(pos, msg, isWarning = true) }
            parts(e).forEach(::look)
        }
        for (d in module.decls) when (d) {
            is FunDecl -> {
                if (d.row?.isInferred == true && labels(d.signature.row).first.isEmpty()) found[d.pos] = KorvaiError(d.pos, "${d.shown} is pure", "leave out / _", isWarning = true)
                d.params.forEach { p -> p.default?.let(::look) }
                d.body?.let(::look)
            }
            is ValDecl -> d.value?.let(::look)
            is TestDecl -> look(d.body)
            is TypeDecl, is CtorDecl, is EffectDecl -> Unit
        }
        return found.values.sortedWith(compareBy({ it.pos.line }, { it.pos.col }))
    }

    /** Where the call of a `recover`, which a `with` for an error is too, takes what it has no name and no type for. */
    private fun dropped(e: Call): Pair<Pos, String>? {
        val f = e.fn as? Name ?: return null
        if (f.name != "\$recover" && (f.target as? DeclTarget)?.decl !== Korvai.prelude.values["recover"]) return null
        val cases = e.args.map { it.value }.filterIsInstance<Lambda>().lastOrNull()?.takeIf { it.params.size == 1 } ?: return null
        val only = cases.params.single()
        if (!cases.cases) return if (only.name == "_" && only.type == null) cases.pos to "this drops every error unseen" else null
        val rest = (cases.body as? Match)?.arms?.firstOrNull { it.pattern is WildPat } ?: return null
        return rest.pattern.pos to "this drops every other error unseen"
    }

    private fun parts(e: Expr): List<Expr> = when (e) {
        is Itself -> listOf(e.of)
        is Lit, is Name -> emptyList()
        is Call -> listOf(e.fn) + e.args.map { it.value }
        is Select -> listOfNotNull(e.target)
        is Lambda -> listOf(e.body)
        is Block -> e.stmts.map { s -> when (s) { is ExprStmt -> s.expr; is Let -> s.value; is Assign -> s.value } }
        is If -> listOfNotNull(e.cond, e.then, e.otherwise)
        is Match -> listOf(e.subject) + e.arms.flatMap { listOfNotNull(it.guard, it.body) }
        is ListExpr -> e.items
        is TupleExpr -> e.items
        is Binary -> listOf(e.left, e.right)
        is Unary -> listOf(e.operand)
        is TryFinally -> listOf(e.body, e.cleanup)
        is Handle -> listOf(e.body) + e.clauses.map { it.body } + listOfNotNull(e.returnClause?.body)
    }
}

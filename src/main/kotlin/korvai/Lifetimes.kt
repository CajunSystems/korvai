package korvai

/**
 * Finds fibers and actors that could go on after a handler that they use has returned. They belong to the nearest *group*
 * around their start: a `scope`, the body of a fiber or actor, or a runtime. So the handler must not be inside of that.
 *
 * What a fiber or actor uses is the row of its body, which the [Checker] has inferred. Runs on a whole program after it.
 * Code counts where it stands, also inside a lambda, and a function that is passed on counts for the place where it is
 * passed. Of a function that comes out of a data structure or a call it knows nothing, and then it is still a panic.
 */
internal class Lifetimes(private val modules: List<Module>) {
    private sealed interface Around

    /** Ends what is started in it. */
    private data object Group : Around
    private class Handled(val effects: Set<EffectDecl>) : Around

    /** What a function, val or lambda does: all of this only grows. */
    private class Summary {
        /** The effects, and the row parameters, that are used by what it starts and that then belongs to its caller's group. */
        val starts = LinkedHashSet<Any>()

        /** How it calls its parameters, and those of functions around it. */
        val params = LinkedHashMap<Param, Calls>()
    }

    /** Parameter number [index] of [of], a [FunDecl] or [Lambda]. */
    private data class Param(val of: Any, val index: Int)

    /** Something is called inside handlers for the effects in [handled], and [outside] of any group of the function itself. */
    private class Calls {
        val handled = LinkedHashSet<EffectDecl>()
        var outside = false
    }

    /** What a local name stands for: a parameter, or what using [value] does, which is a lambda or another name. */
    private class Known(val param: Param? = null, val value: Expr? = null, val does: Summary? = null)

    private class Scope(val parent: Scope?) {
        val names = HashMap<String, Known?>()
        fun find(n: String): Known? = if (n in names) names[n] else parent?.find(n)
    }

    private val summaries = HashMap<Any, Summary>()
    private val errors = LinkedHashMap<Pair<Pos, String>, KorvaiError>()
    private val prelude = modules.first()
    private fun op(effect: String, name: String) = prelude.effects.getValue(effect).op(name)!!

    /** They start what their row parameter stands for. */
    private val starters = setOf(op("Fiber", "fork"), op("Actors", "spawn"), op("Supervision", "startChild"), op("Supervision", "restartChild"))

    /** Those written in Kotlin whose functions run in a group of their own. */
    private val groups: Set<Decl> = (listOf("scope", "race", "timeLimit", "entry", "boot").map { prelude.values.getValue(it) } +
        listOf("RuntimeStack.run", "DeterministicRuntime.run", "DeterministicRuntime.cluster").map { prelude.methods.getValue(it) }).toSet()
    private val fail = prelude.effects.getValue("Fail")
    private var changed = false

    /** Around the place that is being looked at, innermost last, and the function that all of it is in. */
    private var around = ArrayList<Around>()
    private var owner = Summary()

    fun check(): List<KorvaiError> {
        do {
            changed = false
            modules.forEach { m -> m.decls.forEach(::decl) }
        } while (changed)
        modules.forEach { m -> m.tests.forEach { t -> inside(Summary()) { expr(t.body, Scope(null)) } } }
        return errors.values.toList()
    }

    private fun summary(of: Any) = summaries.getOrPut(of) { Summary() }

    private fun inside(s: Summary, look: () -> Unit) {
        val before = owner to around
        owner = s
        around = ArrayList()
        look()
        owner = before.first
        around = before.second
    }

    private fun decl(d: Decl) {
        when (d) {
            is FunDecl -> inside(summary(d)) {
                val s = Scope(null)
                d.params.forEachIndexed { i, p ->
                    p.default?.let { expr(it, s) }
                    s.names[p.name] = Known(Param(d, i))
                }
                d.body?.let { expr(it, s) }
            }
            is ValDecl -> inside(summary(d)) { d.value?.let { expr(it, Scope(null)) } }
            else -> Unit
        }
    }

    // ---- Where things happen ----

    /** Something is started here that uses [effects], each an [EffectDecl] or a [Rigid]. [what] says what it is. */
    private fun start(effects: Collection<Any>, pos: Pos, what: String) {
        next@ for (e in effects) {
            if (e === fail) continue // it ends the fiber or actor and goes no further
            for (a in around.asReversed()) when (a) {
                Group -> continue@next
                is Handled -> if (e in a.effects) {
                    outlives(e as EffectDecl, pos, what)
                    continue@next
                }
            }
            if (owner.starts.add(e)) changed = true
        }
    }

    private fun outlives(e: EffectDecl, pos: Pos, what: String) {
        val msg = "$what can outlive the handler for ${e.name}, which it uses"
        errors.putIfAbsent(pos to msg, KorvaiError(pos, msg, "put it in scope { ... } inside the handler, so that it ends first"))
    }

    /** [param] is called here, or passed on. */
    private fun called(param: Param) {
        val p = owner.params.getOrPut(param) { Calls() }
        for (a in around.asReversed()) when (a) {
            Group -> return
            is Handled -> if (p.handled.addAll(a.effects)) changed = true
        }
        if (!p.outside) {
            p.outside = true
            changed = true
        }
    }

    /** What [target] does counts for this place. [vars] is what its type and row parameters stand for here. */
    private fun use(target: Target, name: String, vars: Map<Rigid, Ty>?, pos: Pos, s: Scope) {
        when (target) {
            is OpTarget -> if (target.op in starters) start(vars.orEmpty().filterKeys { it.isRow }.values.flatMap { effects(it) }, pos, if (target.op.name == "fork") "this fiber" else "this actor")
            is DeclTarget -> if (target.decl !is CtorDecl) start(
                summary(target.decl).starts.toList().flatMap { e -> if (e is Rigid) vars?.get(e)?.let { effects(it) }.orEmpty() else listOf(e) }, pos, "what '$name' starts here",
            )
            LocalTarget -> s.find(name)?.let { k ->
                k.param?.let(::called)
                k.does?.let { d ->
                    start(d.starts.toList(), pos, "what '$name' starts here")
                    for ((p, how) in d.params.toList()) within(how) { called(p) }
                }
            }
        }
    }

    private fun effects(row: Ty): List<Any> = labels(row).first.map { l -> (l.key as? Rigid)?.let { it.declared ?: it } ?: l.key }

    /** Looks at what is called as [how] says, which is null if it is not called at all. */
    private fun within(how: Calls?, look: () -> Unit) {
        val size = around.size
        if (how?.outside != true) around += Group
        how?.handled?.let { around += Handled(it.toSet()) }
        look()
        while (around.size > size) around.removeLast()
    }

    /** Looks at what is passed to [t], or to the local [known], as parameter number [i]. */
    private fun passed(t: Target?, known: Known?, i: Int, look: () -> Unit) {
        val other = when (val v = known?.value) {
            is Name -> v.target
            is Select -> v.resolved
            else -> null
        }
        if (other != null && other != LocalTarget) return passed(other, null, i, look)
        val d = (t as? DeclTarget)?.decl as? FunDecl
        when {
            t is OpTarget && t.op in starters || d != null && d in groups -> within(null, look)
            d?.body != null -> within(summary(d).params[Param(d, i)], look)
            known?.value is Lambda -> within(known.does!!.params[Param(known.value, i)], look)
            else -> look()
        }
    }

    // ---- Expressions ----

    private fun expr(e: Expr, s: Scope) {
        when (e) {
            is Itself -> error("only made after this")
            is Lit -> Unit
            is Name -> use(e.target!!, e.name, e.vars, e.pos, s)
            is Select -> {
                e.target?.let { expr(it, s) }
                val target = if (e.target == null) e.resolved else (e.member as? FunMember)?.target
                target?.let { use(it, e.name, e.vars, e.pos, s) }
            }
            is Call -> call(e, s)
            is Lambda -> {
                val inner = Scope(s)
                e.params.forEachIndexed { i, p -> inner.names[p.name] = Known(Param(e, i)) }
                expr(e.body, inner)
            }
            is Block -> block(e, Scope(s))
            is If -> {
                expr(e.cond, s)
                expr(e.then, s)
                e.otherwise?.let { expr(it, s) }
            }
            is Match -> {
                expr(e.subject, s)
                for (arm in e.arms) {
                    val inner = Scope(s)
                    pattern(arm.pattern, inner)
                    arm.guard?.let { expr(it, inner) }
                    expr(arm.body, inner)
                }
            }
            is ListExpr -> e.items.forEach { expr(it, s) }
            is TupleExpr -> e.items.forEach { expr(it, s) }
            is Binary -> {
                expr(e.left, s)
                expr(e.right, s)
            }
            is Unary -> expr(e.operand, s)
            is TryFinally -> {
                expr(e.body, s)
                expr(e.cleanup, s)
            }
            is Handle -> {
                around += Handled(setOf(e.decl))
                expr(e.body, s)
                around.removeLast()
                // Clauses run outside of their handler.
                for (c in e.clauses + listOfNotNull(e.returnClause)) {
                    val inner = Scope(s)
                    c.params.forEach { inner.names[it] = null }
                    inner.names["resume"] = null
                    expr(c.body, inner)
                }
            }
        }
    }

    private fun call(e: Call, s: Scope) {
        val f = e.fn
        val self = (f as? Select)?.target
        val member = (f as? Select)?.member as? FunMember
        val target = if (member != null) member.target else if (f is Name) f.target else if (self == null) (f as? Select)?.resolved else null
        val name = (f as? Name)?.name ?: (f as? Select)?.name.orEmpty()
        val known = if (target == LocalTarget) s.find(name) else null
        if (member != null) passed(target, known, 0) { expr(self!!, s) }
        if (target != null) use(target, name, (f as? Name)?.vars ?: (f as? Select)?.vars, e.pos, s) else expr(f, s)
        e.args.forEachIndexed { i, a -> passed(target, known, (e.slots?.get(i) ?: i) + if (member != null) 1 else 0) { expr(a.value, s) } }
    }

    private fun block(b: Block, s: Scope) {
        for (st in b.stmts) when (st) {
            is ExprStmt -> expr(st.expr, s)
            is Let -> {
                val v = st.value
                val name = st.pattern as? VarPat
                if ((v is Lambda || v is Name || v is Select && v.target == null) && name != null && !st.mutable) {
                    // It counts where the name is used.
                    val does = summary(v)
                    inside(does) { expr(v, s) }
                    s.names[name.name] = Known(value = (v as? Name)?.takeIf { it.target == LocalTarget }?.let { s.find(it.name)?.value } ?: v, does = does)
                } else {
                    expr(v, s)
                    pattern(st.pattern, s)
                }
            }
            is Assign -> expr(st.value, s)
        }
    }

    private fun pattern(p: Pattern, s: Scope) {
        when (p) {
            is WildPat, is LitPat -> Unit
            is VarPat -> s.names[p.name] = null
            is TypePat -> pattern(p.inner, s)
            is TuplePat -> p.items.forEach { pattern(it, s) }
            is ListPat -> (p.items + listOfNotNull(p.rest)).forEach { pattern(it, s) }
            is CtorPat -> p.args.forEach { pattern(it, s) }
        }
    }
}

package korvai

/**
 * Makes sure that no two fibers can use the same `var`, which nothing else would order, and finds the handlers whose
 * clauses must not overlap. Runs on a whole program, once its types are known.
 *
 * Only functions can carry a `var` elsewhere, so this follows where functions go. Of every value it knows the [Atom]s:
 * what a function in it may do. Parameters stand for whatever they are given, as a [Source]. It does not tell apart the
 * calls of a function or the parts of a value, so it can reject a program that is fine, but not the other way round.
 *
 * All that it learns only ever grows, so it goes over the program until there is nothing new.
 */
internal class Sharing(private val modules: List<Module>, private val fields: (CtorDecl) -> List<Ty>) {
    private sealed interface Atom

    /** Uses a `var` that is outside of the function. */
    private data class Touches(val v: Local) : Atom

    /** Gives a function that uses a `var` that each call of this one makes. */
    private data class Makes(val v: Local) : Atom

    /** Whatever [s] is given. */
    private data class From(val s: Source) : Atom

    /** Passes what it is given on to another fiber. */
    private data object Shares : Atom

    /** Gives functions that use [v] to what it is given. */
    private data class Gives(val v: Local) : Atom

    /** A variable. [level] is how many functions it is in. */
    private class Local(val name: String, val level: Int, val mutable: Boolean, val resumes: OpDecl? = null) {
        val holds = HashSet<Atom>()
    }

    /** A parameter, or what an operation gives back. */
    private class Source(val ofLambda: Boolean) {
        /** Reaches another fiber. */
        var shared = false

        /** Something that uses this `var` is passed here. */
        var touches: Local? = null

        /** If it is a function, it is called with one that uses this `var`. */
        var given: Local? = null
    }

    /** What is known of a top-level function or val: [uses] is what its code touches, and [gives] what its result holds. */
    private class Summary {
        val uses = HashSet<Atom>()
        val gives = HashSet<Atom>()
    }

    /** A function or clause that is being looked at, and what it uses from outside itself. */
    private class Frame(val clauseOf: Handle? = null) {
        val uses = HashSet<Atom>()
    }

    private val sources = HashMap<Pair<Any, Int>, Source>()
    private val locals = HashMap<Any, Local>()
    private val summaries = HashMap<Decl, Summary>()
    private val holders = HashMap<TypeDecl, Boolean>()
    private val frames = ArrayList<Frame>()
    private val errors = LinkedHashMap<Pair<Pos, String>, KorvaiError>()
    private val fail = modules.first().effects.getValue("Fail")
    private var changed = false

    fun check(): List<KorvaiError> {
        val prelude = modules.first()
        fun op(effect: String, name: String) = prelude.effects.getValue(effect).op(name)!!
        source(op("Fiber", "fork"), 0).shared = true
        source(op("Actors", "spawn"), 1).shared = true
        for (f in listOf("entry", "boot")) source(prelude.values.getValue(f), 0).shared = true
        do {
            changed = false
            modules.forEach { m -> m.decls.forEach(::decl) }
        } while (changed)
        return errors.values.sortedWith(compareBy({ it.pos.file }, { it.pos.line }, { it.pos.col }))
    }

    private fun source(of: Any, i: Int, ofLambda: Boolean = false) = sources.getOrPut(of to i) { Source(ofLambda) }
    private fun summary(d: Decl) = summaries.getOrPut(d) { Summary() }

    private fun <A> MutableSet<A>.grow(by: Collection<A>) {
        if (addAll(by)) changed = true
    }

    // ---- Types ----

    /** Whether a value of type [t] can hold a function. */
    private fun canHold(t: Ty?): Boolean = when (val p = prune(t ?: return true)) {
        is TFun -> true
        is Rigid -> true
        is TTuple -> p.items.any(::canHold)
        is TCon -> p.decl.name !in NO_FUNCTIONS && p.args.any(::canHold) || hasFunction(p.decl)
        else -> false
    }

    /** Whether values of [d] hold functions whatever its parameters are. */
    private fun hasFunction(d: TypeDecl): Boolean = holders[d] ?: run {
        holders[d] = false // for types that contain themselves
        fun inside(t: Ty): Boolean = when (val p = prune(t)) {
            is TFun -> true
            is TTuple -> p.items.any(::inside)
            is TCon -> p.decl.name !in NO_FUNCTIONS && p.args.any(::inside) || hasFunction(p.decl)
            else -> false
        }
        (d.name == "Boot" && d.pos.file == Natives.PRELUDE || d.ctors.any { c -> fields(c).any(::inside) }).also { holders[d] = it }
    }

    // ---- Declarations ----

    private class Scope(val parent: Scope?) {
        val names = HashMap<String, Local>()
        fun find(n: String): Local = names[n] ?: parent!!.find(n)
    }

    private fun decl(d: Decl) {
        when (d) {
            is FunDecl -> top(d) {
                val s = params(d, d.params, d.signature.params)
                d.body?.let { expr(it, s) }.orEmpty()
            }
            is ValDecl -> top(d) { d.value?.let { expr(it, Scope(null)) }.orEmpty() }
            is TestDecl -> top(d) { expr(d.body, Scope(null)) }
            is TypeDecl -> d.ctors.forEach { c -> top(c) { params(c, c.params, fields(c)); emptySet() } }
            is EffectDecl -> d.ops.forEach { o -> top(d) { params(o, o.params, null); emptySet() } }
            is CtorDecl -> Unit
        }
    }

    private fun top(d: Decl, body: () -> Set<Atom>) {
        val f = Frame()
        frames += f
        val result = body()
        frames.removeLast()
        summary(d).uses.grow(f.uses)
        summary(d).gives.grow(result.filter { it !is From })
    }

    private fun params(of: Any, ps: List<Param>, types: List<Ty>?): Scope {
        val s = Scope(null)
        ps.forEachIndexed { i, p ->
            p.default?.let { expr(it, s) }
            bind(p, p.name, s, if (canHold(types?.get(i))) setOf(From(source(of, i))) else emptySet())
        }
        return s
    }

    private fun bind(key: Any, name: String, s: Scope, holds: Set<Atom>, mutable: Boolean = false, resumes: OpDecl? = null) {
        val l = locals.getOrPut(key) { Local(name, frames.size, mutable, resumes) }
        l.holds.grow(holds)
        s.names[name] = l
    }

    // ---- Where functions go ----

    /** All the functions around this place that are further in than [level] use [atoms]. */
    private fun use(atoms: Collection<Atom>, level: Int = 0) {
        for (i in level until frames.size) frames[i].uses += atoms
    }

    private fun use(l: Local): Set<Atom> {
        use(l.holds, l.level)
        if (l.mutable) use(listOf(Touches(l)), l.level)
        return l.holds.toSet()
    }

    private fun cannotShare(v: Local, pos: Pos) {
        val msg = "var '${v.name}' cannot be shared with another fiber or actor"
        errors.putIfAbsent(pos to msg, KorvaiError(pos, "$msg, and a function that uses it gets there from here", "copy it to a val first, or keep it in an actor or a handler"))
    }

    /** A value goes to another fiber. */
    private fun cross(atoms: Set<Atom>, pos: Pos) {
        for (a in atoms) when (a) {
            is Touches -> cannotShare(a.v, pos)
            is From -> if (!a.s.shared) {
                a.s.shared = true
                changed = true
            }
            else -> Unit
        }
    }

    private fun touched(atoms: Set<Atom>): Local? = atoms.firstNotNullOfOrNull { (it as? Touches)?.v ?: (it as? From)?.s?.touches }

    /** A function in [to] may be called with one that uses [v]. */
    private fun give(v: Local, to: Set<Atom>, pos: Pos) {
        for (a in to) when (a) {
            Shares -> cannotShare(v, pos)
            is From -> if (a.s.given == null) {
                a.s.given = v
                changed = true
            }
            else -> Unit
        }
    }

    /** A value is passed to [s]. */
    private fun pass(atoms: Set<Atom>, s: Source, pos: Pos) {
        if (s.shared) cross(atoms, pos)
        s.given?.let { give(it, atoms, pos) }
        if (s.touches == null) touched(atoms)?.let {
            s.touches = it
            changed = true
        }
    }

    /** A function's parts, itself included if it is a value, meet in a call: each may be given any of the others. */
    private fun meet(parts: List<Pair<Set<Atom>, Pos>>) {
        parts.forEachIndexed { i, (a, pos) ->
            val gives = a.firstNotNullOfOrNull { (it as? Gives)?.v }
            val touches = a.firstNotNullOfOrNull { (it as? Touches)?.v }
            if (Shares !in a && gives == null && touches == null) return@forEachIndexed
            parts.forEachIndexed { j, (b, other) ->
                if (i != j) {
                    if (Shares in a) cross(b, other)
                    (gives ?: touches)?.let { give(it, b, pos) }
                }
            }
        }
        // Clauses that run at the same time could both use what a function in them does.
        frames.forEachIndexed { level, f ->
            if (f.clauseOf != null && f.clauseOf.decl !== fail && !f.clauseOf.serial && parts.any { (a, _) -> a.any { isFromOutside(it, level) } }) {
                f.clauseOf.serial = true
                changed = true
            }
        }
    }

    private fun isFromOutside(a: Atom, level: Int) = when (a) {
        is Touches -> a.v.level <= level
        is From -> a.s.ofLambda || a.s.touches != null
        else -> false
    }

    /** What the result of a call can hold: anything that it was given or that it makes. */
    private fun result(parts: List<Pair<Set<Atom>, Pos>>, of: Expr, more: Set<Atom> = emptySet()): Set<Atom> {
        if (!canHold(of.ty)) return emptySet()
        val all = parts.flatMapTo(HashSet(more)) { it.first }
        return all + all.mapNotNull { a -> (a as? Makes)?.let { Touches(it.v) } }
    }

    /** What a function is, given what its code uses, its parameters and what its result holds. */
    private fun function(uses: Set<Atom>, params: List<Source>, result: Set<Atom>): Set<Atom> {
        val out = HashSet(uses)
        if (params.any { it.shared }) out += Shares
        params.forEach { p -> p.given?.let { out += Gives(it) } }
        for (a in result) when (a) {
            is Touches -> if (a !in uses) out += Makes(a.v)
            is From -> Unit
            else -> out += a
        }
        return out
    }

    // ---- Expressions ----

    private fun expr(e: Expr, s: Scope): Set<Atom> {
        val a = atoms(e, s)
        return if (a.isEmpty() || canHold(e.ty)) a else emptySet()
    }

    private fun all(es: List<Expr>, s: Scope): Set<Atom> = es.flatMapTo(HashSet()) { expr(it, s) }

    private fun atoms(e: Expr, s: Scope): Set<Atom> = when (e) {
        is Lit -> emptySet()
        is Name -> value(e.target!!, e.name, s)
        is Call -> call(e, s)
        is Select -> {
            val self = e.target
            val m = e.member
            if (self == null) value(e.resolved!!, e.name, s)
            else if (m is FunMember) known(m.target, listOf(Triple(expr(self, s), 0, self.pos)), e, e.name, s)
            else expr(self, s)
        }
        is Lambda -> {
            val f = Frame()
            frames += f
            val inner = Scope(s)
            val ps = e.params.mapIndexed { i, p ->
                source(e, i, ofLambda = true).also { bind(p, p.name, inner, if (canHold(p.ty)) setOf(From(it)) else emptySet()) }
            }
            val result = expr(e.body, inner)
            frames.removeLast()
            function(f.uses, ps, result)
        }
        is Block -> block(e, Scope(s))
        is If -> {
            expr(e.cond, s)
            expr(e.then, s) + e.otherwise?.let { expr(it, s) }.orEmpty()
        }
        is Match -> {
            val v = expr(e.subject, s)
            e.arms.flatMapTo(HashSet()) { arm ->
                val inner = Scope(s)
                pattern(arm.pattern, v, inner, false)
                arm.guard?.let { expr(it, inner) }
                expr(arm.body, inner)
            }
        }
        is ListExpr -> all(e.items, s)
        is TupleExpr -> all(e.items, s)
        is Binary -> emptySet<Atom>().also { all(listOf(e.left, e.right), s) }
        is Unary -> emptySet<Atom>().also { expr(e.operand, s) }
        is TryFinally -> expr(e.body, s).also { expr(e.cleanup, s) }
        is Handle -> handle(e, s)
    }

    private fun value(t: Target, name: String, s: Scope): Set<Atom> = when (t) {
        LocalTarget -> use(s.find(name))
        is OpTarget -> function(emptySet(), t.op.params.indices.map { source(t.op, it) }, emptySet())
        is DeclTarget -> {
            val d = t.decl
            val known = summary(d)
            use(known.uses)
            when (d) {
                is FunDecl -> function(known.uses, d.params.indices.map { source(d, it) }, known.gives)
                is ValDecl -> known.gives.toSet().also(::use)
                else -> emptySet()
            }
        }
    }

    private fun call(e: Call, s: Scope): Set<Atom> {
        val f = e.fn
        val self = (f as? Select)?.target
        val member = (f as? Select)?.member as? FunMember
        val offset = if (member != null) 1 else 0
        val args = e.args.mapIndexed { i, a -> Triple(expr(a.value, s), (e.slots?.get(i) ?: i) + offset, a.value.pos) }
        val target = if (member != null) member.target else if (f is Name) f.target else if (self == null) (f as? Select)?.resolved else null
        if (target is OpTarget || (target as? DeclTarget)?.decl.let { it is FunDecl || it is CtorDecl })
            return known(target!!, if (member != null) listOf(Triple(expr(self!!, s), 0, self.pos)) + args else args, e, "", s)
        val fn = if (member != null) value(member.target, f.name, s) else expr(f, s)
        (f as? Name)?.takeIf { it.target == LocalTarget }?.let { s.find(it.name).resumes }?.let { op -> args.forEach { (a, _, pos) -> pass(a, source(op, RESULT), pos) } }
        val parts = listOf(fn to f.pos) + (if (member != null) listOf(expr(self!!, s) to self.pos) else emptyList()) + args.map { it.first to it.third }
        meet(parts)
        return result(parts, e)
    }

    /** A call of something declared. [args] are what each holds, which parameter it is for and where it is. */
    private fun known(t: Target, args: List<Triple<Set<Atom>, Int, Pos>>, e: Expr, name: String, s: Scope): Set<Atom> {
        val parts = args.map { it.first to it.third }
        if (t is OpTarget) {
            args.forEach { (a, i, pos) -> pass(a, source(t.op, i), pos) }
            meet(parts)
            return result(parts, e, setOf(From(source(t.op, RESULT))))
        }
        val d = (t as? DeclTarget)?.decl
        if (d !is FunDecl) {
            if (d is CtorDecl) return parts.flatMapTo(HashSet()) { it.first }
            val all = listOf(value(t, name, s) to e.pos) + parts
            meet(all)
            return result(all, e)
        }
        val known = summary(d)
        use(known.uses)
        args.forEach { (a, i, pos) -> pass(a, source(d, i), pos) }
        // What its code uses counts for clauses too.
        meet(if (known.uses.isEmpty()) parts else parts + (known.uses.toSet() to e.pos))
        return result(parts, e, known.gives)
    }

    private fun block(b: Block, s: Scope): Set<Atom> {
        var last: Set<Atom> = emptySet()
        for (st in b.stmts) {
            last = emptySet()
            when (st) {
                is ExprStmt -> last = expr(st.expr, s)
                is Let -> pattern(st.pattern, expr(st.value, s), s, st.mutable)
                is Assign -> s.find(st.name).let { l ->
                    l.holds.grow(expr(st.value, s))
                    use(l)
                }
            }
        }
        return last
    }

    private fun pattern(p: Pattern, v: Set<Atom>, s: Scope, mutable: Boolean) {
        when (p) {
            is WildPat, is LitPat -> Unit
            is VarPat -> bind(p, p.name, s, if (canHold(p.ty)) v else emptySet(), mutable)
            is TuplePat -> p.items.forEach { pattern(it, v, s, mutable) }
            is CtorPat -> p.args.forEach { pattern(it, v, s, mutable) }
        }
    }

    private fun handle(e: Handle, s: Scope): Set<Atom> {
        val inBody = Frame()
        frames += inBody
        val body = expr(e.body, s)
        frames.removeLast()
        // Whoever has `resume` can run the rest of the body.
        val resumes = if (e.resumeEscapes) body + inBody.uses else body
        val out = HashSet<Atom>()
        for (c in e.clauses) {
            val op = e.decl.op(c.op)!!
            val f = Frame(e)
            frames += f
            val inner = Scope(s)
            c.params.forEachIndexed { i, p -> bind(c to i, p, inner, setOf(From(source(op, i)))) }
            bind(c to RESULT, "resume", inner, resumes, resumes = op)
            out += expr(c.body, inner)
            frames.removeLast()
        }
        val ret = e.returnClause ?: return out + body
        val inner = Scope(s)
        bind(ret, ret.params[0], inner, body)
        return out + expr(ret.body, inner)
    }

    private companion object {
        /** In place of the number of a parameter: what an operation gives back. */
        const val RESULT = -1

        /** Their parameters are types of messages, which cannot hold functions. */
        val NO_FUNCTIONS = setOf("Ref", "ActorName", "ChildKey", "ReplySlot")
    }
}

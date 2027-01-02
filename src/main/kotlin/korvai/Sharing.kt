package korvai

/**
 * Makes sure that no two fibers can use the same `var`, which nothing else would order, and finds the handlers whose
 * clauses must not overlap. Runs on a whole program, once its types are known.
 *
 * Only functions can carry a `var` elsewhere, so this follows where functions go. Of every value it knows the [Atom]s:
 * what a function in it may do. Parameters stand for whatever they are given, as a [Source]. What a call gives depends
 * on what that call is given, see [given]. Otherwise it does not tell apart the calls of a function or the parts of a
 * value, so it can reject a program that is fine, but not the other way round.
 *
 * All that it learns only ever grows, so it goes over the program until there is nothing new.
 *
 * For handlers that change the same `var`, it is not exact where a function reaches a clause by way of a lambda's parameter.
 */
internal class Sharing(private val modules: List<Module>, private val fields: (CtorDecl) -> List<Ty>) {
    private sealed interface Atom

    /** Uses a `var` that is outside of the function. */
    private data class Touches(val v: Local) : Atom

    /** Gives a function that uses a `var` that each call of this one makes. */
    private data class Makes(val v: Local) : Atom

    /** Whatever [s] is given. */
    private data class From(val s: Source) : Atom

    /** Passes what it is given as [s] on to another fiber. */
    private data class Shares(val s: Source) : Atom

    /** Gives functions that use [v] to what it is given as [s]. */
    private data class Gives(val v: Local, val s: Source) : Atom

    /** A variable. [level] is how many functions it is in. */
    private class Local(val name: String, val pos: Pos?, val level: Int, val mutable: Boolean, val resumes: OpDecl? = null, val id: String = "") {
        val holds = HashSet<Atom>()

        /** Where each function first uses it that is further in than it is. */
        val usedAt = LinkedHashMap<Lambda, Pos>()

        /** If it is a `val` for just that. */
        var lambda: Lambda? = null
    }

    /**
     * One step on the way of a function to another fiber, for [why]: code in [owner] passes it at [pos]. [passed] is the
     * parameter that has it there, or null if it is still the function itself, and [to] the one that gets it.
     */
    private class Step(val owner: String, val pos: Pos, val passed: Source?, val to: Source?)

    /** Parameter number [index] of [of], or what an operation gives back. */
    private class Source(val of: Any, val index: Int, val ofLambda: Boolean) {
        /** Reaches another fiber. */
        var shared = false

        /** How, unless it is at once. The [Step.to] of this was shared before this was, so it always ends. */
        var sharedBy: Step? = null

        /** Something that uses this `var` is passed here. */
        var touches: Local? = null

        /** All of those. */
        val allTouched = HashSet<Local>()

        /** If it is a function, it is called with one that uses this `var`. */
        var given: Local? = null

        /** Where that happens, if [Step.to] is null, or else what it is passed to as a function that does it. */
        var givenBy: Step? = null

        /** A clause keeps it in a variable outside of itself, where later operations find it. */
        var stored = false
    }

    /** What is known of a top-level function or val: [uses] is what its code touches, and [gives] what its result holds. */
    private class Summary {
        val uses = HashSet<Atom>()
        val gives = HashSet<Atom>()

        /** Which of its parameters its result can hold, or what these give when it calls them. */
        val back = HashSet<Int>()
    }

    /**
     * A function or clause that is being looked at, and what it uses from outside itself. If it is only here because
     * something [handles] effects, what performs these inside is of no interest outside.
     */
    private class Frame(val clauseOf: Handle? = null, val lambda: Lambda? = null, val handles: Set<EffectDecl> = emptySet()) {
        val uses = HashSet<Atom>()
    }

    private val sources = HashMap<Pair<Any, Int>, Source>()
    private val locals = HashMap<Any, Local>()
    private val summaries = HashMap<Decl, Summary>()

    /** What the result of each lambda holds. */
    private val results = HashMap<Lambda, Set<Atom>>()
    private val holders = HashMap<TypeDecl, Boolean>()
    private val frames = ArrayList<Frame>()
    private val errors = LinkedHashMap<Pair<Pos, String>, KorvaiError>()
    private val fail = modules.first().effects.getValue("Fail")
    private var changed = false

    /** What the clauses of each handler change, and whether the same `handle` could be around itself with the same `var`. */
    private val changes = LinkedHashMap<Handle, HashMap<Local, Boolean>>()

    /** What is passed to parameter number [index] at [pos], and the lambda that it is, if that is known. */
    private class Arg(val holds: Set<Atom>, val index: Int, val pos: Pos, val lambda: Lambda?)

    private fun lambda(e: Expr, s: Scope): Lambda? = e as? Lambda ?: (e as? Name)?.takeIf { it.target == LocalTarget }?.let { s.find(it.name).lambda }

    /** The declaration that is being looked at. */
    private var owner = ""
    private var current: Decl? = null
    private var module = ""

    /** The ways to other fibers that were found, of each `var`. */
    private val ways = LinkedHashMap<Local, LinkedHashMap<Pos, List<String>>>()

    fun check(): List<KorvaiError> {
        val prelude = modules.first()
        fun op(effect: String, name: String) = prelude.effects.getValue(effect).op(name)!!
        source(op("Fiber", "fork"), 0).shared = true
        source(op("Actors", "spawn"), 1).shared = true
        for (f in listOf("entry", "boot", "race", "timeLimit")) source(prelude.values.getValue(f), 0).shared = true
        do {
            changed = false
            modules.forEach { m -> module = m.name; m.decls.forEach(::decl) }
            crossHandlers()
        } while (changed)
        val handlers = changes.values.flatMap { it.keys }.groupingBy { it }.eachCount()
        for ((h, vars) in changes) h.changes = vars.filter { (v, again) -> again || handlers.getValue(v) > 1 }.map { it.key.id }.sorted()
        return errors.values.sortedWith(compareBy({ it.pos.file }, { it.pos.line }, { it.pos.col }))
    }

    private fun source(of: Any, i: Int, ofLambda: Boolean = false) = sources.getOrPut(of to i) { Source(of, i, ofLambda) }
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
        is TCon -> !isAddress(p.decl) && p.args.any(::canHold) || hasFunction(p.decl)
        else -> false
    }

    private fun isAddress(d: TypeDecl) = d.name in NO_FUNCTIONS && d.pos.file == Natives.PRELUDE

    /** Whether values of [d] hold functions whatever its parameters are. */
    private fun hasFunction(d: TypeDecl): Boolean = holders[d] ?: run {
        holders[d] = false // for types that contain themselves
        fun inside(t: Ty): Boolean = when (val p = prune(t)) {
            is TFun -> true
            is TTuple -> p.items.any(::inside)
            is TCon -> !isAddress(p.decl) && p.args.any(::inside) || hasFunction(p.decl)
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
        current = d
        owner = when (d) {
            is TestDecl -> "test \"${d.name}\""
            is FunDecl -> "'${d.fullName}'"
            else -> "'${d.name}'"
        }
        val result = body()
        frames.removeLast()
        summary(d).uses.grow(f.uses)
        summary(d).gives.grow(result.filter { it !is From || isGlobal(it) })
        if (d is FunDecl) {
            val from = result.filterIsInstance<From>()
            summary(d).back.grow(if (from.any { it.s.of !== d }) d.params.indices.toList() else from.map { it.s.index })
        }
    }

    private fun params(of: Any, ps: List<Param>, types: List<Ty>?): Scope {
        val s = Scope(null)
        ps.forEachIndexed { i, p ->
            p.default?.let { expr(it, s) }
            bind(p, p.name, s, if (canHold(types?.get(i))) setOf(From(source(of, i))) else emptySet())
        }
        return s
    }

    private fun bind(key: Any, name: String, s: Scope, holds: Set<Atom>, mutable: Boolean = false, resumes: OpDecl? = null, pos: Pos? = null) {
        val l = locals.getOrPut(key) { Local(name, pos, frames.size, mutable, resumes, if (pos == null) "" else "$module:${pos.line}:${pos.col}") }
        l.holds.grow(holds)
        s.names[name] = l
    }

    // ---- Where functions go ----

    /** All the functions around this place that are further in than [level] use [atoms]. */
    private fun use(atoms: Collection<Atom>, level: Int = 0) {
        val (performs, others) = atoms.partition { it is From && it.s.index == PERFORMED }
        for (i in level until frames.size) frames[i].uses += others
        for (a in performs) for (i in frames.indices.reversed()) {
            if (i < level || ((a as From).s.of as OpDecl).effect in frames[i].handles) break
            frames[i].uses += a
        }
    }

    /**
     * An operation carries functions between the fiber that performs it and the handler. So if code that performs it gets
     * to another fiber, then so does what the operation gives back, and what it is given if a clause keeps that.
     */
    private fun crossHandlers() {
        for (p in sources.values.toList()) if (p.index == PERFORMED && p.shared) {
            val op = p.of as OpDecl
            for (s in listOf(source(op, RESULT)) + op.params.indices.map { source(op, it) }.filter { it.stored }) if (!s.shared) {
                s.shared = true
                s.sharedBy = p.sharedBy
                changed = true
            }
        }
    }

    private fun store(atoms: Set<Atom>) {
        for (a in atoms) if (a is From && !a.s.stored) {
            a.s.stored = true
            changed = true
        }
    }

    private fun use(l: Local, pos: Pos): Set<Atom> {
        use(l.holds, l.level)
        if (l.mutable) {
            use(listOf(Touches(l)), l.level)
            frames.drop(l.level).lastOrNull { it.lambda != null }?.let { f -> l.usedAt.merge(f.lambda!!, pos) { a, b -> minOf(a, b, compareBy({ it.line }, { it.col })) } }
        }
        return l.holds.toSet()
    }

    private fun cannotShare(v: Local, pos: Pos, way: () -> List<String>) {
        val msg = "var '${v.name}' cannot be shared with another fiber or actor"
        errors.putIfAbsent(pos to msg, KorvaiError(pos, "$msg, and a function that uses it gets there from here", "copy it to a val first, or keep it in an actor or a handler"))
        ways.getOrPut(v) { LinkedHashMap() }.getOrPut(pos, way)
    }

    /** A value goes to another fiber, as what [to] is given. */
    private fun cross(atoms: Set<Atom>, pos: Pos, to: Source) {
        for (a in atoms) when (a) {
            is Touches -> cannotShare(a.v, pos) { onwards(Step(owner, pos, null, to)) }
            is From -> if (!a.s.shared) {
                a.s.shared = true
                a.s.sharedBy = Step(owner, pos, a.s, to)
                changed = true
            }
            else -> Unit
        }
    }

    private fun touched(atoms: Set<Atom>): Local? = atoms.firstNotNullOfOrNull { (it as? Touches)?.v ?: (it as? From)?.s?.touches }

    /** A function in [to] may be called with one that uses [v]: right here, or by [by], which it is passed to. */
    private fun give(v: Local, to: Set<Atom>, pos: Pos, by: Source?) {
        for (a in to) when (a) {
            is Shares -> cannotShare(v, pos) { met(Step(owner, pos, null, by), a.s) }
            is From -> if (a.s.given == null) {
                a.s.given = v
                a.s.givenBy = Step(owner, pos, a.s, by)
                changed = true
            }
            else -> Unit
        }
    }

    /** A value is passed to [s]. */
    private fun pass(atoms: Set<Atom>, s: Source, pos: Pos) {
        if (s.shared) cross(atoms, pos, s)
        if (s.stored) store(atoms)
        s.given?.let { give(it, atoms, pos, s) }
        touchedBy(atoms, s)
        if (s.touches == null) touched(atoms)?.let {
            s.touches = it
            changed = true
        }
    }

    private fun touchedBy(atoms: Set<Atom>, s: Source) {
        for (a in atoms) if (a is Touches) s.allTouched.grow(setOf(a.v)) else if (a is From && a.s !== s) s.allTouched.grow(a.s.allTouched)
    }

    /** A clause of [h], the function at [level], may change [v]. */
    private fun changes(h: Handle, v: Local, level: Int, again: Boolean) {
        // The body of one for `Fail` is over when its clause runs.
        if (h.decl === fail) return
        val known = changes.getOrPut(h) { HashMap() }
        if (known[v] == null || again && known[v] == false) {
            known[v] = again || level > v.level
            changed = true
        }
    }

    /** A function's parts, itself included if it is a value, meet in a call: each may be given any of the others. */
    private fun meet(parts: List<Pair<Set<Atom>, Pos>>) {
        parts.forEachIndexed { i, (a, pos) ->
            val shares = a.firstNotNullOfOrNull { (it as? Shares)?.s }
            val gives = a.firstNotNullOfOrNull { it as? Gives }
            val touches = a.firstNotNullOfOrNull { (it as? Touches)?.v }
            if (shares == null && gives == null && touches == null) return@forEachIndexed
            parts.forEachIndexed { j, (b, other) ->
                if (i != j) {
                    if (shares != null) cross(b, other, shares)
                    (gives?.v ?: touches)?.let { give(it, b, pos, gives?.s) }
                }
            }
        }
        // Clauses that run at the same time could both use what a function in them does.
        frames.forEachIndexed { level, f ->
            if (f.clauseOf != null && f.clauseOf.decl !== fail && !f.clauseOf.serial && parts.any { (a, _) -> a.any { isFromOutside(it, level) } }) {
                f.clauseOf.serial = true
                changed = true
            }
            if (f.clauseOf != null) for ((atoms, _) in parts) for (a in atoms) when (a) {
                is Touches -> if (a.v.level <= level) changes(f.clauseOf, a.v, level, again = false)
                // What a function does with its own parameters says nothing about this call of it: that has what it is given here.
                is From -> if (a.s.of === current || isGlobal(a) || a.s.ofLambda) a.s.allTouched.toList().forEach { changes(f.clauseOf, it, level, again = true) }
                else -> Unit
            }
        }
    }

    private fun isFromOutside(a: Atom, level: Int) = when (a) {
        is Touches -> a.v.level <= level
        is From -> a.s.ofLambda || a.s.touches != null
        else -> false
    }

    // ---- For `korvai why` ----

    /**
     * How functions that use a `var` called [name] get to another fiber, or null if no module of the program has one of
     * that name. Call [check] first.
     */
    fun why(name: String): List<String>? {
        val vars = locals.values.filter { it.mutable && it.name == name && it.pos!!.file != Natives.PRELUDE }.sortedWith(compareBy({ it.pos!!.file }, { it.pos!!.line }, { it.pos!!.col }))
        if (vars.isEmpty()) return null
        return vars.flatMap { v ->
            val found = ways[v]?.values ?: return@flatMap listOf(
                "var '$name' at ${v.pos} does not reach another fiber or actor" + if (errors.isEmpty()) "" else ", as far as can be seen before the other errors are gone",
            )
            found.map { way ->
                (listOf("var '$name' at ${v.pos} reaches another fiber or actor:") + v.usedAt.values.map { "$it: a function uses '$name'" } + way).joinToString("\n  ")
            }
        }
    }

    private fun describe(s: Source): String = when (val of = s.of) {
        is OpDecl -> "${of.effect.name}.${of.name}"
        is FunDecl -> "'${of.fullName}'"
        else -> "a function"
    } + if (s.index == PERFORMED) " in a function" else if (s.index == RESULT) ", which gives it to whoever performs that" else ""

    private fun name(s: Source) = when (val of = s.of) {
        is FunDecl -> "'${of.params[s.index].name}'"
        is Lambda -> "'${of.params[s.index].name}'"
        is OpDecl -> if (s.index == PERFORMED) "a function that performs ${of.effect.name}.${of.name}" else if (s.index == RESULT) "what ${of.effect.name}.${of.name} gives" else "'${of.params[s.index].name}'"
        else -> "it"
    }

    private fun line(at: Step) = "${at.pos}: ${at.owner} passes ${at.passed?.let(::name) ?: "it"} to ${describe(at.to!!)}"

    /** From [first] to the other fiber. What the prelude does inside is of no interest. */
    private fun onwards(first: Step): List<String> {
        val way = generateSequence(first) { it.to?.sharedBy }.takeWhile { it.pos.file != Natives.PRELUDE }.toList()
        return way.dropLast(1).map(::line) + (line(way.last()) + ", which hands it to another fiber or actor")
    }

    /** A function that shares its parameter [shares] gets to where it is given one that uses the `var`: [last] is its way there. */
    private fun met(last: Step, shares: Source): List<String> {
        val calls = generateSequence(last) { it.to?.givenBy }.toList().reversed().map { at ->
            if (at.to == null) "${at.pos}: ${at.owner} gives it to ${at.passed?.let(::name) ?: "a function"}"
            else "${at.pos}: ${at.owner} passes ${at.passed?.let(::name) ?: describe(shares)} to ${describe(at.to)}, as the one that gets it"
        }
        return calls + (shares.sharedBy?.takeIf { it.pos.file != Natives.PRELUDE }?.let(::onwards) ?: listOf("${last.pos}: that is ${describe(shares)}, which hands it to another fiber or actor"))
    }

    /** What the result of a call can hold: anything that it was given or that it makes. */
    private fun result(parts: List<Pair<Set<Atom>, Pos>>, of: Expr, more: Set<Atom> = emptySet()): Set<Atom> {
        if (!canHold(of.ty)) return emptySet()
        val all = parts.flatMapTo(HashSet(more)) { it.first }
        return all + all.mapNotNull { a -> (a as? Makes)?.let { Touches(it.v) } }
    }

    /** What an operation gives or is given is known everywhere, and not only in one function. */
    private fun isGlobal(a: From) = a.s.of is OpDecl

    /** Whether this is a parameter of a lambda that this place is not in. Only a call of that lambda says what it stands for. */
    private fun isInner(a: Atom) = a is From && a.s.ofLambda && frames.none { it.lambda === a.s.of }

    /** Whether a function can be found in a value of type [t] just by what that is declared as. */
    private fun mentionsFunction(t: Ty): Boolean = when (val p = prune(t)) {
        is TFun -> true
        is TTuple -> p.items.any(::mentionsFunction)
        is TCon -> p.args.any(::mentionsFunction) || hasFunction(p.decl)
        else -> false
    }

    /** The type parameters in [t], those in rows included. */
    private fun rigids(t: Ty): Set<Rigid> = when (val p = prune(t)) {
        is Rigid -> setOf(p)
        is TTuple -> p.items.flatMapTo(HashSet(), ::rigids)
        is TCon -> p.args.flatMapTo(HashSet(), ::rigids)
        is TFun -> (p.params + p.result + p.row).flatMapTo(HashSet(), ::rigids)
        is RExt -> (p.args + p.tail).flatMapTo(HashSet(), ::rigids) + setOfNotNull(p.key as? Rigid)
        else -> emptySet()
    }

    /**
     * What the result of a call of [d] can hold of its [args]. A value of a type parameter cannot be made up: it comes from
     * an argument that has one, or from what a function that is passed gives. So what such a function only does is not
     * part of the result. Without a type parameter only [Summary.back] helps.
     */
    private fun given(d: FunDecl, args: List<Arg>): Set<Atom> {
        val type = d.signature
        val everything = args.flatMapTo(HashSet()) { it.holds }
        val back = if (d.body == null) args else summary(d).back.let { b -> args.filter { it.index in b } }
        if (mentionsFunction(type.result)) return back.flatMapTo(HashSet()) { it.holds }
        val wanted = HashSet(rigids(type.result))
        val out = HashSet<Atom>()
        do {
            val before = wanted.size
            for (a in args) {
                val p = prune(type.params[a.index])
                val from: Set<Atom>
                if (p !is TFun) from = if (rigids(p).any { it in wanted }) a.holds else emptySet()
                else {
                    val passed = p.params.flatMapTo(HashSet(), ::rigids)
                    val takesFunctions = p.params.any(::mentionsFunction)
                    if (rigids(p.row).any { it in wanted } || takesFunctions && passed.any { it in wanted }) from = a.holds
                    else if (rigids(p.result).none { it in wanted }) from = emptySet()
                    else {
                        val gives = a.lambda?.let { results[it] }
                        val inside = gives.orEmpty().filter(::isInner)
                        // It can give what it is given.
                        if (gives == null || inside.isNotEmpty()) {
                            if (takesFunctions || inside.any { (it as From).s.of !== a.lambda }) return everything
                            wanted += passed
                        }
                        from = gives?.minus(inside.toSet()) ?: a.holds
                    }
                }
                if (a in back) out += from
            }
        } while (wanted.size > before)
        return out
    }

    /** What a function is, given what its code uses, its parameters and what its result holds. */
    private fun function(uses: Set<Atom>, params: List<Source>, result: Set<Atom>): Set<Atom> {
        val out = HashSet(uses)
        params.forEach { p ->
            if (p.shared) out += Shares(p)
            p.given?.let { out += Gives(it, p) }
        }
        for (a in result) when (a) {
            is Touches -> if (a !in uses) out += Makes(a.v)
            is From -> if (isGlobal(a)) out += a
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
        is Itself -> error("only made after this")
        is Lit -> emptySet()
        is Name -> value(e.target!!, e.name, s, e.pos)
        is Call -> call(e, s)
        is Select -> {
            val self = e.target
            val m = e.member
            if (self == null) value(e.resolved!!, e.name, s, e.pos)
            else if (m is FunMember) known(m.target, listOf(Arg(expr(self, s), 0, self.pos, lambda(self, s))), e, e.name, s)
            else expr(self, s)
        }
        is Lambda -> {
            val f = Frame(lambda = e)
            frames += f
            val inner = Scope(s)
            val ps = e.params.mapIndexed { i, p ->
                source(e, i, ofLambda = true).also { bind(p, p.name, inner, if (canHold(p.ty)) setOf(From(it)) else emptySet()) }
            }
            val result = expr(e.body, inner)
            frames.removeLast()
            results[e] = result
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

    private fun value(t: Target, name: String, s: Scope, pos: Pos): Set<Atom> = when (t) {
        LocalTarget -> use(s.find(name), pos)
        is OpTarget -> function(setOf(From(source(t.op, RESULT)), From(source(t.op, PERFORMED))), t.op.params.indices.map { source(t.op, it) }, emptySet())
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
        if (f is Select && f.member is CopyMember) return all(listOf(f.target!!) + e.args.map { it.value }, s)
        val self = (f as? Select)?.target
        val member = (f as? Select)?.member as? FunMember
        val offset = if (member != null) 1 else 0
        val target = if (member != null) member.target else if (f is Name) f.target else if (self == null) (f as? Select)?.resolved else null
        val args = e.args.mapIndexed { i, a ->
            val at = (e.slots?.get(i) ?: i) + offset
            Arg(handledBy(target, at) { expr(a.value, s) }, at, a.value.pos, lambda(a.value, s))
        }
        if (target is OpTarget || (target as? DeclTarget)?.decl.let { it is FunDecl || it is CtorDecl })
            return known(target!!, if (member != null) listOf(Arg(expr(self!!, s), 0, self.pos, lambda(self, s))) + args else args, e, "", s)
        val fn = if (member != null) value(member.target, f.name, s, f.pos) else expr(f, s)
        (f as? Name)?.takeIf { it.target == LocalTarget }?.let { s.find(it.name).resumes }?.let { op -> args.forEach { pass(it.holds, source(op, RESULT), it.pos) } }
        val parts = listOf(fn to f.pos) + (if (member != null) listOf(expr(self!!, s) to self.pos) else emptyList()) + args.map { it.holds to it.pos }
        meet(parts)
        val called = if (member == null) lambda(f, s) else null
        called?.let { l -> args.forEach { touchedBy(it.holds, source(l, it.index, ofLambda = true)) } }
        val gives = called?.let { results[it] }
        if (gives != null && gives.none(::isInner)) return result(listOf(gives to e.pos), e)
        return result(parts, e)
    }

    /** Looks at what is passed to [t] as its parameter number [i], for which it may handle effects. */
    private fun handledBy(t: Target?, i: Int, look: () -> Set<Atom>): Set<Atom> {
        val type = ((t as? DeclTarget)?.decl as? FunDecl)?.signature
        val inside = (type?.params?.getOrNull(i)?.let(::prune) as? TFun)?.row?.let { labels(it).first }.orEmpty()
        val outside = labels(type?.row ?: REmpty).first
        val f = Frame(handles = inside.mapNotNullTo(HashSet()) { l -> (l.key as? EffectDecl)?.takeIf { d -> outside.none { it.key === d } } })
        frames += f
        return look().also { frames.removeLast() }
    }

    /** A call of something declared. [args] are what each holds, which parameter it is for and where it is. */
    private fun known(t: Target, args: List<Arg>, e: Expr, name: String, s: Scope): Set<Atom> {
        val parts = args.map { it.holds to it.pos }
        if (t is OpTarget) {
            args.forEach { pass(it.holds, source(t.op, it.index), it.pos) }
            meet(parts)
            if (canHold(e.ty) || args.any { it.holds.isNotEmpty() }) use(setOf(From(source(t.op, PERFORMED))))
            return result(parts, e, setOf(From(source(t.op, RESULT))))
        }
        val d = (t as? DeclTarget)?.decl
        if (d !is FunDecl) {
            if (d is CtorDecl) return parts.flatMapTo(HashSet()) { it.first }
            val all = listOf(value(t, name, s, e.pos) to e.pos) + parts
            meet(all)
            return result(all, e)
        }
        val known = summary(d)
        use(known.uses)
        args.forEach { pass(it.holds, source(d, it.index), it.pos) }
        // What its code uses counts for clauses too.
        meet(if (known.uses.isEmpty()) parts else parts + (known.uses.toSet() to e.pos))
        return result(listOf(given(d, args) to e.pos), e, known.gives)
    }

    private fun block(b: Block, s: Scope): Set<Atom> {
        var last: Set<Atom> = emptySet()
        for (st in b.stmts) {
            last = emptySet()
            when (st) {
                is ExprStmt -> last = expr(st.expr, s)
                is Let -> {
                    pattern(st.pattern, expr(st.value, s), s, st.mutable)
                    val name = st.pattern as? VarPat
                    if (name != null && !st.mutable) s.find(name.name).lambda = st.value as? Lambda
                }
                is Assign -> s.find(st.name).let { l ->
                    val v = expr(st.value, s)
                    l.holds.grow(v)
                    if (frames.withIndex().any { (i, f) -> f.clauseOf != null && l.level <= i }) store(v)
                    frames.forEachIndexed { i, f -> if (f.clauseOf != null && l.level <= i) changes(f.clauseOf, l, i, again = false) }
                    use(l, st.pos)
                }
            }
        }
        return last
    }

    private fun pattern(p: Pattern, v: Set<Atom>, s: Scope, mutable: Boolean) {
        when (p) {
            is WildPat, is LitPat -> Unit
            is VarPat -> bind(p, p.name, s, if (canHold(p.ty)) v else emptySet(), mutable, pos = p.pos)
            is TypePat -> pattern(p.inner, v, s, mutable)
            is TuplePat -> p.items.forEach { pattern(it, v, s, mutable) }
            is ListPat -> (p.items + listOfNotNull(p.rest)).forEach { pattern(it, v, s, mutable) }
            is CtorPat -> p.args.forEach { pattern(it, v, s, mutable) }
        }
    }

    private fun handle(e: Handle, s: Scope): Set<Atom> {
        val inBody = Frame(handles = setOf(e.decl))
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
            // It can be called by another name.
            val given = source(op, RESULT)
            bind(c to RESULT, "resume", inner, if (given.shared) resumes + Shares(given) else resumes, resumes = op)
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

        /** The same for an operation as such: whatever holds this performs it. */
        const val PERFORMED = -2

        /** Their parameters are types of messages, which cannot hold functions. */
        val NO_FUNCTIONS = setOf("Ref", "ActorName", "ChildKey")
    }
}

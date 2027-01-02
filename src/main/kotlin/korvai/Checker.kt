package korvai

/**
 * Infers types and effect rows, and records in the syntax tree what each `value.name` means.
 *
 * Types are inferred by unification. Effects are inferred by inclusion: every expression is checked against the
 * row that is allowed where it stands (its [Allowed]), and performing an effect either finds it there, adds it to a
 * row still being inferred, or is an error at that very place.
 *
 * A row a program writes has one instance of each effect. Internally the body of a handler for `Fail[E]` is allowed
 * `Fail[E]` followed by everything allowed outside, which may hold another `Fail`; looking up an effect takes the
 * first one, which is the innermost handler, as at run time.
 *
 * It is for the modules of one program, and keeps the types of all their declarations. It starts with what [base] knows, the one that has
 * checked the prelude, and never changes that, so nothing of a program outlives its own checker.
 */
class Checker(base: Checker? = null, val trace: Trace? = null) {
    private class Scheme(val vars: List<Rigid>, val type: TFun, val params: List<Param>?)
    private class OpSig(val effectVars: List<Rigid>, val vars: List<Rigid>, val type: TFun)

    private val funs: HashMap<Decl, Scheme> = HashMap(base?.funs.orEmpty())
    private val vals: HashMap<Decl, Ty> = HashMap(base?.vals.orEmpty())
    private val ctors: HashMap<CtorDecl, Scheme> = HashMap(base?.ctors.orEmpty())
    private val ops: HashMap<OpDecl, OpSig> = HashMap(base?.ops.orEmpty())
    private val errors = ArrayList<KorvaiError>()
    private lateinit var module: Module
    private lateinit var prelude: Module

    /** Notes in [trace] what each piece of code performs, for `korvai why`. */
    private fun place(d: Decl, name: String) = trace?.let { t -> Trace.Place(name).also { t.places[d] = it } }

    /** The effects that the program must not have. */
    private var denied = emptySet<EffectDecl>()

    /** Where errors say that a denied effect is performed: the owner of the row, and the effect. */
    private val performed = HashSet<Pair<String, EffectDecl>>()

    /** The row of the body of the entry that is being checked, which runs on some node without being in anybody's row. */
    private var entryRow: Ty? = null

    /** Those of the [denied] effects that nobody else handles for the function with that row. */
    private var entryDenied = emptySet<EffectDecl>()

    /** `Runtime.live.run`, which gives its body the real effects without having them in its row. */
    private val liveRun get() = prelude.methods["RuntimeStack.run"]

    /**
     * Checks [m], whose imports are checked already. An effect with a name in [deny] is an error where nothing in the
     * program handles it: in `main`, in the tests of the file being checked and in entries. A file without `main` is there
     * for others to call, so it is an error in all of its functions.
     */
    fun check(m: Module, deny: Set<String> = emptySet()): List<KorvaiError> {
        module = m
        prelude = m.parent ?: m
        errors.clear()
        performed.clear()
        denied = if (deny.isEmpty()) emptySet() else inOrder(m, prelude).flatMap { it.effects.values }.filter { it.name in deny }.toSet()
        for (d in m.decls) if (d is TypeDecl) d.id = if (m.name.isEmpty()) d.name else m.name + "." + d.name
        for (d in m.decls) if (d is TypeDecl && d.java != null) java(d.java.pos) { it.classOf(d.java.name) }
        knowsClasses = errors.isEmpty()
        for (d in m.decls) when (d) {
            is TypeDecl -> d.ctors.forEach { declareCtor(it, d) }
            is EffectDecl -> d.ops.forEach { declareOp(it, d) }
            else -> Unit
        }
        val (known, inferred) = m.decls.filter { it is FunDecl || it is ValDecl }.partition(::declareSignature)
        for (group in components(inferred, module.uses)) inferGroup(group)
        for (d in known) checkKnown(d)
        for (d in m.decls) {
            current = d
            if (d is TypeDecl) checkDefaults(d) else if (d is EffectDecl) checkDefaults(d)
        }
        for (t in m.tests) {
            current = t
            val not = if (m.name.isEmpty()) denied else emptySet()
            infer(t.body, Env(null), Allowed(without(not, defaults()), "a test", not, place(t, "the test")))
            finish()
        }
        m.values["main"]?.let(::checkMain)
        for (d in m.decls) if (d is FunDecl) checkDenied(d)
        checkLimits()
        for (d in m.decls) if (d is TypeDecl) d.shape = structure(TCon(d, emptyList())).first
        if (errors.isEmpty()) {
            lastly.forEach { it() }
            pasts.forEach { it() }
            checkBarriers()
        }
        lastly.clear()
        pasts.clear()
        barriers.clear()
        handledHere.clear()
        performedHere.clear()
        reopened.clear()
        receivers.clear()
        receiving.clear()
        for (d in m.decls) if (d is FunDecl) d.signature = funs.getValue(d).type
        return errors.distinctBy { it.pos to it.msg }.sortedWith(compareBy({ it.pos.line }, { it.pos.col }))
    }

    /** The types of the fields of [c], in terms of the parameters of its type. */
    fun fields(c: CtorDecl): List<Ty> = ctors.getValue(c).type.params

    private fun error(pos: Pos, msg: String, fix: String? = null, mutation: Boolean = false) {
        errors += KorvaiError(pos, msg, fix, mutation)
    }

    // ---- Built-in types ----

    private fun con(name: String, vararg args: Ty) = TCon(prelude.types.getValue(name), args.toList())
    private fun isCon(t: Ty, name: String) = prune(t).let { it is TCon && it.decl === prelude.types[name] }
    private val int get() = con("Int")
    private val bool get() = con("Boolean")
    private val unit get() = con("Unit")

    private fun literal(v: Any): Ty = con(
        when (v) {
            is Long -> "Int"
            is Double -> "Double"
            is String -> "String"
            is Boolean -> "Boolean"
            else -> "Unit"
        },
    )

    /** The effects that tests have default handlers for. For `main` there is also Cluster, since a program can be a node, and what a test [HAS_TO_ASK] for. */
    private fun defaults(): Ty = prelude.effects.values.filter { it.isPub && it.name !in NO_DEFAULT && it.name !in HAS_TO_ASK }.fold(REmpty as Ty) { r, e -> RExt(e, e.typeParams.map { Var(isRowName(it)) }, r) }

    // ---- Types as written ----

    private fun isRowName(n: String) = n[0].isLowerCase()

    private fun convert(t: TypeExpr, vars: Map<String, Ty>, pos: Pos, holes: Boolean): Ty = when (t) {
        is TupleType -> if (t.items.isEmpty()) unit else TTuple(t.items.map { convert(it, vars, pos, holes) })
        is FunType -> TFun(t.params.map { convert(it, vars, pos, holes) }, convert(t.result, vars, pos, holes), row(t.row, vars, pos, holes))
        is RowArg -> row(t.row, vars, pos, holes)
        is NamedType -> named(t, vars, pos, holes)
        is ErrorTypes -> Var(false).also { error(pos, "only a Fail can be one of several types") }
    }

    private fun named(t: NamedType, vars: Map<String, Ty>, pos: Pos, holes: Boolean): Ty {
        if (t.name == "_") {
            if (!holes) error(pos, "'_' cannot be used in a signature; write the type")
            return Var(false)
        }
        vars[t.name]?.let { return it }
        val d = module.type(t.name)
        if (d == null) {
            error(pos, "unknown type '${t.name}'")
            return Var(false)
        }
        return TCon(d, args(d.name, d.typeParams, t.args, vars, pos, holes))
    }

    private fun args(name: String, params: List<String>, args: List<TypeExpr>, vars: Map<String, Ty>, pos: Pos, holes: Boolean): List<Ty> {
        if (args.size != params.size) {
            error(pos, "$name takes ${params.size} type argument(s) but got ${args.size}", "say of what, as in $name[Order], or $name[Any] for whatever it is".takeIf { name in setOf("Invalid", "Problem", "RuleError") })
            return params.map { Var(isRowName(it)) }
        }
        return params.zip(args) { p, a ->
            if (isRowName(p) != (a is RowArg)) {
                error(pos, if (isRowName(p)) "'$p' of $name is an effect row, so it needs a row" else "'$p' of $name is a type, not a row")
                Var(isRowName(p))
            } else convert(a, vars, pos, holes)
        }
    }

    private fun row(r: Row?, vars: Map<String, Ty>, pos: Pos, holes: Boolean): Ty {
        if (r == null) return REmpty
        if (r.tail == "_") {
            if (r.isInferred) error(pos, "only a function with a body can have / _ for its row, as there is nothing else to infer it from", "write the effects, as in / {Console}, or an effect variable")
            else error(pos, "'_' stands for a whole row", "write / _ without the braces, or all of the effects")
            return Var(true)
        }
        val fails = r.effects.filter { module.effect(it.name) === fail && it.args.size == 1 }
        if (fails.size > 1) {
            val before = errors.size
            val all = errorSet(ErrorTypes(fails.flatMap { f -> f.args[0].let { (it as? ErrorTypes)?.items ?: listOf(it) } }.distinct()), vars, pos, holes)
            if (errors.size == before) error(pos, "a row can have only one Fail", "write Fail[${TypePrinter().show(all)}]")
            return extend(listOf(RExt(fail!!, listOf(all), REmpty)), row(Row(r.effects - fails.toSet(), r.tail), vars, pos, holes))
        }
        val tail = r.tail?.let { vars[it] ?: Var(true).also { _ -> error(pos, "unknown effect variable '${r.tail}'; add it to the type parameters") } } ?: REmpty
        for ((n, es) in r.effects.groupBy { it.name }) if (es.size > 1) error(pos, "a row can have only one $n")
        return r.effects.foldRight(tail) { e, rest ->
            val d = module.effect(e.name)
            if (d == null) {
                error(pos, "unknown effect '${e.name}'")
                rest
            } else (e.args.singleOrNull() as? ErrorTypes)?.takeIf { d === fail }?.let { RExt(d, listOf(errorSet(it, vars, pos, holes)), rest) }
                ?: RExt(d, args(d.name, d.typeParams, e.args, vars, pos, holes), rest)
        }
    }

    private fun errorSet(t: ErrorTypes, vars: Map<String, Ty>, pos: Pos, holes: Boolean): Ty {
        val types = t.items.map { convert(it, vars, pos, holes) }
        types.firstOrNull { errorsIn(it) == null }?.let { error(pos, "${TypePrinter().show(it)} can only be the one type of a Fail"); return Var(false) }
        val all = types.map { it as TCon }
        all.groupBy { idOf(it) ?: it }.values.firstOrNull { it.size > 1 }?.let { error(pos, "${it[0].decl.name} is in this Fail twice"); return Var(false) }
        return errors(all, REmpty)
    }

    private fun rigids(names: List<String>) = names.map { Rigid(it, isRowName(it)) }
    private fun rigids(d: FunDecl) = d.typeParams.map { Rigid(it, isRowName(it), has = d.constraints[it].orEmpty()) }
    private fun scopeOf(rs: List<Rigid>) = rs.associate { it.name to it.asType() }

    // ---- Declarations ----

    private fun paramTypes(ps: List<Param>, vars: Map<String, Ty>) = ps.map { p ->
        p.type?.let { convert(it, vars, p.pos, false) } ?: Var(false).also { error(p.pos, "'${p.name}' needs a type") }
    }

    private fun declareCtor(c: CtorDecl, d: TypeDecl) {
        val rs = rigids(d.typeParams)
        c.paramTypes = paramTypes(c.params, scopeOf(rs))
        ctors[c] = Scheme(rs, TFun(c.paramTypes, TCon(d, rs.map { it.asType() }), REmpty), c.params)
    }

    /** The row of what fails if a rule is broken. */
    private fun invalid(of: Ty) = RExt(fail!!, listOf(con("Invalid", of)), REmpty)

    private fun declareOp(op: OpDecl, d: EffectDecl) {
        val es = rigids(d.typeParams)
        val rs = rigids(op.typeParams)
        val vars = scopeOf(es + rs)
        val row = RExt(d, es.map { it.asType() }, row(op.row, vars, op.pos, false))
        ops[op] = OpSig(es, rs, TFun(paramTypes(op.params, vars), convert(op.result, vars, op.pos, false), row))
    }

    /** Declares [d] if it writes its whole type. If not, it has to be inferred. */
    private fun declareSignature(d: Decl): Boolean {
        if (d is ValDecl) {
            if (d.type == null) {
                if (d.isPub) error(d.pos, "pub val '${d.name}' needs a type")
                return false
            }
            vals[d] = convert(d.type, emptyMap(), d.pos, false)
            return true
        }
        d as FunDecl
        d.ruled?.let { c ->
            val s = ctors.getValue(c)
            val type = if (c.check === d) TFun(s.type.params, con("List", con("RuleError", s.type.result)), REmpty)
            else TFun(s.type.params, s.type.result, invalid(s.type.result))
            funs[d] = Scheme(s.vars, type, d.params)
            return true
        }
        if (d.result == null || d.params.any { it.type == null }) {
            if (d.isPub) error(d.pos, "pub fun '${d.name}' must write its parameter types, result type and effects")
            return false
        }
        if (d.infersRow) return false
        val rs = rigids(d)
        val vars = scopeOf(rs)
        val before = errors.size
        val type = TFun(paramTypes(d.params, vars), convert(d.result, vars, d.pos, false), row(d.row, vars, d.pos, false))
        funs[d] = Scheme(rs, type, d.params)
        if (d.java != null) {
            if (errors.size == before && knowsClasses) java(d.pos) { d.java.call = it.bind(d, type) }
            // The binder says which lists stand for varargs. After an error this could be one, so calls without it are no other error.
            if (!d.java.isBound) d.params.lastOrNull()?.let { p -> if (p.default == null && isCon(type.params.last(), "List")) p.default = ListExpr(emptyList(), p.pos) }
        }
        return true
    }

    /** Whether the module's `extern` types name classes that exist. If not, that is all there is to say about its functions. */
    private var knowsClasses = true

    /** Looks something up in Java for the declaration at [pos]. */
    private fun java(pos: Pos, find: (JavaBinder) -> Unit) {
        try {
            find(JavaBinder(prelude, module.libraries.classes))
        } catch (e: JavaMismatch) {
            if (e !is NoJdk || errors.none { it.msg == e.msg }) error(pos, e.msg, e.fix)
        }
    }

    /** The declaration that is being checked. */
    private lateinit var current: Decl

    private fun checkKnown(d: Decl) {
        current = d
        if (d is ValDecl) {
            if (d.value != null) value(d)
        } else if (d is FunDecl) {
            val s = funs.getValue(d)
            checkParamDefaults(d.params, s.type.params, scopeOf(s.vars))
            if (d.body != null) body(d, d.body, s.type, scopeOf(s.vars))
            // It can send to whatever it is given, as `ask` does.
            else any(s.type) { t -> if (isCon(t, "Ref")) checkSendable((t as TCon).args[0], d.pos); false }
            d.ruled?.let { if (it.check === d) later += { errorsOf(it) } }
        }
        finish()
    }

    /** The top-level val whose value is being checked. */
    private var valBeingChecked: ValDecl? = null

    private fun value(d: ValDecl) {
        valBeingChecked = d
        check(d.value!!, vals.getValue(d), Env(null), Allowed(REmpty, "top-level val '${d.name}'", place = place(d, "'${d.name}'")))
        valBeingChecked = null
    }

    private fun body(d: FunDecl, body: Expr, type: TFun, vars: Map<String, Ty>) {
        val env = Env(null, types = vars)
        d.params.zip(type.params) { p, t -> env.bind(p.name, t, false) }
        val denied = deniedIn(d)
        check(body, type.result, env, Allowed(without(denied, type.row), d.shown, denied, place(d, d.shown)))
    }

    private fun checkDefaults(d: TypeDecl) = d.ctors.forEach { c ->
        val s = ctors.getValue(c)
        checkParamDefaults(c.params, s.type.params, scopeOf(s.vars))
        finish()
    }

    private fun checkDefaults(d: EffectDecl) = d.ops.forEach { op ->
        val s = ops.getValue(op)
        checkParamDefaults(op.params, s.type.params, scopeOf(s.effectVars + s.vars))
        finish()
    }

    private fun checkParamDefaults(ps: List<Param>, types: List<Ty>, vars: Map<String, Ty>) {
        val env = Env(null, types = vars)
        ps.zip(types) { p, t ->
            p.default?.let { check(it, t, env, Allowed(REmpty, "a default argument")) }
            env.bind(p.name, t, false)
        }
    }

    /** The parameters and results of the functions, and the vals, whose types are being inferred. */
    private var unsettled = emptyList<Ty>()

    /** Infers a set of declarations that refer to each other; each sees the others with one fixed type. */
    private fun inferGroup(group: List<Decl>) {
        val own = HashMap<Decl, List<Rigid>>()
        val scopes = HashMap<Decl, Map<String, Ty>>()
        for (d in group) if (d is FunDecl) {
            own[d] = rigids(d)
            val rs = scopeOf(own.getValue(d))
            scopes[d] = rs
            val row = if (d.infersRow) Var(true) else row(d.row, rs, d.pos, false)
            val type = TFun(d.params.map { p -> p.type?.let { convert(it, rs, p.pos, false) } ?: Var(false) }, d.result?.let { convert(it, rs, d.pos, false) } ?: Var(false), row)
            // With its types written, it can call itself with others.
            val isKnown = d.result != null && d.params.none { it.type == null }
            funs[d] = Scheme(if (isKnown) own.getValue(d) else emptyList(), type, d.params)
        } else vals[d] = Var(false)

        written = own
        unsettled = group.flatMap { d -> funs[d]?.type?.let { it.params + it.result } ?: listOf(vals.getValue(d)) }
        circle = group.filter { it is FunDecl && it.infersRow }.associateWith { funs.getValue(it).type.row }
        for (d in group) {
            current = d
            if (d is FunDecl) {
                val s = funs.getValue(d)
                checkParamDefaults(d.params, s.type.params, scopes.getValue(d))
                body(d, d.body!!, s.type, scopes.getValue(d))
            } else value(d as ValDecl)
        }
        finish(inferring = true)
        unsettled = emptyList()
        circle = emptyMap()

        for (d in group) if (d is ValDecl) {
            if (any(vals.getValue(d)) { it is Var && !it.isRow }) error(d.pos, "the type of '${d.name}' is not known; write it, as in 'val ${d.name}: Type = ...'")
            // From here on nobody checks whether these get more effects.
            any(vals.getValue(d)) { v -> if (v is Var && v.isRow && v.open) v.link = REmpty; false }
        }
        generalize(own)
        // What is left of these stands for nothing, as for the functions themselves.
        for (c in recursive) (labels(c.row).second as? Var)?.link = REmpty
        recursive.clear()
        for (d in group) if (d is FunDecl && d.isPub && d.row?.isInferred == true) error(d.pos, "pub fun '${d.name}' must write its row", writeRow(funs.getValue(d).type.row))
        written = emptyMap()
        lacking.clear()
        // What was not known of these rows is a type parameter now.
        settleShadowed()
        shadowed.clear()
    }

    /** How to write the inferred [row] instead of `/ _`. */
    private fun writeRow(row: Ty): String {
        val (ls, _) = labels(row)
        return when {
            ls.isEmpty() -> "leave out / _, as it is pure"
            ls.filter { it.key is Rigid }.distinctBy { it.key }.size > 1 -> "give the functions that it takes the same effect variable, and write that in its row"
            else -> "write / ${TypePrinter().row(row)} instead of / _"
        }
    }

    /** A use at [pos] of [callee] while its row is being inferred. [vars] is what its type parameters are there, and [row] gets what its row is with these. */
    private class Recursive(val callee: FunDecl, val vars: Map<Rigid, Ty>, val row: Ty, val pos: Pos) { val done = HashSet<Any>() }

    private val recursive = ArrayList<Recursive>()

    /** Adds to the [recursive] uses what the rows of their functions have got. Whether there was anything. */
    private fun regrow(): Boolean {
        var any = false
        for (c in recursive) {
            var failed = c.done.size > MAX_ROW
            reporting = { failed = true }
            fun add(l: RExt) {
                any = true
                include(subst(RExt(l.key, l.args, REmpty), c.vars), c.row)?.let(reporting)
            }
            for (l in labels(funs.getValue(c.callee).type.row).first) {
                if (failed) break
                // More errors can come later, and each of them once.
                val errors = if (l.key === fail) errorsIn(l.args[0])?.first else null
                if (errors == null) { if (c.done.add(if (l.key === fail) prune(l.args[0]) else l.key)) add(l) }
                else for (e in errors) if (idOf(e)?.let(c.done::add) == true) add(RExt(l.key, listOf(e), REmpty))
            }
            // It calls itself with a `List[A]`, and that with a `List[List[A]]`.
            if (failed && c.done.add(c)) error(c.pos, "the row of ${c.callee.shown} cannot be inferred, as it would be another one in this call", "write the row of ${c.callee.shown} instead of / _")
        }
        return any
    }

    /** Turns what is not known about these functions into type parameters. [own] has those that each of them writes. */
    private fun generalize(own: Map<Decl, List<Rigid>>) {
        val vars = own.values.flatten().toMutableList()
        val types = own.keys.associateWith { funs.getValue(it) }
        types.values.forEach { close(it.type, vars) }
        // One can also have a parameter of another that it calls and that calls it.
        for ((d, s) in types) funs[d] = Scheme(
            own.getValue(d) + vars.filter { v -> v !in own.getValue(d) && any(s.type) { it === v || it is RExt && it.key === v } }, s.type, s.params,
        ).also { all ->
            // It is never worked out, so that no function needs it without saying so.
            (lacking[d] ?: all.vars.firstOrNull { it !in own.getValue(d) && !it.has.isNullOrEmpty() })?.let { v ->
                val word = v.has!!.joinToString(" + ") { it.word }
                error(d.pos, "${(d as FunDecl).shown} needs $word for its ${v.name}, as it and another function call each other", "write its type parameters and types, as in fun ${d.name}[${v.name}: $word](...)")
            }
        }
    }

    private fun close(type: TFun, vars: MutableList<Rigid>) {
        fun close(t: Ty) {
            any(t) { v ->
                if (v is Var) {
                    val n = vars.count { it.isRow == v.isRow }
                    v.link = if (v.isRow && v.open) REmpty
                    else Rigid(if (v.isRow) "e${n + 1}" else ('A' + n % 26).toString(), v.isRow).also { vars += it }.asType()
                }
                false
            }
        }
        type.params.forEach(::close)
        close(type.result)
        // A tail that no parameter mentions stands for effects that nothing performs.
        labels(type.row).let { (ls, tail) ->
            if (tail is Var) tail.link = REmpty
            ls.forEach { l -> l.args.forEach(::close) }
        }
    }

    private fun checkMain(d: Decl) {
        val s = funs[d]
        if (d !is FunDecl || s == null || d.params.isNotEmpty()) return error(d.pos, "'main' must be a function with no parameters")
        if (d.constraints.isNotEmpty()) error(d.pos, "'main' cannot say what its type parameters have, as nobody calls it with a type", "leave them out")
        val (type, _) = instantiate(s.vars, s.type)
        val (ls, _) = labels(type.row)
        for (l in ls) if (prelude.effects[l.name] !== l.key || l.name == "Network" || l.name == "Gen" || l.name == "SimulatedDisk")
            error(d.pos, "'main' performs ${l.name}, which has no default handler", when (l.name) { "Gen" -> GEN_HELP; "SimulatedDisk" -> CUT_HELP; else -> "handle ${l.name} inside main" })
        // Whoever writes it wants the program to end with it.
        if (d.infersRow) ls.firstOrNull { it.key === fail }?.let { l ->
            val p = TypePrinter()
            val all = errorsIn(l.args[0])?.first
            val open = all?.filter { !isCon(it, "Exit") }
            if (open?.isEmpty() == true) return@let
            val one = open?.first()?.let(p::show) ?: p.show(l.args[0])
            val what = if (open == null) one else open.joinToString(" | ", transform = p::show)
            error(d.pos, "nothing handles $what, which 'main' can fail with", "add a case: handle { ... } with x: $one -> ..., or write fun main(): ${if (prune(type.result) is Var) "Unit" else p.show(type.result)} / ${p.show(type.row)} to end the program with it")
        }
    }

    // ---- Denied effects ----

    /** The effects that [d] must not perform. */
    private fun deniedIn(d: FunDecl) = if (module.name.isEmpty() && (d.name == "main" || module.decls.none { it is FunDecl && it.name == "main" })) denied else emptySet()

    /** Most were found where [d] performs them. What is left is in its row all the same. */
    private fun checkDenied(d: FunDecl) {
        val left = deniedIn(d)
        if (left.isEmpty()) return
        for (l in labels(funs.getValue(d).type.row).first) if (l.key in left && ("'${d.name}'" to l.key) !in performed)
            error(d.pos, "'${d.name}' has ${l.name} in its row, which is denied", "remove ${l.name} from the row, or handle it inside '${d.name}'")
    }

    private fun without(effects: Set<EffectDecl>, row: Ty): Ty =
        if (effects.isEmpty()) row else labels(row).let { (ls, tail) -> extend(ls.filter { it.key !in effects }, tail) }

    // ---- Effects behind a row variable ----

    /**
     * If the row variable has an [effect] in it, its arguments must be [args]. A function that has `Fail[Int]` and `e` in its own
     * row needs this: whoever calls it handles both as one. What it handles itself does not get there from `e`.
     *
     * With [only], the handler has cases, and it is just about the errors of these types. They have type parameters, and an error
     * does not know what those are, so the case for `Bad[Int]` would get a `Bad[String]` too.
     */
    private class Limit(val effect: EffectDecl, val args: List<Ty>, val only: Set<Any>? = null)

    /** Whether errors of the type [found] may get to a handler that is for [wanted], see [Limit.only]. */
    private fun mayGet(found: Ty, wanted: Ty, only: Set<Any>): Boolean {
        val known = errorsIn(wanted)?.first.orEmpty()
        val all = errorsIn(found)?.first.orEmpty()
        return prune(found) !is Rigid && (only.none { it is InvalidId } || all.none(::isAny)) && all.filter { idOf(it) in only }.all { x -> same(x, known)?.let { unify(x, it) } != false }
    }
    private class Use(val name: String, val vars: Map<Rigid, Ty>, val pos: Pos)

    private val limits: HashMap<Rigid, ArrayList<Limit>> = HashMap<Rigid, ArrayList<Limit>>().also { own -> base?.limits?.forEach { (v, ls) -> own[v] = ArrayList(ls) } }
    private val uses = ArrayList<Use>()

    /** [t], in which each type that nothing has settled is a new one. */
    private fun fresh(t: Ty, vars: HashMap<Var, Ty>): Ty = when (val p = prune(t)) {
        is Var -> vars.getOrPut(p) { Var(p.isRow, p.open) }
        is Rigid, REmpty -> p
        is TCon -> TCon(p.decl, p.args.map { fresh(it, vars) })
        is TTuple -> TTuple(p.items.map { fresh(it, vars) })
        is TFun -> TFun(p.params.map { fresh(it, vars) }, fresh(p.result, vars), fresh(p.row, vars))
        is RExt -> RExt(p.key, p.args.map { fresh(it, vars) }, fresh(p.tail, vars))
        is Errors -> Errors(fresh(p.first, vars) as TCon, fresh(p.rest, vars))
    }

    /** Those of all that [errors] can be, or null if that is not known. */
    private fun idsOf(errors: Ty): Set<Any>? {
        val (all, end) = errorsIn(errors) ?: return null
        val ids = all.mapNotNullTo(HashSet()) { idOf(it) }
        return ids.takeIf { end !is Var && it.size == all.size && it.none { id -> id is InvalidId && (id.isAny || !id.isKnown) } }
    }

    private fun limit(v: Rigid, l: Limit): Boolean {
        fun print(x: Limit) = x.args.map { TypePrinter().show(it) }
        val known = limits.getOrPut(v.declared ?: v) { ArrayList() }
        val limit = Limit(l.effect, l.args.map(::asDeclared), l.only)
        if (known.any { it.effect === l.effect && it.only == l.only && print(it) == print(limit) }) return false
        return known.add(limit)
    }

    /** [t] with the parameters of an operation in place of those that one clause has for them. */
    private fun asDeclared(t: Ty): Ty {
        val map = HashMap<Rigid, Ty>()
        any(t) { p -> ((p as? RExt)?.key ?: p).let { if (it is Rigid && it.declared != null) map[it] = it.declared.asType() }; false }
        return if (map.isEmpty()) t else subst(t, map)
    }

    /** Row variables that are performed in forked fibers, so that `Actor` cannot be in them. */
    private val apart: HashSet<Rigid> = HashSet(base?.apart.orEmpty())

    /** The rows of forked functions, in which those are looked for once they are known. */
    private val forked = ArrayList<Ty>()

    /** Type parameters that messages have. */
    private val sent: HashSet<Rigid> = HashSet(base?.sent.orEmpty())
    private val messages = ArrayList<Pair<Ty, Pos>>()

    /** Checks each use of a generic function against its limits, passing them on where one generic function uses another. */
    private fun checkLimits() {
        for ((t, pos) in messages) unsendable(t)?.let { error(pos, it) }
        messages.clear()
        fun keepApart(row: Ty) = labels(row).first.fold(false) { any, l -> (l.key is Rigid && apart.add(l.key.declared ?: l.key)) || any }
        forked.forEach(::keepApart)
        forked.clear()
        do {
            var changed = false
            for (u in uses) for ((v, row) in u.vars) if (v in apart) {
                changed = keepApart(row) || changed
                if (labels(row).first.any { it.key === prelude.effects["Actor"] })
                    error(u.pos, "the function passed to ${u.name} uses the actor's mailbox, but ${u.name} runs it in another fiber", "receive in the actor's own body and pass the message on")
            }
            for (u in uses) for ((v, t) in u.vars) if (v in sent) {
                val before = sent.size
                unsendable(t)?.let { error(u.pos, "${u.name} sends messages of this type, but $it") }
                changed = changed || sent.size > before
            }
            for (u in uses) for ((v, row) in u.vars) for (l in limits[v]?.toList().orEmpty()) {
                // If the handler does not care what the type is, it can be another one for each use.
                val free = HashMap<Var, Ty>()
                val wanted = l.args.map { subst(fresh(it, free), u.vars) }
                if (limits.getValue(v).size > MAX_LIMITS || wanted.sumOf(::size) > MAX_SIZE) {
                    error(u.pos, "${u.name} is used with ever larger types, so there is no telling which ${l.effect.name} the functions passed to it may perform", "call it with the same types that it was called with")
                    return uses.clear()
                }
                val found = labels(row).first
                for (f in found) {
                    if (f.key is Rigid && found.none { it.key === l.effect }) changed = limit(f.key, Limit(l.effect, wanted, l.only)) || changed
                    if (f.key === l.effect && !f.args.zip(wanted).all { (a, b) -> (l.only ?: idsOf(b).takeIf { l.effect === fail && errorsIn(a) != null })?.let { mayGet(a, b, it) } ?: unify(a, b) }) {
                        val p = TypePrinter()
                        fun show(ts: List<Ty>) = l.effect.name + ts.joinToString(", ", "[", "]") { p.show(it) }
                        error(
                            u.pos, "the function passed to ${u.name} performs ${show(f.args)}, but ${u.name} runs it where ${l.effect.name} is ${show(wanted)}",
                            "handle the error before passing the function".takeIf { l.effect.name == "Fail" },
                        )
                    }
                }
            }
        } while (changed)
        uses.clear()
    }

    // ---- Checks that wait until the types around them are known ----

    private val later = ArrayList<() -> Unit>()

    /** [inferring] says that type parameters are still to come, which [shadowed] rows may turn into. */
    private fun finish(inferring: Boolean = false) {
        settle()
        val run = later.toList()
        later.clear()
        run.forEach { it() }
        settle()
        settleErrors()
        ignored.clear()
        flows.clear()
        passing.clear()
        only.clear()
        if (!inferring) shadowed.clear()
    }

    private fun size(t: Ty): Int {
        var n = 0
        any(t) { ++n > MAX_SIZE }
        return n
    }

    private fun checkSendable(t: Ty, pos: Pos) {
        messages += t to pos
    }

    /** Why values of type [t] cannot be messages, or null if they can. Of type parameters it notes that they have to. */
    private fun unsendable(t: Ty): String? {
        val seen = HashSet<TypeDecl>()
        fun problem(t: Ty, inField: Boolean = false): String? = when (val p = prune(t)) {
            is TFun -> "a function, which could capture mutable state"
            is TTuple -> p.items.firstNotNullOfOrNull { problem(it, inField) }
            is Rigid -> null.also { if (!inField) sent += p.declared ?: p }
            is TCon -> when {
                // It takes the text of its error along, for nodes that do not know the type.
                isCon(p, "Problem") -> null
                isCon(p, "RuleError") -> "a RuleError by itself, which can only be sent in a Problem"
                isCon(p, "Task") -> "a Task, which belongs to its scope"
                else -> p.args.firstNotNullOfOrNull { problem(it, inField) } ?: if (!seen.add(p.decl)) null else p.decl.ctors.firstNotNullOfOrNull { c ->
                    ctors.getValue(c).type.params.zip(c.params).firstNotNullOfOrNull { (ft, f) -> problem(ft, true)?.let { "$it (in ${c.name}.${f.name})" } }
                }
            }
            else -> null
        }
        return problem(t)?.let { "${TypePrinter().show(t)} cannot be a message type: it contains $it" }
    }

    /**
     * Identifies a type by its structure, so that nodes running different builds can tell whether they agree on it: the
     * names of types and constructors and the names and types of fields, all the way down. Also says whether all of it
     * is known.
     */
    private fun structure(t: Ty): Pair<String, Boolean> {
        val seen = LinkedHashMap<TypeDecl, Int>()
        val out = StringBuilder()
        var known = true
        fun visit(t: Ty) {
            when (val p = prune(t)) {
                is TCon -> {
                    val first = p.decl !in seen
                    out.append(p.decl.id).append('#').append(seen.getOrPut(p.decl) { seen.size })
                    p.args.forEach { out.append('['); visit(it); out.append(']') }
                    if (first) for (c in p.decl.ctors) {
                        val s = ctors.getValue(c)
                        out.append('|').append(c.name)
                        c.rules.forEach { out.append('!').append(it) }
                        (c.errors.firstNotNullOfOrNull { it.first }?.ty?.let(::prune) as? TCon)?.let { out.append('!'); visit(it) }
                        c.params.zip(s.type.params) { f, ft -> out.append(',').append(f.name).append(':'); visit(ft) }
                    }
                }
                is TTuple -> p.items.forEach { out.append('('); visit(it); out.append(')') }
                is Rigid -> if (seen.keys.none { d -> ctors.any { (c, s) -> c.type === d && p in s.vars } }) known = false else out.append(p.name)
                else -> {
                    known = false
                    out.append('?')
                }
            }
        }
        visit(t)
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(out.toString().toByteArray())
        return hash.take(8).joinToString("") { "%02x".format(it) } to known
    }

    /** For a [call] of `entry` that gives [t], an `Entry[A, M]`. */
    private fun entry(call: Call, f: Name, t: TCon) {
        val d = valBeingChecked
        if (d?.value !== call) return error(f.pos, "an entry has to be the value of a top-level val, so that other nodes have it too", "write val name: Entry[Argument, Message] = entry(...)")
        f.entryName = if (module.name.isEmpty()) d.name else module.name + "." + d.name
        val before = errors.size
        later += {
            t.args.forEach { a -> unsendable(a)?.let { error(f.pos, it) } }
            val (_, known) = structure(TTuple(t.args))
            // If something else is wrong, that is likely to be why.
            if (!known && errors.size == before) error(f.pos, "entry needs to know the types of its argument and messages", "write val ${d.name}: Entry[Argument, Message] = entry(...)")
            lastly += { f.typeTag = structure(TTuple(t.args)).first }
        }
    }

    private fun messageStructure(t: Ty, f: Name) {
        if (!structure(t).second) error(f.pos, "actorName needs to know the message type", "write it, as in actorName[Message](...)")
        lastly += { f.typeTag = structure(t).first }
    }

    // ---- Environments ----

    /** A `var` has a [label]. While tracing, [values] is where the expressions are that it can have the value of. */
    private class Local(val type: Ty, val mutable: Boolean, val fiber: Int, val values: MutableList<Trace.Span>, val label: VarLabel?) {
        /** See [constant]. */
        var constant: Any? = null
    }

    /** [fiber] counts the `fork`s and `spawn`s between here and the top of the function. */
    private class Env(val parent: Env?, val types: Map<String, Ty> = parent?.types ?: emptyMap(), val fiber: Int = parent?.fiber ?: 0) {
        private val names = HashMap<String, Local>()

        /** Those of the `var`s in this block. */
        val labels = ArrayList<VarLabel>()
        fun bind(name: String, t: Ty, mutable: Boolean, value: Trace.Span? = null) {
            names[name] = Local(t, mutable, fiber, listOfNotNull(value).toMutableList(), if (mutable) VarLabel(name).also { labels += it } else null)
        }
        fun find(name: String): Local? = names[name] ?: parent?.find(name)
        /** The types of what stays when a block in here ends. The row of `resume` is just that of the function that it is in. */
        fun kept(): Sequence<Ty> = generateSequence(this) { it.parent }.flatMap { e -> e.names.entries.asSequence().flatMap { (n, v) -> (v.type as? TFun)?.takeIf { n == "resume" }?.let { it.params + it.result } ?: listOf(v.type) } }
        fun types(): Sequence<Ty> = generateSequence(this) { it.parent }.flatMap { e -> e.names.values.asSequence().map { it.type } }
    }

    /**
     * The row allowed at some place, and [owner], whose row it is. Those of [denied] are not in it, and may not get there.
     * While tracing, [place] is what the row belongs to. [handled] are the effects that do not get out of it, and the labels of its own `var`s.
     *
     * [catches] are the handlers for `Fail` between here and the scope that forked fibers belong to, as far
     * as those can be seen; what cannot be is a panic at run time. [passedOn] is the same for the lambda that comes next.
     *
     * [said] are the `var`s that there was an error about already.
     */
    private class Allowed(
        val row: Ty, val owner: String, val denied: Set<EffectDecl> = emptySet(), val place: Trace.Place? = null, val handled: Set<Any> = emptySet(),
        val catches: List<Catcher> = emptyList(), val passedOn: List<Catcher> = emptyList(), val said: MutableSet<VarLabel> = HashSet(),
        val inside: List<Barrier> = emptyList(), val coming: Barrier? = null, val calling: Ty? = null,
    ) {
        /** Where [vars] are in view, which are its own. */
        fun with(vars: List<VarLabel>) =
            Allowed(vars.fold(row) { r, v -> RExt(v, emptyList(), r) }, owner, denied, place, handled + vars, catches, passedOn, said, inside, coming, calling)

        /** For an argument of a call that performs [calling]. [catches] is what holds in it if it is a lambda. */
        fun passing(catches: List<Catcher>, coming: Barrier?, calling: Ty) = Allowed(row, owner, denied, place, handled, this.catches, catches, said, inside, coming, calling)
        fun within(b: Barrier) = Allowed(row, owner, denied, place, handled, catches, passedOn, said, inside + b, coming, calling)

        /** For the lambda that comes next. */
        fun inner() = place?.let { p -> Trace.Place("the function").also { p.items += Trace.Inner(it) } }
        val traced get() = place?.items?.size ?: 0
    }

    /** A handler for `Fail`. If it has cases, or the function says which errors it is about, [taken] says for which types. For cases that is not known before all of the body is checked. */
    private class Catcher { var taken: Set<Any>? = null }

    // ---- Unification and inclusion ----

    private fun bind(v: Var, t: Ty): Boolean {
        if (v === t) return true
        if (any(t) { it === v }) return false
        if (t is Var && v.isRow) t.open = t.open && v.open
        v.link = t
        return true
    }

    private fun unify(a: Ty, b: Ty): Boolean {
        val x = prune(a)
        val y = prune(b)
        return when {
            x === y -> true
            x is Var && x.isRow && y !is Var || y is Var && y.isRow && x !is Var || x is RExt || y is RExt -> unifyRows(x, y)
            x is Var -> bind(x, y)
            y is Var -> bind(y, x)
            x is Errors || y is Errors -> unifyErrors(x, y)
            x is TCon && y is TCon -> x.decl === y.decl && x.args.zip(y.args).all { (p, q) -> unify(p, q) }
            x is TTuple && y is TTuple -> x.items.size == y.items.size && x.items.zip(y.items).all { (p, q) -> unify(p, q) }
            x is TFun && y is TFun -> x.params.size == y.params.size && x.params.zip(y.params).all { (p, q) -> unify(p, q) } &&
                unify(x.result, y.result) && unify(x.row, y.row)
            else -> false
        }
    }

    private fun unifyRows(a: Ty, b: Ty): Boolean {
        val (la, ta) = labels(a)
        val (lb, tb) = labels(b)
        val onlyA = ArrayList<RExt>()
        val restB = lb.toMutableList()
        for (l in la) {
            val m = restB.firstOrNull { it.key === l.key }
            if (m == null) onlyA += l else {
                restB -= m
                if (!l.args.zip(m.args).all { (p, q) -> unify(p, q) }) return false
            }
        }
        if (onlyA.isEmpty() && restB.isEmpty()) return unifyTails(ta, tb)
        if ((onlyA + restB).all { isMutation(it.key) }) blamed = mutation
        if (ta === tb) return false
        limitAll(onlyA, restB)
        limitAll(restB, onlyA)
        val shared = when {
            onlyA.isEmpty() -> ta
            restB.isEmpty() -> tb
            else -> Var(true, open = (ta as? Var)?.open == true && (tb as? Var)?.open == true)
        }
        return (restB.isEmpty() && onlyA.isEmpty() || (restB.isEmpty() || ta is Var && bind(ta, extend(restB, if (onlyA.isEmpty()) tb else shared)))) &&
            (onlyA.isEmpty() || tb is Var && bind(tb, extend(onlyA, if (restB.isEmpty()) ta else shared)))
    }

    /** The one of [ts] that is the same error as [x]. An `Invalid` of which nothing says yet of what it is, is the same as the only one there. */
    private fun same(x: TCon, ts: List<TCon>): TCon? {
        val id = idOf(x)
        if (id != null) ts.firstOrNull { idOf(it) == id }?.let { return it }
        if (!isCon(x, "Invalid")) return null
        return ts.filter { isCon(it, "Invalid") }.singleOrNull()?.takeIf { id == null || idOf(it) == null }
    }

    private fun isAny(t: TCon) = (idOf(t) as? InvalidId)?.isAny == true

    private fun unifyErrors(a: Ty, b: Ty): Boolean {
        val (la, ta) = errorsIn(a) ?: return false
        val (lb, tb) = errorsIn(b) ?: return false
        for (x in la) same(x, lb)?.let { if (!unify(x, it)) return false }
        val onlyA = la.filter { same(it, lb) == null }
        val onlyB = lb.filter { same(it, la) == null }
        if (ta === tb) return onlyA.isEmpty() && onlyB.isEmpty()
        if (onlyB.isNotEmpty() && ta !is Var || onlyA.isNotEmpty() && tb !is Var) return false
        val end = if (ta is Var && tb is Var) Var(true, open = true) else REmpty
        (ta as? Var)?.link = errors(onlyB, end)
        (tb as? Var)?.link = errors(onlyA, end)
        return true
    }

    /** Whether what fails with [from] can stand where failing with [into] is allowed, to which it is added if there can be more. */
    private fun includeErrors(from: Ty, into: Ty, report: (Problem) -> Unit, again: Boolean = false): Boolean {
        val f = prune(from)
        val t = prune(into)
        if (f === t) return true
        // What it is will turn out later. To take what is there already would depend on the order of the lines.
        if (f is Var) return true.also { if (!again) flows += Flow(from, into, report) }
        val (all, end) = errorsIn(f) ?: return unify(f, t)
        // An `Invalid` waits until it is known of what it is, for the same reason.
        val (some, unknown) = all.partition { idOf(it) != null }
        if (!again) for (x in unknown) flows += Flow(x, into, report)
        if (end is Var && !again) flows += Flow(from, into, report)
        if (some.isEmpty() && (unknown.isNotEmpty() || t is Var)) return true
        if (t is Var) return bind(t, errors(some, Var(true, open = true)))
        for (x in some) {
            val (have, more) = errorsIn(t) ?: return false
            val same = same(x, have)
            if (same != null) { if (!unify(x, same)) return false }
            else if (more !is Var) { if (!isCon(x, "Invalid") || have.none(::isAny)) return false }
            else more.link = Errors(x, Var(true, open = true))
        }
        return true
    }

    /** The errors in [from] go [into] another set, also those that it gets later. */
    private class Flow(val from: Ty, val into: Ty, val report: (Problem) -> Unit) { var failed = false }

    private val flows = ArrayList<Flow>()

    /** What [errors] gets that is not one of the [taken] goes on to whoever is outside, as [perform] says. */
    private class Passing(val errors: Ty, val taken: Set<Any>, val perform: (TCon) -> Unit) { val done = HashSet<Any>() }

    private val passing = ArrayList<Passing>()

    /** Whether something has changed. */
    private fun flow(): Boolean {
        var any = false
        do {
            var changed = false
            for (f in flows.toList()) if (prune(f.from) !is Var && !f.failed) {
                val before = errorsIn(f.into)?.first?.size
                if (!includeErrors(f.from, f.into, f.report, again = true)) {
                    f.failed = true
                    f.report(Clash("Fail", f.from, f.into))
                }
                changed = changed || before != errorsIn(f.into)?.first?.size
            }
            for (p in passing.toList()) for (t in errorsIn(p.errors)?.first.orEmpty()) if (idOf(t)?.let { id -> p.taken.none { covers(it, id) } && p.done.add(id) } == true) {
                p.perform(t)
                changed = true
            }
            any = any || changed
        } while (changed)
        return any
    }

    /** At the end: what nothing says the type of is the only one there is. */
    private fun settleErrors() {
        flow()
        for (f in flows) if (prune(f.from) is Var) {
            val known = errorsIn(f.into)?.first ?: only[f.into].orEmpty()
            if (known.size > 1) f.report(Unclear(f.into)) else unify(f.from, known.firstOrNull() ?: f.into)
        }
        for (f in flows) (prune(f.from) as? TCon)?.takeIf { errorsIn(it) != null && idOf(it) == null }?.let { x ->
            if (same(x, errorsIn(f.into)?.first.orEmpty())?.let { unify(x, it) } != true) f.report(Unclear(x))
        }
        settle()
        handled.forEach(::closeErrors)
        handled.clear()
        val run = whenKnown.toList()
        whenKnown.clear()
        run.forEach { it() }
    }

    /** What to check when it is known what everything fails with. */
    private val whenKnown = ArrayList<() -> Unit>()

    /** Runs when the module is checked and nothing is wrong with it. The [TypeDecl.shape] of its types is known then. */
    private val lastly = ArrayList<() -> Unit>()

    /** Nothing more gets into this set, as something wants to know now what is in it. */
    private fun closeErrors(t: Ty) {
        flow()
        errorsIn(t)?.second?.let { if (it is Var) it.link = REmpty }
    }

    /** So that it can stand where there can be more. */
    private fun reopen(l: RExt) = if (l.key !== fail) l else errorsIn(l.args[0])?.let { (ts, end) -> if (end is Var) null else RExt(l.key, listOf(errors(ts, Var(true, open = true))), l.tail) } ?: l

    private fun unifyTails(a: Ty, b: Ty) = when {
        a === b -> true
        a is Var -> bind(a, b)
        b is Var -> bind(b, a)
        else -> false
    }

    private fun extend(ls: List<RExt>, tail: Ty) = ls.foldRight(tail) { l, t -> RExt(l.key, l.args, t) }

    /** What stops [row] from being performed where [into] is allowed, or null if nothing does. */
    private sealed interface Problem
    private class NotAllowed(val key: Any, val effect: String) : Problem
    /** The functions that are being inferred and have no row written. */
    private var circle = emptyMap<Decl, Ty>()

    private fun isInCircle(tail: Var) = circle.values.any { labels(it).second === tail } || recursive.any { labels(it.row).second === tail }

    /** What stands for the errors that some function takes from another. */
    private val handled = ArrayList<Ty>()

    /** A value fails, and nothing says which of the types in [allowed] it has. */
    private class Unclear(val allowed: Ty) : Problem
    private class Clash(val effect: String, val found: Ty, val allowed: Ty) : Problem

    /**
     * The [tail] of a row that was performed where [into] is allowed, and that stood for no effects then. If it gets some
     * later, as when a function in a val is given one that has them, they have to be allowed there too.
     */
    private class Ignored(val tail: Var, val into: Ty, val report: (Problem) -> Unit)

    private val ignored = ArrayList<Ignored>()

    /** Reports what is wrong with an effect that [include] could not know of yet. */
    private lateinit var reporting: (Problem) -> Unit

    private fun settle() {
        do {
            val now = ignored.filter { i -> labels(i.tail).let { (ls, end) -> ls.isNotEmpty() || end is Var && !end.open && !isInCircle(end) } }
            ignored -= now.toSet()
            for (i in now) {
                reporting = i.report
                include(i.tail, i.into)?.let(i.report)
            }
            settleShadowed()
        } while (flow() || now.isNotEmpty() || regrow())
    }

    /**
     * The [tail] of a row that was performed inside handlers for the effects in [by], and that is also what is allowed
     * outside of them. If it gets one of these effects later, that has to be the same one, or a handler would get the
     * values of another.
     */
    private class Shadowed(val tail: Var, val by: List<RExt>, val only: Set<Any>?, val report: (Problem) -> Unit)

    private val shadowed = ArrayList<Shadowed>()

    private fun settleShadowed() {
        shadowed.removeIf { s ->
            val found = labels(s.tail).first
            s.by.any { h ->
                val same = found.firstOrNull { it.key === h.key }
                if (same == null && h !in handledHere) for (f in found) if (f.key is Rigid) limit(f.key, Limit(h.key as EffectDecl, h.args, s.only))
                val clash = same?.args?.zip(h.args)?.firstOrNull { (a, b) -> if (s.only != null) !mayGet(a, b, s.only) else if (h.key === fail) !includeErrors(a, b, s.report, again = true) else !unify(a, b) }
                if (clash != null) s.report(Clash(h.name, clash.first, clash.second))
                clash != null
            }
        }
    }

    /** Limits the row variables in [variables] to the [effects] that have come into the same row from elsewhere. */
    private fun limitAll(variables: List<RExt>, effects: List<RExt>) {
        for (v in variables) if (v.key is Rigid) for (l in effects) if (l.key is EffectDecl && l.args.isNotEmpty() && l !in handledHere) limit(v.key, Limit(l.key, l.args))
    }

    private fun include(row: Ty, into: Ty): Problem? {
        val ls = labels(row).first
        val before = labels(into).first
        for (l in ls) {
            val (have, end) = labels(into)
            val m = have.firstOrNull { it.key === l.key }
            if (m != null && !resuming) performedHere += m
            when {
                l.key is VarLabel && have.any { it.key === mutation } -> Unit
                m != null && l.key === fail && end is Var && namesErrors(m) -> spread(l.args[0], m)
                m != null && l.key === fail -> if (!includeErrors(l.args[0], m.args[0], reporting)) return Clash(l.name, l.args[0], m.args[0])
                m != null -> l.args.zip(m.args).forEach { (p, q) -> if (!unify(p, q)) return Clash(l.name, p, q) }
                end is Var -> {
                    if (l.args.any { a -> any(a) { it === end } }) return NotAllowed(l.key, l.name)
                    val args = if (l.key === fail) listOf<Ty>(Var(false).also { includeErrors(l.args[0], it, reporting) }) else l.args
                    val rest = Var(true, end.open)
                    end.link = RExt(l.key, args, rest).also { if (receiving.remove(end)) { handledHere += it; receiving += rest } else limitAll(before, listOf(l)) }
                }
                else -> return NotAllowed(l.key, l.name + if (l.args.isEmpty()) "" else l.args.joinToString(", ", "[", "]") { TypePrinter().show(it) })
            }
        }
        val (have, end) = labels(into)
        // Not before that: if it is the same as that of [into], it may have got some of [ls].
        val tail = labels(row).second
        val others = have.filter { l -> ls.none { it.key === l.key } }
        limitAll(ls, others)
        when {
            tail === REmpty -> Unit
            // Only the innermost of two for the same effect gets anything.
            tail === end -> others.filter { it.key is EffectDecl && it.args.isNotEmpty() }.distinctBy { it.key }.let { if (it.isNotEmpty()) shadowed += Shadowed(tail as Var, it, null, reporting) }
            tail is Var && tail.open -> ignored += Ignored(tail, into, reporting)
            // It is still being inferred. Linking the two would say that both perform the same, but one can handle some of it.
            tail is Var && isInCircle(tail) -> ignored += Ignored(tail, into, reporting)
            tail is Var -> {
                // The effects of a function we know nothing about yet: anything allowed here is fine.
                if (end is Var) end.open = false
                if (!any(into) { it === tail }) tail.link = into
            }
        }
        return null
    }

    /**
     * Whether [l] says itself which errors it is about, as in `f: () -> A / {Fail[StoreError] | e}`. Then `f` can fail with more, which is in `e`.
     * Not so if a type parameter stands for them, as that gets them all.
     */
    private fun namesErrors(l: RExt): Boolean {
        var t = l.args[0]
        while (t is Errors) t = t.rest
        return (t is TCon || t === REmpty) && errorsIn(l.args[0])!!.first.all { idOf(it) != null }
    }

    /** What [found] can be goes where [named] says, or into the rest of its row. */
    private fun spread(found: Ty, named: RExt) {
        val report = reporting
        val own = errorsIn(named.args[0])!!.first
        val all = Var(false)
        only[all] = own
        includeErrors(found, all, report)
        passing += Passing(all, emptySet()) { t ->
            val same = same(t, own)
            reporting = report
            if (same != null) { if (!unify(t, same)) report(Clash("Fail", t, same)) }
            else if (own.none { covers(idOf(it)!!, idOf(t)!!) }) include(RExt(fail!!, listOf(t), REmpty), named.tail)?.let(report)
        }
        flow()
    }

    /** What an error is likely to be of which nothing says the type, by where it goes: one of these. */
    private val only = java.util.IdentityHashMap<Ty, List<TCon>>()

    /** Whether a value of type [a] can be used as a [b]. Only effect rows and `Nothing` make this one-way. */
    private fun fits(a: Ty, b: Ty): Boolean {
        val x = prune(a)
        val y = prune(b)
        return when {
            isCon(x, "Nothing") -> true
            x is TFun && y is TFun -> x.params.size == y.params.size && y.params.zip(x.params).all { (p, q) -> fits(p, q) } &&
                fits(x.result, y.result) && include(x.row, y.row).let { problem -> if (problem is NotAllowed) blamed = problem.key; problem == null }
            x is TTuple && y is TTuple -> x.items.size == y.items.size && x.items.zip(y.items).all { (p, q) -> fits(p, q) }
            x is TCon && y is TCon && any(y) { it is RExt && it.key === mutation } -> unify(widen(x), y)
            else -> unify(x, y)
        }
    }

    private val mutation get() = prelude.effects["Mutation"]
    private fun isMutation(key: Any?) = key is VarLabel || key === mutation

    /** The effect that the last types which did not fit differ by, if that is all. */
    private var blamed: Any? = null

    /**
     * [t] with `Mutation` in place of all labels, or of those in [ended], whose blocks have come to their end. If no function
     * uses such a `var`, its label is just gone. It got there with all else that is allowed where something is called.
     */
    private fun widen(t: Ty, ended: List<VarLabel>? = null): Ty = when (val p = prune(t)) {
        is TCon -> TCon(p.decl, p.args.map { widen(it, ended) })
        is TTuple -> TTuple(p.items.map { widen(it, ended) })
        is TFun -> TFun(p.params.map { widen(it, ended) }, widen(p.result, ended), widen(p.row, ended))
        is RExt -> {
            val (ls, tail) = labels(p)
            val (gone, rest) = ls.partition { it.key is VarLabel && (ended == null || it.key in ended) }
            val all = if (gone.none { ended == null || (it.key as VarLabel).usedAt != null } || rest.any { it.key === mutation }) rest else rest + RExt(mutation!!, emptyList(), REmpty)
            extend(all.map { l -> RExt(l.key, l.args.map { widen(it, ended) }, REmpty) }, tail)
        }
        else -> p
    }

    private fun expect(found: Ty, wanted: Ty, pos: Pos) {
        val p = TypePrinter()
        val (w, f) = p.show(wanted) to p.show(found)
        val fix = "handle ${denied.map { it.name }.distinct().joinToString()} inside it, which is denied".takeIf { denied.isNotEmpty() && (prune(wanted) as? TFun)?.row === entryRow }
        val whatever = (prune(wanted) as? TCon)?.takeIf { t -> t.args.singleOrNull()?.let { isCon(it, "Any") } == true && WITH_ANY.any { isCon(t, it) && isCon(found, it) } }
        val braces = "put it in braces, as in { ... }".takeIf { (prune(wanted) as? TFun)?.params?.isEmpty() == true && prune(found).let { it !is TFun && it !is Var } }
        val text = "write it in quotes, as in \"\${n}\"".takeIf { isCon(wanted, "String") && PLAIN.any { isCon(found, it) } }
        fun wrong(message: String, mutation: Boolean) = error(pos, message, fix ?: braces ?: text ?: SAY_SO.takeIf { mutation } ?: whatever?.let { "write .any after it, which makes it an ${TypePrinter().show(it)}" }, mutation)
        reporting = { wrong("expected ${TypePrinter().show(wanted)} but found ${TypePrinter().show(found)}", isMutation((it as? NotAllowed)?.key)) }
        blamed = null
        if (!fits(found, wanted)) wrong("expected $w but found $f", isMutation(blamed))
    }

    /**
     * The `Fail` that has the errors of both, if they have an `Invalid` of one generic type with different arguments. Nobody knows those while the program
     * runs, so only `Invalid[Any]` can be in it. Null if there are no such two.
     */
    private fun withAnyInvalid(a: Ty, b: Ty): String? {
        val all = errorsIn(a)?.first.orEmpty() + errorsIn(b)?.first.orEmpty()
        val p = TypePrinter()
        val (invalid, others) = all.partition { idOf(it) is InvalidId }
        if (invalid.groupBy(::idOf).values.none { ts -> ts.map(p::show).distinct().size > 1 }) return null
        return (others.map(p::show) + "Invalid[Any]").distinct().sorted().joinToString(" | ", "Fail[", "]")
    }

    /** The one `Fail` that has the errors of both, as it is written, or null if there can be none. */
    private fun together(a: Ty, b: Ty): String? {
        val all = (errorsIn(a)?.first ?: return null) + (errorsIn(b)?.first ?: return null)
        val byType = all.groupBy { idOf(it) ?: return null }
        val p = TypePrinter()
        val texts = byType.values.map { ts -> ts.map(p::show).distinct().singleOrNull() ?: return null }
        return texts.sorted().joinToString(" | ", "Fail[", "]").takeIf { byType.size > 1 }
    }

    private fun perform(row: Ty, at: Allowed, pos: Pos, what: String) {
        val here = if (at.owner[0] == '\'' || "function" in at.owner) "or handle it here" else null
        // Its own `var`s are allowed too, but say nothing about its row.
        // Only in the function itself, as what is passed to another has the row that this one says.
        val infer = (current as? FunDecl)?.takeIf { !it.isPub && it.ruled == null && it.shown == at.owner }!= null
        val declared = labels(at.row).let { (ls, tail) -> TypePrinter().row(extend(ls.filter { it.key !is VarLabel }, tail)) }
        fun deny(effect: EffectDecl) {
            performed += at.owner to effect
            error(pos, "$what performs ${effect.name}, which is denied", if (effect === mutation) "do without the var, or keep it in the function that uses it" else "handle ${effect.name} here, or do without it")
        }
        fun report(problem: Problem) = when (problem) {
            is NotAllowed -> when {
                problem.key in at.denied -> deny(problem.key as EffectDecl)
                // Each use of a `var` in a function says the same.
                problem.key is VarLabel && !at.said.add(problem.key) -> Unit
                else -> error(
                    pos, "$what performs ${problem.effect}, but ${at.owner} ${if (declared == "{}") "must be pure" else "allows only $declared"}",
                    when {
                        isMutation(problem.key) -> if (at.owner[0] == '\'') "add Mutation to the row of ${at.owner}${if (infer) ", or write / _" else ""}" else SAY_SO.takeIf { "function" in at.owner }
                        at.owner == "a test" && problem.key === prelude.effects["Gen"] -> GEN_HELP
                        at.owner == "a test" && problem.key === prelude.effects["SimulatedDisk"] -> CUT_HELP
                        at.owner == "a test" && problem.key === prelude.effects["Http"] -> "put it in withHttpAnswers({ request -> HttpResponse(200) }) { ... }, or in withHttpOnNetwork { ... } if it is about a real server"
                        at.owner == "a test" && (problem.key === prelude.effects["Files"] || problem.key === prelude.effects["Sync"]) -> "put it in withFilesInMemory(emptyMap()) { ... }, or in withFilesOnDisk { ... } if it is about real files"
                        at.owner == "a test" && problem.key === prelude.effects["Env"] -> "put it in withEnv(emptyMap(), args = []) { ... }, with what the program is started with"
                        at.owner == "a test" && problem.key === prelude.effects["Shutdown"] -> "say when it is asked to end, with handle { ... } with Shutdown { waitForStop() -> resume(()) }, or use a simulated cluster and stop(node)"
                        at.owner.startsWith("a rule of ") -> "a rule can only look at the fields; what needs more belongs in a function that makes the value"
                        here == null -> "handle it here, as ${at.owner} has no row"
                        else -> "add ${problem.effect} to the row of ${at.owner}${if (infer) ", write / _," else ","} $here"
                    },
                    isMutation(problem.key),
                )
            }
            // What else is wrong here is likely to be why.
            is Unclear -> if (errors.none { it.pos == pos }) error(pos, "nothing says which error this is: it can be ${TypePrinter().show(problem.allowed)}", "write the type of the value") else Unit
            is Clash -> {
                val p = TypePrinter()
                val allowed = "${problem.effect}[${p.show(problem.allowed)}]"
                val isFail = problem.effect == "Fail"
                val withAny = if (isFail) withAnyInvalid(problem.allowed, problem.found) else null
                val isWritten = isFail && allowed in declared && labels(at.row).second !is Var
                error(
                    pos,
                    // Not if a handler in there is what allows no more, or if nobody has written the row.
                    "$what performs ${problem.effect}[${p.show(problem.found)}], but ${if (isWritten) "${at.owner} allows only $declared" else "the ${problem.effect} here is $allowed"}",
                    when {
                        !isFail -> null
                        withAny != null -> "${if (isWritten) "write $withAny" else "put it in a function with $withAny in its row"}, as nothing tells the two apart while the program runs"
                        here == null -> "handle it here"
                        else -> "${together(problem.allowed, problem.found)?.let { "write $it" } ?: "make another error of it with mapFail"}, $here"
                    },
                )
            }
        }
        for (l in labels(row).first) if (l.key in at.denied) deny(l.key as EffectDecl)
        reporting = ::report
        include(without(at.denied, row), at.row)?.let(::report)
    }

    private fun instantiate(vars: List<Rigid>, type: TFun): Pair<TFun, Map<Rigid, Ty>> {
        val map = vars.associateWith { Var(it.isRow, open = it.isRow) as Ty }
        return subst(type, map) as TFun to map
    }

    // ---- What goes past a function's own handlers ----

    /** Handlers for [effects] that are there from [by] on: a [Handle], or an argument whose type says that it is run inside of them. */
    private class Barrier(var effects: Set<EffectDecl>, val by: Expr) {
        var name: String? = null

        /** What the function has to be for which this is, if it is an argument. */
        var type: Ty? = null

        /** Where to say that it gets nothing. Null for a function that names an effect, as it is there for all that can be passed to it. */
        var at: Pos? = null

        /** What it handles in the row of its body. */
        var labels = emptyList<RExt>()

        /** Whether something goes past it, and whether it gets something. */
        var isPassed = false
        var gets = false
    }

    /** Runs after [lastly]. */
    private val pasts = ArrayList<() -> Unit>()
    private val barriers = ArrayList<Barrier>()

    /** Those of [Barrier.labels], and which of them something was performed for. */
    private val handledHere: MutableSet<RExt> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
    private val performedHere: MutableSet<RExt> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())

    /** Whether it is `resume` that performs something. By its type that is all that is allowed here, and says nothing about what is. */
    private var resuming = false

    private fun begin(b: Barrier, row: Ty) {
        b.labels = labels(row).first.filter { it.key in b.effects }.distinctBy { it.key }
        handledHere += b.labels
        barriers += b
    }

    /** A handler gets nothing if there are just functions in it that were passed in, and do not name what it handles. */
    private fun checkBarriers() {
        for (b in barriers) if (b.at != null && b.isPassed && !b.gets && b.labels.none { it in performedHere }) {
            val effect = b.effects.single()
            error(
                b.at!!, "this handler gets nothing: ${if (effect === fail) "the errors" else "the ${effect.name}"} of a function that is passed in go${if (effect === fail) "" else "es"} to the caller",
                "write {${effect.name}${if (effect === fail) "[E]" else if (effect.typeParams.isEmpty()) "" else "[...]"} | e} in the type of that function to handle ${if (effect === fail) "them" else "it"} here",
            )
        }
    }
    private var marks = 0

    /** The handlers that [c] can have around what is its parameter number [i], by the type of that. */
    private fun barrier(c: Callee, i: Int, arg: Expr): Barrier? {
        val d = c.decl
        // Of the runtime itself, which has no handlers.
        if (d is OpDecl && d.effect.tag.builtin || d is FunDecl && d.body == null) return null
        val type = if (d is FunDecl) funs.getValue(d).type.params[i] else c.type.params[i]
        val named = handled((prune(type) as? TFun ?: return null).row)
        return if (named.isEmpty()) null else Barrier(named, arg).also { it.type = prune(c.type.params[i]) }
    }

    private fun handled(row: Ty) = labels(row).first.mapNotNullTo(LinkedHashSet()) { l -> (l.key as? EffectDecl)?.takeIf { !(it.tag.builtin && it.name in NO_HANDLERS) } }

    /** For each effect that is not in [row], although it has a row variable: the outermost of the barriers [inside] of which it is. */
    private fun passed(row: Ty, inside: List<Barrier>): List<Pair<Barrier, List<String>>> {
        val ls = labels(row).first
        if (inside.isEmpty() || ls.none { it.key is Rigid }) return emptyList()
        val out = LinkedHashMap<EffectDecl, Barrier>()
        for (b in inside) for (d in b.effects) if (ls.none { it.key === d }) {
            b.isPassed = true
            out.putIfAbsent(d, b)
        } else if (d === fail && named(ls) != null) out.putIfAbsent(d, b)
        return out.entries.groupBy({ it.value }, { nameOf(it.key, ls) }).toList()
    }

    /** What the function with the row [ls] says that it can fail with, if there is a row variable, which can have more. Null if a type parameter stands for some of it. */
    private fun named(ls: List<RExt>): List<String>? {
        if (ls.none { it.key is Rigid }) return null
        val all = ls.filter { it.key === fail }.map { errorsIn(it.args[0])?.takeIf { (_, end) -> end === REmpty || end is Var } ?: return null }.flatMap { it.first }
        return all.map { t -> idOf(t).let { (it as? TypeDecl)?.id ?: (it as? InvalidId)?.takeIf(InvalidId::isKnown)?.id ?: return null } }.distinct().sorted().ifEmpty { null }
    }

    /** What the runtime calls what goes past a handler of [d]: for `Fail`, all but the errors that [ls] names. */
    private fun nameOf(d: EffectDecl, ls: List<RExt>) = d.name + if (d === fail) named(ls).orEmpty().joinToString("") { "!$it" } else ""

    private fun native(name: String, pos: Pos, ty: Ty, vararg args: Expr): Expr =
        Call(Name(name, pos).also { it.target = DeclTarget(prelude.values.getValue(name)) }, args.map { Arg(null, it) }, pos).also { it.ty = ty }

    private fun local(name: String, pos: Pos, t: Ty?) = Name(name, pos).also { it.target = LocalTarget; it.ty = t }
    private fun let(name: String, value: Expr) = Let(VarPat(name, value.pos).also { it.ty = value.ty }, false, null, value, value.pos)

    private fun nameOf(b: Barrier) = b.name ?: "the handlers ${++marks}".also { n ->
        b.name = n
        val by = b.by
        val mark = let(n, native("handlersHere", by.pos, handlers, Lit(by is Handle, by.pos).also { it.ty = bool }))
        if (by is Handle) by.mark = mark
        else by.instead = Block(listOf(mark, ExprStmt(by.instead ?: again(by))), by.pos).also { it.ty = by.ty }
    }
    private val handlers get() = TCon(prelude.types.getValue("Handlers"), emptyList())

    /** The same expression, which has nothing to run [Expr.instead] yet. */
    private fun again(e: Expr): Expr = when (e) {
        is Lambda -> Lambda(e.params, e.body, e.pos, e.cases)
        is Name -> Name(e.name, e.pos).also { it.typeArgs = e.typeArgs; it.target = e.target; it.vars = e.vars; it.passed = e.passed; it.typeTag = e.typeTag; it.entryName = e.entryName }
        is Lit -> e
        else -> Itself(e)
    }.also { it.ty = e.ty }

    private fun goPast(ps: List<Pair<Barrier, List<String>>>, body: Expr, row: Ty): Expr = ps.fold(body) { b, (barrier, effects) ->
        native("goPast", body.pos, body.ty!!, local(nameOf(barrier), body.pos, handlers), Lit(effects.joinToString("|"), body.pos).also { it.ty = con("String") },
            Lambda(emptyList(), b, body.pos).also { it.ty = TFun(emptyList(), body.ty!!, row) })
    }

    /** For lambdas before a dot, as only what comes after that says what is around them. */
    private val receivers = java.util.IdentityHashMap<Lambda, Barrier>()

    /** The ends of their rows. What gets into those may be handled by what comes after the dot, so [limitAll] waits until that is known. */
    private val receiving: MutableSet<Ty> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())

    private fun receiver(e: Expr, env: Env, at: Allowed): Ty =
        infer(e, env, if (e is Lambda) at.within(Barrier(emptySet(), e).also { receivers[e] = it }) else at)

    /** The errors that a call of `recover` has no case for. */
    private val letPass = java.util.IdentityHashMap<Expr, ArrayList<TCon>>()

    /** What the call [e] performs that is not in its row, but in a row variable, belongs to whoever is outside. */
    private fun called(e: Expr, row: Ty, at: Allowed) {
        if (at.inside.isEmpty()) return
        pasts += run@{
            // What a `recover` lets pass is performed by the call too, and not by a function that was passed in.
            val all = letPass[e]?.let { RExt(fail!!, listOf(errors(it, REmpty)), row) } ?: row
            for (l in labels(all).first) at.inside.lastOrNull { l.key in it.effects }?.gets = true
            val ps = passed(all, at.inside)
            if (ps.isEmpty()) return@run
            // Not so what its arguments perform.
            val lets = ArrayList<Stmt>()
            fun kept(x: Expr, i: Int): Expr = if (x is Lit) x else "the argument $i".let { n -> lets += let(n, x); local(n, x.pos, x.ty) }
            val f = if (e is Call) e.fn else e
            val fn = when {
                f is Name -> if (f.target == LocalTarget) kept(f, -1) else f
                f is Select && f.target == null -> f
                f is Select && f.member !is FieldMember -> Select(kept(f.target!!, -1), f.name, f.pos).also { it.typeArgs = f.typeArgs; it.resolved = f.resolved; it.vars = f.vars; it.passed = f.passed; it.member = f.member; it.shape = f.shape; it.checks = f.checks; it.ty = f.ty }
                else -> kept(f, -1)
            }
            val call = e.instead ?: if (e is Call) Call(fn, e.args.mapIndexed { i, a -> Arg(a.name, kept(a.value, i)) }, e.pos).also { it.slots = e.slots; it.ty = e.ty } else fn
            e.instead = Block((if (e.instead != null) emptyList() else lets) + ExprStmt(goPast(ps, call, row)), e.pos).also { it.ty = e.ty }
        }
    }

    /** The same for the function [e], if it is used as one that can perform more than it says itself. */
    private fun coerced(e: Expr, found: Ty, wanted: Ty, at: Allowed) {
        val w = prune(wanted) as? TFun ?: return
        if (prune(found) !is TFun) return
        at.coming?.takeIf { it.type === w && it.labels.isEmpty() }?.let { begin(it, w.row) }
        val declared = reopened[prune(found)]
        pasts += run@{
            val f = declared ?: prune(found) as TFun
            val ls = labels(f.row).first
            if (ls.none { it.key is Rigid }) return@run
            fun passes(d: EffectDecl) = ls.none { it.key === d } || d === fail && named(ls) != null
            val named = handled(w.row).filterTo(LinkedHashSet(), ::passes)
            // What the function that gets it performs too cannot be told from that later: `helper(f)`, where `helper` has `{Log | e}`.
            val more = named + at.calling?.let(::handled).orEmpty().filter(::passes)
            if (more.isEmpty()) return@run
            val ps = passed(f.row, at.inside).map { (b, es) -> b to es.filter { n -> more.any { nameOf(it, ls) == n } } }.filter { it.second.isNotEmpty() }
            if (ps.isEmpty() && named.isEmpty()) return@run
            val left = named.filterTo(LinkedHashSet()) { d -> ps.none { nameOf(d, ls) in it.second } }
            at.coming?.takeIf { it.type === w && left.any { d -> ls.none { l -> l.key === d } } }?.isPassed = true
            val here = if (left.isEmpty()) emptyList() else listOf(Barrier(left, Lit(0L, e.pos)).also { it.name = "the handlers ${++marks}" } to left.map { nameOf(it, ls) })
            val self = "the function"
            val params = f.params.indices.map { Param("the parameter $it", null, null, e.pos) }
            params.zip(f.params) { p, t -> p.ty = t }
            val call = Call(local(self, e.pos, f), f.params.mapIndexed { i, t -> Arg(null, local("the parameter $i", e.pos, t)) }, e.pos).also { it.ty = f.result }
            val lambda = Lambda(params, goPast(ps + here, call, f.row), e.pos).also { it.ty = w }
            val marks = here.map { (b, _) -> let(b.name!!, native("handlersHere", e.pos, handlers, Lit(false, e.pos).also { it.ty = bool })) }
            e.instead = Block(marks + let(self, e.instead ?: again(e)) + ExprStmt(lambda), e.pos).also { it.ty = w }
        }
    }

    // ---- Expressions ----

    /** Checks [e] against a type known from its surroundings, which gives lambdas their parameter types. */
    private fun check(e: Expr, wanted: Ty, env: Env, at: Allowed) {
        val w = prune(wanted)
        e.ty = w
        when {
            e is Lambda && w is TFun -> {
                if (e.params.size != w.params.size) return error(
                    e.pos, "expected a function of ${w.params.size} parameter(s) but this one has ${e.params.size}",
                    if ((w.params.singleOrNull()?.let(::prune) as? TTuple)?.items?.size == e.params.size) "take the tuple apart, as in { (a, b) -> ... }"
                    else Habits.PARAMS.takeIf { tupleOf(e)?.items?.size == w.params.size },
                )
                val inner = Env(env)
                // Each rule is a function too, though not one of the program.
                val isRule = at.owner.startsWith("a rule of ") && prune(w.row) === REmpty
                e.params.zip(w.params) { p, wants ->
                    p.type?.let { expect(wants, convert(it, env.types, p.pos, true), p.pos) }
                    val t = if (e.cases) wants else single(p.name, wants, p.pos) ?: return
                    inner.bind(p.name, t, false)
                    p.ty = t
                }
                check(e.body, w.result, inner, Allowed(w.row, if (isRule) at.owner else "the function passed here", if (w.row === entryRow) entryDenied else emptySet(), at.inner(), catches = at.passedOn, inside = at.inside + listOfNotNull(at.coming?.takeIf { it.type === w }?.also { begin(it, w.row) })))
            }
            e is Block -> block(e, w, env, at)
            e is If -> ifExpr(e, w, env, at)
            e is Match -> match(e, w, env, at)
            e is ListExpr && isCon(w, "List") -> e.items.forEach { check(it, (w as TCon).args[0], env, at) }
            e is TupleExpr && w is TTuple && w.items.size == e.items.size -> e.items.zip(w.items) { i, t -> check(i, t, env, at) }
            else -> {
                val t = infer(e, env, at)
                expect(t, w, e.pos)
                coerced(e, t, w, at)
            }
        }
    }

    /** What the only parameter of [e] is taken apart with, as in `{ (a, b) -> ... }`. */
    private fun tupleOf(e: Lambda): TuplePat? {
        // Only the parser gives a parameter a name with a space in it.
        val name = e.params.singleOrNull()?.name?.takeIf { ' ' in it } ?: return null
        return (e.body as? Match)?.takeIf { (it.subject as? Name)?.name == name }?.arms?.singleOrNull()?.pattern as? TuplePat
    }

    /** The type of the parameter [name], which is [t], or what is in it if that is a set of errors. That can only be one type. Null after an error. */
    private fun single(name: String, t: Ty, pos: Pos): Ty? {
        if (name == "_") return t
        fun several() = (prune(t) as? Errors)?.let { errorsIn(it)!!.first }?.takeIf { it.size > 1 }?.also {
            error(pos, "'$name' has no type, as it can be ${TypePrinter().show(t)}", "write a case for each, as in x: ${if (isCon(it[0], "Invalid")) TypePrinter().show(it[0]) else it[0].decl.name} -> ..." + if (it.all { e -> isCon(e, "Invalid") }) ", or x: Invalid[Any] -> ... for all of them" else "")
        }
        flow()
        if (several() != null) return null
        // More can still get into it.
        whenKnown += { several() }
        return (prune(t) as? Errors)?.first ?: t
    }

    private fun infer(e: Expr, env: Env, at: Allowed): Ty = typeOf(e, env, at).also { e.ty = it }

    private fun typeOf(e: Expr, env: Env, at: Allowed): Ty = when (e) {
        is Itself -> error("only made after checking")
        is Lit -> literal(e.value)
        is Name -> callee(e.also(::ruled), env, at).also {
            if (it.second != null && ctorOf(e)?.type === prelude.types["Invalid"]) error(e.pos, "Invalid cannot be passed as a function", "write { problems -> Invalid(problems) }")
        }.let { it.first ?: it.second!!.type.takeIf { _ -> ctorOf(e)?.type !== prelude.types["Invalid"] } ?: Var(false) }.let(::reopen).also { used(e, e.target, env, at); mailbox(e.target, it, e.pos) }
        is Select -> if (e.target == null) reopen(callee(e, env, at).second!!.type).also { used(e, e.resolved, env, at); mailbox(e.resolved, it, e.pos) } else {
            val start = at.traced
            val self = receiver(e.target!!, env, at)
            field(e, self) ?: method(e, self, env, at, isCall = false)?.let { finishCall(it, emptyList(), env, at, e.pos, start, e, e.target) } ?: Var(false)
        }
        is Call -> blaming({ braceInHead(e) }) { call(e, env, at) }
        is Lambda -> {
            val inner = Env(env)
            val params = e.params.map { p -> (p.type?.let { convert(it, env.types, p.pos, true) } ?: Var(false)).also {
                inner.bind(p.name, it, false)
                p.ty = it
            } }
            val row = Var(true, open = true)
            if (e in receivers) receiving += row
            TFun(params, infer(e.body, inner, Allowed(row, "this function", place = at.inner(), inside = at.inside)), row)
        }
        is Block, is If, is Match -> Var(false).also { check(e, it, env, at) }
        is ListExpr -> {
            val item = Var(false)
            e.items.forEach { check(it, item, env, at) }
            con("List", item)
        }
        is TupleExpr -> TTuple(e.items.map { infer(it, env, at) })
        is Binary -> binary(e, env, at)
        is Unary -> {
            val t = infer(e.operand, env, at)
            if (e.op == "!") expect(t, bool, e.operand.pos) else operands(t, setOf("Int", "Double", "Duration"), "-", e.pos)
            t
        }
        is TryFinally -> {
            val t = infer(e.body, env, at)
            infer(e.cleanup, env, at)
            t
        }
        is Handle -> handle(e, env, at)
    }

    /** The same as for a call of `spawn` or `self`, if it is used as a value of type [t]. */
    private fun mailbox(target: Target?, t: Ty, pos: Pos) {
        val op = (target as? OpTarget)?.op ?: return
        if (op === self || op === prelude.effects["Actors"]?.op("spawn")) later += { checkSendable((prune((t as TFun).result) as TCon).args[0], pos) }
    }

    /** Whoever has the `Ref` of a mailbox can send to it, also that of `main`, which nobody spawned. */
    private val self get() = prelude.effects["Actor"]?.op("self")

    /** Notes that the value of a name is used. */
    private fun used(e: Expr, target: Target?, env: Env, at: Allowed) {
        val name = (e as? Name)?.name ?: (e as Select).name
        at.place?.items?.add(when (target) {
            is DeclTarget -> Trace.Use(name, target.decl, emptyList())
            is OpTarget -> Trace.Use(name, target.op, emptyList())
            else -> Trace.Use(name, null, env.find(name)?.values.orEmpty())
        })
    }

    /** A known function that is used as a value can stand where more effects are allowed. */
    private fun reopen(t: Ty): Ty {
        if (t !is TFun) return t
        val (ls, tail) = labels(t.row)
        return if (tail === REmpty) TFun(t.params, t.result, extend(ls.map(::reopen), Var(true, open = true))).also { reopened[it] = t } else t
    }

    /** The types that [reopen] was given. What gets into the row later is not what the function performs. */
    private val reopened = java.util.IdentityHashMap<TFun, TFun>()

    private fun ifExpr(e: If, wanted: Ty, env: Env, at: Allowed) {
        check(e.cond, bool, env, at)
        if (e.otherwise == null) {
            check(e.then, unit, env, at)
            expect(unit, wanted, e.pos)
        } else {
            check(e.then, wanted, env, at)
            check(e.otherwise, wanted, env, at)
        }
    }

    /** There is a case for a [type] where something can fail with [errors]. */
    private fun takes(type: TCon, errors: Ty, pos: Pos) {
        // It may have type parameters, which the error says.
        flow()
        fun found() = errorsIn(errors)?.first?.let { ts -> same(type, ts) }
        found()?.let { unify(type, it) }
        whenKnown += {
            val same = found()
            // One for any gets each of them, and where the row just says any, one can ask for each.
            val others = if (isCon(type, "Invalid")) errorsIn(errors)?.first.orEmpty().filter { isCon(it, "Invalid") && (isAny(type) || isAny(it)) } else emptyList()
            if (same == null && others.isNotEmpty()) Unit
            else if (same == null) error(pos, "nothing here fails with ${if (isCon(type, "Invalid")) TypePrinter().show(type) else type.decl.name}" + if (errorsIn(errors) == null) "" else ", only with ${TypePrinter().show(errors)}", "take this case out")
            else if (!unify(type, same)) error(pos, "this is a case for ${TypePrinter().show(type)}, but the error is ${TypePrinter().show(same)}")
        }
    }

    /** While the patterns of a function with cases are checked. */
    private var errorCases = false

    /** The cases that come next are for `recover`. */
    private var mayMiss = false

    private fun match(e: Match, wanted: Ty, env: Env, at: Allowed) {
        val start = at.traced
        val subject = infer(e.subject, env, at)
        val ofErrors = (e.subject as? Name)?.name == "the error"
        val letsPass = mayMiss
        mayMiss = false
        val value = at.place?.since(start)
        val sound = errors.size
        for (arm in e.arms) {
            val inner = Env(env)
            errorCases = ofErrors
            pattern(arm.pattern, subject, inner, false, value)
            errorCases = false
            if (arm.guard != null) check(arm.guard, bool, inner, at)
            check(arm.body, wanted, inner, at)
        }
        if (errors.size > sound) return
        val seen = ArrayList<Pattern>()
        for (arm in e.arms) {
            if (!Exhaustive().useful(seen, arm.pattern)) error(arm.pattern.pos, "this case can never match")
            if (arm.guard == null) seen += arm.pattern
        }
        if (ofErrors) {
            if (!letsPass) whenKnown += {
                Exhaustive({ errorsIn(subject)?.first.orEmpty().mapNotNull { idOf(it) } }).missing(seen)?.let { error(e.pos, "the cases do not cover ${it.removePrefix("_: ")}, and only recover lets an error pass", "add a case for x: ${it.removePrefix("_: ")}, or end with _") }
            }
        } else if (e.arms.any { hasType(it.pattern) }) module.matches += e.pos to seen
        else Exhaustive().missing(seen)?.let { error(e.pos, "match does not cover $it", "add a case for $it") }
    }

    private fun hasType(p: Pattern): Boolean = when (p) {
        is TypePat -> true
        is TuplePat -> p.items.any(::hasType)
        is ListPat -> p.items.any(::hasType)
        is CtorPat -> p.args.any(::hasType)
        else -> false
    }

    private fun pattern(p: Pattern, t: Ty, env: Env, mutable: Boolean, value: Trace.Span?) {
        when (p) {
            is WildPat -> Unit
            is VarPat -> {
                env.bind(p.name, t, mutable, value)
                p.ty = t
            }
            is LitPat -> if (isCon(t, "Any")) p.onAny = true else expect(literal(p.value), t, p.pos)
            is TypePat -> {
                if (errorCases) {
                    val d = module.type(p.type)
                    val type = if (d == null) Var(false).also { error(p.pos, "unknown type '${p.type}'") } else convert(p.written!!, env.types, p.pos, true)
                    if (d != null) p.decl = d
                    p.id = (type as? TCon)?.let { idOf(it) }
                    if (type is TCon) takes(type, t, p.pos)
                    return pattern(p.inner, type, env, mutable, value)
                }
                val isOther = prune(t).let { it is TCon && !isCon(it, "RuleError") || it is TTuple || it is TFun }
                if (isOther) error(p.pos, "a case with a type is for a RuleError, but this is a value of type ${TypePrinter().show(t)}", Habits.TUPLE_TYPES.takeIf { p.inParams })
                else expect(con("RuleError", Var(false).also { p.of = it }), t, p.pos)
                val d = module.type(p.type)
                val type = if (d == null) Var(false) else TCon(d, d.typeParams.map { Var(isRowName(it)) })
                val why = if (d == null) "unknown type '${p.type}'" else if (d.typeParams.isEmpty()) noError(type) else "${p.type} is no type for an error, as it has type parameters"
                if (why != null) {
                    // One error for a place is enough, and the first says more.
                    if (!isOther || d == null) error(p.pos, why, Habits.PARAMS.takeIf { p.inParams && d != null })
                } else {
                    p.decl = d!!
                    module.cases += p
                }
                pattern(p.inner, type, env, mutable, value)
            }
            is TuplePat -> {
                val items = p.items.map { Var(false) }
                expect(t, TTuple(items), p.pos)
                p.items.zip(items) { i, it -> pattern(i, it, env, mutable, value) }
            }
            is ListPat -> {
                val item = Var(false)
                expect(t, con("List", item), p.pos)
                p.items.forEach { pattern(it, item, env, mutable, value) }
                p.rest?.let { pattern(it, t, env, mutable, value) }
            }
            is CtorPat -> {
                val s = ctors.getValue(p.ctor)
                val (type, _) = instantiate(s.vars, s.type)
                if (isCon(t, "Any")) {
                    p.onAny = true
                    if (s.vars.isNotEmpty()) error(p.pos, "${p.name} has type parameters, which cannot be tested on a value of type Any")
                } else expect(type.result, t, p.pos)
                p.args.zip(type.params) { a, pt -> pattern(a, pt, env, mutable, value) }
            }
        }
    }

    private fun block(b: Block, asked: Ty, outer: Env, around: Allowed) {
        val env = Env(outer)
        var at = around
        // What the block gives still has the labels of its own `var`s here, which are not for others to see.
        val wanted = if (b.stmts.any { it is Let && it.mutable } && any(asked) { it is Var }) fresh(asked, HashMap()) else asked
        b.stmts.forEachIndexed { i, s ->
            val last = i == b.stmts.size - 1
            when (s) {
                is ExprStmt -> if (last) check(s.expr, wanted, env, at) else infer(s.expr, env, at)
                is Let -> {
                    val t: Ty = s.type?.let { convert(it, env.types, s.pos, true) } ?: Var(false)
                    val start = at.traced
                    check(s.value, t, env, at)
                    pattern(s.pattern, t, env, s.mutable, at.place?.since(start))
                    if (s.mutable) at = around.with(env.labels) else (s.pattern as? VarPat)?.let { env.find(it.name)!!.constant = constant(s.value, env) }
                    if (s.pattern !is VarPat) Exhaustive().missing(listOf(s.pattern))?.let { error(s.pattern.pos, "this pattern does not match $it; use match") }
                }
                is Assign -> env.find(s.name)!!.let { v ->
                    captured(v, s.name, env, at, s.pos)
                    val start = at.traced
                    check(s.value, v.type, env, at)
                    at.place?.let { v.values += it.since(start) }
                }
            }
            if (last && s !is ExprStmt) expect(unit, wanted, s.pos)
        }
        if (b.stmts.isEmpty()) expect(unit, wanted, b.pos)
        if (env.labels.isEmpty()) return
        if (wanted !== asked) expect(widen(wanted, env.labels), asked, b.stmts.last().let { (it as? ExprStmt)?.expr?.pos ?: it.pos })
        later += { env.labels.forEach { stays(it, asked, outer, around) } }
    }

    /** Makes sure that no function that uses the `var` of [label] is left after its block without `Mutation` in its type. */
    private fun stays(label: VarLabel, result: Ty, outer: Env, around: Allowed) {
        // What the row itself has is only what this function does while the `var` is in view.
        val left = sequenceOf(result) + outer.kept() + labels(around.row).first.flatMap { it.args } + unsettled
        if (label.usedAt != null && left.any { t -> any(t) { it is RExt && it.key === label } }) error(
            label.usedAt!!, "a function that uses the var '${label.name}' gets out of the block of '${label.name}', to where its type does not have Mutation",
            "write the type first, as in val f: () -> Unit / {Mutation} = ...", mutation = true,
        )
        label.over = true
    }

    private fun captured(v: Local, name: String, env: Env, at: Allowed, pos: Pos) {
        if (v.label == null) return
        if (v.fiber < env.fiber) return error(pos, "var '$name' cannot be shared with another fiber or actor", "copy it to a val first")
        if (v.label in at.handled) return
        if (v.label.usedAt == null) v.label.usedAt = pos
        val row = RExt(v.label, emptyList(), REmpty)
        at.place?.let { it.items += Trace.Step("the var '$name' from outside", pos, v.label, row, at.handled, it.since(at.traced)) }
        perform(row, at, pos, "using the var '$name' from outside")
    }

    private fun operands(t: Ty, allowed: Set<String>, op: String, pos: Pos) {
        fun test(): Boolean = when (val p = prune(t)) {
            is Var -> false
            is TCon -> true.also { if (allowed.none { isCon(p, it) } && !isCon(p, "Nothing")) error(pos, "'$op' does not work on ${TypePrinter().show(p)}", "write xs.concat(ys), or xs.prepend(x) for one item".takeIf { op == "+" && isCon(p, "List") }) }
            else -> true.also { error(pos, "'$op' does not work on ${TypePrinter().show(p)}") }
        }
        if (!test()) later += { if (!test()) unify(t, int) }
    }

    /** The methods of lists that need more of the type of what they compare than a signature says: by name, which of their type parameters that is. */
    private fun compares(decl: Any, name: String, vars: List<Rigid>, map: Map<Rigid, Ty>, pos: Pos) {
        fun on(methods: Map<String, Int>) = methods.entries.firstOrNull { prelude.methods["List.${it.key}"] === decl }?.let { map.getValue(vars[it.value]) }
        on(SORTING)?.let { t ->
            later += {
                unordered(t)?.let { error(pos, "'$name' needs values that have an order, but ${TypePrinter().show(it)} has none", "use sortBy, with a function that gives an Int, Double, String, Duration, Date, Time or Instant, or a tuple of these") }
            }
        }
        on(MATCHING)?.let { t -> later += { if (any(t) { it is TFun }) error(pos, "functions cannot be compared") } }
    }

    /** What in [t] has no order, or null. */
    private fun unordered(t: Ty): Ty? = when (val p = prune(t)) {
        is Var -> null
        is TTuple -> p.items.firstNotNullOfOrNull(::unordered)
        else -> p.takeIf { ORDERED.none { isCon(p, it) } && !isCon(p, "Nothing") }
    }

    private fun binary(e: Binary, env: Env, at: Allowed): Ty = blaming({ braceInHead(e) }) { operation(e, env, at) }

    /** If there are errors in what [check] looks at and [why] has one, that is the reason for all of them. */
    private inline fun blaming(why: () -> KorvaiError?, check: () -> Ty): Ty {
        val before = errors.size
        val t = check()
        if (errors.size > before) why()?.let {
            while (errors.size > before) errors.removeLast()
            errors += it
        }
        return t
    }

    private fun operation(e: Binary, env: Env, at: Allowed): Ty {
        if (e.op == "&&" || e.op == "||") {
            check(e.left, bool, env, at)
            check(e.right, bool, env, at)
            return bool
        }
        val t = infer(e.left, env, at)
        val r = infer(e.right, env, at)
        if ((e.op == "/" || e.op == "%") && constant(e.right, env) == 0L) error(e.pos, "division by zero")
        val p = TypePrinter()
        if (isCon(t, "Duration") && (e.op == "*" || e.op == "/")) {
            if (!unify(r, int)) error(e.pos, "'${e.op}' takes a Duration and an Int, but found ${p.show(t)} and ${p.show(r)}", "for a number, divide d1.toMillis by d2.toMillis".takeIf { e.op == "/" && isCon(r, "Duration") })
            return t
        }
        if (isCon(t, "Instant") && (e.op == "+" || e.op == "-")) {
            val duration = con("Duration")
            if (e.op == "-" && !isCon(r, "Duration") && unify(r, t)) return duration
            if (!unify(r, duration)) error(e.pos, "'${e.op}' takes an Instant and a Duration${if (e.op == "-") " or another Instant" else ""}, but found ${p.show(t)} and ${p.show(r)}")
            return t
        }
        val message = "'${e.op}' needs both sides to have the same type, but found ${p.show(t)} and ${p.show(r)}"
        if (!unify(t, r)) {
            error(e.pos, message, when {
                isCon(t, "String") || isCon(r, "String") -> "convert one side; .toString() makes a String"
                e.op == "*" && isCon(t, "Int") && isCon(r, "Duration") -> "put the Duration first"
                e.op == "+" && isCon(t, "Duration") && isCon(r, "Instant") -> "put the Instant first"
                isCon(t, "Int") && isCon(r, "Double") || isCon(t, "Double") && isCon(r, "Int") -> "write .toDouble after the Int"
                else -> null
            })
            return if (e.op in setOf("+", "-", "*", "/", "%")) t else bool
        }
        return when (e.op) {
            "==", "!=" -> {
                later += { if (any(t) { it is TFun }) error(e.pos, "functions cannot be compared") }
                bool
            }
            "<", ">", "<=", ">=" -> bool.also { operands(t, ORDERED, e.op, e.pos) }
            "+" -> t.also { operands(t, setOf("Int", "Double", "String", "Duration"), "+", e.pos) }
            "-" -> t.also { operands(t, setOf("Int", "Double", "Duration"), "-", e.pos) }
            else -> t.also { operands(t, setOf("Int", "Double"), e.op, e.pos) }
        }
    }

    // ---- Calls ----

    /** Something callable. [params] is null when only its type is known, so names and defaults do not apply. */
    private class Callee(val name: String, val type: TFun, val params: List<Param>?, val decl: Any?, val selfType: Ty? = null, val vars: Map<Rigid, Ty>? = null, val passed: List<Described> = emptyList())

    private fun callee(target: Target, name: String, typeArgs: List<TypeExpr>?, env: Env, at: Allowed, pos: Pos): Pair<Ty?, Callee?> {
        fun known(vars: List<Rigid>, type: TFun, params: List<Param>?, decl: Any): Callee {
            // The row that is still being inferred stays out of it, as that would be tied to what is in this use.
            val isInferred = vars.isNotEmpty() && decl in circle
            val (t, map) = instantiate(vars, if (isInferred) TFun(type.params, type.result, Var(true)) else type)
            if (isInferred) recursive += Recursive(decl as FunDecl, map, t.row, pos)
            if (vars.isNotEmpty()) uses += Use(name, map, pos)
            compares(decl, name, vars, map, pos)
            // As long as its type is being worked out, its type parameters stand for themselves.
            val passed = (written[decl] ?: vars).filter { Constraint.JSON in it.has.orEmpty() }.map { v ->
                Described().also { d -> current.let { by -> later += { needsJson(d, name, v, map[v] ?: v, pos, by) } } }
            }
            if (typeArgs != null) {
                val wanted = vars.filter { !it.isRow }
                if (typeArgs.size != wanted.size && !(typeArgs.size == 1 && ERRORS.any { prelude.methods[it] === (target as? DeclTarget)?.decl })) error(pos, "$name takes ${wanted.size} type argument(s) but got ${typeArgs.size}")
                else wanted.zip(typeArgs) { v, a -> unify(map.getValue(v), convert(a, env.types, pos, true)) }
            }
            return Callee(name, t, params, decl, vars = map, passed = passed)
        }
        if (typeArgs != null && (target is LocalTarget || (target as? DeclTarget)?.decl is ValDecl)) error(pos, "'$name' is a value, so it takes no types", item(name, typeArgs))
        return when (target) {
            LocalTarget -> env.find(name)!!.let { captured(it, name, env, at, pos); it.type } to null
            is OpTarget -> ops.getValue(target.op).let { null to known(it.effectVars + it.vars, it.type, target.op.params, target.op) }
            is DeclTarget -> when (val d = target.decl) {
                is CtorDecl -> ctors.getValue(d).let { s ->
                    val c = known(s.vars, s.type, d.params, d)
                    if (d.params.isEmpty()) c.type.result to null else null to c
                }
                is FunDecl -> funs.getValue(d).let { null to known(it.vars, it.type, it.params, d) }
                else -> vals.getValue(d) to null
            }
        }
    }

    /** Whether the compiler can find out what [e] is. This is so simple that whoever writes it knows. */
    private fun isConstant(e: Expr): Boolean = when (e) {
        is Lit -> true
        is Unary -> isConstant(e.operand)
        is Binary -> isConstant(e.left) && isConstant(e.right)
        is ListExpr -> e.items.all(::isConstant)
        is TupleExpr -> e.items.all(::isConstant)
        // Without parentheses it is a built-in method, such as 5.seconds.
        is Select -> e.target?.let(::isConstant) == true && (JSON + ERRORS).none { it.endsWith(".${e.name}") }
        is Name -> ctorOf(e)?.params?.isEmpty() == true
        is Call -> ctorOf(e.fn)?.let { c ->
            val inOrder = e.args.count { it.name == null }
            e.args.all { isConstant(it.value) } && c.params.drop(inOrder).all { p -> e.args.any { it.name == p.name } || p.default?.let(::isConstant) == true }
        } == true
        else -> false
    }

    private fun ctorOf(e: Expr) = ((e as? Name)?.target as? DeclTarget)?.decl as? CtorDecl

    /** Makes [e] mean what checks the rules, if it is a constructor that has some. */
    private fun ruled(e: Name) {
        if (e.name[0] != '$') ctorOf(e)?.make?.let { e.target = DeclTarget(it) }
    }

    private fun callee(e: Name, env: Env, at: Allowed) = callee(e.target!!, e.name, e.typeArgs, env, at, e.pos).also { e.vars = it.second?.vars; e.passed = it.second?.passed.orEmpty() }
    private fun callee(e: Select, env: Env, at: Allowed) = callee(e.resolved!!, e.name, e.typeArgs, env, at, e.pos).also { e.vars = it.second?.vars; e.passed = it.second?.passed.orEmpty() }

    /** What to write for `m[Key]`, where a constructor looks like a type. */
    private fun item(name: String, of: List<TypeExpr>) =
        "for an item of a list or map, write $name.get(${(of.singleOrNull() as? NamedType)?.takeIf { it.args.isEmpty() }?.name ?: "..."}), which is an Option"

    /** The type of `value.name` if it is a record's field. */
    private fun field(e: Select, self: Ty): Ty? {
        val t = prune(self) as? TCon ?: return null
        val rec = t.decl.ctors.singleOrNull()?.takeIf { it.isRecord } ?: return null
        val i = rec.params.indexOfFirst { it.name == e.name }
        if (i < 0) return null
        if (e.typeArgs != null) error(e.pos, "'${e.name}' is a field, so it takes no types", item(e.name, e.typeArgs!!))
        e.member = FieldMember(i, rec)
        val s = ctors.getValue(rec)
        return subst(s.type.params[i], s.vars.zip(t.args).toMap())
    }

    /** How to call `copy` for a [record]. */
    private fun howToCopy(record: CtorDecl) = "call it with named values for the fields to change, as in copy(${record.params.firstOrNull()?.name ?: "name"} = ...)"

    /** The type of `value.copy(name = ...)` if the value is a record. */
    private fun copy(e: Call, f: Select, self: Ty, env: Env, at: Allowed, start: Int): Ty? {
        if (f.name != "copy") return null
        val t = prune(self) as? TCon ?: return null
        val rec = t.decl.ctors.singleOrNull()?.takeIf { it.isRecord } ?: return null
        val own = f.resolved?.let { "; to call the function 'copy' of this program, write copy(value, ...)" }.orEmpty()
        val fields = e.args.map { a -> rec.params.indexOfFirst { it.name == a.name } }
        val given = HashSet<Int>()
        if (e.args.isEmpty()) error(f.pos, "copy needs a field to change", howToCopy(rec) + own)
        if (f.typeArgs != null) error(f.pos, "copy takes no type arguments")
        e.args.zip(fields) { a, i ->
            if (a.name == null) error(a.value.pos, "copy needs the name of the field that this is for", howToCopy(rec) + own)
            else if (i < 0) error(a.value.pos, "${rec.name} has no field '${a.name}'", "its fields are ${rec.params.filter { it.name != HIDDEN }.joinToString { it.name }}$own")
            else if (!given.add(i)) error(a.value.pos, "'${a.name}' is given twice")
        }
        f.member = CopyMember(rec, fields.toIntArray())
        val s = ctors.getValue(rec)
        val vars = s.vars.zip(t.args).toMap()
        // As for a constructor, lambdas go last.
        for ((a, i) in e.args.zip(fields).sortedBy { it.first.value is Lambda }) {
            if (i < 0) infer(a.value, env, at) else check(a.value, subst(s.type.params[i], vars), env, if (a.value is Lambda) at.passing(at.catches, null, REmpty) else at)
        }
        rec.make?.let {
            val row = invalid(t)
            perform(row, at, f.pos, "copy")
            at.place?.let { p -> p.items += Trace.Step("copy", f.pos, it, row, at.handled, p.since(start)) }
        }
        return t
    }

    /** What `value.name` calls: a built-in method, or a function that takes the value first. */
    private fun method(e: Select, self: Ty, env: Env, at: Allowed, isCall: Boolean): Callee? {
        val t = prune(self)
        val method = (t as? TCon)?.takeIf { prelude.types[it.decl.name] === it.decl }?.let { module.method(it.decl.name, e.name) }
        val target = method?.let { DeclTarget(it) } ?: e.resolved?.takeIf { isCall } ?: module.method("Any", e.name)?.let { DeclTarget(it) }
        if (target == null) {
            val type = TypePrinter().show(t)
            if (t is Var) error(e.pos, "the type of this value is not known here, so '${e.name}' cannot be looked up", "write the type of the parameter or val")
            else error(
                e.pos, "$type has no field or method '${e.name}'",
                if (t is TTuple && Regex("_[0-9]+") matches e.name) Habits.TUPLE
                else if (e.name != "copy") Habits.METHODS[e.name]?.takeIf { (name, _) -> t is TCon && module.method(t.decl.name, name) != null }?.second
                else if (t !is TCon || t.decl.ctors.isEmpty()) null
                else if (t.decl.ctors[0].isRecord) howToCopy(t.decl.ctors[0])
                else "only a record can be copied with changes; match this, and make a new value",
            )
            return null
        }
        if (target === e.resolved) e.ambiguity?.let { error(e.pos, it) }
        e.member = FunMember(target)
        val (type, c) = callee(target, e.name, e.typeArgs, env, at, e.pos)
        e.vars = c?.vars
        e.passed = c?.passed.orEmpty()
        if (c != null && JSON.any { prelude.methods[it] === c.decl }) {
            val by = current
            later += {
                module.uses.getValue(by) += shape(e, c.vars!!.values.first(), by)
            }
        }
        if (c != null && ERRORS.any { prelude.methods[it] === c.decl }) later += { errorType(e, c.vars!!.values.first(), c.vars.values.last()) }
        if (c != null) return Callee(c.name, c.type, c.params, c.decl, self)
        return (prune(type!!) as? TFun)?.let { Callee(e.name, it, null, null, self) }
            ?: null.also { error(e.pos, "'${e.name}' is not a function") }
    }

    /** Says which type of errors the method [e] is for, which is [t]. */
    private fun errorType(e: Select, t: Ty, of: Ty) {
        val p = prune(t)
        if (p is Var) return error(e.pos, "${e.name} needs a type that is known here", "write it, as in ${e.name}[EmailError]")
        val why = noError(p)
        if (why != null) return error(e.pos, why)
        val d = (p as TCon).decl
        e.shape = d.id
        if (prelude.types[d.name] !== d) module.asked += Module.Asked(d, e.name, e.pos, of)
    }

    /**
     * The types of errors that a [t] can have: those of its own rules, of what is in it, and what Korvai gives itself. Null for `Any`, which
     * can be whatever there is. All modules have to be checked.
     */
    fun errorsOf(t: Ty): List<Any>? {
        val start = prune(t)
        if (isCon(start, "Any") || start is Var) return null
        val seen = LinkedHashSet<TypeDecl>()
        val found = LinkedHashSet<Any>()
        fun visit(t: Ty) {
            when (val p = prune(t)) {
                is TCon -> {
                    p.args.forEach(::visit)
                    if (seen.add(p.decl)) for (c in p.decl.ctors) {
                        c.errors.firstNotNullOfOrNull { it.first }?.let { e -> (e.ty?.let(::prune) as? TCon)?.let { found += it.decl } }
                        fields(c).forEach(::visit)
                    }
                }
                is TTuple -> p.items.forEach(::visit)
                else -> Unit
            }
        }
        visit(start)
        val own = prelude.types.getValue("BuiltinError")
        // What a type parameter stands for can have others.
        return (found - own).toList() + own + if (any(start) { it is Rigid }) listOf(Exhaustive.Other) else emptyList()
    }

    /** Why a value of type [t] cannot be an error in an `Invalid`, or null. */
    private fun noError(t: Ty): String? {
        val shown = TypePrinter().show(t)
        return when {
            t !is TCon || t.decl.ctors.isEmpty() -> "$shown is no type for an error"
            t.args.isNotEmpty() -> "$shown is no type for an error, as it has type parameters"
            t.decl.pos.file == Natives.PRELUDE && t.decl.name != "BuiltinError" -> "$shown is no type for an error, as it is Korvai's own; put it into a type of the program"
            else -> unsendable(t)?.let { "$shown is no type for an error: it contains ${it.substringAfter("it contains ")}" }
        }
    }

    /** All rules of [c] have to give errors of one type, so that a `match` on that covers all that can be wrong with a [c]. */
    private fun errorsOf(c: CtorDecl) {
        val (first, at) = c.errors.firstOrNull { it.first != null } ?: return
        val type = prune(first!!.ty!!)
        if (type is Var) return
        val shown = TypePrinter().show(type)
        noError(type)?.let { return error(at, it, "declare a type for the errors of ${c.name}, or leave out the else: then the error is the rule itself") }
        for ((e, pos) in c.errors) when {
            e == null -> error(pos, "this rule of ${c.name} needs an else that gives $shown too, as another one has it")
            prune(e.ty!!).let { it is TCon && it.decl !== (type as TCon).decl } ->
                error(pos, "this gives ${TypePrinter().show(prune(e.ty!!))}, but another rule of ${c.name} gives $shown", "use one type for all errors of ${c.name}")
        }
        val d = (type as TCon).decl
        if (c.isPub && !d.isPub) error(at, "${c.name} is pub, but its errors are of the private type $shown, which a match elsewhere cannot name", "make $shown pub")
        module.given.putIfAbsent(d, "which ${c.name} gives (${c.pos.file}:${c.pos.line})")
    }

    /** Fills in [to] for a [t], of which [text] is the [shape]. */
    private fun describe(to: Described, t: Ty, shape: JsonShape, text: String, by: Decl) {
        to.checks = shape.checks
        to.gaps = shape.gaps.map { Described.variable(it.name) }
        val own = written[by] ?: funs[by]?.vars.orEmpty()
        shape.gaps.firstOrNull { it !in own }?.let { lacking.putIfAbsent(by, it) }
        to.text = text
        if (!to.isPassedOn) lastly += { (idOf(con("Invalid", t)) as InvalidId).let { if (to.gaps.isEmpty()) to.text = text + OF + it.name else to.name = it.pieces(shape.gaps) } }
    }

    /** The type parameters that the functions in [inferGroup] write. */
    private var written = emptyMap<Decl, List<Rigid>>()

    /** The functions that use JSON of a type parameter which is not theirs, but that of another one that they call and that calls them. */
    private val lacking = HashMap<Decl, Rigid>()

    /** For a use of the function [name] in [by], whose type parameter [v] says that it has JSON, and is a [t] here. Fills in [to]. */
    private fun needsJson(to: Described, name: String, v: Rigid, t: Ty, pos: Pos, by: Decl) {
        val shape = JsonShape(prelude, ::fields) { ctors.getValue(it).vars }
        try {
            describe(to, t, shape, shape.of(t), by)
            module.uses.getValue(by) += shape.checks
        } catch (p: JsonShape.Problem) {
            val type = prune(t)
            val example = "write it, as in $name[${if (v.name == "Order") "Item" else "Order"}](...)"
            if (type is Var) error(pos, "$name needs a type that is known here for its ${v.name}", example)
            else error(pos, "$name needs JSON for its ${v.name}, but ${if (type is Rigid) p.what.replaceFirst(", which", "") else "${TypePrinter().show(type)} has none: it is or contains ${p.what}"}", if (any(type) { it is Var }) example else p.fix)
        }
    }

    /** Says which JSON the method [e] is for, which it reads as a [t], or makes of one. Gives the checks that [by] uses for that. */
    private fun shape(e: Select, t: Ty, by: Decl): List<FunDecl> {
        try {
            val shape = JsonShape(prelude, ::fields) { ctors.getValue(it).vars }
            val text = if (e.name == "toRecord") shape.ofTexts(t) else shape.of(t)
            if (shape.gaps.isNotEmpty()) {
                e.passed = listOf(Described().also { describe(it, t, shape, text, by) })
                return shape.checks
            }
            e.shape = text
            if (e.name != "toJson") lastly += { e.shape = text + OF + (idOf(con("Invalid", t)) as InvalidId).name }
            if (e.name != "toJson") e.checks = shape.checks
        } catch (p: JsonShape.Problem) {
            val type = prune(t)
            val message = when (type) {
                is Var -> "${e.name} needs a type that is known here"
                is Rigid -> "${e.name} needs a type that is known here, but it has ${p.what}"
                else -> if (e.name == "toRecord") "${TypePrinter().show(t)} cannot be made from texts: it is or contains ${p.what}"
                else "${TypePrinter().show(t)} has no JSON: it is or contains ${p.what}"
            }
            error(e.pos, message, when {
                type is Var && e.name == "toRecord" -> "write the type, as in toRecord[Order]()"
                type is Var && e.name == "toJson" -> "write the type of this value, or [A: Json] and x: A if it can be any that has JSON"
                else -> p.fix
            })
        }
        return e.checks
    }

    /** The value of [e] if it is a number or text that is known here, maybe under a name. */
    private fun constant(e: Expr, env: Env): Any? = when (e) {
        is Lit -> e.value
        is Unary -> if (e.op == "-") (constant(e.operand, env) as? Long)?.let { -it } else null
        is Name -> if (e.target == LocalTarget) env.find(e.name)?.constant else ((e.target as? DeclTarget)?.decl as? ValDecl)?.let { d ->
            // Null while it is looked for, as vals can go round in a circle.
            if (d !in constants) {
                constants[d] = null
                constants[d] = d.value?.let { constant(it, Env(null)) }
            }
            constants[d]
        }
        else -> null
    }
    private val constants = HashMap<ValDecl, Any?>()

    /** Finds mistakes in a pattern, time zone or exit code that is known where [method] is called by [e]. */
    private fun known(e: Call, method: Any?, env: Env) {
        if (method === prelude.values["exit"]) {
            val code = e.args.firstOrNull { it.name == "code" } ?: e.args.getOrNull(1)?.takeIf { it.name == null } ?: return
            (constant(code.value, env) as? Long)?.let { if (it !in 0..255) error(code.value.pos, "an exit code is from 0 to 255, but this is $it") }
            return
        }
        val name = KNOWN.keys.firstOrNull { prelude.methods[it] === method } ?: return
        val parameter = KNOWN.getValue(name)
        val text = (e.args.firstOrNull { it.name == parameter } ?: e.args.lastOrNull { it.name == null })?.value ?: return
        val value = constant(text, env) as? String ?: return
        try {
            when {
                parameter == "zone" -> if (Dates.zone(value) == null) error(text.pos, Dates.noZone(value), "write one such as \"Europe/Paris\" or \"UTC\"")
                name == "String.matches" -> TextPattern.of(value)
                else -> DatePattern.of(value, name == "String.toDate")
            }
        } catch (p: BadPattern) {
            error(text.pos, "this pattern makes no sense: ${p.message}")
        }
    }

    /** Views a value of type [t] as a function, giving it a function type if nothing is known about it. */
    private fun calleeOf(t: Ty, name: String, args: List<Arg>, pos: Pos, decl: Any?): Callee? = when (val p = prune(t)) {
        is TFun -> Callee(name, p, null, decl)
        is Var -> TFun(args.map { Var(false) }, Var(false), Var(true)).let { bind(p, it); Callee(name, it, null, decl) }
        else -> null.also { error(pos, "${TypePrinter().show(p)} is not a function") }
    }

    private fun call(e: Call, env: Env, at: Allowed): Ty {
        val f = e.fn
        val start = at.traced
        if (f is Name && ctorOf(f)?.make != null) if (isConstant(e)) module.constants += e else ruled(f)
        if (f is Name && f.target == LocalTarget) used(f, f.target, env, at)
        var c = when {
            f is Select && f.target != null -> receiver(f.target!!, env, at).let { self ->
                val field = field(f, self)
                if (field == null) copy(e, f, self, env, at, start)?.let { return it }
                if (field != null) calleeOf(field, f.name, e.args, f.pos, null) else method(f, self, env, at, isCall = true)
            }
            f is Name || f is Select -> {
                val (type, known) = if (f is Name) callee(f, env, at) else callee(f as Select, env, at)
                known ?: calleeOf(type!!, (f as? Name)?.name ?: "this function", e.args, e.pos, null)
            }
            else -> calleeOf(infer(f, env, at), "this function", e.args, e.pos, null)
        }
        if (c == null) {
            e.args.forEach { infer(it.value, env, at) }
            return Var(false)
        }
        known(e, c.decl, env)
        // A function can be called from a scope. These two are not, and what they pass to others is a function.
        prelude.effects["Fiber"]?.let { fiber ->
            if (c!!.decl === fiber.op("fork") && fiber !in at.handled && (at.owner == "'main'" || at.owner == "a test"))
                error(e.pos, "fork can only be used inside a scope, which waits for the fiber", "write scope { ... } around it and what uses it")
        }
        if (c.decl === prelude.values["entry"] && denied.isNotEmpty()) {
            val (body, mailbox) = c.type.params
            val row = without(denied, (body as TFun).row)
            entryRow = row
            entryDenied = denied
            c = Callee(c.name, TFun(listOf(TFun(body.params, body.result, row), mailbox), c.type.result, c.type.row), c.params, c.decl)
        }
        if (c.decl === liveRun) {
            val (self, body) = c.type.params
            val given = labels((body as TFun).row).first.map { it.key }.toSet()
            entryDenied = denied.filterTo(HashSet()) { it in given }
            if (entryDenied.isNotEmpty()) {
                val row = without(entryDenied, body.row)
                entryRow = row
                c = Callee(c.name, TFun(listOf(self, TFun(body.params, body.result, row)), c.type.result, c.type.row), c.params, c.decl, c.selfType)
            }
        }
        // The type that the val is given says what the parameter of the body is.
        if (c.decl === prelude.values["entry"]) valBeingChecked?.takeIf { it.value === e }?.let { unify(c.type.result, vals.getValue(it)) }
        val result = finishCall(c, e.args, env, at, e.pos, start, e, (f as? Select)?.target) { slots ->
            val offset = if (c.selfType != null) 1 else 0
            val total = c.type.params.size - offset
            if (slots.size != total || slots.withIndex().any { (i, s) -> i != s.second - offset }) e.slots = IntArray(slots.size) { slots[it].second - offset }
        }
        if (c.decl === ctorOf(e.fn) && isCon(c.type.result, "Invalid")) later += {
            val id = idOf(prune(c.type.result) as TCon) as? InvalidId
            // Otherwise it is not called right, which there is an error about.
            if (id?.isKnown != true) { if (e.args.size == 1) error(e.pos, "Invalid needs a type that is known here", "write it, as in val e: Invalid[Order] = Invalid(problems)") }
            else lastly += { e.instead = Call(e.fn, e.args + Arg(null, Lit(id.name, e.pos).also { it.ty = con("String") }), e.pos).also { it.ty = e.ty } }
        }
        recovered?.takeIf { c.decl === prelude.values["recover"] }?.let {
            recovered = null
            e.instead = recover(e, it, c.type)
        }
        if (c.decl === prelude.values["serve"]) later += {
            // One request that goes wrong would end the server for all others.
            labels((prune(c.type.params[1]) as TFun).row).first.firstOrNull { it.key === fail }?.let { l ->
                val p = TypePrinter()
                val open = errorsIn(l.args[0])?.first
                if (open?.isEmpty() != true) error(
                    e.pos, "the function that answers can still fail with ${open?.joinToString(" | ", transform = p::show) ?: p.show(l.args[0])}, which would end the server",
                    "recover from it in there, and give a response",
                )
            }
        }
        if (c.decl === liveRun) at.place?.let { trace?.runs?.add(e.pos to it.since(start)) }
        if (f is Name && c.decl === prelude.values["actorName"]) later += { (prune(result) as? TCon)?.let { messageStructure(it.args[0], f) } }
        if (f is Name && c.decl === prelude.values["entry"]) (prune(result) as? TCon)?.let { entry(e, f, it) }
        return result
    }

    private fun finishCall(
        c: Callee, args: List<Arg>, env: Env, at: Allowed, pos: Pos, start: Int, site: Expr? = null, receiver: Expr? = null, arranged: (List<Pair<Expr, Int>>) -> Unit = {},
    ): Ty {
        val slots = arrange(c, args, pos) ?: return Var(false).also { args.forEach { infer(it.value, env, at) } }
        arranged(slots)
        if (c.selfType != null) {
            expect(c.selfType, c.type.params[0], pos)
            if (receiver is Lambda) receivers.remove(receiver)?.let { b ->
                b.effects = barrier(c, 0, receiver)?.effects.orEmpty()
                val row = (prune(c.selfType) as TFun).row
                whenKnown += {
                    receiving -= labels(row).second
                    val others = labels(row).first.filter { it.key !in b.effects }
                    handledHere -= others.toSet()
                    for (l in others) if (l.key === fail) closeErrors(l.args[0])
                    limitAll(others, others)
                }
            }
            else if (receiver != null) coerced(receiver, c.selfType, c.type.params[0], at.passing(at.passedOn, barrier(c, 0, receiver)?.also { it.at = pos.takeIf { _ -> c.decl === prelude.values["recover"] } }, c.type.row))
        }
        val op = c.decl as? OpDecl
        val startsFiber = op != null && (op === prelude.effects["Fiber"]?.op("fork") || op === prelude.effects["Actors"]?.op("spawn"))
        val inner = if (startsFiber) Env(env, fiber = env.fiber + 1) else env
        // Lambdas go last, when the other arguments have settled the types of their parameters.
        // And after them those that take the errors of others.
        val failing = c.vars?.values?.filter { v -> c.type.params.any { p -> (prune(p) as? TFun)?.let { f -> labels(f.row).first.any { it.key === fail && it.args[0] === v } } == true } }.orEmpty()
        handled += failing
        fun takesErrors(i: Int) = (prune(c.type.params[i]) as? TFun)?.params?.any { p -> failing.any { it === p } } == true
        var catcher: Catcher? = null
        for ((arg, i) in slots.sortedBy { if (it.first !is Lambda) 0 else if (takesErrors(it.second)) 2 else 1 }) {
            if (arg is Lambda && c.decl === prelude.values["recover"] && takesErrors(i)) {
                handler(arg, c.type.params[i] as TFun, failing[0], inner, at, pos, site, (prune(c.type.params[0]) as TFun).row.takeIf { site is Call && isWith(site) })
                catcher?.taken = recovered
            }
            else {
                if (arg !is Lambda && takesErrors(i)) failing.forEach(::closeErrors)
                if (arg is Lambda) {
                    val around = catches(c.decl, i, at)
                    if (c.decl === prelude.values["recover"]) catcher = around.lastOrNull()
                    if (!takesErrors(i) || !missesSome(arg, failing[0], env)) check(arg, if (takesErrors(i)) forAny(arg, c.type.params[i], failing[0], env) else c.type.params[i], inner, at.passing(around, barrier(c, i, arg)?.also { it.at = pos.takeIf { _ -> c.decl === prelude.values["recover"] } }, c.type.row))
                }
                else check(arg, c.type.params[i], env, at.passing(at.passedOn, barrier(c, i, arg)?.also { it.at = pos.takeIf { _ -> c.decl === prelude.values["recover"] } }, c.type.row))
            }
        }
        for (v in failing) if (any(c.type.result) { it === prune(v) }) {
            closeErrors(v)
            if (prune(v) is Errors) error(pos, "the result of ${c.name} has the type of the error, which can be ${TypePrinter().show(v)}", "handle all but one of them first")
        }

        val what = op?.let { "${it.effect.name}.${it.name}" } ?: if (site is Call && isWith(site)) "handle" else c.name
        resuming = what == "resume" && c.decl == null
        perform(c.type.row, at, pos, what)
        resuming = false
        if (site != null && c.decl !is CtorDecl && !(what == "resume" && c.decl == null)) called(site, c.type.row, at)
        // What `resume` performs is what is around its handler, and is noted there.
        if (what != "resume" || c.decl != null) at.place?.let { it.items += Trace.Step(what, pos, c.decl, c.type.row, at.handled, it.since(start)) }
        if (op != null && op.name == "fork" && startsFiber) {
            val body = prune(c.type.params[0]) as TFun
            if (labels(body.row).first.any { it.key === prelude.effects["Actor"] })
                error(pos, "a forked fiber cannot use the actor's mailbox", "receive in the actor's own body and pass the message on")
            else forked += body.row
            if (at.catches.isNotEmpty()) whenKnown += {
                val own = labels(body.row).first.firstOrNull { it.key === fail }?.args?.get(0)
                // Those with cases for other types let it pass, so it can go to the scope.
                fun Catcher.gets() = taken?.let { ts -> errorsIn(own!!)?.first?.any { t -> val id = idOf(t); id != null && ts.any { covers(it, id) || covers(id, it) } } } != false
                if (own != null && at.catches.any { it.gets() }) error(pos, "a failure of this fiber goes to its scope, past the handler for Fail that is around the fork", "handle the error inside the fork, or put a scope inside the handler")
            }
        }
        if (c.decl === prelude.values["race"]) {
            if (labels(c.type.row).first.any { it.key === prelude.effects["Actor"] })
                error(pos, "the functions of a race cannot use the actor's mailbox", "use timeout, whose body can receive, or receive in the actor's own body")
            else forked += c.type.row
        }
        val result = prune(c.type.result)
        if (op != null && (op.name == "spawn" && startsFiber || op === self) || c.decl === prelude.values["childKey"])
            later += { checkSendable((result as TCon).args[0], pos) }
        if (c.decl === prelude.values["scope"] || c.decl === prelude.values["race"] || c.decl === prelude.values["timeout"])
            later += { if (any(result) { isCon(it, "Task") }) error(pos, "a Task cannot leave the scope that created it", "join it inside the scope, or end the scope with () if the result is not needed") }
        return if (isCon(result, "Nothing")) Var(false) else result
    }

    /** The handler of [errors] does not get what a function that was passed to this one fails with, unless that is one of the [types]. Gives an `Invalid` that has to be known. */
    private fun onlyFor(errors: Ty, types: List<TCon>): Any? {
        val only = types.filter { t -> if (isCon(t, "Invalid")) any(t.args[0]) { it is TCon && it.args.isNotEmpty() && prelude.types[it.decl.name] !== it.decl } else t.args.isNotEmpty() }.mapNotNullTo(HashSet()) { idOf(it) }
        for (ls in limits.values) {
            val own = ls.filter { it.effect === fail && it.args[0] === errors }
            ls -= own.toSet()
            if (only.isNotEmpty()) ls += own.map { Limit(it.effect, it.args, only) }
        }
        for (s in shadowed.toList()) {
            val (own, others) = s.by.partition { it.key === fail && it.args[0] === errors }
            if (own.isEmpty()) continue
            shadowed -= s
            if (others.isNotEmpty()) shadowed += Shadowed(s.tail, others, null, s.report)
            if (only.isNotEmpty()) shadowed += Shadowed(s.tail, own, only, s.report)
        }
        return only.firstOrNull { it is InvalidId }
    }

    /** Whether [e] is a part of a `handle` that takes an error, which the parser makes a call. */
    private fun isWith(e: Call) = (e.fn as? Name)?.name == "\$recover"

    /** Checks [e], which gets the [errors] of the body of a `recover`. Those that it has no case for go on. */
    private fun handler(e: Lambda, type: TFun, errors: Ty, env: Env, at: Allowed, pos: Pos, site: Expr?, body: Ty?) {
        recovered = null
        val arms = if (e.cases) (e.body as Match).arms.map { it.pattern } else emptyList()
        val one = if (e.cases) null else e.params.singleOrNull()?.type?.let { convert(it, env.types, e.params[0].pos, true) }?.takeIf { it is TCon && errorsIn(it) != null } as TCon?
        if (!e.cases && one == null) return check(e, type, env, at)
        var taken: Set<Any>? = null
        if (arms.all { it is TypePat }) {
            val types = if (one != null) listOf(one) else arms.mapNotNull { p -> (p as TypePat).takeIf { module.type(it.type) != null }?.let { convert(it.written!!, env.types, it.pos, true) as? TCon } }
            taken = types.mapNotNullTo(HashSet()) { idOf(it) }
            types.firstOrNull { (idOf(it) as? InvalidId)?.isKnown == false }?.let { error(pos, "no error says that it is an ${TypePrinter().show(it)}, as that can be of anything", "write a case for Invalid[Any], or handle it where the type is known") }
            onlyFor(errors, types)?.let { id ->
                whenKnown += { if (errorsIn(errors)?.first.orEmpty().any(::isAny)) error(pos, "an Invalid[Any] in here can be one of any ${(id as InvalidId).text.removeSurrounding("Invalid[", "]").substringBefore('[')}, as only the compiler knows what is in brackets after that", "write a case for Invalid[Any], or write in the row below what fails there") }
            }
            passing += Passing(errors, taken) { t ->
                if (site != null) letPass.getOrPut(site) { ArrayList() } += t
                perform(RExt(fail!!, listOf(t), REmpty), at, pos, (if (site is Call && isWith(site)) "this with, which does not take " else "this recover, which has no case for ") + (if (isCon(t, "Invalid")) TypePrinter().show(t) else t.decl.name) + ",")
            }
        }
        mayMiss = true
        if (one == null) check(e, type, env, at) else {
            val t = prune(errors)
            if (t !is Var) takes(one, errors, e.params[0].pos)
            // Nothing in it can fail, and nothing is left that could turn out to.
            else if (body != null && flows.none { prune(it.into) === t } && labels(body).first.none { it.key is Rigid }) labels(body).second.let { if (it is REmpty || it is Var && it.open) error(e.params[0].pos, "nothing here fails with ${TypePrinter().show(one)}", "take this case out") }
            check(e, TFun(listOf(one), type.result, type.row), env, at)
        }
        mayMiss = false
        if (taken != null) recovered = taken
    }

    /** The [type] that [e] has to have, which gets the [errors]: each `Invalid` can be passed to a function for `Invalid[Any]`. */
    private fun forAny(e: Lambda, type: Ty, errors: Ty, env: Env): Ty {
        val own = (e.params.singleOrNull()?.type as? NamedType)?.takeIf { module.type(it.name) === prelude.types["Invalid"] }?.let { convert(it, env.types, e.pos, true) as? TCon }
        if (own == null || !isAny(own)) return type
        takes(own, errors, e.params[0].pos)
        return (prune(type) as TFun).let { TFun(listOf(own), it.result, it.row) }
    }

    /** Whether [e], which has to take all of the [errors], just has a case for one of several. */
    private fun missesSome(e: Lambda, errors: Ty, env: Env): Boolean {
        val written = e.params.singleOrNull()?.type as? NamedType ?: return false
        flow()
        val all = errorsIn(errors)?.first?.takeIf { it.size > 1 } ?: return false
        val own = (convert(written, env.types, e.pos, true) as? TCon)?.let { idOf(it) }
        val missing = (all.firstOrNull { own == null || !covers(own, idOf(it)!!) } ?: return false).let { if (isCon(it, "Invalid")) TypePrinter().show(it) else it.decl.name }
        error(e.pos, "the cases do not cover $missing, and only recover lets an error pass", "add a case for x: $missing, or end with _")
        return true
    }

    /** The types that the `recover` whose handler was just checked takes, if those are not all. */
    private var recovered: Set<Any>? = null

    /** `{ val body = ...; val handler = ...; handle body() with Fail { fail(error) -> handler(error) } }`, for the types in [taken]. */
    private fun recover(e: Call, taken: Set<Any>, type: TFun): Expr {
        val names = listOf("the body", "the handler")
        fun name(s: String, t: Ty) = Name(s, e.pos).also { it.target = LocalTarget; it.ty = t }
        fun let(i: Int, value: Expr) = Let(VarPat(names[i], value.pos).also { it.ty = type.params[i] }, false, null, value, value.pos)
        val self = (e.fn as? Select)?.target
        val offset = if (self == null) 0 else 1
        val lets = listOfNotNull(self?.let { let(0, it) }) + e.args.mapIndexed { i, a -> let((e.slots?.get(i) ?: i) + offset, a.value) }
        val handler = type.params[1] as TFun
        val error = Var(false)
        fun call(f: Int, vararg args: Expr) = Call(name(names[f], type.params[f]), args.map { Arg(null, it) }, e.pos).also { it.ty = type.result }
        val handle = Handle(call(0), "Fail", emptyList(), listOf(Clause("fail", listOf("error"), call(1, name("error", error)), e.pos)), null, e.pos)
        handle.decl = fail!!
        lastly += { handle.only = taken.map(::runtimeId).sorted().joinToString("|") }
        handle.ty = handler.result
        return Block(lets + ExprStmt(handle), e.pos).also { it.ty = type.result }
    }

    private val fail get() = prelude.effects["Fail"]

    /** The handlers for `Fail` that a function passed to [d] as its parameter number [i] runs in, and that are inside the scope of its fibers. */
    private fun catches(d: Any?, i: Int, at: Allowed): List<Catcher> {
        val type = if (d is FunDecl) funs.getValue(d).type else return if (d is OpDecl) emptyList() else at.catches
        val inside = labels((prune(type.params[i]) as? TFun ?: return at.catches).row).first
        val error = inside.firstOrNull { it.key === fail }
        return when {
            // Such as scope: the fibers are its own.
            inside.any { it.key === prelude.effects["Fiber"] || it.key === prelude.effects["Actor"] } -> emptyList()
            error == null -> at.catches
            d.body == null -> emptyList()
            labels(type.row).first.none { it.key === fail && prune(it.args[0]) === prune(error.args[0]) } ->
                at.catches + Catcher().also { if (namesErrors(error)) it.taken = idsOf(error.args[0]) }
            else -> at.catches
        }
    }

    /** Pairs each argument with the parameter it is for, or reports why it cannot. */
    private fun arrange(c: Callee, args: List<Arg>, pos: Pos): List<Pair<Expr, Int>>? {
        val n = c.type.params.size - (c.params?.count { it.name == HIDDEN } ?: 0)
        val offset = if (c.selfType != null) 1 else 0
        val given = BooleanArray(n)
        if (offset == 1 && n == 0) return null.also { error(pos, "${c.name} takes no arguments, so it cannot be called on a value", "write ${c.name}()") }
        if (offset == 1) given[0] = true
        val out = ArrayList<Pair<Expr, Int>>()
        args.forEachIndexed { i, a ->
            // One without a name is for the first parameter that is left, so that a lambda can come after named arguments.
            val at = if (a.name == null) given.indexOf(false).let { if (it < 0) n else it } else c.params?.indexOfFirst { it.name == a.name } ?: -1
            if (at < 0) return null.also { error(a.value.pos, "${c.name} has no parameter '${a.name}'") }
            if (at >= n) return null.also { error(pos, "${c.name} takes ${n - offset} argument(s) but got ${args.size}") }
            if (given[at]) return null.also { error(a.value.pos, "'${a.name ?: c.params?.get(at)?.name}' is given twice") }
            given[at] = true
            out += a.value to at
        }
        val missing = (0 until n).filter { !given[it] && c.params?.get(it)?.default == null }
        if (missing.isEmpty()) return out
        val names = missing.map { i -> c.params?.get(i)?.let { "'${it.name}'" } }
        error(pos, if (names.any { it == null }) "${c.name} takes ${n - offset} argument(s) but got ${args.size}" else "${c.name} is missing ${names.joinToString()}")
        return null
    }

    // ---- Handlers ----

    /** Of what the body of [e] fails with, which is in [errors], it gets those of the types in [taken]. */
    private fun takeOnly(e: Handle, taken: Ty, errors: Ty, at: Allowed) {
        flow()
        val own = errorsIn(taken)!!.first
        for (x in own) errorsIn(errors)?.let { (ts, _) -> same(x, ts) }?.let { if (!unify(x, it)) error(e.pos, "this is a handler for ${TypePrinter().show(x)}, but the error is ${TypePrinter().show(it)}") }
        val ids = idsOf(taken)!!
        onlyFor(errors, own)
        passing += Passing(errors, ids) { t -> perform(RExt(fail!!, listOf(t), REmpty), at, e.pos, "this handler for ${TypePrinter().show(taken)}, which lets ${TypePrinter().show(t)} pass,") }
        only[errors] = own
        lastly += { e.only = ids.map(::runtimeId).sorted().joinToString("|") }
    }

    private fun runtimeId(id: Any) = (id as? TypeDecl)?.id ?: (id as InvalidId).id

    private fun handle(e: Handle, env: Env, at: Allowed): Ty {
        val d = e.decl
        // `with Fail[A]` takes only that, as `with x: A` does.
        val taken = if (d === fail && e.effectArgs.isNotEmpty()) args(d.name, d.typeParams, e.effectArgs, env.types, e.pos, true)[0].takeIf { idsOf(it) != null } else null
        val effectArgs = if (taken != null) listOf(Var(false)) else if (e.effectArgs.isEmpty()) d.typeParams.map { Var(isRowName(it)) } else args(d.name, d.typeParams, e.effectArgs, env.types, e.pos, true)
        if (d === fail) handled += effectArgs
        val row = RExt(d, effectArgs, at.row)
        val barrier = Barrier(setOf(d), e).also { it.at = e.pos }
        begin(barrier, row)
        val bodyType = infer(e.body, env, Allowed(row, at.owner, at.denied - d, at.place, at.handled + d, if (d === fail) at.catches + Catcher() else at.catches, said = at.said, inside = at.inside + barrier))
        val result: Ty = if (e.returnClause == null) bodyType else Var(false)
        if (taken != null) takeOnly(e, taken, effectArgs[0], at)
        for (c in e.clauses) {
            val sig = ops.getValue(d.op(c.op)!!)
            // Each call has types of its own for the operation's parameters, so nothing of such a type can be kept for another.
            val vars = sig.vars.associateWith { Rigid(it.name, it.isRow, it) }
            val type = subst(sig.type, sig.effectVars.zip(taken?.let(::listOf) ?: effectArgs).toMap() + vars.mapValues { it.value.asType() }) as TFun
            if (vars.isNotEmpty()) later += {
                val left = (env.types() + result + effectArgs + at.row).firstNotNullOfOrNull { t ->
                    vars.values.firstOrNull { v -> any(t) { it === v || it is RExt && it.key === v } }
                }
                if (left != null) error(c.pos, "a value of type ${left.name} cannot leave the clause for '${c.op}': each call of ${c.op} can have another type for it")
            }
            val inner = Env(env)
            c.params.zip(type.params) { p, t -> inner.bind(p, if (d === fail) single(p, t, c.pos) ?: Var(false) else t, false) }
            inner.bind("resume", TFun(listOf(type.result), result, at.row), false)
            check(c.body, result, inner, at)
        }
        e.returnClause?.let { r ->
            val inner = Env(env)
            inner.bind(r.params[0], bodyType, false)
            check(r.body, result, inner, at)
        }
        return result
    }

    private companion object {
        /** The effects for which there is something in the runtime, and no handler. */
        val NO_HANDLERS = setOf("Fiber", "Actor", "Actors", "Supervision", "Mutation", "Gen", "HttpServer")

        /** The methods that read or make JSON. Each has one type parameter, which says for what. */
        val JSON = listOf("String.parseJson", "Json.to", "Any.toJson", "HttpResponse.json", "HttpRequest.json", "Map.toRecord")

        /** The methods whose first type parameter is a type of errors. */
        val ERRORS = listOf("RuleError.to", "Invalid.errors")

        /** Those that have a method `any`. */
        val WITH_ANY = listOf("Invalid", "Problem")

        /** The methods whose last parameter, which is this one, is checked if it is known at the call. */
        val KNOWN = mapOf(
            "String.matches" to "pattern", "String.toDate" to "pattern", "Date.format" to "pattern", "Instant.toDate" to "zone", "Instant.toTime" to "zone", "Date.at" to "zone",
        )

        /** What is easily taken for a text. */
        val PLAIN = setOf("Int", "Double", "Boolean", "Duration", "Date", "Time", "Instant")

        /** The types that have an order. */
        val ORDERED = setOf("Int", "Double", "String", "Duration", "Date", "Time", "Instant")
        val SORTING = mapOf("sort" to 0, "sortBy" to 1)
        val MATCHING = mapOf("contains" to 0, "distinct" to 0, "groupBy" to 1)

        /** Types that grow with every call of a function would never come to an end. */
        const val MAX_LIMITS = 100
        const val MAX_SIZE = 1_000

        /** How many effects and errors a row can have that is inferred from itself. */
        const val MAX_ROW = 200

        const val SAY_SO = "write the type that it goes to with / {Mutation}"
        const val CUT_HELP = "cut the power in the body of forAllPowerCuts, as in property \"...\" { forAllPowerCuts { disk -> ... } }"
        const val GEN_HELP = "generate inputs in the body of forAllSeeds, as in property \"...\" { forAllSeeds(100) { _ -> ... } }"
    }
}

/** Only a cluster has handlers for the first two, only `forAllSeeds` for the next, and only `forAllPowerCuts` for the last. */
internal val NO_DEFAULT = setOf("Cluster", "Network", "Gen", "SimulatedDisk")

/** The effects with a default handler that a test does not have, so that it cannot delete a file or call a server by accident, and passes on every computer. */
private val HAS_TO_ASK = setOf("Files", "Sync", "Http", "Env", "HttpServer", "Shutdown")

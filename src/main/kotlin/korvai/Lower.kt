package korvai

/** Turns the declarations of a checked module into [Ir]. */
class Lower(private val module: Module) {
    val functions = ArrayList<IrFun>()
    val vals = ArrayList<Pair<ValDecl, ILambda?>>()
    val tests = ArrayList<ILambda>()
    val handlers = ArrayList<IHandle>()

    /** The top-level functions of this module, and the defaults of its parameters. */
    /** In the order written, so that the same program always gives the same classes. */
    private val funs = LinkedHashMap<FunDecl, IrFun>()
    private val defaults = HashMap<Param, IrFun>()
    private val bridges = HashMap<Any, IrFun>()

    private val modules: Map<Decl, Module> = HashMap<Decl, Module>().also { map ->
        val seen = HashSet<Module>()
        fun visit(m: Module) {
            if (!seen.add(m)) return
            m.decls.forEach { map[it] = m }
            m.parent?.let(::visit)
            m.imports.forEach { visit(it.second) }
        }
        visit(module)
    }

    private fun home(d: Decl) = modules.getValue(if (d is CtorDecl) d.type else d)

    // ---- Variables ----

    private class Scope(val parent: Scope?) {
        val names = HashMap<String, Local>()
        fun find(n: String): Local? = names[n] ?: parent?.find(n)
    }

    /** The function being lowered. */
    private class Function(val parent: Function?, val label: String, val mayPause: Boolean) {
        var scope = Scope(null)

        /** From variables of [parent] to the captures that hold them here. */
        val captures = LinkedHashMap<Local, Local>()

        fun find(n: String): Local? = scope.find(n) ?: parent?.find(n)?.let { outer ->
            if (outer === RETURN) return outer
            captures.getOrPut(outer) {
                if (outer.mutable) outer.inCell = true
                Local(n, outer.kind, outer.mutable, outer.mutable)
            }
        }
    }

    private var fn = Function(null, "", false)
    private var lambdas = 0

    private inline fun <A> scoped(block: () -> A): A {
        val outer = fn.scope
        fn.scope = Scope(outer)
        try {
            return block()
        } finally {
            fn.scope = outer
        }
    }

    private fun bind(name: String, kind: Kind, mutable: Boolean = false) = Local(name, kind, mutable).also { fn.scope.names[name] = it }

    // ---- Declarations ----

    fun lower() {
        val owner = module.name
        for (d in module.decls) when (d) {
            is FunDecl -> {
                if (d.body != null) funs[d] = IrFun(owner, if (d.receiver == null) d.name else "${d.receiver}\$${d.name}", emptyList(), d.params.zip(d.signature.params) { p, t -> Local(p.name, kind(t)) } + d.described.map { Local(it, Kind.REF) }, kind(d.signature.result), d.pos).also { it.mayPause = pauses(d.signature.row) }
                declareDefaults(d.name, d.params, d.signature.params, d.described)
            }
            is TypeDecl -> d.ctors.forEach { declareDefaults(it.name, it.params, null) }
            is EffectDecl -> d.ops.forEach { declareDefaults("${d.name}\$${it.name}", it.params, null) }
            is ValDecl, is TestDecl, is CtorDecl -> Unit
        }
        for ((d, f) in funs) {
            function(f, d.body!!)
        }
        for (d in module.decls) when (d) {
            is FunDecl -> d.params.forEach(::lowerDefault)
            is TypeDecl -> d.ctors.forEach { it.params.forEach(::lowerDefault) }
            is EffectDecl -> d.ops.forEach { it.params.forEach(::lowerDefault) }
            is TestDecl -> tests += root("test\$${tests.size}", d.body)
            is ValDecl, is CtorDecl -> Unit
        }
        for (d in module.vals) vals += d to d.value?.let { root("val\$${d.name}", it) }
        findBounces()
        findPausable(functions)
    }

    private fun root(label: String, body: Expr): ILambda {
        fn = Function(null, label, true)
        return lambda(emptyList(), emptyList(), body)
    }

    private fun function(f: IrFun, body: Expr) {
        fn = Function(null, f.name, f.mayPause)
        f.params.forEach { fn.scope.names[it.name] = it }
        f.body = expr(body)
        functions += f
    }

    private fun declareDefaults(name: String, ps: List<Param>, types: List<Ty>?, described: List<String> = emptyList()) = ps.forEachIndexed { i, p ->
        if (p.default != null) defaults[p] = IrFun(
            module.name, "$name\$default\$${p.name}", emptyList(),
            ps.take(i).mapIndexed { j, q -> Local(q.name, kind(types?.get(j))) } + described.map { Local(it, Kind.REF) }, kind(p.default!!.ty), p.pos,
        ).also { it.mayPause = true }
    }

    private fun lowerDefault(p: Param) {
        defaults[p]?.let { function(it, p.default!!) }
    }

    /** Decides which functions can return a [TailCall]: those that tail-call something unknown or each other. */
    private fun findBounces() {
        val calls = functions.filter { !it.isLambda }.associateWith { f -> tails(f.body).filterIsInstance<ICall>().map { it.fn }.toSet() }
        fun reachable(f: IrFun): Set<IrFun> {
            val seen = LinkedHashSet<IrFun>()
            val todo = ArrayDeque(calls[f].orEmpty())
            while (todo.isNotEmpty()) todo.removeFirst().let { if (seen.add(it)) todo += calls[it].orEmpty() }
            return seen
        }
        val reach = calls.mapValues { reachable(it.key) }
        for ((f, gs) in calls) f.mutual = gs.filter { g -> g !== f && reach[g]?.contains(f) == true }.toSet()
        do {
            var changed = false
            for ((f, gs) in calls) if (!f.bounces && (f.mutual.isNotEmpty() || gs.any { it !== f && it.bounces } || tails(f.body).any { it is ICallValue || it is IHandle })) {
                f.bounces = true
                changed = true
            }
        } while (changed)
    }

    // ---- Functions ----

    /** Lowers a function written here. All it takes and returns are objects. */
    private fun lambda(params: List<String>, types: List<Ty?>, body: Expr, returns: Boolean = false, mayPause: Boolean = fn.mayPause): ILambda {
        val outer = fn
        fn = Function(outer, outer.label, mayPause)
        val name = "${outer.label}\$${lambdas++}"
        val inputs = params.map { Local(it, Kind.REF) }
        val unboxed = ArrayList<IrStmt>()
        params.forEachIndexed { i, p ->
            val k = kind(types.getOrNull(i))
            if (k == Kind.REF) fn.scope.names[p] = inputs[i] else unboxed += ILet(bind(p, k), IGet(inputs[i]))
        }
        if (returns) fn.scope.names["resume"] = RETURN
        val code = expr(body)
        val captures = fn.captures
        fn = outer
        val f = IrFun(module.name, name, captures.values.toList(), inputs, Kind.REF, body.pos)
        f.isLambda = true
        f.bounces = true
        f.mayPause = mayPause
        f.body = if (unboxed.isEmpty()) code else IBlock(unboxed, code)
        functions += f
        return ILambda(f, captures.keys.toList())
    }

    /** A function value that does what [make] says with its arguments. */
    private fun bridge(key: Any, name: String, arity: Int, pos: Pos, make: (List<Ir>) -> Ir) = ILambda(
        bridges.getOrPut(key) {
            val ps = List(arity) { Local("p$it", Kind.REF) }
            IrFun(module.name, "$name\$fn${lambdas++}", emptyList(), ps, Kind.REF, pos).also {
                it.isLambda = true
                it.bounces = true
                it.mayPause = true
                it.body = make(ps.map(::IGet))
                it.pausable = it.pausesAt(it.body)
                functions += it
            }
        },
        emptyList(),
    )

    /** A top-level function as a value, also for tail calls between functions that call each other. */
    fun value(f: IrFun) = bridge(f, f.name, f.params.size, f.pos) { ICall(f, it, f.pos) }

    fun value(d: FunDecl) = value(irFun(d))

    /** The function [d] as a value that knows what is [passed] on. */
    private fun value(d: FunDecl, passed: List<Described>, pos: Pos): Ir {
        if (passed.isEmpty()) return value(irFun(d))
        val known = d.described.map { Local(it, Kind.REF) }
        val captures = d.described.map { Local(it, Kind.REF) }
        val ps = List(d.params.size) { Local("p$it", Kind.REF) }
        val f = IrFun(module.name, "${d.name}\$fn${lambdas++}", captures, ps, Kind.REF, pos).also {
            it.isLambda = true
            it.bounces = true
            it.mayPause = true
            it.body = ICall(irFun(d), (ps + captures).map(::IGet), pos)
            it.pausable = it.pausesAt(it.body)
            functions += it
        }
        return IBlock(known.zip(passed) { l, p -> ILet(l, described(p, pos)) }, ILambda(f, known))
    }

    private fun described(d: Described, pos: Pos): Ir {
        val gaps = d.gaps.map { IGet(fn.find(it)!!) }
        if (d.isPassedOn) return gaps[0]
        if (gaps.isEmpty() && d.checks.isEmpty()) return IConst(d.text)
        return ICallNative("describe", listOf(IConst(d.text), IListOf(d.checks.map { value(irFun(it)) }), IListOf(d.name.map(::IConst))) + gaps, pos, false)
    }

    private fun extern(d: FunDecl, args: List<Ir>, pos: Pos): Ir {
        return if (d.java == null) ICallNative(d.fullName, args, pos, pauses(d.signature.row) || d.fullName in RUNS) else ICallJava(d.java.call, args, pos)
    }

    private fun perform(op: OpDecl, args: List<Ir>, pos: Pos) = IPerform(op, home(op.effect).name, args, pos)

    private fun irFun(d: FunDecl) = funs[d] ?: home(d).lowered.funs.getValue(d)
    private fun default(p: Param, home: Module) = defaults[p] ?: home.lowered.defaults.getValue(p)

    // ---- Expressions ----

    private fun expr(e: Expr): Ir = e.instead?.let(::expr) ?: itself(e)

    private fun itself(e: Expr): Ir = when (e) {
        is Itself -> itself(e.of)
        is Lit -> IConst(e.value)
        is Name -> value(e.target!!, e.name, e.pos, e.passed)
        is Call -> call(e)
        is Select -> when (val m = e.member) {
            null -> value(e.resolved!!, e.name, e.pos, e.passed)
            is FieldMember -> IField(expr(e.target!!), m.ctor, home(m.ctor).name, m.index)
            is FunMember -> callKnown(m.target, listOf(expr(e.target!!)), null, true, e.name, e.pos, shapeOf(e))
            is CopyMember -> error("unreachable")
        }
        is Lambda -> lambda(e.params.map { it.name }, e.params.map { it.ty }, e.body, mayPause = rowOf(e))
        is Block -> block(e)
        is If -> IIf(expr(e.cond), expr(e.then), e.otherwise?.let(::expr) ?: IConst(Unit))
        is Match -> match(e)
        is ListExpr -> list(e)
        is TupleExpr -> ITupleOf(e.items.map(::expr))
        is Binary -> IBinary(e.op, kind(e.left.ty), expr(e.left), expr(e.right), e.pos)
        is Unary -> IUnary(kind(e.operand.ty), expr(e.operand))
        is TryFinally -> ITryFinally(lambda(emptyList(), emptyList(), e.body), lambda(emptyList(), emptyList(), e.cleanup), e.pos)
        is Handle -> handle(e)
    }

    private fun shapeOf(e: Select) = listOfNotNull(e.shape?.let(::IConst), e.checks.takeIf { it.isNotEmpty() }?.let { fs -> IListOf(fs.map { value(irFun(it)) }) }) + e.passed.map { described(it, e.pos) }

    private fun list(e: ListExpr): Ir {
        // Each call that pauses has code that saves all items before it. Whether this is part of a recursion is not known yet.
        val max = if (!e.items.all(::isPlain)) MAX_PAUSING_ITEMS else MAX_ITEMS
        if (e.items.size <= max) return IListOf(e.items.map(::expr))
        val size = generateSequence(max) { it * max }.first { it.toLong() * max >= e.items.size }
        return IConcat(e.items.chunked(size).map { lambda(emptyList(), emptyList(), ListExpr(it, it[0].pos)) }, e.pos)
    }

    /** Whether it is easy to see that [e] calls nothing that could pause. */
    private fun isPlain(e: Expr): Boolean = when (e) {
        is Lit, is Name, is Lambda -> true
        is ListExpr -> e.items.all(::isPlain)
        is TupleExpr -> e.items.all(::isPlain)
        is Binary -> isPlain(e.left) && isPlain(e.right)
        is Unary -> isPlain(e.operand)
        is Call -> ((e.fn as? Name)?.target as? DeclTarget)?.decl is CtorDecl && e.slots == null && e.args.all { isPlain(it.value) }
        else -> false
    }

    private fun value(t: Target, name: String, pos: Pos, passed: List<Described> = emptyList()): Ir = when (t) {
        LocalTarget -> IGet(fn.find(name)!!)
        is OpTarget -> bridge(t.op, t.op.name, t.op.params.size, pos) { perform(t.op, it, pos) }
        is DeclTarget -> when (val d = t.decl) {
            is FunDecl -> if (d.body == null) bridge(d, d.name, d.params.size, pos) { extern(d, it, pos) } else value(d, passed, pos)
            is CtorDecl -> if (d.params.isEmpty()) INew(d, home(d).name, emptyList())
            else bridge(d, d.name, d.params.size, pos) { INew(d, home(d).name, it) }
            else -> IGlobal(d as ValDecl, home(d).name)
        }
    }

    private fun call(e: Call): Ir {
        val f = e.fn
        val args = e.args.map { expr(it.value) }
        if (f is Name) {
            if (f.target == LocalTarget && fn.find(f.name) === RETURN) return args[0]
            f.typeTag?.takeIf { f.entryName == null }?.let { return IActorName(args[0], it) }
        }
        val target = if (f is Name) f.target else if (f is Select && f.target == null) f.resolved else null
        if (target != null) return callKnown(target, args, e.slots, false, (f as? Name)?.name ?: (f as Select).name, e.pos, (f as? Name)?.entryName?.let { listOf(IConst(it), IConst(f.typeTag!!)) } ?: ((f as? Name)?.passed ?: (f as Select).passed).map { described(it, e.pos) })
        if (f is Select) (f.member as? CopyMember)?.let { return copy(it, expr(f.target!!), args, e.pos) }
        if (f is Select) (f.member as? FunMember)?.let { return callKnown(it.target, listOf(expr(f.target!!)) + args, e.slots, true, f.name, e.pos, shapeOf(f)) }
        return ICallValue(expr(f), args, e.pos)
    }

    private fun copy(m: CopyMember, record: Ir, args: List<Ir>, pos: Pos): Ir {
        val self = Local("record", Kind.REF)
        val owner = home(m.ctor).name
        val given = args.mapIndexed { i, a -> Local(m.ctor.params[m.fields[i]].name, kindOf(a)) }
        val fields = m.ctor.params.indices.map { i -> m.fields.indexOf(i).let { if (it < 0) IField(IGet(self), m.ctor, owner, i) else IGet(given[it]) } }
        return IBlock(listOf(ILet(self, record)) + given.zip(args, ::ILet), m.ctor.make?.let { ICall(irFun(it), fields, pos) } ?: INew(m.ctor, owner, fields))
    }

    /** Calls what a name refers to. [args] are in the order written and [slots] say which parameters they are for. [extra] go after all others. */
    private fun callKnown(
        t: Target, args: List<Ir>, slots: IntArray?, hasSelf: Boolean, name: String, pos: Pos, extra: List<Ir> = emptyList(),
    ): Ir {
        val params = when (t) {
            LocalTarget -> null
            is OpTarget -> t.op.params
            is DeclTarget -> (t.decl as? FunDecl)?.params ?: (t.decl as? CtorDecl)?.params
        }
        fun make(args: List<Ir>, extra: List<Ir>): Ir = when (t) {
            LocalTarget -> error("unreachable")
            is OpTarget -> perform(t.op, args, pos)
            is DeclTarget -> when (val d = t.decl) {
                is FunDecl -> if (d.body == null) extern(d, args + extra, pos) else ICall(irFun(d), args + extra, pos)
                else -> INew(d as CtorDecl, home(d).name, args)
            }
        }
        if (params == null) return ICallValue(value(t, name, pos), args, pos)
        if (slots == null && args.size == params.size) return make(args, extra)

        // Arguments are evaluated as written, then the defaults, which may use the parameters before them.
        val home = home(if (t is OpTarget) t.op.effect else (t as DeclTarget).decl)
        val stmts = ArrayList<IrStmt>()
        val given = arrayOfNulls<Local>(params.size)
        val offset = if (hasSelf) 1 else 0
        args.forEachIndexed { i, a ->
            val at = if (i < offset || slots == null) i else slots[i - offset] + offset
            given[at] = Local(params[at].name, kindOf(a)).also { stmts += ILet(it, a) }
        }
        // They know about JSON what the function does.
        val described = ((t as? DeclTarget)?.decl as? FunDecl)?.described.orEmpty().zip(extra) { name, x -> Local(name, Kind.REF).also { stmts += ILet(it, x) } }.map(::IGet)
        params.forEachIndexed { i, p ->
            if (given[i] == null) {
                val f = default(p, home)
                given[i] = Local(p.name, f.result).also { l -> stmts += ILet(l, ICall(f, given.take(i).map { IGet(it!!) } + described, pos)) }
            }
        }
        return IBlock(stmts, make(given.map { IGet(it!!) }, described.ifEmpty { extra }))
    }

    private fun kindOf(e: Ir): Kind = when (e) {
        is IConst -> when (e.value) { is Long -> Kind.INT; is Double -> Kind.DOUBLE; is Boolean -> Kind.BOOL; else -> Kind.REF }
        is IGet -> e.local.kind
        is ICall -> e.fn.result
        is IField -> kind(e.ctor.paramTypes[e.index])
        else -> Kind.REF
    }

    private fun block(b: Block): Ir = scoped {
        val stmts = ArrayList<IrStmt>()
        var result: Ir = IConst(Unit)
        b.stmts.forEachIndexed { i, s ->
            when (s) {
                is ExprStmt -> expr(s.expr).let { if (i == b.stmts.size - 1) result = it else stmts += IDo(it) }
                is Assign -> stmts += IAssign(fn.find(s.name)!!, expr(s.value))
                is Let -> {
                    val value = expr(s.value)
                    val p = s.pattern
                    if (p is VarPat) stmts += ILet(bind(p.name, kind(p.ty), s.mutable), value)
                    else {
                        val v = Local("value", Kind.REF)
                        stmts += ILet(v, value)
                        stmts += IDestructure(v, steps(p, v, s.mutable), s.pos)
                    }
                }
            }
        }
        IBlock(stmts, result)
    }

    private fun match(e: Match): Ir {
        val subject = Local("subject", kind(e.subject.ty))
        val value = expr(e.subject)
        val arms = e.arms.map { arm ->
            scoped {
                val steps = steps(arm.pattern, subject, false)
                IrArm(steps, arm.guard?.let(::expr), expr(arm.body))
            }
        }
        return IBlock(listOf(ILet(subject, value)), IMatch(subject, arms, e.pos))
    }

    private fun steps(p: Pattern, v: Local, mutable: Boolean): List<Step> {
        val out = ArrayList<Step>()
        fun visit(p: Pattern, v: Local) {
            fun owner(c: CtorDecl?) = if (c == null) "" else home(c).name
            fun each(ps: List<Pattern>, ctor: CtorDecl?, take: (Local, Int) -> Step) = ps.forEachIndexed { i, q ->
                if (q is VarPat) out += take(bind(q.name, kind(q.ty), mutable), i)
                else if (q !is WildPat) Local("part", kind(ctor?.paramTypes?.get(i))).let {
                    out += take(it, i)
                    visit(q, it)
                }
            }
            fun parts(ps: List<Pattern>, ctor: CtorDecl?) = each(ps, ctor) { into, i -> Take(into, v, i, ctor, owner(ctor)) }
            when (p) {
                is WildPat -> Unit
                is VarPat -> out += Rename(bind(p.name, v.kind, mutable), v)
                is LitPat -> out += TestLit(v, p.value)
                is TypePat -> {
                    out += TestType(v, p.typeId)
                    visit(p.inner, v)
                }
                is TuplePat -> parts(p.items, null)
                is ListPat -> {
                    if (p.items.isNotEmpty() || p.rest == null) out += TestList(v, p.items.size, p.rest != null)
                    each(p.items, null) { into, i -> TakeItem(into, v, i) }
                    if (p.rest is VarPat) out += TakeRest(bind(p.rest.name, Kind.REF, mutable), v, p.items.size)
                }
                is CtorPat -> {
                    if (p.onAny || p.ctor.type.ctors.size > 1) out += TestCtor(v, p.ctor, home(p.ctor).name)
                    parts(p.args, p.ctor)
                }
            }
        }
        visit(p, v)
        return out
    }

    /** Whether calling [f] can pause, by its type. */
    private fun rowOf(f: Expr) = (f.ty?.let(::prune) as? TFun)?.let { pauses(it.row) } != false

    private fun handle(e: Handle): Ir {
        // The body can pause for the operations of the effect itself, even if nothing else around it can.
        val body = lambda(emptyList(), emptyList(), e.inner, mayPause = fn.mayPause || e.decl.canPause)
        val clauses = e.def.clauses.map { def ->
            val c = e.clauses.first { it.op == def.op.name }
            if (def.tailResumptive) lambda(c.params, emptyList(), c.body, returns = true) else lambda(c.params + "resume", emptyList(), c.body, mayPause = true)
        }
        val ret = e.returnClause?.let { lambda(it.params, emptyList(), it.body) }
        return IHandle(e.def, body, clauses, ret, e.pos).also {
            it.effect = e.decl
            it.owner = home(e.decl).name
            handlers += it
        }
    }

    companion object {
        /** How many items of a list one method makes. */
        private const val MAX_ITEMS = 256
        private const val MAX_PAUSING_ITEMS = 16

        /** `resume` in a tail-resumptive clause, whose result is what it resumes with. */
        val RETURN = Local("resume", Kind.REF)
    }
}

/** How a value of type [t] is held. */
fun kind(t: Ty?): Kind {
    val c = prune(t ?: return Kind.REF) as? TCon ?: return Kind.REF
    if (c.decl.pos.file != Natives.PRELUDE) return Kind.REF
    return when (c.decl.name) {
        "Int" -> Kind.INT
        "Double" -> Kind.DOUBLE
        "Boolean" -> Kind.BOOL
        else -> Kind.REF
    }
}

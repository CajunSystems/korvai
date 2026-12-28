package korvai

import kotlinx.collections.immutable.toPersistentList

/** One local binding; environments are linked lists of them, so closures share `var`s. */
private class Env(val name: String, @Volatile var value: Any?, val next: Env?)

private fun Env?.cell(name: String): Env {
    var e = this
    while (e != null) {
        if (e.name == name) return e
        e = e.next
    }
    error("unresolved local '$name'")
}

/**
 * Evaluates syntax trees directly. It is slow but simple, so it is what the compiler is tested against. They share
 * everything that is not about evaluating expressions: handlers, fibers, actors and the functions written in Kotlin.
 */
class Interpreter(private val main: Module, prelude: Module, host: Host) : Program {
    private val natives = Natives(
        prelude.ctors.values.map { it.tag }, inOrder(main, prelude).flatMap { m -> m.ctors.values.map { it.tag } }, prelude.effects.getValue("Fail").op("fail")!!.tag, host, main.libraries.loader,
    )
    private val globals = HashMap<Decl, Any?>()

    init {
        val done = HashSet<Module>()
        fun init(m: Module) {
            if (!done.add(m)) return
            m.imports.forEach { init(it.second) }
            for (d in m.decls) if (d is ValDecl) globals[d] =
                if (d.value == null) natives.externVal(d.name) else natives.root { ctx -> eval(d.value, null, ctx) }
        }
        init(prelude)
        init(main)
    }

    override fun runMain() {
        val d = main.values["main"] as? FunDecl ?: throw Panic("there is no 'main' function", null)
        natives.main(function(d), d.pos)
    }

    override fun runTest(t: TestDecl) {
        natives.root { ctx -> eval(t.body, null, ctx) }
    }

    // ---- Functions ----

    private inner class Closure(val params: List<String>, val body: Expr, val env: Env?) : Fn {
        override fun enter(ctx: Ctx, args: Array<Any?>, pos: Pos): Any? {
            var e = env
            params.forEachIndexed { i, p -> e = Env(p, args[i], e) }
            return eval(body, e, ctx, true)
        }
    }

    private fun function(d: FunDecl): Fn =
        if (d.java != null) NativeFn(d.java.call) else if (d.body == null) NativeFn(natives.extern(d.fullName)) else Closure(d.params.map { it.name }, d.body, null)

    private fun value(t: Target, name: String, env: Env?): Any? = when (t) {
        LocalTarget -> env.cell(name).value
        is OpTarget -> OpFn(t.op.tag)
        is DeclTarget -> when (val d = t.decl) {
            is FunDecl -> function(d)
            is CtorDecl -> if (d.params.isEmpty()) DataV(d.tag, emptyArray()) else CtorFn(d.tag)
            else -> if (d in globals) globals[d] else throw Panic("'${d.name}' is used before it is defined", d.pos)
        }
    }

    private fun handle(e: Handle, env: Env?, ctx: Ctx): Any? = handle(
        e.def, Closure(emptyList(), e.body, env),
        Array(e.def.clauses.size) { i -> clause(e.def.clauses[i], e.clauses.first { it.op == e.def.clauses[i].op.name }, env) },
        e.returnClause?.let { Closure(it.params, it.body, env) }, ctx, e.pos,
    )

    private fun clause(def: ClauseDef, c: Clause, env: Env?): Fn =
        if (def.tailResumptive) Closure(c.params, c.body, Env("resume", RETURN, env)) else Closure(c.params + "resume", c.body, env)

    // ---- Expressions ----

    private fun eval(e: Expr, env: Env?, ctx: Ctx): Any? = force(eval(e, env, ctx, false), ctx)

    /** The result may be a [TailCall] if [tail] is true. */
    private fun eval(e: Expr, env: Env?, ctx: Ctx, tail: Boolean): Any? = when (e) {
        is Lit -> e.value
        is Name -> value(e.target!!, e.name, env)
        is Call -> callExpr(e, env, ctx, tail)
        is Select -> if (e.target == null) value(e.resolved!!, e.name, env)
        else {
            val self = eval(e.target!!, env, ctx)
            when (val m = e.member!!) {
                is FieldMember -> (self as DataV).fields[m.index]
                is FunMember -> {
                    val args = arrange(params(m.target), arrayOf(self), null, true, ctx)
                    force((value(m.target, e.name, env) as Fn).enter(ctx, args, e.pos), ctx)
                }
            }
        }
        is Lambda -> Closure(e.params.map { it.name }, e.body, env)
        is Block -> block(e, env, ctx, tail)
        is If -> when {
            eval(e.cond, env, ctx) as Boolean -> eval(e.then, env, ctx, tail)
            e.otherwise != null -> eval(e.otherwise, env, ctx, tail)
            else -> Unit
        }
        is Match -> {
            val v = eval(e.subject, env, ctx)
            var result: Any? = NO_ARM
            for (arm in e.arms) {
                val m = match(arm.pattern, v, env)
                if (m === NO_MATCH) continue
                val inner = m as Env?
                if (arm.guard != null && !(eval(arm.guard, inner, ctx) as Boolean)) continue
                result = eval(arm.body, inner, ctx, tail)
                break
            }
            if (result === NO_ARM) throw noMatch(v, e.pos)
            result
        }
        is ListExpr -> e.items.map { eval(it, env, ctx) }.toPersistentList()
        is TupleExpr -> TupleV(Array(e.items.size) { eval(e.items[it], env, ctx) })
        is Binary -> when (e.op) {
            "&&" -> eval(e.left, env, ctx) as Boolean && eval(e.right, env, ctx) as Boolean
            "||" -> eval(e.left, env, ctx) as Boolean || eval(e.right, env, ctx) as Boolean
            else -> binary(e.op, eval(e.left, env, ctx), eval(e.right, env, ctx), e.pos)
        }
        is Unary -> negate(eval(e.operand, env, ctx))
        is TryFinally -> tryFinally(Closure(emptyList(), e.body, env), Closure(emptyList(), e.cleanup, env), ctx, e.pos)
        is Handle -> handle(e, env, ctx)
    }

    private fun callExpr(e: Call, env: Env?, ctx: Ctx, tail: Boolean): Any? {
        val f = e.fn
        var target = (f as? Name)?.target ?: (f as? Select)?.resolved
        var self: Any? = null
        var hasSelf = false
        val fn: Any? = if (f is Select && f.target != null) {
            self = eval(f.target!!, env, ctx)
            when (val m = f.member!!) {
                is FieldMember -> {
                    target = null
                    (self as DataV).fields[m.index]
                }
                is FunMember -> {
                    hasSelf = true
                    target = m.target
                    value(m.target, f.name, env)
                }
            }
        } else eval(f, env, ctx)

        val offset = if (hasSelf) 1 else 0
        val given = arrayOfNulls<Any?>(e.args.size + offset)
        if (hasSelf) given[0] = self
        e.args.forEachIndexed { i, a -> given[i + offset] = eval(a.value, env, ctx) }
        (f as? Name)?.typeTag?.takeIf { f.entryName == null }?.let { return ActorNameV(given[0] as String, it) }
        val args = arrange(target?.let(::params), given, e.slots, hasSelf, ctx)
        (f as? Name)?.entryName?.let { return natives.entry(args[0], args[1], it, f.typeTag!!, e.pos) }

        return if (tail && (fn is Closure || fn is Resumption)) TailCall(fn as Fn, args, e.pos)
        else force((fn as Fn).enter(ctx, args, e.pos), ctx)
    }

    private fun params(t: Target): List<Param>? = when (t) {
        LocalTarget -> null
        is OpTarget -> t.op.params
        is DeclTarget -> (t.decl as? FunDecl)?.params ?: (t.decl as? CtorDecl)?.params
    }

    /** Puts arguments where the parameters are and adds the defaults of those not given. */
    private fun arrange(params: List<Param>?, given: Array<Any?>, slots: IntArray?, hasSelf: Boolean, ctx: Ctx): Array<Any?> {
        if (params == null || slots == null && given.size == params.size) return given
        val args = arrayOfNulls<Any?>(params.size)
        args.fill(MISSING)
        val offset = if (hasSelf) 1 else 0
        for (i in given.indices) args[if (i < offset || slots == null) i else slots[i - offset] + offset] = given[i]
        var env: Env? = null
        for ((i, p) in params.withIndex()) {
            if (args[i] === MISSING) args[i] = eval(p.default!!, env, ctx)
            env = Env(p.name, args[i], env)
        }
        return args
    }

    private fun block(b: Block, outer: Env?, ctx: Ctx, tail: Boolean): Any? {
        var env = outer
        var result: Any? = Unit
        b.stmts.forEachIndexed { i, s ->
            val last = i == b.stmts.size - 1
            result = Unit
            when (s) {
                is ExprStmt -> if (last) result = eval(s.expr, env, ctx, tail) else eval(s.expr, env, ctx)
                is Assign -> env.cell(s.name).value = eval(s.value, env, ctx)
                is Let -> {
                    val v = eval(s.value, env, ctx)
                    val m = match(s.pattern, v, env)
                    if (m === NO_MATCH) throw noMatch(v, s.pos)
                    env = m as Env?
                }
            }
        }
        return result
    }

    /** Returns [env] extended with the pattern's variables, or [NO_MATCH]. */
    private fun match(p: Pattern, v: Any?, env: Env?): Any? = when (p) {
        is WildPat -> env
        is VarPat -> Env(p.name, v, env)
        is LitPat -> if (p.value == v) env else NO_MATCH
        is TuplePat -> if (v is TupleV && v.items.size == p.items.size) matchAll(p.items, v.items, env) else NO_MATCH
        is CtorPat -> if (v is DataV && v.ctor === p.ctor.tag) matchAll(p.args, v.fields, env) else NO_MATCH
    }

    private fun matchAll(ps: List<Pattern>, vs: Array<Any?>, env: Env?): Any? {
        var e = env
        for (i in ps.indices) {
            val m = match(ps[i], vs[i], e)
            if (m === NO_MATCH) return NO_MATCH
            e = m as Env?
        }
        return e
    }

    private companion object {
        val NO_MATCH = Any()
        val NO_ARM = Any()
        val MISSING = Any()

        /** `resume` in a tail-resumptive clause, whose result is what it resumes with. */
        val RETURN = object : Fn {
            override fun enter(ctx: Ctx, args: Array<Any?>, pos: Pos) = args[0]
        }
    }
}

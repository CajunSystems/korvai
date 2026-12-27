package weft

import kotlinx.collections.immutable.toPersistentList

private class TailCall(val fn: Any?, val args: List<Any?>, val names: List<String?>?, val pos: Pos)

/** What `resume` is in a clause that runs as a plain call: tail-calling it returns from the operation. */
private class DirectResume

/** Evaluates resolved syntax trees directly. Tail calls, mutual ones included, never grow the stack. */
class Interpreter(val prelude: Module, val host: Host) {
    private val natives = Natives(this)
    private val globals = HashMap<Decl, Any?>()

    init {
        initVals(prelude)
    }

    /** Evaluates the top-level `val`s of [module] in order. */
    fun initVals(module: Module) {
        for (d in module.decls) if (d is ValDecl) globals[d] =
            if (d.value == null) natives.externVal(d) else natives.root { ctx -> force(eval(d.value, null, ctx, false), ctx) }
    }

    fun runMain(module: Module) {
        val main = module.values["main"] as? FunDecl ?: throw Panic("there is no 'main' function", null)
        natives.root { ctx -> call(function(main), emptyList(), ctx, main.pos) }
    }

    fun runTest(t: TestDecl) {
        natives.root { ctx -> force(eval(t.body, null, ctx, false), ctx) }
    }

    // ---- Calls ----

    private fun function(d: FunDecl): Any =
        if (d.body == null) ExternV(d, natives.extern(d)) else Closure(d.params, d.body, null, d.name)

    fun call(fn: Any?, args: List<Any?>, ctx: Ctx, pos: Pos): Any? = force(step(fn, args, null, ctx, pos), ctx)

    private fun force(v: Any?, ctx: Ctx): Any? {
        var r = v
        while (r is TailCall) r = step(r.fn, r.args, r.names, ctx, r.pos)
        return r
    }

    /** Performs a call up to its own tail call, which it returns instead of making. */
    private fun step(fn: Any?, args: List<Any?>, names: List<String?>?, ctx: Ctx, pos: Pos): Any? = when (fn) {
        is Closure -> {
            var env = fn.env
            bind(fn.name, fn.params, args, names, ctx, pos, { env }) { p, v -> env = Env(p.name, v, env) }
            eval(fn.body, env, ctx, true)
        }
        is CtorDecl -> construct(fn, args, names, ctx, pos)
        is OpV -> {
            val out = ArrayList<Any?>()
            bind(fn.op.name, fn.op.params, args, names, ctx, pos, { null }) { _, v -> out += v }
            perform(fn.op, out, ctx, pos)
        }
        is ExternV -> {
            val out = ArrayList<Any?>()
            bind(fn.decl.name, fn.decl.params, args, names, ctx, pos, { null }) { _, v -> out += v }
            fn.run(ctx, out, pos)
        }
        is Resumption -> {
            if (args.size != 1) throw Panic("resume takes 1 argument but got ${args.size}", pos)
            fn.use(pos)
            // From here on, effects the body performs that this handler does not catch go to the resumer's handlers.
            fn.handler.next = ctx.handlers
            fn.op.resume(args[0])
            drive(fn.handler, ctx)
        }
        else -> throw Panic("${typeName(fn)} is not a function", pos)
    }

    private inline fun bind(
        name: String, params: List<Param>, args: List<Any?>, names: List<String?>?, ctx: Ctx, pos: Pos,
        env: () -> Env?, put: (Param, Any?) -> Unit,
    ) {
        val given = arrayOfNulls<Any?>(params.size)
        val set = BooleanArray(params.size)
        args.forEachIndexed { i, v ->
            val n = names?.get(i)
            val at = if (n == null) i else params.indexOfFirst { it.name == n }
            if (at < 0) throw Panic("$name has no parameter '$n'", pos)
            if (at >= params.size) throw Panic("$name takes ${params.size} argument(s) but got ${args.size}", pos)
            if (set[at]) throw Panic("$name was given '${params[at].name}' twice", pos)
            given[at] = v
            set[at] = true
        }
        params.forEachIndexed { i, p ->
            if (!set[i]) {
                val d = p.default ?: throw Panic("$name is missing an argument for '${p.name}'", pos)
                given[i] = force(eval(d, env(), ctx, false), ctx)
            }
            put(p, given[i])
        }
    }

    private fun construct(c: CtorDecl, args: List<Any?>, names: List<String?>?, ctx: Ctx, pos: Pos): DataV {
        val fields = ArrayList<Any?>(c.params.size)
        var env: Env? = null
        bind(c.name, c.params, args, names, ctx, pos, { env }) { p, v ->
            env = Env(p.name, v, env)
            fields += v
        }
        return DataV(c, fields)
    }

    // ---- Effects ----

    fun perform(op: OpDecl, args: List<Any?>, ctx: Ctx, pos: Pos): Any? {
        if (op !== natives.failOp) Simulation.current?.point(op.name, pos)
        ctx.token.check()
        var n = ctx.handlers
        while (n != null) {
            if (n is Handler && n.source.decl === op.effect) {
                val c = n.source.clauses.first { it.op == op.name }
                if (c.tailResumptive && !n.source.serial) return direct(n, c, args, ctx)
                val e = Handler.Op(op, args, ctx.masked)
                n.send(e)
                return e.await(n)
            }
            if (n is FiberBoundary && op === natives.failOp) throw Failure(args[0])
            n = n.next
        }
        return natives.default(op, pos)(ctx, args, pos)
    }

    /** Runs a tail-resumptive clause as a plain call in the performing fiber. */
    private fun direct(h: Handler, c: Clause, args: List<Any?>, ctx: Ctx): Any? {
        if (h.finished) throw h.exited()
        val resume = DirectResume()
        var env = Env("resume", resume, h.env)
        c.params.forEachIndexed { i, p -> env = Env(p, args[i], env) }
        val inner = h.ctx.copy(
            handlers = h.next, token = ctx.token, masked = ctx.masked, ownsMailbox = ctx.ownsMailbox && h.ctx.ownsMailbox,
        )
        try {
            var r = eval(c.body, env, inner, true)
            while (r is TailCall) {
                if (r.fn === resume) return r.args[0]
                r = step(r.fn, r.args, r.names, inner, r.pos)
            }
            throw Panic("a tail-resumptive clause returned without resuming", c.pos)
        } catch (t: Throwable) {
            val exit = toExit(t, c.pos)
            if (exit is Unwind || exit is Killed) throw exit
            // The clause belongs to the `handle` expression, so that is where its failure surfaces.
            return Handler.Raise(exit).also(h::send).await(h)
        }
    }

    private fun handle(e: Handle, env: Env?, ctx: Ctx): Any? {
        val h = Handler(e, env, CancelToken(ctx.token), ctx)
        val inner = ctx.copy(handlers = h, token = h.bodyToken)
        launchPart {
            h.send(
                try {
                    Handler.Done(force(eval(e.body, env, inner, false), inner))
                } catch (t: Throwable) {
                    Handler.Threw(toExit(t, e.pos))
                },
            )
        }
        try {
            return drive(h, ctx)
        } finally {
            h.bodyToken.close()
        }
    }

    /** Runs clauses for the operations of [h]'s body until the body is over; returns the result of the `handle`. */
    private fun drive(h: Handler, ctx: Ctx): Any? {
        while (true) when (val ev = h.take()) {
            is Handler.Done -> {
                val ret = h.source.returnClause ?: return ev.value
                return force(eval(ret.body, Env(ret.params[0], ev.value, h.env), ctx, false), ctx)
            }
            is Handler.Threw -> throw ev.exit
            is Handler.Raise -> {
                discard(h, ev, ctx)
                throw ev.exit
            }
            is Handler.Op -> {
                val res = Resumption(h, ev)
                val result = try {
                    clause(h, ev, res, ctx)
                } catch (t: Throwable) {
                    if (!h.finished) discard(h, ev, ctx)
                    throw t
                }
                if (result === RESUMED) continue
                if (!h.finished) discard(h, ev, ctx)
                return result
            }
        }
    }

    /** Runs one clause. A tail call of `resume` is made here, without growing the stack, and gives [RESUMED]. */
    private fun clause(h: Handler, ev: Handler.Op, res: Resumption, ctx: Ctx): Any? {
        val c = h.source.clauses.first { it.op == ev.op.name }
        var env = Env("resume", res, h.env)
        c.params.forEachIndexed { i, p -> env = Env(p, ev.args[i], env) }
        val inner = if (ev.masked) ctx.masked() else ctx
        try {
            var r = eval(c.body, env, inner, true)
            while (r is TailCall) {
                if (r.fn === res && r.args.size == 1) {
                    res.use(r.pos)
                    ev.resume(r.args[0])
                    return RESUMED
                }
                r = step(r.fn, r.args, r.names, inner, r.pos)
            }
            return r
        } finally {
            res.clauseDone = true
        }
    }

    /** Unwinds a body whose continuation was dropped, still answering operations its `finally` blocks perform. */
    private fun discard(h: Handler, cause: Handler.Request, ctx: Ctx) {
        h.bodyToken.cancel()
        cause.abort() // no effect if it was already resumed
        while (!h.finished) {
            val ev = h.take() as? Handler.Request ?: return
            if (ev !is Handler.Op || !ev.masked) {
                ev.abort()
                continue
            }
            val r = Resumption(h, ev)
            try {
                clause(h, ev, r, ctx)
            } catch (_: Exit) {
                // The body is already being discarded, so there is nobody to tell.
            }
            if (!r.used) ev.abort()
        }
    }

    // ---- Expressions ----

    /** When [tail] is true the result may be a [TailCall]. */
    private fun eval(e: Expr, env: Env?, ctx: Ctx, tail: Boolean): Any? = when (e) {
        is Lit -> e.value
        is Name -> e.typeTag.let { tag -> if (tag == null) value(e.target!!, e.name, env) else natives.namer((e.target as DeclTarget).decl as FunDecl, tag) }
        is Call -> callExpr(e, env, ctx, tail)
        is Select -> if (e.target == null) value(e.resolved!!, e.name, env)
        else {
            val self = eval(e.target!!, env, ctx, false)
            when (val m = e.member!!) {
                is FieldMember -> (self as DataV).fields[m.index]
                is FunMember -> call(value(m.target, e.name, env), listOf(self), ctx, e.pos)
            }
        }
        is Lambda -> Closure(e.params, e.body, env, "this function")
        is Block -> block(e, env, ctx, tail)
        is If -> when {
            truth(eval(e.cond, env, ctx, false), e.cond.pos) -> eval(e.then, env, ctx, tail)
            e.otherwise != null -> eval(e.otherwise, env, ctx, tail)
            else -> Unit
        }
        is Match -> {
            val v = eval(e.subject, env, ctx, false)
            var result: Any? = NO_ARM
            for (arm in e.arms) {
                val m = match(arm.pattern, v, env)
                if (m === NO_MATCH) continue
                val inner = m as Env?
                if (arm.guard != null && !truth(eval(arm.guard, inner, ctx, false), arm.guard.pos)) continue
                result = eval(arm.body, inner, ctx, tail)
                break
            }
            if (result === NO_ARM) throw Panic("no pattern matches ${show(v, true)}", e.pos)
            result
        }
        is ListExpr -> e.items.map { eval(it, env, ctx, false) }.toPersistentList()
        is TupleExpr -> TupleV(e.items.map { eval(it, env, ctx, false) })
        is Binary -> binary(e, env, ctx)
        is Unary -> unary(e, eval(e.operand, env, ctx, false))
        is TryFinally -> tryFinally(e, env, ctx)
        is Handle -> handle(e, env, ctx)
    }

    private fun value(t: Target, name: String, env: Env?): Any? = when (t) {
        LocalTarget -> env.cell(name).value
        is OpTarget -> OpV(t.op)
        is DeclTarget -> when (val d = t.decl) {
            is FunDecl -> function(d)
            is CtorDecl -> if (d.params.isEmpty()) DataV(d, emptyList()) else d
            else -> if (d in globals) globals[d] else throw Panic("'${d.name}' is used before it is defined", d.pos)
        }
    }

    private fun callExpr(e: Call, env: Env?, ctx: Ctx, tail: Boolean): Any? {
        val f = e.fn
        var self: Any? = null
        var hasSelf = false
        val fn: Any? = if (f is Select && f.target != null) {
            self = eval(f.target!!, env, ctx, false)
            when (val m = f.member!!) {
                is FieldMember -> (self as DataV).fields[m.index]
                is FunMember -> {
                    hasSelf = true
                    value(m.target, f.name, env)
                }
            }
        } else eval(f, env, ctx, false)

        val args = ArrayList<Any?>(e.args.size + 1)
        if (hasSelf) args += self
        e.args.forEach { args += eval(it.value, env, ctx, false) }
        val names = if (e.args.none { it.name != null }) null
        else (if (hasSelf) listOf(null) else emptyList<String?>()) + e.args.map { it.name }

        return if (tail && (fn is Closure || fn is Resumption || fn is DirectResume)) TailCall(fn, args, names, e.pos)
        else force(step(fn, args, names, ctx, e.pos), ctx)
    }

    private fun block(b: Block, outer: Env?, ctx: Ctx, tail: Boolean): Any? {
        var env = outer
        var result: Any? = Unit
        b.stmts.forEachIndexed { i, s ->
            val last = i == b.stmts.size - 1
            result = Unit
            when (s) {
                is ExprStmt -> {
                    val v = eval(s.expr, env, ctx, tail && last)
                    if (last) result = v
                }
                is Assign -> env.cell(s.name).value = eval(s.value, env, ctx, false)
                is Let -> {
                    val v = eval(s.value, env, ctx, false)
                    val m = match(s.pattern, v, env)
                    if (m === NO_MATCH) throw Panic("the pattern does not match ${show(v, true)}", s.pos)
                    env = m as Env?
                }
            }
        }
        return result
    }

    private fun tryFinally(e: TryFinally, env: Env?, ctx: Ctx): Any? {
        val cleanup = { ctx.masked().let { force(eval(e.cleanup, env, it, false), it) } }
        val v = try {
            force(eval(e.body, env, ctx, false), ctx)
        } catch (t: Throwable) {
            val exit = toExit(t, e.pos)
            if (exit is Killed) throw exit
            try {
                cleanup()
            } catch (_: Exit) {
                // The first problem is the one worth reporting.
            }
            throw exit
        }
        cleanup()
        return v
    }

    /** Returns [env] extended with the pattern's variables, or [NO_MATCH]. */
    private fun match(p: Pattern, v: Any?, env: Env?): Any? = when (p) {
        is WildPat -> env
        is VarPat -> Env(p.name, v, env)
        is LitPat -> if (p.value == v) env else NO_MATCH
        is TuplePat -> if (v is TupleV && v.items.size == p.items.size) matchAll(p.items, v.items, env) else NO_MATCH
        is CtorPat -> if (v is DataV && v.ctor === p.ctor) matchAll(p.args, v.fields, env) else NO_MATCH
    }

    private fun matchAll(ps: List<Pattern>, vs: List<Any?>, env: Env?): Any? {
        var e = env
        for (i in ps.indices) {
            val m = match(ps[i], vs[i], e)
            if (m === NO_MATCH) return NO_MATCH
            e = m as Env?
        }
        return e
    }

    private fun truth(v: Any?, pos: Pos) = v as? Boolean ?: throw Panic("expected Boolean but found ${typeName(v)}", pos)

    private fun unary(e: Unary, v: Any?): Any = when {
        e.op == "!" -> !truth(v, e.operand.pos)
        v is Long -> -v
        v is Double -> -v
        v is DurationV -> DurationV(-v.nanos)
        else -> throw Panic("cannot negate ${typeName(v)}", e.pos)
    }

    private fun binary(e: Binary, env: Env?, ctx: Ctx): Any {
        val l = eval(e.left, env, ctx, false)
        if (e.op == "&&") return truth(l, e.left.pos) && truth(eval(e.right, env, ctx, false), e.right.pos)
        if (e.op == "||") return truth(l, e.left.pos) || truth(eval(e.right, env, ctx, false), e.right.pos)
        val r = eval(e.right, env, ctx, false)
        fun bad(): Nothing = throw Panic("cannot apply '${e.op}' to ${typeName(l)} and ${typeName(r)}", e.pos)
        return when (e.op) {
            "==" -> l == r
            "!=" -> l != r
            "<", ">", "<=", ">=" -> {
                val c = when {
                    l is Long && r is Long -> l.compareTo(r)
                    l is Double && r is Double -> return when (e.op) { "<" -> l < r; ">" -> l > r; "<=" -> l <= r; else -> l >= r }
                    l is String && r is String -> l.compareTo(r)
                    l is DurationV && r is DurationV -> l.nanos.compareTo(r.nanos)
                    else -> bad()
                }
                when (e.op) { "<" -> c < 0; ">" -> c > 0; "<=" -> c <= 0; else -> c >= 0 }
            }
            else -> when {
                l is Long && r is Long -> when (e.op) {
                    "+" -> l + r
                    "-" -> l - r
                    "*" -> l * r
                    else -> if (r == 0L) throw Panic("division by zero", e.pos) else if (e.op == "/") l / r else l % r
                }
                l is Double && r is Double -> when (e.op) { "+" -> l + r; "-" -> l - r; "*" -> l * r; "/" -> l / r; else -> l % r }
                l is String && r is String && e.op == "+" -> l + r
                l is DurationV && r is DurationV && e.op == "+" -> DurationV(l.nanos + r.nanos)
                l is DurationV && r is DurationV && e.op == "-" -> DurationV(l.nanos - r.nanos)
                else -> bad()
            }
        }
    }

    private companion object {
        val NO_MATCH = Any()
        val NO_ARM = Any()
        val RESUMED = Any()
    }
}

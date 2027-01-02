package korvai

import java.util.concurrent.ConcurrentHashMap
import kotlinx.collections.immutable.persistentListOf
import korvai.rt.Code
import korvai.rt.Ctx
import korvai.rt.Fn
import korvai.rt.Frame
import korvai.rt.Handler
import korvai.rt.Native
import korvai.rt.Operations

internal class Env(val name: String, @Volatile var value: Any?, val next: Env?)

internal fun Env?.cell(name: String): Env {
    var e = this
    while (e != null) {
        if (e.name == name) return e
        e = e.next
    }
    error("unresolved local '$name'")
}

internal val NO_MATCH = Any()

/** Returns [env] extended with the pattern's variables, or [NO_MATCH]. */
internal fun match(p: Pattern, v: Any?, env: Env?): Any? = when (p) {
    is WildPat -> env
    is VarPat -> Env(p.name, v, env)
    is LitPat -> if (p.value == v) env else NO_MATCH
    is TypePat -> if (isOf(v, p.typeId)) match(p.inner, v, env) else NO_MATCH
    is TuplePat -> if (v is TupleV && v.items.size == p.items.size) matchAll(p.items, v.items, env) else NO_MATCH
    is ListPat ->
        if (!Suffix.fits(v, p.items.size, p.rest != null)) NO_MATCH
        else matchAll(p.items, Array(p.items.size) { Suffix.item(v, it) }, env).let {
            if (it !== NO_MATCH && p.rest is VarPat) Env(p.rest.name, Suffix.drop(v, p.items.size), it as Env?) else it
        }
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

/** For a program that is not to run but only to say what some of it comes to: its [vals] that this needs, and how many steps it can take. */
class Budget(private val steps: Long, val vals: Set<Decl>) {
    private val left = java.util.concurrent.atomic.AtomicLong(steps)

    fun start() = left.set(steps)
    fun step() {
        if (left.decrementAndGet() < 0) check()
    }

    fun check() {
        if (left.get() < 0) throw Panic("this takes too many steps", null)
    }
}

/**
 * Evaluates syntax trees directly. It is slower than compiled code but simpler, so it is what the compiler is tested against, and what
 * runs programs where no bytecode can be loaded. A fiber has no thread to block, so a call of a function cannot keep what it still has
 * to do on the JVM's stack. It is in a [Run], which is also the frame that the runtime needs when something in there pauses. Unlike the
 * compiler this never asks what can pause, as everything may.
 */
class Interpreter(private val main: Module, prelude: Module, host: Host, private val budget: Budget? = null) : Program {
    private val natives = Natives(prelude.ctors.values.map { it.tag }, inOrder(main, prelude).flatMap { m -> m.ctors.values.map { it.tag } }, host, main.libraries.loader)
    private val globals = ConcurrentHashMap<Decl, Any>()

    /** Functions and operations as values, which are always the same. */
    private val functions = ConcurrentHashMap<Any, Fn>()

    init {
        val modules = inOrder(main, prelude)
        natives.running {
            for (m in modules) for (d in m.vals) if (budget == null || d in budget.vals) {
                globals[d] = (if (d.value == null) natives.externVal(d.name) else natives.root(Closure(emptyList(), d.value, null), d.pos))!!
            }
        }
    }

    override fun runMain() {
        val d = main.values["main"] as? FunDecl ?: throw Panic("there is no 'main' function", null)
        natives.running { natives.main(function(d), d.pos) }
    }

    override fun runTest(t: TestDecl) {
        natives.running { natives.root(Closure(emptyList(), t.body, null), t.pos) }
    }

    /** What the rules that are broken by what [call] makes tell people. [check] is that of its constructor. */
    fun broken(call: Call, check: FunDecl): List<Any?> {
        budget!!.start()
        return natives.running {
            val v = natives.root(Closure(emptyList(), call, null), call.pos) as DataV
            val fields = v.fields
            val broken = natives.root({ cx, _, pos -> function(check).enter(cx, fields, pos) }, call.pos) as List<*>
            // Not an answer of a rule, although it ends one like a panic of its own.
            budget.check()
            broken.map(::errorText)
        }
    }

    // ---- Functions ----

    /** One that is [simple] is called where nothing can leave the stack, and has no need to. */
    private inner class Closure(val params: List<String>, val body: Expr, val env: Env?, val simple: Boolean = false) : Fn {
        override fun enter(cx: Ctx, args: Array<Any?>, pos: Pos): Any? {
            var e = env
            for (i in params.indices) e = Env(params[i], args[i], e)
            val run = Run(body, e)
            if (!simple && cx.tooDeep()) {
                cx.push(run)
                return null
            }
            return run.go(cx)
        }
    }

    /** Does what it does without a [Run], so it can always be called at once. With [at], it says that it was called there. */
    private class NativeFn(private val run: Native, private val at: Pos? = null) : Fn {
        override fun enter(cx: Ctx, args: Array<Any?>, pos: Pos): Any? = run.invoke(cx, args, at ?: pos)
    }

    /** [of] with what it gets about JSON, after all other arguments. */
    private class Knowing(val of: Fn, val passed: Array<Any?>) : Fn {
        override fun enter(cx: Ctx, args: Array<Any?>, pos: Pos): Any? = of.enter(cx, arrayOf(*args, *passed), pos)
    }

    private fun knowing(f: Any?, passed: List<Described>, env: Env?) =
        if (passed.isEmpty()) f else Knowing(f as Fn, Array(passed.size) { described(passed[it], env) })

    private fun described(d: Described, env: Env?): Any? {
        val gaps = d.gaps.map { env.cell(it).value }
        return if (d.isPassedOn) gaps[0] else Jsons.Description(d.text, d.checks.map(::function), d.name, gaps)
    }

    private fun function(d: FunDecl): Fn = functions.getOrPut(d) {
        if (d.java != null) NativeFn(natives.java(d.java.call, canLoad = !isNative))
        else if (d.body == null) NativeFn(natives.extern(d.fullName))
        else Closure(d.params.map { it.name } + d.described, d.body, null)
    }

    private fun operation(o: OpDecl): Fn = functions.getOrPut(o) {
        val op = o.tag
        NativeFn(
            if (o.effect.tag.builtin) OPERATIONS.getValue("${o.effect.name}.${o.name}")
            else when (o.params.size) {
                0 -> Native { cx, _, pos -> Handler.perform(cx, op, pos) }
                1 -> Native { cx, a, pos -> Handler.perform(cx, op, a[0], pos) }
                else -> Native { cx, a, pos -> Handler.perform(cx, op, a, pos) }
            },
        )
    }

    private fun value(t: Target, name: String, env: Env?): Any? = when (t) {
        LocalTarget -> env.cell(name).value
        is OpTarget -> operation(t.op)
        is DeclTarget -> when (val d = t.decl) {
            is FunDecl -> function(d)
            is CtorDecl -> if (d.params.isEmpty()) DataV(d.tag, emptyArray()) else functions.getOrPut(d) { NativeFn({ _, a, _ -> DataV(d.tag, a) }) }
            else -> globals[d] ?: throw Panic("'${d.name}' is used before it is defined", d.pos)
        }
    }

    private fun clause(def: ClauseDef, c: Clause, env: Env?): Fn =
        if (def.tailResumptive) Closure(c.params, c.body, Env("resume", RETURN, env), def.simple) else Closure(c.params + "resume", c.body, env)

    /** The value of [e] if that takes no call, or else [CALLS]. */
    private fun plain(e: Expr, env: Env?): Any? = when (e) {
        is Binary -> {
            val l = if (e.op == "&&" || e.op == "||") CALLS else leaf(e.left, env)
            val r = if (l === CALLS) CALLS else leaf(e.right, env)
            if (r === CALLS) CALLS else binary(e.op, l, r, e.pos)
        }
        else -> leaf(e, env)
    }

    private fun leaf(e: Expr, env: Env?): Any? = if (e.instead != null) CALLS else when (e) {
        is Lit -> e.value
        is Name -> knowing(value(e.target!!, e.name, env), e.passed, env)
        is Lambda -> Closure(e.params.map { it.name }, e.body, env)
        is Select -> {
            val m = e.member
            val target = e.target
            if (target == null) knowing(value(e.resolved!!, e.name, env), e.passed, env)
            else if (m !is FieldMember) CALLS
            else leaf(target, env).let { if (it === CALLS) CALLS else (it as DataV).fields[m.index] }
        }
        else -> CALLS
    }

    private fun params(t: Target): List<Param>? = when (t) {
        LocalTarget -> null
        is OpTarget -> t.op.params
        is DeclTarget -> (t.decl as? FunDecl)?.params ?: (t.decl as? CtorDecl)?.params
    }

    /**
     * The evaluation of a function's body, up to its tail call. Each step either has a [value], or says which expression comes [next],
     * and what is [then] to do with its value. The last thing in a step may be a call, which can pause.
     */
    private inner class Run(private var expr: Expr?, private var env: Env?) : Frame() {
        /** What to do with the next value. */
        private var todo: Todo? = null

        /** [expr] is known not to be [plain]. */
        private var calls = false
        private var value: Any? = null
        private var at: Pos? = null

        /** Of the fiber that this is in now. */
        private lateinit var cx: Ctx

        override fun pos() = at

        override fun resume(cx: Ctx, v: Any?): Any? {
            if (expr == null) value = v   // otherwise it has not even started
            return go(cx)
        }

        fun go(cx: Ctx): Any? {
            this.cx = cx
            while (true) {
                budget?.step()
                val e = expr
                if (e != null) {
                    val v = if (calls) CALLS else plain(e, env)
                    expr = null
                    calls = false
                    if (v === CALLS) eval(e, env) else value = v
                } else {
                    val t = todo ?: return value
                    todo = t.next
                    t.run(value)
                }
                if (cx.unwinding) {
                    cx.push(this)
                    return null
                }
            }
        }

        private fun next(e: Expr, env: Env?) {
            expr = e
            this.env = env
        }

        private fun then(e: Expr, env: Env?, k: (Any?) -> Unit) {
            val v = plain(e, env)
            if (v === CALLS) later(e, env, k) else k(v)
        }

        /** The same if [e] is not plain. */
        private fun later(e: Expr, env: Env?, k: (Any?) -> Unit) {
            todo = Todo(k, todo)
            calls = true
            next(e, env)
        }

        // ---- Calls, each the last thing in a step ----

        private fun call(fn: Any?, args: Array<Any?>, pos: Pos) {
            at = pos
            if (fn is Knowing) call(fn.of, arrayOf(*args, *fn.passed), pos)
            else if (fn is NativeFn) value = fn.enter(cx, args, pos)
            else if (todo == null) value = Code.tailCall(fn as Fn, args, pos)
            else {
                cx.depth++
                value = Code.force((fn as Fn).enter(cx, args, pos), cx)
                if (!cx.unwinding) cx.depth--
            }
        }

        private fun handle(e: Handle, env: Env?) {
            at = e.pos
            val clauses = Array(e.def.clauses.size) { i -> clause(e.def.clauses[i], e.clauses.first { it.op == e.def.clauses[i].op.name }, env) }
            val v = Handler.handle(e.def, Closure(emptyList(), e.inner, env), clauses, e.returnClause?.let { Closure(it.params, it.body, env) }, cx, e.pos)
            value = if (todo == null) v else Code.force(v, cx)
        }

        // ---- Expressions ----

        private fun eval(e: Expr, env: Env?) {
            val instead = e.instead
            if (instead != null) next(instead, env) else itself(e, env)
        }

        private fun itself(e: Expr, env: Env?) {
            when (e) {
                is Lit, is Name, is Lambda -> error("this is plain")
                is Itself -> itself(e.of, env)
                is Call -> callExpr(e, env)
                is Select -> then(e.target!!, env) { self ->
                    when (val m = e.member!!) {
                        is FieldMember -> value = (self as DataV).fields[m.index]
                        is FunMember -> {
                            val fn = knowing(value(m.target, e.name, env), e.passed, env)
                            arrange(params(m.target), arrayOf(self), null, true, known(m.target, fn)) { call(fn, shaped(it, e), e.pos) }
                        }
                        is CopyMember -> error("unreachable")
                    }
                }
                is Block -> block(e, env, 0)
                is If -> then(e.cond, env) { c -> if (c as Boolean) next(e.then, env) else if (e.otherwise != null) next(e.otherwise, env) else value = Unit }
                is Match -> then(e.subject, env) { arms(e, it, env, 0) }
                is ListExpr -> all(e.items, { it }, env, arrayOfNulls(e.items.size)) { value = persistentListOf(*it) }
                is TupleExpr -> all(e.items, { it }, env, arrayOfNulls(e.items.size)) { value = TupleV(it) }
                is Binary -> then(e.left, env) { l ->
                    when (e.op) {
                        "&&" -> if (l as Boolean) next(e.right, env) else value = false
                        "||" -> if (l as Boolean) value = true else next(e.right, env)
                        else -> then(e.right, env) { r -> value = binary(e.op, l, r, e.pos) }
                    }
                }
                is Unary -> then(e.operand, env) { value = negate(it) }
                is TryFinally -> {
                    at = e.pos
                    value = Operations.tryFinally(Closure(emptyList(), e.body, env), Closure(emptyList(), e.cleanup, env), cx, e.pos)
                }
                is Handle -> handle(e, env)
            }
        }

        /** Evaluates the [expr]s of [es] in this order into the end of [out], from number [from] on. */
        private fun <A> all(es: List<A>, expr: (A) -> Expr, env: Env?, out: Array<Any?>, from: Int = 0, k: (Array<Any?>) -> Unit) {
            val offset = out.size - es.size
            for (i in from until es.size) {
                val e = expr(es[i])
                val v = plain(e, env)
                if (v === CALLS) {
                    return later(e, env) {
                        out[i + offset] = it
                        all(es, expr, env, out, i + 1, k)
                    }
                }
                out[i + offset] = v
            }
            k(out)
        }

        private fun callExpr(e: Call, env: Env?) {
            val f = e.fn
            fun go(fn: Any?, target: Target?, given: Array<Any?>, hasSelf: Boolean) = all(e.args, { it.value }, env, given) {
                val name = f as? Name
                if (name?.typeTag != null && name.entryName == null) value = ActorNameV(given[0] as String, name.typeTag!!)
                else arrange(target?.let(::params), given, e.slots, hasSelf, target?.let { known(it, fn) }) { args ->
                    call(fn, if (name?.entryName != null) arrayOf(*args, name.entryName, name.typeTag) else if (f is Select) shaped(args, f) else args, e.pos)
                }
            }
            if (f is Select && f.target != null) then(f.target!!, env) { self ->
                when (val m = f.member!!) {
                    is FieldMember -> go((self as DataV).fields[m.index], null, arrayOfNulls(e.args.size), false)
                    is FunMember -> go(knowing(value(m.target, f.name, env), f.passed, env), m.target, arrayOfNulls<Any?>(e.args.size + 1).also { it[0] = self }, true)
                    is CopyMember -> all(e.args, { it.value }, env, arrayOfNulls(e.args.size)) { new ->
                        val fields = (self as DataV).fields.copyOf()
                        new.forEachIndexed { i, v -> fields[m.fields[i]] = v }
                        val make = m.ctor.make
                        if (make != null) call(function(make), fields, e.pos) else value = DataV(self.ctor, fields)
                    }
                }
            } else then(f, env) { fn -> go(fn, (f as? Name)?.target ?: (f as? Select)?.resolved, arrayOfNulls(e.args.size), false) }
        }

        private fun shaped(args: Array<Any?>, f: Select) = f.shape?.let {
            if (f.checks.isEmpty()) arrayOf(*args, it) else arrayOf(*args, it, f.checks.map(::function))
        } ?: args

        /** What the defaults of the parameters of [fn], which is [t], know besides the parameters before them. */
        private fun known(t: Target, fn: Any?): Env? {
            var env: Env? = null
            if (fn is Knowing) ((t as? DeclTarget)?.decl as? FunDecl)?.described?.forEachIndexed { i, name -> env = Env(name, fn.passed[i], env) }
            return env
        }

        /** Puts arguments where the parameters are and adds the defaults of those not given. */
        private fun arrange(params: List<Param>?, given: Array<Any?>, slots: IntArray?, hasSelf: Boolean, known: Env?, k: (Array<Any?>) -> Unit) {
            if (params == null || slots == null && given.size == params.size) return k(given)
            val args = arrayOfNulls<Any?>(params.size)
            args.fill(MISSING)
            val offset = if (hasSelf) 1 else 0
            for (i in given.indices) args[if (i < offset || slots == null) i else slots[i - offset] + offset] = given[i]
            defaults(params, args, 0, known, k)
        }

        private fun defaults(params: List<Param>, args: Array<Any?>, i: Int, before: Env?, k: (Array<Any?>) -> Unit) {
            if (i == params.size) return k(args)
            fun go(v: Any?) {
                args[i] = v
                defaults(params, args, i + 1, Env(params[i].name, v, before), k)
            }
            if (args[i] === MISSING) then(params[i].default!!, before, ::go) else go(args[i])
        }

        private fun arms(e: Match, v: Any?, env: Env?, from: Int) {
            for (i in from until e.arms.size) {
                val arm = e.arms[i]
                val m = match(arm.pattern, v, env)
                if (m === NO_MATCH) continue
                val inner = m as Env?
                if (arm.guard == null) return next(arm.body, inner)
                return then(arm.guard, inner) { if (it as Boolean) next(arm.body, inner) else arms(e, v, env, i + 1) }
            }
            throw noMatch(v, e.pos)
        }

        private fun block(b: Block, outer: Env?, from: Int) {
            var env = outer
            for (i in from until b.stmts.size) {
                val s = b.stmts[i]
                val e = when (s) { is ExprStmt -> s.expr; is Assign -> s.value; is Let -> s.value }
                if (s is ExprStmt && i == b.stmts.size - 1) return next(e, env)
                val here = env
                val v = plain(e, here)
                if (v === CALLS) return later(e, here) { block(b, after(s, it, here), i + 1) }
                env = after(s, v, here)
            }
            value = Unit
        }

        /** What is bound after [s], whose expression came to [v]. */
        private fun after(s: Stmt, v: Any?, env: Env?): Env? = when (s) {
            is ExprStmt -> env
            is Assign -> env.also { it.cell(s.name).value = v }
            is Let -> match(s.pattern, v, env).let { if (it === NO_MATCH) throw noMatch(v, s.pos) else it as Env? }
        }
    }

    private class Todo(val run: (Any?) -> Unit, val next: Todo?)

    companion object {
        private val CALLS = Any()
        private val MISSING = Any()

        /** `resume` in a tail-resumptive clause, whose result is what it resumes with. */
        private val RETURN = NativeFn({ _, a, _ -> a[0] })

        /** Compiled code calls these by their names. */
        internal val OPERATIONS: Map<String, Native> = mapOf(
            "Console.println" to Native { cx, a, pos -> Operations.println(cx, a[0], pos) },
            "Console.readLine" to Native { cx, _, pos -> Operations.readLine(cx, pos) },
            "Fail.fail" to Native { cx, a, pos -> Operations.fail(cx, a[0], pos) },
            "Clock.now" to Native { cx, _, pos -> Operations.now(cx, pos) },
            "Clock.sleep" to Native { cx, a, pos -> Operations.sleep(cx, a[0], pos) },
            "Random.nextInt" to Native { cx, a, pos -> Operations.nextInt(cx, a[0], pos) },
            "Shutdown.waitForStop" to Native { cx, _, pos -> Operations.waitForStop(cx, pos) },
            "Metrics.count" to Native { cx, a, pos -> Operations.count(cx, a[0], a[1], pos) },
            "Metrics.gauge" to Native { cx, a, pos -> Operations.gauge(cx, a[0], a[1], pos) },
            "Metrics.metrics" to Native { cx, _, pos -> Operations.metrics(cx, pos) },
            "Env.env" to Native { cx, a, pos -> Operations.env(cx, a[0], pos) },
            "Env.args" to Native { cx, _, pos -> Operations.args(cx, pos) },
            "Http.httpSend" to Native { cx, a, pos -> Operations.httpSend(cx, a[0], pos) },
            "Files.fileRead" to Native { cx, a, pos -> Operations.fileRead(cx, a[0], pos) },
            "Files.fileWrite" to Native { cx, a, pos -> Operations.fileWrite(cx, a[0], a[1], a[2], pos) },
            "Files.fileList" to Native { cx, a, pos -> Operations.fileList(cx, a[0], pos) },
            "Files.fileStat" to Native { cx, a, pos -> Operations.fileStat(cx, a[0], pos) },
            "Files.folderCreate" to Native { cx, a, pos -> Operations.folderCreate(cx, a[0], pos) },
            "Files.fileDelete" to Native { cx, a, pos -> Operations.fileDelete(cx, a[0], pos) },
            "Files.fileMove" to Native { cx, a, pos -> Operations.fileMove(cx, a[0], a[1], pos) },
            "Sync.fileSync" to Native { cx, a, pos -> Operations.fileSync(cx, a[0], pos) },
            "SimulatedDisk.simulatedDisk" to Native { cx, _, pos -> Operations.simulatedDisk(cx, pos) },
            "SimulatedDisk.keepDisk" to Native { cx, a, pos -> Operations.keepDisk(cx, a[0], pos) },
            "Gen.int" to Native { cx, a, pos -> Operations.genInt(cx, a[0], a[1], pos) },
            "Gen.bool" to Native { cx, _, pos -> Operations.genBool(cx, pos) },
            "Gen.oneOf" to Native { cx, a, pos -> Operations.genOneOf(cx, a[0], pos) },
            "Gen.string" to Native { cx, a, pos -> Operations.genString(cx, a[0], pos) },
            "Gen.list" to Native { cx, a, pos -> Operations.genList(cx, a[0], a[1], pos) },
            "Fiber.fork" to Native { cx, a, pos -> Operations.fork(cx, a[0], pos) },
            "Fiber.join" to Native { cx, a, pos -> Operations.join(cx, a[0], pos) },
            "Fiber.joinOption" to Native { cx, a, pos -> Operations.joinOption(cx, a[0], pos) },
            "Fiber.cancel" to Native { cx, a, pos -> Operations.cancel(cx, a[0], pos) },
            "Fiber.yield" to Native { cx, _, pos -> Operations.`yield`(cx, pos) },
            "Actor.receive" to Native { cx, _, pos -> Operations.receive(cx, pos) },
            "Actor.receiveWithin" to Native { cx, a, pos -> Operations.receiveWithin(cx, a[0], pos) },
            "Actor.self" to Native { cx, _, pos -> Operations.self(cx, pos) },
            "Actor.watch" to Native { cx, a, pos -> Operations.watch(cx, a[0], a[1], pos) },
            "Actors.send" to Native { cx, a, pos -> Operations.send(cx, a[0], a[1], pos) },
            "Actors.sendWithin" to Native { cx, a, pos -> Operations.sendWithin(cx, a[0], a[1], a[2], pos) },
            "Actors.spawn" to Native { cx, a, pos -> Operations.spawn(cx, a[0], a[1], a[2], pos) },
            "Cluster.node" to Native { cx, _, pos -> Operations.node(cx, pos) },
            "Cluster.nodes" to Native { cx, _, pos -> Operations.nodes(cx, pos) },
            "Cluster.lookup" to Native { cx, a, pos -> Operations.lookup(cx, a[0], pos) },
            "Cluster.members" to Native { cx, a, pos -> Operations.members(cx, a[0], pos) },
            "Cluster.register" to Native { cx, a, pos -> Operations.register(cx, a[0], a[1], pos) },
            "Cluster.joinGroup" to Native { cx, a, pos -> Operations.joinGroup(cx, a[0], pos) },
            "Cluster.spawnOn" to Native { cx, a, pos -> Operations.spawnOn(cx, a[0], a[1], a[2], pos) },
            "Network.partition" to Native { cx, a, pos -> Operations.partition(cx, a[0], a[1], pos) },
            "Network.heal" to Native { cx, a, pos -> Operations.heal(cx, a[0], a[1], pos) },
            "Network.stop" to Native { cx, a, pos -> Operations.stop(cx, a[0], pos) },
            "Network.crash" to Native { cx, a, pos -> Operations.crash(cx, a[0], pos) },
            "Network.restart" to Native { cx, a, pos -> Operations.restart(cx, a[0], pos) },
            "Network.freeze" to Native { cx, a, pos -> Operations.freeze(cx, a[0], a[1], pos) },
            "Network.shiftClock" to Native { cx, a, pos -> Operations.shiftClock(cx, a[0], a[1], pos) },
            "Supervision.startChild" to Native { cx, a, pos -> Operations.startChild(cx, a[0], a[1], pos) },
            "Supervision.haltChild" to Native { cx, a, pos -> Operations.haltChild(cx, a[0], pos) },
            "Supervision.restartChild" to Native { cx, a, pos -> Operations.restartChild(cx, a[0], a[1], pos) },
            "Supervision.releaseChild" to Native { cx, a, pos -> Operations.releaseChild(cx, a[0], a[1], pos) },
            "Supervision.uptime" to Native { cx, _, pos -> Operations.uptime(cx, pos) },
            "Supervision.incarnation" to Native { cx, a, pos -> Operations.incarnation(cx, a[0], pos) },
        )
    }
}

package korvai

import java.util.IdentityHashMap

// What the compiler does for the runtime korvai.rt, whose fibers have no thread to block (docs/runtime-rewrite.md, 4.2 and 4.3).
// A function pauses by saving its locals in a frame and returning. For that this finds out which calls can pause, gets
// their operands off the JVM's stack, and says which locals are still needed after each.

/** What compiled code runs on. */
enum class Platform {
    /** Fibers are virtual threads, see Runtime.kt. */
    THREADS,
    /** Fibers are tasks of `korvai.rt`. Not everything works there yet. */
    FIBERS,
}

/** The program uses something that [Platform.FIBERS] does not have yet. */
class NotYet(what: String, pos: Pos?) : RuntimeException("the new runtime does not have $what yet" + if (pos == null) "" else " (at $pos)")

/** Whether something whose effects are [row] can pause. All operations of the prelude's effects can, so that others get a turn. */
fun pauses(row: Ty): Boolean {
    val (ls, tail) = labels(row)
    // An open tail stands for effects that the function does not have.
    return tail is Var && !tail.open || ls.any { it.key !is EffectDecl || it.key.canPause }
}

val EffectDecl.canPause get() = !(tag.builtin && name == "Fail")

/**
 * Whether this very call can pause, in a function that can. Calling a function includes the tail calls that it leaves to its
 * caller.
 */
fun IrFun.pausesAt(e: Ir): Boolean = runsAt(e) || mayPause && when (e) {
    is ICall -> e.fn.pausable
    is ICallValue -> e.pauses
    is ICallNative -> e.pauses
    is ICallJava -> true
    is IPerform -> e.op.effect.canPause
    is IHandle -> e.body.fn.pausable || e.clauses.any { it.fn.pausable } || e.ret?.fn?.pausable == true
    is ITryFinally -> e.body.fn.pausable || e.cleanup.fn.pausable
    is IConcat -> e.parts.any { it.fn.pausable }
    else -> false
}

/** What runs a runtime inside the function that calls it, or a body that may do so. That handles all that waits in there, so no row shows it. */
val RUNS = setOf("RuntimeStack.run", "DeterministicRuntime.run", "forAllSeeds", "replay")

/**
 * Whether [e] comes to one of [RUNS]. Only a function value can still hide that, or a function that is known by its type alone. Then
 * whoever calls it waits without giving up its stack (`Worker.await`).
 */
private fun runsAt(e: Ir): Boolean = when (e) {
    is ICall -> e.fn.runs
    is ICallNative -> e.name in RUNS
    is IHandle -> e.body.fn.runs || e.clauses.any { it.fn.runs } || e.ret?.fn?.runs == true
    is ITryFinally -> e.body.fn.runs || e.cleanup.fn.runs
    is IConcat -> e.parts.any { it.fn.runs }
    else -> false
}

/** Finds out which of [functions] are [IrFun.pausable]. The others that they call are known. */
fun findPausable(functions: List<IrFun>) {
    do {
        var changed = false
        for (f in functions) if (!f.runs && any(f.body, ::runsAt)) {
            f.runs = true
            f.pausable = true
            changed = true
        }
        for (f in functions) if (!f.pausable && f.mayPause && any(f.body, f::pausesAt)) {
            f.pausable = true
            changed = true
        }
    } while (changed)
}

/** Whether [test] holds for [e] or something that is evaluated as part of it. */
private fun any(e: Ir, test: (Ir) -> Boolean): Boolean = test(e) || parts(e).any { any(it, test) }

private fun parts(e: Ir): List<Ir> = when (e) {
    is IConst, is IGet, is IGlobal, is ILambda, is IHandle, is ITryFinally, is IConcat -> emptyList()
    is IBlock -> e.stmts.mapNotNull { s -> when (s) { is IDo -> s.value; is ILet -> s.value; is IAssign -> s.value; is IDestructure -> null } } + e.result
    is IIf -> listOf(e.cond, e.then, e.otherwise)
    is IMatch -> e.arms.flatMap { listOfNotNull(it.guard, it.body) }
    is IListOf -> e.items
    is ITupleOf -> e.items
    is ICall -> e.args
    is ICallValue -> e.args + e.fn
    is ICallNative -> e.args
    is ICallJava -> e.args
    is INew -> e.args
    is IField -> listOf(e.value)
    is IActorName -> listOf(e.name)
    is IPerform -> e.args
    is IBinary -> listOf(e.left, e.right)
    is IUnary -> listOf(e.operand)
}

// ---- Operands ----

/**
 * Puts operands into variables of their own if one of them or a later one can pause: where that goes on again, nothing is left of
 * the JVM's stack. After this, whatever can pause is evaluated with nothing on it.
 */
class Spill(private val f: IrFun) {
    /** Those that contain something that can pause. */
    private val pausing = IdentityHashMap<Ir, Unit>()

    fun spilled(): Ir = expr(f.body)

    private fun Ir.marked(yes: Boolean): Ir = also { if (yes) pausing[it] = Unit }
    private fun Ir.marked(vararg parts: Ir) = marked(parts.any { it in pausing })

    private fun expr(e: Ir): Ir = when (e) {
        is IConst, is IGet, is IGlobal, is ILambda -> e
        is IHandle, is ITryFinally, is IConcat -> e.marked(f.pausesAt(e))
        is IBlock -> {
            var any = false
            val stmts = e.stmts.map { s ->
                fun value(v: Ir) = expr(v).also { any = any || it in pausing }
                when (s) {
                    is IDo -> IDo(value(s.value))
                    is ILet -> ILet(s.local, value(s.value))
                    is IAssign -> IAssign(s.local, value(s.value))
                    is IDestructure -> s
                }
            }
            val result = expr(e.result)
            IBlock(stmts, result).marked(any || result in pausing)
        }
        is IIf -> {
            val (cond, then, otherwise) = parts(e).map(::expr)
            IIf(cond, then, otherwise).marked(cond, then, otherwise)
        }
        is IMatch -> {
            val arms = e.arms.map { IrArm(it.steps, it.guard?.let(::expr), expr(it.body)) }
            IMatch(e.subject, arms, e.pos).marked(arms.any { it.body in pausing || it.guard != null && it.guard in pausing })
        }
        is IListOf -> operands(e, e.items) { IListOf(it) }
        is ITupleOf -> operands(e, e.items) { ITupleOf(it) }
        is ICall -> operands(e, e.args) { ICall(e.fn, it, e.pos) }
        is ICallValue -> operands(e, listOf(e.fn) + e.args) { ICallValue(it[0], it.drop(1), e.pos, e.pauses) }
        is ICallNative -> operands(e, e.args) { ICallNative(e.name, it, e.pos, e.pauses) }
        is ICallJava -> operands(e, e.args) { ICallJava(e.call, it, e.pos) }
        is INew -> operands(e, e.args) { INew(e.ctor, e.owner, it) }
        is IField -> operands(e, listOf(e.value)) { IField(it[0], e.ctor, e.owner, e.index) }
        is IActorName -> operands(e, listOf(e.name)) { IActorName(it[0], e.type) }
        is IPerform -> operands(e, e.args) { IPerform(e.op, e.owner, it, e.pos) }
        is IUnary -> operands(e, listOf(e.operand)) { IUnary(e.kind, it[0]) }
        is IBinary -> if (e.op == "&&" || e.op == "||") {
            // These are jumps, with nothing on the stack.
            val left = expr(e.left)
            val right = expr(e.right)
            IBinary(e.op, e.kind, left, right, e.pos).marked(left, right)
        } else operands(e, listOf(e.left, e.right)) { IBinary(e.op, e.kind, it[0], it[1], e.pos) }
    }

    private fun operands(e: Ir, before: List<Ir>, make: (List<Ir>) -> Ir): Ir {
        val items = before.map(::expr)
        val last = items.indexOfLast { it in pausing }
        if (last < 0) return make(items).marked(f.pausesAt(e))
        val stmts = ArrayList<IrStmt>()
        val rest = items.mapIndexed { i, x ->
            if (i > last || isFixed(x)) x else Local("operand", kindOf(x)).let {
                stmts += ILet(it, x)
                IGet(it)
            }
        }
        return IBlock(stmts, make(rest)).marked(true)
    }

    /** Whether it makes no difference when [e] is evaluated. */
    private fun isFixed(e: Ir) = e is IConst || e is ILambda || e is IGet && !e.local.mutable
}

/** How the value of [e] is best held. */
private fun kindOf(e: Ir): Kind = when (e) {
    is IConst -> when (e.value) { is Long -> Kind.INT; is Double -> Kind.DOUBLE; is Boolean -> Kind.BOOL; else -> Kind.REF }
    is IGet -> e.local.kind
    is ICall -> e.fn.result
    is IField -> kind(e.ctor.paramTypes[e.index])
    is IBlock -> kindOf(e.result)
    is IIf -> common(listOf(e.then, e.otherwise))
    is IMatch -> common(e.arms.map { it.body })
    is IBinary -> if (e.op in ARITHMETIC) e.kind else Kind.BOOL
    is IUnary -> e.kind
    else -> Kind.REF
}

private fun common(es: List<Ir>) = es.map(::kindOf).distinct().singleOrNull() ?: Kind.REF

val ARITHMETIC = setOf("+", "-", "*", "/", "%")

// ---- Variables ----

/**
 * What is needed later in [f], found from its end to its start, in which this has to follow [Emit] exactly. The JVM checks that:
 * a variable that is missing here has no value where it is used.
 */
class Liveness(private val f: IrFun) {
    /** The variables that are used after a call that can pause, in an order that is always the same. */
    val after = IdentityHashMap<Ir, Set<Local>>()

    /** Those that are used after the start. */
    var start: Set<Local> = emptySet()
        private set

    /** It makes calls that take stack, and may be part of a recursion. */
    var isDeep = false
        private set

    init {
        // A tail call of itself goes back to the start.
        do {
            val last = start
            start = before(f.body, emptySet(), true)
        } while (start != last)
    }

    private fun all(es: List<Ir>, after: Set<Local>) = es.foldRight(after) { e, live -> before(e, live) }

    /** What is needed before [e], if [after] is needed after it. */
    private fun before(e: Ir, after: Set<Local>, tail: Boolean = false): Set<Local> {
        if (f.pausesAt(e)) {
            this.after[e] = after
            if (e !is IPerform && !(tail && (e is ICall || e is ICallValue))) isDeep = true
        }
        return when (e) {
            is IConst, is IGlobal -> after
            is IGet -> after + e.local
            is ILambda -> after + e.captured
            is IHandle -> (listOfNotNull(e.body, e.ret) + e.clauses).fold(after) { live, l -> live + l.captured }
            is ITryFinally -> after + e.body.captured + e.cleanup.captured
            is IConcat -> e.parts.fold(after) { live, l -> live + l.captured }
            is IBlock -> e.stmts.foldRight(before(e.result, after, tail)) { s, live -> before(s, live) }
            is IIf -> before(e.cond, before(e.then, after, tail) + before(e.otherwise, after, tail))
            is IMatch -> e.arms.foldRight(setOf(e.subject)) { arm, next ->
                val body = before(arm.body, after, tail)
                steps(arm.steps, if (arm.guard == null) body else before(arm.guard, body + next)) + next
            }
            is ICall -> if (tail && e.fn === f) all(e.args, start - f.params.filterIndexed { i, p -> (e.args[i] as? IGet)?.local !== p }.toSet())
            else all(e.args, after)
            is ICallValue -> before(e.fn, all(e.args, after))
            is IBinary -> if (e.op == "&&" || e.op == "||") before(e.left, before(e.right, after) + after) else all(parts(e), after)
            else -> all(parts(e), after)
        }
    }

    private fun before(s: IrStmt, after: Set<Local>): Set<Local> = when (s) {
        is IDo -> before(s.value, after)
        is ILet -> before(s.value, after - s.local)
        is IAssign -> before(s.value, if (s.local.inCell) after + s.local else after - s.local)
        is IDestructure -> steps(s.steps, after) + s.value
    }

    private fun steps(steps: List<Step>, after: Set<Local>) = steps.foldRight(after) { s, live ->
        when (s) {
            is TestCtor -> live + s.value
            is TestLit -> live + s.value
            is Take -> live - s.into + s.from
            is Rename -> live - s.into + s.from
        }
    }
}

// ---- Frames ----

/** A place in a function at which it goes on after a pause: after the call at [pos], or at the start if [result] is null. */
class Site(val live: List<Local>, val result: Kind?, val pos: Pos)

/** What is in the frames of one function. Each of its [sites] has the variables that it needs in fields of their kinds. */
class FrameClass(sites: List<Site>) {
    /** How many fields there are of each kind. */
    val fields: Map<Kind, Int> = Kind.entries.associateWith { k -> sites.maxOf { s -> s.live.count { it.stored == k } } }

    companion object {
        /** The variables of [s], each with its field. */
        fun places(s: Site): List<Pair<Local, String>> {
            val next = IntArray(Kind.entries.size)
            return s.live.map { it to field(it.stored, next[it.stored.ordinal]++) }
        }

        fun field(k: Kind, i: Int) = k.name.lowercase() + i
    }
}

/** How a variable is kept in a frame, where a [Cell] is an object like others. */
val Local.stored get() = if (inCell) Kind.REF else kind

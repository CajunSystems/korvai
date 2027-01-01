package korvai

// The compiler's intermediate representation: expressions with every name resolved to a variable or function, every
// capture explicit, handled computations and clauses turned into functions, and patterns into steps.

/** How a value is held: unboxed if its static type says what it is, and otherwise as an object. */
enum class Kind { INT, DOUBLE, BOOL, REF }

/** A variable of one function. If it is a `var` that some function captures, it lives in a [Cell]. */
class Local(val name: String, val kind: Kind, val mutable: Boolean = false, var inCell: Boolean = false)

/** A static method. [captures] come first, then the context, then [params]. */
class IrFun(val owner: String, val name: String, val captures: List<Local>, val params: List<Local>, val result: Kind, val pos: Pos) {
    lateinit var body: Ir

    /** Lambdas are called through [Fn], so they always return an object. */
    var isLambda = false

    /**
     * Its row has effects that can pause, or it can be part of a recursion, which has to leave the stack when it gets deep. If not, nothing in
     * it pauses, though it may call what does elsewhere.
     */
    var mayPause = false

    /** It runs a whole runtime, so it pauses whatever its row says. */
    var runs = false

    /** Calling it can pause. */
    var pausable = false

    /** May return a [TailCall] instead of a result, which the caller has to [force]. */
    var bounces = false

    /** The functions that this one tail-calls and that may tail-call it in turn. */
    var mutual: Set<IrFun> = emptySet()
}

sealed class Ir

class IConst(val value: Any) : Ir()
class IGet(val local: Local) : Ir()
class IGlobal(val decl: ValDecl, val owner: String) : Ir()
class IBlock(val stmts: List<IrStmt>, val result: Ir) : Ir()
class IIf(val cond: Ir, val then: Ir, val otherwise: Ir) : Ir()
class IMatch(val subject: Local, val arms: List<IrArm>, val pos: Pos) : Ir()
class IListOf(val items: List<Ir>) : Ir()

/** A list too long for one method: [parts] make pieces of it, in order. */
class IConcat(val parts: List<ILambda>, val pos: Pos) : Ir()
class ITupleOf(val items: List<Ir>) : Ir()

class ICall(val fn: IrFun, val args: List<Ir>, val pos: Pos) : Ir()
class ICallValue(val fn: Ir, val args: List<Ir>, val pos: Pos) : Ir()
/** [pauses] says whether it can, by its type. */
class ICallNative(val name: String, val args: List<Ir>, val pos: Pos, val pauses: Boolean) : Ir()
class ICallJava(val call: JavaCall, val args: List<Ir>, val pos: Pos) : Ir()
class INew(val ctor: CtorDecl, val owner: String, val args: List<Ir>) : Ir()
class IField(val value: Ir, val ctor: CtorDecl, val owner: String, val index: Int) : Ir()
class IActorName(val name: Ir, val type: String) : Ir()

/** A function value; [captured] are the variables here that become the captures of [fn]. */
class ILambda(val fn: IrFun, val captured: List<Local>) : Ir()

class IPerform(val op: OpDecl, val owner: String, val args: List<Ir>, val pos: Pos) : Ir()

/** [clauses] are in the order of the effect's operations. */
class IHandle(val def: HandlerDef, val body: ILambda, val clauses: List<ILambda>, val ret: ILambda?, val pos: Pos) : Ir() {
    lateinit var effect: EffectDecl
    lateinit var owner: String
}
class ITryFinally(val body: ILambda, val cleanup: ILambda, val pos: Pos) : Ir()

/** Both sides are of [kind]; the result is too, or a BOOL for comparisons. */
class IBinary(val op: String, val kind: Kind, val left: Ir, val right: Ir, val pos: Pos) : Ir()
class IUnary(val kind: Kind, val operand: Ir) : Ir()

sealed class IrStmt
class IDo(val value: Ir) : IrStmt()
class ILet(val local: Local, val value: Ir) : IrStmt()
class IAssign(val local: Local, val value: Ir) : IrStmt()
class IDestructure(val value: Local, val steps: List<Step>, val pos: Pos) : IrStmt()

class IrArm(val steps: List<Step>, val guard: Ir?, val body: Ir)

/** Part of matching a pattern. */
sealed class Step
class TestCtor(val value: Local, val ctor: CtorDecl, val owner: String) : Step()

/** That a `RuleError` is of the type with the id [type]. */
class TestType(val value: Local, val type: String) : Step()
class TestLit(val value: Local, val literal: Any) : Step()

/** Takes a field into a new variable, or an item of a tuple if [ctor] is null. [owner] is the module of [ctor]. */
class Take(val into: Local, val from: Local, val index: Int, val ctor: CtorDecl?, val owner: String) : Step()

/** That a list has [size] items, or at least that many if there can be [more]. */
class TestList(val value: Local, val size: Int, val more: Boolean) : Step()
class TakeItem(val into: Local, val from: Local, val index: Int) : Step()

/** All but the first [count] items of a list. */
class TakeRest(val into: Local, val from: Local, val count: Int) : Step()
class Rename(val into: Local, val from: Local) : Step()

/** What the tail positions of [e] are, innermost first come last. */
fun tails(e: Ir): Sequence<Ir> = when (e) {
    is IBlock -> tails(e.result)
    is IIf -> tails(e.then) + tails(e.otherwise)
    is IMatch -> e.arms.asSequence().flatMap { tails(it.body) }
    else -> sequenceOf(e)
}

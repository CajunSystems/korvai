package korvai

// ---- Types as written ----

sealed interface TypeExpr
data class NamedType(val name: String, val args: List<TypeExpr>) : TypeExpr
data class TupleType(val items: List<TypeExpr>) : TypeExpr
/** `A | B`, which can only be what a `Fail` in a row can be. */
data class ErrorTypes(val items: List<TypeExpr>) : TypeExpr
data class FunType(val params: List<TypeExpr>, val result: TypeExpr, val row: Row?) : TypeExpr

/** A row given as a type argument, as in `ChildSpec[e]`. */
data class RowArg(val row: Row) : TypeExpr

/** `{Console, Fail[E] | e}`. A bare `/ e` has no effects and only a tail. */
data class Row(val effects: List<NamedType>, val tail: String?) {
    /** Whether it is `_`, for which the compiler finds out what it is. */
    val isInferred get() = tail == "_" && effects.isEmpty()
}

// ---- Declarations ----

/** `import a.b.{X, y}` takes public names from `a/b.krv`. */
class Import(val path: List<String>, val names: List<Pair<String, Pos>>, val pos: Pos)

/** [json] is what JSON calls it, if that is written. Only a field can have it. */
class Param(val name: String, val type: TypeExpr?, default: Expr?, val pos: Pos, val json: String? = null) {
    /** The [Checker] gives one to the parameter that stands for the varargs of a Java method. */
    var default = default
        internal set

    /** Its type, for a lambda's parameter; filled in by the [Checker]. */
    var ty: Ty? = null
}

sealed interface Decl {
    val name: String
    val pos: Pos
    val isPub: Boolean
}

/** What a function can say that the types have which one of its type parameters stands for, as in `[A: Json]`. Programs cannot add any. */
enum class Constraint(val word: String) { JSON("Json") }

/**
 * [constraints] has the type parameters with one. [body] is null for an `extern` function, which Kotlin implements, or Java if [java] is set. [receiver] is set for
 * built-in methods.
 */
class FunDecl(
    override val name: String, val receiver: String?, val typeParams: List<String>, val params: List<Param>,
    val result: TypeExpr?, val row: Row?, val body: Expr?, override val pos: Pos, override val isPub: Boolean, val java: JavaFun? = null,
    val constraints: Map<String, Set<Constraint>> = emptyMap(),
) : Decl {
    val fullName get() = if (receiver == null) name else "$receiver.$name"

    /** Whether nobody has written its row. Without a result type it says nothing about either, and with one it is pure. */
    val infersRow get() = body != null && (row?.isInferred ?: (result == null))

    /** Set for the [CtorDecl.check] and [CtorDecl.make] of a constructor with rules. */
    var ruled: CtorDecl? = null

    /** The variables with what it gets about its type parameters with `Json`. They come after its parameters. */
    val described = typeParams.filter { Constraint.JSON in constraints[it].orEmpty() }.map(Described::variable)

    /** What errors call it. */
    val shown get() = ruled?.let { if (it.check === this) "a rule of ${it.name}" else "'${it.name}'" } ?: "'$name'"

    /** Filled in by the [Checker]. */
    lateinit var signature: TFun
}

/** [isValue] is set for a record that is just its one field, which is how JSON has it. */
class CtorDecl(override val name: String, val params: List<Param>, val isRecord: Boolean, override val pos: Pos, val isValue: Boolean = false) : Decl {
    lateinit var type: TypeDecl

    /** What JSON calls it, if that is written. */
    var json: String? = null

    /** Whether it takes the JSON whose name none of the others has, as `as _` says. */
    var isRest = false

    /** Its rules as they are written, for nodes to compare. */
    var rules = emptyList<String>()

    /** For each of [rules] what comes after its `else`, or null, and where. */
    var errors = emptyList<Pair<Expr?, Pos>>()

    /** If it has [rules], takes the fields and gives a list for each rule, with an error in it if that is broken. The [Parser] makes it, as all the rest here. */
    var check: FunDecl? = null

    /** What the program calls to make one, unless the compiler has checked already that this one is good. It fails if a rule is broken. */
    var make: FunDecl? = null

    /** The types of its parameters, filled in by the [Checker]. */
    lateinit var paramTypes: List<Ty>
    override val isPub get() = type.isPub
    val tag by lazy { Ctor(name, params.size, type.id, type.shape) }
}

/** The name of a Java class, as written. */
class JavaName(val name: String, val pos: Pos)

/** What a function in `extern "a.b.C" { ... }` stands for: [member] of the class [owner], or a constructor if that is `new`. */
class JavaFun(val owner: JavaName, val member: String) {
    /** Filled in by the [Checker]. */
    lateinit var call: JavaCall

    /** Whether it is, as it is not after an error. */
    val isBound get() = ::call.isInitialized
}

/** An `extern` type has no constructors. If it stands for a class of Java, [java] says which. */
class TypeDecl(
    override val name: String, val typeParams: List<String>, val ctors: List<CtorDecl>,
    override val pos: Pos, override val isPub: Boolean, val java: JavaName? = null,
) : Decl {
    init {
        ctors.forEach { it.type = this }
    }

    /** What comes after `by`: the field of the JSON that says which constructor it is. */
    var tag: String? = null

    /** The name with its module. This and [shape] are filled in by the [Checker]. */
    lateinit var id: String

    /** See [Ctor.shape]. */
    lateinit var shape: String
}

/** [value] is null for an `extern` value. */
class ValDecl(
    override val name: String, val type: TypeExpr?, val value: Expr?, override val pos: Pos, override val isPub: Boolean,
) : Decl
/** A `test` or `property` block. */
class TestDecl(override val name: String, val body: Expr, override val pos: Pos) : Decl {
    override val isPub get() = false
}

class OpDecl(
    val name: String, val typeParams: List<String>, val params: List<Param>,
    val result: TypeExpr, val row: Row?, val pos: Pos,
) {
    lateinit var effect: EffectDecl
    val tag by lazy { Op(effect.tag, name, effect.ops.indexOf(this)) }
}

class EffectDecl(
    override val name: String, val typeParams: List<String>, val ops: List<OpDecl>,
    override val pos: Pos, override val isPub: Boolean,
) : Decl {
    init {
        ops.forEach { it.effect = this }
    }
    val tag = EffectTag(name, isPub && pos.file == Natives.PRELUDE)
    fun op(name: String) = ops.firstOrNull { it.name == name }
}

// ---- Expressions ----

sealed class Expr {
    abstract val pos: Pos

    /** Filled in by the [Checker]. */
    var ty: Ty? = null

    /** What to run in place of this, such as a [Handle] for a `recover` that only takes some types. Filled in by the [Checker]. */
    var instead: Expr? = null
}

/** [of], but not what is [instead] of it. Made by the [Checker]. */
class Itself(val of: Expr) : Expr() {
    override val pos get() = of.pos
}

class Lit(val value: Any, override val pos: Pos) : Expr()

/** What a name refers to, filled in by the [Resolver]. */
sealed interface Target
data object LocalTarget : Target
class DeclTarget(val decl: Decl) : Target
class OpTarget(val op: OpDecl) : Target

/**
 * What is known at some place about the JSON of a type. A function gets one for each of its type parameters with `Json`, after all other
 * arguments. The [Checker] fills it in once it knows the type.
 */
class Described {
    /** That of the [JsonShape], and if there are no [gaps], after [OF] the name that the type has in an `Invalid`. */
    lateinit var text: String
    var checks = emptyList<FunDecl>()

    /** The variables with what the function around this place got. The [text] has a number for each. */
    var gaps = emptyList<String>()

    /** If there are [gaps], the name in pieces, where a number stands for that of what is in the gap. */
    var name = emptyList<Any>()

    /** Whether it is nothing but what the function around this place got. */
    val isPassedOn get() = text == "?0."

    companion object {
        /** The variable with what a function got for its type parameter [p]. No program can write it. */
        fun variable(p: String) = "the JSON of $p"
    }
}

class Name(val name: String, override val pos: Pos) : Expr() {
    var typeArgs: List<TypeExpr>? = null
    var target: Target? = null

    /** What the type and row parameters of [target] stand for here; filled in by the [Checker]. */
    var vars: Map<Rigid, Ty>? = null

    /** What [target] needs to know about JSON, as arguments after all others. */
    var passed = emptyList<Described>()

    /** For a call of `actorName[M]`, identifies the structure of `M`, and for `entry`, of its argument and messages. */
    var typeTag: String? = null

    /** For a call of `entry`, what nodes call it: the val that it is the value of, with its module. */
    var entryName: String? = null
}

class Arg(val name: String?, var value: Expr)
class Call(val fn: Expr, val args: List<Arg>, override val pos: Pos) : Expr() {
    /** Which parameter each argument is for, `value` in `value.name(...)` not counted. Set if it is not the obvious one. */
    var slots: IntArray? = null

}

/**
 * `target.name`. [target] is null once the resolver finds that it is an effect name (`Console.println`),
 * in which case [resolved] is the operation. Otherwise [resolved] is what `name` means as a function, for
 * `target.name(args)` as `name(target, args)`, and the checker decides from the type which [member] it is.
 */
class Select(var target: Expr?, val name: String, override val pos: Pos) : Expr() {
    var typeArgs: List<TypeExpr>? = null
    var resolved: Target? = null

    /** What to say if [resolved] is used, as the name could mean something else as well. */
    var ambiguity: String? = null

    /** The same as for a [Name]. */
    var vars: Map<Rigid, Ty>? = null
    var member: Member? = null

    /** The same as for a [Name], and for a method that reads or makes JSON, what [shape] and [checks] are if the type has type parameters in it. */
    var passed = emptyList<Described>()

    /** For a method that reads or makes JSON, the [JsonShape] of the type that it does this for. It is one more argument. */
    var shape: String? = null

    /** Those that check the types with rules in there. They are one more argument, if there are any. */
    var checks = emptyList<FunDecl>()
}

sealed interface Member
class FieldMember(val index: Int, val ctor: CtorDecl) : Member
class FunMember(val target: Target) : Member

/** `value.copy(name = ...)` of a record, which is only ever called. Argument number i is for the field number `fields[i]`. */
class CopyMember(val ctor: CtorDecl, val fields: IntArray) : Member

/** If it is written as [cases], such as `{ x: A -> 1 }` with `y: B -> 2` on the next line, its [body] is the [Match] of its parameter with them. */
class Lambda(val params: List<Param>, val body: Expr, override val pos: Pos, val cases: Boolean = false) : Expr()
class Block(val stmts: List<Stmt>, override val pos: Pos) : Expr()
class If(val cond: Expr, val then: Expr, val otherwise: Expr?, override val pos: Pos) : Expr() {
    /** Where its `{` is, if that was most likely meant for a function in the condition, as in `if f { x } == y { z }`. */
    var brace: Pos? = null
}

/** What is wrong if [e] begins with an `if` whose `{` was meant for a function, and there is a mistake in it. */
fun braceInHead(e: Expr): KorvaiError? {
    var first = e
    while (first is Binary) first = first.left
    return (first as? If)?.brace?.let { KorvaiError(it, "a function in braces cannot be passed here: '{' opens the body of the 'if'", "put the call in parentheses, as in if (f { x }) == y { ... }") }
}

/** The same for `match f { x -> y } { z -> w }`, which calls what the `match` with a single case gives with a function. */
fun braceInHead(e: Call): KorvaiError? {
    val first = (e.fn as? Match)?.takeIf { e.args.singleOrNull()?.value is Lambda }?.arms?.singleOrNull() ?: return null
    return KorvaiError(first.pattern.pos, "a function in braces cannot be passed here: the first '{' opens the body of the 'match'", "put the call in parentheses, as in match (f { x -> y }) { ... }")
}
class Match(val subject: Expr, val arms: List<Arm>, override val pos: Pos) : Expr()
class Arm(val pattern: Pattern, val guard: Expr?, val body: Expr)
class ListExpr(val items: List<Expr>, override val pos: Pos) : Expr()
class TupleExpr(val items: List<Expr>, override val pos: Pos) : Expr()
class Binary(val op: String, val left: Expr, val right: Expr, override val pos: Pos) : Expr()
class Unary(val op: String, val operand: Expr, override val pos: Pos) : Expr()
class TryFinally(val body: Expr, val cleanup: Expr, override val pos: Pos) : Expr()

class Clause(val op: String, val params: List<String>, val body: Expr, val pos: Pos) {
    /** See [ClauseDef.tailResumptive]. */
    var tailResumptive = false
}
class Handle(
    val body: Expr, val effect: String, val effectArgs: List<TypeExpr>, val clauses: List<Clause>,
    val returnClause: Clause?, override val pos: Pos,
) : Expr() {
    lateinit var decl: EffectDecl

    /** See [HandlerDef.serial]. */
    var serial = false

    /** See [HandlerDef.changes]. */
    var changes = emptyList<String>()

    /** `resume` is not only called by the clauses themselves, but also by functions or handled computations in them. */
    var resumeEscapes = false

    /** See [HandlerDef.takes]. */
    var only: String? = null

    /** Runs first in the body. */
    var mark: Let? = null

    /** What to run as the body. */
    val inner get() = mark?.let { Block(listOf(it, ExprStmt(body)), body.pos).also { b -> b.ty = body.ty } } ?: body

    val def by lazy {
        HandlerDef(decl.tag, serial, decl.ops.map { op ->
            val c = clauses.first { it.op == op.name }
            ClauseDef(op.tag, c.tailResumptive, c.tailResumptive && isSimple(c.body), c.pos)
        }.toTypedArray(), only, changes.toTypedArray())
    }
}

/** Whether [e] certainly neither blocks nor performs an effect. Only known once [e] is checked. */
private fun isSimple(e: Expr): Boolean = when (e) {
    is Itself -> false
    is Lit, is Name, is Lambda -> true
    is Select -> e.target?.let(::isSimple) == true && isSimple(e.member)
    is Call -> e.args.all { isSimple(it.value) } && when (val f = e.fn) {
        is Name -> f.target == LocalTarget && f.name == "resume" || (f.target as? DeclTarget)?.decl is CtorDecl
        is Select -> isSimple(f) && f.member !is FieldMember
        else -> false
    }
    is Block -> e.stmts.all { s ->
        isSimple(when (s) { is ExprStmt -> s.expr; is Let -> s.value; is Assign -> s.value })
    }
    is If -> isSimple(e.cond) && isSimple(e.then) && e.otherwise?.let(::isSimple) != false
    is Match -> isSimple(e.subject) && e.arms.all { a -> isSimple(a.body) && a.guard?.let(::isSimple) != false }
    is ListExpr -> e.items.all(::isSimple)
    is TupleExpr -> e.items.all(::isSimple)
    is Binary -> isSimple(e.left) && isSimple(e.right)
    is Unary -> isSimple(e.operand)
    is TryFinally, is Handle -> false
}

private fun isSimple(m: Member?): Boolean = when (m) {
    null -> false
    is FieldMember -> true
    is CopyMember -> m.ctor.make == null
    // A built-in method that is not given a function and cannot fail.
    is FunMember -> ((m.target as? DeclTarget)?.decl as? FunDecl)?.let { d -> d.body == null && d.receiver != null && d.row == null && d.params.none { it.type is FunType } && d.receiver in PURE_TYPES } == true
}

private val PURE_TYPES = setOf("Any", "Int", "Double", "String", "List", "Map")

// ---- Statements ----

sealed interface Stmt {
    val pos: Pos
}
class Let(val pattern: Pattern, val mutable: Boolean, val type: TypeExpr?, val value: Expr, override val pos: Pos) : Stmt
class Assign(val name: String, val value: Expr, override val pos: Pos) : Stmt
class ExprStmt(val expr: Expr) : Stmt {
    override val pos get() = expr.pos
}

// ---- Patterns ----

sealed interface Pattern {
    val pos: Pos
}
class WildPat(override val pos: Pos) : Pattern
class VarPat(val name: String, override val pos: Pos) : Pattern {
    var ty: Ty? = null
}
class LitPat(val value: Any, override val pos: Pos) : Pattern {
    /** See [CtorPat.onAny]. */
    var onAny = false
}
/** Of a `RuleError` that is of the type [type], or of an error in a function for `recover`, where the type is [written] in full. [inner] is a [VarPat] for it, or a [WildPat]. */
class TypePat(val inner: Pattern, val type: String, override val pos: Pos, val written: TypeExpr? = null) : Pattern {
    /** Whether it is in the parentheses of `{ (a: A, b: B) -> ... }`, where most mean the types of two parameters. */
    var inParams = false
    /** Filled in by the [Checker]. */
    lateinit var decl: TypeDecl

    /** What tells it from others in a set of errors, see [idOf]. */
    var id: Any? = null

    /** What [isOf] compares. */
    val typeId get() = (id as? InvalidId)?.id ?: decl.id

    /** For a `RuleError[T]`, the `T`. */
    var of: Ty? = null
}
class TuplePat(val items: List<Pattern>, override val pos: Pos) : Pattern

/** Of a list with exactly these [items], or with these at its start if there is a [rest]: a [VarPat] for all others, or a [WildPat]. */
class ListPat(val items: List<Pattern>, val rest: Pattern?, override val pos: Pos) : Pattern
class CtorPat(val name: String, var args: List<Pattern>, override val pos: Pos) : Pattern {
    lateinit var ctor: CtorDecl

    /** The value matched has type `Any`, so no set of constructors is exhaustive. */
    var onAny = false
}

package weft

// ---- Types as written ----

sealed interface TypeExpr
data class NamedType(val name: String, val args: List<TypeExpr>) : TypeExpr
data class TupleType(val items: List<TypeExpr>) : TypeExpr
data class FunType(val params: List<TypeExpr>, val result: TypeExpr, val row: Row?) : TypeExpr

/** A row given as a type argument, as in `ChildSpec[e]`. */
data class RowArg(val row: Row) : TypeExpr

/** `{Console, Fail[E] | e}`. A bare `/ e` has no effects and only a tail. */
data class Row(val effects: List<NamedType>, val tail: String?)

// ---- Declarations ----

/** `import a.b.{X, y}` takes public names from `a/b.weft`. */
class Import(val path: List<String>, val names: List<Pair<String, Pos>>, val pos: Pos)

class Param(val name: String, val type: TypeExpr?, val default: Expr?, val pos: Pos)

sealed interface Decl {
    val name: String
    val pos: Pos
    val isPub: Boolean
}

/** [body] is null for an `extern` function, which Kotlin implements. [receiver] is set for built-in methods. */
class FunDecl(
    override val name: String, val receiver: String?, val typeParams: List<String>, val params: List<Param>,
    val result: TypeExpr?, val row: Row?, val body: Expr?, override val pos: Pos, override val isPub: Boolean,
) : Decl {
    val fullName get() = if (receiver == null) name else "$receiver.$name"
}

class CtorDecl(override val name: String, val params: List<Param>, val isRecord: Boolean, override val pos: Pos) : Decl {
    lateinit var type: TypeDecl
    override val isPub get() = type.isPub
}

/** An `extern` type has no constructors. */
class TypeDecl(
    override val name: String, val typeParams: List<String>, val ctors: List<CtorDecl>,
    override val pos: Pos, override val isPub: Boolean,
) : Decl {
    init {
        ctors.forEach { it.type = this }
    }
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
}

class EffectDecl(
    override val name: String, val typeParams: List<String>, val ops: List<OpDecl>,
    override val pos: Pos, override val isPub: Boolean,
) : Decl {
    init {
        ops.forEach { it.effect = this }
    }
    fun op(name: String) = ops.firstOrNull { it.name == name }
}

// ---- Expressions ----

sealed class Expr {
    abstract val pos: Pos
}

class Lit(val value: Any, override val pos: Pos) : Expr()

/** What a name refers to, filled in by the [Resolver]. */
sealed interface Target
data object LocalTarget : Target
class DeclTarget(val decl: Decl) : Target
class OpTarget(val op: OpDecl) : Target

class Name(val name: String, override val pos: Pos) : Expr() {
    var typeArgs: List<TypeExpr>? = null
    var target: Target? = null

    /** For a call of `actorName[M]`, identifies the structure of `M`. */
    var typeTag: String? = null
}

class Arg(val name: String?, val value: Expr)
class Call(val fn: Expr, val args: List<Arg>, override val pos: Pos) : Expr()

/**
 * `target.name`. [target] is null once the resolver finds that it is an effect name (`Console.println`),
 * in which case [resolved] is the operation. Otherwise [resolved] is what `name` means as a function, for
 * `target.name(args)` as `name(target, args)`, and the checker decides from the type which [member] it is.
 */
class Select(var target: Expr?, val name: String, override val pos: Pos) : Expr() {
    var typeArgs: List<TypeExpr>? = null
    var resolved: Target? = null
    var member: Member? = null
}

sealed interface Member
class FieldMember(val index: Int) : Member
class FunMember(val target: Target) : Member

class Lambda(val params: List<Param>, val body: Expr, override val pos: Pos) : Expr()
class Block(val stmts: List<Stmt>, override val pos: Pos) : Expr()
class If(val cond: Expr, val then: Expr, val otherwise: Expr?, override val pos: Pos) : Expr()
class Match(val subject: Expr, val arms: List<Arm>, override val pos: Pos) : Expr()
class Arm(val pattern: Pattern, val guard: Expr?, val body: Expr)
class ListExpr(val items: List<Expr>, override val pos: Pos) : Expr()
class TupleExpr(val items: List<Expr>, override val pos: Pos) : Expr()
class Binary(val op: String, val left: Expr, val right: Expr, override val pos: Pos) : Expr()
class Unary(val op: String, val operand: Expr, override val pos: Pos) : Expr()
class TryFinally(val body: Expr, val cleanup: Expr, override val pos: Pos) : Expr()

class Clause(val op: String, val params: List<String>, val body: Expr, val pos: Pos) {
    /** Every path ends in `resume(x)` or a failure, and `resume` is used in no other way. */
    var tailResumptive = false
}
class Handle(
    val body: Expr, val effect: String, val effectArgs: List<TypeExpr>, val clauses: List<Clause>,
    val returnClause: Clause?, override val pos: Pos,
) : Expr() {
    lateinit var decl: EffectDecl

    /** A clause assigns a `var` from outside itself, so clauses must not overlap when the body forks. */
    var serial = false
}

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
class VarPat(val name: String, override val pos: Pos) : Pattern
class LitPat(val value: Any, override val pos: Pos) : Pattern
class TuplePat(val items: List<Pattern>, override val pos: Pos) : Pattern
class CtorPat(val name: String, val args: List<Pattern>, override val pos: Pos) : Pattern {
    lateinit var ctor: CtorDecl

    /** The value matched has type `Any`, so no set of constructors is exhaustive. */
    var onAny = false
}

package korvai

/** The top-level names of a file, then those it imports, then those of [parent] (the prelude). */
class Module(
    /** Unique in a program, and empty for the file being run. */
    val name: String,
    val decls: List<Decl>, val parent: Module?, val imports: List<Pair<Import, Module>> = emptyList(),
    val libraries: Libraries = Libraries.NONE,
) {
    val values = HashMap<String, Decl>()
    val types = HashMap<String, TypeDecl>()
    val ctors = HashMap<String, CtorDecl>()
    val effects = HashMap<String, EffectDecl>()
    val tests = decls.filterIsInstance<TestDecl>()

    /** Belongs to a library of Korvai, and not to the project itself. */
    var foreign = false

    /** What a built program calls a file in what it says about itself, so that it is the same wherever it was built. */
    var place: (String) -> String = { it }

    /** What is wrong with its types if that is only that `Mutation` is missing: who shares a `var` comes first. */
    var unsaid = emptyList<KorvaiError>()

    private val compiling = lazy { CompiledModule(this) }

    /** This module as JVM bytecode. */
    val compiled by compiling

    /** The functions that Java can call in a library, which have to be known before it is compiled. */
    var exports = emptyList<FunDecl>()
        set(fs) {
            check(!compiling.isInitialized())
            field = fs
        }

    /** Calls of constructors with rules whose arguments are all constants. The compiler checks these, see [Constants]. */
    val constants = LinkedHashSet<Call>()

    /** The types of the program that some rule gives as an error, with whose it is, and those that something asks an `Invalid` for, with how and where. */
    val given = LinkedHashMap<TypeDecl, String>()
    val asked = ArrayList<Asked>()

    /** Somebody asks an `Invalid` or an error of [of] for errors of the type [error]. */
    class Asked(val error: TypeDecl, val method: String, val pos: Pos, val of: Ty)

    /** Something in here asks what the program was started with. If nothing does, it takes no arguments. */
    var readsArgs = false

    /** Each [TypePat] that is for a `RuleError`. */
    val cases = ArrayList<TypePat>()

    /** The patterns without a condition of each `match` that has a [TypePat]. Whether they cover all is known when all modules are. */
    val matches = ArrayList<Pair<Pos, List<Pattern>>>()

    val lowered by lazy { Lower(this).also { it.lower() } }

    /** Built-in methods by receiver type and name. */
    val methods = HashMap<String, FunDecl>()

    /** What each declaration of this module refers to, but not the types that it only names. The checker adds the rules that it finds by type. */
    val uses = HashMap<Decl, LinkedHashSet<Decl>>()

    /** Those of [uses] that are not only in a function that the declaration makes, so that it needs them as soon as it is evaluated. */
    val needs = HashMap<Decl, LinkedHashSet<Decl>>()

    /**
     * The vals in the order in which they are evaluated: after those that they use, also in functions that they call. They have no
     * effects, so nobody can see it. Those that use each other can still work, if that is in functions that are called later.
     */
    val vals by lazy {
        components(decls, uses).flatMap { group -> components(group.filterIsInstance<ValDecl>(), needs).flatten() }.map { it as ValDecl }
    }

    /** Constructors that two imported types share, with both types. */
    private val clashes = HashMap<String, Pair<CtorDecl, CtorDecl>>()

    /** What each imported name comes from. Importing a type imports its constructors. */
    private val imported = Module.Names()

    class Names {
        val values = HashMap<String, Decl>()
        val types = HashMap<String, TypeDecl>()
        val ctors = HashMap<String, CtorDecl>()
        val effects = HashMap<String, EffectDecl>()
    }

    fun ctor(name: String): CtorDecl? = ctors[name] ?: imported.ctors[name] ?: parent?.ctors?.get(name)?.takeIf { it.isPub }

    /** The constructors that [name] could mean, if there is no telling which it does. */
    fun clash(name: String) = if (name in ctors) null else clashes[name]
    fun effect(name: String): EffectDecl? = effects[name] ?: imported.effects[name] ?: parent?.effects?.get(name)?.takeIf { it.isPub }
    fun type(name: String): TypeDecl? = types[name] ?: imported.types[name] ?: parent?.types?.get(name)?.takeIf { it.isPub }
    fun importedValue(name: String): Decl? = imported.values[name]
    fun importedOps(name: String): List<OpDecl> = imported.effects.values.mapNotNull { it.op(name) }

    /** Fills in the imported names, reporting those that do not exist or are private. */
    fun link(error: (Pos, String, String?) -> Unit) {
        for ((i, m) in imports) for ((name, pos) in i.names) {
            val found = listOfNotNull(m.values[name], m.types[name], m.effects[name])
            val path = i.path.joinToString(".")
            if (found.isEmpty()) error(pos, "$path has no '$name'", m.instead(name, i.names.map { it.first }))
            else if (found.none { it.isPub }) error(pos, "'$name' is private to $path", null)
            for (d in found) if (d.isPub) {
                val old = when (d) {
                    is TypeDecl -> imported.types.put(name, d).also { d.ctors.forEach { c ->
                        val other = imported.ctors.put(c.name, c)
                        if (other != null && other !== c) clashes[c.name] = other to c
                    } }
                    is EffectDecl -> imported.effects.put(name, d)
                    else -> imported.values.put(name, d)
                }
                if (old != null && old !== d) error(pos, "'$name' is imported from two modules", null)
            }
        }
    }

    /** What to import in place of [name], which this module does not have, next to the [others] that are imported from it. */
    private fun instead(name: String, others: List<String>): String? {
        val types = types.values.filter { d -> d.isPub && d.ctors.any { it.name == name } }.map { it.name to "constructors" }
        val effects = effects.values.filter { it.isPub && it.op(name) != null }.map { it.name to "operations" }
        val (owner, what) = (types + effects).let { all -> all.firstOrNull { it.first in others } ?: all.minByOrNull { it.first } } ?: return near(name)?.let { "did you mean '$it'?" }
        return if (owner in others) "leave it out: $owner is imported, which brings its $what along" else "import $owner instead, which brings its $what along"
    }

    /** The public name that is most like [name], if one is so much like it that it was probably meant. */
    private fun near(name: String): String? {
        val all = values.filterValues { it.isPub }.keys + types.filterValues { it.isPub }.keys + effects.filterValues { it.isPub }.keys
        return all.map { it to edits(name, it) }.filter { (n, d) -> d <= maxOf(name.length, n.length) / 3 }.minWithOrNull(compareBy({ it.second }, { it.first }))?.first
    }

    /** How many letters have to be changed, added, left out or swapped with the next to make [b] of [a]. Upper and lower case are the same. */
    private fun edits(a: String, b: String): Int {
        val d = Array(a.length + 1) { i -> IntArray(b.length + 1) { j -> if (i == 0) j else if (j == 0) i else 0 } }
        fun same(i: Int, j: Int) = a[i - 1].equals(b[j - 1], ignoreCase = true)
        for (i in 1..a.length) for (j in 1..b.length) {
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (same(i, j)) 0 else 1)
            if (i > 1 && j > 1 && same(i, j - 1) && same(i - 1, j)) d[i][j] = minOf(d[i][j], d[i - 2][j - 2] + 1)
        }
        return d[a.length][b.length]
    }

    fun method(type: String, name: String): FunDecl? = (parent ?: this).methods["$type.$name"]
}

/** Binds every name to what it refers to and reports all the names that refer to nothing. */
class Resolver(private val module: Module) {
    private lateinit var current: Decl

    private val errors = ArrayList<KorvaiError>()

    private class Scope(val parent: Scope?) {
        val names = HashMap<String, Boolean>() // name -> mutable
        fun find(n: String): Boolean? = names[n] ?: parent?.find(n)

        /** Set on the scope that holds a clause's parameters. */
        var clauseOf: Handle? = null
        var resumeUses = 0

        /** Set on the scope around a function and on that around a handled computation. */
        var isFunction = false
    }

    private fun error(pos: Pos, msg: String, fix: String? = null) {
        errors += KorvaiError(pos, msg, fix)
    }

    private fun <D : Decl> declare(map: HashMap<String, D>, d: D, what: String) {
        val old = map.put(d.name, d)
        if (old != null) error(d.pos, "$what '${d.name}' is already defined at line ${old.pos.line}")
    }

    fun resolve(): List<KorvaiError> {
        module.link(::error)
        for (d in module.decls) when (d) {
            is FunDecl -> if (d.receiver == null) declare(module.values, d, "'val' or 'fun'") else module.methods[d.fullName] = d
            is ValDecl -> declare(module.values, d, "'val' or 'fun'")
            is TypeDecl -> {
                declare(module.types, d, "type")
                d.ctors.forEach { declare(module.ctors, it, "constructor") }
            }
            is EffectDecl -> {
                declare(module.effects, d, "effect")
                d.ops.groupBy { it.name }.values.filter { it.size > 1 }
                    .forEach { error(it[1].pos, "operation '${it[1].name}' is declared twice in effect ${d.name}") }
            }
            is TestDecl, is CtorDecl -> Unit
        }
        for (d in module.decls) {
            current = d
            val extern = d is FunDecl && d.body == null && d.java == null || d is ValDecl && d.value == null || d is TypeDecl && d.ctors.isEmpty() && d.java == null
            if (extern && module.parent != null)
                error(d.pos, "only the prelude can declare extern names; for those of Java, write extern type T = \"a.b.C\" or extern \"a.b.C\" { fun ... }")
            else if (d is FunDecl && d.receiver != null && module.parent != null)
                error(d.pos, "write fun ${d.name}(...), whose first parameter is of type ${d.receiver}; any function can be called as a method of its first argument")
            module.uses[d] = LinkedHashSet()
            module.needs[d] = LinkedHashSet()
            when (d) {
            is FunDecl -> params(d.params, null).let { s -> d.body?.let { expr(it, s) } }
            is ValDecl -> d.value?.let { expr(it, Scope(null)) }
            is TestDecl -> expr(d.body, Scope(null))
            is TypeDecl -> d.ctors.forEach { params(it.params, null) }
            is EffectDecl -> d.ops.forEach { params(it.params, null) }
            is CtorDecl -> Unit
            }
        }
        for (group in components(module.decls.filterIsInstance<ValDecl>(), module.needs)) {
            val d = group.first() as ValDecl
            if (group.size > 1) error(d.pos, "${group.joinToString(" and ") { "'${(it as ValDecl).name}'" }} need each other, so none of them can have its value first")
            else if (d in module.needs.getValue(d)) error(d.pos, "'${d.name}' needs its own value before it has one")
        }
        return errors.distinctBy { it.pos to it.msg }.sortedWith(compareBy({ it.pos.line }, { it.pos.col }))
    }

    /** Defaults may refer to earlier parameters. */
    private fun params(ps: List<Param>, parent: Scope?): Scope {
        // The JVM has a limit of 255, and an Int counts twice.
        if (ps.size > MAX_PARAMS) error(ps[MAX_PARAMS].pos, "there can be at most $MAX_PARAMS parameters; put some of them in a record")
        val s = Scope(parent)
        for (p in ps) {
            p.default?.let { expr(it, s) }
            if (p.name == "resume" && inClause(s)) error(p.pos, RESUME_TAKEN)
            if (p.name != "_" && s.names.put(p.name, false) != null) error(p.pos, "duplicate parameter '${p.name}'")
        }
        return s
    }

    /**
     * A bare name means, in order: a local, then a declaration of this file, an import, or one of the prelude. Within
     * each, functions come before effect operations, and an operation name that two effects share is ambiguous.
     */
    private fun global(name: String, ambiguous: (String) -> Unit): Target? {
        var m: Module? = module
        while (m != null) {
            val own = m === module
            m.values[name]?.takeIf { own || it.isPub }?.let { return used(it) }
            var ops = m.effects.values.filter { own || it.isPub }.mapNotNull { it.op(name) }
            if (own && ops.isEmpty()) {
                m.importedValue(name)?.let { return used(it) }
                ops = m.importedOps(name)
            }
            if (ops.size > 1) {
                val options = ops.map { "${it.effect.name}.$name" }.sorted().joinToString(" or ")
                ambiguous("'$name' is ambiguous: write $options")
            }
            if (ops.isNotEmpty()) return target(ops[0])
            m = m.parent
        }
        return null
    }

    private fun used(d: Decl): Target {
        module.uses.getValue(current) += d
        if (lambdas == 0) module.needs.getValue(current) += d
        return DeclTarget(d)
    }

    /** How many functions without a name this is in. */
    private var lambdas = 0

    /** Only where a value's type is known can it become JSON, so for a function that takes [JSON_OF_ANY] that happens at its call. */
    private fun json(e: Call) {
        val fn = e.fn
        val self = if (fn is Select && fn.target != null) 1 else 0
        val f = ((((fn as? Name)?.target ?: (fn as? Select)?.resolved) as? DeclTarget)?.decl as? FunDecl)?.takeIf { it.name in JSON_OF_ANY && it === module.parent?.values?.get(it.name) } ?: return
        val arg = e.args.firstOrNull { it.name == "value" } ?: e.args.getOrNull(f.params.indexOfFirst { it.name == "value" } - self)?.takeIf { it.name == null } ?: return
        arg.value = Select(arg.value, "toJson", arg.value.pos)
    }

    private fun ctor(name: String, pos: Pos): CtorDecl? {
        module.clash(name)?.let { (a, b) ->
            val types = listOf(a, b).map { c -> "${c.type.name} (${module.imports.first { c.type in it.second.decls }.first.path.joinToString(".")})" }
            error(pos, "'$name' is ambiguous: both ${types[0]} and ${types[1]} have a constructor of that name")
        }
        return module.ctor(name)
    }

    private fun expr(e: Expr, s: Scope) {
        when (e) {
            is Itself -> error("only made after this")
            is Lit -> Unit
            is Name -> name(e, s, isCall = false)
            is Call -> {
                val fn = e.fn
                if (fn is Select) select(fn, s, isCall = true) else if (fn is Name) name(fn, s, isCall = true) else expr(fn, s)
                e.args.forEach { expr(it.value, s) }
                json(e)
            }
            is Select -> select(e, s, isCall = false)
            is Lambda -> {
                lambdas++
                expr(e.body, params(e.params, Scope(s).also { it.isFunction = true }))
                lambdas--
            }
            is Block -> block(e, Scope(s))
            is If -> {
                expr(e.cond, s)
                expr(e.then, s)
                e.otherwise?.let { expr(it, s) }
            }
            is Match -> {
                expr(e.subject, s)
                for (arm in e.arms) {
                    val inner = Scope(s)
                    pattern(arm.pattern, inner, false)
                    arm.guard?.let { expr(it, inner) }
                    expr(arm.body, inner)
                }
            }
            is ListExpr -> e.items.forEach { expr(it, s) }
            is TupleExpr -> e.items.forEach { expr(it, s) }
            is Binary -> {
                expr(e.left, s)
                expr(e.right, s)
            }
            is Unary -> expr(e.operand, s)
            is TryFinally -> {
                expr(e.body, s)
                expr(e.cleanup, s)
            }
            is Handle -> handle(e, s)
        }
    }

    private fun name(e: Name, s: Scope, isCall: Boolean) {
        // Only the parser can write these, see [CtorDecl.make].
        if (e.name[0] == '$') {
            e.target = module.ctors[e.name.drop(1)]?.let { DeclTarget(it) } ?: used((module.parent ?: module).values.getValue(e.name.drop(1)))
            return
        }
        fun global() = global(e.name) { error(e.pos, it) }
        e.target = when {
            s.find(e.name) != null -> LocalTarget
            e.name[0].isUpperCase() -> ctor(e.name, e.pos)?.let { c ->
                c.check?.let(::used)
                // It may leave out fields, whose defaults are in the type.
                module.uses.getValue(current) += c.type
                DeclTarget(c)
            } ?: global()
            else -> global()
        }
        if (e.name == "resume") resume(s, isCall)
        if (e.target != null) return
        when {
            e.name == "resume" -> error(e.pos, "'resume' can only be used in a handler clause")
            module.effect(e.name) != null -> error(e.pos, "effect ${e.name} is not a value; call one of its operations")
            else -> error(e.pos, "unknown name '${e.name}'", Habits.VALUES[e.name])
        }
    }

    private fun resume(s: Scope, isCall: Boolean) {
        val scopes = generateSequence(s) { it.parent }
        val clause = scopes.firstOrNull { "resume" in it.names } ?: return
        clause.resumeUses++
        val h = clause.clauseOf ?: return
        if (!isCall || scopes.takeWhile { it !== clause }.any { it.isFunction }) h.resumeEscapes = true
    }

    private fun target(op: OpDecl): OpTarget {
        if (op.name == "args" && op.effect === (module.parent ?: module).effects["Env"]) module.readsArgs = true
        // It may leave out arguments, whose defaults are in the effect.
        module.uses.getValue(current) += op.effect
        return OpTarget(op)
    }

    private fun select(e: Select, s: Scope, isCall: Boolean) {
        val target = e.target!!
        if (target is Name && target.name[0].isUpperCase() && module.ctor(target.name) == null) {
            val eff = module.effect(target.name)
            if (eff != null) {
                val op = eff.op(e.name)
                if (op == null) error(e.pos, "effect ${eff.name} has no operation '${e.name}'")
                else e.resolved = target(op)
                e.target = null
                return
            }
        }
        expr(target, s)
        if (isCall) e.resolved = if (s.find(e.name) != null) LocalTarget else global(e.name) { e.ambiguity = it }
        if (isCall && e.name == "resume" && e.resolved == LocalTarget) resume(s, isCall = false)
    }

    private fun block(b: Block, s: Scope) {
        for (st in b.stmts) when (st) {
            is ExprStmt -> expr(st.expr, s)
            is Let -> {
                expr(st.value, s)
                pattern(st.pattern, s, st.mutable)
            }
            is Assign -> {
                expr(st.value, s)
                when (s.find(st.name)) {
                    null -> error(st.pos, "cannot assign to '${st.name}': it is not a local var")
                    false -> error(st.pos, "cannot assign to '${st.name}': it is a val")
                    true -> generateSequence(s) { it.parent }.takeWhile { st.name !in it.names }.forEach { it.clauseOf?.serial = true }
                }
            }
        }
    }

    private fun handle(e: Handle, s: Scope) {
        expr(e.body, Scope(s).also { it.isFunction = true })
        val eff = module.effect(e.effect)
        if (eff == null) error(e.pos, "unknown effect '${e.effect}'")
        else if (eff.ops.isEmpty() && eff.tag.builtin) error(e.pos, "${eff.name} cannot be handled: put what calls Java behind an effect of your own, and handle that")
        else {
            e.decl = eff
            for ((name, cs) in e.clauses.groupBy { it.op }) {
                if (cs.size > 1) error(cs[1].pos, "duplicate clause for '$name'")
                val op = eff.op(name)
                if (op == null) error(cs[0].pos, "effect ${eff.name} has no operation '$name'")
                else if (op.params.size != cs[0].params.size)
                    error(cs[0].pos, "'$name' takes ${op.params.size} argument(s), but the clause names ${cs[0].params.size}")
            }
            val missing = eff.ops.map { it.name } - e.clauses.map { it.op }.toSet()
            if (missing.isNotEmpty()) error(e.pos, "handler for ${eff.name} is missing ${missing.joinToString()}")
        }
        for (c in e.clauses + listOfNotNull(e.returnClause)) {
            val inner = Scope(s)
            val twice = c.params.filter { it != "_" }.groupingBy { it }.eachCount().entries.firstOrNull { it.value > 1 }?.key
            if (twice != null) error(c.pos, "the clause for '${c.op}' has the name '$twice' twice")
            if (c !== e.returnClause && "resume" in c.params) error(c.pos, RESUME_TAKEN)
            c.params.forEach { inner.names[it] = false }
            if (c !== e.returnClause) {
                inner.names["resume"] = false
                inner.clauseOf = e
            }
            expr(c.body, inner)
            c.tailResumptive = tailResumes(c.body).let { it != null && it == inner.resumeUses }
        }
    }

    /** How many tail calls of `resume` [e] has, or null if some path ends in neither one nor a failure. */
    private fun tailResumes(e: Expr): Int? = when (e) {
        is Call -> {
            val fn = e.fn
            val target = (fn as? Name)?.target ?: (fn as? Select)?.takeIf { it.target == null }?.resolved
            when {
                fn is Name && fn.name == "resume" && e.args.size == 1 && e.args[0].name == null -> 1
                target is OpTarget && target.op.result == NamedType("Nothing", emptyList()) -> 0
                else -> null
            }
        }
        is Block -> (e.stmts.lastOrNull() as? ExprStmt)?.let { tailResumes(it.expr) }
        is If -> e.otherwise?.let { sum(listOf(e.then, it)) }
        is Match -> sum(e.arms.map { it.body })
        else -> null
    }

    private fun sum(es: List<Expr>): Int? = es.fold(0 as Int?) { n, e -> tailResumes(e)?.let { n?.plus(it) } }

    private fun inClause(s: Scope) = generateSequence(s) { it.parent }.any { it.clauseOf != null }

    /** [names] are those that the whole pattern has so far. */
    private fun pattern(p: Pattern, s: Scope, mutable: Boolean, names: MutableSet<String> = HashSet()) {
        when (p) {
            is WildPat, is LitPat -> Unit
            is VarPat -> {
                if (!names.add(p.name)) error(p.pos, "the name '${p.name}' is in this pattern twice; use two names, and compare them with ==")
                if (p.name == "resume" && inClause(s)) error(p.pos, RESUME_TAKEN)
                s.names[p.name] = mutable
            }
            is TypePat -> pattern(p.inner, s, mutable, names)
            is TuplePat -> p.items.forEach { pattern(it, s, mutable, names) }
            is ListPat -> (p.items + listOfNotNull(p.rest)).forEach { pattern(it, s, mutable, names) }
            is CtorPat -> {
                val c = ctor(p.name, p.pos)
                if (c != null) p.ctor = c
                if (c == null) error(p.pos, "unknown constructor '${p.name}'")
                else {
                    val hidden = c.params.count { it.name == HIDDEN }
                    if (c.params.size - hidden != p.args.size) error(p.pos, "${p.name} has ${c.params.size - hidden} field(s), but the pattern has ${p.args.size}")
                    p.args += List(hidden) { WildPat(p.pos) }
                }
                p.args.forEach { pattern(it, s, mutable, names) }
            }
        }
    }

    private companion object {
        const val MAX_PARAMS = 100

        /** These functions of the prelude have a parameter `value` for whatever has JSON. */
        val JSON_OF_ANY = setOf("httpPostJson", "httpPutJson", "jsonResponse")
        const val RESUME_TAKEN = "'resume' is what a handler clause goes on with, so nothing else in it can have that name"
    }
}

/** Groups those of [ds] that use each other, and has each group after all that it uses (Tarjan). Otherwise they stay in their order. */
fun components(ds: List<Decl>, uses: Map<Decl, Set<Decl>>): List<List<Decl>> {
    val todo = ds.toSet()
    val index = HashMap<Decl, Int>()
    val low = HashMap<Decl, Int>()
    val stack = ArrayList<Decl>()
    val onStack = HashSet<Decl>()
    val out = ArrayList<List<Decl>>()
    fun visit(d: Decl) {
        index[d] = index.size
        low[d] = index.getValue(d)
        stack += d
        onStack += d
        for (u in uses[d].orEmpty()) if (u in todo) {
            if (u !in index) {
                visit(u)
                low[d] = minOf(low.getValue(d), low.getValue(u))
            } else if (u in onStack) low[d] = minOf(low.getValue(d), index.getValue(u))
        }
        if (low[d] == index[d]) {
            val group = ArrayList<Decl>()
            do {
                val u = stack.removeAt(stack.size - 1)
                onStack -= u
                group += u
            } while (u !== d)
            out += group.reversed()
        }
    }
    ds.forEach { if (it !in index) visit(it) }
    return out
}

package korvai

class Parser(private val toks: List<Token>) {
    private var p = 0
    private val tok get() = toks[p]

    /** False while parsing the head of `match` or `if`, where `{` opens the arms, not a trailing lambda. */
    private var trailingLambda = true

    /** Where in [toks] a `{` in such a head opens a trailing lambda after all, see [headed]. */
    private val lambdasInHeads = HashSet<Int>()

    /** Whether the head that is being parsed has one of these, outside of any brackets. */
    private var lambdaInHead = false

    /** The heads with such a lambda: where in the tokens each begins, and where the `{` of its body is. `korvai fmt` puts them in parentheses. */
    val openHeads = HashMap<Int, Int>()

    // ---- Token helpers ----

    private fun next() = toks[p].also { if (it.type != T.EOF) p++ }
    private fun Token.isText(s: String) = (type == T.SYMBOL || type == T.KEYWORD) && text == s
    private fun at(s: String) = tok.isText(s)
    private fun accept(s: String) = at(s).also { if (it) p++ }
    private fun fail(msg: String, t: Token = tok): Nothing = throw KorvaiError(t.pos, msg, habit(t))

    /** What to write if [t], where something else has to be, is a habit from another language. */
    private fun habit(t: Token): String? {
        val i = toks.indexOf(t)
        val before = toks.getOrNull(i - 1)
        val after = toks.getOrNull(i + 1)
        return when {
            t.isText("=") && after?.isText(">") == true || t.isText(">") && before?.isText("=") == true -> Habits.ARROW
            t.isText("=") && before != null && listOf("+", "-", "*", "/").any { before.isText(it) } -> "write n = n ${before.text} ..."
            t.isText("return") -> Habits.RETURN
            t.isText("..") -> Habits.SPREAD
            t.isText("<") && before?.type == T.UPPER -> "write types in square brackets, as in List[Int]"
            else -> null
        }
    }

    private fun expect(s: String) = if (at(s)) next() else fail("expected '$s' but found ${tok.describe()}")
    private fun lower(what: String) = if (tok.type == T.LOWER) next().text else fail("expected $what but found ${tok.describe()}")
    private fun upper(what: String) = if (tok.type == T.UPPER) next().text else fail("expected $what but found ${tok.describe()}")

    /** Parses items separated by commas up to [close], which is consumed; a trailing comma is allowed. */
    private fun <A> commaList(close: String, item: () -> A): List<A> {
        val out = ArrayList<A>()
        while (!at(close)) {
            out += item()
            if (!accept(",")) break
        }
        expect(close)
        return out
    }

    /** Inside `{ }`, items end at a line break, `;` or `,`. */
    private fun endOfItem(allowComma: Boolean) {
        if (accept(";") || (allowComma && accept(","))) {
            while (accept(";")) Unit
            return
        }
        if (at("}") || tok.newlineBefore) return
        val message = "expected a line break or ';' before ${tok.describe()}"
        if ((at("=") && !toks[p + 1].isText(">")) || at("with")) throw KorvaiError(tok.pos, message, Habits.CHANGE)
        fail(message)
    }

    private fun <A> nested(trailing: Boolean, body: () -> A): A {
        val saved = trailingLambda
        trailingLambda = trailing
        try {
            return body()
        } finally {
            trailingLambda = saved
        }
    }

    // ---- Declarations ----

    /** The imports, which come before everything else in a file. */
    fun imports(): List<Import> {
        val out = ArrayList<Import>()
        while (at("import")) {
            val pos = next().pos
            val path = ArrayList<String>()
            path += lower("a module name")
            expect(".")
            while (!at("{")) {
                path += lower("a module name or '{'")
                expect(".")
            }
            next()
            out += Import(path, commaList("}") {
                if (tok.type != T.LOWER && tok.type != T.UPPER) fail("expected a name to import but found ${tok.describe()}")
                next().let { it.text to it.pos }
            }, pos)
            if (!tok.newlineBefore && !at(";")) fail("expected a new line after the import")
            accept(";")
        }
        return out
    }

    fun program(): List<Decl> {
        val out = ArrayList<Decl>()
        while (tok.type != T.EOF) {
            if (accept(";")) continue
            if (at("extern") && toks[p + 1].type == T.STRING) out += javaClass() else out += decl()
            (out.lastOrNull() as? TypeDecl)?.ctors?.forEach { out += listOfNotNull(it.check, it.make) }
            if (tok.type != T.EOF && !tok.newlineBefore && !at(";")) fail("expected a new line before ${tok.describe()}")
        }
        return out
    }

    private fun decl(): Decl {
        val pub = accept("pub")
        val pos = tok.pos
        return when {
            accept("extern") -> extern(pub)
            accept("fun") -> {
                val receiver = receiver()
                val name = lower("a function name")
                val constraints = LinkedHashMap<String, Set<Constraint>>()
                val tps = typeParams(constraints)
                expect("(")
                val params = commaList(")") { param() }
                val result = if (accept(":")) type(allowRow = false) else null
                val row = if (accept("/")) row() else null
                if (at("{")) throw KorvaiError(tok.pos, "expected '=' but found '{'", "write = before the body")
                expect("=")
                FunDecl(name, receiver, tps, params, result, row, bodyExpr(), pos, pub, constraints = constraints)
            }
            accept("type") -> {
                val name = upper("a type name")
                val tps = typeParams()
                val by = tok.pos
                val tag = if (acceptWord("by")) jsonName("by", "kind") else null
                expect("=")
                accept("|")
                val ctors = ArrayList<CtorDecl>()
                do ctors += ctor() while (accept("|"))
                if (atWhere()) fail("only a record or a value can have rules")
                TypeDecl(name, tps, ctors, pos, pub).also {
                    it.tag = tag
                    jsonNames(it, by)
                }
            }
            accept("record") -> record(pos, pub, isValue = false)
            tok.type == T.LOWER && tok.text == "value" && toks[p + 1].type == T.UPPER -> {
                next()
                record(pos, pub, isValue = true)
            }
            accept("effect") -> effect(pos, pub)
            accept("val") -> {
                val name = lower("a name")
                val t = if (accept(":")) type() else null
                expect("=")
                ValDecl(name, t, bodyExpr(), pos, pub)
            }
            at("import") -> fail("imports go at the top of the file")
            accept("test") || accept("property") -> {
                if (tok.type == T.TEMPLATE) noTemplate("the name of a test")
                if (tok.type != T.STRING) fail("expected a test name in quotes")
                val name = next().value as String
                if (!at("{")) fail("expected '{'")
                TestDecl(name, block(), pos)
            }
            else -> throw KorvaiError(tok.pos, "expected a declaration (fun, type, record, value, effect, val, test or property) but found ${tok.describe()}", Habits.DECLARATIONS[tok.text])
        }
    }

    private fun atWhere() = atWord("where")

    /** Words that only mean something in certain places, and are names everywhere else. */
    private fun atWord(s: String) = tok.type == T.LOWER && tok.text == s
    private fun acceptWord(s: String) = atWord(s).also { if (it) p++ }

    // ---- Names for JSON ----

    /** The text after [word]. */
    private fun jsonName(word: String, example: String): String {
        if (tok.type == T.TEMPLATE) noTemplate("a name for JSON")
        if (tok.type == T.LOWER || tok.type == T.UPPER || tok.type == T.KEYWORD) throw KorvaiError(tok.pos, "a name for JSON is a text", "write $word ${json(tok.text)}")
        if (tok.type != T.STRING) throw KorvaiError(tok.pos, "expected a name for JSON in quotes but found ${tok.describe()}", "write it, as in $word \"$example\"")
        if (tok.value == "") fail("a name for JSON cannot be empty")
        return next().value as String
    }

    /** For a name in the wrong place, [fix] gives what to write, from the `as` with its text. */
    private fun noName(message: String, fix: ((String) -> String)?) {
        if (!atWord("as")) return
        val name = toks[p + 1].takeIf { it.type == T.STRING }?.let { "as ${it.text}" } ?: "as \"...\""
        throw KorvaiError(tok.pos, message, fix?.invoke(name))
    }

    /** Checks that each name for JSON that [t] has means one thing. Where none is written, only a field can be in the way, and that matters once JSON is made. */
    private fun jsonNames(t: TypeDecl, by: Pos) {
        val names = HashSet<String>()
        for (c in t.ctors) {
            if (!c.isRest && !names.add(JsonShape.key(c))) throw KorvaiError(c.pos, "two constructors of ${t.name} are ${json(JsonShape.key(c))} in JSON")
            fieldNames(c)
            for (f in c.params) if (JsonShape.key(f) == JsonShape.tag(t) && (f.json != null || t.tag != null))
                throw KorvaiError(if (f.json != null) f.pos else by, "${json(JsonShape.key(f))} is the field ${f.name} of ${c.name} in JSON, and also says which constructor it is", "give one of them another name")
        }
        t.ctors.filter { it.isRest }.drop(1).firstOrNull()?.let { throw KorvaiError(it.pos, "${t.name} has two constructors for what is not known", "keep one of them") }
    }

    private fun fieldNames(c: CtorDecl) {
        val names = HashSet<String>()
        // Two with one name in Korvai are an error of their own.
        for (f in c.params) if (!names.add(JsonShape.key(f)) && c.params.count { it.name == f.name } == 1) throw KorvaiError(f.pos, "two fields of ${c.name} are ${json(JsonShape.key(f))} in JSON")
    }

    private fun record(pos: Pos, pub: Boolean, isValue: Boolean): TypeDecl {
        val cpos = tok.pos
        val name = upper(if (isValue) "the name of a value" else "a record name")
        val tps = typeParams()
        expect("(")
        val start = p
        val params = commaList(")") { param(isField = true) }
        if (isValue && params.size != 1) fail("a value has exactly one field; with more it is a record", toks[start - 1])
        // An `Invalid` knows of what it is, for `recover` to find the case for it. Nobody can write the name of that.
        val all = if (name == "Invalid" && pos.file == Natives.PRELUDE) params + Param(HIDDEN, NamedType("String", emptyList()), Lit("", cpos), cpos) else params
        val c = CtorDecl(name, all, true, cpos, isValue)
        if (isValue) params[0].json?.let { throw KorvaiError(params[0].pos, "a value is just its field in JSON, which has no name there", "leave out the as") }
        noName("a record has no name in JSON, only its fields have", null)
        fieldNames(c)
        if (atWhere()) {
            if (params.isEmpty()) fail("a rule needs a field to be about")
            rules(c)
            // Each function has defaults of its own, as they are checked and compiled along with it.
            val end = p
            p = start
            make(c, commaList(")") { param(isField = true) })
            p = end
        }
        return TypeDecl(name, tps, listOf(c), pos, pub)
    }

    /** `where condition else error`, any number of times. */
    private fun rules(c: CtorDecl) {
        val texts = ArrayList<String>()
        val conditions = ArrayList<String>()
        val rules = ArrayList<Expr>()
        val errors = ArrayList<Pair<Expr?, Pos>>()
        while (atWhere()) {
            next()
            val from = p
            val condition = bodyExpr()
            val text = written(from, p)
            val error = if (accept("else")) bodyExpr() else null
            val at = error?.pos ?: condition.pos
            errors += error to at
            val made = if (error != null) hidden("asError", at, error) else hidden("brokenRule", at, Lit(text, at))
            texts += written(from, p)
            conditions += text
            rules += Lambda(emptyList(), If(condition, ListExpr(emptyList(), condition.pos), ListExpr(listOf(made), at), condition.pos), condition.pos)
        }
        c.rules = texts
        c.errors = errors
        c.check = made("${c.name}\$check", c, c.params.map { Param(it.name, it.type, null, it.pos) }, hidden("broken", c.pos, Lit(conditions.joinToString("\n"), c.pos), ListExpr(rules, c.pos)))
    }

    private fun make(c: CtorDecl, params: List<Param>) {
        fun fields() = params.map { Name(it.name, it.pos) }.toTypedArray()
        c.make = made("${c.name}\$new", c, params, hidden("made", c.pos, Call(Name(c.check!!.name, c.pos), fields().map { Arg(null, it) }, c.pos), hidden(c.name, c.pos, *fields())))
    }

    /** Calls what this module or the prelude has by this [name], whatever is called so around it. */
    private fun hidden(name: String, pos: Pos, vararg args: Expr) = Call(Name("$$name", pos), args.map { Arg(null, it) }, pos)

    /** Nobody can write its [name]. */
    private fun made(name: String, c: CtorDecl, params: List<Param>, body: Expr) =
        FunDecl(name, null, emptyList(), params, null, null, body, c.pos, false).also { it.ruled = c }

    /** The tokens from one up to another, on one line. */
    private fun written(from: Int, to: Int) = buildString {
        for (i in from until to) {
            val t = toks[i]
            if (i > from) toks[i - 1].let { if (it.pos.line != t.pos.line || it.pos.col + it.text.length != t.pos.col) append(' ') }
            append(t.text)
        }
    }

    /** Declares something that Kotlin implements, which only the prelude can, or a class of Java. */
    private fun extern(pub: Boolean): Decl {
        val pos = tok.pos
        if (tok.type == T.STRING) fail("a class has no 'pub'; write it before the functions in the braces")
        if (accept("type")) {
            val name = upper("a type name")
            val tps = typeParams()
            if (!at("=")) return TypeDecl(name, tps, emptyList(), pos, pub)
            if (tps.isNotEmpty()) fail("a type that stands for a Java class cannot have type parameters")
            next()
            return TypeDecl(name, tps, emptyList(), pos, pub, javaName("the name of a Java class"))
        }
        if (accept("val")) {
            val name = if (tok.type == T.UPPER) next().text else lower("a name")
            expect(":")
            return ValDecl(name, type(), null, pos, pub)
        }
        expect("fun")
        val receiver = receiver()
        val name = lower("a function name")
        val tps = typeParams()
        expect("(")
        val params = commaList(")") { param() }
        expect(":")
        val result = type(allowRow = false)
        return FunDecl(name, receiver, tps, params, result, if (accept("/")) row() else null, null, pos, pub)
    }

    /** The type that a built-in method is for. */
    private fun receiver() = if (tok.type == T.UPPER && toks[p + 1].text == ".") next().text.also { expect(".") } else null

    private fun javaName(what: String): JavaName {
        if (tok.type == T.TEMPLATE) noTemplate(what)
        if (tok.type != T.STRING) fail("expected $what in quotes but found ${tok.describe()}")
        return next().let { JavaName(it.value as String, it.pos) }
    }

    /** `extern "a.b.C" { fun f(x: A): B / {Java} = "g" }` */
    private fun javaClass(): List<FunDecl> {
        expect("extern")
        val owner = javaName("the name of a Java class")
        expect("{")
        val out = ArrayList<FunDecl>()
        while (accept(";")) Unit
        while (!accept("}")) {
            val pub = accept("pub")
            val pos = tok.pos
            if (!accept("fun")) fail("expected 'fun' or '}' but found ${tok.describe()}")
            val name = lower("a function name")
            if (at("[")) fail("a function of Java cannot have type parameters")
            expect("(")
            val params = commaList(")") { param().also { if (it.type == null) throw KorvaiError(it.pos, "'${it.name}' needs a type, as this is a function of Java") } }
            expect(":")
            val result = type(allowRow = false)
            val row = if (accept("/")) row() else null
            val member = if (accept("=")) javaName("the name of a Java method").name else name
            out += FunDecl(name, null, emptyList(), params, result, row, null, pos, pub, JavaFun(owner, member))
            endOfItem(allowComma = false)
        }
        return out
    }

    private fun ctor(): CtorDecl {
        val pos = tok.pos
        val name = upper("a constructor name")
        if (atWord("as") && toks[p + 1].type == T.STRING && toks[p + 2].isText("(")) noName("the name for JSON comes after the fields") { "write $name(...) $it" }
        val params = if (at("(") && !tok.newlineBefore) {
            next()
            commaList(")") { param(isField = true) }
        } else emptyList()
        val c = CtorDecl(name, params, false, pos)
        if (acceptWord("as")) {
            if (atWord("_")) {
                next()
                val t = params.singleOrNull()?.type as? NamedType
                if (t?.name != "Json" || params[0].json != null) throw KorvaiError(pos, "a constructor for what is not known has one field, of type Json", "write $name(json: Json) as _")
                c.isRest = true
            } else c.json = jsonName("as", "open")
        }
        return c
    }

    private fun effect(pos: Pos, pub: Boolean): EffectDecl {
        val name = upper("an effect name")
        val tps = typeParams()
        expect("{")
        val ops = ArrayList<OpDecl>()
        while (!accept("}")) {
            val opos = tok.pos
            val op = lower("an operation name")
            val otps = typeParams()
            expect("(")
            val params = commaList(")") { param() }
            expect(":")
            val result = type(allowRow = false)
            val row = if (accept("/")) row() else null
            ops += OpDecl(op, otps, params, result, row, opos)
            endOfItem(allowComma = false)
        }
        return EffectDecl(name, tps, ops, pos, pub)
    }

    /** What stands after the `:` of one goes into [constraints], which only functions have. */
    private fun typeParams(constraints: MutableMap<String, Set<Constraint>>? = null): List<String> =
        if (accept("[")) commaList("]") {
            val name = if (tok.type == T.UPPER || tok.type == T.LOWER) next() else fail("expected a type parameter")
            if (at(":")) constraints(name, constraints != null).let { constraints!![name.text] = it }
            name.text
        }
        else emptyList()

    private fun constraints(of: Token, allowed: Boolean): Set<Constraint> {
        val colon = next()
        if (!allowed) throw KorvaiError(colon.pos, "only a function can say what its type parameters have", "leave this out, and write it at each function that needs it, as in fun f[${of.text}: Json](...)")
        if (of.type == T.LOWER) throw KorvaiError(colon.pos, "'${of.text}' stands for effects, so there is nothing that it can have", "leave out what comes after '${of.text}'")
        val out = LinkedHashSet<Constraint>()
        do {
            val word = tok
            val name = upper("what '${of.text}' has")
            val found = Constraint.entries.firstOrNull { it.word == name }
                ?: throw KorvaiError(word.pos, "'$name' is nothing that a type parameter can have", "it can have ${Constraint.entries.joinToString { it.word }}")
            if (!out.add(found)) throw KorvaiError(word.pos, "'$name' is there twice", "leave one out")
        } while (accept("+"))
        return out
    }

    private fun param(isField: Boolean = false): Param {
        val pos = tok.pos
        val name = lower("a parameter name")
        if (!isField) noName("only a field or a constructor can have a name for JSON", null)
        val json = if (acceptWord("as")) jsonName("as", "user-id") else null
        fun late() = noName("the name for JSON comes right after that of the field") { "write $name $it: ..." }
        val t = if (accept(":")) type() else null
        if (isField) late()
        val default = if (accept("=")) nested(true) { expr() } else null
        if (isField) late()
        return Param(name, t, default, pos, json)
    }

    // ---- Types ----

    /** [allowRow] is false for a function's own result type, whose `/ row` belongs to the function. */
    private fun type(allowRow: Boolean = true): TypeExpr {
        if (accept("(")) {
            val items = commaList(")") { type() }
            if (accept("->")) {
                val result = type(allowRow)
                return FunType(items, result, if (allowRow && accept("/")) row() else null)
            }
            return if (items.size == 1) items[0] else TupleType(items)
        }
        if (tok.type == T.LOWER && tok.text != "_") fail("type names start with an upper-case letter")
        return namedType()
    }

    private fun namedType(): NamedType {
        if (tok.type == T.LOWER && tok.text == "_") {
            next()
            return NamedType("_", emptyList())
        }
        val name = upper("a type")
        return NamedType(name, if (at("[") && !tok.newlineBefore) typeArgs() else emptyList())
    }

    private fun typeArgs(): List<TypeExpr> {
        expect("[")
        return commaList("]") {
            if (at("{") || (tok.type == T.LOWER && tok.text != "_")) RowArg(row()) else type().let { first ->
                if (!at("|")) first else ErrorTypes(arrayListOf(first).also { while (accept("|")) it += type() })
            }
        }
    }

    private fun row(): Row {
        if (tok.type == T.LOWER) return Row(emptyList(), next().text)
        expect("{")
        val effects = ArrayList<NamedType>()
        while (!at("}") && !at("|")) {
            effects += namedType()
            if (!accept(",")) break
        }
        val tail = if (accept("|")) lower("an effect variable") else null
        expect("}")
        return Row(effects, tail)
    }

    // ---- Expressions ----

    private fun atLambda(start: Int = p): Boolean {
        if (!toks[start].isText("{")) return false
        var q = start + 1
        while (toks[q].type == T.LOWER || toks[q].isText("(")) {
            val isName = toks[q].type == T.LOWER
            q = if (isName) q + 1 else afterGroup(q)
            if (isName && toks[q].isText(":")) { // skip a type annotation up to ',' or '->' at this depth
                var depth = 0
                q++
                while (toks[q].type != T.EOF) {
                    val t = toks[q]
                    if (depth == 0 && (t.isText(",") || t.isText("->") || t.isText("}") || t.isText("="))) break
                    if (t.isText("(") || t.isText("[")) depth++
                    if (t.isText(")") || t.isText("]")) depth--
                    q++
                }
            }
            if (toks[q].isText("->")) return true
            if (!toks[q].isText(",")) return false
            q++
        }
        return false
    }

    /**
     * An expression in body position (after `=` or `->`), where a plain `{ ... }` is a block. Everywhere
     * else a plain `{ ... }` is a function of no arguments.
     */
    private fun bodyExpr(): Expr = nested(true) { if (at("{") && !atLambda()) block() else expr().also { if (at("else") && !tok.newlineBefore) throw braceInHead(it) ?: return@also } }

    private fun block(): Block {
        val pos = expect("{").pos
        return nested(true) { Block(stmtsUntilClose(), pos) }
    }

    private fun stmtsUntilClose(): List<Stmt> {
        val out = ArrayList<Stmt>()
        while (accept(";")) Unit
        while (!accept("}")) {
            out += stmt()
            endOfItem(allowComma = false)
        }
        return out
    }

    private fun stmt(): Stmt {
        val pos = tok.pos
        if (at("val") || at("var")) {
            val mutable = next().text == "var"
            val pat = pattern(typed = false)
            if (mutable && pat !is VarPat) throw KorvaiError(pat.pos, "var needs a single name")
            val t = if (accept(":")) type() else null
            expect("=")
            return Let(pat, mutable, t, bodyExpr(), pos)
        }
        if (tok.type == T.LOWER && toks[p + 1].isText("=")) {
            val name = next().text
            next()
            return Assign(name, bodyExpr(), pos)
        }
        return ExprStmt(bodyExpr())
    }

    private val levels = listOf(
        setOf("||"), setOf("&&"), setOf("==", "!="), setOf("<", ">", "<=", ">="), setOf("+", "-"), setOf("*", "/", "%"),
    )

    private fun expr(level: Int = 0): Expr {
        if (level == levels.size) return unary()
        var left = expr(level + 1)
        while (tok.type == T.SYMBOL && tok.text in levels[level] && !tok.newlineBefore) {
            val op = next()
            left = Binary(op.text, left, expr(level + 1), op.pos)
        }
        return left
    }

    private fun unary(): Expr {
        val pos = tok.pos
        if (at("-") || at("!")) {
            val op = next().text
            val e = unary()
            if (op == "-" && e is Lit && e.value is Long) return Lit(-e.value, pos)
            if (op == "-" && e is Lit && e.value is Double) return Lit(oneZero(-e.value), pos)
            return Unary(op, e, pos)
        }
        if (!at("if") && !at("match")) return postfix(primary())
        val start = p
        val e = headed { postfix(primary()) }
        if (e is If && e.otherwise == null && !tok.newlineBefore && levels.any { tok.type == T.SYMBOL && tok.text in it }) e.brace = trailingLambdaInHead(start)?.let { toks[it].pos }
        return e
    }

    private fun postfix(start: Expr): Expr {
        var e = start
        while (true) {
            val pos = if (e is Name || e is Select) e.pos else tok.pos
            e = when {
                at(".") -> {
                    next()
                    val at = tok.pos
                    if (tok.type == T.INT || tok.type == T.DOUBLE) throw KorvaiError(at, "a tuple has no fields, so there is no ${tok.describe()}", Habits.TUPLE)
                    Select(e, lower("a field or method name"), at)
                }
                tok.newlineBefore -> return e
                at("[") -> {
                    if (!atTypeArgs()) throw notAnIndex(e)
                    val start = p
                    val args = try {
                        typeArgs()
                    } catch (wrong: KorvaiError) {
                        p = start
                        // `m[Key(1)]`, but not `f[Lst[int]](1)`, where the types are wrong.
                        throw if (isIndex()) notAnIndex(e) else wrong
                    }
                    when (val f = e) {
                        is Name -> f.typeArgs = args
                        is Select -> f.typeArgs = args
                        else -> throw KorvaiError(pos, "type arguments can only follow a name")
                    }
                    e
                }
                at("(") -> {
                    next()
                    val args = nested(true) { commaList(")") { arg() } }
                    // `fn(x) x`, as nothing else can follow a call on its line.
                    if (e is Name && e.name in Habits.VALUES && tok.type in NAMES && !tok.newlineBefore) throw KorvaiError(e.pos, "unknown name '${e.name}'", Habits.VALUES[e.name])
                    Call(e, if (atTrailingLambda()) args + Arg(null, lambda()) else args, pos)
                }
                atTrailingLambda() -> Call(e, listOf(Arg(null, lambda())), pos)
                else -> return e
            }
        }
    }

    /** Whether the `[` here can have types in it. A row does not begin one: functions find out their rows themselves. */
    private fun atTypeArgs() = toks[p + 1].let { it.type == T.UPPER && !toks[p + 2].isText(".") || it.isText("(") || it.isText("{") || it.isText("]") || it.type == T.LOWER && it.text == "_" }

    /** Whether the `[` here, with something in it that is no type, has an end and is not followed by the arguments of a call. */
    private fun isIndex(): Boolean {
        val end = afterType(p - 1)
        return toks[end - 1].isText("]") && (!toks[end].isText("(") || toks[end].newlineBefore)
    }

    /** For `xs[0]`, with [e] before the `[`. */
    private fun notAnIndex(e: Expr): KorvaiError {
        // What is in the brackets, as it was written. It has no end if the file is not finished.
        var open = 0
        val inside = toks.drop(p + 1).takeWhile { t ->
            if (t.isText("[")) open++
            if (t.isText("]")) open--
            open >= 0 && t.type != T.EOF && t.pos.line == tok.pos.line
        }
        val closed = toks[p + 1 + inside.size].isText("]") && inside.isNotEmpty()
        val index = inside.zip(listOf(tok) + inside) { t, before -> if (before !== tok && t.pos.col > before.pos.col + before.text.length) " " + t.text else t.text }.joinToString("")
        // `xs[1, 2]` is not for one item.
        var depth = 0
        val several = inside.any { t -> if (t.type == T.SYMBOL && t.text in "([{") depth++ else if (t.type == T.SYMBOL && t.text in ")]}") depth--; t.isText(",") && depth == 0 }
        val fix = if (!closed || several) "write ${(e as? Name)?.name ?: "xs"}.get(i), which is an Option"
        else if (e is Name) "write ${e.name}.get($index), which is an Option" else "write .get($index) in place of [$index], which is an Option"
        return KorvaiError(tok.pos, "[ ] after a value is for types, and not for an item of a list or map", fix)
    }

    private fun atTrailingLambda(): Boolean {
        if (!at("{") || tok.newlineBefore) return false
        if (trailingLambda) return true
        return (p in lambdasInHeads).also { if (it) lambdaInHead = true }
    }

    private fun arg(): Arg {
        if (tok.type == T.LOWER && toks[p + 1].isText("=")) {
            val name = next().text
            next()
            return Arg(name, expr())
        }
        return Arg(null, expr())
    }

    private fun lambda(): Lambda {
        val hasParams = atLambda()
        val pos = expect("{").pos
        return nested(true) {
            val params = ArrayList<Param>()
            val parts = ArrayList<Pair<String, Pattern>>()
            if (hasParams) {
                do {
                    val ppos = tok.pos
                    if (at("(")) {
                        // No program can have a name with a space in it.
                        val name = "the parameter ${params.size}"
                        val tuple = parameters() as? TuplePat ?: throw KorvaiError(ppos, "expected a parameter or a tuple of them", "leave the parentheses out: { x -> ... }, or just { ... } without parameters")
                        for (i in tuple.items) if (i is TypePat) i.inParams = true
                        parts += name to tuple
                        params += Param(name, null, null, ppos)
                        continue
                    }
                    val name = lower("a parameter name")
                    params += Param(name, if (accept(":")) type() else null, null, ppos)
                } while (accept(","))
                expect("->")
            }
            val typed = params.singleOrNull()?.takeIf { it.type is NamedType }
            if (typed == null) return@nested Lambda(params, parts.foldRight(Block(stmtsUntilClose(), pos) as Expr) { (name, p), body -> Match(Name(name, p.pos), listOf(Arm(p, null, body)), p.pos) }, pos)
            val arms = ArrayList<Arm>()
            var p: Param = typed
            while (true) {
                val stmts = ArrayList<Stmt>()
                while (accept(";")) Unit
                while (!at("}") && !atCase()) {
                    stmts += stmt()
                    endOfItem(allowComma = false)
                }
                val inner = if (p.name == "_") WildPat(p.pos) else VarPat(p.name, p.pos)
                arms += Arm((p.type as? NamedType)?.let { TypePat(inner, it.name, p.pos, it) } ?: inner, null, Block(stmts, p.pos))
                if (accept("}")) break
                val at = tok.pos
                val name = lower("a name")
                p = Param(name, if (accept(":")) type() else null, null, at)
                expect("->")
            }
            if (arms.size == 1) Lambda(params, arms[0].body, pos)
            else Lambda(listOf(Param("the error", null, null, pos)), Match(Name("the error", pos), arms, pos), pos, cases = true)
        }
    }

    /** What is in parentheses before an arrow. No pattern has types such as in `(xs: List[Int], f: (Int) -> Int)`, so whoever writes that means two parameters. */
    private fun parameters(): Pattern = try {
        pattern()
    } catch (e: KorvaiError) {
        val atType = at("[") && toks[p - 1].type == T.UPPER && toks[p - 2].isText(":") || at("(") && toks[p - 1].isText(":")
        throw if (atType && e.fix == null) KorvaiError(e.pos, e.msg, Habits.PARAMS) else e
    }

    /** Whether the next case of a function begins here: `x: Type ->`, or `_ ->`. */
    private fun atCase(): Boolean = tok.type == T.LOWER && (toks[p + 1].isText(":") && toks[p + 2].type == T.UPPER && toks[afterType(p + 2)].isText("->") || tok.text == "_" && toks[p + 1].isText("->"))

    /** Where the type with a name that begins at [at] ends, with its arguments. */
    private fun afterType(at: Int): Int {
        if (!toks[at + 1].isText("[")) return at + 1
        var open = 0
        for (i in at + 1 until toks.size) if (toks[i].isText("[")) open++ else if (toks[i].isText("]") && --open == 0) return i + 1
        return toks.size - 1
    }

    private fun primary(): Expr {
        val t = tok
        when (t.type) {
            T.INT, T.DOUBLE, T.STRING -> return Lit(next().value!!, t.pos)
            T.TEMPLATE -> return template(next())
            T.LOWER, T.UPPER -> {
                if (t.text == "_") fail("'_' can only be used in patterns and types")
                // `for x in xs` and `for (x in xs)`, but not a function of the program that has that name.
                val first = toks[p + 1].let { if (it.isText("(")) toks[p + 2] else it }
                if (t.text in Habits.VALUES && first.type in NAMES && !toks[p + 1].newlineBefore && (first === toks[p + 1] || toks[p + 3].type in NAMES)) throw KorvaiError(t.pos, "unknown name '${t.text}'", Habits.VALUES[t.text])
                return Name(next().text, t.pos)
            }
            T.EOF -> fail("unexpected end of file")
            else -> Unit
        }
        return when {
            accept("true") -> Lit(true, t.pos)
            accept("false") -> Lit(false, t.pos)
            accept("(") -> nested(true) {
                val items = commaList(")") { expr() }
                when (items.size) {
                    0 -> Lit(Unit, t.pos)
                    1 -> items[0]
                    else -> TupleExpr(items, t.pos)
                }
            }
            accept("[") -> nested(true) { ListExpr(commaList("]") { expr() }, t.pos) }
            at("{") -> lambda()
            accept("if") -> {
                val cond = head()
                val then = block()
                val otherwise = if (accept("else")) (if (at("if")) headed { primary() } else block()) else null
                // Without an 'else' there is no value that could be called.
                if (otherwise == null && at("{") && !tok.newlineBefore) fail("expected a line break or ';' before '{'")
                If(cond, then, otherwise, t.pos)
            }
            accept("match") -> match(t.pos)
            accept("handle") -> handle(t.pos)
            accept("try") -> {
                val body = block()
                if (!at("finally")) throw KorvaiError(tok.pos, "expected 'finally'; errors are caught with a Fail handler, not try", "write recover({ ... }) { err -> ... }")
                next()
                TryFinally(body, block(), t.pos)
            }
            else -> fail("expected an expression but found ${t.describe()}")
        }
    }

    /**
     * Parses the `if` or `match` that comes next. The first `{` opens its body, and only if that cannot be parsed, it is tried as
     * a trailing lambda in the head. So this never changes what a program means that can be parsed without it.
     */
    private fun headed(parse: () -> Expr): Expr {
        val start = p
        var error = try {
            return parse()
        } catch (e: KorvaiError) {
            e
        }
        while (true) {
            lambdasInHeads += trailingLambdaInHead(start) ?: throw error
            p = start
            try {
                return parse()
            } catch (e: KorvaiError) {
                // The attempt that got further is more likely to be what was meant.
                if (compareValuesBy(e.pos, error.pos, { it.line }, { it.col }) > 0) error = e
            }
        }
    }

    /** What an `if` or `match` decides on, up to the `{` of its body. */
    private fun head(): Expr {
        val start = p
        val outer = lambdaInHead
        lambdaInHead = false
        try {
            val e = nested(false) { expr() }
            if (lambdaInHead) openHeads[start] = p else openHeads.remove(start)
            return e
        } finally {
            lambdaInHead = outer
        }
    }

    /**
     * Where the `{` is that was taken for the body of the `if` or `match` at [start], but may open a trailing lambda: it
     * follows a name or arguments, looks like a lambda, and on the line where it ends another `{` follows. Not one that is known to be a lambda.
     */
    private fun trailingLambdaInHead(start: Int): Int? {
        var i = start + 1
        while (!toks[i].isText("{") || i in lambdasInHeads) {
            if (toks[i].type == T.KEYWORD && toks[i].text !in setOf("true", "false") || toks[i].type == T.EOF) return null
            i = afterGroup(i)
        }
        val brace = i
        val before = toks[brace - 1]
        if (before.type != T.LOWER && before.type != T.UPPER && !before.isText(")") && !before.isText("]")) return null

        val close = afterGroup(brace) - 1
        val arrows = ArrayList<Int>()
        i = brace + 1
        while (i < close) {
            if (toks[i].isText("->")) arrows += i
            i = afterGroup(i)
        }
        if (arrows.size > 1 || arrows.size == 1 && !atLambda(brace)) return null // the arms of a match

        i = close + 1
        while (toks[i].type != T.EOF && !toks[i].newlineBefore && (toks[i].type != T.KEYWORD || toks[i].text in setOf("true", "false")) && toks[i].text !in setOf("}", ")", "]", ";", ",", "->")) {
            if (toks[i].isText("{")) return brace
            i = afterGroup(i)
        }
        return null
    }

    /** The index after the token at [i], or after all that it encloses if it opens a group. */
    private fun afterGroup(i: Int): Int {
        var depth = 0
        var at = i
        while (toks[at].type != T.EOF) {
            val t = toks[at++]
            if (t.type == T.SYMBOL) when (t.text) {
                "(", "[", "{" -> depth++
                ")", "]", "}" -> depth--
            }
            if (depth <= 0) break
        }
        return at
    }

    private fun noTemplate(what: String): Nothing =
        throw KorvaiError(tok.pos, "$what is fixed, so it cannot have '\${' in it", "write \\\${ if it is meant as text")

    /** `"a${b}c"` means `"a" + b.toString + "c"`. */
    private fun template(t: Token): Expr {
        var out: Expr? = null
        for (part in t.value as List<*>) {
            if (part == "") continue
            @Suppress("UNCHECKED_CAST")
            val e = if (part is String) Lit(part, t.pos) else Parser(part as List<Token>).inTemplate().let { Select(it, "toString", it.pos) }
            out = out?.let { Binary("+", it, e, e.pos) } ?: e
        }
        return out!!
    }

    private fun inTemplate(): Expr {
        if (at("}")) fail("expected an expression between '\${' and '}'")
        return expr().also { expect("}") }
    }

    private fun match(pos: Pos): Expr {
        val subject = head()
        expect("{")
        val arms = ArrayList<Arm>()
        while (!accept("}")) {
            val pat = pattern()
            // A '->' ends it, so a '{' can only be a lambda.
            val guard = if (accept("if")) nested(true) { expr() } else null
            expect("->")
            arms += Arm(pat, guard, bodyExpr())
            endOfItem(allowComma = true)
        }
        if (arms.isEmpty()) throw KorvaiError(pos, "match needs at least one arm")
        return Match(subject, arms, pos)
    }

    private fun handle(pos: Pos): Expr {
        val inner = at("handle")
        var e = if (at("{")) block() else nested(true) { expr() }
        if (!at("with")) {
            if (inner) throw KorvaiError(tok.pos, "expected 'with', as those above belong to the inner 'handle'", "write one 'handle', which can have several 'with' parts")
            fail("expected 'with'")
        }
        // Each is around all that is above it.
        var at = pos
        while (accept("with")) {
            e = if (tok.type == T.LOWER) errorPart(e, at) else effectPart(e, at)
            at = tok.pos
        }
        return e
    }

    /** `with x: A -> ...` is `recover` for one case. */
    private fun errorPart(body: Expr, pos: Pos): Expr {
        val name = tok.pos
        val param = Param(lower("a name for the error"), if (accept(":")) type() else null, null, name)
        expect("->")
        return Call(Name("\$recover", pos), listOf(Lambda(emptyList(), body, body.pos), Lambda(listOf(param), bodyExpr(), name)).map { Arg(null, it) }, pos)
    }

    private fun effectPart(body: Expr, pos: Pos): Expr {
        val effect = upper("an effect name, or a name for an error, as in: with x: NotFound -> ...")
        val args = if (at("[")) typeArgs() else emptyList()
        expect("{")
        val clauses = ArrayList<Clause>()
        var ret: Clause? = null
        while (!accept("}")) {
            val cpos = tok.pos
            if (accept("return")) {
                if (ret != null) throw KorvaiError(cpos, "duplicate return clause")
                val name = lower("a name for the result")
                expect("->")
                ret = Clause("return", listOf(name), bodyExpr(), cpos)
            } else {
                val op = lower("an operation name")
                expect("(")
                val params = commaList(")") { lower("a parameter name") }
                expect("->")
                clauses += Clause(op, params, bodyExpr(), cpos)
            }
            endOfItem(allowComma = true)
        }
        return Handle(body, effect, args, clauses, ret, pos)
    }

    // ---- Patterns ----

    /** Not [typed] is what a type can come after, as in `val x: Int = 1`. */
    private fun pattern(typed: Boolean = true): Pattern {
        val t = tok
        return when {
            t.type == T.TEMPLATE -> noTemplate("a pattern")
            t.type == T.INT || t.type == T.DOUBLE || t.type == T.STRING -> LitPat(next().value!!, t.pos)
            accept("true") -> LitPat(true, t.pos)
            accept("false") -> LitPat(false, t.pos)
            accept("-") -> when (val v = next().value) {
                is Long -> LitPat(-v, t.pos)
                is Double -> LitPat(oneZero(-v), t.pos)
                else -> fail("expected a number after '-'", t)
            }
            t.type == T.LOWER -> {
                val p = if (next().text == "_") WildPat(t.pos) else VarPat(t.text, t.pos)
                if (!typed || !accept(":")) p
                else if (at(":")) throw KorvaiError(tok.pos, "a list is not matched with ::", Habits.REST)
                else if (tok.type != T.UPPER) fail("expected a type but found ${tok.describe()}")
                else TypePat(p, next().text, t.pos)
            }
            t.type == T.UPPER -> {
                next()
                CtorPat(t.text, if (!tok.newlineBefore && accept("(")) commaList(")") { pattern() } else emptyList(), t.pos)
            }
            accept("(") -> {
                val items = commaList(")") { pattern() }
                when (items.size) {
                    0 -> LitPat(Unit, t.pos)
                    1 -> items[0]
                    else -> TuplePat(items, t.pos)
                }
            }
            accept("[") -> listPattern(t.pos)
            else -> throw KorvaiError(t.pos, "expected a pattern but found ${t.describe()}", Habits.REST.takeIf { t.isText("*") })
        }
    }

    /** After its `[`. */
    private fun listPattern(pos: Pos): Pattern {
        var rest: Pattern? = null
        val items = commaList("]") {
            val t = tok
            when {
                !accept("..") -> pattern().also { if (rest != null) throw restNotLast(rest!!.pos) }
                rest != null -> throw restNotLast(rest!!.pos)
                else -> {
                    val name = tok
                    rest = if (at("]") || at(",")) WildPat(t.pos)
                    else if (name.type == T.LOWER) next().let { if (it.text == "_") WildPat(t.pos) else VarPat(it.text, it.pos) }
                    else throw KorvaiError(name.pos, "expected a name for the rest of the list after '..', but found ${name.describe()}", Habits.REST)
                    null
                }
            }
        }
        return ListPat(items.filterNotNull(), rest, pos)
    }

    private fun restNotLast(pos: Pos) =
        KorvaiError(pos, "the rest of a list has to be the last thing in its pattern", "for the end of a list, use `last`, or match `xs.reverse`")
}

/** What a name is as a token. */
private val NAMES = setOf(T.LOWER, T.UPPER)

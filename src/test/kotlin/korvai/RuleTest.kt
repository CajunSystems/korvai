package korvai

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** `value`, and records with `where`. */
class RuleTest : KorvaiTest() {
    private val decls = """
        type EmailError = NotAnEmail
        type StayError = EndsFirst | TooLong
        value Email(text: String) where text.contains("@") else NotAnEmail
        record Stay(from: Int, to: Int = 9)
          where from < to else EndsFirst
          where to - from <= 30 else TooLong
        value UserId(id: Int)
        record Signup(user: UserId, email: Email, stay: Stay)
        fun told[A, e](body: () -> A / {Fail[Invalid[Any]] | e}): String / e = recover({ body().toString }) { e -> e.message }
    """

    private fun lines(vararg s: String) = s.joinToString("\n")

    /** Korvai code for a string with [s] in it. */
    private fun quoted(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    /** What reading each of [texts] as a [type] gives. */
    private fun read(type: String, decls: String, vararg texts: String) =
        main(texts.joinToString("\n") { "println(told { ${quoted(it)}.parseJson[$type] })" }, decls)

    // ---- Making one ----

    @Test
    fun `whatever makes one checks the rules`() = assertEquals(
        lines(
            "Email(\"a@b\")", "NotAnEmail", "Stay(1, 9)", "EndsFirst", "TooLong",
            "Stay(1, 5)", "EndsFirst", "TooLong", "Stay(2, 3)", "[Email(\"a@\"), Email(\"@\")]", "NotAnEmail", "EndsFirst",
        ),
        main(
            """
            val at = "a@b"
            val one = 1
            println(told { Email(at) })
            println(told { Email(at.replace("@", "")) })
            println(told { Stay(one) })
            println(told { Stay(one * 9) })
            println(told { Stay(to = 100, from = one) })
            val s = Stay(1)
            println(told { s.copy(to = 5) })
            println(told { s.copy(to = one, from = 2) })
            println(told { s.copy(to = 50) })
            println(told { s.copy(to = 3).copy(from = 2) })
            println(told { ["a@", "@"].map(Email) })
            println(told { ["a@", "b"].map(Email) })
            val make: (Int, Int) -> Stay / {Fail[Invalid[Any]]} = Stay
            println(told { make(2, 1) })
            """,
            decls,
        ),
    )

    @Test
    fun `all rules are asked, and errors can use the fields`() = assertEquals(
        lines("Invalid([Problem(\"\", NotOver(1, 5)), Problem(\"\", Steps(\"steps\"))])", "Invalid([Problem(\"\", Broken(\"n % 2 == 0 && f(\\\"a  b\\\", [n]) > 0\"))])", "A(6)"),
        main(
            """
            val one = 1
            println(recover({ A(n = one).toString }) { e -> e.toString })
            println(recover({ B(n = one).toString }) { e -> e.toString })
            println(told { A(6 * one) })
            """,
            """
            $decls
            fun f(s: String, ns: List[Int]): Int = s.size + ns.size
            record A(n: Int)
              where n > 5 else NotOver(n, 5)
              where {
                var m = n
                m = m * n
                m > 30
              } else { val s = "step"; Steps(s + "s") }
            type AError = NotOver(n: Int, least: Int) | Steps(s: String)
            record B(n: Int)
              where n % 2 == 0 &&
                // Why not?
                f("a  b", [n])   > 0
            """,
        ),
    )

    /** An error ends what comes after it, as everywhere. Only JSON goes on to the next value. */
    @Test
    fun `by hand the first value that is not valid ends it`() = assertEquals(
        lines("Above\nOdd", "email: NotAnEmail\nstay: Above\nstay: Odd", "NotAnEmail", "[0]: NotAnEmail\n[1]: NotAnEmail"),
        main(
            """
            val bad = "x"
            println(told { Both(stay = Late(9, bad.size), email = Email(bad)) })
            println(told { "{\"email\": \"x\", \"stay\": {\"from\": 9, \"to\": 1}}".parseJson[Both] })
            println(told { [bad, bad].map(Email) })
            println(told { "[\"x\", \"x\"]".parseJson[List[Email]] })
            """,
            """
            $decls
            type LateError = Above | Odd
            record Late(from: Int, to: Int)
              where from < to else Above
              where to % 2 == 0 else Odd
            record Both(email: Email, stay: Late)
            """,
        ),
    )

    /** What `docs/rules.md` says about a new rule in a library. */
    @Test
    fun `what a new rule changes for others`() {
        val source = """
            import lib.{Code, CodeError}
            fun text(p: Problem[Code]): String = match p.error { x: CodeError -> kind(x); x: BuiltinError -> p.message }
            fun kind(e: CodeError): String = match e { Short -> "short" }
            fun read(s: String): Code / {Fail[Invalid[Code]]} = s.parseJson[Code]
        """.trimIndent() + "\n"
        fun wrong(lib: String, more: String = "", errors: String = "Short") =
            assertThrows { Korvai.load("test.krv", source + more) { path -> if (path == listOf("lib")) "lib.krv" to "pub type CodeError = $errors\n$lib" else null } }.map { it.substringAfter(": ") }
        val code = "pub value Code(text: String) where text.size > 2 else Short"
        val make = "fun make(s: String): Code / {Fail[Invalid[Code]]} = Code(s)\nval c: Code = Code(\"abcdef\")"
        assertEquals(emptyList(), wrong(code, make))
        // One more with an error that was there changes nothing but for constants.
        assertEquals(listOf("this Code is not valid: Short"), wrong("$code where text.size < 5 else Short", make))
        assertEquals(listOf("match does not cover Long"), wrong("$code where text.size < 5 else Long", errors = "Short | Long"))
        // An error of another type, through a field.
        assertEquals(
            listOf("match does not cover PartError, which Part gives (lib.krv:3)"),
            wrong("pub type PartError = Odd\npub value Part(n: Int) where n % 2 == 0 else Odd\npub record Code(text: String, part: Part) where text.size > 2 else Short"),
        )
        // The first one of all. Reading JSON could fail before.
        val plain = "import lib.{Pt}\nfun make(n: Int): Pt = Pt(n)\nfun change(p: Pt, n: Int): Pt = p.copy(x = n)\nfun read(s: String): Pt / {Fail[Invalid[Pt]]} = s.parseJson[Pt]"
        fun first(rule: String) = assertThrows { Korvai.load("test.krv", plain) { path -> if (path == listOf("lib")) "lib.krv" to "pub record Pt(x: Int) $rule" else null } }.map { it.substringAfter(": ") }
        assertEquals(emptyList(), first(""))
        assertEquals(listOf("Pt performs Fail[Invalid[Pt]], but 'make' must be pure", "copy performs Fail[Invalid[Pt]], but 'change' must be pure"), first("where x > 0"))
    }

    @Test
    fun `reading a good one cannot fail`() = assertEquals(
        "3 7 a@b x",
        main(
            """
            val s = Stay(3, 7)
            val Stay(from, to) = s
            val Email(text) = Email("a@b")
            println("${'$'}{from} ${'$'}{s.to} ${'$'}{text} ${'$'}{match s { Stay(3, _) -> "x"; _ -> "y" }}")
            """,
            decls,
        ),
    )

    @Test
    fun `constants are checked by the compiler`() {
        assertEquals(
            "Email(\"a@b\") Stay(-3, 9) [Some(Stay(0, 6))] Wait(5s) Signup(UserId(1), Email(\"@\"), Stay(1, 2))",
            main("println(\"${'$'}{admin} ${'$'}{Stay(-3)} ${'$'}{[Some(Stay(to = 2 * 3, from = 0))]} ${'$'}{Wait(5.seconds)} ${'$'}{Signup(UserId(1), Email(\"@\"), Stay(1, 2))}\")", "$decls\nval admin: Email = Email(\"a@b\")\nrecord Wait(d: Duration) where d < 1.minute"),
        )
        assertEquals(
            listOf(
                "11:20 this Email is not valid: NotAnEmail",
                "13:14 this Stay is not valid: TooLong",
                "14:17 this Stay is not valid: EndsFirst",
            ),
            errors("$decls\nval admin: Email = Email(\"root\")\nfun f(n: Int): List[Stay] =\n            [Stay(1, 99)]\nfun g(n: Stay = Stay(9)) = Email(\"@\")".trimIndent().trimStart('\n')).sortedBy { it.substringBefore(':').toInt() },
        )
        assertEquals(listOf("3:14 E performs Fail[Invalid[E]], but 'f' must be pure"), errors("fun one(): Int = 1\nrecord E(n: Int = one()) where n > 0\nfun f(): E = E()"))
        // What is no constant can fail, however clear it is to a reader.
        assertEquals(listOf("2:27 E performs Fail[Invalid[E]], but 'f' must be pure"), errors("record E(n: Int) where n > 0\nfun f(): E = { val n = 1; E(n) }"))
        assertEquals(listOf("2:20 copy performs Fail[Invalid[E]], but 'f' must be pure"), errors("record E(n: Int) where n > 0\nfun f(e: E): E = e.copy(n = 1)"))
    }

    @Test
    fun `constants that cannot be checked are errors`() {
        fun error(decls: String) = errors("$decls\nfun main() = println(A(1).toString)").single().substringAfter(' ')
        assertEquals("this A is not valid: does not meet 3 / (n - 1) > 0: division by zero", error("record A(n: Int) where 3 / (n - 1) > 0"))
        assertEquals("the rules of A cannot be checked here: this takes too many steps", error("fun f(n: Int): Boolean = f(n + 1)\nrecord A(n: Int) where f(n)"))
        assertEquals("the rules of A cannot be checked here: this takes too many steps", error("fun f(n: Int): Int = f(n + 1)\nval limit: Int = f(1)\nrecord A(n: Int) where n < limit"))
        // Nobody asks about this one, nor about a val that no rule needs.
        assertEquals("A(1)", main("println(A(1).toString)", "fun f(n: Int): Int = if n == 0 { 0 } else { f(n - 1) }\nval slow = f(6000000)\nrecord A(n: Int) where n < 5\nrecord B(n: Int) where n < slow"))
    }

    // ---- JSON ----

    @Test
    fun `a value is its field in JSON`() = assertEquals(
        lines(
            "{\"user\":1,\"email\":\"@\",\"stay\":{\"from\":1,\"to\":2}}", "Signup(UserId(1), Email(\"@\"), Stay(1, 2))",
            "[UserId(1), UserId(2)]", "[1]: expected Int, found \"x\"\n[2]: expected Int, found null",
            "Tags([\"a\", \"b\"])", "Order(Tags([]), None)", "Order(Tags([]), Some(UserId(1)))", "tags: this is missing\nby: expected Int, found an object",
            "In(Point(1, 2))", "y: this is missing", "Raw(JsonNull)", "{\"a\":[[1]]}",
        ),
        main(
            """
            val s = Signup(UserId(1), Email("@"), Stay(1, 2)).toJson.toText
            println(s)
            println(told { s.parseJson[Signup] })
            println(told { "[1, 2]".parseJson[List[UserId]] })
            println(told { "[1, \"x\", null]".parseJson[List[UserId]] })
            println(told { "[\"a\", \"b\"]".parseJson[Tags[String]] })
            println(told { "{\"tags\": []}".parseJson[Order] })
            println(told { "{\"tags\": [], \"by\": 1}".parseJson[Order] })
            println(told { "{\"by\": {}}".parseJson[Order] })
            println(told { "{\"x\": 1, \"y\": 2}".parseJson[In] })
            println(told { "{\"x\": 1}".parseJson[In] })
            println(told { "null".parseJson[Raw] })
            println(emptyMap().put("a", Tags([Tags([1])])).toJson.toText)
            """,
            """
            $decls
            value Tags[A](all: List[A])
            record Order(tags: Tags[Int], by: Option[UserId])
            record Point(x: Int, y: Int)
            value In(p: Point)
            value Raw(json: Json)
            """,
        ),
    )

    @Test
    fun `JSON has every rule that is broken, in its order`() {
        assertEquals(
            lines(
                "email: NotAnEmail", "stay: EndsFirst",
                "user: expected Int, found \"x\"", "email: NotAnEmail", "stay.to: this is missing",
                "Signup(UserId(7), Email(\"a@b\"), Stay(5, 7))",
            ),
            read(
                "Signup", decls, """{"user": 7, "email": "ann", "stay": {"from": 5, "to": 2}}""", """{"user": "x", "email": "ann", "stay": {"from": 5}}""",
                """{"user": 7, "email": "a@b", "stay": {"from": 5, "to": 7}}""",
            ),
        )
        assertEquals(
            lines("[0]: EndsFirst", "[1].from: expected Int, found null", "[2]: TooLong", "[0]: EndsFirst\n[1]: EndsFirst"),
            read("List[Stay]", decls, """[{"from": 1, "to": 0}, {"from": null, "to": 1}, {"from": 1, "to": 90}, {"from": 1, "to": 3}]""", """[{"from": 1, "to": 0}, {"from": 1, "to": 0}]"""),
        )
        assertEquals("a: EndsFirst\n[\"b c\"]: EndsFirst", read("Map[String, Stay]", decls, """{"a": {"from": 1, "to": 0}, "b c": {"from": 1, "to": 1}}"""))
        assertEquals("NotAnEmail", read("Email", decls, "\"x\""))
        // `to` asks too, and nothing asks about JSON that no type looks into.
        assertEquals("NotAnEmail\nJsonText(\"x\")", main("""println(told { JsonText("x").to[Email] }); println(told { "\"x\"".parseJson[Json] })""", decls))
    }

    @Test
    fun `a rule can count on the rules inside`() = assertEquals(
        lines("in.n: IsZero", "TooMuch", "Out(In(NotZero(5)))", "[0].in.n: IsZero\n[1]: TooMuch"),
        main(
            """
            println(told { "{\"in\": {\"n\": 0}}".parseJson[Out] })
            println(told { "{\"in\": {\"n\": 1}}".parseJson[Out] })
            println(told { "{\"in\": {\"n\": 5}}".parseJson[Out] })
            println(told { "[{\"in\": {\"n\": 0}}, {\"in\": {\"n\": 1}}]".parseJson[List[Out]] })
            """,
            "$decls\ntype ZeroError = IsZero\ntype OutError = TooMuch\nvalue NotZero(n: Int) where n != 0 else IsZero\nrecord In(n: NotZero)\nrecord Out(in: In) where 10 / in.n.n < 5 else TooMuch",
        ),
    )

    @Test
    fun `not more than 20 problems`() {
        fun count(text: String) = run("$decls\nfun main() = { val s = readLine().orElse { \"\" }; println(recover({ s.parseJson[List[Email]].size }) { e -> e.problems.size }.toString) }", listOf(text))
        assertEquals("20", count(List(50_000) { "\"x\"" }.toString()))
        assertEquals("20", count(List(100) { if (it % 2 == 0) "\"x\"" else "1" }.toString()))
        assertEquals("19", count(List(50_000) { if (it % 2700 == 0) "\"x\"" else "\"@\"" }.toString()))
        assertEquals("50000", count(List(50_000) { "\"@\"" }.toString()))
    }

    @Test
    fun `after 20 problems no rule is asked`() {
        fun problems(last: String, rules: String) = main(
            "println(recover({ \"[${"3, ".repeat(19)}$last]\".parseJson[List[N]].size }) { e -> e.problems.size }.toString)", "value N(n: Int) $rules",
        )
        assertEquals("19", problems("5", "where n != 3"))
        assertEquals("20", problems("4", "where n != 3 where n != 4 where n != 4 || n > 9 where n < 4 || n > 4"))
        // What stops the reading does not hide the rules before it.
        val many = "3, 1" + ", true".repeat(25)
        assertEquals("[0] [2] [20] 20", main("println(recover({ \"[$many]\".parseJson[List[N]]; \"\" }) { e -> [0, 1, 19].map({ i -> match e.problems.get(i) { Some(p) -> p.at; None -> \"\" } }).join(\" \") + \" ${'$'}{e.problems.size}\" })", "value N(n: Int) where n != 3"))
        // The rule would panic for the last one.
        assertEquals("20", problems("3, 7", "where 6 / (n - 7) > 0"))
    }

    @Test
    fun `types with themselves inside, and with parameters`() = assertEquals(
        lines("Tree(Pair(1, 2), [Tree(Pair(1, 1), [])])", "all[0].all[1].p: NoOrder", "Children(3)", "Max([1, 2], 2)", "Over(2)"),
        main(
            """
            println(told { "{\"p\": {\"a\": 1, \"b\": 2}, \"all\": [{\"p\": {\"a\": 1, \"b\": 1}, \"all\": []}]}".parseJson[Tree] })
            println(told { "{\"p\": {\"a\": 1, \"b\": 2}, \"all\": [{\"p\": {\"a\": 1, \"b\": 1}, \"all\": [${leaf(1)}, ${leaf(0)}]}]}".parseJson[Tree] })
            println(told { "{\"p\": {\"a\": 1, \"b\": 2}, \"all\": [${leaf(1)}, ${leaf(1)}, ${leaf(1)}]}".parseJson[Tree] })
            println(told { Max([1].append(2), 2) })
            println(told { Max(["a"].append("b").append("c"), 2) })
            """,
            """
            $decls
            record Pair[A](a: Int, b: Int) where a <= b else NoOrder
            type PairError = NoOrder
            type TreeError = Children(n: Int)
            type MaxError = Over(n: Int)
            record Tree(p: Pair[String], all: List[Tree]) where all.size < 3 else Children(all.size)
            record Max[A](items: List[A], n: Int) where items.size <= n else Over(n)
            """,
        ),
    )

    private fun leaf(b: Int) = "{\\\"p\\\": {\\\"a\\\": 1, \\\"b\\\": $b}, \\\"all\\\": []}"

    @Test
    fun `values without JSON are errors`() {
        assertEquals(listOf("2:17 A has no JSON: it is or contains A, a value that is an Option"), errors("value A(n: Option[Int])\nfun f(a: A) = a.toJson"))
        assertEquals(1, errors("value A(d: Duration)\nfun f(a: A) = a.toJson").size)
        // One that has nothing but itself cannot be made, but its type can be written.
        assertEquals("nested too deeply for JSON", main("println(told { \"1\".parseJson[A] })", "$decls\nvalue A(a: A)"))
    }

    // ---- Around it ----

    @Test
    fun `names of the program do not get in the way`() = assertEquals(
        lines("n: Is(0)", "Is(0)", "N(1)", "made"),
        main(
            """
            val one = 1
            println(recover({ "{\"n\": 0}".parseJson[R].toString }) { e -> e.message })
            println(recover({ N(one - 1).toString }) { e -> e.message })
            println(recover({ N(one).toString }) { e -> e.message })
            println(made())
            """,
            """
            type Problem = Invalid | List | Fail2
            fun made(): String = "made"
            fun asError(n: Int): Int = n
            fun brokenRule(): Int = 1
            fun flatMap(n: Int): Int = n
            effect Own { fail(n: Int): Int }
            value N(value: Int) where value != 0 else Is(value)
            type NError = Is(n: Int) | Broken
            record R(n: N)
            """,
        ),
    )

    @Test
    fun `rules come along with an import`() {
        val lib = "fun ok(s: String): Boolean = s.size < limit\nval limit = 4\npub value Code(text: String) where ok(text) else NotShort\npub type CodeError = NotShort\npub val best: Code = Code(\"abc\")"
        val source = "import lib.{Code, best}\ntest \"t\" { assert(recover({ \"[\\\"abc\\\", \\\"abcd\\\"]\".parseJson[List[Code]].toString }) { e -> e.message } == \"[1]: NotShort\"); assert(Code(\"abc\") == best); assert(recover({ best.copy(text = \"abcd\").text }) { e -> e.message } == \"NotShort\") }"
        fun load(lib: String, source: String) = Korvai.load("test.krv", source) { path -> if (path == listOf("lib")) "lib.krv" to lib else null }
        load(lib, source).let { m -> program(m).runTest(m.tests.single()) }
        fun error(lib: String, source: String) = assertThrows { load(lib, source) }
        assertEquals(listOf("test.krv:2:15: this Code is not valid: NotShort"), error(lib, "import lib.{Code}\nval c: Code = Code(\"abcd\")"))
        assertEquals(listOf("lib.krv:5:22: this Code is not valid: NotShort"), error(lib.replace("\"abc\"", "\"abcd\""), source))
    }

    private fun assertThrows(load: () -> Unit) = try {
        load()
        emptyList()
    } catch (e: CompileErrors) {
        e.errors.map { "${it.pos}: ${it.msg}" }
    }

    @Test
    fun `it can fail in a clause and in another fiber`() = assertEquals(
        lines("NotAnEmail", "Email(\"@\")", "EndsFirst", "NotAnEmail", "[Email(\"a@\"), Email(\"b@\")]", "done", "NotAnEmail"),
        main(
            """
            println(told { handle ask("x") with Ask { ask(s) -> resume(Email(s)) } })
            println(told { handle ask("@") with Ask { ask(s) -> resume(Email(s)) } })
            println(told { handle move(Stay(1, 2)) with Move { move(s) -> resume(s.copy(to = s.from)) } })
            println(told { par(["a@", "b", "c@"]) { s -> Email(s) } })
            println(told { par(["a@", "b@"]) { s -> Email(s) } })
            println(told { try { Email("x".trim()) } finally { println("done") } })
            """,
            "$decls\neffect Ask { ask(s: String): Email }\neffect Move { move(s: Stay): Stay }",
        ),
    )

    @Test
    fun `it fails to the handler around the clause`() = assertEquals(
        lines("EndsFirst", "EndsFirst", "Stay(1, 3)"),
        main(
            """
            println(told { handle recover({ move(Stay(1, 2)) }) { _: Invalid[Any] -> Stay(7, 8) } with Move { move(s) -> resume(s.copy(to = 0)) } })
            println(told { handle recover({ move(Stay(1, 2)) }) { _: Invalid[Any] -> Stay(7, 8) } with Move { move(s) -> resume(Stay(s.to, s.from)) } })
            println(told { handle recover({ move(Stay(1, 2)) }) { _: Invalid[Any] -> Stay(7, 8) } with Move { move(s) -> resume(s.copy(to = 3)) } })
            """,
            "$decls\neffect Move { move(s: Stay): Stay }",
        ),
    )

    @Test
    fun `a rule can go deep`() = assertEquals(
        lines("Deep(100000)", "[1]: does not meet even(n)"),
        main("println(told { Deep(\"100000\".toInt.or(1)) })\nprintln(told { \"[100000, 99999]\".parseJson[List[Deep]] })", "$decls\nfun or(o: Option[Int], n: Int): Int = match o { Some(m) -> m; None -> n }\nfun even(n: Int): Boolean = if n == 0 { true } else { odd(n - 1) }\nfun odd(n: Int): Boolean = if n == 0 { false } else { even(n - 1) }\nvalue Deep(n: Int) where even(n)"),
    )

    @Test
    fun `a rule can fill the stack`() = assertEquals(
        lines("Two(D(80000), [D(70000), D(60000)])", "b[1]: TooDeep", "D(80000)", "D(80000)"),
        main(
            """
            println(told { read("{\"a\": 80000, \"b\": [70000, 60000]}") })
            println(told { read("{\"a\": 1, \"b\": [70000, 95000]}") })
            val n = 80000
            println(told { D(n) })
            println(D(80000).toString)
            """,
            """
            $decls
            fun deep(n: Int): Int = if n == 0 { 0 } else { 1 + deep(n - 1) }
            value D(n: Int) where deep(n) == n else Wrong where deep(n) < 90000 else TooDeep
            type DError = Wrong | TooDeep
            record Two(a: D, b: List[D])
            fun read(s: String): Two / {Fail[Invalid[Any]]} = { val t = s.parseJson[Two]; t }
            """,
        ),
    )

    // It ended the program once, but then a request with a bad record could end a server.
    @Test
    fun `a rule that panics is broken`() {
        val ratio = """
            type RatioError = Zero | Small
            record Ratio(n: Int)
              where n != 0 else Zero
              where 10 / n > 2 else Small
            record Only(n: Int) where 10 / n > 2 where { [n].get(n) == Some(n) || 1 % (n - 1) == 0 }
            record Text(n: Int) where n > 0 else Bad("${'$'}{10 / n}")
            type TextError = Bad(s: String)
            value Deep(n: Int) where deep(n) >= 0
            fun deep(n: Int): Int = if n == 0 { 0 } else { 1 + deep(n - 1) }
            fun errors(n: Int): String = recover({ Ratio(n).toString }) { e -> e.errors[RatioError].toString + e.errors[BuiltinError].toString }
        """
        assertEquals(
            lines(
                "[Zero][]", "[Small][]", "Ratio(2)", "Zero", "[0]: Zero\n[1]: Small",
                "does not meet 10 / n > 2: division by zero", "does not meet { [n].get(n) == Some(n) || 1 % (n - 1) == 0 }: division by zero", "does not meet n > 0: division by zero",
                "[0].n: does not meet deep(n) >= 0: stack overflow",
            ).replace("[0].n:", "[1]:"),
            main(
                """
                val zero = 0
                [0, 9, 2].forEach { n -> println(errors(n)) }
                println(told { Ratio(2).copy(n = zero) })
                println(told { "[{\"n\": 0}, {\"n\": 9}]".parseJson[List[Ratio]] })
                println(told { "{\"n\": 0}".parseJson[Only] })
                println(told { Only(zero + 1) })
                println(told { Text(zero) })
                println(told { "[1, 100000000]".parseJson[List[Deep]] })
                """,
                "$decls\n$ratio",
            ),
        )
        assertEquals("this Ratio is not valid: Zero", errors("$ratio\nfun main() = println(Ratio(0).toString)").single().substringAfter(' '))
    }

    // The first and the third need more stack than there is at once, so the interpreter comes back to the rules from outside.
    @Test
    fun `rules go on after one that is deep`() {
        val deep = "fun deep(n: Int): Int = if n == 0 { 0 } else { 1 + deep(n - 1) }"
        val steps = "record Steps(n: Int, d: Int) where deep(n) < 0 else One where 1 / d > 0 else Zero where deep(n) < 1 else Two where d > 0 else Three\ntype StepError = One | Two | Three | Zero"
        val panics = "record Panics(n: Int, d: Int) where deep(n) == n where 1 / d > 0 where deep(n) / d > 0 where deep(n) == n"
        assertEquals(
            lines(
                "One\nTwo\nThree", "One\nTwo", "does not meet 1 / d > 0: division by zero\ndoes not meet deep(n) / d > 0: division by zero",
                "[0]: One\n[0]: Two\n[1]: One\n[1]: Two\n[1]: Three",
            ),
            main(
                """
                val n = 5000
                println(told { Steps(n, 0) })
                println(told { Steps(n, 1) })
                println(told { Panics(n, 0) })
                println(told { "[{\"n\": 5000, \"d\": 1}, {\"n\": 5000, \"d\": 0}]".parseJson[List[Steps]] })
                """,
                "$decls\n$deep\n$steps\n$panics",
            ),
        )
    }

    @Test
    fun `a rule that panics ends no other fiber`() {
        val source = """
            $decls
            fun deep(n: Int): Int = if n == 0 { 1 / n } else { 1 + deep(n - 1) }
            value D(n: Int) where deep(n) > 0
            fun main() = scope {
              val t = fork { try { Clock.sleep(1.millis); "slept" } finally { println("cleaned") } }
              try { println(told { "[5000]".parseJson[List[D]] }) } finally { println("done") }
              println(join(t))
            }
        """
        val out = java.io.ByteArrayOutputStream()
        program(Korvai.load("test.krv", source), Host(java.io.PrintStream(out))).runMain()
        assertEquals(listOf("[0]: does not meet deep(n) > 0: division by zero", "cleaned", "done", "slept"), out.toString().trim().lines().sorted())
    }

    @Test
    fun `nodes with other rules do not agree on the type`() {
        fun shape(rule: String) = Korvai.load("test.krv", "type E = Small\nrecord In(n: Int) $rule\nrecord Out(i: In)").ctors.getValue("Out").tag.shape
        assertEquals(shape("where n > 1"), shape("where n  >  1"))
        assertEquals(4, listOf("", "where n > 1", "where n > 2", "where n > 1 else Small").map(::shape).toSet().size)
        assertNotEquals(shape("where n > 1"), shape("where n > 1 where n > 1"))
    }

    @Test
    fun `random values are good exactly if their rules say so`() = assertEquals(
        "0",
        main(
            """
            var bad = 0
            [1, 2, 3, 4, 5, 6, 7, 8, 9, 10].flatMap({ n -> [n, n + 10, n + 20] }).forEach { seed -> Runtime.deterministic(seed).run {
              val from = nextInt(60)
              val to = nextInt(60)
              val good = from < to && to - from <= 30
              val made = recover({ Stay(from, to); true }) { _ -> false }
              val copied = recover({ Stay(0, 1).copy(to = to, from = from); true }) { _ -> false }
              val read = recover({ "{\"to\": ${'$'}{to}, \"from\": ${'$'}{from}}".parseJson[Stay]; true }) { _ -> false }
              if made != good || copied != good || read != good { bad = bad + 1 }
            } }
            println(bad.toString)
            """,
            decls,
        ),
    )

    // ---- What does not compile ----

    @Test
    fun `mistakes in rules`() {
        fun error(source: String) = errors(source).single()
        assertEquals("1:24 expected Boolean but found Int", error("record A(n: Int) where n"))
        assertEquals("1:35 Int is no type for an error", error("record A(n: Int) where n > 1 else n"))
        assertEquals("1:26 Console.println performs Console, but a rule of A must be pure", error("record A(n: Int) where { println(\"x\"); true }"))
        assertEquals("1:24 Fail.fail performs Fail[Int], but a rule of A must be pure", error("record A(n: Int) where fail(1)"))
        assertEquals("1:24 unknown name 'm'", error("record A(n: Int) where m > 1"))
        assertEquals("1:8 a value has exactly one field; with more it is a record", error("value A(n: Int, m: Int)"))
        assertEquals("1:8 a value has exactly one field; with more it is a record", error("value A()"))
        assertEquals("1:12 a rule needs a field to be about", error("record A() where true"))
        assertEquals("1:20 only a record or a value can have rules", error("type A = B(n: Int) where n > 1"))
        assertEquals("1:18 duplicate parameter 'n'", error("record A(n: Int, n: Int) where n > 1"))
        assertEquals("1:22 expected String but found Int", error("record A(s: String = 1) where s.isEmpty"))
    }

    @Test
    fun `value and where are ordinary names too`() = assertEquals(
        "A(3, 7) 8 Nope",
        handled("Invalid[A]", 
            "val value = 3\nval where = 7\nprintln(\"${'$'}{A(value, 7)} ${'$'}{next(where)} ${'$'}{recover({ A(where, where).toString }) { e -> e.message }}\")",
            "record A(value: Int, where: Int) where where > value else Nope\ntype AError = Nope\nfun next(value: Int): Int = value + 1",
        ),
    )
}

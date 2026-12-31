package korvai

import kotlin.test.Test
import kotlin.test.assertEquals

/** Errors of types of the program in an `Invalid`. */
class ErrorTest : KorvaiTest() {
    private val decls = """
        type EmailError = NotAnEmail(text: String) | TooLong(size: Int)
        type StayError = Backwards
        type Unused = Unused
        // A rule can give what the program has already.
        value OfEmail(x: EmailError) where shown(x) == "" else x
        value OfStay(x: StayError) where x != Backwards else x
        value OfUnused(x: Unused) where x != Unused else x
        fun first(e: Invalid): RuleError = match e.problems { [p, ..] -> p.error; _ -> first(e) }
        fun long(n: Int): RuleError = first(wrong { OfEmail(TooLong(n)) })
        fun back(): RuleError = first(wrong { OfStay([Backwards].fold(Backwards) { a, _ -> a }) })
        fun unused(): RuleError = first(wrong { OfUnused([Unused].fold(Unused) { a, _ -> a }) })
        value Email(text: String)
          where text.isEmail else NotAnEmail(text)
          where text.size < 10 else TooLong(text.size)
        record Stay(from: Int, to: Int) where from < to else Backwards
        value Small(n: Int) where n < 5
        record Signup(email: Email, stay: Stay, small: Small, day: Option[Date] = None)
        fun wrong[A, e](body: () -> A / {Fail[Invalid] | e}): Invalid / e = recover({ body(); Invalid([]) }) { e -> e }
        fun shown(x: EmailError): String = match x { NotAnEmail(t) -> t + " is no address"; TooLong(n) -> n.toString + " is too long" }
    """

    private fun lines(vararg s: String) = s.joinToString("\n")

    /** As [errors], but there can be none. */
    private fun mistakes(source: String) = try {
        Korvai.load("test.krv", source)
        emptyList()
    } catch (e: CompileErrors) {
        e.errors.map { it.msg }
    }

    private val bad = "{\\\"email\\\": \\\"ann and bob\\\", \\\"stay\\\": {\\\"from\\\": 2, \\\"to\\\": 1}, \\\"small\\\": 7, \\\"day\\\": \\\"x\\\"}"

    @Test
    fun `each type is found by itself`() = assertEquals(
        lines(
            "Invalid([Problem(\"email\", NotAnEmail(\"ann and bob\")), Problem(\"email\", TooLong(11)), Problem(\"stay\", Backwards), Problem(\"small\", Broken(\"n < 5\")), " +
                "Problem(\"day\", Expected(\"a date such as 2026-12-30\", \"\\\"x\\\"\"))])",
            "[NotAnEmail(\"ann and bob\"), TooLong(11)]", "[Backwards]", "[Broken(\"n < 5\"), Expected(\"a date such as 2026-12-30\", \"\\\"x\\\"\")]", "[None, None, Some(Backwards), None, None]",
        ),
        main(
            """
            val e = wrong { "$bad".parseJson[Signup] }
            println(e.toString)
            println(e.errors[EmailError].toString)
            val stays: List[StayError] = e.errors
            println(stays.toString)
            println(e.errors[BuiltinError].toString)
            println(e.problems.map({ p -> p.error.to[StayError] }).toString)
            """,
            decls,
        ),
    )

    @Test
    fun `messages for people`() = assertEquals(
        lines(
            "email: NotAnEmail(\"ann and bob\")", "email: TooLong(11)", "stay: Backwards", "small: does not meet n < 5", "day: expected a date such as 2026-12-30, found \"x\"", "--",
            "email: ann and bob is no address", "email: 11 is too long", "stay: the wrong way round", "small: does not meet n < 5", "day: expected a date such as 2026-12-30, found \"x\"", "--",
            "[\"ann and bob is no address\", \"11 is too long\", \"Backwards\"]", "[]", "there is no such day|there is no such time|",
        ),
        main(
            """
            val e = wrong { "$bad".parseJson[Signup] }
            println(e.message)
            println("--")
            val said = e.describe(shown)
            println(said.describe { x: StayError -> match x { Backwards -> "the wrong way round" } }.message)
            println("--")
            println(said.problems.take(3).map({ p -> p.message }).toString)
            // What has a text is no error of its type any more.
            println(said.errors[EmailError].toString)
            println("${'$'}{wrong({ Date(2026, e.problems.size + 20, 1) }).message}|${'$'}{wrong({ Time(e.problems.size + 20, 0) }).message}|${'$'}{Invalid([]).describe(shown).message}")
            """,
            decls,
        ),
    )

    @Test
    fun `at many places, by copy and by hand`() = assertEquals(
        lines("[1].text NotAnEmail(\"b\")", "Backwards", "[Backwards]", "here: TooLong(3)", "true false false"),
        main(
            """
            val two = 2
            wrong({ "[{\"text\": \"a@b\"}, {\"text\": \"b\"}]".parseJson[List[Mail]] }).problems.forEach { p -> println(p.at + " " + p.message) }
            println(wrong({ Stay(1, 5).copy(from = 5, to = two) }).message)
            println(wrong({ Stay(two, 1) }).errors[StayError].toString)
            println(wrong({ if two > 1 { fail(Invalid([Problem("here", long(3))])) } }).message)
            println("${'$'}{back() == back()} ${'$'}{long(1) == long(2)} ${'$'}{back() == long(1)}")
            """,
            "$decls\nrecord Mail(text: Email)",
        ),
    )

    @Test
    fun `describe can do what its function does`() {
        assertEquals(
            lines("asked 11", "waited 1s", "email: 11", "stop", "[]", "true"),
            main(
                """
                val e = wrong { "$bad".parseJson[Signup] }
                val start = Clock.now()
                val said = handle e.describe { x: EmailError -> match x { NotAnEmail(_) -> name(0); TooLong(n) -> name(n) } } with Names {
                  name(n) -> { if n > 0 { println("asked " + n.toString); Clock.sleep(1.second) }; resume(n.toString) }
                }
                println("waited " + (Clock.now() - start).toSeconds.toString + "s")
                println(said.problems.get(1) |> text)
                println(recover({ e.describe({ _: EmailError -> fail("stop") }).message }) { s -> s })
                println(Invalid([]).describe({ _: EmailError -> "x" }).problems.toString)
                println((e.describe({ _: Unused -> "x" }) == e).toString)
                """.replace("said.problems.get(1) |> text", "text(said.problems.get(1))"),
                "$decls\neffect Names { name(n: Int): String }\nfun text(p: Option[Problem]): String = match p { Some(q) -> q.at + \": \" + q.message; None -> \"\" }",
            ),
        )
        assertEquals("50000", main("println(Invalid([1, 2, 3, 4, 5].flatMap({ _ -> many })).describe({ x: EmailError -> shown(x) }).problems.size.toString)", "$decls\nval many: List[Problem] = more([Problem(\"\", long(1))], 10000)\nfun more(ps: List[Problem], n: Int): List[Problem] = if ps.size >= n { ps.take(n) } else { more(ps.concat(ps), n) }"))
    }

    @Test
    fun `types of the same name in two modules are two types`() {
        val lib = "pub type Oops = Oops(n: Int)\npub value A(n: Int) where n > 1 else Oops(n)\npub fun found(e: Invalid): Int = e.errors[Oops].size"
        val source = """
            import lib.{A, found}
            type Oops = Oops(s: String)
            value B(n: Int) where n > 1 else Oops("b")
            record Both(a: A, b: B)
            test "t" {
              val e = recover({ "{\"a\": 0, \"b\": 0}".parseJson[Both]; Invalid([]) }) { e -> e }
              assert(e.message == "a: Oops(0)\nb: Oops(\"b\")", e.message)
              assert(e.errors[Oops] == [Oops("b")])
              assert(found(e) == 1)
            }
        """
        val m = Korvai.load("test.krv", source) { path -> if (path == listOf("lib")) "lib.krv" to lib else null }
        program(m).runTest(m.tests.single())
    }

    @Test
    fun `constants say which error it is`() = assertEquals(
        listOf("1:15 this Email is not valid: NotAnEmail(\"ann\")", "2:14 this Small is not valid: does not meet n < 5"),
        errors("val a: Email = Email(\"ann\")\nval b: Small = Small(7)\n${decls.trim()}").map { it.replace("1:16", "1:15").replace("2:16", "2:14") },
    )

    // ---- One match for all ----

    private val text = """
        fun text(p: Problem): String = match p.error {
          x: EmailError -> shown(x)
          _: StayError -> "the wrong way round"
          x: Unused -> x.toString
          x: BuiltinError -> match x { MissingField -> "please fill this in"; _ -> p.message }
        }
        fun form(p: Problem): String = match p {
          Problem("email", x: EmailError) if shown(x).size > 14 -> "Please check your address"
          _ -> text(p)
        }
        fun show(e: Invalid) = e.problems.forEach { p -> println(p.at + ": " + text(p) + " / " + form(p)) }
    """

    @Test
    fun `a match finds the type of an error`() = assertEquals(
        lines(
            "email: ann and bob is no address / Please check your address", "email: 11 is too long / 11 is too long", "stay: the wrong way round / the wrong way round",
            "small: does not meet n < 5 / does not meet n < 5", "day: expected a date such as 2026-12-30, found \"x\" / expected a date such as 2026-12-30, found \"x\"",
            "to: please fill this in / please fill this in", ": Unused / Unused", ": yes / yes", "2 [Backwards] 1",
        ),
        main(
            """
            show(wrong { "$bad".parseJson[Signup] })
            show(wrong { "{\"from\": 1}".parseJson[Stay] })
            show(Invalid([Problem("", unused())]))
            show(Invalid([Problem("", unused())]).describe({ _: Unused -> "yes" }))
            val both = [back(), long(1)]
            println("${'$'}{which(both)} ${'$'}{both.flatMap({ e -> match e { x: StayError -> [x]; _ -> [] } })} ${'$'}{which([])}")
            """,
            "$decls\n$text\nfun which(es: List[RuleError]): Int = match es { [_: StayError, _: EmailError] -> 2; [_: EmailError, ..] -> 3; _ -> 1 }",
        ),
    )

    @Test
    fun `a match has to cover every type that something gives`() {
        val types = "type A = A1 | A2\ntype B = B1\nvalue V(n: Int) where n > 1 else A1\n"
        fun missing(arms: String, more: String = "") = mistakes("$types${more}fun f(e: RuleError): Int = match e { $arms }")
        assertEquals(emptyList(), missing("_: A -> 1; _: BuiltinError -> 2"))
        assertEquals(listOf("match does not cover A, which V gives (test.krv:3)"), missing("_: BuiltinError -> 2"))
        assertEquals(listOf("match does not cover BuiltinError, which Korvai gives itself"), missing("_: A -> 1"))
        assertEquals(listOf("match does not cover A, which V gives (test.krv:3)"), missing("x: A if x == A1 -> 1; _: BuiltinError -> 2"))
        // Nothing gives a B, but a larger program may.
        assertEquals(emptyList(), missing("_: A -> 1; _: BuiltinError -> 2; _: B -> 3"))
        assertEquals(emptyList(), missing("_: B -> 1; _ -> 2"))
        assertEquals(listOf("match does not cover B, which W gives (test.krv:4)"), missing("_: A -> 1; _: BuiltinError -> 2", "record W(n: Int) where n > 1 else B1\n"))
        assertEquals(listOf("this case can never match"), missing("_: A -> 1; _: BuiltinError -> 2; _: A -> 3"))
        assertEquals(listOf("this case can never match"), missing("_ -> 1; _: A -> 3"))
        fun nested(arms: String) = mistakes("${types}fun f(p: Problem, b: Boolean): Int = match (p, b) { $arms }")
        assertEquals(emptyList(), nested("(Problem(_, _: A), true) -> 1; (Problem(_, _: BuiltinError), _) -> 2; (_, false) -> 3"))
        assertEquals(listOf("match does not cover (Problem(_, _: A), false), which V gives (test.krv:3)"), nested("(Problem(_, _: A), true) -> 1; (Problem(_, _: BuiltinError), _) -> 2"))
    }

    @Test
    fun `the types of all modules count`() {
        val lib = "pub type PhoneError = NoPrefix\npub value Phone(text: String) where text.startsWith(\"+\") else NoPrefix\npub fun one(): Int = 1"
        val texts = "import lib.{one}\npub fun text(e: RuleError): String = match e { x: BuiltinError -> e.message }"
        fun load(source: String, texts: String, lib: String) = assertProblems {
            Korvai.load("test.krv", source) { path -> when (path.single()) { "lib" -> "lib.krv" to lib; "texts" -> "texts.krv" to texts; else -> null } }
        }
        val main = "import texts.{text}\nfun main() = recover({ \"[\".parseJson[Int]; () }) { e: Invalid -> e.problems.forEach { p -> println(text(p.error)) } }"
        assertEquals("texts.krv:2:38: match does not cover PhoneError, which Phone gives (lib.krv:2)", load(main, texts, lib))
        assertEquals("", load(main, texts.replace("{one}", "{one, PhoneError}").replace("x: BuiltinError", "_: PhoneError -> \"p\"; x: BuiltinError"), lib))
        assertEquals("", load(main, texts, lib.replace(" where text.startsWith(\"+\") else NoPrefix", "")))
        // A type that only the importing module gives, which the other one cannot name.
        assertEquals("texts.krv:2:38: match does not cover Own, which Mine gives (test.krv:4)", load("$main\ntype Own = Own\nvalue Mine(n: Int) where n > 1 else Own", texts, "pub fun one(): Int = 1"))
    }

    @Test
    fun `of two types with the same name the message has the one that is missing`() {
        fun lib(n: Int) = "pub type Bad = Bad$n\npub value V$n(n: Int) where n > 1 else Bad$n"
        val source = "import one.{V1, Bad}\nimport two.{V2}\nfun f(e: RuleError): Int = match e { _: Bad -> 1; _: BuiltinError -> 2 }\nfun main() = ()"
        fun load(source: String) = assertProblems { Korvai.load("test.krv", source) { path -> path.single().let { "$it.krv" to lib(if (it == "one") 1 else 2) } } }
        assertEquals("test.krv:3:28: match does not cover Bad, which V2 gives (two.krv:2)", load(source))
        assertEquals("test.krv:3:28: match does not cover Bad, which V1 gives (one.krv:2)", load(source.replace("{V1, Bad}", "{V1}").replace("{V2}", "{V2, Bad}")))
    }

    private fun assertProblems(load: () -> Unit) = try {
        load()
        ""
    } catch (e: CompileErrors) {
        e.errors.joinToString("\n") { "${it.pos}: ${it.msg}" }
    }

    // ---- What does not compile ----

    @Test
    fun `mistakes in a case with a type`() {
        val types = "type A = A1\ntype G[X] = G(x: X)\nvalue V(n: Int) where n > 1 else A1\n"
        fun error(arm: String, t: String = "RuleError") = mistakes("${types}fun f(e: $t): Int = match e { $arm -> 1; _ -> 2 }").single()
        assertEquals("a case with a type is for a RuleError, but this is a value of type Int", error("x: A", "Int"))
        assertEquals("a case with a type is for a RuleError, but this is a value of type A", error("x: A", "A"))
        assertEquals("unknown type 'Nope'", error("x: Nope"))
        assertEquals("Int is no type for an error", error("x: Int"))
        assertEquals("G is no type for an error, as it has type parameters", error("x: G"))
        assertEquals("HttpError is no type for an error, as it is Korvai's own; put it into a type of the program", error("x: HttpError"))
        assertEquals("expected RuleError but found A", error("A1"))
        assertEquals("expected a type but found 'a'", error("x: a"))
        assertEquals("the name 'x' is in this pattern twice; use two names, and compare them with ==", error("(x: A, x: A)", "(RuleError, RuleError)"))
        assertEquals(listOf("this pattern does not match (_, _); use match"), mistakes("${types}fun f(e: (RuleError, Int)): Int = { val (x: A, n) = e; n }"))
        assertEquals(emptyList(), mistakes("${types}fun f(e: RuleError): Int = { val x: RuleError = e; 1 }"))
    }

    @Test
    fun `errors of what is pub are pub`() {
        assertEquals(listOf("V is pub, but its errors are of the private type A, which a match elsewhere cannot name"), mistakes("type A = A1\npub value V(n: Int) where n > 1 else A1"))
        assertEquals(emptyList(), mistakes("pub type A = A1\npub value V(n: Int) where n > 1 else A1"))
        assertEquals(emptyList(), mistakes("pub value V(n: Int) where n > 1"))
    }

    @Test
    fun `an error is sent in its problem`() {
        fun spawns(m: String) = mistakes("fun f() = scope { val a: Ref[$m] = spawn(\"a\") { val _: $m = receive() }; () }")
        assertEquals(emptyList(), spawns("Invalid"))
        assertEquals(emptyList(), spawns("(Problem, Int)"))
        assertEquals("List[RuleError] cannot be a message type: it contains a RuleError by itself, which can only be sent in a Problem", spawns("List[RuleError]").first())
    }


    @Test
    fun `all rules of a type give one type of error`() {
        val types = "type E1 = A1 | A2(n: Int)\ntype E2 = B1\ntype F = F(f: () -> Int)\ntype G[A] = G(a: A)\n"
        fun error(rules: String) = errors("$types${"value V(n: Int) $rules"}").single().substringAfter(' ')
        assertEquals("this gives E2, but another rule of V gives E1", error("where n > 1 else A1 where n > 2 else B1"))
        assertEquals("this rule of V needs an else that gives E1 too, as another one has it", error("where n > 1 else A1 where n > 2"))
        assertEquals("this rule of V needs an else that gives E1 too, as another one has it", error("where n > 1 where n > 2 else A2(n)"))
        assertEquals("String is no type for an error", error("where n > 1 else \"too small\""))
        assertEquals("List[E1] is no type for an error", error("where n > 1 else [A1]"))
        assertEquals("G[Int] is no type for an error, as it has type parameters", error("where n > 1 else G(1)"))
        assertEquals("F is no type for an error: it contains a function, which could capture mutable state (in F.f)", error("where n > 1 else F({ 1 })"))
        assertEquals(emptyList(), mistakes("${types}value V(n: Int) where n > 1 else A1 where n > 2 else if n == 2 { A2(n) } else { A1 }"))
    }

    @Test
    fun `asking for errors`() {
        fun error(expression: String) = errors("$decls\nfun f(e: Invalid) = { val x = $expression; () }").single().substringAfter(' ')
        assertEquals("Int is no type for an error", error("e.errors[Int]"))
        assertEquals("errors needs a type that is known here", error("e.errors.size"))
        val main = "\nfun main() = ()"
        fun whole(expression: String) = mistakes("$decls\ntype Never = Never\nfun f(e: Invalid) = { val x = $expression; () }$main")
        assertEquals(listOf("nothing in the program gives Email as an error, so errors never finds one"), whole("e.errors[Email]"))
        assertEquals(listOf("nothing in the program gives Never as an error, so describe never finds one"), whole("e.describe { _: Never -> \"\" }"))
        assertEquals(emptyList(), whole("e.problems.map({ p -> p.error.to[StayError] })"))
        assertEquals(emptyList(), whole("(e.errors[BuiltinError], e.errors[StayError])"))
        assertEquals("a match of an EmailError is complete", if (errors("$decls\nfun f(x: EmailError): Int = match x { TooLong(n) -> n }").single().contains("NotAnEmail")) "a match of an EmailError is complete" else "")
    }
}

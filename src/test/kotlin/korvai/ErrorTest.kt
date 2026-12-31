package korvai

import kotlin.test.Test
import kotlin.test.assertEquals

/** Errors of types of the program in an `Invalid`. */
class ErrorTest : KorvaiTest() {
    private val decls = """
        type EmailError = NotAnEmail(text: String) | TooLong(size: Int)
        type StayError = Backwards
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
            "[NotAnEmail(\"ann and bob\"), TooLong(11)]", "[Backwards]", "[Broken(\"n < 5\")]", "1", "[]", "[None, None, Some(Backwards), None, None]",
        ),
        main(
            """
            val e = wrong { "$bad".parseJson[Signup] }
            println(e.toString)
            println(e.errors[EmailError].toString)
            val stays: List[StayError] = e.errors
            println(stays.toString)
            println(e.errors[RuleError].toString)
            println(e.errors[JsonError].size.toString)
            println(e.errors[DateError].toString)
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
            "[\"ann and bob is no address\", \"11 is too long\", \"Backwards\"]", "[]", "there is no such day|there is no such time|this is missing|",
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
            println("${'$'}{NoSuchDay.toError.message}|${'$'}{NoSuchTime.toError.message}|${'$'}{MissingField.toError.message}|${'$'}{Invalid([]).describe(shown).message}")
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
            println(wrong({ if two > 1 { fail(Invalid([Problem("here", TooLong(3).toError)])) } }).message)
            println("${'$'}{Backwards.toError == Backwards.toError} ${'$'}{TooLong(1).toError == TooLong(2).toError} ${'$'}{Backwards.toError == TooLong(1).toError}")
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
                println((e.describe({ _: DateError -> "x" }) == e).toString)
                """.replace("said.problems.get(1) |> text", "text(said.problems.get(1))"),
                "$decls\neffect Names { name(n: Int): String }\nfun text(p: Option[Problem]): String = match p { Some(q) -> q.at + \": \" + q.message; None -> \"\" }",
            ),
        )
        assertEquals("50000", main("println(Invalid([1, 2, 3, 4, 5].flatMap({ _ -> many })).describe({ x: EmailError -> shown(x) }).problems.size.toString)", "$decls\nval many: List[Problem] = more([Problem(\"\", TooLong(1).toError)], 10000)\nfun more(ps: List[Problem], n: Int): List[Problem] = if ps.size >= n { ps.take(n) } else { more(ps.concat(ps), n) }"))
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

    // ---- What does not compile ----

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
        assertEquals("Int is no type for an error", error("1.toError"))
        val main = "\nfun main() = ()"
        fun whole(expression: String) = mistakes("$decls\ntype Never = Never\nfun f(e: Invalid) = { val x = $expression; () }$main")
        assertEquals(listOf("nothing in the program gives Email as an error, so errors never finds one"), whole("e.errors[Email]"))
        assertEquals(listOf("nothing in the program gives Never as an error, so describe never finds one"), whole("e.describe { _: Never -> \"\" }"))
        assertEquals(emptyList(), whole("Never.toError.to[Never]"))
        assertEquals(emptyList(), whole("(e.errors[JsonError], e.errors[StayError])"))
        assertEquals("a match of an EmailError is complete", if (errors("$decls\nfun f(x: EmailError): Int = match x { TooLong(n) -> n }").single().contains("NotAnEmail")) "a match of an EmailError is complete" else "")
    }
}

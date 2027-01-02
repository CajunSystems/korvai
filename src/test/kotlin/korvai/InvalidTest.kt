package korvai

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** `Invalid[T]`: which record it is about, who gets it, and what a `match` on its errors has to cover. */
class InvalidTest : KorvaiTest() {
    private fun mistakes(source: String) = try {
        Korvai.load("test.krv", source)
        emptyList()
    } catch (e: CompileErrors) {
        e.errors.map { it.msg }
    }

    private val decls = """
        type ZipError = NotAZip
        type A = A1
        value Zip(text: String) where text.size == 2 else NotAZip
        value Age(n: Int) where n > 3
        record Page[X](x: X, n: Int) where n > 0
        record Item(n: Int)
        record Order(z: Zip)
        fun a(): Int / {Fail[A]} = fail(A1)
        fun z(s: String): Int / {Fail[Invalid[Zip]]} = Zip(s).text.size
        fun g(n: Int): Int / {Fail[Invalid[Age]]} = Age(n).n
        fun any(s: String, n: Int): Int / {Fail[Invalid[Any]]} = z(s) + g(n)
        fun over[e](n: Int, f: () -> Int / e): Int / e = recover({ f() + Page("a", n).n }) { _: Invalid[Page[String]] -> 1 }
    """.trimIndent() + "\n"

    @Test
    fun `what compiles`() {
        val all = mapOf(
            "two by hand" to "fun f(): Int / {Fail[Invalid[Zip] | Invalid[Age]]} = z(\"a\") + g(1)",
            "any case" to "fun f(): String = recover({ z(\"a\") + g(1); \"\" }) { x: Invalid[Any] -> x.message }",
            "case then any" to "fun f(): String = recover({ z(\"a\") + g(1); \"\" }) {\n x: Invalid[Zip] -> x.message\n x: Invalid[Any] -> x.message\n }",
            "case where row says any" to "fun f(): Int / {Fail[Invalid[Any]]} = recover({ any(\"a\", 1) }) { x: Invalid[Zip] -> 1 }",
            "list and other list" to "fun f(s: String): Int / {Fail[Invalid[List[Item]] | Invalid[List[Order]]]} = s.parseJson[List[Item]].size + s.parseJson[List[Order]].size",
            "page and list of page" to "fun f(s: String, n: Int): Int / {Fail[Invalid[Page[Int]] | Invalid[List[Page[Int]]]]} = Page(1, n).n + s.parseJson[List[Page[Int]]].size",
            "generic page" to "fun mk[X](x: X, n: Int): Page[X] / {Fail[Invalid[Page[X]]]} = Page(x, n)\nfun f(n: Int): Page[Int] / {Fail[Invalid[Page[Int]]]} = mk(1, n)",
            "callback other" to "fun f(): Int / {Fail[Invalid[Zip] | Invalid[Age]]} = over(1, { z(\"a\") })",
            "callback with the same record" to "fun f(n: Int): Int / {Fail[Invalid[Page[Int]]]} = over(1, { Page(1, n).n })",
            "callback that can fail with any" to "fun f(): Int / {Fail[Invalid[Any]]} = over(1, { any(\"a\", 1) })",
            "mapFail any" to "fun f(): Int / {Fail[A]} = mapFail({ z(\"a\") + g(1) }) { x: Invalid[Any] -> A1 }",
            "mapFail any and A" to "fun f(): Int / {Fail[Int]} = mapFail({ z(\"a\") + g(1) + a() }) {\n x: A -> 1\n x: Invalid[Any] -> 2\n }",
            "handle single" to "fun f(): String = handle { z(\"a\"); \"\" } with Fail { fail(e) -> e.message }",
            "fork other" to "fun f(): Int / {Fiber, Fail[Invalid[Zip]]} = scope { recover({ fork { z(\"a\") }; g(1) }) { _: Invalid[Age] -> 2 } }",
            "errors" to "fun f(s: String): List[ZipError] = recover({ Zip(s); [] }) { e -> e.errors[ZipError] }",
            "date" to "fun f(n: Int): Date / {Fail[Invalid[Date]]} = Date(2026, n, 1)",
            "copy" to "fun f(n: Int, p: Page[Int]): Page[Int] / {Fail[Invalid[Page[Int]]]} = p.copy(n = n)",
            "mapFail one any" to "fun f(): Int / {Fail[A]} = mapFail({ z(\"a\") }) { x: Invalid[Any] -> A1 }",
            "list in list any" to "fun f(s: String): String = recover({ s.parseJson[List[List[Order]]]; \"\" }) { x: Invalid[Any] -> x.message }",
            "any of one" to "fun f(e: Invalid[Zip]): Invalid[Any] = e.any",
            "any of a problem" to "fun f(p: Problem[Zip]): Problem[Any] = p.any",
            "a pattern" to "fun f(e: Invalid[Zip]): Int = match e { Invalid(ps) -> ps.size }",
        )
        assertEquals(emptyMap(), all.mapValues { (_, f) -> mistakes(decls + f) }.filterValues { it.isNotEmpty() })
    }

    @Test
    fun `what does not compile`() {
        val all = mapOf(
            "forgotten" to "fun f(): Int = recover({ z(\"a\") + g(1) }) { x: Invalid[Zip] -> 1 }",
            "untyped" to "fun f() = recover({ z(\"a\") + g(1) }) { e -> println(e.message); 1 }",
            "any first" to "fun f(): String = recover({ z(\"a\") + g(1); \"\" }) {\n x: Invalid[Any] -> x.message\n x: Invalid[Zip] -> x.message\n }",
            "any stays" to "fun f(): Int = recover({ any(\"a\", 1) }) { x: Invalid[Zip] -> 1 }",
            "any is not a zip" to "fun f(): Int / {Fail[Invalid[Zip]]} = any(\"a\", 1)",
            "pages" to "fun f(n: Int) = { Page(\"a\", n); Page(1, n); 1 }",
            "pages written" to "fun f(): Int / {Fail[Invalid[Page[Int]] | Invalid[Page[String]]]} = 1",
            "never known" to "fun f(): Int = { fail(Invalid([])); 1 }",
            "never known 2" to "fun f(s: String) = { val x = s.parseJson; 1 }",
            "bare" to "fun f(): Int / {Fail[Invalid]} = 1",
            "mapFail misses" to "fun f() = mapFail({ z(\"a\") + g(1) }) { x: Invalid[Zip] -> A1 }",
            "fork any" to "fun f(): Int / {Fiber, Fail[A | Invalid[Zip]]} = scope { recover({ fork { z(\"a\") }; a() }) {\n _: A -> 1\n _: Invalid[Any] -> 2\n } }",
            "nothing gives" to "fun f() = recover({ z(\"a\") }) { x: Invalid[Age] -> 1 }",
            "mapFail any misses A" to "fun f() = mapFail({ z(\"a\") + a() }) { x: Invalid[Any] -> 1 }",
            "a case for a generic record where any can be there" to "fun f() = recover({ any(\"a\", 1); 1 }) {\n x: Invalid[Page[Int]] -> 1\n x: Invalid[Any] -> 2\n }",
            "two types that nobody can tell apart later" to "fun f[T](g: () -> Int / {Fail[Invalid[T]]}): Int = recover({ g() }) { _: Invalid[T] -> 1 }",
            "one is no other" to "fun f(e: Invalid[Zip]): Invalid[Age] = e",
            "any is not one of them" to "fun f(e: Invalid[Any]): Invalid[Age] = e",
            "none is any by itself" to "fun f(e: Invalid[Zip]): Invalid[Any] = e",
            "as a function" to "fun f() = [[]].map(Invalid)",
            "the hidden field" to "fun f(e: Invalid[Zip]) = match e { Invalid(ps, t) -> t }",
        )
        assertEquals(emptyList(), all.filterValues { mistakes(decls + it).isEmpty() }.keys.toList())
    }

    /** `over` recovers from an `Invalid[Page[String]]` of its own. What the callback fails with goes past that, even if it is one too. */
    @Test
    fun `what a callback fails with goes past a recover for the same`() = assertEquals(
        "callback\ncallback\ncallback\n1",
        run(decls + """
            // Not a constant, which would not compile.
            fun zero(): Int = [].size
            fun main() = {
              println(recover({ over(1, { Page(1, zero()).n }); "over" }) { _: Invalid[Page[Int]] -> "callback" })
              println(recover({ over(1, { Page("s", zero()).n }); "over" }) { _: Invalid[Page[String]] -> "callback" })
              println(recover({ over(1, { any("a", 1) }); "over" }) { _: Invalid[Any] -> "callback" })
              println(over(0, { 5 }).toString)
            }
        """.trimIndent()),
    )

    @Test
    fun `what the messages say`() {
        fun error(f: String) = mistakes(decls + f).single()
        assertEquals("an Invalid[Any] in here can be one of any Page, as only the compiler knows what is in brackets after that", error("fun f() = recover({ any(\"a\", 1); 1 }) {\n x: Invalid[Page[Int]] -> 1\n x: Invalid[Any] -> 2\n }"))
        assertEquals("no error says that it is an Invalid[T], as that can be of anything", error("fun f[T](g: () -> Int / {Fail[Invalid[T]]}): Int = recover({ g() }) { _: Invalid[T] -> 1 }"))
        assertEquals("Invalid cannot be passed as a function", error("fun f() = [[]].map(Invalid)"))
        assertEquals("Invalid needs a type that is known here", error("fun f[T](ps: List[Problem[T]]): Invalid[T] = Invalid(ps)"))
        assertEquals("Invalid has no parameter 'n'", error("fun f(): Invalid[Zip] = Invalid(problems = [], n = 1)"))
        assertEquals("Invalid takes 1 argument(s) but got 2", error("fun f(): Invalid[Zip] = Invalid([], \"x\")"))
        assertEquals("Invalid has 1 field(s), but the pattern has 2", error("fun f(e: Invalid[Zip]): Int = match e { Invalid(ps, t) -> 1 }"))
        assertEquals("match does not cover Invalid([_, ..])", error("fun f(e: Invalid[Zip]): Int = match e { Invalid([]) -> 1 }"))
        assertEquals("this recover, which has no case for Invalid[Zip], performs Fail[Invalid[Zip]], but 'f' must be pure", error("fun f(): Int = recover({ z(\"a\") + g(1) }) { _: Invalid[Age] -> 1 }"))
        val e = CompileErrorsOf(decls + "fun h(e: Invalid[Any]): Int = 1\nfun f(e: Invalid[Zip]): Int = h(e)").single()
        assertEquals("expected Invalid[Any] but found Invalid[Zip]" to "write .any after it, which makes it an Invalid[Any]", e.msg to e.fix)
    }

    @Test
    fun `what to do with two of a generic record`() {
        fun fix(f: String) = CompileErrorsOf(decls + f).single().fix
        val why = "as nothing tells the two apart while the program runs"
        assertEquals("write Fail[Invalid[Any]], $why", fix("fun f(n: Int): Int / {Fail[Invalid[Page[Int]]]} = { Page(1, n); Page(\"a\", n); 1 }"))
        assertEquals("put it in a function with Fail[Invalid[Any]] in its row, $why", fix("fun f(n: Int): Int = recover({ Page(1, n); Page(\"a\", n); 1 }) { _ -> 2 }"))
        assertEquals("put it in a function with Fail[Invalid[Any]] in its row, $why", fix("fun f(n: Int): Int = recover({ Page(Page(1, n), n); 1 }) { _ -> 2 }"))
        // Another error beside them is in it too.
        val both = "record Lost(n: Int)\nfun both(n: Int): Int / {Fail[Lost | Invalid[Page[Int]]]} = { Page(1, n); fail(Lost(n)); 1 }\n"
        assertEquals("write Fail[Invalid[Any] | Lost], $why", fix(both + "fun f(n: Int): Int / {Fail[Invalid[Page[String]]]} = both(n)"))
        // These are no two: only the other error is missing.
        assertEquals("write Fail[Invalid[Page[Int]] | Lost], or handle it here", fix(both + "fun f(n: Int): Int / {Fail[Invalid[Page[Int]]]} = both(n)"))
        assertEquals("1 2", run(decls + """
            fun f(n: Int): Int / {Fail[Invalid[Any]]} = { Page(Page(1, n), n); Page("a", n); 1 }
            fun orTwo(n: Int): Int = recover({ f(n) }) { _ -> 2 }
            fun main() = println("${'$'}{orTwo(1)} ${'$'}{orTwo(0)}")
        """.trimIndent()).trim())
    }

    @Suppress("TestFunctionName")
    private fun CompileErrorsOf(source: String) = try { Korvai.load("test.krv", source); emptyList() } catch (e: CompileErrors) { e.errors }

    /** What a `match` has to cover is what the type can have, wherever that is in it. */
    @Test
    fun `a match covers the errors of its record`() {
        val types = """
            type E1 = A1
            type E2 = A2
            type E3 = A3
            type Not = Not
            value V1(n: Int) where n > 1 else A1
            value V2(n: Int) where n > 2 else A2
            record Both(a: V1, b: List[Option[V2]]) where a.n > 0
            record Own(a: V1) where a.n > 5 else A3
            record Tree(v: V2, children: List[Tree])
            record G[A](a: A) where 1 < 2 else A3
            record Plain(n: Int)
            type Sum = Left(v: V1) | Right(m: Map[String, V2])
            value Never(n: Int) where n > 1 else Not
        """.trimIndent() + "\n"
        val all = listOf("E1", "E2", "E3", "Not", "BuiltinError")
        fun of(t: String, vararg es: String) {
            val set = es.toList() + "BuiltinError"
            fun f(cases: List<String>, x: String = "Problem[$t]", e: String = "x.error") = mistakes("${types}fun f(x: $x): Int = match $e { ${cases.joinToString("; ") { "_: $it -> 1" }} }")
            assertEquals(emptyList(), f(set), t)
            assertEquals(emptyList(), f(set, "RuleError[$t]", "x"), t)
            for (e in set) if (set.size > 1) assertContains(f(set - e).single(), "match does not cover $e", message = t)
            for (e in all - set.toSet()) assertEquals(listOf("$t never gives $e as an error, so this case can never match"), f(set + e), t)
            for (e in all) {
                val wrong = mistakes("${types}fun f(x: Invalid[$t]) = x.errors[$e]")
                assertEquals(if (e in set) emptyList() else listOf("$t never gives $e as an error, so errors never finds one"), wrong)
            }
        }
        of("V1", "E1")
        of("Both", "E1", "E2")
        of("Own", "E1", "E3")
        of("Tree", "E2")
        of("Plain")
        of("Int")
        of("Date")
        of("Json")
        of("List[Own]", "E1", "E3")
        of("Map[String, Option[V2]]", "E2")
        of("G[V1]", "E1", "E3")
        of("G[Int]", "E3")
        of("G[List[G[V2]]]", "E2", "E3")
        of("(V1, V2)", "E1", "E2")
        of("Sum", "E1", "E2")
        of("Any", "E1", "E2", "E3", "Not")
        // Nobody knows what else a T has.
        assertEquals(listOf("match does not cover the errors of what a type parameter stands for"), mistakes("${types}fun f[T](x: Problem[G[T]]): Int = match x.error { _: E3 -> 1; _: BuiltinError -> 2 }"))
        assertEquals(emptyList(), mistakes("${types}fun f[T](x: Problem[G[T]]): Int = match x.error { _: E3 -> 1; _: Not -> 2; _ -> 3 }"))
    }

    /** So the name of its record, which it has inside, never gets into any. */
    @Test
    fun `an Invalid has no JSON`() {
        val types = "record Has(e: Option[Invalid[Any]])\n"
        val why = "has no JSON: it is or contains a RuleError (in Problem.error)"
        assertEquals(listOf("Invalid[Zip] $why"), mistakes("$decls${types}fun f(e: Invalid[Zip]) = e.toJson"))
        assertEquals(listOf("Has $why"), mistakes("$decls${types}fun f(e: Has) = e.toJson"))
        assertEquals(listOf("Has $why"), mistakes("$decls${types}fun f(s: String) = s.parseJson[Has]"))
        assertContains(mistakes("$decls${types}fun f(e: HttpError) = e.toJson").single(), "HttpError has no JSON")
    }

    // ---- Running ----

    private val shop = """
        type EmailError = NotAnEmail
        type QtyError = TooFew | TooMany(most: Int)
        type PriceError = Negative(cents: Int)
        type OrderError = SoldOut(sku: String)

        value Email(text: String) where text.contains("@") else NotAnEmail
        value Qty(n: Int)
          where n > 0 else TooFew
          where n <= 10 else TooMany(10)
        value Price(cents: Int) where cents >= 0 else Negative(cents)

        record Line(sku: String, qty: Qty)
        record Order(email: Email, lines: List[Line])
        record Prices(all: Map[String, Price])

        fun prices() = readText("prices.json").parseJson[Prices]

        fun total(o: Order) = {
          val p = prices()
          o.lines.map({ l -> match p.all.get(l.sku) {
            Some(price) -> price.cents * l.qty.n
            None -> fail(SoldOut(l.sku))
          } }).fold(0, { a, b -> a + b })
        }

        pub fun checkout(body: String): Int / {Files, Fail[Invalid[Order] | Invalid[Prices] | FileError | OrderError]} =
          total(body.parseJson[Order])

        record Answer(status: Int, lines: List[String])

        fun reply(body: String): Answer / {Files, Console} =
          recover({ Answer(200, ["${'$'}{checkout(body)} cents"]) }) {
            x: Invalid[Order]  -> Answer(400, x.problems.map({ p -> "${'$'}{p.at}: ${'$'}{text(p)}" }))
            x: OrderError      -> match x { SoldOut(sku) -> Answer(409, ["${'$'}{sku} is sold out"]) }
            x: Invalid[Prices] -> { println("prices.json: ${'$'}{x.message}"); Answer(500, ["please try later"]) }
            x: FileError       -> { println(x.path); Answer(500, ["please try later"]) }
          }

        fun text(p: Problem[Order]): String = match p.error {
          x: EmailError   -> "this is no email address"
          x: QtyError     -> match x { TooFew -> "at least one, please"; TooMany(most) -> "${'$'}{most} at most" }
          x: BuiltinError -> p.message
        }

        fun show(prices: String, body: String) = withFilesInMemory(emptyMap()) {
          recover({ writeText("prices.json", prices) }) { _: FileError -> () }
          val a = reply(body)
          println("${'$'}{a.status} ${'$'}{a.lines}")
        }
    """.trimIndent() + "\n"

    private val orders = """
        val good = "{\"all\": {\"tea\": 300}}"
        show(good, "{\"email\": \"ann@x.org\", \"lines\": [{\"sku\": \"tea\", \"qty\": 2}]}")
        show(good, "{\"email\": \"ann\", \"lines\": [{\"sku\": \"tea\", \"qty\": 2}, {\"sku\": \"tea\", \"qty\": 50}, {\"qty\": 1}]}")
        show(good, "{\"email\": \"ann@x.org\", \"lines\": [{\"sku\": \"jam\", \"qty\": 2}]}")
        show("{\"all\": {\"tea\": -5}}", "{\"email\": \"ann@x.org\", \"lines\": [{\"sku\": \"tea\", \"qty\": 2}]}")
    """

    /** Each layer handles what it can, and the edge has to handle all that is left. */
    @Test
    fun `a shop with several layers`() = assertEquals(
        """
        200 ["600 cents"]
        400 ["email: this is no email address", "lines[1].qty: 10 at most", "lines[2].sku: this is missing"]
        409 ["jam is sold out"]
        prices.json: all.tea: Negative(-5)
        500 ["please try later"]
        """.trimIndent(),
        main(orders, shop),
    )

    private val middle = """
        // The middle: sells what there is, and lets the rest pass
        fun available(o: Order): Int / {Files, Console, Fail[Invalid[Prices] | FileError]} =
          recover({ total(o) }) {
            x: OrderError -> match x { SoldOut(sku) -> { println("without ${'$'}{sku}"); available(o.copy(lines = o.lines.filter({ l -> l.sku != sku }))) } }
          }

        pub fun checkout(body: String): Int / {Files, Console, Fail[Invalid[Order] | Invalid[Prices] | FileError]} =
          available(body.parseJson[Order])
    """.trimIndent() + "\n"

    @Test
    fun `a layer in the middle handles one error and passes the others on`() {
        val layered = shop.replaceRange(shop.indexOf("pub fun checkout"), shop.indexOf("record Answer"), middle + "\n").lines().filter { "x: OrderError      ->" !in it }.joinToString("\n")
        assertEquals(
            """
            200 ["600 cents"]
            400 ["email: this is no email address", "lines[1].qty: 10 at most", "lines[2].sku: this is missing"]
            without jam
            200 ["0 cents"]
            prices.json: all.tea: Negative(-5)
            500 ["please try later"]
            """.trimIndent(),
            main(orders, layered),
        )
        val forgotten = layered.lines().filter { "x: Invalid[Prices] ->" !in it }.joinToString("\n")
        assertEquals(listOf("this recover, which has no case for Invalid[Prices], performs Fail[Invalid[Prices]], but 'reply' allows only {Files, Console}"), mistakes(forgotten))
    }

    @Test
    fun `each case gets those of its own type`() {
        fun got(body: String, vararg types: String) = main(
            "println(recover({ $body; \"none\" }) {\n${types.joinToString("\n") { "x: Invalid[$it] -> \"$it \" + x.message" }}\n})", decls,
        )
        assertEquals("Zip NotAZip", got("z(\"a\") + g(1)", "Age", "Zip"))
        assertEquals("Age does not meet n > 3", got("z(\"ab\") + g(1)", "Zip", "Age"))
        assertEquals("Any NotAZip", got("z(\"a\") + g(1)", "Age", "Any"))
        assertEquals("Zip NotAZip", got("any(\"a\", 1)", "Zip", "Any"))
        assertEquals("Any does not meet n > 3", got("any(\"ab\", 1)", "Zip", "Any"))
        // What is broken in a record is about that record.
        val order = "\"[{\\\"z\\\": \\\"a\\\"}]\""
        assertEquals("List[Order] [0].z: NotAZip", got("$order.parseJson[List[Order]]; z(\"a\")", "Zip", "List[Order]"))
        assertEquals("List[Order] [0].z: NotAZip", got("$order.parseJson[Json].to[List[Order]]; z(\"a\"); g(1); $order.parseJson[List[Item]]", "List[Item]", "Zip", "Json", "List[Order]", "Age"))
        assertEquals("Page[Int] does not meet n > 0", got("val n = 0; z(\"ab\"); Page(1, n).n", "Zip", "Page[Int]"))
        assertEquals("Map[String, Page[Int]] a: does not meet n > 0", got("\"{\\\"a\\\": {\\\"x\\\": 1, \\\"n\\\": 0}}\".parseJson[Map[String, Page[Int]]]; val n = 0; Page(1, n)", "Page[Int]", "Map[String, Page[Int]]"))
        assertEquals("Date expected a day that exists, found 2026-2-30", got("val n = 30; Date(2026, 2, n); Time(n, 0)", "Time", "Date"))
        // By hand, and by copy.
        assertEquals("Age here: does not meet n > 3", got("recover({ g(1); () }) { x -> fail(x.copy(problems = x.problems.map({ p -> p.copy(at = \"here\") }))) }; z(\"a\")", "Zip", "Age"))
        assertEquals("Zip", got("val x: Invalid[Zip] = Invalid(problems = []); fail(x)", "Zip"))
        assertEquals("Age does not meet n > 3", got("val a = Age(5); a.copy(n = 1); z(\"a\")", "Zip", "Age"))
        assertEquals("Zip NotAZip", got("recover({ z(\"a\") + g(1); () }) { x: Invalid[Any] -> fail(x) }", "Zip", "Any"))
    }

    @Test
    fun `it looks like before`() = assertEquals(
        "Invalid([Problem(\"\", NotAZip)]) true true false Invalid([]) 1",
        main(
            """
            val a = "a"
            val x = recover({ Zip(a); Invalid([]) }) { x -> x }
            val y = recover({ Zip(a + "bc"); Invalid([]) }) { x -> x }
            val none: Invalid[Zip] = Invalid([])
            println("${'$'}{x} ${'$'}{x == y} ${'$'}{x.any == y.any} ${'$'}{x == none} ${'$'}{none} ${'$'}{match x { Invalid(ps) -> ps.size }}")
            """,
            decls,
        ),
    )

    @Test
    fun `records of one name in two modules`() {
        val lib = "pub type OtherError = Bad\npub value Zip(n: Int) where n > 1 else Bad\npub fun other(n: Int): Int / {Fail[Invalid[Zip]]} = Zip(n).n"
        val source = """
            import lib.{other}
            type ZipError = NotAZip
            value Zip(text: String) where text.size == 2 else NotAZip
            fun mine(s: String): Int / {Fail[Invalid[Zip]]} = Zip(s).text.size
            fun main() = {
              println(recover({ other(0) + mine("a"); "" }) {
                x: Invalid[Zip] -> "mine"
                x: Invalid[Any] -> x.message
              })
            }
        """
        val out = java.io.ByteArrayOutputStream()
        val stream = java.io.PrintStream(out, true)
        program(Korvai.load("test.krv", source) { path -> if (path == listOf("lib")) "lib.krv" to lib else null }, Host(stream, stream)).runMain()
        assertEquals("Bad", out.toString().trim())
    }

    /** Between nodes the name of the record says also how that is declared, so a case never gets errors that its `match` does not know. */
    @Test
    fun `a record that is declared differently is another one`() {
        fun shape(source: String) = (Korvai.load("test.krv", source).types.getValue("V")).shape
        val v = "\nvalue V(n: Int) where n > 1 else bad(n)\nfun bad(n: Int): E = Bad"
        assertEquals(shape("type E = Bad$v"), shape("type E = Bad$v\ntype Other = Other"))
        assertEquals(3, setOf(shape("type E = Bad$v"), shape("type E = Bad | Worse$v"), shape("type F = Bad${v.replace("E", "F")}")).size)
    }
}

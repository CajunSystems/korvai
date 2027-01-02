package korvai

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.Tag

/** `[A: Json]`, see `docs/generic-json.md`. */
class GenericJsonTest : KorvaiTest() {
    private val step = """
        record Order(id: Int)
        record Other(id: Int)
        effect Journal { look(key: String): Option[String]; note(key: String, text: String): Unit }
        fun step[A: Json, e](key: String, body: () -> A / e): A / {Journal, Fail[Invalid[A]] | e} = match look(key) {
          Some(text) -> text.parseJson[A]
          None -> { val x = body(); note(key, x.toJson.toText); x }
        }
        fun same[A: Json](x: A): A = x
    """.trimIndent() + "\n"

    private fun right(source: String) = Korvai.load("test.krv", step + source)

    /** The one error of the last line of [source], without its place, and its fix. */
    private fun wrong(source: String, top: String = step) = assertFailsWith<CompileErrors>(source) { Korvai.load("test.krv", top + source) }.errors.single().let { it.msg to it.fix }

    @Test
    fun `what has JSON can be passed`() {
        for (type in listOf("Int", "Order", "List[Order]", "Option[Order]", "Map[String, Date]", "Json", "Box[Option[Int]]"))
            right("record Box[A](x: A)\nfun f(x: $type): $type / {Journal, Fail[Invalid[$type]]} = step(\"a\") { same(x) }")
        // One step in another, each with its own error.
        right("fun f(): Order / {Journal, Fail[Invalid[Other] | Invalid[Order]]} = step(\"a\", { Order(step(\"b\", { Other(1) }).id) })")
        // The type can come from where the value goes, and a function can be a value.
        right("fun f(): List[Order] = same([])\nfun g(): Int = { val h = same; h(1) }\nfun h(xs: List[Int]): List[Int] = xs.map(same)")
    }

    @Test
    fun `what can be done with an A`() {
        right("record Page[A](items: List[A], size: Option[Int])\nfun f[A: Json](x: A): Json = [Page([x], None)].toJson")
        right("fun f[A: Json](json: Json): Map[String, A] / {Fail[Invalid[Map[String, A]]]} = json.to[Map[String, A]]()")
        right("fun f[A: Json](r: HttpResponse): A / {Fail[HttpError]} = r.json[A]()")
        right("fun f[A: Json, B: Json](x: A, y: B): (Json, Json) = (same(x).toJson, [same(y)].toJson)")
        // In the default of a parameter, in a function in it, and in one that calls itself.
        right("fun f[A: Json](x: A, text: String = x.toJson.toText): () -> String = ({ same([x]).toJson.toText + text })")
        right("fun f[A: Json](x: A, n: Int): Int = if n == 0 { 0 } else { f([x], n - 1) }")
        right("fun f[A: Json](x: A, n: Int) = if n == 0 { x.toJson.toText } else { f(x, n - 1) }")
        // The error of the function itself needs no case with a type.
        right("fun f[A: Json](text: String, other: A): A = recover({ text.parseJson[A] }) { _ -> other }")
    }

    @Test
    fun `a call with a type that has no JSON is an error`() {
        val duration = "use an Int, such as the milliseconds that toMillis gives"
        assertEquals("same needs JSON for its A, but Duration has none: it is or contains a Duration" to duration, wrong("fun f() = same(1.second)"))
        assertEquals("same needs JSON for its A, but Eta has none: it is or contains a Duration (in Eta.at)" to duration, wrong("record Eta(at: Duration)\nfun f() = same(Eta(1.second))"))
        assertEquals("same needs JSON for its A, but List[(Int, Int)] has none: it is or contains a tuple" to "use a record, whose fields have names", wrong("fun f() = same([(1, 2)])"))
        assertEquals("step needs JSON for its A, but S has none: it is or contains S, which is not a record" to "use a field of type Json for it, and match on that", wrong("type S = Open | Done(at: Int)\nfun f() = step(\"a\") { Done(1) }"))
        assertEquals("same needs JSON for its A, but Option[Option[Int]] has none: it is or contains an Option in an Option, but JSON has only one null" to "use one Option", wrong("fun f() = same(Some(Some(1)))"))
        assertEquals("same needs JSON for its A, but Duration has none: it is or contains a Duration" to duration, wrong("fun f(xs: List[Duration]): List[Duration] = xs.map(same)"))
    }

    @Test
    fun `the type has to be known`() {
        val write = "write it, as in same[Order](...)"
        assertEquals("same needs a type that is known here for its A" to write, wrong("fun f() = { val g = same; () }"))
        assertEquals("same needs a type that is known here for its A" to write, wrong("fun f(x) = same(x)"))
        assertEquals("same needs JSON for its A, but List[?1] has none: it is or contains something of unknown type" to write, wrong("fun f() = same([])"))
        assertEquals("toJson needs a type that is known here" to "write the type of this value, or [A: Json] and x: A if it can be any that has JSON", wrong("fun f(x) = x.toJson"))
    }

    @Test
    fun `a generic function has to say it too`() {
        val say = "write [B: Json] where the function declares B"
        assertEquals("same needs JSON for its A, but B can be anything" to say, wrong("fun f[B](x: B): B = same(x)"))
        assertEquals("same needs JSON for its A, but List[B] has none: it is or contains B, which can be anything" to say, wrong("fun f[B](x: B): List[B] = same([x])"))
        assertEquals("toJson needs a type that is known here, but it has B, which can be anything" to say, wrong("fun f[B](x: B): Json = x.toJson"))
        // Of two type parameters, only one has it.
        assertEquals("same needs JSON for its A, but B can be anything" to say, wrong("fun f[A: Json, B](x: A, y: B): B = { same(x); same(y) }"))
        // What an operation is for cannot say it.
        assertEquals(
            "same needs JSON for its A, but B can be anything" to "call this where the type is known, and pass on the Json",
            wrong("effect E { op[B](x: B): B }\nfun f(): Int = handle op(1) with E { op(x) -> resume(same(x)) }"),
        )
        // It is not worked out from a function that this one calls and that calls it.
        assertEquals(
            "'q' needs Json for its A, as it and another function call each other" to "write its type parameters and types, as in fun q[A: Json](...)",
            wrong("fun p[A: Json](x: A, n: Int) = q(x, n)\nfun q(x, n) = if n == 0 { x } else { p(x, n - 1) }"),
        )
    }

    @Test
    fun `an A that can be an Option is not put into one`() {
        val why = "an Option of A, which can be an Option itself, but JSON has only one null"
        val fix = "use a List, or call this where the type is known"
        assertEquals("Option[A] has no JSON: it is or contains $why" to fix, wrong("fun f[A: Json](x: A): Json = Some(x).toJson"))
        assertEquals("same needs JSON for its A, but Option[A] has none: it is or contains $why" to fix, wrong("fun f[A: Json](x: A): Option[A] = same(Some(x))"))
        assertEquals("P[A] has no JSON: it is or contains $why (in P.x)" to fix, wrong("record P[A](x: Option[A])\nfun f[A: Json](x: P[A]): Json = x.toJson"))
        assertEquals("V[A] has no JSON: it is or contains V, a value whose field can be an Option" to "use a record, or call this where the type is known", wrong("value V[A](x: A)\nfun f[A: Json](x: A): Json = V(x).toJson"))
    }

    @Test
    fun `no record is made from texts for an A`() {
        val m = "m: Map[String, String]"
        assertEquals(
            "toRecord needs a type that is known here, but it has A, which need not be a record" to "call this where the type is known, and pass on the record",
            wrong("fun f[A: Json]($m): A / {Fail[Invalid[A]]} = m.toRecord[A]()"),
        )
        assertEquals(
            "P[A] cannot be made from texts: it is or contains a field that need not be one text (in P.x)" to "call this where the type is known",
            wrong("record P[A](x: A)\nfun f[A: Json]($m): P[A] / {Fail[Invalid[P[A]]]} = m.toRecord[P[A]]()"),
        )
    }

    @Test
    fun `what can be written after a type parameter`() {
        fun error(source: String) = wrong(source, "")
        assertEquals("'Foo' is nothing that a type parameter can have" to "it can have Json", error("fun f[A: Foo](x: A): A = x"))
        assertEquals("'Json' is there twice" to "leave one out", error("fun f[A: Json + Json](x: A): A = x"))
        assertEquals("'e' stands for effects, so there is nothing that it can have" to "leave out what comes after 'e'", error("fun f[e: Json](x: Int): Int = x"))
        val only = "only a function can say what its type parameters have" to "leave this out, and write it at each function that needs it, as in fun f[A: Json](...)"
        for (other in listOf("record R[A: Json](x: A)", "value R[A: Json](x: A)", "type R[A: Json] = R(x: A)", "effect E[A: Json] { op(x: A): A }", "effect E { op[A: Json](x: A): A }")) assertEquals(only, error(other), other)
        // It is no name of a type, so a type of the program with that name is another thing.
        Korvai.load("test.krv", "type Json = Mine\nfun f[A: Json](x: A): A = x\nfun g(): Int = f(1)")
        assertContains(wrong("type Json = Mine | Yours\nfun f[A: Json](x: A): A = x\nfun g() = f(Mine)", "").first, "f needs JSON for its A, but Json has none")
    }

    @Test
    fun `from another module`() {
        fun load(main: String) = Korvai.load("main.krv", main) { path -> if (path == listOf("store")) "store.krv" to "pub fun same[A: Json](x: A): A = x" else null }
        load("import store.{same}\nfun f(): Int = same(1)")
        assertContains(assertFailsWith<CompileErrors> { load("import store.{same}\nfun f() = same(1.second)") }.message!!, "main.krv:2:11: error: same needs JSON for its A, but Duration has none")
    }

    @Test
    fun `main cannot have one`() = assertEquals(
        "'main' cannot say what its type parameters have, as nobody calls it with a type" to "leave them out", wrong("fun main[A: Json]() = ()", ""),
    )

    @Test
    fun `a function that calls another that calls it`() {
        // It needs the JSON of an A, but nothing in its type says so.
        assertEquals(
            "'q' needs Json for its A, as it and another function call each other" to "write its type parameters and types, as in fun q[A: Json](...)",
            wrong("fun p[A: Json](n: Int) = if n == 0 { 0 } else { q(n) }\nfun q(n) = p(n - 1)"),
        )
    }

    // ---- What it does ----

    private val shown = "fun shown[A: Json](x: A): String = x.toJson.toText\n"

    private fun does(body: String, decls: String = "") = main(body, step + shown + decls.trimIndent())

    @Test
    fun `a step is done once`() = assertEquals(
        "buying\nOrder(7)\nOrder(7)\n[Some(1), None]\n[Some(1), None]",
        does(
            """
            journaled {
              handle {
                println(step("order") { println("buying"); Order(7) }.toString)
                println(step("order") { println("buying again"); Order(8) }.toString)
                println(step[List[Option[Int]]]("list") { [Some(1), None] }.toString)
                println(step[List[Option[Int]]]("list") { [None] }.toString)
              } with e: Invalid[Order] -> println("no order")
                with e: Invalid[List[Option[Int]]] -> println("no list")
            }
            """,
            """
            fun journaled[e](body: () -> Unit / {Journal | e}): Unit / e = {
              var kept: Map[String, String] = emptyMap()
              handle body() with Journal {
                look(key) -> resume(kept.get(key))
                note(key, text) -> { kept = kept.put(key, text); resume(()) }
              }
            }
            """,
        ),
    )

    @Test
    fun `it is passed on`() = assertEquals(
        """[{"id":1}] {"items":[{"id":1}]} {"a":[{"items":[{"id":1}]}]}""",
        does(
            "println(three(Order(1)))",
            """
            record Page[A](items: List[A])
            fun page[A: Json](x: A): String = shown(Page([x]))
            fun deep[A: Json](x: A): String = shown(emptyMap().put("a", [x]))
            fun three[B: Json](x: B): String = shown([x]) + " " + page(x) + " " + deep(Page([x]))
            """,
        ),
    )

    @Test
    fun `each type parameter has its own`() = assertEquals(
        """1 "a" | {"id":1} [2] | [2] {"id":1}""",
        does(
            """println(both(1, "a") + " | " + both(Order(1), [2]) + " | " + swapped(Order(1), [2]))""",
            """
            fun both[A: Json, x, B: Json](a: A, b: B): String = shown(a) + " " + shown(b)
            fun swapped[A: Json, B: Json](a: A, b: B): String = both(b, a)
            """,
        ),
    )

    @Test
    fun `a function as a value knows it`() = assertEquals(
        "1 \"a\"\n{\"id\":1} {\"id\":2}\n[1] [2]\n{\"id\":3}",
        does(
            """
            val f = shown
            val g = shown
            println(f(1) + " " + g("a"))
            println([Order(1), Order(2)].map(shown).join(" "))
            println(all([1, 2]).join(" "))
            println(later(Order(3))())
            """,
            """
            fun all[A: Json](xs: List[A]): List[String] = { val one = wrapped; xs.map { x -> one(x) } }
            fun wrapped[A: Json](x: A): String = shown([x])
            fun later[A: Json](x: A): () -> String = ({ [1].map { _ -> shown(x) }.join })
            """,
        ),
    )

    @Test
    fun `defaults of parameters know it`() = assertEquals(
        "{\"id\":1}!{\"id\":1}?\nb{\"id\":2}?\n1!c\n[2].",
        does(
            """
            println(f(Order(1)))
            println(f(Order(2), a = "b"))
            println(f(1, b = "c"))
            println([2].g())
            """,
            """
            fun f[A: Json](x: A, a: String = shown(x) + "!", b: String = x.toJson.toText + "?"): String = a + b
            fun g[A: Json](x: A, end: String = "."): String = shown(x) + end
            """,
        ),
    )

    @Test
    fun `the error says of what`() = assertEquals(
        "[1]: expected an object for Order, found 2\nid: this is missing\nexpected Int, found \"a\"",
        does(
            """
            handle { many("[{\"id\":1},2]", Order(1)); () } with e: Invalid[List[Order]] -> println(e.message)
              with e: Invalid[Order] -> println("the wrong one")
            handle { one("{}", Order(1)); () } with e: Invalid[Order] -> println(e.message)
            handle { one("\"a\"", 1); () } with e: Invalid[Any] -> println(e.message)
            """,
            """
            fun many[A: Json](text: String, x: A): List[A] / {Fail[Invalid[List[A]] | Invalid[Order]]} = text.parseJson[List[A]]
            fun one[A: Json](text: String, x: A): A / {Fail[Invalid[A]]} = text.parseJson[A]
            """,
        ),
    )

    @Test
    fun `the rules of both are asked`() = assertEquals(
        "1\nitems[1]: does not meet n > 0\ndoes not meet items.size < 3\nno: does not meet n < 9",
        does(
            """
            println(size("{\"items\":[1],\"no\":1}", Positive(1)))
            println(size("{\"items\":[1,-2],\"no\":1}", Positive(1)))
            println(size("{\"items\":[1,2,3],\"no\":1}", Positive(1)))
            println(size("{\"items\":[1],\"no\":10}", Positive(1)))
            """,
            """
            value Positive(n: Int) where n > 0
            value Small(n: Int) where n < 9
            record Few[A](items: List[A], no: Small) where items.size < 3
            fun size[A: Json](text: String, x: A): String = recover({ text.parseJson[Few[A]].items.size.toString }) { e -> e.message }
            """,
        ),
    )

    @Test
    fun `an A that is an Option can be missing`() = assertEquals(
        """{} {"x":1} None Some(1)""",
        does(
            """
            val none: Option[Int] = None
            println(shown(Box(none)) + " " + boxed(Some(1)) + " " + back("{}", none) + " " + back("{\"x\":1}", none))
            """,
            """
            record Box[A](x: A)
            fun boxed[A: Json](x: A): String = Box(x).toJson.toText
            fun back[A: Json](text: String, or: A): String = recover({ "${'$'}{text.parseJson[Box[A]].x}" }) { e -> e.message }
            """,
        ),
    )

    @Test
    fun `in lambdas, handlers, fibers and tail calls`() = assertEquals(
        "[1]\n[\"{\\\"id\\\":1}\",\"{\\\"id\\\":2}\"]\n100000 {\"id\":5}\n[[[1]]]",
        does(
            """
            println(handled([1]))
            println(shown(scope { [Order(1), Order(2)].map { o -> fork { Clock.sleep(1.millis); shown(o) } }.map { t -> t.join() } }))
            println(loop(Order(5), 100000))
            println(nested(1, 3))
            """,
            """
            effect Ask { ask(): Int }
            fun handled[A: Json](x: A): String = handle { ask(); "no" } with Ask { ask() -> shown(x) }
            fun loop[A: Json](x: A, n: Int, from: Int = n): String = if n == 0 { "${'$'}{from} ${'$'}{shown(x)}" } else { loop(x, n - 1, from) }
            fun nested[A: Json](x: A, n: Int): String = if n == 0 { shown(x) } else { nested([x], n - 1) }
            """,
        ),
    )

    @Test
    fun `errors of what is passed in go past its handlers`() = assertEquals(
        "42\n43\nOrder(2)\npast\n{\"id\":3}[{\"id\":1},{\"id\":3}]",
        does(
            """
            fresh {
              val a = handle safe("a", 0, { fail(Oops("x")); 1 }) with e: Oops -> 42
              println("${'$'}{a}")
              val b = handle safe("b", 0, { "zz".parseJson[Int] }) with e: Invalid[Int] -> 43
              println("${'$'}{b}")
              println("${'$'}{safe("b", Order(1), { Order(2) })}")
            }
            println(handle quiet(Order(1), { if 1 == 1 { fail(Oops("y")) }; Order(3) }) with e: Oops -> "past")
            println(quiet(Order(1)) { Order(3) })
            """,
            """
            type Oops = Oops(s: String)
            effect Ask { ask(): Int }
            fun fresh[e](body: () -> Unit / {Journal | e}): Unit / e = handle body() with Journal { look(_) -> resume(None); note(_, _) -> resume(()) }
            fun safe[A: Json, e](key: String, or: A, body: () -> A / e): A / {Journal | e} = recover({ step(key, body) }) { _: Invalid[Any] -> or }
            fun quiet[A: Json, e](x: A, body: () -> A / e): String / e = handle { ask(); val y = body(); y.shown() + [x, y].toJson.toText } with Ask { ask() -> resume(1) }
            """,
        ),
    )

    @Test
    fun `the functions of HTTP are like any other`() {
        assertEquals(
            "[{\"id\":1}] application/json\n{\"id\":2}\nnull\n7",
            does(
                """
                println(sent([Order(1)]))
                println(answered(Order(2)))
                val respond = jsonResponse
                println(told({ respond(200, JsonNull, []).json[Json]() }))
                println(told({ jsonResponse[Int](200, 7).json[Json]() }))
                """,
                """
                fun told[E](f: () -> Json / {Fail[E]}): String = recover({ f().toText }) { _ -> "?" }
                fun echo(r: HttpRequest): HttpResponse = textResponse(200, "${'$'}{told({ r.json[Json]() })} ${'$'}{r.header("Content-Type").orElse { "none" }}")
                fun sent[A: Json](x: A): String = withHttpAnswers(echo) { recover({ httpPostJson("u", x).text }) { e -> e.message } }
                fun answered[A: Json](x: A): String = told({ jsonResponse(200, value = x).json[Json]() })
                """,
            ),
        )
        assertEquals("jsonResponse needs JSON for its A, but B can be anything" to "write [B: Json] where the function declares B", wrong("fun f[B](x: B): HttpResponse = jsonResponse(200, x)"))
    }

    @Test
    fun `a type that gets larger and larger`() {
        // Each call has a description of its own. What is wrong in there can still be said, and the name can be as deep.
        val decls = """
            fun down[A: Json](x: A, n: Int): String = if n == 0 { recover({ "1".parseJson[A]; "read" }) { e -> e.message } } else { down([x], n - 1) }
        """
        assertEquals("expected a list, found 1", does("println(down(1, 20000))", decls))
    }

    @Test
    fun `functions whose types are worked out`() = assertEquals(
        "1 1 1\n{\"id\":1}{\"id\":1}",
        does(
            """
            println(f(1, 3).trim)
            println(twice(Order(1)))
            """,
            """
            fun f[A: Json](x: A, n: Int) = if n == 0 { "" } else { x.toJson.toText + " " + f(x, n - 1) }
            fun twice[A: Json](x: A) = shown(x) + x.toJson.toText
            """,
        ),
    )

    @Test
    fun `a function of another module`() {
        val store = """
            value Id(n: Int) where n > 0
            pub fun same[A: Json](x: A, text: String = x.toJson.toText): String = recover({ text.parseJson[A]; text + Id(x.toJson.toText.size).n.toString }) { e: Invalid[Any] -> e.message }
        """.trimIndent()
        val module = Korvai.load("main.krv", "import store.{same}\nvalue Even(n: Int) where n % 2 == 0\nfun main() = { println(same([1])); println(same(Even(2), \"3\")); println([5].map { n -> same(n) }.join) }") { path -> if (path == listOf("store")) "store.krv" to store else null }
        assertEquals("[1]3\ndoes not meet n % 2 == 0\n51", printed(module))
    }

    private fun printed(module: Module): String {
        val out = ByteArrayOutputStream()
        program(module, Host(PrintStream(out), PrintStream(out))).runMain()
        return out.toString().trimEnd()
    }

    /** A random type with a value of it. */
    private class Sample(val type: String, val value: String)

    private fun any(random: Random, depth: Int): Sample = when (random.nextInt(if (depth == 0) 5 else 11)) {
        0 -> Sample("Int", "${random.nextInt(100)}")
        1 -> Sample("String", "\"${listOf("", "a", "\\\"", "é").random(random)}\"")
        2 -> Sample("Boolean", "${random.nextBoolean()}")
        3 -> Sample("Order", "Order(${random.nextInt(9)})")
        4 -> Sample("Id", "Id(${1 + random.nextInt(9)})")
        5, 6 -> any(random, depth - 1).let { Sample("List[${it.type}]", "[${List(1 + random.nextInt(2)) { _ -> it.value }.joinToString()}]") }
        7 -> any(random, depth - 1).let { Sample("Map[String, ${it.type}]", "emptyMap().put(\"k\", ${it.value})") }
        8 -> any(random, depth - 1).let { if (it.type.startsWith("Option")) it else Sample("Option[${it.type}]", "Some(${it.value})") }
        9 -> any(random, depth - 1).let { Sample("Box[${it.type}]", "Box(${it.value}, [${it.value}])") }
        else -> any(random, depth - 1).let { a -> any(random, depth - 1).let { b -> Sample("Pair[${a.type}, ${b.type}]", "Pair(${a.value}, ${b.value})") } }
    }

    @Test @Tag(RANDOM)
    fun `it is the same as without a type parameter`() = forSeeds(20) { seed ->
        val random = Random(seed)
        val cases = List(8) { any(random, 3) }
        // What a generic function does with a T is what one just for that does.
        fun body(t: String, x: String) = "told({ $x.toJson.toText }) + told({ text.parseJson[$t].toString }) + told({ text.parseJson[List[$t]].toString }) + told({ text.parseJson[Box[$t]].toString }) + told({ Pair($x, [$x]).toJson.toText }) + told({ Box($x, []).toJson.to[Pair[$t, Json]]().toString })"
        val source = """
            value Id(n: Int) where n > 0
            record Order(id: Int)
            record Box[A](x: A, xs: List[A]) where xs.size < 2
            record Pair[A, B](a: A, b: B)
            fun told[e](f: () -> String / {Fail[Invalid[Any]] | e}): String / e = recover(f) { e -> e.toString + e.message }
            fun generic[A: Json](x: A, text: String): String = ${body("A", "x")}
            ${cases.withIndex().joinToString("\n") { (i, c) -> "fun f$i(x: ${c.type}, text: String): String = ${body(c.type, "x")}" }}
            fun texts[A: Json](x: A): List[String] = [x.toJson.toText, [x].toJson.toText, "{\"x\":" + x.toJson.toText + ",\"xs\":[1,-1]}", "{\"x\":{},\"xs\":[]}", "{}", "[[], {\"id\":0}, 0, null]", "0"]
            fun main() = {
              ${cases.withIndex().joinToString("\n") { (i, c) -> "recover({ val x: ${c.type} = ${c.value}; texts(x).forEach { t -> if generic(x, t) != f$i(x, t) { println(\"$i \" + generic(x, t) + \" / \" + f$i(x, t)) } } }) { _ -> println(\"not valid\") }" }}
              println("done")
            }
        """.trimIndent()
        assertEquals("done", run(source), "seed $seed: $source")
    }
}

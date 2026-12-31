package korvai

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import org.junit.jupiter.api.Tag

/** `parseJson`, `to`, `toJson` and `toText`. */
class JsonTest : KorvaiTest() {
    private val decls = """
        fun told[A](body: () -> A / {Fail[Invalid[Any]]}): String = recover({ body().toString }) { e -> e.message }
        record Order(id: Int, item: String, note: Option[String], price: Double)
        record Page[A](items: List[A], next: Option[Page[A]])
        record Event(type_: String, data: Json, tags: Map[String, Option[Int]])
        record Tree(name: String, children: List[Tree])
        record Empty()
    """

    /** What `readLine().parseJson[type]` gives for each of [texts], or where and why it fails. */
    private fun read(type: String, vararg texts: String) = run(
        "$decls\nfun all(n: Int): Unit / {Console} = if n > 0 { { val s = readLine().orElse { \"\" }; println(told { s.parseJson[$type] }) }; all(n - 1) }\nfun main() = all(${texts.size})",
        texts.toList(),
    ).split("\n")

    @Test
    fun `text becomes a value of Json`() = assertEquals(
        listOf(
            "JsonNull", "JsonBool(true)", "JsonText(\"\")", "JsonList([])", "JsonObject(Map())",
            "JsonList([JsonInt(1), JsonList([JsonBool(false)]), JsonObject(Map(\"a\" -> JsonNull, \"\" -> JsonInt(2)))])",
            // The last one counts.
            "JsonObject(Map(\"a\" -> JsonInt(3), \"b\" -> JsonInt(2)))",
            "JsonText(\"\"\\/\b\u000C\r\té😀\")".replace("\"\"\\", "\"\\\"\\\\"),
            "JsonInt(1)",
        ),
        read(
            "Json", "null", " true\t", "\"\"", "[ ]", "{ }", """[1, [false], {"a": null, "": 2}]""", """{"a": 1, "b": 2, "a": 3}""",
            """"\"\\\/\b\f\r\t\u00E9\ud83d\ude00"""", "\uFEFF1",
        ),
    )

    @Test
    fun `whole numbers stay exact`() = assertEquals(
        listOf(
            "JsonInt(0)", "JsonInt(9223372036854775807)", "JsonInt(-9223372036854775808)", "JsonDouble(9.223372036854776E18)",
            "JsonDouble(1.0)", "JsonDouble(100.0)", "JsonDouble(-0.025)", "JsonDouble(0.0)", "JsonDouble(0.0)",
        ),
        read("Json", "-0", "9223372036854775807", "-9223372036854775808", "9223372036854775808", "1.0", "1e2", "-2.5E-2", "-0.0", "1e-999"),
    )

    @Test
    fun `what is no JSON says where`() = assertEquals(
        listOf(
            "line 1, column 1: expected a value, found the end of the text",
            "line 1, column 3: expected a value, found the end of the text",
            "line 1, column 4: expected a value, found ']'",
            "line 1, column 4: expected ']' or ',', found '2'",
            "line 1, column 2: expected a name in quotes, found 'a'",
            "line 1, column 9: expected a name in quotes, found '}'",
            "line 1, column 6: expected ':', found '1'",
            "line 1, column 7: expected '}' or ',', found the end of the text",
            "line 1, column 3: expected the end, found '2'",
            "line 1, column 1: a number cannot start with 0",
            "line 1, column 3: expected a digit, found the end of the text",
            "line 1, column 2: expected a digit, found 'I'",
            "line 1, column 1: expected a value, found '.'",
            "line 1, column 1: expected a value, found 'N'",
            "line 1, column 1: expected a value, found '😀'",
            "line 1, column 1: this number is too large",
            "line 1, column 2: this string has no end",
            "line 1, column 3: a string cannot have the character \\u0009 in it; write it as an escape",
            "line 1, column 2: this is no escape that JSON has",
            "line 1, column 2: this is no escape that JSON has",
            "line 1, column 2: this is no escape that JSON has",
            "line 1, column 5: expected the end, found 'x'",
        ),
        read(
            "Json", "", "[1", "[1,]", "[1 2]", "{a: 1}", "{\"a\":1, }", "{\"a\" 1}", "{\"a\":1", "1 2", "012", "1.", "-Infinity", ".5", "NaN", "😀",
            "1e999", "[\"a]", "\"a\tb\"", "\"\\x\"", "\"\\u12\"", "\"\\u12g4\"", "truex",
        ).also { all -> assertEquals("line 1, column 3: expected ']' or ',', found the end of the text", all[1]) }
            .mapIndexed { i, s -> if (i == 1) "line 1, column 3: expected a value, found the end of the text" else s },
    )

    @Test
    fun `an error counts lines`() = assertEquals(
        "line 3, column 5: expected a value, found '}'\nline 1, column 3: a string cannot have a line break in it; write it as an escape",
        main("""println(told { "{\n  \"a\": 1,\n\"b\":}".parseJson[Json] }); println(told { "\"a\nb\"".parseJson[Json] })""", decls),
    )

    @Test
    fun `JSON becomes a record`() {
        assertEquals(
            listOf(
                "Order(7, \"tea\", Some(\"x\"), 2.5)", "Order(7, \"tea\", None, 2.0)", "Order(7, \"tea\", None, 2.0)",
                "id: this is missing", "id: expected Int, found 7.0", "id: expected Int, found \"7\"", "item: expected String, found null",
                "note: expected String, found an object", "price: expected Double, found true", "expected an object for Order, found a list",
            ),
            read(
                "Order", """{"id": 7, "item": "tea", "note": "x", "price": 2.5}""", """{"price": 2, "item": "tea", "id": 7, "more": [{}]}""",
                """{"id": 7, "item": "tea", "note": null, "price": 2}""",
                """{"item": "tea", "price": 2}""", """{"id": 7.0, "item": "", "price": 1}""", """{"id": "7", "item": "", "price": 1}""", """{"id": 7, "item": null, "price": 1}""",
                """{"id": 7, "item": "", "note": {}, "price": 1}""", """{"id": 7, "item": "", "price": true}""", "[]",
            ),
        )
        assertEquals(
            listOf("Page([1], Some(Page([], None)))", "next.next.items[1]: expected Int, found \"${"a".repeat(49)}..."),
            read("Page[Int]", """{"items": [1], "next": {"items": []}}""", """{"items": [], "next": {"items": [], "next": {"items": [1, "${"a".repeat(60)}"]}}}"""),
        )
        // The name of a field cannot be a keyword.
        assertEquals(
            listOf("Event(\"new\", JsonList([JsonInt(1)]), Map(\"a\" -> Some(1), \"b c\" -> None))", "type: this is missing", "data: this is missing", "tags[\"b c\"]: expected Int, found false"),
            read(
                "Event", """{"type": "new", "data": [1], "tags": {"a": 1, "b c": null}}""", """{"type_": "new", "data": 1, "tags": {}}""", """{"type": "", "tags": {}}""",
                """{"type": "", "data": null, "tags": {"b c": false}}""",
            ),
        )
        assertEquals(listOf("Empty", "Tree(\"a\", [Tree(\"b\", [])])"), read("Empty", "{}") + read("Tree", """{"name": "a", "children": [{"name": "b", "children": []}]}"""))
    }

    @Test
    fun `all that is wrong is reported`() {
        assertEquals(
            listOf(
                "[0].id: expected Int, found \"x\"", "[0].item: this is missing", "[0].price: this is missing",
                "[1]: expected an object for Order, found 5", "[2].note: expected String, found a list",
            ),
            read("List[Order]", """[{"id": "x"}, 5, {"id": 1, "item": "a", "price": 1, "note": []}, {"id": 1, "item": "a", "price": 1}]"""),
        )
        assertEquals(
            listOf("tags.a: expected Int, found \"\"", "tags.b: expected Int, found 1.5", "data: this is missing"),
            read("Event", """{"type": "", "tags": {"a": "", "b": 1.5}}""").sortedByDescending { it.startsWith("tags") },
        )
        // Not without an end, as someone else may have written the text.
        assertEquals(listOf("20"), run("fun main() = { val s = readLine().orElse { \"\" }; println(recover({ s.parseJson[List[Int]].size }) { e -> e.problems.size }.toString) }", listOf("[true${",true".repeat(100_000)}]")).split("\n"))
        assertEquals("Invalid([Problem(\"\", Expected(\"Int\", \"null\"))])", main("println(recover({ \"null\".parseJson[Int].toString }) { e -> e.toString })"))
    }

    @Test
    fun `values become JSON`() = assertEquals(
        """
        {"id":1,"item":"a\"\\\n\u0001é","price":3.0}
        {"id":1,"item":"","note":"","price":1.0E-9}
        {"items":[{"items":[]}]}
        {"type":"x","data":{"b":[true]},"tags":{"k":null,"":5}}
        [1,null] null "x" {} "\ud800😀\udc00"
        """.trimIndent(),
        main(
            """
            println(Order(1, "a\"\\\n" + (recover({ "\"\\u0001\"".parseJson[String] }) { _ -> "" }) + "é", None, 3.0).toJson.toText)
            println(Order(1, "", Some(""), 0.000000001).toJson().toText())
            println(Page([Page([1], None)], None).toJson.toText.replace("1", ""))
            println(Event("x", JsonObject(emptyMap().put("b", JsonList([JsonBool(true)]))), emptyMap().put("k", None).put("", Some(5))).toJson.toText)
            val none: Option[Int] = None
            val half = recover({ "\"\\ud800😀\\udc00\"".parseJson[String] }) { _ -> "" }
            println([Some(1), None].toJson.toText + " " + none.toJson.toText + " " + "x".toJson.toText + " " + Empty.toJson.toText + " " + half.toJson.toText)
            """,
            decls,
        ),
    )

    @Test
    fun `the type can come from where the value goes`() = assertEquals(
        "[1, 2]\n3\nSome(1)\nx: expected Int, found null",
        main(
            """
            recover({
              val xs: List[Int] = "[1, 2]".parseJson
              println(xs.toString)
              println(plus("1".parseJson(), "2".parseJson[Json].to).toString)
              println("{\"x\": 1}".parseJson[Json].to[Map[String, Int]].get("x").toString)
              val m: Map[String, Int] = "{\"x\": null}".parseJson
              println("unreachable")
            }) { e: Invalid[Any] -> println(e.message) }
            """,
            "fun plus(a: Int, b: Int): Int = a + b",
        ),
    )

    @Test
    fun `records of one name in two modules are not mixed up`() {
        val other = "pub record Order(name: String)\npub fun both(s: String): String / {Fail[Invalid[Any]]} = s.parseJson[Order].name"
        val module = Korvai.load("test.krv", "import other.{both}\nrecord Order(id: Int)\nrecord Two(a: Order, b: Order)\ntest \"t\" { assert(recover({ both(\"{\\\"name\\\": \\\"x\\\"}\") + \"{\\\"id\\\": 1}\".parseJson[Order].toString }) { e: Invalid[Any] -> e.toString } == \"xOrder(1)\") }") { path ->
            if (path == listOf("other")) "other.krv" to other else null
        }
        program(module).runTest(module.tests.single())
    }

    @Test
    fun `nesting has a limit`() {
        fun nested(n: Int) = "[".repeat(n) + "]".repeat(n)
        val (ok, bad, worse) = read("Json", nested(1000), nested(1002), "{\"a\":".repeat(500_000))
        assertContains(ok, "JsonList([])")
        assertEquals("line 1, column 1002: nested too deeply for JSON", bad)
        assertEquals("line 1, column 5006: nested too deeply for JSON", worse)
        val grow = "fun list(n: Int, j: Json): Json = if n == 0 { j } else { list(n - 1, JsonList([j])) }\nfun tree(n: Int, t: Tree): Tree = if n == 0 { t } else { tree(n - 1, Tree(\"\", [t])) }"
        for (body in listOf("list(100000, JsonNull).toText", "tree(100000, Tree(\"\", [])).toJson.toText", "tree(300, Tree(\"\", [])).toJson.toText.parseJson[Tree].toJson.toText + list(1100, JsonNull).toText"))
            assertEquals("this is nested too deeply for JSON", panic("println(told { $body })", decls + grow))
        val deep = "children[0].".repeat(500)
        assertEquals(
            "2004\n${deep}name: nested too deeply for JSON\n${deep}children: nested too deeply for JSON",
            main(
                """
                println(told { list(1000, JsonNull).toText.parseJson[Json].toText.size })
                println(told { trees(600, JsonObject(emptyMap())).to[Tree] })
                """,
                "$decls$grow\nfun trees(n: Int, j: Json): Json = if n == 0 { j } else { trees(n - 1, JsonObject(emptyMap().put(\"name\", JsonText(\"\")).put(\"children\", JsonList([j])))) }",
            ),
        )
    }

    @Test
    fun `numbers that JSON does not have`() {
        for ((x, shown) in listOf("0.0 / 0.0" to "NaN", "1.0 / 0.0" to "Infinity"))
            assertEquals("JSON has no number for $shown", panic("println([$x].toJson.toText)"))
    }

    @Test
    fun `types without JSON are errors`() {
        fun error(type: String) = errors("$decls\ntype Shape = Circle(r: Double) | Dot\ntype Id = Id(n: Int)\nrecord Bad(id: Int, at: $type)\nfun f(x: Bad) = x.toJson").single().substringAfter(' ')
        fun inBad(what: String) = "Bad has no JSON: it is or contains $what (in Bad.at)"
        assertEquals(inBad("a Duration"), error("Duration"))
        assertEquals(inBad("Bytes"), error("List[Bytes]"))
        assertEquals(inBad("a function"), error("() -> Int"))
        assertEquals(inBad("a tuple"), error("Option[(Int, Int)]"))
        assertEquals(inBad("a Ref"), error("Ref[Int]"))
        assertEquals(inBad("a Map whose keys are not Strings"), error("Map[Int, Int]"))
        assertEquals(inBad("an Option in an Option, but JSON has only one null"), error("Option[Option[Int]]"))
        assertEquals(inBad("Shape, which is not a record"), error("Shape"))
        assertEquals(inBad("Id, which is not a record"), error("Id"))
        assertEquals("Bad has no JSON: it is or contains a Duration (in Page.items)", error("Page[Duration]"))
    }

    @Test
    fun `the type has to be known`() {
        assertEquals(listOf("1:33 toJson needs a type that is known here, but it has A, which can be anything"), errors("fun f[A](x: A): String = \"\" + x.toJson.toText"))
        assertEquals(listOf("1:28 parseJson needs a type that is known here"), errors("fun main() = recover({ \"1\".parseJson; () }) { _ -> () }"))
        assertContains(errors("record R[A](next: Option[R[List[A]]])\nfun f(x: R[Int]) = x.toJson").single(), "with ever larger types")
        // A function of the program goes first, as for other names that all types have.
        assertEquals("mine", main("println(1.toJson())", "fun toJson(n: Int): String = \"mine\""))
    }

    @Test
    fun `it can fail wherever it is called`() = assertEquals(
        "line 1, column 1: expected a value, found 'x'\n1\nline 1, column 1: expected a value, found 'x'\n0\n[1, 0]",
        main(
            """
            println(told { handle read("x") with Read { read(s) -> resume(s.parseJson[Int]) } })
            println(told { handle read("1") with Read { read(s) -> resume(s.parseJson[Int]) } })
            // It goes to the handler around the one of Read, past the one around the operation.
            println(told { handle recover({ read("x") }) { _: Invalid[Any] -> 5 } with Read { read(s) -> resume(s.parseJson[Int]) } })
            println((handle read("x") with Read { read(s) -> resume(orZero(s)) }).toString)
            println((Runtime.deterministic(1).run { par(["1", "x"]) { s -> orZero(s) } }).toString)
            """,
            "$decls\neffect Read { read(s: String): Int }\nfun orZero(s: String): Int = recover({ s.parseJson[Int] }) { _ -> 0 }",
        ),
    )

    @Test
    fun `whatever is written is read again`() = assertEquals(
        "0",
        main(
            """
            var bad = 0
            upTo(300).forEach { seed -> Runtime.deterministic(seed).run {
              val events = upTo(3).map { _ -> event(3) }
              if (recover({ events.toJson.toText.parseJson[List[Event]] == events }) { _ -> false }) == false { bad = bad + 1 }
              val tree = tree(4)
              if (recover({ tree.toJson.to[Tree] == tree }) { _ -> false }) == false { bad = bad + 1 }
            } }
            println(bad.toString)
            """,
            """
            $decls
            fun upTo(n: Int): List[Int] = if n == 0 { [] } else { upTo(n - 1).append(n) }
            fun word(): String / {Random} = upTo(nextInt(6)).map { _ -> match ["a", "\"", "\\", "\n", "é", "😀", "/", " ", "\\u0041", "{"].get(nextInt(10)) { Some(s) -> s; None -> "" } }.join
            fun tree(depth: Int): Tree / {Random} = Tree(word(), if depth == 0 { [] } else { upTo(nextInt(4)).map { _ -> tree(depth - 1) } })
            fun event(depth: Int): Event / {Random} =
              Event(word(), json(depth), upTo(nextInt(4)).fold(emptyMap(), { m, n -> m.put(word(), if nextInt(2) == 0 { None } else { Some(nextInt(1000000) - n) }) }))
            fun json(depth: Int): Json / {Random} = match nextInt(if depth == 0 { 5 } else { 7 }) {
              0 -> JsonNull
              1 -> JsonBool(nextInt(2) == 0)
              2 -> JsonInt(nextInt(9223372036854775807) - nextInt(9223372036854775807))
              3 -> JsonDouble((nextInt(2000000000) - 1000000000).toDouble / 1000.0.pow(nextInt(20).toDouble))
              4 -> JsonText(word())
              5 -> JsonList(upTo(nextInt(4)).map { _ -> json(depth - 1) })
              _ -> JsonObject(upTo(nextInt(4)).fold(emptyMap(), { m, _ -> m.put(word(), json(depth - 1)) }))
            }
            """,
        ),
    )

    @Test @Tag(RANDOM)
    fun `no text crashes it`() {
        val parts = listOf("{", "}", "[", "]", ",", ":", "\"", "\\", "\\u00e9", "\\ud800", "1", "-", "0", ".", "e", "+", "true", "null", " ", "a", "\"a\":", "\"id\":1", "\u0000", "😀")
        forSeeds(1) { seed ->
            val random = Random(seed)
            val texts = List(3_000) { List(random.nextInt(12)) { parts.random(random) }.joinToString("") }
            val results = run(
                """
                $decls
                fun once(s: String): String = recover({
                  val j = s.parseJson[Json]
                  if j.toText.parseJson[Json] == j { "ok" } else { "changed" }
                }) { e -> if e.message.startsWith("line 1, column ") { "ok" } else { e.toString } } + recover({ s.parseJson[Order]; "" }) { _ -> "" }
                fun all(n: Int): Unit / {Console} = if n > 0 { println(once(readLine().orElse { "" })); all(n - 1) }
                fun main() = all(${texts.size})
                """,
                texts,
            ).split("\n")
            assertEquals(emptyList(), texts.zip(results).filter { it.second != "ok" }, "seed $seed")
        }
    }
}

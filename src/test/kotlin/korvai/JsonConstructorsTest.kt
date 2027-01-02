package korvai

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.Tag

/** JSON for types with several constructors, and other names for it. See `docs/json-constructors.md`. */
class JsonConstructorsTest : KorvaiTest() {
    private val decls = """
        type Status = Open | Done(at: Int, note: Option[String])
        type Tree[A] = Leaf | Node(left: Tree[A], x: A, right: Tree[A])
        type Api = Open2 as "open" | InProgress as "in_progress" | Finished(at as "finished-at": Int) as "done"
        type Event by "kind" = Started as "started" | Moved(x: Int, type_: Int) as "moved" | Other(json: Json) as _
        type Plain by "type" = Off | On(level: Int)
        type One = One(item: String)
        type StayError = Backwards
        record Stay(from: Int, to: Int) where from < to else Backwards
        type Trip = AtHome | Away(stay: Stay)
        value Mark(s: Status)
        record Order(id: Int, status: Status)
        record User(id as "user-id": Int, plus_one: Int, tags as "labels": List[String] = [])
        fun told[e](f: () -> String / {Fail[Invalid[Any]] | e}): String / e = recover(f) { e -> e.message }
        fun both[A: Json](x: A): String = told({ x.toJson.toText + if x.toJson.toText.parseJson[A] == x { "" } else { " is not read again" } })
    """.trimIndent() + "\n"

    private fun shown(vararg values: String) = main(values.joinToString("\n") { "println($it)" }, decls)

    @Test
    fun `a constructor is its name, or an object with it`() = assertEquals(
        """
        "Open"
        {"type":"Done","at":1}
        {"type":"Done","at":1,"note":"x"}
        [{"id":1,"status":"Open"},{"id":2,"status":{"type":"Done","at":3}}]
        {"type":"One","item":"tea"}
        "Open"
        {"type":"Node","left":"Leaf","x":["Open"],"right":{"type":"Node","left":"Leaf","x":[],"right":"Leaf"}}
        "Monday"
        null
        """.trimIndent(),
        shown(
            "both(Open)", "both(Done(1, None))", "both(Done(1, Some(\"x\")))", "both([Order(1, Open), Order(2, Done(3, None))])", "both(One(\"tea\"))", "both(Mark(Open))",
            "both(Node(Leaf, [Open], Node(Leaf, [], Leaf)))", "both(Monday)", "both({ val n: Option[Status] = None; n }())",
        ),
    )

    @Test
    fun `it is the same without a generic function`() = assertEquals(
        "{\"type\":\"Done\",\"at\":1}\n\"Open\"\nDone(1, None)\nNode(Leaf, 1, Leaf)",
        main(
            """
            println(Done(1, None).toJson.toText)
            println(Open.toJson.toText)
            println(told({ "{\"type\":\"Done\",\"at\":1}".parseJson[Status].toString }))
            println(told({ "{\"x\":1,\"left\":\"Leaf\",\"right\":\"Leaf\",\"type\":\"Node\"}".parseJson[Tree[Int]].toString }))
            """,
            decls,
        ),
    )

    @Test
    fun `both forms are read, and what is wrong has its place`() {
        fun read(type: String, vararg cases: Pair<String, String>) = assertEquals(
            cases.joinToString("\n") { it.second },
            shown(*cases.map { (text, _) -> "told({ ${json(text)}.parseJson[$type].toString })" }.toTypedArray()),
        )
        read(
            "Status",
            "{\"type\":\"Open\",\"more\":1}" to "Open",
            "{\"at\":1,\"type\":\"Done\"}" to "Done(1, None)",
            "{\"type\":\"Open\",\"type\":\"Done\",\"at\":1}" to "Done(1, None)",
            "\"Done\"" to "at: this is missing",
            "{\"type\":\"Done\"}" to "at: this is missing",
            "\"Opne\"" to "expected Open or Done, found \"Opne\"",
            "{\"type\":\"Opne\"}" to "type: expected Open or Done, found \"Opne\"",
            "{\"type\":null}" to "type: expected Open or Done, found null",
            "{\"at\":1}" to "type: this is missing",
            "7" to "expected Open or Done, found 7",
            "[]" to "expected Open or Done, found a list",
            "null" to "expected Open or Done, found null",
        )
        read("List[Order]", "[{\"id\":1,\"status\":\"x\"},{\"status\":{\"type\":\"Done\",\"at\":\"y\"}}]" to "[0].status: expected Open or Done, found \"x\"\n[1].id: this is missing\n[1].status.at: expected Int, found \"y\"")
        read("Trip", "{\"type\":\"Away\",\"stay\":{\"from\":2,\"to\":1}}" to "stay: Backwards", "{\"type\":\"Away\",\"stay\":{\"from\":1,\"to\":2}}" to "Away(Stay(1, 2))")
        read("One", "\"Two\"" to "expected One, found \"Two\"")
    }

    @Test
    fun `a problem names ten constructors at most`() {
        fun problem(n: Int) = main("println(told({ \"0\".parseJson[Many].toString }))", "$decls\ntype Many = " + (1..n).joinToString(" | ") { "C$it" })
        assertEquals("expected ${(1..9).joinToString(", ") { "C$it" }} or C10, found 0", problem(10))
        assertEquals("expected ${(1..9).joinToString(", ") { "C$it" }} or one of 3 more, found 0", problem(12))
    }

    @Test
    fun `as gives other names, and by makes all of them objects`() = assertEquals(
        """
        ["open","in_progress",{"type":"done","finished-at":1}]
        {"user-id":1,"plus_one":2,"labels":["a"]}
        [{"kind":"started"},{"kind":"moved","x":1,"type":2}]
        [{"type":"Off"},{"type":"On","level":1}]
        User(2, 2, ["a"]) 2 InProgress
        expected open, in_progress or done, found "InProgress"
        ["finished-at"]: this is missing
        ["user-id"]: this is missing
        plus_one: this is missing
        labels: this is missing
        [Started, Off]
        """.trimIndent(),
        shown(
            "both([Open2, InProgress, Finished(1)])", "both(User(1, 2, [\"a\"]))", "both([Started, Moved(1, 2)])", "both([Off, On(1)])",
            "{ val u = User(1, 2, [\"a\"]).copy(id = 2); \"\${u} \${u.id} \${InProgress}\" }()",
            "told({ \"\\\"InProgress\\\"\".parseJson[Api].toString })", "told({ \"\\\"done\\\"\".parseJson[Api].toString })", "told({ \"{}\".parseJson[User].toString })",
            "told({ \"[\${\"\\\"started\\\"\".parseJson[Event]}, \${\"\\\"Off\\\"\".parseJson[Plain]}]\" })",
        ),
    )

    @Test
    fun `a constructor can take what is not known`() {
        assertEquals(
            """
            [{"kind":"new","a":[1]},"paused"]
            Other(JsonText("paused")) {"kind":"new","a":1}
            x: this is missing
            type: this is missing
            kind: this is missing
            kind: expected started or moved, found 1
            expected started or moved, found 1
            """.trimIndent(),
            shown(
                "both([Other(JsonObject(emptyMap().put(\"kind\", JsonText(\"new\")).put(\"a\", JsonList([JsonInt(1)])))), Other(JsonText(\"paused\"))])",
                "told({ \"\${\"\\\"paused\\\"\".parseJson[Event]} \${\"{\\\"kind\\\":\\\"new\\\",\\\"a\\\":1}\".parseJson[Event].toJson.toText}\" })",
                "told({ \"{\\\"kind\\\":\\\"moved\\\"}\".parseJson[Event].toString })", "told({ \"{\\\"x\\\":1}\".parseJson[Event].toString })",
                "told({ \"{\\\"kind\\\":1}\".parseJson[Event].toString })", "told({ \"1\".parseJson[Event].toString })",
            ),
        )
    }

    @Test
    fun `what takes the rest is not written if it would be something else`() {
        fun panic(json: String) = panic("println([Other($json)].toJson.toText)", decls)
        assertEquals("Other with the name \"started\" would be read as Started", panic("JsonText(\"started\")"))
        assertEquals("Other with the name \"moved\" would be read as Moved", panic("JsonObject(emptyMap().put(\"kind\", JsonText(\"moved\")))"))
        for (json in listOf("JsonNull", "JsonInt(1)", "JsonList([])", "JsonObject(emptyMap())", "JsonObject(emptyMap().put(\"kind\", JsonInt(1)))"))
            assertEquals("Other can only be written with a name, as a text or in the field \"kind\" of an object", panic(json), json)
    }

    @Test
    fun `a type without by can take the rest too`() = assertEquals(
        "[Open, Unknown(JsonText(\"paused\")), Unknown(JsonObject(Map(\"type\" -> JsonText(\"x\"))))]",
        main("println(told({ \"[\\\"open\\\",\\\"paused\\\",{\\\"type\\\":\\\"x\\\"}]\".parseJson[List[State]].toString }))", "type State = Open as \"open\" | Unknown(json: Json) as _\nfun told[e](f: () -> String / {Fail[Invalid[Any]] | e}): String / e = recover(f) { e -> e.message }"),
    )

    /** The `step` of `docs/generic-json.md`. */
    @Test
    fun `a generic function can store one and read it again`() = assertEquals(
        "works\nDone(7, None)\nDone(7, None)\nOpen\nOpen\n{\"type\":\"Done\",\"at\":7} \"Open\"",
        main(
            """
            var notes: Map[String, String] = emptyMap()
            handle {
              repeat(2) { _ -> println(told({ step("a", { println("works"); Done(7, None) }).toString })) }
              repeat(2) { _ -> println(told({ step("b", { let_(Open) }).toString })) }
            } with Journal {
              look(key) -> resume(notes.get(key))
              note(key, text) -> { notes = notes.put(key, text); resume(()) }
            }
            println(notes.get("a").orElse { "" } + " " + notes.get("b").orElse { "" })
            """,
            """
            $decls
            effect Journal { look(key: String): Option[String]; note(key: String, text: String): Unit }
            fun step[A: Json, e](key: String, body: () -> A / e): A / {Journal, Fail[Invalid[A]] | e} = match look(key) {
              Some(text) -> text.parseJson[A]
              None -> { val x = body(); note(key, x.toJson.toText); x }
            }
            fun let_(s: Status): Status = s
            fun repeat[e](n: Int, f: (Int) -> Unit / e): Unit / e = if n > 0 { f(n); repeat(n - 1, f) }
            """,
        ),
    )

    @Test
    fun `a record from texts can have a constructor without fields`() {
        assertEquals(
            "Row(1, InProgress, Some(Friday), Gone(JsonText(\"new\")))\nRow(1, Waits, None, Here)\n[\"Order no.\"]: expected Int, found \"x\"\nstate: expected waits or in_progress, found \"\"\nplace: this is missing",
            main(
                """
                println(told({ texts([("Order no.", "1"), ("state", "in_progress"), ("day", "Friday"), ("place", "new")]).toRecord[Row]().toString }))
                println(told({ texts([("Order no.", "1"), ("state", "waits"), ("day", ""), ("place", "Here")]).toRecord[Row]().toString }))
                println(told({ texts([("Order no.", "x"), ("state", "")]).toRecord[Row]().toString }))
                """,
                """
                $decls
                type State = Waits as "waits" | InProgress2 as "in_progress2" | InProgress as "in_progress"
                type Place = Here | Gone(json: Json) as _
                record Row(no as "Order no.": Int, state: State, day: Option[Weekday], place: Place)
                fun texts(all: List[(String, String)]): Map[String, String] = all.fold(emptyMap(), { m, (k, v) -> m.put(k, v) })
                """.replace(" | InProgress2 as \"in_progress2\"", "").replace("type Api = Open2 as \"open\" | InProgress as \"in_progress\"", "type Api = Open2 as \"open\" | Api2"),
            ),
        )
        val error = errors("type S = A | B(x: Int)\nrecord R(s: S)\nfun f(m: Map[String, String]): R / {Fail[Invalid[R]]} = m.toRecord[R]()").single()
        assertEquals("R cannot be made from texts: it is or contains a field that needs more than one text (in R.s)", error.substringAfter(' '))
        assertEquals("A cannot be made from texts: it is or contains no record with fields", errors("type A = A(x: Int)\nfun f(m: Map[String, String]): A / {Fail[Invalid[A]]} = m.toRecord[A]()").single().substringAfter(' '))
    }

    private fun wrong(source: String) = assertFailsWith<CompileErrors>(source) { Korvai.load("test.krv", source) }.errors.single().let { it.msg to it.fix }

    @Test
    fun `types that cannot have JSON`() {
        fun inside(type: String) = wrong("$type\nfun f(x: T) = x.toJson")
        assertEquals("T has no JSON: it is or contains a Ref (in Ask.to)" to null, inside("type T = Stop | Ask(to: Ref[Int])"))
        assertEquals(
            "T has no JSON: it is or contains A, whose field type_ is \"type\" in JSON, which says what constructor it is" to "write another name for it, as in type_ as \"kind\"",
            inside("type T = A(type_: Int) | B"),
        )
        // Nothing is wrong with it otherwise.
        Korvai.load("test.krv", "type T = A(type_: Int) | B\ntype U by \"kind\" = C(type_: Int)\ntype V = D(type_ as \"t\": Int)\nfun f(x: U, y: V) = (x.toJson, y.toJson)")
    }

    @Test
    fun `names that cannot be`() {
        for ((source, message, fix) in listOf(
            Triple("type T = A as \"x\" | B as \"x\"", "two constructors of T are \"x\" in JSON", null),
            Triple("type T = A | B as \"A\"", "two constructors of T are \"A\" in JSON", null),
            Triple("record R(a: Int, b as \"a\": Int)", "two fields of R are \"a\" in JSON", null),
            Triple("record R(type_: Int, b as \"type\": Int)", "two fields of R are \"type\" in JSON", null),
            Triple("type T = A(x as \"type\": Int)", "\"type\" is the field x of A in JSON, and also says which constructor it is", "give one of them another name"),
            Triple("type T by \"x\" = A(x: Int)", "\"x\" is the field x of A in JSON, and also says which constructor it is", "give one of them another name"),
            Triple("value V(x as \"y\": Int)", "a value is just its field in JSON, which has no name there", "leave out the as"),
            Triple("record R(x: Int) as \"r\"", "a record has no name in JSON, only its fields have", null),
            Triple("fun f(x as \"y\": Int): Int = x", "only a field or a constructor can have a name for JSON", null),
            Triple("effect E { f(x as \"y\": Int): Int }", "only a field or a constructor can have a name for JSON", null),
            Triple("record R(x: Int as \"y\")", "the name for JSON comes right after that of the field", "write x as \"y\": ..."),
            Triple("record R(x: Int = 1 as \"y\")", "the name for JSON comes right after that of the field", "write x as \"y\": ..."),
            Triple("type T = A as \"a\"(x: Int)", "the name for JSON comes after the fields", "write A(...) as \"a\""),
            Triple("type T = A as a", "a name for JSON is a text", "write as \"a\""),
            Triple("type T by kind = A", "a name for JSON is a text", "write by \"kind\""),
            Triple("type T by = A", "expected a name for JSON in quotes but found '='", "write it, as in by \"kind\""),
            Triple("type T = A as \"\"", "a name for JSON cannot be empty", null),
            Triple("type T = A as \"\${1}\"", "a name for JSON is fixed, so it cannot have '\${' in it", "write \\\${ if it is meant as text"),
            Triple("type T = A | B as _", "a constructor for what is not known has one field, of type Json", "write B(json: Json) as _"),
            Triple("type T = A | B(x: Int) as _", "a constructor for what is not known has one field, of type Json", "write B(json: Json) as _"),
            Triple("type T = A(x: Json) as _ | B(x: Json) as _", "T has two constructors for what is not known", "keep one of them"),
        )) assertEquals(message to fix, wrong(source), source)
        assertEquals("T has no JSON: it is or contains A, whose field is no Json of Korvai" to null, wrong("type Json = J\ntype T = A(x: Json) as _\nfun f(x: T) = x.toJson"))
    }

    @Test
    fun `the words are names everywhere else`() = assertEquals(
        "3 {\"as\":1,\"by\":2}",
        main("val as = 1\nval by = 2\nval r = R(as, by)\nprintln(\"\${r.as + add(1, by = 1)} \${r.toJson.toText}\")", "record R(as: Int, by: Int)\nfun add(as: Int, by: Int): Int = as + by"),
    )

    /** A random type with [ctors], each a name and the types of its fields. Values are made of it with [value]. */
    private class Sample(val name: String, val head: String, val ctors: List<Triple<String, List<String>, String>>)

    private val hard = listOf("a", "a b", ",", ":", ";", ";=", "%0", "%", "*", "?0.", "é", "😀", "\\\"", "\\\\", "r0.", "_", "Int", "\\n")

    private fun sample(random: Random, name: String, before: List<Sample>): Sample {
        val names = hard.shuffled(random)
        val ctors = List(1 + random.nextInt(4)) { i ->
            val keys = hard.shuffled(random)
            val types = List(random.nextInt(4)) { listOf("Int", "String", "Json", "Option[Int]", "Option[$name]", "List[$name]", *before.map { it.name }.toTypedArray()).random(random) }
            val fields = types.mapIndexed { f, t -> "f$f" + (if (random.nextBoolean()) " as \"${keys[f]}\"" else "") + ": $t" }
            val c = "$name$i"
            Triple(c, types, c + (if (fields.isEmpty()) "" else fields.joinToString(", ", "(", ")")) + if (random.nextBoolean()) " as \"${names[i]}\"" else "")
        }
        return Sample(name, "type $name" + (if (random.nextInt(3) == 0) " by \"tag,:;*%\"" else "") + " = " + ctors.joinToString(" | ") { it.third }, ctors)
    }

    private fun value(random: Random, type: String, all: List<Sample>, depth: Int): String = when {
        type == "Int" -> "${random.nextInt(100)}"
        type == "String" -> "\"${hard.random(random)}\""
        type == "Json" -> listOf("JsonInt(1)", "JsonText(\"a\")", "JsonList([])", "JsonObject(emptyMap())").random(random)
        type.startsWith("Option") -> if (depth == 0 || random.nextBoolean()) "None" else "Some(${value(random, type.substringAfter('[').dropLast(1), all, depth - 1)})"
        type.startsWith("List") -> List(if (depth == 0) 0 else random.nextInt(3)) { value(random, type.substringAfter('[').dropLast(1), all, depth - 1) }.joinToString(", ", "[", "]")
        else -> all.first { it.name == type }.ctors.random(random).let { (c, types) -> c + if (types.isEmpty()) "" else types.joinToString(", ", "(", ")") { value(random, it, all, (depth - 1).coerceAtLeast(0)) } }
    }

    @Test @Tag(RANDOM)
    fun `whatever is written is read again`() = forSeeds(20) { seed ->
        val random = Random(seed)
        val all = ArrayList<Sample>()
        for (name in listOf("A", "B", "C")) all += sample(random, name, all.toList())
        val source = """
            ${all.joinToString("\n") { it.head }}
            fun same[T: Json](x: T): Boolean = recover({ x.toJson.toText.parseJson[T] == x }) { _ -> false }
            ${all.joinToString("\n") { "fun same${it.name}(x: ${it.name}): Boolean = recover({ x.toJson.toText.parseJson[${it.name}] == x && [x].toJson.to[List[${it.name}]]() == [x] }) { _ -> false }" }}
            ${List(12) { all.random(random) to it }.joinToString("\n") { (t, i) -> "fun check$i() = { val x = ${value(random, t.name, all, 3)}; if !same(x) || !same${t.name}(x) { println(\"$i \${x} \" + x.toJson.toText) } }" }}
            fun main() = { ${List(12) { "check$it()" }.joinToString("; ")}; println("done") }
        """.trimIndent()
        assertEquals("done", run(source), "seed $seed: $source")
    }
}

package korvai

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** `[A: Json]`, see `docs/generic-json.md`. So far only what the checker says about it. */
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
    fun `a program with one does not run yet, and says so`() {
        val module = right("fun main() = println(same(1).toString)")
        for (interpret in listOf(true, false)) assertContains(assertFailsWith<CompileErrors> { Korvai.program(module, interpret = interpret) }.message!!, "'step' has a type parameter with Json, which can be checked but not run yet")
    }
}

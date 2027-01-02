package korvai

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** `/ _`, for which the compiler finds out which effects a private function has. */
class InferredRowTest : KorvaiTest() {
    private fun module(source: String) = Korvai.load("test.krv", source)

    /** The row that [name] got in [source]. */
    private fun row(source: String, name: String = "f") = module(types + source).decls.single { it.name == name }.let { ordered(TypePrinter().row((it as FunDecl).signature.row)) }

    /** The order in a row means nothing. */
    private fun ordered(row: String) = if (row[0] != '{') row else row.drop(1).dropLast(1).split(Regex(" \\| (?=[a-z])")).let { it[0].split(", ").sorted().joinToString(", ", "{") + (if (it.size > 1) " | ${it[1]}}" else "}") }

    /** What is wrong in [source] and what to do about it. */
    private fun wrong(source: String) = try {
        module(types + source)
        emptyList()
    } catch (e: CompileErrors) {
        e.errors.map { "${it.msg} => ${it.fix}" }
    }

    private val types = "type A = A1\ntype B = B1\ntype Box[X] = Box(x: X)\n"

    @Test
    fun `it is what the function performs`() {
        assertEquals("{Console}", row("fun f(): Unit / _ = println(\"a\")"))
        assertEquals("{Clock, Fail[A | B]}", row("fun f(n: Int): Int / _ = { Clock.sleep(1.millis); if n == 0 { fail(A1) } else { fail(B1) } }"))
        assertEquals("{Fail[B]}", row("fun f(): Int / _ = recover({ if 1 < 2 { fail(A1) } else { fail(B1) } }) { _: A -> 1 }"))
        assertEquals("{}", row("fun f(): Int / _ = 1"))
        // Only what goes out of it, as for a var.
        assertEquals("{}", row("fun f(): Int / _ = { var n = 0; [1].forEach { x -> n = n + x }; n }"))
        assertEquals("{Mutation}", row("fun f(g: () -> Int / {Mutation}): Int / _ = g()"))
        // With an effect of the program, and with one that a function gets.
        assertEquals("{Console, E}", row("effect E { op(): Int }\nfun f(): Int / _ = { println(\"a\"); op() }"))
        assertEquals("{Console | e}", row("fun f[X, e](g: () -> X / e): X / _ = { println(\"a\"); g() }"))
        assertEquals("e", row("fun f[X, e](g: () -> X / e): X / _ = g()"))
        // Through others, in any order.
        assertEquals("{Console}", row("fun f(): Unit / _ = g()\nfun g(): Unit / _ = h()\nfun h() = println(\"a\")"))
    }

    @Test
    fun `no row is still pure, and a row is still checked`() {
        val say = "fun say(): Unit / _ = println(\"a\")\n"
        assertEquals(listOf("say performs Console, but 'f' must be pure => add Console to the row of 'f', write / _, or handle it here"), wrong("${say}fun f(): Unit = say()"))
        assertEquals(listOf("say performs Console, but 'f' allows only {Clock} => add Console to the row of 'f', write / _, or handle it here"), wrong("${say}fun f(): Unit / {Clock} = say()"))
        assertEquals(listOf("say performs Console, but 'f' must be pure => add Console to the row of 'f', or handle it here"), wrong("${say}pub fun f(): Unit = say()"))
        assertEquals(listOf("g performs Mutation, but 'f' must be pure => add Mutation to the row of 'f', or write / _"), wrong("fun f(g: () -> Int / {Mutation}): Int = g()"))
        assertEquals(listOf("g performs Mutation, but 'f' must be pure => add Mutation to the row of 'f'"), wrong("pub fun f(g: () -> Int / {Mutation}): Int = g()"))
        // The row of what is passed on is not the one of the function.
        assertEquals(
            listOf("say performs Console, but the function passed here must be pure => add Console to the row of the function passed here, or handle it here"),
            wrong("${say}fun run(g: () -> Unit): Unit = g()\nfun f(): Unit = run { say() }"),
        )
        // And what it says to do helps.
        assertEquals(emptyList(), wrong("${say}fun f(): Unit / _ = say()\nfun g(h: () -> Int / {Mutation}): Int / _ = h()"))
    }

    @Test
    fun `a function that calls itself`() {
        assertEquals("{Console}", row("fun f(n: Int): Int / _ = if n == 0 { 0 } else { println(\"a\"); f(n - 1) }"))
        assertEquals("{}", row("fun f(n: Int): Int / _ = if n == 0 { 0 } else { f(n - 1) }"))
        val two = "fun f(n: Int): Boolean / _ = if n == 0 { true } else { println(\"a\"); g(n - 1) }\nfun g(n: Int): Boolean / _ = if n == 0 { fail(A1) } else { f(n - 1) }"
        for (name in listOf("f", "g")) assertEquals("{Console, Fail[A]}", row(two, name))
        // One of them has a row, and one has no types at all.
        assertEquals("{Console}", row("fun f(n: Int): Int / _ = g(n)\nfun g(n: Int): Int / {Console} = if n == 0 { 0 } else { println(\"a\"); f(n - 1) }"))
        assertEquals("{Console}", row("fun f(n: Int): Int / _ = g(n)\nfun g(n) = if n == 0 { 0 } else { println(\"a\"); f(n - 1) }", "g"))
        assertEquals("{Console | e}", row("fun f[X, e](xs: List[X], g: (X) -> Unit / e): Unit / _ = match xs { [] -> println(\"a\"); [x, ..rest] -> { g(x); f(rest, g) } }"))
    }

    @Test
    fun `a function that calls itself with another type`() {
        val depth = "fun f[X](x: X, n: Int): Int / _ = { println(\"${'$'}{n}\"); if n == 0 { 0 } else { f([x], n - 1) + 1 } }\n"
        assertEquals("{Console}", row(depth))
        assertEquals("2\n1\n0\n2", run("${depth}fun main() = println(\"${'$'}{f(\"a\", 2)}\")"))
        // Its error is one of another type there, which is fine if it is handled.
        val handled = "fun f[X](x: X, n: Int): Int / _ = if n == 0 { fail(Box(x)) } else { recover({ f([x], n - 1) }) { _ -> 1 } }"
        assertEquals("{Fail[Box[X]]}", row(handled))
        assertEquals(emptyList(), wrong(handled.replace("/ _", "/ {Fail[Box[X]]}")))
        // No row could have both. Or all of these, as there is no end to them.
        assertContains(wrong("fun f[X](x: X, n: Int): Int / _ = if n == 0 { fail(Box(x)) } else { f([x], n - 1) }").single(), "f performs Fail[Box[List[X]]], but the Fail here is Fail[Box[X]]")
        assertEquals(
            listOf("the row of 'f' cannot be inferred, as it would be another one in this call => write the row of 'f' instead of / _"),
            wrong("fun f[X: Json](t: String, x: Option[X]): Int / _ = f(t, Some([t.parseJson[X]]))"),
        )
        assertEquals("{Fail[Box[X]]}", row("fun f[X](x: X, n: Int): Int / _ = if n == 0 { fail(Box(x)) } else { f(x, n - 1) }"))
        assertEquals("{Fail[Box[X]]}", row("fun f[X, Y](x: X, y: Y, n: Int): Int / _ = if n == 0 { fail(Box(x)) } else { f(x, [y], n - 1) }"))
        // What it gets can do more there.
        val each = "fun f[e](n: Int, g: () -> Unit / e): Unit / _ = { g(); if n > 0 { f(n - 1) { %s } } }"
        for (body in listOf("()", "g()")) assertEquals("e", row(each.format(body)))
        assertEquals("{Console | e}", row(each.format("println(\"a\")")))
        assertEquals("{Console, Fail[A] | e}", row(each.format("g(); println(\"a\"); fail(A1)")))
        // Or what is handled, whichever comes first.
        val parts = listOf("g()", "recover({ f(n - 1) { fail(A1) } }) { _ -> () }", "handle f(n - 1) { println(\"a\") } with Console { println(_) -> resume(()); readLine() -> resume(None) }")
        for (order in listOf(parts, parts.reversed(), listOf(parts[1], parts[0], parts[2]))) assertEquals("e", row("fun f[e](n: Int, g: () -> Unit / e): Unit / _ = { ${order.joinToString("; ")} }"))
    }

    /** As the supervisor does, whose functions give the effects of its children to each other. */
    @Test
    fun `generic functions that call each other`() {
        val walk = "fun f[X, e](xs: List[X], g: (X) -> Unit / e): Unit / _ = match xs { [] -> println(\"end\"); [x, ..rest] -> { g(x); all(rest, g) } }\n" +
            "fun all[Y, d](xs: List[Y], g: (Y) -> Unit / d): Unit / _ = f(xs, g)\n"
        assertEquals("{Console | e}", row(walk))
        assertEquals("{Console | d}", row(walk, "all"))
        assertEquals("1\n2\nend", run("${walk}fun main() = all([1, 2]) { n -> println(\"${'$'}{n}\") }"))
        // Each has the errors of its own types.
        val boxes = "fun f[X](x: X, n: Int): Int / _ = if n == 0 { fail(Box(x)) } else { g(x, n - 1) }\nfun g[Y](y: Y, n: Int): Int / _ = if n == 1 { fail(A1) } else { f(y, n) }"
        assertEquals("{Fail[A | Box[X]]}", row(boxes))
        assertEquals("{Fail[A | Box[Y]]}", row(boxes, "g"))
        assertEquals(listOf("g performs Fail[A | Box[Int]], but 'h' must be pure => add Fail[A | Box[Int]] to the row of 'h', write / _, or handle it here"), wrong("$boxes\nfun h(): Int = g(1, 2)"))
        // One has the types the other way around, and one is handled in between.
        val swapped = "fun f[X, Y](x: X, y: Y, n: Int): Int / _ = if n == 0 { fail(Box(x)) } else { g(y, x, n) }\nfun g[X, Y](x: X, y: Y, n: Int): Int / _ = { println(\"a\"); recover({ f(x, y, n - 1) }) { _ -> 1 } }"
        assertEquals("{Console, Fail[Box[X]]}", row(swapped))
        assertEquals("{Console}", row(swapped, "g"))
    }

    @Test
    fun `a pub function writes it`() {
        fun fix(source: String) = wrong(source).single().split(" => ").let { (message, fix) -> fix.also { assertEquals("pub fun 'f' must write its row", message) } }
        assertEquals("write / {Console, Fail[A | B]} instead of / _", fix("pub fun f(n: Int): Int / _ = { println(\"a\"); if n == 0 { fail(A1) } else { fail(B1) } }"))
        assertEquals("write / {Console | e} instead of / _", fix("pub fun f[X, e](g: () -> X / e): X / _ = { println(\"a\"); g() }"))
        assertEquals("write / e instead of / _", fix("pub fun f[X, e](g: () -> X / e): X / _ = g()"))
        assertEquals("leave out / _, as it is pure", fix("pub fun f(): Int / _ = 1"))
        assertEquals("give the functions that it takes the same effect variable, and write that in its row", fix("pub fun f[a, b](g: () -> Int / a, h: () -> Int / b): Int / _ = g() + h()"))
        // What it says to write is right.
        for (row in listOf("{Console, Fail[A | B]}")) assertEquals(emptyList(), wrong("pub fun f(n: Int): Int / $row = { println(\"a\"); if n == 0 { fail(A1) } else { fail(B1) } }"))
        assertEquals(emptyList(), wrong("pub fun f[X, e](g: () -> X / e): X / {Console | e} = { println(\"a\"); g() }"))
        assertEquals(emptyList(), wrong("pub fun f[X, e](g: () -> X / e): X / e = g()"))
    }

    @Test
    fun `main says which errors end the program`() {
        assertEquals("a", run("fun main(): Unit / _ = println(\"a\")"))
        assertEquals(
            listOf("nothing handles A, which 'main' can fail with => add a case: handle { ... } with x: A -> ..., or write fun main(): Unit / {Fail[A]} to end the program with it"),
            wrong("fun main(): Unit / _ = fail(A1)"),
        )
    }

    @Test
    fun `where there is nothing to infer it from`() {
        val body = "only a function with a body can have / _ for its row, as there is nothing else to infer it from => write the effects, as in / {Console}, or an effect variable"
        for (source in listOf("fun f(g: () -> Int / _): Int = 1", "effect E { op(): Int / _ }", "record R(g: () -> Int / _)", "fun f() = { val g: () -> Int / _ = ({ 1 }); g() }"))
            assertContains(wrong(source), body, source)
        assertEquals(listOf("'_' stands for a whole row => write / _ without the braces, or all of the effects"), wrong("fun f(): Int / {Console | _} = 1"))
    }

    @Test
    fun `a denied effect is found in it`() {
        val source = "fun f(): Unit / _ = println(\"a\")\nfun main(): Unit / _ = f()"
        fun denied(source: String) = Korvai.load("test.krv", source, setOf("Console")) { null }
        assertEquals(listOf("f performs Console, which is denied"), assertFailsWith<CompileErrors> { denied(source) }.errors.map { it.msg })
        denied(source.replace("= f()", "= handle f() with Console { println(_) -> resume(()); readLine() -> resume(None) }"))
    }

    @Test
    fun `a function that is pure needs none`() {
        fun warnings(source: String) = Unseen.find(module(types + source)).map { "${it.pos.line - 3}: ${it.msg} => ${it.fix}" }
        assertEquals(
            listOf("1: 'f' is pure => leave out / _", "4: 'i' is pure => leave out / _"),
            warnings("fun f(n: Int): Int / _ = n\nfun g(): Unit / _ = println(\"a\")\nfun h[e](x: () -> Int / e): Int / _ = x()\nfun i(): Int / _ = { var n = 1; n = n + 1; n }\nfun j(): Int = 1\nfun k() = 1"),
        )
    }

    /** Each row that a private function of an example writes is what the compiler finds out, or more. */
    @Test
    fun `the examples need no rows in private functions`() {
        val row = Regex(" / (\\{[^{}]*}|[a-z]\\w*) =(?= |$)")
        var all = 0
        for (file in File("examples").listFiles()!!.filter { it.extension == "krv" }) {
            val source = file.readText().lines().joinToString("\n") { line ->
                // One in the type of a parameter is not its own.
                val own = row.findAll(line).firstOrNull { m -> line.take(m.range.first).let { l -> l.count { it == '(' } == l.count { it == ')' } } }
                if (own == null || !line.startsWith("fun ") || line.startsWith("fun main")) line else line.replaceRange(own.range, " / _ =").also { all++ }
            }
            try {
                Korvai.load(file.path, source).compiled
            } catch (e: CompileErrors) {
                throw AssertionError("${file.name}: ${e.errors.map { it.message }}")
            }
        }
        assertTrue(all > 30, "only $all rows")
    }
}

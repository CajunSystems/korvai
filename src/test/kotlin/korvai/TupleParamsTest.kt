package korvai

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Functions in braces that take a tuple apart: `{ (a, b) -> ... }`. */
class TupleParamsTest : KorvaiTest() {
    @Test
    fun `a function takes a tuple apart`() = assertEquals(
        """
            ["a1", "b2"] [1, 2]
            a1b2
            [7] [2] 1
            ["a", "b"]
            5 [6]
            10
            Some(3)
        """.trimIndent(),
        main(
            """
            val xs = ["a", "b"].zip([1, 2])
            println("${'$'}{xs.map({ (s, n) -> "${'$'}{s}${'$'}{n}" })} ${'$'}{xs.map({ (_, n) -> n })}")
            println(xs.fold("", { all, (s, n) -> all + s + n.toString }))
            println("${'$'}{[((1, 2), 3)].map({ ((a, b), c) -> a + b * c })} ${'$'}{[(1, [2, 3])].map({ (_, l) -> l.size })} ${'$'}{match xs.map({ (_, n) -> n }) { [a, ..] -> a; [] -> 0 }}")
            println(par(xs) { (s, n) -> { Clock.sleep(n.millis); s } }.toString)
            val f = { (a, b) -> a + b * 2 }
            val g = [(1, 2)].map { (a, b) ->
              val c = a + b
              c * 2
            }
            println("${'$'}{f((1, 2))} ${'$'}{g}")
            println(two({ (a, b), (c, d) -> a + b + c + d }).toString)
            println(Some((1, 2)).map { (a, b) -> a + b }.toString)
            """,
            "fun two(f: ((Int, Int), (Int, Int)) -> Int): Int = f((1, 2), (3, 4))",
        ),
    )

    private fun wrong(expr: String) = assertFailsWith<CompileErrors> { Korvai.load("test.krv", "fun main() = println($expr.toString)") }.errors.single().let { "${it.msg}: ${it.fix}" }

    @Test
    fun `what does not fit`() {
        assertEquals("expected a function of 1 parameter(s) but this one has 2: take the tuple apart, as in { (a, b) -> ... }", wrong("[(1, 2)].map { a, b -> a }"))
        assertEquals("expected a function of 1 parameter(s) but this one has 2: null", wrong("[1].map { a, b -> a }"))
        assertEquals("expected (?1, ?2) but found Int: null", wrong("[1].map { (a, b) -> a }"))
        assertEquals("expected (?1, ?2, ?3) but found (Int, Int): null", wrong("[(1, 2)].map { (a, b, c) -> a }"))
        assertEquals("match does not cover (None, _): add a case for (None, _)", wrong("[(Some(1), 2)].map { (Some(a), b) -> a }"))
        assertEquals("the name 'a' is in this pattern twice; use two names, and compare them with ==: null", wrong("[(1, 2)].map { (a, a) -> a }"))
        for (p in listOf("()", "(a)")) assertEquals("expected a parameter or a tuple of them: leave the parentheses out: { x -> ... }, or just { ... } without parameters", wrong("[(1, 2)].map { $p -> 1 }"))
        assertEquals("a function in braces cannot be passed here: '{' opens the arms of the 'match': put what is matched in parentheses, as in (f { x -> x })", wrong("match [(1, 2)].map { (a, b) -> a } { [] -> 0; _ -> 1 }"))
    }

    @Test
    fun `the arms of a match are still arms`() = assertEquals(
        "1 3",
        main("val p = (1, 2)\nval a = match p { (a, _) -> a }\nval b = match p {\n  (1, b) if b > 5 -> b\n  (a, b) -> a + b\n}\nprintln(\"${'$'}a ${'$'}b\")".replace("${'$'}a", "${'$'}{a}").replace("${'$'}b", "${'$'}{b}")),
    )

    @Test
    fun `in a finally block of a fiber that is cancelled`() = assertEquals(
        "3\n7\nNone",
        main("""println(timeout(1.millis) { scope { fork { try { Clock.sleep(1.hour) } finally { [(1, 2), (3, 4)].forEach { (a, b) -> { Clock.sleep(1.millis); println((a + b).toString) } } } }; () } }.toString)"""),
    )
}

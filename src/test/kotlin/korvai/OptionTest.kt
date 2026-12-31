package korvai

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The methods of `Option`, which the prelude has in Korvai itself, as no other methods before. */
class OptionTest : KorvaiTest() {
    @Test
    fun `what may be missing`() = assertEquals(
        """
            1 0 Some(2) None Some(3) None None
            8080 80 8080
            Some(None) None Some(Some(1))
            [1, 0, 3]
            [Some(2), None]
        """.trimIndent(),
        main(
            """
            val some = Some(1)
            println("${'$'}{some.orElse({ 0 })} ${'$'}{none().orElse({ 0 })} ${'$'}{some.map({ n -> n + 1 })} ${'$'}{none().map({ n -> n + 1 })} ${'$'}{some.flatMap({ n -> Some(n + 2) })} ${'$'}{some.flatMap({ _ -> none() })} ${'$'}{none().flatMap({ n -> Some(n) })}")
            fun_()
            println("${'$'}{some.map({ _ -> none() })} ${'$'}{nested().flatMap({ o -> o })} ${'$'}{some.map({ n -> Some(n) })}")
            println(["1", "x", "3"].map { s -> s.toInt.orElse { 0 } }.toString)
            println([Some(1), none()].map { o -> o.map { n -> n + 1 } }.toString)
            """,
            """
            fun none(): Option[Int] = None
            fun nested(): Option[Option[Int]] = Some(None)
            fun port(s: Option[String]): Int = s.flatMap { t -> t.toInt }.orElse { 8080 }
            fun fun_(): Unit / {Console} = println("${'$'}{port(None)} ${'$'}{port(Some("80"))} ${'$'}{port(Some("x"))}")
            """,
        ),
    )

    @Test
    fun `the block runs only if it is needed, and can do all that the function around it may`() {
        assertEquals(
            "asked\n1 2\nno x\nused 0\nused 122, Some(20) None 122",
            main(
                """
                val a = None.orElse { println("asked"); 1 }
                println("${'$'}{a} ${'$'}{Some(2).orElse({ println("wrong"); 3 })}")
                println(recover({ number("7"); number("x").toString }) { e -> "no ${'$'}{e.text}" })
                var n = 0
                None.map { x: Int -> { n = n + x } }
                None.flatMap { x: Int -> { n = n + x; Some(x) } }
                println("used ${'$'}{n}")
                val b = Some(2).map { x -> { n = n + x; x * 10 } }
                val c = b.flatMap { x -> { n = n + x; val o: Option[Int] = None; o } }
                val d = c.orElse { n = n + 100; n }
                println("used ${'$'}{n}, ${'$'}{b} ${'$'}{c} ${'$'}{d}")
                """,
                "record NoNumber(text: String)\nfun number(s: String): Int / {Fail[NoNumber]} = s.toInt.orElse { fail(NoNumber(s)) }",
            ),
        )
        // The row is that of the block, and no more.
        assertEquals("1", run("fun f(o: Option[Int]): Int = o.orElse { 1 }\nfun main() = println(f(None).toString)"))
        assertContains(errors("fun f(o: Option[Int]): Int = o.orElse { println(\"a\"); 1 }\nfun main() = ()").single(), "Console")
    }

    @Test
    fun `it goes on after each pause, also many deep`() {
        assertEquals(
            "[2, 2, 0, 0] 20000",
            main(
                """
                val rs = par([Some(1), None]) { o -> [o.map { n -> { Clock.sleep(1.millis); n + 1 } }, o.flatMap { n -> { Clock.sleep(1.millis); Some(n + 1) } }].map { r -> r.orElse { Clock.sleep(1.millis); 0 } } }
                println("${'$'}{rs.flatMap({ r -> r })} ${'$'}{deep(20000)}")
                """,
                "fun deep(n: Int): Int / {Clock} = if n == 0 { Clock.sleep(1.millis); 0 } else { 1 + None.orElse { deep(n - 1) } }",
            ),
        )
    }

    @Test
    fun `what does not compile`() {
        val e = assertFailsWith<CompileErrors> { Korvai.load("test.krv", "fun f(o: Option[Int]): Int = o.orElse(1)\nfun main() = ()") }.errors.single()
        assertEquals("1:39 expected () -> Int but found Int", "${e.pos.line}:${e.pos.col} ${e.msg}")
        assertEquals("put it in braces, as in { ... }", e.fix)
        assertEquals(listOf("1:41 expected Int but found String"), errors("fun f(o: Option[Int]): Int = o.orElse { \"a\" }\nfun main() = ()"))
        assertEquals(
            listOf("1:1 write fun twice(...), whose first parameter is of type Int; any function can be called as a method of its first argument"),
            errors("fun Int.twice(n: Int): Int = 2 * n\nfun main() = ()"),
        )
    }
}

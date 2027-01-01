package korvai

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `par` with `atMost`. */
class ParTest : KorvaiTest() {
    /** `most` gives how many were at it at the same time, with what the body gives. */
    private val count = """
        effect Count { began(): Unit; ended(): Unit }
        fun at(n: Int): Int / {Count, Clock} = { began(); Clock.sleep(n.millis); ended(); n }
        fun most[A, e](body: () -> A / {Count | e}): String / e = {
          var now = 0
          var most = 0
          val r = handle body() with Count {
            began() -> { now = now + 1; most = if now > most { now } else { most }; resume(()) }
            ended() -> { now = now - 1; resume(()) }
          }
          "${'$'}{r} ${'$'}{most}"
        }
    """.trimIndent()

    /** Checks that [out] is [expected]. On real threads, a number at the end of a line can also be smaller, as one may be done before the next begins. */
    private fun same(expected: String, out: String, run: String) {
        if (run != "Runtime.live") return assertEquals(expected, out, run)
        fun split(text: String) = text.lines().map { it.substringBeforeLast(' ') to it.substringAfterLast(' ').toInt() }
        assertEquals(split(expected).map { it.first }, split(out).map { it.first })
        for ((most, got) in split(expected).zip(split(out))) assertTrue(got.second in minOf(1, most.second)..most.second, out)
    }

    @Test
    fun `no more than that at the same time, and all in their order`() {
        for (run in listOf("Runtime.live", "Runtime.deterministic(1)", "Runtime.deterministic(2)")) same(
            listOf(1, 2, 4, 5, 5).joinToString("\n") { "[50, 10, 40, 20, 30] $it" } + "\n[] 0",
            main(
                """
                $run.run {
                  [1, 2, 4, 5, 1000].forEach { n -> println(most { par([50, 10, 40, 20, 30], at, atMost = n) }) }
                  val none: List[Int] = []
                  println(most { par(none, at, atMost = 1) })
                }
                """,
                count,
            ),
            run,
        )
    }

    @Test
    fun `whoever is done takes the next one`() = assertEquals(
        // The others go past the long one. In groups of two it would take 160 ms.
        "[100, 10, 10, 10, 10, 10, 10] 2 100ms",
        main(
            """
            Runtime.deterministic(1).run {
              val start = Clock.now()
              println("${'$'}{most({ par([100, 10, 10, 10, 10, 10, 10], at, atMost = 2) })} ${'$'}{(Clock.now() - start).toMillis}ms")
            }
            """,
            count,
        ),
    )

    @Test
    fun `one that fails ends the others, and nothing new begins`() = assertEquals(
        "1\n2\n3\ncleaned 2\nno 3\n1\n2\ncleaned\ncleaned\nNone",
        main(
            """
            Runtime.deterministic(1).run {
              println(recover({ par([1, 2, 3, 4, 5], { n -> { Clock.sleep(n.millis); println("${'$'}{n}"); if n == 3 { fail("no 3") }; try { Clock.sleep((n * n * n).seconds) } finally { if n == 1 { () } else { println("cleaned ${'$'}{n}") } } } }, atMost = 2); "all" }) { e: String -> e })
              println(timeout(1.second) { par([1, 2, 3, 4, 5], { n -> { Clock.sleep(n.millis); println("${'$'}{n}"); try { Clock.sleep(1.hour) } finally { println("cleaned") } } }, atMost = 2) }.toString)
            }
            """,
        ),
    )

    @Test
    fun `inside itself`() {
        for (run in listOf("Runtime.live", "Runtime.deterministic(1)", "Runtime.deterministic(2)")) same(
            "[[2, 3, 4], [3, 4, 5], [4, 5, 6]] 4",
            main("$run.run { println(most { par([1, 2, 3], { a -> par([1, 2, 3], { b -> at(a + b) }, atMost = 2) }, atMost = 2) }) }", count),
            run,
        )
    }

    @Test
    fun `very many`() = assertEquals(
        "5000150000",
        main(
            "println(par(numbers(100000, []), { n -> n + 1 }, atMost = 7).fold(0, { a, b -> a + b }).toString)",
            "fun numbers(n: Int, all: List[Int]): List[Int] = if n == 0 { all } else { numbers(n - 1, all.append(n)) }",
        ),
    )

    @Test
    fun `none at a time makes no sense`() {
        for (n in listOf(0, -1)) for (xs in listOf("[1, 2]", "[]"))
            assertContains(panic("val xs: List[Int] = $xs; par(xs, { x -> x }, atMost = $n)"), "par needs an atMost of 1 or more, but this is $n")
        assertEquals("[]", main("val xs: List[Int] = []; println(par(xs) { x -> x }.toString)"))
        // An effect of the prelude that is not for programs.
        assertContains(errors("fun main() = println(nextIndex().toString)").single(), "nextIndex")
    }

    @Test
    fun `a clause can end it while others wait for their turn`() = assertEquals(
        // How many have begun by then is up to the threads: 1 to 4 can be done, and no more than 3 are at it.
        "gave up at 5\ntrue true",
        main(
            """
            val all = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12]
            var begun = 0
            var cleaned = 0
            handle {
              println(handle { par(all, { n -> {
                begin()
                try { if n == 5 { stop(n) } else { Clock.sleep(if n < 5 { 1.millis } else { 1.hour }); "" } } finally { clean() }
              } }, atMost = 3).size.toString } with Stop { stop(n) -> "gave up at ${'$'}{n}" })
            } with Count { begin() -> { begun = begun + 1; resume(()) }; clean() -> { cleaned = cleaned + 1; resume(()) } }
            println("${'$'}{cleaned == begun} ${'$'}{begun <= 7}")
            """,
            "effect Stop { stop(n: Int): String }\neffect Count { begin(): Unit; clean(): Unit }",
        ),
    )
}

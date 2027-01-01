package korvai

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.time.Duration
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.assertThrows

/** Runs random programs full of handlers. */
class RandomHandlersTest : KorvaiTest() {
    /**
     * Each of these has only one fiber that does something at a time, so there is only one thing that it can print. What that is comes
     * from the runtime that Korvai had first, whose handlers ran on stacks of their own.
     */
    @Test
    fun `random programs print what they always have`() {
        val expected = File("src/test/resources/korvai/random-handlers.txt").readText().split(Regex("(?m)^## ")).drop(1).associate { it.substringBefore('\n').toInt() to it.substringAfter('\n') }
        assertTrue(expected.size > 200)
        for ((seed, lines) in expected) {
            val source = RandomHandlers(seed).program(3 + seed % 3)
            val got = output(::program, Korvai.load("test.krv", source))
            if (got != lines) throw AssertionError("seed $seed prints\n$got\ninstead of\n$lines\n\n$source")
        }
    }

    @Test @Tag(RANDOM)
    fun `many fibers share many handlers`() {
        forSeeds(60) { seed ->
            val source = SharedHandlers(seed).program()
            val got = try {
                output(::program, Korvai.load("test.krv", source))
            } catch (e: Throwable) {
                throw AssertionError("seed $seed: $e\n\n$source", e)
            }
            if (got != "done\n") throw AssertionError("seed $seed prints\n$got\n\n$source")
        }
    }

    /**
     * The clause of E2 uses E0, whose clause is a plain call in the fiber that has the body. While that sleeps, p1() comes from another
     * fiber. The clause of E1 lets the body, with all that is in it, go on in a third one.
     */
    private fun moved(p0: String, p1: String, fibers: String, check: String) = main(
        """
        forAllSeeds(300) { seed -> Runtime.deterministic(seed).run {
          var n = 0
          val got = recover({
            handle { val r = handle (handle par([{ p1() }, { p2() }$fibers]) { f -> f() } with E2 { p2() -> { p0(); val r = resume(1); r } })
              with E1 { p1() -> { scope { val t = fork { resume(1) }; $p1 join(t) } } }; r.toString }
            with E0 { p0() -> $p0 }
          }) { e: String -> e }
          assert($check, got + " " + n.toString)
        } }
        println("ok")
        """,
        "effect E0 { p0(): Int }\neffect E1 { p1(): Int }\neffect E2 { p2(): Int }",
    )

    @Test
    fun `a clause does not start in the middle of one of a handler around it`() =
        assertEquals("ok", moved("{ n = n + 1; Clock.sleep(1.millis); resume(1) }", "", ", { p0() }", "n == 2"))

    @Test
    fun `clauses take turns if they are for operations in clauses of other handlers`() =
        assertEquals("ok", moved("{ val a = n; Clock.sleep(1.millis); n = a + 1; resume(1) }", "p0();", "", "n == 2"))

    @Test
    fun `a clause that takes turns and fails ends its own handle`() =
        assertEquals("ok", moved("{ n = n + 1; Clock.sleep(1.millis); if n > 0 { fail(\"no\") } else { resume(1) } }", "", "", "got == \"no\""))

    @Test
    fun `a clause that fails in another fiber ends its own handle`() =
        assertEquals("ok", moved("{ Clock.sleep(1.millis); if 1 > 0 { fail(\"no\") } else { resume(1) } }", "", "", "got == \"no\""))

    @Test
    fun `a clause that takes turns can wait for fibers that use a handler in it`() = assertEquals(
        "6 2",
        main(
            """
            var n = 0
            val got = handle p0() + p0() with E0 { p0() -> {
              n = n + 1
              var m = 0
              val r = handle (scope { val a = fork { p1() }; val b = fork { p1() }; join(a) + join(b) }) with E1 { p1() -> { m = m + 1; Clock.sleep(1.millis); resume(m) } }
              resume(r)
            } }
            println("${'$'}{got} ${'$'}{n}")
            """,
            "effect E0 { p0(): Int }\neffect E1 { p1(): Int }",
        ),
    )

    @Test
    fun `a clause that takes turns cannot wait for a fiber that needs a handler in its body`() {
        val e = assertThrows<Panic> {
            main(
                """
                Runtime.deterministic(1).run {
                  var n = 0
                  handle (handle (scope { val t = fork { Clock.sleep(1.millis); p1() }; p0(t) }) with E1 { p1() -> { val r = resume(5); r } })
                    with E0 { p0(t) -> { n = n + 1; val r = join(t); resume(r) } }
                }
                """,
                "effect E0 { p0(t: Task[Int]): Int }\neffect E1 { p1(): Int }",
            )
        }
        assertTrue("deadlock" in e.msg, e.msg)
    }

    @Test @Tag(RANDOM)
    fun `a schedule is the same run on both engines`() {
        assumeTrue(!INTERPRET, "compares the engines, so only one of them has to run it")
        forSeeds(60) { seed ->
            val random = Random(seed)
            val choices = (0 until 60).filter { random.nextInt(3) > 0 }.joinToString(",") { "$it=${random.nextInt(5)}/9" }
            // It fails, so that the report says all that has happened.
            val main = """fun main() = replay("$seed:$choices") { seed -> Runtime.deterministic(seed).run { once(); assert(false) } }"""
            val source = SharedHandlers(seed).program().substringBefore("fun main()") + main
            val module = Korvai.load("test.krv", source)
            val expected = output({ m, h -> Compiled(m, Korvai.prelude, h) }, module)
            val got = output({ m, h -> Interpreter(m, Korvai.prelude, h) }, module)
            assertTrue("fork" in expected, expected)
            if (got != expected) throw AssertionError("seed $seed gives\n$got\ninterpreted, and compiled\n$expected\n\n$source")
        }
    }

    @Test @Tag(RANDOM)
    fun `random programs do the same on both engines`() {
        assumeTrue(!INTERPRET, "compares the engines, so only one of them has to run it")
        forSeeds(60) { seed ->
            val source = RandomHandlers(seed).program(3 + Math.floorMod(seed, 3))
            val module = Korvai.load("test.krv", source)
            val expected = output({ m, h -> Compiled(m, Korvai.prelude, h) }, module)
            val got = output({ m, h -> Interpreter(m, Korvai.prelude, h) }, module)
            if (got != expected) throw AssertionError("seed $seed gives\n$got\ninterpreted, and compiled\n$expected\n\n$source")
        }
    }

    private fun output(program: (Module, Host) -> Program, module: Module): String {
        val bytes = ByteArrayOutputStream()
        val out = PrintStream(bytes, true)
        assertTimeoutPreemptively(Duration.ofSeconds(20), {
            try {
                program(module, Host(out, out)).runMain()
            } catch (e: Exit) {
                out.println(Natives.describe(e))
            }
        }) { "it hangs after\n$bytes" }
        return bytes.toString()
    }
}

private class RandomHandlers(seed: Int) {
    private val random = Random(seed)
    private var names = 0

    /** How many `finally` blocks are around this. The runtime that made the expected lines cut off the operations of a fiber that was forked in one. */
    private var cleanups = 0

    fun program(depth: Int): String {
        val body = expr(depth, emptySet(), emptyList(), false)
        return """
            effect E0 { p0(x: Int): Int; q0(x: Int): Int }
            effect E1 { p1(x: Int): Int; q1(x: Int): Int }
            effect E2 { p2(x: Int): Int; q2(x: Int): Int }
            fun app[e](f: () -> Int / e): Int / e = f()
            fun rep[e](n: Int, f: () -> Int / e): Int / e = if n > 0 { f() + rep(n - 1, f) } else { 0 }
            fun main() = {
              val it = $body
              println("= ${'$'}{it}")
            }
            // To divide by, as it does not compile with a 0. It is as long, for the columns in what is expected.
            val o = [].size
        """
    }

    private fun name(prefix: String = "v") = prefix + ++names
    private fun mark() = "println(\"${++names}\")"
    /** Braces are a function where an argument may be. */
    private fun block(code: String) = "(if 1 < 2 { $code } else { 0 })"

    /** Of type Int, with handlers for [effects] around it, and one for `Fail` if it [fails]. */
    private fun expr(depth: Int, effects: Set<Int>, vars: List<String>, fails: Boolean): String {
        fun op() = listOf("p", "q").random(random) + effects.random(random)
        fun part(within: Set<Int> = effects, known: List<String> = vars, mayFail: Boolean = fails, by: Int = 1) = expr(depth - by, within, known, mayFail)
        fun leaf(): String = when (random.nextInt(if (effects.isEmpty()) 2 else 4)) {
            0 -> random.nextInt(6).toString()
            1 -> vars.takeLast(3).randomOrNull(random) ?: "1"
            else -> "${op()}(1)"
        }
        fun cleanup(): String {
            cleanups++
            return "finally { ${mark()}; ${part()}; () }".also { cleanups-- }
        }
        if (depth <= 0) return leaf()

        fun fork(code: String) = name("t").let { "scope { val $it = fork { $code }; join($it) }" }

        /** In which only the [others] are handled. */
        fun clause(op: String, others: Set<Int>): String {
            val x = name()
            val inner = vars + x
            fun e() = part(others, inner, by = 2)
            val r = name("r")
            val kinds = if (cleanups > 0) 6 else 11
            return "$op($x) -> " + when (random.nextInt(kinds)) {
                0 -> "resume($x + 1)"
                1 -> "{ ${mark()}; val $r = ${e()}; resume($r) }"
                2 -> "{ val $r = resume(${e()}); ${mark()}; $r + ${e()} }"
                3 -> "if $x % 2 == 0 { resume(${e()}) } else { ${e()} }"
                4 -> "recover({ resume(${e()}) }, { $r -> ${e()} })"
                5 -> "{ ${mark()}; resume(7 / ${random.nextInt(4).let { if (it == 0) "o" else "$it" }}) }"
                6 -> "try { resume(${e()}) } finally { ${mark()} }"
                7 -> "scope { resume(${e()}) }"
                8 -> fork("resume(${e()})")
                9 -> "{ val $r = resume(1); $r + resume(2) }"
                else -> "{ ${mark()}; ${e()} }"
            }
        }

        fun handle(): String {
            val i = random.nextInt(3)
            val others = effects - i
            val end = if (random.nextInt(3) > 0) "" else name().let { "; return $it -> { ${mark()}; ${part(others, vars + it, by = 2)} }" }
            if (random.nextInt(5) > 0) return "(handle ${part(effects + i)} with E$i { ${clause("p$i", others)}; ${clause("q$i", others)}$end })"
            // Clauses that change a variable take turns.
            val (s, x, y) = List(3) { name() }
            val q = listOf("resume(${part(others, vars + y, by = 2)})", "{ val r$y = resume($s); r$y + $s }", "3").random(random)
            return block("var $s = 0; handle ${part(effects + i)} with E$i { p$i($x) -> { $s = $s + $x; resume($s) }; q$i($y) -> { $s = $s + 1; $q }$end }")
        }

        while (true) when (random.nextInt(20)) {
            0 -> return block("${mark()}; ${part()}")
            1 -> return "(${part()} + ${part()})"
            2 -> return "(if (${part()}) % 2 == 0 { ${part()} } else { ${part()} })"
            in 3..5 -> if (effects.isNotEmpty()) return "${op()}(${part()})"
            in 6..9 -> return handle()
            10 -> if (fails) return block("${mark()}; if ${leaf()} < ${random.nextInt(9)} { fail(${leaf()}) } else { 2 }")
            11 -> return name().let { "recover({ ${part(mayFail = true)} }, { $it -> ${part(known = vars + it)} })" }
            12, 13 -> return "(try { ${part()} } ${cleanup()})"
            14 -> return name().let { block("val $it = ${part()}; ${mark()}; ${part(known = vars + it)}") }
            15 -> return "app({ ${part()} })"
            16 -> return "rep(${random.nextInt(1, 4)}, { ${part()} })"
            17 -> return block("Clock.sleep(1.millis); ${part()}")
            18 -> if (cleanups == 0) return listOf(
                fork(part()), "race([{ ${part()} }])", "(match (timeout(1.minute) { ${part()} }) { Some(x) -> x; None -> 1000 })",
            ).random(random)
            else -> if (cleanups == 0) return "(match (timeout(2.millis) { try { Clock.sleep(1.minute); 1 } ${cleanup()} }) { Some(x) -> x; None -> 1000 })"
        }
    }
}

/**
 * Programs in which several fibers use the same handlers, which are inside each other. Each operation gives 1, so whatever the
 * schedule is, it is known what they come to and how often each handler was used. They check that themselves.
 */
private class SharedHandlers(seed: Int) {
    private val random = Random(seed)
    private val layers = random.nextInt(1, 5)
    /** How often the handler of each effect is used by one operation of each. */
    private val uses = List(layers) { IntArray(layers) }
    private val used = IntArray(layers)

    fun program(): String {
        // A body that goes on in another fiber may not use a `var` from here, so clauses in there count in another way.
        var moves = false
        // The outermost first, as the clauses of the others may use it.
        val clauses = List(layers) { i ->
            uses[i][i] = 1
            fun outer(): String {
                if (i == 0) return "Clock.sleep(1.millis)"
                val o = random.nextInt(i)
                for (k in 0 until layers) uses[i][k] += uses[o][k]
                return "p$o()"
            }
            val count = if (moves) "count($i)" else "n$i = n$i + 1"
            val kind = random.nextInt(9)
            // Clauses take turns, so nobody counts in between.
            val slow = if (moves) "$count; Clock.sleep(1.millis)" else "val before = n$i; Clock.sleep(1.millis); n$i = before + 1"
            if (kind == 4 || kind == 7) moves = true
            "p$i() -> " + when (kind) {
                0 -> "{ $count; resume(1) }"
                1 -> "{ $count; Clock.sleep(${random.nextInt(3)}.millis); resume(1) }"
                2 -> "{ $count; resume(${if (i == 0) "1" else outer()}) }"
                3 -> "{ ${outer()}; val r = resume(1); $count; r }"
                4 -> "{ $count; scope { val t = fork { resume(1) }; join(t) } }"
                7 -> "{ $count; scope { val t = fork { resume(1) }; ${outer()}; join(t) } }"
                8 -> "{ $slow; resume(1) }"
                5 -> "try { resume(1) } finally { $count }"
                else -> "{ $count; val r = resume(1); ${outer()}; r }"
            }
        }
        val fibers = List(random.nextInt(2, 6)) { "{ ${part(3)} }" }
        // `part` has counted what they perform.
        val total = performed
        val body = "sum(par([${fibers.joinToString()}]) { f -> f() })"
        val handled = clauses.indices.reversed().fold(body) { b, i -> "(handle $b with E$i { ${clauses[i]} })" }
        val counts = (0 until layers).joinToString(" else ") { "if i == $it { n$it = n$it + 1 }" }
        return """
            effect Count { count(i: Int): Unit }
            ${(0 until layers).joinToString("\n") { "effect E$it { p$it(): Int }" }}
            fun sum(xs: List[Int]): Int = xs.fold(0) { a, b -> a + b }
            fun once(): Unit / {Fiber, Clock, Console} = {
              ${(0 until layers).joinToString("; ") { "var n$it = 0" }}
              val got = handle $handled with Count { count(i) -> { $counts; resume(()) } }
              if (got, [${(0 until layers).joinToString { "n$it" }}]) != ($total, [${used.joinToString()}]) { println("got ${'$'}{got} ${(0 until layers).joinToString(" ") { "${'$'}{n$it}" }}") }
            }
            fun runs(seed: Int): Unit / {Console} = if seed > 0 { Runtime.deterministic(seed).run { once() }; runs(seed - 1) }
            fun main() = { runs(40); once(); once(); println("done") }
        """
    }

    private var performed = 0

    private fun part(depth: Int): String = when (if (depth == 0) 0 else random.nextInt(9)) {
        0, 1 -> {
            val i = random.nextInt(layers)
            for (k in 0 until layers) used[k] += uses[i][k]
            performed++
            "p$i()"
        }
        2, 3 -> "(${part(depth - 1)} + ${part(depth - 1)})"
        4 -> "sum(par([1]) { _ -> ${part(depth - 1)} })"
        5 -> "(if 1 < 2 { Clock.sleep(${random.nextInt(3)}.millis); ${part(depth - 1)} } else { 0 })"
        6 -> "(match (timeout(1.minute) { ${part(depth - 1)} }) { Some(x) -> x; None -> 1000 })"
        7 -> {
            val before = performed
            // What the block performs is not in the sum.
            "(try { ${part(depth - 1)} } finally { ${part(0).also { performed-- }}; () })".also { check(performed >= before) }
        }
        else -> "scope { val a = fork { ${part(depth - 1)} }; val b = fork { ${part(depth - 1)} }; join(a) + join(b) }"
    }
}

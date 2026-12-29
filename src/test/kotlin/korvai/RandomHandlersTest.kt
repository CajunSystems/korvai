package korvai

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.time.Duration
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * Runs random programs full of handlers on both runtimes, which must print the same. Each has only one fiber that does something at
 * a time, so there is only one thing that it can print.
 */
class RandomHandlersTest : KorvaiTest() {
    @Test
    fun `both runtimes agree`() {
        assumeTrue(FIBERS, "compares the new runtime with the old one, so only one of them has to run it")
        var ran = 0
        for (seed in 0 until 240) {
            val source = RandomHandlers(seed).program(3 + seed % 3)
            // What it makes does not always have a type.
            val module = try { Korvai.load("test.krv", source) } catch (_: CompileErrors) { continue }
            val expected = output(Korvai::program, module)
            val got = output({ m, h, _ -> OnFibers(m, Korvai.prelude, h) }, module)
            if (got != expected) throw AssertionError("seed $seed prints\n$got\ninstead of\n$expected\n\n$source")
            ran++
        }
        assertTrue(ran > 200, "only $ran programs were valid")
    }

    private fun output(program: (Module, Host, Boolean) -> Program, module: Module): String {
        val bytes = ByteArrayOutputStream()
        val out = PrintStream(bytes, true)
        assertTimeoutPreemptively(Duration.ofSeconds(20), {
            try {
                program(module, Host(out, out), false).runMain()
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

    /** How many `finally` blocks are around this. The old runtime cuts off the operations of a fiber that was forked in one. */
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
                5 -> "{ ${mark()}; resume(7 / ${random.nextInt(4)}) }"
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

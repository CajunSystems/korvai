package korvai

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.time.Duration
import kotlin.random.Random
import kotlin.test.Test
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively

/**
 * Runs random programs whose handlers end while fibers still need them: clauses fail or do not resume, and what performs operations
 * is cancelled. What such a program comes to depends on the schedule, but some things have to be true of all, see [EndingHandlers].
 */
class EndingHandlersTest : KorvaiTest() {
    private val programs = Integer.getInteger("korvai.programs", 80)

    @Test
    fun `handlers end in a deterministic run`() = check(EndingHandlers.Place.SIMULATED)

    @Test
    fun `handlers end on the live runtime`() = check(EndingHandlers.Place.LIVE)

    @Test
    fun `handlers end around a deterministic run`() = check(EndingHandlers.Place.AROUND_SIMULATED)

    @Test
    fun `handlers end around a live runtime`() = check(EndingHandlers.Place.AROUND_LIVE)

    private fun check(place: EndingHandlers.Place) {
        val first = Integer.getInteger("korvai.first", 0)
        val wrong = mutableListOf<String>()
        for (seed in first until first + programs) {
            val source = EndingHandlers(seed, place).program()
            val bytes = ByteArrayOutputStream()
            val out = PrintStream(bytes, true)
            try {
                val module = Korvai.load("test.krv", source)
                assertTimeoutPreemptively(Duration.ofSeconds(20)) { program(module, Host(out, out)).runMain() }
            } catch (e: Throwable) {
                out.println(if (e is Exit) Natives.describe(e) else e.toString())
            }
            if (bytes.toString() != "done\n") wrong += "seed $seed, $place prints\n$bytes\n\n$source"
            if (wrong.size == 5) break
        }
        if (wrong.isNotEmpty()) throw AssertionError(wrong.joinToString("\n\n"))
    }
}

/**
 * A program in which several fibers use handlers that are inside each other. It prints what is wrong if not all of this is true:
 *
 * - It ends, which the test sees to.
 * - What was begun was cleaned up once, however it ended. The `finally` blocks that do this perform operations of all handlers.
 * - After a clause has ended a `handle`, no other of that runs but for `finally` blocks.
 * - Once the `handle` is over, nothing in it goes on.
 */
internal class EndingHandlers(seed: Int, private val place: Place) {
    enum class Place { SIMULATED, LIVE, AROUND_SIMULATED, AROUND_LIVE }

    private val random = Random(seed)
    private val layers = random.nextInt(1, 5)
    private val isAround = place == Place.AROUND_SIMULATED || place == Place.AROUND_LIVE
    /** A clause waits or forks. If none does, a function with a run in it cannot pause by its type, which is a case of its own. */
    private var waits = !isAround
    private val mayWait = !isAround || random.nextBoolean()
    /** A body that goes on in another fiber may not use a `var` from here. */
    private var moves = false

    fun program(): String {
        val clauses = List(layers, ::clauses)
        val fibers = List(random.nextInt(1, 6)) { "{ ${part(3)} }" }
        var body = "sum(par([${fibers.joinToString()}]) { f -> f() })"
        if (place == Place.AROUND_SIMULATED) body = "Runtime.deterministic(seed).run { $body }"
        if (place == Place.AROUND_LIVE) body = "Runtime.live.run { $body }"
        for (i in clauses.indices.reversed()) {
            body = "(handle $body with E$i { ${clauses[i]} })"
            // The second one lets the failures of the clauses pass.
            when (random.nextInt(5)) {
                0 -> body = "recover({ $body }) { e -> 5 }"
                1 -> body = "recover({ val r = $body; if r > 3 { fail(Other) } else { r } }) { _: Other -> 5 }"
            }
        }
        val row = if (waits) "{Fiber, Clock}" else "{}"
        val runs = when (place) {
            Place.SIMULATED -> "Runtime.deterministic(seed).run { once(seed) }"
            else -> "once(seed)"
        }
        return """
            effect State { begin(): Unit; end(): Unit; tick(i: Int): Int }
            ${(0 until layers).joinToString("\n") { "effect E$it { p$it(): Int; f$it(): Int }" }}
            fun sum(xs: List[Int]): Int = xs.fold(0) { a, b -> a + b }
            type Other = Other
            ${(0 until layers).joinToString("\n") { "fun past$it[e](f: () -> Int / e): Int / e = handle { p$it(); val r = f(); if r > ${random.nextInt(1, 6)} { p$it() } else { r } } with E$it { p$it() -> { n = n + 1; if n > 1 { 4 } else { resume(0) } }; f$it() -> resume(0) }".replace("= handle", "= { var n = 0; handle") + " }" }}
            fun caught[e](f: () -> Int / e): Int / e = recover({ val r = f(); if r > 2 { fail("lib") } else { r } }) { _: String -> 6 }
            // Of `f` it takes `Other`, and no text.
            fun named[e](f: () -> Int / {Fail[Other] | e}): Int / e = handle { val r = f(); if r > 2 { fail("lib") } else { r } } with _: Other -> 6 with _: String -> 7
            record Seen(result: String, open: Int, late: Int, ticks: Int)
            fun once(seed: Int): Seen / $row = {
              var open = 0
              var late = 0
              var ticks = 0
              ${(0 until layers).joinToString("; ") { "var n$it = 0; var gone$it = false" }}
              val result = handle recover({ $body.toString }) { e -> e }
                with State { begin() -> { open = open + 1; resume(()) }; end() -> { open = open - 1; resume(()) }; tick(i) -> { ticks = ticks + 1; resume(ticks) } }
              ${if (waits) "val before = (open, ticks); Clock.sleep(3.millis); if before != (open, ticks) { late = late + 1000 }" else ""}
              Seen(result, open, late, ticks)
            }
            fun runs(seed: Int): Unit / {Console, Fiber, Clock} = if seed > 0 {
              val s = $runs
              if s.open != 0 || s.late != 0 { println("${'$'}{seed}: ${'$'}{s}") }
              runs(seed - 1)
            }
            fun main() = { runs(${if (place == Place.SIMULATED || place == Place.AROUND_SIMULATED) 40 else 6}); println("done") }
        """
    }

    private fun clauses(i: Int): String {
        fun wait() = if (mayWait) "Clock.sleep(${random.nextInt(3)}.millis); ".also { waits = true } else ""
        /** What runs in or as part of a `finally` block uses `f0` and so on, and may do so after the end of that `handle`. */
        fun outer(op: String = "p") = if (i > 0 && random.nextInt(3) == 0) "$op${random.nextInt(i)}(); " else ""
        val last = random.nextInt(1, 5)
        val ends = listOf("fail(\"e$i\")", "7", "{ ${outer()}7 }", "{ ${wait()}fail(\"e$i\") }").random(random)
        // Clauses that change a variable take turns, so there is nobody who could be late.
        val state = !moves && random.nextInt(3) > 0
        val count = if (state) "if gone$i { late = late + 1 }; n$i = n$i + 1; val n = n$i; " else "val n = tick($i); "
        val end = if (state) "{ gone$i = true; $ends }" else ends
        val p = when (random.nextInt(8)) {
            0 -> "resume(1)"
            1 -> "{ ${outer()}${wait()}resume(1) }"
            2 -> "{ $count if n == $last { $end } else { resume(1) } }"
            3 -> "{ $count ${wait()}if n == $last { $end } else { val r = resume(1); r } }"
            4 -> "{ $count ${outer()}if n >= $last { $end } else { resume(1) } }"
            5 -> "{ $count if n == $last { $end } else { try { resume(1) } finally { ${outer("f")}() } } }"
            6 -> if (mayWait) {
                waits = true
                "{ $count if n == $last { $end } else { scope { val t = fork { resume(1) }; join(t) } } }".also { moves = true }
            } else "{ $count if n == $last { $end } else { resume(1) + 1 } }"
            // By its row, `resume` can fail with all that the surroundings of the `handle` can.
            else -> "{ $count if n == $last { $end } else { recover({ resume(1) }) { _ -> 6 } } }"
        }
        // It takes turns if the other one does.
        return "p$i() -> $p; f$i() -> " + listOf("resume(1)", "{ ${outer("f")}${wait()}resume(1) }").random(random)
    }

    private fun part(depth: Int): String {
        val i = random.nextInt(layers)
        if (depth == 0) return "p$i()"
        fun inner() = part(depth - 1)
        return when (random.nextInt(19)) {
            // Handlers that what is inside them goes past.
            13 -> "past$i({ ${inner()} })"
            16 -> random.nextInt(3).let { "(recover({ named({ sum(par([1, 2, 3]) { _ -> val r = ${inner()}; if r > $it { fail(\"own\") } else { if r == $it { fail(Other) } else { 1 } } }) }) }) { _: String -> 9 })" }
            17 -> "(recover({ named({ if ${inner()} > ${random.nextInt(3)} { fail(\"own\") } else { 1 } }) }) { _: String -> 9 })"
            18 -> "(recover({ scope { named({ if ${inner()} > 5 { fail(Other) }; fork { fail(\"own\") }; ${inner()} }) } }) { _: String -> 9 })"
            14 -> "caught({ ${inner()} })"
            0, 1 -> "p$i()"
            2, 3 -> "(${inner()} + ${inner()})"
            4 -> "sum(par([1, 2]) { _ -> ${inner()} })"
            5 -> "(if 1 < 2 { Clock.sleep(${random.nextInt(3)}.millis); ${inner()} } else { 0 })"
            6 -> "((match (timeout(${random.nextInt(1, 4)}.millis) { ${inner()} }) { Some(x) -> x; None -> 0 }))"
            7, 8, 9 -> "(if 1 < 2 { begin(); try { ${inner()} } finally { ${if (random.nextBoolean()) "f$i(); " else ""}end() } } else { 0 })"
            10 -> "(scope { val a = fork { ${inner()} }; val b = fork { ${inner()} }; join(a) + join(b) })"
            11 -> "(race([{ ${inner()} }, { ${inner()} }]))"
            12 -> random.nextInt(3).let { "(recover({ recover({ val r = ${inner()}; if r > $it { fail(\"own\") } else { if r == $it { fail(Other) } else { 1 } } }) { _: Other -> 8 } }) { e -> 9 })" }
            else -> "(recover({ if ${inner()} > ${random.nextInt(3)} { fail(\"own\") } else { 1 } }) { e -> 9 })"
        }
    }
}

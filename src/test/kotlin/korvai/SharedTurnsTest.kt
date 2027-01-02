package korvai

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.assertThrows

/** Handlers around each other that change the same `var`: their clauses take turns, as those of one handler do. */
class SharedTurnsTest : KorvaiTest() {
    private val effects = "effect A { a(): Unit }\neffect B { b(): Unit }\neffect D { d(): Unit }"
    private val count = "val x = n; Clock.sleep(1.millis); n = x + 1"

    /** Runs [body], in which there is a `var n`, with many schedules and then live. It has to be [expected] at the end. */
    private fun counts(expected: Int, body: String, more: String = "", row: String = "Fiber, Clock, Actors") = assertEquals(
        "ok\n$expected",
        main(
            """
            forAllSeeds(50) { seed -> Runtime.deterministic(seed).run { val n = once(); assert(n == $expected, n.toString) } }
            println("ok")
            println(once().toString)
            """,
            "$effects\n$more\nfun once(): Int / {$row} = { var n = 0; $body; n }",
        ),
    )

    @Test
    fun `two parts`() = counts(20, "handle { par(upTo(10)) { _ -> a(); b() }; () } with A { a() -> { $count; resume(()) } } with B { b() -> { $count; resume(()) } }", UP_TO)

    @Test
    fun `a clause that only computes, but for long`() = assertEquals(
        "200 of 200",
        main(
            """
            var n = 0
            handle ten({ ten({ a(); b() }) })
              with A { a() -> { val x = n; n = x + slow(2000) - 1999; resume(()) } }
              with B { b() -> { val x = n; n = x + slow(2000) - 1999; resume(()) } }
            println("${'$'}{n} of 200")
            """,
            """
            $effects
            fun slow(n: Int): Int = if n == 0 { 0 } else { 1 + slow(n - 1) }
            fun ten(f: () -> Unit / {A, B, Fiber}): Unit / {A, B, Fiber} = { par([1, 2, 3, 4, 5, 6, 7, 8, 9, 10]) { _ -> f() }; () }
            """,
        ),
    )

    @Test
    fun `clauses that do more after resume`() =
        counts(20, "handle { par(upTo(10)) { _ -> a(); b() }; () } with A { a() -> { $count; val r = resume(()); r } } with B { b() -> { $count; val r = resume(()); r } }", UP_TO)

    @Test
    fun `handlers of two functions, which change it through what they are given`() = counts(
        20, "val f = ({ $count }); withB(f) { withA(f) { par(upTo(10)) { _ -> a(); b() }; () } }",
        """
        $UP_TO
        fun withA[e](f: () -> Unit / e, body: () -> Unit / {A | e}): Unit / e = handle body() with A { a() -> { f(); resume(()) } }
        fun withB[e](f: () -> Unit / e, body: () -> Unit / {B | e}): Unit / e = handle body() with B { b() -> { f(); resume(()) } }
        """,
    )

    /** That one would otherwise be in the middle, and what it asks for would wait for the clause under it. */
    @Test
    fun `one between them that changes nothing`() = counts(
        30, "handle { par(upTo(10)) { _ -> a(); d(); b() }; () } with A { a() -> { $count; resume(()) } } " +
            "with D { d() -> { scope { val t = fork { b() }; join(t) }; val r = resume(()); r } } with B { b() -> { $count; resume(()) } }", UP_TO,
    )

    @Test
    fun `a clause can wait for its own fibers, which use the other handler`() = counts(
        40, "handle { par(upTo(10)) { _ -> a(); b() }; () } with A { a() -> { par([1, 2]) { _ -> d() }; $count; resume(()) } } " +
            "with D { d() -> { scope { val t = fork { b() }; join(t) }; resume(()) } } with B { b() -> { $count; resume(()) } }", UP_TO,
    )

    @Test
    fun `a clause can wait for an actor and a run of its own, which use the other handler`() = counts(
        20, "handle { par(upTo(5)) { _ -> a(); b() }; () } with A { a() -> { " +
            "scope { val w = spawn(\"w\") { work() }; recover({ ask(w, { r -> r }, 60.minutes); () }) { _: AskError -> () } }; Runtime.live.run { b() }; $count; resume(()) } } " +
            "with B { b() -> { $count; resume(()) } }",
        "$UP_TO\nfun work(): Unit / {Actor[Ref[Int]], Actors, B} = { val r = receive(); b(); send(r, 1) }",
    )

    @Test
    fun `a clause can wait for an actor that starts again, which uses the other handler`() = counts(
        12,
        """
        handle { par([1, 2, 3]) { _ -> a(); b() }; () }
          with A { a() -> {
            scope {
              val s = spawn("s") { recover({ supervise(OneForOne(5, 10.seconds), [child(k, { work() })]) }) { _: SupervisorGaveUp -> () } }
              recover({ val c = findChild(s, k, 1.second); send(c, Boom); Clock.sleep(20.millis); ask(c, { r -> Go(r) }, 5.minutes); () }) { _ -> n = n + 1000 }
            }
            $count; resume(()) } }
          with B { b() -> { $count; resume(()) } }
        """,
        """
        type M = Go(r: Ref[Int]) | Boom
        val k: ChildKey[M] = childKey("w")
        fun work(): Unit / {Actor[M], Actors, B, Fail[String]} = match receive() { Go(r) -> { b(); send(r, 1); work() }; Boom -> { b(); fail("boom") } }
        """,
        row = "Fiber, Clock, Actors, Supervision",
    )

    @Test
    fun `a clause can wait for a cluster, which uses the other handler`() = assertEquals(
        "12",
        main(
            """
            var n = 0
            handle { par([1, 2, 3]) { _ -> a(); b() }; () }
              with A { a() -> { Runtime.deterministic(1).cluster(["x", "y"]) { _ -> b() }; $count; resume(()) } }
              with B { b() -> { $count; resume(()) } }
            println(n.toString)
            """,
            effects,
        ),
    )

    /** An entry only has effects of Korvai, but those can be handled too. */
    @Test
    fun `a clause can wait for an actor on another node, which uses the other handler`() = assertEquals(
        "9",
        main(
            """
            var n = 0
            handle { par([1, 2, 3]) { _ -> a(); println("x") }; () }
              with A { a() -> {
                Runtime.deterministic(1).cluster(["x", "y"]) { me -> if me == Node("x") {
                  Clock.sleep(100.millis)
                  recover({ val w = spawnOn(Node("y"), worker, 1); ask(w, { r -> r }, 50.minutes); () }) { _ -> n = n + 1000 }
                } else { Clock.sleep(1.minute) } }
                $count; resume(()) } }
              with Console { println(_) -> { $count; resume(()) }; readLine() -> resume(None) }
            println(n.toString)
            """,
            "$effects\nval worker: Entry[Int, Ref[Int]] = entry { _ -> { val r = receive(); println(\"in\"); send(r, 1) } }",
        ),
    )

    @Test
    fun `a clause that fails or gives up lets the others go on`() = counts(
        22, "handle { scope { val t = fork { par(upTo(10)) { _ -> b() }; () }; handle a() with A { a() -> { $count } }; " +
            "recover({ handle a() with A { a() -> { $count; fail(\"no\") } } }) { _: String -> () }; join(t) }; par(upTo(10)) { _ -> b() }; () } " +
            "with B { b() -> { $count; resume(()) } }", UP_TO,
    )

    /** The same as with the clauses of one handler. */
    @Test
    fun `a clause cannot wait for a fiber of the body that needs the other handler`() {
        for (parts in listOf("with A2 { a2(t) -> { n = n + 1; join(t); resume(()) } } with B { b() -> { n = n + 1; resume(()) } }", "with B { b() -> { n = n + 1; resume(()) } } with A2 { a2(t) -> { n = n + 1; join(t); resume(()) } }")) {
            val e = assertThrows<Panic> {
                main("Runtime.deterministic(1).run { var n = 0; handle { scope { val t = fork { Clock.sleep(5.millis); b() }; a2(t) } } $parts }", "$effects\neffect A2 { a2(t: Task[Unit]): Unit }")
            }
            assertTrue("deadlock" in e.msg, e.msg)
        }
    }

    @Test
    fun `handlers that change different variables do not wait for each other`() = assertEquals(
        "1 1",
        main(
            "var n = 0; var m = 0; handle { scope { val t = fork { Clock.sleep(5.millis); b() }; a2(t) } } with A2 { a2(t) -> { n = n + 1; [1].map { x -> x }; join(t); resume(()) } } " +
                "with B { b() -> { m = m + 1; [1].map { x -> x }; resume(()) } }; var k = 0; [1].forEach { x -> k = k + x }; println(\"${'$'}{n} ${'$'}{m}\")",
            "$effects\neffect A2 { a2(t: Task[Unit]): Unit }",
        ),
    )

    @Test @Tag(RANDOM)
    fun `random handlers that change the same lose nothing`() = forSeeds(60) { seed ->
        val source = program(Random(seed))
        val got = try {
            run(source)
        } catch (e: Throwable) {
            throw AssertionError("seed $seed: $e\n\n$source", e)
        }
        if (got.trim() != "done") throw AssertionError("seed $seed prints\n$got\n\n$source")
    }

    /** The outermost handler is the first. Some change `n`, and any can use those around it, also in fibers of its own. */
    private fun program(random: Random): String {
        val layers = random.nextInt(2, 6)
        val uses = IntArray(layers)
        val clauses = List(layers) { i ->
            val counts = i == 0 || random.nextInt(3) > 0
            if (counts) uses[i]++
            fun outer(): String {
                if (i == 0) return "Clock.sleep(1.millis)"
                val o = random.nextInt(i)
                uses[i] += uses[o]
                return "p$o()"
            }
            fun more() = when (random.nextInt(5)) {
                0 -> outer() + "; "
                1 -> "par([{ ${outer()} }, { ${outer()} }]) { f -> f() }; "
                2 -> "Clock.sleep(${random.nextInt(3)}.millis); "
                else -> ""
            }
            val own = if (counts) "val x = n; Clock.sleep(${random.nextInt(3)}.millis); n = x + 1; " else ""
            "p$i() -> { ${more()}$own${more()}" + when (random.nextInt(3)) { 0 -> "resume(()) }"; 1 -> "val r = resume(()); r }"; else -> "val r = resume(()); ${more()}r }" }
        }
        var total = 0
        val fibers = List(random.nextInt(2, 6)) {
            "{ " + List(random.nextInt(1, 4)) { random.nextInt(layers).let { total += uses[it]; "p$it()" } }.joinToString("; ") + " }"
        }
        val body = clauses.indices.reversed().fold("{ par([${fibers.joinToString()}]) { f -> f() }; () }") { b, i -> "{ handle $b with E$i { ${clauses[i]} } }" }
        return clauses.indices.joinToString("\n") { "effect E$it { p$it(): Unit }" } + """

            fun once(): Int / {Fiber, Clock} = { var n = 0; $body; n }
            fun main() = {
              forAllSeeds(20) { seed -> Runtime.deterministic(seed).run { val n = once(); assert(n == $total, "${'$'}{n} instead of $total") } }
              val n = once()
              println(if n == $total { "done" } else { "${'$'}{n} instead of $total" })
            }
        """.trimIndent()
    }

    private companion object {
        const val UP_TO = "fun upTo(n: Int): List[Int] = if n == 0 { [] } else { upTo(n - 1).append(n) }"
    }
}

package korvai

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.jupiter.api.Tag

/**
 * Random programs in which clauses resume, do so late, in another fiber or not at all, and errors, limits of time and `finally` blocks
 * get in between. A [Model] of what [docs/semantics.md] says has to come to the same.
 */
class ContinuationsTest : KorvaiTest() {
    @Test @Tag(RANDOM)
    fun `resuming, giving up, failing and running out of time do what the model says`() {
        val wrong = mutableListOf<String>()
        forSeeds(300) { seed ->
            val (body, source) = Programs(seed).program()
            val expected = try { Model().run(body) } catch (_: Model.AtTheSameTime) { return@forSeeds }
            val got = try { run(source).trim() } catch (e: CompileErrors) { e.errors.joinToString { it.msg } } catch (e: Throwable) { "$e" }
            if (got != expected) wrong += "seed $seed gives\n${got.lines().joinToString(" ")}\ninstead of\n${expected.lines().joinToString(" ")}\n$source"
        }
        if (wrong.isNotEmpty()) throw AssertionError("${wrong.size} are wrong\n" + wrong.sortedBy { it.length }.take(4).joinToString("\n\n"))
    }

    private val effects = """
        effect O { p(n: Int): Int }
        effect Q { q(n: Int): Int }
        record E(n: Int)
        fun f(n: Int): Int / {Fail[E]} = fail(E(n))
        fun say(n: Int): Int / {Console} = { println(n.toString); n }
        fun orNone(x: Option[Int]): Int = match x { Some(n) -> n; None -> -1 }
    """

    /** What is left by [end], while its `finally` block asks a handler. */
    private class End(val before: String, val end: String, val after: String, val prints: String)

    private val ends = mapOf(
        "fails" to End("recover({", "f(1)", "}) { _: E -> say(9) }", "9 5 2 8 = 9"),
        "is given up" to End("handle {", "q(1)", "} with Q { q(n) -> say(9) }", "9 5 2 8 = 9"),
        "is given up by the same handler" to End("(", "p(0)", ")", "9 5 2 8 = 9"),
        "runs out of time" to End("orNone(timeout(20.millis) {", "Clock.sleep(1.minute); 1", "})", "5 2 8 = -1"),
        "is cancelled by another fiber" to End("recover({ scope { fork { Clock.sleep(20.millis); f(1) };", "Clock.sleep(1.minute); 1", "} }) { _: E -> say(9) }", "5 2 8 9 = 9"),
        "is done" to End("(", "say(1)", ")", "1 5 2 8 = 1"),
    )
    private val clauses = mapOf(
        "resumes last" to "resume(n)", "goes on" to "val r = resume(n); r", "has a limit" to "val r = orNone(timeout(5.minutes) { resume(n) }); r",
        "resumes in a fiber" to "val r = scope { join(fork { resume(n) }) }; r", "waits" to "Clock.sleep(1.millis); val r = resume(n); r", "takes turns" to "k = k + 1; val r = resume(n); r",
    )
    private val asks = mapOf("itself" to "p(7)", "in a fiber" to "scope { join(fork { p(7) }) }", "with a limit" to "orNone(timeout(5.minutes) { p(7) })")

    /** Every way to leave a body, with every kind of clause for its cleanup, and everyone who can ask for that. */
    private fun cleanups(main: (String) -> String) {
        val wrong = mutableListOf<String>()
        for ((why, e) in ends) for ((how, c) in clauses) for ((who, ask) in asks) {
            val clause = "{ ${if (why == "is given up by the same handler") "if n == 0 { say(9) } else { say(2); $c }" else "say(2); $c"} }"
            val body = "${e.before} handle { try { ${e.end} } finally { say(5); $ask; say(8); () } } with O { p(n) -> $clause } ${e.after}"
            val got = run("$effects\nfun body(): Int / {Console, Fiber, Clock} = { ${if (how == "takes turns") "var k = 0; " else ""}$body }\n${main("println(\"= \" + (body()).toString)")}")
            if (got.trim().replace("\n", " ") != e.prints) wrong += "a body that $why, a clause that $how, asked by the block $who: ${got.trim().lines()}"
        }
        if (wrong.isNotEmpty()) throw AssertionError(wrong.joinToString("\n"))
    }

    @Test
    fun `a finally block gets its answers in a deterministic run`() = cleanups { "fun main() = Runtime.deterministic(1).run { $it }" }

    @Test
    fun `a finally block gets its answers on the live runtime`() = cleanups { "fun main() = $it" }

    /** Prints what [body] does, what it comes to and how many seconds that takes. */
    private fun check(expected: String, body: String) = assertEquals(expected, run("""
        $effects
        fun body(): Int / {Console, Fiber, Clock} = $body
        fun main() = Runtime.deterministic(1).run { val a = Clock.now(); println("= ${'$'}{body()}"); println("${'$'}{Clock.now() - a}") }
    """).trim().replace("\n", " "), body)

    @Test
    fun `what is around resume ends the body too`() {
        for ((around, prints) in listOf(
            "orNone(timeout(1.second) { resume(n) })" to "3 = -1 1s",
            "race([{ resume(n) }, { Clock.sleep(1.second); 2 }])" to "3 = 2 1s",
            "scope { val t = fork { resume(n) }; Clock.sleep(1.second); cancel(t); joinOption(t); 4 }" to "3 = 4 1s",
        )) check(prints, "handle { p(1); Clock.sleep(1.hour); say(5) } with O { p(n) -> { val r = $around; say(3); r } }")
    }

    @Test
    fun `a clause for a finally block leaves the next ones as they were`() {
        for (c in listOf(
            "resume(n)", "orNone(timeout(2.hours) { resume(n) })", "handle { resume(n) } with Q { q(n) -> resume(n) }", "scope { join(fork { resume(n) }) }",
        )) check(
            "= -1 1s",
            "orNone(timeout(1.second) { handle { try { 1 } finally { p(7); () }; p(8); 2 } with O { p(n) -> { if n == 8 { Clock.sleep(1.hour); say(3); () }; val r = $c; r } } })",
        )
    }

    @Test
    fun `a limit in the body is one for a clause that resumes last, but not for others`() {
        check("= -1 1s", "handle { orNone(timeout(1.second) { p(1) }) } with O { p(n) -> { Clock.sleep(1.hour); say(3); resume(n) } }")
        check("3 = 1 3600s", "handle { orNone(timeout(1.second) { p(1) }) } with O { p(n) -> { Clock.sleep(1.hour); say(3); val r = resume(n); r } }")
    }

    @Test
    fun `what a clause has given up stays that, also if a limit runs out while it cleans up`() {
        val late = "finally { Clock.sleep(3.seconds); say(5); () }"
        for (body in listOf(
            "try { p(4) } $late",
            "try { scope { join(fork { p(4) }) } } $late",
            "scope { join(fork { try { p(4) } $late }) }",
            "try { scope { fork { p(4) }; Clock.sleep(1.hour); 1 } } $late",
            "try { scope { fork { Clock.sleep(1.millis); p(4) }; 1 } } $late",
        )) {
            val prints = "5 = 4 ${if ("1.millis" in body) "3001ms" else "3s"}"
            fun give(clause: String) = "handle { $body } with O { p(n) -> $clause }"
            check(prints, "orNone(timeout(1.second) { ${give("n")} })")
            check(prints, "scope { val t = fork { ${give("n")} }; Clock.sleep(1.second); cancel(t); orNone(joinOption(t)) }")
            check(prints, "recover({ orNone(timeout(1.second) { ${give("f(n)")} }) }) { e: E -> e.n }")
        }
    }

    // On a real clock, the limit can come at any moment of giving up. Both are right then, but nothing in between.
    @Test
    fun `a clause gives up just as the limit runs out`() {
        val late = "finally { Clock.sleep(1.millis) }"
        val bodies = listOf(
            "try { q(4) } $late", "try { scope { join(fork { q(4) }) } } $late", "scope { join(fork { try { q(4) } $late }) }",
            "try { scope { fork { q(4) }; Clock.sleep(1.hour); 1 } } $late",
        )
        assertEquals("true", run("""
            effect Q { q(n: Int): Int }
            fun spin(end: Instant): Unit / {Clock} = if Clock.now() < end { spin(end) } else { () }
            fun once(kind: Int, i: Int): Option[Int] / {Clock, Fiber} = timeout(5.millis) {
              handle { match kind { ${bodies.withIndex().joinToString("; ") { (i, b) -> "${if (i < bodies.size - 1) i else "_"} -> $b" }} } } with Q {
                q(n) -> { spin(Clock.now() + (3 + i % 5).millis); n }
              }
            }
            fun good(kind: Int, i: Int): Boolean / {Clock, Fiber} = i == 0 || (match once(kind, i) { Some(n) -> n == 4; None -> true }) && good(kind, i - 1)
            fun main() = println([0, 1, 2, 3].map({ kind -> good(kind, 40) }).all({ ok -> ok }).toString)
        """).trim())
    }

    @Test
    fun `what is cut off is not brought back`() =
        check("= -1 3s", "orNone(timeout(1.second) { handle { try { Clock.sleep(1.hour); 1 } finally { Clock.sleep(2.seconds); p(1); () } } with O { p(n) -> 7 } })")

    @Test
    fun `a limit further out stays over, also if the error of a finally block passes other limits`() {
        for (late in listOf("f(5)", "p(5); f(5)", "q(5)")) for (inner in listOf("BODY", "orNone(timeout(5.seconds) { BODY })", "orNone(timeout(5.seconds) { orNone(timeout(4.seconds) { BODY }) })", "scope { orNone(timeout(5.seconds) { BODY }) }")) {
            val body = inner.replace("BODY", "try { Clock.sleep(1.hour); 1 } finally { $late; () }")
            // The handler of `q` fails for the block, and that comes to the same.
            val fails = if (late == "q(5)") "handle { $body } with Q { q(n) -> f(n) }" else body
            // With nothing after it, only the limit itself can tell that it is over.
            for ((before, after) in listOf("" to "", "val r = " to "; say(r)")) for ((case, prints) in listOf("say(9)" to "9 = -1 1s", "{ Clock.sleep(1.millis); e.n }" to "= -1 1001ms")) check(
                prints,
                "handle { orNone(timeout(1.second) { ${before}recover({ $fails }) { e: E -> $case }$after }) } with O { p(n) -> resume(n) }",
            )
        }
    }

    @Test
    fun `a body that waits for a fiber is cut off there, whatever a clause for that fiber gives later`() {
        for (clause in listOf("{ Clock.sleep(3.seconds); 12 }", "{ Clock.sleep(3.seconds); val r = resume(n); r }"))
            for (body in listOf("scope { join(fork { try { 1 } finally { p(1); () } }) }", "scope { fork { try { 1 } finally { p(1); () } }; 5 }"))
                check("= -1 3s", "orNone(timeout(2.seconds) { handle { $body } with O { p(n) -> $clause } })")
        // The block itself is not cut off, so it ends with a result.
        check("= 12 3s", "orNone(timeout(2.seconds) { handle { try { 1 } finally { p(1); () } } with O { p(n) -> { Clock.sleep(3.seconds); 12 } } })")
    }

    @Test
    fun `an error of a finally block counts if only a part was cut off`() {
        fun late(body: String, clause: String) =
            check("9 = 9 3s", "recover({ scope { join(fork { orNone(timeout(1.second) { handle { try { Clock.sleep(3.seconds); 1 } finally { Clock.sleep(2.seconds); $body; () } } with O { p(n) -> $clause } }) }) } }) { _: E -> say(9) }")
        late("if 1 > 2 { p(1) } else { f(1) }", "resume(n)")
        late("p(1)", "f(1)")
        late("p(1)", "try { 1 } finally { f(1); () }")
    }

    @Test
    fun `a limit that runs out during the cleanup is not what has cut off the body`() {
        fun late(body: String, case: String) = "orNone(timeout(4.seconds) { recover({ $body }) { _: E -> { $case; say(9) } } })"
        fun cut(ms: Int, cleanup: String) = "orNone(timeout($ms.millis) { try { Clock.sleep(3.seconds); 1 } finally { $cleanup; () } })"
        // The case is for an error of the block, so nothing cuts it off either. Whether a limit further in was over before makes no difference.
        for (ms in listOf(1000, 9000)) for (fails in listOf("f(5)", "scope { join(fork { f(5) }) }")) {
            val begins = minOf(ms / 1000, 3)
            check("9 = 9 ${begins + 5}s", late(cut(ms, fails), "Clock.sleep(5.seconds)"))
            check("9 = 9 ${begins + 5}s", late(cut(ms, "Clock.sleep(5.seconds); $fails"), "()"))
        }
        // What the outer one has cut off itself stays that.
        check("9 = -1 9s", late("try { Clock.sleep(9.seconds); 1 } finally { f(5); () }", "Clock.sleep(5.seconds)"))
        // A clause resumes the body with a handler around it, for which the first clause of the cleanup gives up the rest.
        check("= -1 1s", "handle { orNone(timeout(1.second) { handle { try { Clock.sleep(2.seconds); 1 } finally { try { p(1) } finally { q(3); () }; () } } with O { p(n) -> handle { resume(n) } with Q { q(n) -> 7 } } }) } with Q { q(n) -> n }")
    }

    @Test
    fun `what a clause fails with in time counts, also if a fiber has asked and cleans up for longer`() {
        for (body in listOf("try { q(1) } finally { Clock.sleep(2.seconds) }", "scope { join(fork { try { q(1) } finally { Clock.sleep(2.seconds) } }) }"))
            check("9 = 9 2s", "recover({ scope { join(fork { orNone(timeout(1.second) { handle { $body } with Q { q(n) -> f(n) } }) }) } }) { _: E -> say(9) }")
    }

    @Test
    fun `a clause that a limit has cut off stays that, also if the cleanup of its body ends another handler`() = check(
        "70 = -1 2500ms",
        "handle { orNone(timeout(2500.millis) { handle { try { try { 1 } finally { p(1); () }; p(2) } finally { q(4); () } } with O { p(n) -> handle { Clock.sleep(2.seconds); resume(n) } with Q { q(n) -> say(70) } } }) } with Q { q(n) -> n }",
    )

    @Test
    fun `a limit cuts off a clause, also if one for a finally block has resumed the body before`() {
        for (first in listOf("p(1)", "try { 1 } finally { p(1); () }"))
            check("1 2 = -1 2500ms", "orNone(timeout(2500.millis) { handle { $first; p(2) } with O { p(n) -> { Clock.sleep(1.second); val r = resume(say(n)); Clock.sleep(1.second); r } } })")
    }

    @Test
    fun `a fiber that ends for a reason further out says so, also if a limit around it is over by then`() {
        // The body goes on in the fiber, and its second block ends after the limit there. What is after that limit has nothing to go on with.
        fun resumed(ms: Int) = "orNone(timeout($ms.millis) { scope { join(fork { resume(n) }) } })"
        for (ms in listOf(2000, 9000)) {
            check("7 = 9 3s", "recover({ handle { try { q(1) } finally { p(7); Clock.sleep(3.seconds); () } } with O { p(n) -> { say(n); val r = ${resumed(ms)}; say(5); r } } with Q { q(n) -> f(n) } }) { _: E -> 9 }")
            check("7 = 9 3s", "recover({ handle { handle { try { q(1) } finally { p(7); Clock.sleep(3.seconds); () } } with O { p(n) -> { say(n); val r = ${resumed(ms)}; say(5); r } } } with Q { q(n) -> n + 8 } }) { _: E -> 1 }")
        }
        // Two clauses with a limit, and the one further out ends the other one.
        check("3 = 3 4s", "handle { try { try { p(9) } finally { p(4); () } } finally { Clock.sleep(2.seconds) } } with O { p(n) -> { orNone(timeout(2500.millis) { scope { join(fork { Clock.sleep(1.second); resume(1) }) } }); say(3) }; return n -> say(6) }")
    }

    @Test
    fun `the first error counts, also if the same handler gives up again during the cleanup`() {
        for (first in listOf("q(6)", "f(6)")) for (second in listOf("q(1)", "f(1)")) for (body in listOf(
            "try { $first } finally { p(7); $second; () }", "try { try { $first } finally { p(7); () } } finally { $second; () }",
        )) {
            fun at(resume: String) = "recover({ handle { handle { $body } with Q { q(n) -> f(n) } } with O { p(n) -> { say(n); $resume } } }) { e: E -> say(e.n) }"
            // In a fiber of its own the second one goes no further than that. Else the case runs for it too, but what it gives is dropped.
            check("6 7 = 6 0s", at("scope { join(fork { resume(n) }) }"))
            check("6 7 1 = 6 0s", at("resume(n)"))
        }
    }

    @Test
    fun `the first error counts, also if a clause for the cleanup fails`() {
        for (clause in listOf("fail(\"second\")", "{ val r = resume(fail(\"second\")); r }")) assertEquals("the first", run("""
            effect O { p(n: Int): Int }
            record First(n: Int)
            fun body(): Int / {Fiber, Fail[First | String]} = scope { join(fork { handle { try { fail(First(1)) } finally { p(1); () } } with O { p(n) -> $clause } }) }
            fun main() = Runtime.deterministic(1).run { println(recover({ body(); "none" }) { _: First -> "the first"; s: String -> s }) }
        """).trim())
    }

    @Test
    fun `the first error counts, also if the clause was for another fiber`() {
        val late = "finally { fail(\"late\"); () }"
        val waits = "Clock.sleep(1.hour); 1"
        for (clause in listOf("fail(First(1))", "{ fail(First(1)); resume(n) }", "{ val r = resume(fail(First(1))); r }")) for (body in listOf(
            "try { p(1) } $late",
            "scope { fork { try { p(1) } $late }; $waits }",
            "scope { fork { p(1) }; try { $waits } $late }",
            "scope { fork { try { p(1) } $late }; try { $waits } $late }",
            "scope { fork { p(1) }; fork { try { $waits } $late }; $waits }",
        )) assertEquals("the first", run("""
            effect O { p(n: Int): Int }
            record First(n: Int)
            fun body(): Int / {Fiber, Clock, Fail[First | String]} = scope { join(fork { handle { $body } with O { p(n) -> $clause } }) }
            fun main() = Runtime.deterministic(1).run { println(recover({ body(); "none" }) { _: First -> "the first"; s: String -> s }) }
        """).trim(), "$body with $clause")
    }
}

private sealed class Do {
    /** Prints a number, and gives it. */
    class Say(val n: Int) : Do()
    /** What the clause or case got. */
    data object Given : Do()
    class Both(val a: Do, val b: Do) : Do()
    class Sum(val a: Do, val b: Do) : Do()
    class Perform(val effect: Int, val n: Int) : Do()
    class Fail(val type: Int, val n: Int) : Do()
    class Resume(val n: Do) : Do()
    class Try(val body: Do, val cleanup: Do) : Do()
    class Handle(val effect: Int, val body: Do, val clause: Do, val result: Do?) : Do() {
        /** The clause does nothing after `resume`. Then it runs where the operation is, and limits around that count for it. */
        val isDirect = clause.endsInResume()
    }
    /** With [isNamed] it is in a function whose handlers are for all types and an effect, and that names only [type] in the type of the body. */
    class Recover(val type: Int, val body: Do, val case: Do, val isNamed: Boolean = false) : Do()
    class Sleep(val ms: Int) : Do()
    class Timeout(val ms: Int, val body: Do) : Do()
    /** In a fiber of its own, that is waited for. */
    class Forked(val body: Do) : Do()

    fun endsInResume(): Boolean = when (this) { is Resume -> true; is Both -> b.endsInResume(); else -> false }
}

private const val EFFECTS = 3
private const val TYPES = 2

private class Programs(private val seed: Int) {
    private val random = Random(seed)
    private var said = 0

    fun program(): Pair<Do, String> {
        var body = part(5, false)
        for (t in 0 until TYPES) body = Do.Recover(t, body, Do.Say(900 + t))
        for (e in 0 until EFFECTS) body = Do.Handle(e, body, Do.Resume(Do.Given), null)
        return body to """
            ${(0 until EFFECTS).joinToString("\n") { "effect O$it { p$it(n: Int): Int }" }}
            ${(0 until TYPES).joinToString("\n") { "record E$it(n: Int)\nfun f$it(n: Int): Int / {Fail[E$it]} = if n < 0 { 0 } else { fail(E$it(n)) }" }}
            ${(0 until TYPES).joinToString("\n") { t ->
                // It never performs its own operation: that would notice a limit before the body begins.
                val (o, e) = (t + 1) % TYPES to t % EFFECTS
                "fun named$t[e](f: () -> Int / {Fail[E$t] | e}, or: (Int) -> Int / e): Int / e =\n  handle { if f$o(0 - 1) > 0 { p$e(0); () }; f() } with x: E$t -> or(x.n) with _: E$o -> 7777 with O$e { p$e(_) -> resume(8888) }"
            }}
            fun say(n: Int): Int / {Console} = { println(n.toString); n }
            fun sleep(n: Int): Int / {Clock} = { Clock.sleep(n.millis); 0 }
            fun second(a: Int, b: Int): Int = b
            fun orNone(x: Option[Int]): Int = match x { Some(n) -> n; None -> -1 }
            fun main() = Runtime.deterministic($seed).run { println("= " + (${show(body)}).toString) }
        """.trimIndent()
    }

    private fun say() = Do.Say(++said)

    /** [resumes] if this is where a clause can do that. It does so once at most. */
    private fun part(depth: Int, resumes: Boolean): Do {
        fun part(r: Boolean = false) = part(depth - 1, r)
        if (depth == 0) return if (resumes) resume() else leaf()
        return when (random.nextInt(18)) {
            0, 1 -> Do.Both(part(), part(resumes))
            2 -> Do.Both(part(resumes), part())
            3 -> Do.Sum(part(resumes), part())
            // Not `resume` in the block itself: nothing says what a body does that is resumed while all around it ends.
            4, 5, 6, 7 -> Do.Try(part(resumes), part())
            8, 9, 10, 11 -> Do.Handle(random.nextInt(EFFECTS), part(resumes), clause(depth - 1), if (random.nextInt(3) == 0) Do.Both(say(), Do.Sum(Do.Given, leaf())) else null)
            12, 13 -> Do.Recover(random.nextInt(TYPES), part(resumes), Do.Both(say(), if (random.nextBoolean()) Do.Given else part()), random.nextBoolean())
            14, 15 -> Do.Timeout(1000 * random.nextInt(4) + random.nextInt(1, 1000), part(resumes))
            16 -> Do.Forked(part(resumes))
            else -> if (resumes) resume() else leaf()
        }
    }

    private fun clause(depth: Int) = when (random.nextInt(6)) {
        0 -> Do.Both(say(), Do.Given)
        1 -> part(minOf(depth, 2), false)
        2 -> Do.Resume(Do.Given)
        else -> Do.Both(say(), part(minOf(depth, 3), true))
    }

    private fun resume() = when (random.nextInt(4)) {
        0 -> Do.Resume(Do.Given)
        1 -> Do.Resume(Do.Both(say(), Do.Given))
        2 -> Do.Sum(Do.Resume(Do.Given), say())
        else -> Do.Both(Do.Resume(leaf()), say())
    }

    private fun leaf(): Do = when (random.nextInt(9)) {
        0, 1 -> say()
        2, 3, 4 -> Do.Perform(random.nextInt(EFFECTS), random.nextInt(10))
        5 -> Do.Fail(random.nextInt(TYPES), random.nextInt(10))
        else -> Do.Both(Do.Sleep(1000 * random.nextInt(1, 4)), say())
    }

    /** So that `resume` is the last thing for the compiler too. An argument is not. */
    private fun steps(d: Do): String = if (d is Do.Both) "{ ${show(d.a)}; ${steps(d.b).removeSurrounding("{ ", " }")} }" else show(d)

    private fun show(d: Do): String = when (d) {
        is Do.Say -> "say(${d.n})"
        Do.Given -> "n"
        is Do.Both -> "second(${show(d.a)}, ${show(d.b)})"
        is Do.Sum -> "(${show(d.a)} + ${show(d.b)})"
        is Do.Perform -> "p${d.effect}(${d.n})"
        is Do.Fail -> "f${d.type}(${d.n})"
        is Do.Resume -> "resume(${show(d.n)})"
        is Do.Try -> "(try { ${show(d.body)} } finally { ${show(d.cleanup)}; () })"
        is Do.Handle -> "(handle { ${show(d.body)} } with O${d.effect} { p${d.effect}(n) -> ${if (d.isDirect) steps(d.clause) else show(d.clause)}${d.result?.let { "; return n -> ${show(it)}" } ?: ""} })"
        // A case has to be for something that can happen.
        is Do.Recover -> if (d.isNamed) "named${d.type}({ ${show(d.body)} }, { n -> ${show(d.case)} })" else "recover({ f${d.type}(0 - 1); ${show(d.body)} }) { x: E${d.type} -> { val n = x.n; ${show(d.case)} } }"
        is Do.Sleep -> "sleep(${d.ms})"
        is Do.Timeout -> "orNone(timeout(${d.ms}.millis) { ${show(d.body)} })"
        is Do.Forked -> "scope { join(fork { ${show(d.body)} }) }"
    }
}

/** Runs one step after another. What is still to do is a list of [Frame]s and not the stack of the JVM, so that `resume` can put some back. */
private class Model {
    /** Two limits have run out at the same moment, and nothing says which one is first. */
    class AtTheSameTime : Exception()

    private class Given(val n: Int, val body: Body?)

    /** What a clause can go on with: all from the operation up to and with its handler. */
    private class Body(val frames: List<Frame>) { var isUsed = false }

    private sealed class Frame {
        class Then(val next: Do, val given: Given?) : Frame()
        class Add(val b: Do, val given: Given?) : Frame()
        class Plus(val a: Int) : Frame()
        class Resuming(val body: Body) : Frame()
        class Cleanup(val block: Do, val given: Given?) : Frame()
        /** Below a `finally` block. Nothing outside cancels that. */
        sealed class Cleaning : Frame()
        class Cleaned(val value: Int) : Cleaning()
        class Leaving(val why: Exit, /** All that this ends. */ val ended: List<Frame>) : Cleaning()
        class Handler(val of: Do.Handle, val given: Given?) : Frame()
        /** Below the `return` clause of a handler, which belongs to the body. */
        class Result(val handler: Handler) : Frame()
        class Recover(val of: Do.Recover, val given: Given?) : Frame()
        class Limit(val at: Int) : Frame()
        class Fiber : Frame()
        /** Below a clause, or a case. */
        class Clause(val body: Body, /** For something in a `finally` block, so nothing cancels it either. */ val isMasked: Boolean) : Frame()
    }

    /** Why [to] ends, with [value]. If that is a fiber, it is since it has failed. */
    private class Exit(val to: Frame, val value: Int, val type: Int = -1)

    private val out = StringBuilder()
    private var now = 0
    /** The innermost is last. */
    private val stack = ArrayList<Frame>()

    fun run(d: Do): String {
        out.append("= ${value(d)}")
        return out.toString()
    }

    private fun value(start: Do): Int {
        var next: () -> Any = { eval(start, null) }
        while (true) {
            @Suppress("UNCHECKED_CAST")
            when (val r = next()) {
                is Int -> if (stack.isEmpty()) return r else next = { give(stack.removeLast(), r) }
                else -> next = r as () -> Any
            }
        }
    }

    private fun then(f: () -> Any): Any = f

    private fun eval(d: Do, g: Given?): Any = when (d) {
        is Do.Say -> noticing { out.append("${d.n}\n"); d.n }
        Do.Given -> g!!.n
        is Do.Both -> { stack += Frame.Then(d.b, g); then { eval(d.a, g) } }
        is Do.Sum -> { stack += Frame.Add(d.b, g); then { eval(d.a, g) } }
        is Do.Perform -> noticing { ask(stack.indexOfLast { it is Frame.Handler && it.of.effect == d.effect }, d.n) }
        is Do.Fail -> noticing { fail(d.type, d.n) }
        is Do.Resume -> { stack += Frame.Resuming(g!!.body!!); then { eval(d.n, g) } }
        is Do.Try -> { stack += Frame.Cleanup(d.cleanup, g); then { eval(d.body, g) } }
        is Do.Handle -> { stack += Frame.Handler(d, g); then { eval(d.body, g) } }
        is Do.Recover -> { stack += Frame.Recover(d, g); then { eval(d.body, g) } }
        is Do.Timeout -> noticing { stack += Frame.Limit(now + d.ms); then { eval(d.body, g) } }
        is Do.Forked -> noticing { stack += Frame.Fiber(); then { eval(d.body, g) } }
        is Do.Sleep -> noticing {
            val limit = limits().minByOrNull { it.at }
            if (limit != null && limit.at < now + d.ms) {
                // Also one that cannot end this, as it is noticed right after.
                if (limit.at > now && everywhere().any { it is Frame.Limit && it !== limit && it.at == limit.at }) throw AtTheSameTime()
                now = limit.at
                leave(Exit(limit, -1))
            } else { now += d.ms; 0 }
        }
    }

    /** [v] is what the code above [f] came to. */
    private fun give(f: Frame, v: Int): Any = when (f) {
        is Frame.Then -> then { eval(f.next, f.given) }
        is Frame.Add -> { stack += Frame.Plus(v); then { eval(f.b, f.given) } }
        is Frame.Plus -> f.a + v
        is Frame.Resuming -> { check(!f.body.isUsed); f.body.isUsed = true; stack += f.body.frames; v }
        is Frame.Cleanup -> { stack += Frame.Cleaned(v); then { eval(f.block, f.given) } }
        is Frame.Cleaned -> f.value
        is Frame.Leaving -> leave(here(f))
        is Frame.Handler -> f.of.result?.let { r -> stack += Frame.Result(f); then { eval(r, Given(v, f.given?.body)) } } ?: v
        is Frame.Recover, is Frame.Result -> v
        // The end of a `timeout` and a `join` notice it too if something around them is over.
        is Frame.Limit, is Frame.Fiber -> noticing { v }
        // It did not resume. So the `handle` is over, and its body has to clean up.
        is Frame.Clause -> if (f.body.isUsed) v else {
            // While a clause for a `finally` block in another fiber ran, the body has waited for that fiber. So the time can have run out there.
            val waits = f.body.frames.indexOfFirst { it is Frame.Fiber }.let { i -> i >= 0 && f.body.frames.subList(0, i).none { it is Frame.Cleaning } }
            val limit = if (waits) limits().lastOrNull { it.at <= now } else null
            f.body.isUsed = true
            stack += f.body.frames
            leave(if (limit != null) Exit(limit, -1) else Exit(f.body.frames[0], v))
        }
    }

    /** Runs the clause of the handler at [i], for what is above that. */
    private fun ask(i: Int, n: Int): Any {
        val isMasked = isMasked(i)
        val body = Body(stack.drain(i))
        stack += Frame.Clause(body, isMasked)
        val h = body.frames[0]
        return then { if (h is Frame.Handler) eval(h.of.clause, Given(n, body)) else eval((h as Frame.Recover).of.case, Given(n, h.given?.body)) }
    }

    private fun fail(type: Int, n: Int): Any {
        val i = stack.indexOfLast { it is Frame.Recover && it.of.type == type }
        // A fiber that fails ends first, and then its scope fails.
        val fiber = stack.indexOfLast { it is Frame.Fiber }
        return if (fiber > i) leave(Exit(stack[fiber], n, type)) else ask(i, n)
    }

    private fun leave(why: Exit): Any {
        while (true) {
            when (val f = stack.removeLast()) {
                why.to -> return when {
                    why.type >= 0 -> noticing { fail(why.type, why.value) }
                    // The same as at the end of one that has not run out.
                    f is Frame.Limit -> noticing { why.value }
                    else -> why.value
                }
                is Frame.Cleanup -> { stack += Frame.Leaving(why, stack.toList()); return then { eval(f.block, f.given) } }
                is Frame.Clause -> if (!f.body.isUsed) { f.body.isUsed = true; stack += f.body.frames }
                // The block itself is left. What was the reason for that block counts, unless this goes further.
                is Frame.Leaving -> here(f).let { first -> if (isIn(first.to, why.to)) return leave(first) }
                else -> {}
            }
        }
    }

    /** An error ends the fiber that it is in now. That is another one if a clause for the `finally` block has resumed that in one. */
    private fun here(f: Frame.Leaving): Exit {
        val why = f.why
        if (why.type < 0) return why
        val new = stack.drop(stack.indexOf(why.to) + 1).lastOrNull { it is Frame.Fiber && it !in f.ended }
        return if (new == null) why else Exit(new, why.value, why.type)
    }

    /** Whether [to] is what [other] is, or in it. */
    private fun isIn(other: Frame, to: Frame): Boolean {
        val all = visible()
        return all.indexOf(to) <= all.indexOf(other)
    }

    /** All around here, the innermost first. The body of a clause that has not resumed yet is around that clause. */
    private fun visible(): List<Frame> {
        val all = ArrayList<Frame>()
        fun add(frames: List<Frame>) {
            for (f in frames.asReversed()) { all += f; if (f is Frame.Clause && !f.body.isUsed) add(f.body.frames) }
        }
        add(stack)
        return all
    }

    /** All that is still to do, also what a clause has not resumed yet. */
    private fun everywhere(): List<Frame> {
        fun all(frames: List<Frame>): List<Frame> = frames.flatMap { f -> if (f is Frame.Clause && !f.body.isUsed) all(f.body.frames) + f else listOf(f) }
        return all(stack)
    }

    /** Those that can end what runs now. */
    private fun limits(): List<Frame.Limit> {
        val all = ArrayList<Frame.Limit>()
        var done = false
        val passed = HashSet<Frame>()
        fun look(frames: List<Frame>) {
            for (f in frames.asReversed()) {
                if (done) return
                passed += if (f is Frame.Result) f.handler else f
                when (f) {
                    is Frame.Cleaning -> done = true
                    is Frame.Limit -> all += f
                    is Frame.Clause -> {
                        val h = f.body.frames[0]
                        if (!f.body.isUsed && h is Frame.Handler && h.of.isDirect) look(f.body.frames)
                        // The body is where its `handle` is, whoever has resumed it.
                        else if (f.isMasked && h !in passed) done = true
                        // So is a clause.
                        passed += h
                    }
                    else -> {}
                }
            }
        }
        look(stack)
        return all
    }

    /** Whether something at the top is in a `finally` block of what is above [i]. */
    private fun isMasked(i: Int): Boolean {
        val passed = HashSet<Frame>()
        for (f in stack.subList(i, stack.size).asReversed()) {
            passed += if (f is Frame.Result) f.handler else f
            // As in [limits], a clause is still there when it has resumed the body, which is where its `handle` is.
            if (f is Frame.Cleaning || f is Frame.Clause && f.isMasked && f.body.frames[0] !in passed) return true
            if (f is Frame.Clause) passed += f.body.frames[0]
        }
        return false
    }

    /** An operation, unless the time is up already. */
    private fun noticing(f: () -> Any): Any = limits().lastOrNull { it.at <= now }?.let { leave(Exit(it, -1)) } ?: f()

    private fun <T> ArrayList<T>.drain(from: Int): List<T> = subList(from, size).let { s -> s.toList().also { s.clear() } }
}

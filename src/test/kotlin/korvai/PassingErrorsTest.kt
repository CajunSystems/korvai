package korvai

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.time.Duration
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively

/**
 * Runs random programs whose errors pass each `recover` that has no case for them. A model of the program knows all that it prints and in
 * which order: first the case, then the `finally` blocks that the error has left, from the inside to the outside.
 */
class PassingErrorsTest : KorvaiTest() {
    @Test
    fun `an error gets to the innermost case that takes it`() {
        val first = Integer.getInteger("korvai.first", 0)
        var passed = 0
        var past = 0
        for (seed in first until first + Integer.getInteger("korvai.programs", 300)) {
            val model = Model(Random(seed))
            val functions = List(3) { model.start(4) }
            val source = model.prefix + model.own.joinToString("") + functions.mapIndexed { i, f -> "fun p$i() = { ${f.text} }\n" }.joinToString("") +
                functions.mapIndexed { i, f -> "  println(${model.all(i, f.errors)}.toString)\n" }.joinToString("", "fun main() = {\n", "}\n")
            val expected = functions.joinToString("") { f ->
                model.out.clear()
                val end = Handler(f.errors, null) { e, _ -> model.show(e) }
                val v = try { f.run(end) } catch (e: Jump) { e.value }
                model.out.joinToString("") { "$it\n" } + "$v\n"
            }
            val bytes = ByteArrayOutputStream()
            val out = PrintStream(bytes, true)
            try {
                val module = Korvai.load("test.krv", source)
                assertTimeoutPreemptively(Duration.ofSeconds(20)) { program(module, Host(out, out)).runMain() }
            } catch (e: CompileErrors) {
                throw AssertionError("seed $seed: ${e.errors.map { "${it.pos}: ${it.msg}" }}\n$source")
            } catch (e: Throwable) {
                out.println(e.toString())
            }
            if (bytes.toString() != expected) throw AssertionError("seed $seed prints\n$bytes\ninstead of\n$expected\n$source")
            passed += model.passed
            past += model.past
        }
        println("errors that passed a recover: $passed, and of a callback: $past")
    }

    private val two = "record A(n: Int)\ntype B = B\nfun a(): Int / {Fail[A]} = fail(A(4))\nfun b(): Int / {Fail[B]} = fail(B)"

    @Test
    fun `each way to call recover`() {
        assertEquals("5", main("println({ a() }.recover({ x: A -> x.n + 1 }).toString)", two))
        assertEquals("5", main("println({ a() }.recover(onErr = { x: A -> x.n + 1 }).toString)", two))
        assertEquals("5", main("println(recover(onErr = { x: A -> x.n + 1 }, body = { recover({ a() + b() }) { _: B -> 0 } }).toString)", two))
        assertEquals("5", main("val h = { x: A -> x.n + 1 }; println(recover({ a() }, h).toString)", two))
        assertEquals("done", main("println(count(100000))", "$two\nfun count(n: Int): String = recover({ if n == 0 { \"done\" } else { a().toString } }) { _: A -> count(n - 1) }"))
    }

    /** What gets all of the errors of a function that is passed to it, whatever types those have. */
    @Test
    fun `functions that take all errors`() {
        val decls = """
            $two
            record C(s: String)
            fun ab(n: Int): Int / {Fail[A | B]} = if n > 0 { fail(A(n)) } else { b() }
            fun retry[E, e](n: Int, g: () -> Int / {Fail[E] | e}): Int / {Fail[E] | e} = recover({ g() }) { x -> if n > 0 { retry(n - 1, g) } else { fail(x) } }
            fun orElse[E, e](g: () -> Int / {Fail[E] | e}, h: (E) -> Int / e): Int / e = recover(g, h)
            fun code(g: () -> Int / {Fail[A | B], Fiber, Clock, Console}): Unit / {Fiber, Clock, Console} = println(recover({ g() }) {
              x: A -> x.n
              _: B -> -1
            }.toString)
        """.trimIndent()
        for ((n, expected) in listOf(3 to "3", 0 to "-1")) {
            for (use in listOf("ab($n)", "retry(2, { ab($n) })", "scope { fork { ab($n) }; 1 }", "race([{ ab($n) }, { Clock.sleep(1.minute); b() }])", "par([$n]) { n -> ab(n) }.size",
                "timeout(1.minute) { ab($n) }; 7", "scope { join(fork { retry(1, { race([{ ab($n) }]) }) }) }"))
                assertEquals(expected, main("code({ $use })", decls), use)
            assertEquals(expected, main("println(orElse({ ab($n) }) {\n x: A -> x.n\n _: B -> -1\n}.toString)", decls))
            assertEquals("m$expected", main("println(recover({ mapFail({ ab($n) }) {\n x: A -> C(\"m\${x.n}\")\n _ -> C(\"m-1\")\n}.toString }) { x: C -> x.s })", decls))
        }
        // The child is started again after a B, and not after an A.
        val child = "child(childKey(\"c\"), { println(\"start\"); ab(%d); () }, decide = {\n _: A -> Escalate\n _: B -> Restart\n})"
        fun supervised(n: Int) = main("scope { recover({ supervise(OneForOne(2, 10.seconds), [${child.format(n)}]) }) { _: SupervisorGaveUp -> println(\"over\") } }", decls)
        assertEquals("start\nover", supervised(3))
        assertEquals("start\nstart\nstart\nover", supervised(0))
    }

    /** A failure goes to the scope, so it passes what is in between, unless that has a case for it. */
    @Test
    fun `an error of a fiber`() {
        val start = "$two\nfun start(): Unit / {Fiber, Fail[A]} = { fork { a() }; () }"
        assertEquals("scope 4", main("recover({ scope { recover({ start(); Clock.sleep(1.minute); b() }) { _: B -> 0 } }; () }) { x: A -> println(\"scope \${x.n}\") }", start))
        val msg = panic("recover({ scope { recover({ start(); Clock.sleep(1.minute); b() }) { _: A -> 0 } }; () }) { _: B -> () }", start)
        assertEquals("a forked fiber failed inside a handler for Fail that is inside its scope: uncaught failure: A(4)", msg)
    }

    // ---- What is around some code, from the inside to the outside ----

    private class Error(val type: Int, val n: Int)
    private sealed class Around { abstract val next: Around? }
    private class Handler(val takes: Set<Int>, override val next: Around?, val run: (Error, Around?) -> Int) : Around()
    private class Finally(override val next: Around?, val run: (Around?) -> Unit) : Around()
    /** The edge of a fiber, which has to end before its failure goes on. */
    private class Edge(override val next: Around?) : Around()

    /** The `recover` [to] has a result. */
    private class Jump(val to: Handler, val value: Int) : Exception()
    /** With [to], the error still has to go past the handlers up to there. */
    private class Ended(val edge: Edge, val error: Error, val to: Around?) : Exception()

    /** A callback runs in here. Its errors that are not [named] go past the handlers up to [to], which is what is around the function that it was passed to. */
    private class Past(val named: Set<Int>, val to: Around?, override val next: Around?) : Around()

    private class Code(val text: String, val errors: Set<Int>, val run: (Around?) -> Int)

    private class Model(val r: Random) {
        val out = ArrayList<String>()
        var passed = 0
        var past = 0
        private var lines = 0

        /** Functions that take a callback. */
        val own = ArrayList<String>()

        /** The callback of the function that is being made, if it has one. */
        private var callback: Code? = null

        private val types = listOf("E0", "E1", "G[Int]", "String", "Int", "Invalid[V]", "Invalid[List[V]]", "Invalid[Date]")

        /** Those that a case for `Invalid[Any]` takes. */
        private val invalid = setOf(5, 6, 7)
        private val made = listOf("D0(n)", "D1(n)", "G(n)", "\"123456789\".substring(0, n)", "n", "V(n)", "\"[1000, \${n}]\".parseJson[List[V]]", "Date(2026, 1, 100 + n)")
        private val shown = listOf("match x { C0 -> 0; D0(n) -> n }", "match x { C1 -> 0; D1(n) -> n }", "match x { G(n) -> n }", "x.size", "x", "low(x.errors[Low])", "low(x.errors[Low])", "day(x.message)")

        val prefix = buildString {
            append("type E0 = C0 | D0(n: Int)\ntype E1 = C1 | D1(n: Int)\ntype G[A] = G(value: A)\neffect Op { op(): Int }\n")
            append("type Low = Low(n: Int)\nvalue V(n: Int) where n > 100 else Low(n)\nfun low(all: List[Low]): Int = match all { [Low(n)] -> n; _ -> 0 }\n")
            append("fun day(s: String): Int = match [1, 2, 3, 4, 5, 6, 7, 8, 9].filter({ n -> s.contains(\"2026-1-10\${n}\") }) { [n] -> n; _ -> 0 }\n")
            append("fun say(s: String): Int / {Console} = { println(s); 0 }\n")
            append("fun nap(): Int / {Clock} = { Clock.sleep(1.millis); 1 }\n")
            append("fun apply[e](g: () -> Int / e): Int / e = g()\n")
            for (i in types.indices) {
                append("fun f$i(n: Int): Int / {Fail[${types[i]}]} = ${if (i in invalid) "{ ${made[i]}; 0 }" else "fail(${made[i]})"}\n")
                append("fun over$i[e](g: () -> Int / e): Int / {Console | e} = recover({ g() + f$i(8) }) { x: ${types[i]} -> say(\"over \${${shown[i]}}\") }\n")
                append("fun all$i[e](g: () -> Int / e): Int / {Console | e} = recover({ g() + f$i(8) }) { _ -> say(\"all\") }\n")
            }
        }

        fun show(e: Error) = 1000 * e.type + e.n

        /** What fails with [errors] and has a case for each. */
        fun all(function: Int, errors: Set<Int>) =
            if (errors.isEmpty()) "p$function()" else "recover({ p$function() }) { ${errors.joinToString("\n") { "x: ${types[it]} -> ${1000 * it} + (${shown[it]})" }} }"

        private fun fail(e: Error, at: Around?, upTo: Around? = null): Nothing {
            val left = ArrayList<Finally>()
            var a = at
            var to = upTo
            while (true) {
                if (a === to) to = null
                when (a) {
                    is Past -> if (to == null && e.type !in a.named) to = a.to
                    is Finally -> left += a
                    is Edge -> {
                        left.forEach { it.run(it.next) }
                        throw Ended(a, e, to)
                    }
                    is Handler -> if (to != null) past++ else if (e.type in a.takes) break else passed++
                    null -> error("nothing takes it")
                }
                a = a.next
            }
            // What the case does not end with an error of its own leaves the `finally` blocks for then.
            val v = a.run(e, left.foldRight(a.next) { f, next -> Finally(next) { _ -> f.run(f.next) } })
            left.forEach { it.run(it.next) }
            throw Jump(a, v)
        }

        private fun recovering(h: Handler, body: (Around?) -> Int): Int = try { body(h) } catch (e: Jump) { if (e.to === h) e.value else throw e }

        private fun say(): Code = "${lines++}".let { s -> Code("say(\"$s\")", emptySet()) { out += s; 0 } }

        private fun part(depth: Int): Code = when (r.nextInt(if (depth == 0) if (callback == null) 5 else 7 else 24)) {
            0 -> say()
            1 -> Code("nap()", emptySet()) { 1 }
            2, 3, 4 -> { val t = r.nextInt(types.size); val n = r.nextInt(1, 9); Code("f$t($n)", setOf(t)) { fail(Error(t, n), it) } }
            5, 6 -> callback ?: if (depth == 0) say() else recover(depth)
            7, 8 -> recover(depth)
            20, 21 -> parts(depth)
            22 -> if (callback == null) own(depth) else parts(depth)
            9, 10 -> { val b = body(depth - 1); val c = quiet(); Code("try { ${b.text} } finally { ${c.text}; () }", b.errors) { a -> b.run(Finally(a) { c.run(it) }).also { c.run(a) } } }
            11 -> body(depth - 1).let { b -> Code("apply({ ${b.text} })", b.errors, b.run) }
            12 -> over(depth)
            13 -> { val a = body(depth - 1); val b = body(depth - 1); val first = r.nextBoolean(); Code("(if ${if (first) "1 < 2" else "2 < 1"} { ${a.text} } else { ${b.text} })", a.errors + b.errors) { (if (first) a else b).run(it) } }
            14 -> body(depth - 1).let { b -> Code("scope { ${b.text} }", b.errors, b.run) }
            15 -> body(depth - 1).let { b -> Code("race([{ ${b.text} }, { Clock.sleep(1.minute); 5 }])", b.errors) { a ->
                val edge = Edge(a)
                try { b.run(edge) } catch (e: Ended) { if (e.edge === edge) fail(e.error, a, e.to) else throw e }
            } }
            16 -> body(depth - 1).let { b -> Code("(handle { op() + apply({ ${b.text} }) } with Op { op() -> resume(2) })", b.errors) { a -> 2 + b.run(a) } }
            17, 18 -> forked(depth)
            else -> { val a = part(depth - 1); val b = part(depth - 1); Code("(${a.text} + ${b.text})", a.errors + b.errors) { a.run(it) + b.run(it) } }
        }

        /** For a `finally` block. An error in it stays there. */
        private fun quiet(): Code {
            val s = say()
            if (r.nextInt(3) > 0) return s
            val t = r.nextInt(types.size)
            val u = (t + 1) % types.size
            return Code("${s.text}; recover({ recover({ f$t(3) + f$u(1) }) { x: ${types[u]} -> 1 } }) { x: ${types[t]} -> say(\"in \${${shown[t]}}\") }", emptySet()) { s.run(it); out += "in 3"; passed++; 0 }
        }

        fun body(depth: Int): Code {
            val parts = List(r.nextInt(1, 4)) { part(maxOf(depth - 1, 0)) }
            return Code(parts.joinToString("; ") { it.text }, parts.flatMapTo(HashSet()) { it.errors }) { a -> parts.map { it.run(a) }.last() }
        }

        private fun recover(depth: Int): Code {
            val b = body(depth)
            if (b.errors.isEmpty()) return Code("apply({ ${b.text} })", b.errors, b.run)
            val rest = r.nextInt(5) == 0
            val taken = b.errors.shuffled(r).let { it.take(if (rest) r.nextInt(it.size) else r.nextInt(1, it.size + 1)) }
            // The last case can be for each `Invalid` that is left.
            val any = if (!rest && r.nextInt(3) == 0) (b.errors - taken.toSet()).filter { it in invalid }.toSet() else emptySet()
            val cases = taken.associateWith { part(if (r.nextInt(3) == 0) depth - 1 else 0) }
            val text = cases.map { (t, c) -> "x: ${types[t]} -> { println(\"case \${${shown[t]}}\"); ${c.text} }" } + (if (rest) listOf("_ -> say(\"rest\")") else emptyList()) + if (any.isEmpty()) emptyList() else listOf("x: Invalid[Any] -> say(\"any \${x.problems.size}\")")
            return Code("recover({ ${b.text} }) { ${text.joinToString("\n")} }", (if (rest) emptySet() else b.errors - taken.toSet() - any) + cases.values.flatMap { it.errors }) { a ->
                recovering(Handler(if (rest) types.indices.toSet() else taken.toSet() + any, a) { e, at ->
                    if (e.type in cases) { out += "case ${e.n}"; cases.getValue(e.type).run(at) } else { out += if (rest) "rest" else "any 1"; 0 }
                }, b.run)
            }
        }

        /** Some `with` parts. Each gets what those above it fail with too. */
        private fun parts(depth: Int, inside: Code = body(depth - 1)): Code {
            var c = inside
            if (c.errors.isEmpty()) return c.let { Code("apply({ ${it.text} })", it.errors, it.run) }
            val ops = r.nextInt(3) == 0
            val first = c
            if (ops) c = Code(first.text, first.errors) { a -> 1 + first.run(a) }
            val text = StringBuilder(if (ops) "(handle { op() + apply({ ${first.text} }) }" else "(handle { ${first.text} }")
            var asks = ops
            for (i in 0..r.nextInt(3)) {
                val inner = c
                if (inner.errors.isEmpty()) break
                if (asks && r.nextInt(3) == 0) {
                    text.append("\nwith Op { op() -> resume(1) }")
                    asks = false
                }
                val rest = r.nextInt(6) == 0
                val t = inner.errors.random(r)
                val case = part(if (r.nextInt(3) == 0) depth - 1 else 0)
                val explicit = r.nextInt(4) == 0
                val answer = if (rest) "{ println(\"rest\"); ${case.text} }" else "{ println(\"part \${${shown[t]}}\"); ${case.text} }"
                text.append(if (rest) "\nwith _ -> $answer" else if (explicit) "\nwith Fail[${types[t]}] { fail(x) -> $answer }" else "\nwith x: ${types[t]} -> $answer")
                c = Code("", (if (rest) emptySet() else inner.errors - t) + case.errors) { a ->
                    recovering(Handler(if (rest) types.indices.toSet() else setOf(t), a) { e, at -> out += if (rest) "rest" else "part ${e.n}"; case.run(at) }, inner.run)
                }
            }
            if (asks) text.append("\nwith Op { op() -> resume(1) }")
            return Code("$text)", c.errors, c.run)
        }

        /** Half of all programs begin with such a function, as the first error is what ends most of them. */
        fun start(depth: Int): Code = if (r.nextBoolean()) own(depth) else body(depth)

        /** Something that calls [g] inside of some handlers, or [body]. */
        private fun around(g: Code, depth: Int): Code {
            if (r.nextInt(4) == 0) return body(depth)
            val b = part(0).let { p -> if (r.nextBoolean()) Code("${g.text}; ${p.text}", g.errors + p.errors) { a -> g.run(a); p.run(a) } else Code("${p.text}; ${g.text}", g.errors + p.errors) { a -> p.run(a); g.run(a) } }
            return parts(depth, parts(depth, b))
        }

        /** A function of its own with a callback that names some of its errors, which its handlers get, while all others go to whoever calls it. */
        private fun own(depth: Int): Code {
            val b = body(depth - 1)
            val named = types.indices.filterTo(HashSet()) { r.nextInt(if (it in b.errors) 2 else 8) == 0 }
            var outside: Around? = null
            callback = Code("g()", named) { at -> b.run(Past(named, outside, at)) }
            val f = around(callback!!, depth)
            callback = null
            val name = "own${own.size}"
            own += "fun $name[e](g: () -> Int / ${if (named.isEmpty()) "e" else "{Fail[${named.joinToString(" | ") { types[it] }}] | e}"}) = { ${f.text} }\n"
            // If it never calls it, its type says so.
            return Code("$name({ ${b.text} })", f.errors + if ("g()" in f.text) b.errors - named else emptySet()) { a ->
                val before = outside
                outside = a
                try { f.run(a) } finally { outside = before }
            }
        }

        /** A fiber whose errors go to its scope, past a `recover` in between that is for another type. */
        private fun forked(depth: Int): Code {
            val b = body(depth - 1)
            val t = types.indices.filter { it !in b.errors }.randomOrNull(r) ?: return b.let { Code("apply({ ${it.text} })", it.errors, it.run) }
            val s = say()
            val case = part(0)
            val text = "scope { recover({ nap(); try { join(fork { ${b.text} }) } finally { ${s.text}; () }; f$t(7) }) { x: ${types[t]} -> { println(\"case \${${shown[t]}}\"); ${case.text} } } }"
            return Code(text, b.errors + case.errors) { a ->
                val h = Handler(setOf(t), a) { e, at -> out += "case ${e.n}"; case.run(at) }
                val fiber = Edge(h)
                recovering(h) { inside ->
                    try { b.run(fiber) } catch (e: Ended) {
                        if (e.edge !== fiber) throw e
                        // First what waits for it is cancelled.
                        s.run(inside)
                        passed++
                        fail(e.error, a, e.to)
                    }
                    s.run(inside)
                    fail(Error(t, 7), inside)
                }
            }
        }

        /** A generic function that has a case itself, or one for all, which does not get the errors of what is passed to it, even if they are of that type. */
        private fun over(depth: Int): Code {
            val b = body(depth - 1)
            val t = r.nextInt(types.size)
            val all = r.nextInt(3) == 0
            return Code("${if (all) "all" else "over"}$t({ ${b.text} })", b.errors) { a ->
                recovering(Handler(setOf(t), a) { e, _ -> out += if (all) "all" else "over ${e.n}"; 0 }) { h -> b.run(a); fail(Error(t, 8), h) }
            }
        }
    }
}

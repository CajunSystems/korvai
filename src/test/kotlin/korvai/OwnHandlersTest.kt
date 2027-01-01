package korvai

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import org.junit.jupiter.api.Tag

/**
 * A handler takes what its own code performs, and what the type of a callback names. Random programs are written twice: with one effect for all handlers, and with one of
 * its own for each, where nothing can go to the wrong one. Both have to print the same.
 */
class OwnHandlersTest : KorvaiTest() {
    /** [own] is whether each handler has an effect of its own. Everything else must only depend on the seed. */
    private class Maker(seed: Int, val own: Boolean) {
        val r = Random(seed)
        val out = StringBuilder()
        var handlers = 0
        var said = 0
        var names = 0
        /** The kind of each handler: 0 goes on, 1 says something after that as well, 2 gives up, 3 is for a failure. */
        val kinds = ArrayList<Int>()
        /** One whose type names an effect is only used where [named] is the innermost handler for it. */
        class Callback(val name: String, val named: Int?)
        class Fn(val name: String, val named: Int?)
        val fns = ArrayList<Fn>()

        fun effect(h: Int) = if (kinds[h] == 3) (if (own) "Fail[Err$h]" else "Fail[Err]") else (if (own) "Op$h" else "Op")
        fun op(h: Int) = "\"s${said++}\"".let { s -> if (kinds[h] == 3) "fail(${if (own) "Bad$h" else "Bad"}($s))" else if (own) "o$h($s)" else "o($s)" }
        fun handler(): Int { kinds += r.nextInt(4); return handlers++ }
        /** Mostly with something for [h] itself, as a handler that gets nothing does not compile. */
        fun busy(h: Int, body: String) = if (r.nextInt(8) == 0) body else body.removeSuffix("() }") + (if (kinds[h] == 3) "if yes() { ${op(h)} }" else op(h)) + "; () }"
        fun wrap(h: Int, body: String) = when (kinds[h]) {
            0 -> "handle ${busy(h, body)} with ${if (own) "Op$h" else "Op"} { ${if (own) "o$h" else "o"}(s) -> { println(\"h$h \" + s); resume(()) } }"
            1 -> "handle ${busy(h, body)} with ${if (own) "Op$h" else "Op"} { ${if (own) "o$h" else "o"}(s) -> { println(\"h$h \" + s); resume(()); println(\"h$h after \" + s) } }"
            2 -> "handle ${busy(h, body)} with ${if (own) "Op$h" else "Op"} { ${if (own) "o$h" else "o"}(s) -> println(\"h$h stops \" + s) }"
            else -> if (own) "recover(${busy(h, body)}) { x: Err$h -> match x { Bad$h(s) -> println(\"h$h caught \" + s) } }" else "recover(${busy(h, body)}) { x: Err -> match x { Bad(s) -> println(\"h$h caught \" + s) } }"
        }

        /** [inside] are the handlers that are there by what is written around this, and [fs] the callbacks in view. [fails] is whether a failure in here gets to them. */
        fun block(depth: Int, inside: List<Int>, all: List<Callback>): String {
            val n = r.nextInt(1, if (depth > 2) 3 else 4)
            return (0 until n).joinToString("; ", "{ ", "; () }") { stmt(depth, inside, all) }
        }

        fun pass(f: String, given: String) = if (r.nextInt(4) == 0) "($given).$f()" else "$f($given)"

        fun stmt(depth: Int, inside: List<Int>, all: List<Callback>): String {
            // With one effect the innermost of each sort is the one that is meant.
            val mine = listOfNotNull(inside.lastOrNull { kinds[it] == 3 }, inside.lastOrNull { kinds[it] != 3 })
            val fs = all.filter { it.named == null || it.named in mine }.map { it.name }
            val w = r.nextInt(if (depth > 3) 6 else 16)
            return when {
                w < 2 && mine.isNotEmpty() -> mine.random(r).let { h -> if (kinds[h] == 3) "if yes() { ${op(h)} }" else op(h) }
                w < 5 && fs.isNotEmpty() -> "${fs.random(r)}()"
                w < 6 -> "println(\"${said++}\")"
                w == 6 && fs.isNotEmpty() -> "[${fs.random(r)}, ${fs.random(r)}].forEach { g -> g() }"
                w == 7 && fs.isNotEmpty() -> "g${names++}".let { g -> "val $g = ${fs.random(r)}; $g()" }
                w == 8 && fs.isNotEmpty() -> "[${fs.random(r)}, ${block(depth + 1, inside, all)}].forEach { g -> g() }"
                w == 9 -> "scope { join(fork { ${block(depth + 1, inside.filter { kinds[it] != 3 }, all)} }) }"
                w == 10 -> "try { ${stmt(depth + 1, inside, all)} } finally { println(\"end ${said++}\") }"
                w < 12 && fns.isNotEmpty() -> {
                    val f = fns.random(r)
                    // What both name goes to the one that it is passed to.
                    val free = all.filter { it.name in fs && (it.named == null || f.named == null || (kinds[it.named] == 3) != (kinds[f.named] == 3)) }.map { it.name }
                    val given = if (free.isNotEmpty() && r.nextInt(3) == 0) free.random(r) else block(depth + 1, inside + listOfNotNull(f.named), all)
                    pass(f.name, given)
                }
                // A helper that performs something for a handler in here, and runs a function that does too.
                w > 13 && mine.isNotEmpty() -> {
                    val h = mine.random(r)
                    val name = "b${names++}"
                    val own = if (kinds[h] == 3) "if yes() { ${op(h)} }" else op(h)
                    val both = if (r.nextInt(3) == 0) "val g = f; $own; g()" else if (r.nextBoolean()) "f(); $own" else "$own; f()"
                    val list = r.nextInt(4) == 0
                    out.append("fun $name[e](${if (list) "fs: List[() -> Unit / e]" else "f: () -> Unit / e"}): Unit / {Console, Fiber, ${effect(h)} | e} = { ${if (list) "$own; fs.forEach { g -> g() }" else both}; () }\n")
                    val given = if (fs.isNotEmpty() && r.nextInt(3) > 0) fs.random(r) else block(depth + 1, inside, all)
                    if (list) "$name([$given, ${block(depth + 1, inside, all)}])" else pass(name, given)
                }
                else -> handler().let { h -> wrap(h, block(depth + 1, inside + h, all)) }
            }
        }

        fun program(): String {
            for (i in 0 until r.nextInt(1, 4)) {
                val named = if (r.nextBoolean()) handler() else null
                val body = if (named != null) wrap(named, block(1, listOf(named), listOf(Callback("f", named)))) else block(1, emptyList(), listOf(Callback("f", null)))
                out.append("fun l$i[e](f: () -> Unit / ${if (named != null) "{${effect(named)} | e}" else "e"}): Unit / {Console, Fiber | e} = { $body }\n")
                fns += Fn("l$i", named)
            }
            // A named one can only be passed on where it is handled.
            val main = (0 until 2).joinToString("; ") { handler().let { h -> wrap(h, block(0, listOf(h), emptyList())) } }
            val decls = if (own) kinds.indices.joinToString("") { h -> if (kinds[h] == 3) "type Err$h = Bad$h(s: String)\n" else "effect Op$h { o$h(s: String): Unit }\n" } else "type Err = Bad(s: String)\neffect Op { o(s: String): Unit }\n"
            return decls + "fun yes(): Boolean = [1].size == 1\n" + out + "fun main() = { $main }\n"
        }
    }

    /** What [source] prints, or that it is refused, for the same reasons whatever the effects are called. */
    private fun attempt(source: String) = try { runUpTo(1_000_000, source) ?: "too much" } catch (e: CompileErrors) {
        "error: " + e.errors.map { if ("this handler gets nothing" in it.msg) "nothing" else it.msg }.toSet()
    }

    @Test @Tag(RANDOM)
    fun `each handler gets what is meant for it`() {
        var count = 0
        var good = 0
        var refused = 0
        var mixed = 0
        forSeeds(300) { seed ->
            count++
            val (one, many) = listOf(false, true).map { Maker(seed, it).program() }
            val expected = attempt(many)
            // An own error and one of a callback, of two types, in one row: that is refused, see docs/handlers.md. With a single type it is not.
            if ("runs it where Fail is" in expected) { mixed++; return@forSeeds }
            if (expected == "too much") return@forSeeds
            // In which order the functions are checked must not matter.
            val shuffled = one.trim().lines().shuffled(Random(seed)).joinToString("\n", postfix = "\n")
            for (source in listOf(one, shuffled)) attempt(source).let { if (it != expected) fail("seed $seed gives\n$it\ninstead of\n$expected\n$source\n$many") }
            if ("error: " in expected) refused++
            if (expected.length > 40) good++
        }
        println("programs that say something: $good of $count, and refused: $refused, and $mixed for two types of errors")
        assert(SECONDS != null || good > count / 4) { "only $good" }
    }

    @Test
    fun `a callback goes past two functions that each have a handler`() {
        assertEquals("caller callers\nouter outer in the callback\ncaller callers\ninner inner's own\nouter outer's own", run("""
            effect Op { o(s: String): Unit }
            fun inner[e](f: () -> Unit / e): Unit / {Console | e} = handle { f(); o("inner's own") } with Op { o(s) -> { println("inner " + s); resume(()) } }
            fun outer[e](g: () -> Unit / e): Unit / {Console | e} = handle { inner({ g(); o("outer in the callback"); g() }); o("outer's own") } with Op { o(s) -> { println("outer " + s); resume(()) } }
            fun main() = handle { outer({ o("callers") }) } with Op { o(s) -> { println("caller " + s); resume(()) } }
        """.trimIndent()).trim())
    }

    @Test
    fun `a callback goes past handlers for one more effect than what calls it`() {
        assertEquals("both own\ncaller a\ncaller says b", run("""
            effect Op { o(s: String): Unit }
            effect Say { say(s: String): Unit }
            fun both[e](f: () -> Unit / {Op, Say | e}): Unit / {Console | e} = handle { handle { f() } with Op { o(s) -> { println("both " + s); resume(()) } } } with Say { say(s) -> { println("both says " + s); resume(()) } }
            fun one[e](f: () -> Unit / e): Unit / {Console | e} = both({ [1].forEach({ _ -> { o("own"); f() } }) })
            fun main() = handle { handle { one({ o("a"); say("b") }) } with Op { o(s) -> { println("caller " + s); resume(()) } } } with Say { say(s) -> { println("caller says " + s); resume(()) } }
        """.trimIndent()).trim())
    }

    /** What [body] does for a library that handles `Log`, and gets `f` from its caller. */
    private fun lib(body: String, decls: String = "") = run("""
        effect Log { log(line: String): Unit }
        fun both[e](g: () -> Unit / e): Unit / {Log | e} = { log("helper"); g() }
        fun each[e](gs: List[() -> Unit / e]): Unit / {Log | e} = { log("helper"); gs.forEach { g -> g() } }
        fun silent[A, e](f: () -> A / {Log | e}): A / {Console | e} = handle f() with Log { log(s) -> { println("silent " + s); resume(()) } }
        $decls
        fun lib[e](f: () -> Unit / e): Unit / {Console, Fiber | e} = handle { log("own"); $body } with Log { log(s) -> { println("lib " + s); resume(()) } }
        fun main() = handle lib({ log("callback") }) with Log { log(s) -> { println("caller " + s); resume(()) } }
    """.trimIndent()).trim().removePrefix("lib own\n")

    @Test
    fun `each way to pass a callback on`() {
        for (body in listOf("both(f)", "both({ f() })", "f.both()", "each([f])", "each([{ f() }])", "({ f() }).both()", "if [1].size == 1 { both(f) } else { () }"))
            assertEquals("lib helper\ncaller callback", lib(body), body)
        for (body in listOf("silent(f)", "silent({ f() })", "f.silent()", "({ f() }).silent()", "f()", "[f].forEach { g -> g() }", "val g = f; g()", "scope { join(fork { f() }) }"))
            assertEquals("caller callback", lib(body), body)
        assertEquals("silent a\ncaller callback", lib("({ log(\"a\"); f() }).silent()"))
        assertEquals("caller callback", lib("holds(Holder(f))", "record Holder[e](f: () -> Unit / e)\nfun holds[e](h: Holder[e]): Unit / e = h.f()"))
    }

    @Test
    fun `errors of a callback do not get to a recover of any kind`() {
        for (body in listOf("recover({ f(); fail(1) }) { n: Int -> say(n) }", "recover({ f(); fail(1) }) { _ -> say(1) }", "({ f(); fail(1) }).recover({ n: Int -> say(n) })",
            "recover(match 1 { 1 -> ({ f(); fail(1) }); _ -> ({ fail(2) }) }) { n: Int -> say(n) }", "recover({ scope { fork { f() }; Clock.sleep(1.minute); fail(1) } }) { n: Int -> say(n) }"))
            // The function that scope gets has both errors in its row, and could be kept. So those have to be of one type.
            for ((fails, expected) in listOfNotNull("fail(2)" to "caller 2", "()" to "lib 1", ("fail(\"s\")" to "caller s").takeIf { "scope" !in body }))
                assertEquals(expected, run("fun say(n: Int): Unit / {Console} = println(\"lib ${'$'}{n}\")\nfun lib[e](f: () -> Unit / e): Unit / {Console, Fiber, Clock | e} = $body\n" +
                    "fun main() = Runtime.deterministic(1).run { recover({ recover({ lib({ if [1].size == 1 { $fails } }); if [1].size == 2 { fail(1) }; if [1].size == 2 { fail(\"\") } }) { n: Int -> println(\"caller ${'$'}{n}\") } }) { s: String -> println(\"caller ${'$'}{s}\") } }").trim(), "$body with $fails")
    }

    /** `own` calls its callback at each place where something else could get in between, and its handler must only get its own line. */
    @Test
    fun `a callback goes past the handler wherever it is called`() {
        for ((where, times) in listOf(
            "f()" to 1, "{ f(); f() }" to 2, "inner({ f() })" to 1, "inner({ inner(f); f() })" to 2,
            "{ timeout(1.second) { f() }; () }" to 1,
            "{ timeout(1.second) { try { Clock.sleep(1.hour) } finally { f() } }; () }" to 1,
            "race([{ f() }, { Clock.sleep(1.hour) }])" to 1,
            "race([{ try { Clock.sleep(1.hour) } finally { f() } }, { Clock.sleep(1.second); f() }])" to 2,
            "try { f() } finally { f() }" to 2,
            "scope { val a = fork { f() }; val b = fork { f() }; join(a); join(b) }" to 2,
        )) for (clause in listOf("{ println(s); resume(()) }", "{ val r = resume(()); println(s); r }", "{ Clock.sleep(1.millis); println(s); resume(()) }")) {
            val out = run("""
                effect Log { log(s: String): Unit }
                fun own[e](f: () -> Unit / e): Unit / {Fiber, Clock, Console | e} = handle { log("own"); $where; log("own") } with Log { log(s) -> { if s != "own" { println("own took " + s) }; resume(()) } }
                fun inner[e](f: () -> Unit / e): Unit / {Console | e} = handle { log("inner"); f() } with Log { log(s) -> { if s != "inner" { println("inner took " + s) }; resume(()) } }
                fun main() = Runtime.deterministic(1).run { handle { own({ log("mine") }); log("end") } with Log { log(s) -> $clause } }
            """).trim().lines()
            assertEquals(List(times) { "mine" } + "end", out.sortedDescending(), "$where with $clause")
        }
    }

    @Test
    fun `an error of a callback goes past the recover of a function, and its cleanup runs`() {
        for (where in listOf(
            "f()", "inner({ f() })", "{ timeout(1.second) { f() }; () }", "race([{ f() }, { Clock.sleep(1.hour) }])", "scope { join(fork { f() }) }",
            "{ timeout(1.second) { try { Clock.sleep(1.hour) } finally { f() } }; () }", "try { () } finally { f() }",
        )) assertEquals("cleanup\ncaller", run("""
            fun own[e](f: () -> Unit / e): Unit / {Fiber, Clock, Console | e} = recover({ if 1 > 2 { fail("own") } else { () }; $where }) { _: String -> println("own") }
            fun inner[e](f: () -> Unit / e): Unit / {Console | e} = recover({ if 1 > 2 { fail("inner") } else { () }; f() }) { _: String -> println("inner") }
            fun main() = Runtime.deterministic(1).run { recover({ try { own({ fail("mine") }) } finally { println("cleanup") } }) { _: String -> println("caller") } }
        """).trim().lines().sortedByDescending { it }.joinToString("\n"), where)
    }

    @Test
    fun `a callback that asks an actor goes past the handler`() = assertEquals("mine 2\nmine 4", run("""
        effect Log { log(s: String): Unit }
        record Twice(n: Int, to: Ref[Int])
        fun twice(): Unit / {Actor[Twice], Actors} = { val m = receive(); send(m.to, m.n * 2); twice() }
        fun own[e](f: () -> Unit / e): Unit / e = handle { log("own"); f(); f() } with Log { log(_) -> resume(()) }
        fun main() = handle all() with e: AskError -> println(e.toString)
        fun all() = Runtime.deterministic(1).run { scope {
          val a = spawn("twice") { twice() }
          var n = 0
          handle { own({ n = n + 1; val k = n; log("mine " + ask(a, { r -> Twice(k, r) }, 1.second).toString) }) } with Log { log(s) -> { println(s); resume(()) } }
        } }
    """).trim())
}

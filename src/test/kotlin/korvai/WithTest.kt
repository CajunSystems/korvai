package korvai

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Several `with` parts on one `handle`, for effects and errors, and what `main` does with errors that nobody handles. */
class WithTest : KorvaiTest() {
    private val errors = """
        record Bad(n: Int)
        record Full(at: String)
        effect Log { log(s: String): Unit }
        effect Ask { ask1(): Int }
        fun save(n: Int): Int / {Fail[Bad | Full]} = { if n == 1 { fail(Bad(n)) }; if n == 2 { fail(Full("disk")) }; n }
        fun say(n: Int): Int / {Console} = { println("say ${'$'}{n}"); n }
    """

    private fun shows(e: String) = main("println((${e}).toString)", errors)

    @Test
    fun `each part takes its own, whatever the order`() {
        val parts = listOf("with x: Bad -> x.n * 10", "with x: Full -> x.at.size", "with Log { log(s) -> { println(s); resume(()) } }")
        for (a in parts) for (b in parts) for (c in parts) if (setOf(a, b, c).size == 3)
            assertEquals("0 10 4", main("""println("${'$'}{f(0)} ${'$'}{f(1)} ${'$'}{f(2)}")""", "$errors\nfun f(n: Int): Int / {Console} = handle { if n > 5 { log(\"big\") }; save(n) }\n$a\n$b\n$c"), "$a $b $c")
    }

    @Test
    fun `a part gets what those above it perform, and not the other way round`() {
        assertEquals("bad\n1", shows("handle save(1) with x: Bad -> { log(\"bad\"); x.n } with Log { log(s) -> { println(s); resume(()) } } with _ -> 0"))
        assertEquals("-2", shows("handle save(1) with _: Bad -> save(2) with _ -> -2"))
        assertContains(assertFailsWith<CompileErrors> { shows("handle save(1) with _: Full -> 3 with x: Bad -> save(2)") }.message!!, "nothing handles")
        // The parts for an effect, too: the inner one asks the outer one.
        assertEquals("11", shows("handle ask1() with Ask { ask1() -> resume(ask1() + 1) } with Ask { ask1() -> resume(10) }"))
    }

    @Test
    fun `the same as recover and handle inside of each other`() {
        for (n in 0..2) for ((a, b) in listOf(
            "handle save($n) with x: Bad -> say(x.n) with x: Full -> say(x.at.size)" to "recover({ recover({ save($n) }) { x: Bad -> say(x.n) } }) { x: Full -> say(x.at.size) }",
            "handle { save($n) + ask1() } with _ -> say(7) with Ask { ask1() -> resume(5) }" to "handle recover({ save($n) + ask1() }) { _ -> say(7) } with Ask { ask1() -> resume(5) }",
            "handle try { save($n) } finally { say(8); () } with _ -> say(7)" to "recover({ try { save($n) } finally { say(8); () } }) { _ -> say(7) }",
        )) assertEquals(shows(b), shows(a), a)
    }

    @Test
    fun `a return clause changes the type for the parts below`() = assertEquals(
        "[\"none\", \"1!\", \"full\"]",
        main("println([0, 1, 2].map(f).toString)", "$errors\nfun f(n: Int): String = handle save(n) with x: Bad -> x.n with Ask { ask1() -> resume(1); return r -> if r == 0 { \"none\" } else { \"${'$'}{r}!\" } } with _: Full -> \"full\""),
    )

    @Test
    fun `an Invalid, a var from outside, and a callback`() {
        assertEquals("[Late] 1", main(
            """
            var n = 0
            val r = handle { n = n + 1; order(0).toString } with x: Invalid[Order] -> x.errors[OrderError].toString
            println("${'$'}{r} ${'$'}{n}")
            """,
            "record Order(n: Int) where n > 0 else Late\ntype OrderError = Late\nfun order(n: Int): Order / {Fail[Invalid[Order]]} = Order(n)",
        ))
        // As with recover, it does not get what a callback fails with.
        assertEquals("mine 1\ncaller 1", main(
            "handle { own({ save(1); () }) } with x: Bad -> println(\"caller ${'$'}{x.n}\") with _: Full -> ()",
            "$errors\nfun own[e](f: () -> Unit / e): Unit / {Console | e} = { handle { save(1); () } with x: Bad -> println(\"mine ${'$'}{x.n}\") with _: Full -> (); handle { f(); if [1].size == 2 { fail(Bad(1)) } } with x: Bad -> println(\"mine again\") }",
        ))
    }

    @Test
    fun `what does not compile`() {
        for ((body, error) in listOf(
            "handle save(1)" to "expected 'with'",
            "handle handle save(1) with _: Bad -> 1 with _: Full -> 2" to "belong to the inner 'handle'",
            "handle save(1) with _ -> 1 with x: Bad -> 2" to "nothing here fails with Bad",
            "handle save(1) with x: Bad -> \"a\" with _: Full -> 2" to "expected",
            "handle save(1) with x: Nope -> 1" to "Nope",
            "handle save(1) with 3 -> 1" to "expected an effect name, or a name for an error",
        )) assertContains(assertFailsWith<CompileErrors>(body) { shows(body) }.message!!, error, message = body)
    }

    private val callbacks = """
        $errors
        fun both(n: Int): Int / {Fail[Bad | Full]} = save(n)
        fun one[e](f: () -> Int / {Fail[Bad] | e}): Int / e = handle f() with x: Bad -> -x.n
        fun all[e](f: () -> Int / {Fail[Bad] | e}): Int / e = handle f() with x -> -x.n
        fun brackets[e](f: () -> Int / {Fail[Bad] | e}): Int / e = handle f() with Fail[Bad] { fail(x) -> -x.n }
        fun direct[e](f: () -> Int / {Fail[Bad] | e}): Int / e = recover(f) { x -> -x.n }
        fun passed[e](f: () -> Int / {Fail[Bad] | e}): Int / e = one(f)
        fun retry[e](n: Int, f: () -> Int / {Fail[Bad] | e}): Int / {Fail[Bad] | e} = if n == 0 { f() } else { handle f() with _: Bad -> retry(n - 1, f) }
        fun own[e](f: () -> Int / {Fail[Bad] | e}): Int / e =
          handle { val r = f(); if r == 3 { fail(Full("mine")) }; r }
          with _: Bad  -> -10
          with _: Full -> -20
        fun outer(f: () -> Int / {Fail[Bad | Full], Console}): Int / {Console} = handle f() with x: Full -> x.at.size with x: Bad -> x.n + 1000
    """

    @Test
    fun `a callback can name one of its errors, and the others go to the caller`() {
        for (f in listOf("one", "all", "brackets", "direct", "passed")) {
            assertEquals("[-1, 4, 3]", main("println([1, 2, 3].map({ n -> outer({ $f({ both(n) }) }) }).toString)", callbacks), f)
            assertEquals("[-1, 4, 3]", main("println([1, 2, 3].map({ n -> outer({ $f({ one({ both(n) }) }) }) }).toString)", callbacks), f)
        }
        // Its own Full is not that of the callback.
        assertEquals("[-10, 4, -20]", main("println([1, 2, 3].map({ n -> outer({ own({ both(n) }) }) }).toString)", callbacks))
        assertEquals("try\ntry\ntry\n1001", main("println(outer({ retry(2, { println(\"try\"); both(1) }) }).toString)", callbacks))
        assertEquals("try\n4", main("println(outer({ retry(2, { println(\"try\"); both(2) }) }).toString)", callbacks))
    }

    @Test
    fun `an error of its own that an inner recover lets pass gets to the outer one`() = assertEquals(
        "-20\n99",
        main(
            "println(recover({ own2({ 3 }) }) { _: Full -> 99 }.toString)\nprintln(recover({ own2({ fail(Full(\"theirs\")) }) }) { _: Full -> 99 }.toString)",
            "$errors\nfun own2[e](f: () -> Int / e): Int / e = recover({ recover({ val r = f(); if r == 3 { fail(Full(\"mine\")) }; if r == 1 { fail(Bad(1)) }; r }) { _: Bad -> -10 } }) { _: Full -> -20 }",
        ),
    )

    @Test
    fun `what the fiber of a callback fails with goes past the function's own handler`() {
        val own = "$errors\nfun own3[e](g: () -> Int / {Fiber, Clock | e}): Int / {Fiber, Clock | e} = handle { scope { g(); Clock.sleep(1.second); if [1].size == 2 { fail(Bad(0)) }; 0 } } with _: Bad -> 1"
        assertEquals("500", main("println((handle own3({ fork { fail(Bad(5)) }; 0 }) with x: Bad -> x.n * 100).toString)", own))
        assertEquals("1", main("println(own4({ fork { fail(Bad(5)) }; 0 }).toString)", own.replace("own3", "own4").replace("{Fiber, Clock | e}): Int", "{Fiber, Clock, Fail[Bad] | e}): Int")))
    }

    @Test
    fun `a fiber in a callback can fail with what the function does not name`() {
        val named = "$errors\nfun one[e](f: () -> Int / {Fail[Bad] | e}): Int / e = handle f() with x: Bad -> -x.n"
        assertEquals("full", main("println(handle (scope { one({ fork { fail(Full(\"full\")) }; 2 }) }).toString with x: Full -> x.at)", named))
        // Its handler is for a Bad, and could not get that one.
        for (fails in listOf("fail(Bad(1))", "save(2)")) assertContains(
            assertFailsWith<CompileErrors>(fails) { main("println(handle (scope { one({ fork { $fails }; 2 }) }).toString with _ -> \"\")", named) }.message!!,
            "past the handler for Fail that is around the fork", message = fails,
        )
    }

    @Test
    fun `what a callback cannot do`() {
        for ((body, error) in listOf(
            "println(one({ save(2) }).toString)" to "nothing handles Full,",
            "println(retry(1, { save(1) }).toString)" to "nothing handles Bad | Full,",
            "println((handle retry(1, { save(1) }) with _: Bad -> 0).toString)" to "nothing handles Full,",
            "println((handle box({ fail(Box(\"s\")) }) with _ -> 1).toString)" to "performs Fail[Box[String]], but the Fail here is Fail[Box[Int]]",
            "println((handle any[Bad]({ fail(Full(\"s\")) }, { b -> b.n }) with _ -> 1).toString)" to "performs Fail[Full], but the Fail here is Fail[Bad]",
            "println(closed({ save(2) }).toString)" to "performs Fail[Bad | Full], but the function passed here allows only {Fail[Bad]}",
        )) assertContains(
            assertFailsWith<CompileErrors>(body) {
                main(body, "$callbacks\nrecord Box[A](a: A)\nfun box[e](f: () -> Int / {Fail[Box[Int]] | e}): Int / e = handle f() with x: Box[Int] -> x.a\n" +
                    "fun any[E, e](f: () -> Int / {Fail[E] | e}, h: (E) -> Int): Int / e = handle f() with x -> h(x)\nfun closed(f: () -> Int / {Fail[Bad]}): Int = handle f() with x: Bad -> x.n")
            }.message!!, error, message = body,
        )
    }

    @Test
    fun `a named error in fibers, races, limits, actors and finally blocks`() = assertEquals(
        """
            ["-1", "text two", "3"]
            ["-1", "text two", "3"]
            ["-1", "text two", "2"]
            ["-1", "text two", "3"]
            bad 2
            -7
            text two
            inner
            text two
        """.trimIndent().trim(),
        main(
            """
              // in fibers, races and timeouts of the callback
              println([1, 2, 3].map({ n -> show({ one({ race([{ work(n) }, { Clock.sleep(1.minute); 9 }]) }, { _ -> -1 }) }) }).toString)
              println([1, 2, 3].map({ n -> show({ one({ match (timeout(1.minute) { work(n) }) { Some(k) -> k; None -> 0 } }, { _ -> -1 }) }) }).toString)
              println([1, 2, 3].map({ n -> show({ one({ par([n, 5]) { k -> work(k) }.size }, { _ -> -1 }) }) }).toString)
              println([1, 2, 3].map({ n -> show({ one({ scope { join(fork { work(n) }) } }, { _ -> -1 }) }) }).toString)
              // the answer of the case fails, with the same type
              println(show({ one({ work(1) }, { x -> fail(Bad(x.n + 1)) }) }))
              // an actor that is gone, next to an error of the caller
              val a = spawn("a") { match receive() { Get(_) -> () } }
              println(show({ quietly({ ask(a, { r -> Get(r) }, 1.second) }, -7) }))
              println(show({ quietly({ work(2) + ask(a, { r -> Get(r) }, 1.second) }, -7) }))
              // finally blocks run after the case, however far it goes
              println(show({ one({ try { work(2) } finally { println("inner") } }, { _ -> -1 }) }))
            """,
            """
            record Bad(n: Int)
            type M = Get(r: Ref[Int])
            fun one[A, e](f: () -> A / {Fail[Bad] | e}, or: (Bad) -> A / e): A / e = handle f() with x: Bad -> or(x)
            fun quietly[A, e](f: () -> A / {Fail[AskError] | e}, or: A): A / e = handle f() with _: AskError -> or
            fun work(n: Int): Int / {Fail[Bad | String], Clock} = { Clock.sleep(1.millis); if n == 1 { fail(Bad(1)) }; if n == 2 { fail("two") }; n }
            fun show[e](f: () -> Int / {Fail[Bad | String] | e}): String / e = handle f().toString with x: Bad -> "bad ${'$'}{x.n}" with s: String -> "text ${'$'}{s}"
            """,
        ),
    )

    @Test
    fun `korvai why knows a part for an error`() {
        val out = Korvai.why("test.krv", "$errors\nfun f() = handle { println(\"a\"); save(1) } with _ -> 1", "Console").joinToString("\n")
        assertContains(out, "'f' calls handle with a function")
    }

    @Test
    fun `main refuses an error that nobody handles, unless its type names it`() {
        val all = errors("$errors\nfun main() = println(save(1).toString)")
        assertEquals(1, all.size)
        assertContains(all[0], "nothing handles Bad | Full, which 'main' can fail with")
        assertContains(errors("$errors\nfun main() = handle println(save(1).toString) with x: Bad -> ()").single(), "nothing handles Full")
        assertContains(assertFailsWith<CompileErrors> { run("$errors\nfun main() = println(save(1).toString)") }.errors.single().fix!!, "fun main(): Unit / {Fail[Bad | Full], Console}")
        assertEquals("Bad(1)", brief(assertFailsWith<Failure> { run("$errors\nfun main(): Unit / {Fail[Bad | Full], Console} = println(save(1).toString)") }.error))
        // A function that handles a part of them leaves the rest, which is right if that is what the type says, or if there is a case.
        val part = "$errors\nfun part(n: Int): Int / {Fail[Full]} = handle save(n) with x: Bad -> 0 - x.n"
        assertContains(errors("$part\nfun main() = println(part(2).toString)").single(), "nothing handles Full, which 'main' can fail with")
        assertEquals("-1", run("$part\nfun main(): Unit / {Fail[Full], Console} = println(part(1).toString)").trim())
        assertEquals("-1", run("$part\nfun main() = handle println(part(1).toString) with _: Full -> ()").trim())
        // One that is written has to be right, as ever.
        assertContains(errors("$errors\nfun main(): Unit / {Console} = println(save(1).toString)").single(), "Fail")
    }
}

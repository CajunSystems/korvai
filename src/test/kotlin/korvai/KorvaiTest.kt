package korvai

import java.io.ByteArrayOutputStream
import java.io.FilterOutputStream
import java.io.File
import java.io.PrintStream
import java.time.Duration
import kotlin.test.Test
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag

/** Both engines have to pass every test. */
internal val INTERPRET = isNative || System.getProperty("korvai.interpret") != null

internal fun program(module: Module, host: Host = Host()) = Korvai.program(module, host, INTERPRET)

/** The tag of a test that takes its programs or values from [forSeeds]. */
const val RANDOM = "random"

/** How long each of those tests goes on, for `-Pseconds`. Without that each does as much as in any other run. */
internal val SECONDS: Long? = java.lang.Long.getLong("korvai.seconds")

/**
 * Runs [test] with each of the seeds that it makes its programs from. Each run has the same [count] of them, so that it does not fail for
 * something that was there before. `./gradlew test -Pfirst=5000 -Pseconds=60` goes on with others until the time is up, and with 0 seconds
 * that is just one. Whatever [test] fails with, the message says for which seed.
 */
internal inline fun forSeeds(count: Int, test: (Int) -> Unit) {
    var seed = Integer.getInteger("korvai.first", 0)
    val last = seed + count - 1
    val end = System.nanoTime() + (SECONDS ?: 0) * 1_000_000_000
    while (true) {
        try {
            test(seed)
        } catch (e: Throwable) {
            throw if ("seed $seed" in e.message.orEmpty()) e else AssertionError("seed $seed: $e", e)
        }
        if (if (SECONDS == null) seed == last else System.nanoTime() >= end) return
        seed++
    }
}

abstract class KorvaiTest {
    /** Runs a program and returns what it printed. */
    protected fun run(source: String, input: List<String> = emptyList()): String = run(source, input) { _, _ -> }

    /** What [source] prints, or null if that is more than [most] bytes, as a random program can call itself again and again. */
    protected fun runUpTo(most: Int, source: String): String? {
        val out = ByteArrayOutputStream()
        var isTooMuch = false
        val limited = object : FilterOutputStream(out) {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (out.size() + len > most) isTooMuch = true
                check(!isTooMuch) { "printed too much" }
                out.write(b, off, len)
            }
        }
        val module = Korvai.load("test.krv", source)
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(20)) { program(module, Host(PrintStream(limited), PrintStream(ByteArrayOutputStream()))).runMain() }
        } catch (e: Panic) {
            if (!isTooMuch) throw e
        }
        return if (isTooMuch) null else out.toString().trimEnd()
    }

    protected fun run(source: String, input: List<String>, check: (String, String) -> Unit): String {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val lines = input.iterator()
        val module = Korvai.load("test.krv", source)
        val host = Host(PrintStream(out), PrintStream(err)) { if (lines.hasNext()) lines.next() else null }
        assertTimeoutPreemptively(Duration.ofSeconds(20)) { program(module, host).runMain() }
        check(out.toString(), err.toString())
        return out.toString().trimEnd()
    }

    protected fun main(body: String, decls: String = "") = run("$decls\nfun main() = {\n$body\n}")

    /** For a [body] that can fail with an [error], which a test does not expect. */
    protected fun handled(error: String?, body: String, decls: String = "") =
        if (error == null) main(body, decls) else run("$decls\nfun main() = handle {\n$body\n} with e: $error -> println(\"failed: ${'$'}{e}\")")

    protected fun panic(body: String, decls: String = "") = assertFailsWith<Panic> { main(body, decls) }.msg

    protected fun errors(source: String) =
        assertFailsWith<CompileErrors> { Korvai.load("test.krv", source) }.errors.map { "${it.pos.line}:${it.pos.col} ${it.msg}" }
}

class SyntaxTest : KorvaiTest() {
    @Test
    fun `core syntax from the spec`() = assertEquals(
        "hi, korvai\n12.0\n[2, 4, 6]\n(1, \"a\")",
        run(
            """
            val greeting = "hi, "
            fun greet(name: String): Unit / {Console} =
              Console.println(greeting + name)
            type Shape =
              | Circle(radius: Double)
              | Rect(w: Double, h: Double)
            fun area(s: Shape): Double = match s {
              Circle(r)  -> 3.14159 * r * r
              Rect(w, h) -> w * h
            }
            fun main(): Unit / {Console} = {
              greet("korvai")
              println(area(Rect(3.0, 4.0)).toString)
              val xs = [1, 2, 3].map { x -> x * 2 }
              println(xs.toString)
              println((1, "a").toString)
            }
            """,
        ),
    )

    @Test
    fun `braces after = are a block and in an argument are a function`() =
        assertEquals("3\n4", main("val a = { val b = 1; b + 2 }\nprintln(a.toString)\nprintln(twice({ 2 }).toString)", "fun twice(f) = f() + f()"))

    @Test
    fun `a new line ends a statement but not inside parentheses`() =
        assertEquals("(1, 2)\n3", main("val f = 1\n(f, 2)\nprintln((f, 2).toString)\nprintln((1\n + 2).toString)"))

    @Test
    fun `named arguments and defaults`() =
        assertEquals("P(1, 3)\nP(1, 2)", main("println(P(x = 1, y = 3).toString)\nprintln(P(1).toString)", "record P(x: Int, y: Int = x + 1)"))

    @Test
    fun `functions can be called as methods`() = assertEquals("7", main("println(3.plus(4).toString)", "fun plus(a, b) = a + b"))

    @Test
    fun `all name errors are reported at once`() = assertEquals(
        listOf(
            "2:3 unknown name 'foo'", "3:3 cannot assign to 'x': it is not a local var",
            "4:11 effect Console has no operation 'print'",
        ),
        errors("fun main() = {\n  foo()\n  x = 1\n  Console.print(1)\n}"),
    )

    @Test
    fun `a val cannot be assigned`() =
        assertEquals(listOf("3:3 cannot assign to 'x': it is a val"), errors("fun main() = {\n  val x = 1\n  x = 2\n}"))

    @Test
    fun `handlers must cover the effect`() = assertEquals(
        listOf("2:3 handler for S is missing put"),
        errors("fun f(b) =\n  handle b() with S { get() -> resume(1) }\neffect S { get(): Int; put(n: Int): Unit }"),
    )

    @Test
    fun `resume is only for clauses`() =
        assertEquals(listOf("1:14 'resume' can only be used in a handler clause"), errors("fun main() = resume(1)"))

    @Test
    fun `operations shared by two effects need a qualifier`() = assertEquals(
        listOf("3:14 'get' is ambiguous: write A.get or B.get"),
        errors("effect A { get(): Int }\neffect B { get(): Int }\nfun main() = get()"),
    )

    @Test
    fun `the head of an if or a match can have trailing lambdas`() {
        val top = """
            fun retry(f: () -> Boolean): Boolean = f()
            fun any(xs: List[Int], f: (Int) -> Boolean): Boolean = (xs.find(f)) != None
        """.trimIndent()
        for ((line, out) in listOf(
            "if [1].map { x -> x }.isEmpty { 1 } else { 2 }" to "2",
            "if [1, 2].find { x: Int -> x > 1 } == None {\n 1 } else { 2 }" to "2",
            "if false { 1 } else if true && any([3]) { x -> x > 2 } { 2 } else { 3 }" to "2",
            "if retry { true } { 1 } else { 2 }" to "1",
            "if any([1]) { x -> x > 0 } == true { 1 } else { 2 }" to "1",
            "match [1, 2].find { x -> x > 1 } {\n Some(x) -> x\n None -> 0 }" to "2",
            "match [1, 2].find { x ->\n x > 1\n } {\n Some(x) -> x\n None -> 0 }" to "2",
            "match [1, 2].map { x -> x }.size { 1 -> 1; _ -> 5 }" to "5",
            // Several in one head, and one in another.
            "match [1, 2].map { x -> x + 1 }.find { x -> x > 2 } { Some(x) -> x; None -> 0 }" to "3",
            "if any([1].map { x -> x + 1 }) { x -> x > 1 } && any([1]) { x -> x > 0 } { 1 } else { 2 }" to "1",
            "match [1].find { x -> x > 0 } { Some(_) -> if any([1]) { x -> x > 1 } { 1 } else { 2 }; None -> match [7].find { y -> y > 1 } { Some(z) -> z; None -> 0 } }" to "2",
            "match [1].find { x -> if any([x]) { y -> y > 0 } { true } else { false } } { Some(x) -> x; None -> 0 }" to "1",
            "if (match [1].find { x -> x > 0 } { Some(_) -> true; None -> false }) { 1 } else { 2 }" to "1",
            // A `->` follows a guard, so nothing else can begin with a brace there.
            "match 1 { n if any([n]) { x -> x > 0 } -> 1; _ -> 2 }" to "1",
            "match 1 { n if retry { n > 1 } -> 1; _ -> 2 }" to "2",
        )) assertEquals(out, main("println((${line}).toString)", top), line)
        assertEquals("yes", main("println(\"${'$'}{if any([1]) { x -> x > 0 } { \"yes\" } else { \"no\" }}\")", top))
    }

    @Test
    fun `what was right without a lambda in the head means the same`() {
        assertEquals("1\n[2]", main("if ([1].map { x -> x }.isEmpty) { println(\"0\") }\nprintln(\"1\")\nprintln((match 1 { x -> [x] }.map { x -> x + 1 }).toString)"))
        // The first brace opens the cases, although `f` could take a function.
        assertEquals("true", main("val f = 1\nprintln((match f { x -> [x] }.any { x -> x == 1 }).toString)", "fun any(xs: List[Int], f: (Int) -> Boolean): Boolean = xs.find(f) != None"))
    }

    @Test
    fun `mistakes around a lambda in a head are found where they are`() {
        fun error(line: String) = assertFailsWith<CompileErrors> { Korvai.load("test.krv", "fun main() = {\n$line\n}") }.errors.single()
        for ((line, at, msg) in listOf(
            Triple("if a { f( }", 11, "expected an expression but found '}'"),
            Triple("if a { 1 } else { f( }", 22, "expected an expression but found '}'"),
            Triple("match a { 1 -> [1]; _ -> [2 3] }.map { x -> x }", 29, "expected ']' but found '3'"),
            Triple("match a { x -> [2 3] }.map { x -> x }", 19, "expected ']' but found '3'"),
            Triple("match a { x -> f(\n }", 2, "expected an expression but found '}'"),
            Triple("match xs.find { x -> x > 1 } { Some(x) -> [2 3]; None -> 1 }", 46, "expected ']' but found '3'"),
            Triple("if xs.any { x -> x } { f( }", 27, "expected an expression but found '}'"),
            Triple("if xs.any { x -> [2 3] } { f() }", 21, "expected ']' but found '3'"),
        )) error(line).let { assertEquals(listOf(at, msg, null), listOf(it.pos.col, it.msg, it.fix), line) }
    }

    @Test
    fun `a match with one case after a function needs parentheses`() {
        fun error(line: String) = assertFailsWith<CompileErrors> { Korvai.load("test.krv", "fun main() = {\nval xs = [1, 2]\n$line\n}") }.errors.single().let { listOf<Any?>(it.pos.col, it.msg, it.fix) }
        val fix = "put the call in parentheses, as in match (f { x -> y }) { ... }"
        assertEquals(listOf<Any?>(24, "a function in braces cannot be passed here: the first '{' opens the body of the 'match'", fix), error("val d = match xs.map { x -> x + 1 } { l -> l.size }"))
        assertEquals("2", main("val xs = [1, 2]\nval d = match (xs.map { x -> x + 1 }) { l -> l.size }\nprintln(d.toString)"))
        // This is one that gives a function, and calls it.
        assertEquals("3", main("println((match 1 { n -> { f: (Int) -> Int -> f(n) } } { x -> x + 2 }).toString)"))
    }

    @Test
    fun `a function without parameters in front of an operator needs parentheses`() {
        val top = "fun slow(): Boolean = true\nfun main() = "
        fun error(line: String) = assertFailsWith<CompileErrors> { Korvai.load("test.krv", "$top$line") }.errors.single().let { listOf(it.pos.line, it.pos.col, it.msg, it.fix) }
        for (line in listOf(
            "if timeout(1.second) { slow() } == None { println(\"late\") }",
            "if timeout(1.second) { slow() } != Some(true) { println(\"late\") }",
            "if timeout(1.second) { slow() } != None && true { println(\"late\") }",
            "if timeout(1.second) { slow() } == None { println(\"late\") } else { () }",
        )) {
            assertEquals(listOf<Any?>(2, 35, "a function in braces cannot be passed here: '{' opens the body of the 'if'", "put the call in parentheses, as in if (f { x }) == y { ... }"), error(line), line)
            Korvai.load("test.krv", top + line.replace("timeout(1.second) { slow() }", "(timeout(1.second) { slow() })"))
        }
        // Odd, but right.
        Korvai.load("test.krv", "fun f(g: () -> Unit): Unit = g()\nfun main() = println((if true { () } == f { () }).toString)")
    }

    @Test
    fun `many heads with lambdas inside each other are read in no time`() {
        fun nested(depth: Int, inner: String): String = if (depth == 0) inner else "match f { x -> x } { y -> { ${nested(depth - 1, inner)} }; _ -> 1 }"
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(20)) {
            Parser(Lexer("test.krv", "fun f() = ${nested(40, "1")}").lex()).program()
            assertFailsWith<KorvaiError> { Parser(Lexer("test.krv", "fun f() = ${nested(40, "[2 3]")}").lex()).program() }
        }
    }

    /** In a program, as Kotlin would take it for its own. */
    private val d = "${'$'}{"

    @Test
    fun `strings can have values in them`() = assertEquals(
        """
        n = 3, 4
        P(1, "a") a ["a"] 1.5 true () 1s
        abc}d
        [2, 4] big }
        ${d}n} ${'$'}n ${'$'} ${'$'}${'$'} {n} ${'$'}3 \3
        s1
        3
        ("a", "x3")
        """.trimIndent(),
        main(
            """
            val n = 3
            val p = P(1, "a")
            println("n = ${d}n}, ${d}n + 1}")
            println("${d}p} ${d}p.name} ${d}[p.name]} ${d}1.5} ${d}true} ${d}()} ${d}1.second}")
            println("a${d}"b${d}"c" + "}"}"}d")
            println("${d}[1, 2].map { x -> x * 2 }} ${d}if n > 2 { "big" } else { "small" }} ${d}match n { 3 -> "}"; _ -> "{" }}")
            println("\${d}n} ${'$'}n ${'$'} ${'$'}${'$'} {n} ${'$'}${d}n} \\${d}n}")
            println(show("s") + show(1))
            println("€${d}n}€".size.toString)
            println(("a", "x${d}n}").toString)
            """,
            "record P(x: Int, name: String)\nfun show(x) = \"${d}x}\"",
        ),
    )

    @Test
    fun `values in strings are evaluated in order, with their effects`() {
        val f = "fun f(n: Int): String / {Console} = { println(\"f${d}n}\"); \"<${d}n}>\" }"
        assertEquals("f1\nf2\nf3\n<1>, <2><3>", main("println(\"${d}f(1)}, ${d}f(2)}\" + \"${d}f(3)}\")", f))
        assertEquals(listOf("1:26 Console.println performs Console, but 'f' must be pure"), errors("fun f(): String = \"ab ${d} println(\"x\") }\""))
    }

    @Test
    fun `mistakes in a string with values are reported where they are`() {
        val open = "this '${d}' has no '}' on the same line"
        for ((text, error) in listOf(
            "a ${d}} b" to "1:27 expected an expression between '${d}' and '}'",
            "a ${d}1 2} b" to "1:29 expected '}' but found '2'",
            "a ${d}b} c" to "1:27 unknown name 'b'",
            "a ${d}1 b" to "1:25 $open",
            "a ${d}\"b} c" to "1:25 $open",
            "a ${d}1 // x} c" to "1:25 $open",
            "a ${d}(1,\n2)} c" to "1:25 $open",
            "a \\q" to "1:22 unknown escape '\\q'",
        )) assertEquals(listOf(error), errors("fun main() = println(\"$text\")"), text)
        assertEquals(listOf("1:26 a pattern is fixed, so it cannot have '${d}' in it"), errors("fun main() = match \"a\" { \"${d}1}\" -> 1; _ -> 2 }"))
        assertEquals(listOf("1:6 the name of a test is fixed, so it cannot have '${d}' in it"), errors("test \"${d}1}\" { () }"))
    }

    @Test
    fun `the parser rejects try without finally`() = assertContains(errors("fun main() = try { 1 }")[0], "Fail handler")
}

class HandlerTest : KorvaiTest() {
    private val state = """
        effect State[S] { get(): S; put(s: S): Unit }
        fun runState[S, A, e](init: S, body: () -> A / {State[S] | e}): (A, S) / e = {
          var s = init
          handle body() with State[S] {
            get()    -> resume(s)
            put(n)   -> { s = n; resume(()) }
            return a -> (a, s)
          }
        }
        fun count(n) = if State.get() < n { State.put(State.get() + 1); count(n) }
    """

    @Test
    fun `deep handlers and the return clause`() = assertEquals("((), 50)", main("println(runState(0) { count(50) }.toString)", state))

    @Test
    fun `long resumed and recursive loops do not grow the stack`() =
        assertEquals("((), 100000)\ntrue", main("println(runState(0) { count(100000) }.toString)\nprintln(even(300000).toString)", "$state\nfun even(n) = if n == 0 { true } else { odd(n - 1) }\nfun odd(n) = if n == 0 { false } else { even(n - 1) }"))

    @Test
    fun `runaway recursion is a panic`() = assertEquals("stack overflow", panic("f(0)", "fun f(n) = 1 + f(n + 1)"))

    @Test
    fun `code after resume runs once the body is done`() = assertEquals(
        "body 1\nbody 2\nafter 2\nafter 1\n[1, 2]",
        main(
            """
            val r = handle { yieldTo(1); println("body 1"); yieldTo(2); println("body 2"); [] } with Gen {
              yieldTo(x) -> { val rest = resume(()); println("after " + x.toString); [x].concat(rest) }
            }
            println(r.toString)
            """,
            "effect Gen { yieldTo(x: Int): Unit }\nfun concat[A](a: List[A], b: List[A]): List[A] = b.fold(a) { acc, x -> acc.append(x) }",
        ),
    )

    @Test
    fun `abort runs finally blocks innermost first, after the clause`() {
        assertEquals(
            "clause\ninner\nouter\nrecovered x",
            main(
                """
                println(recover({
                  try { try { fail("x") } finally { println("inner") } } finally { println("outer") }
                }) { e -> { println("clause"); "recovered " + e } })
                """,
            ),
        )
    }

    @Test
    fun `a finally block can use the handler that is being aborted`() = assertEquals(
        "saved 7\nstopped",
        main(
            """
            println(handle { try { stop() } finally { save(7) } } with Ctl {
              stop() -> "stopped"
              save(n) -> { println("saved " + n.toString); resume(()) }
            })
            """,
            "effect Ctl { stop(): Nothing; save(n: Int): Unit }",
        ),
    )

    @Test
    fun `a body that was given up does not come to its return clause`() = assertEquals(
        // The `finally` block ends a `handle` in there with a value, after which the body could go on.
        "asked\nover\n1",
        main(
            """
            val r = handle {
              handle {
                try { p(1) } finally { println("over"); q(2); () }
              } with Q { q(n) -> n }
            } with P { p(n) -> { println("asked"); n }; return n -> { println("not this"); n } }
            println(r.toString)
            """,
            "effect P { p(n: Int): Int }\neffect Q { q(n: Int): Int }",
        ),
    )

    @Test
    fun `nothing in the body can hide that a clause has crashed`() {
        val decls = "effect P { p(n: Int): Int }"
        for (clause in listOf("resume(1 / n)", "{ Clock.sleep(1.millis); resume(1 / n) }", "if n == 0 { 1 / n } else { resume(n) }")) assertEquals(
            "division by zero",
            // The failure of the block does not count, as the timeout has come first, and the timeout gives a value.
            panic("handle { timeout(2.millis) { try { Clock.sleep(1.minute) } finally { p(0); () } }; println(\"not this\") } with P { p(n) -> $clause; return _ -> 1 }", decls),
        )
    }

    @Test
    fun `an operation in a timeout that its handler gives up is not a timeout`() = assertEquals(
        "7",
        main(
            "println((handle { val r = timeout(1.minute) { p(7) }; println(\"not this\"); 1 } with P { p(n) -> n }).toString)",
            "effect P { p(n: Int): Int }",
        ),
    )

    @Test
    fun `clauses that go on after resume without an end`() {
        assertEquals("stack overflow", panic("handle ticks(0) with Tick { tick() -> { val r = resume(1); r } }", "effect Tick { tick(): Int }\nfun ticks(n: Int): Unit / {Tick} = ticks(n + tick())"))
    }

    @Test
    fun `a clause performs effects in the handlers outside its own`() = assertEquals(
        "outer(inner(x))",
        main(
            """
            handle {
              handle { println(tag("x")) } with Tag { tag(s) -> resume(tag("inner(" + s + ")")) }
            } with Tag { tag(s) -> resume("outer(" + s + ")") }
            """,
            "effect Tag { tag(s: String): String }",
        ),
    )

    @Test
    fun `resume is one-shot`() = assertEquals(
        "resume was called twice",
        panic("handle { ask1() } with Ask { ask1() -> { resume(1); resume(2) } }", "effect Ask { ask1(): Int }"),
    )

    @Test
    fun `resume cannot be used after its clause`() = assertEquals(
        "resume was called after its handler clause returned",
        panic("val k = handle { ask1() } with Ask { ask1() -> { x -> resume(x)(x) }; return v -> { _ -> v } }\nk(1)", "effect Ask { ask1(): Int }"),
    )

    @Test
    fun `panics are not failures`() = assertEquals("division by zero", panic("recover({ 1 / (1 - 1) }) { _ -> 0 }"))

    /** Nobody can see in which order the vals are evaluated, so a program need not think of it. */
    @Test
    fun `vals can use those further down`() {
        val vals = """
            record R(n: Int, top: Int = limit)
            record L(n: Int) where n < limit
            val r = R(small())
            val l = L(4)
            val a = f() + 1
            val fs = [{ late }]
            val late = a * 2
            val limit = 5 + three
            fun small(): Int = three - 1
            fun f(n: Int = b): Int = n
            val b = 2
            val three = 3
            val even: (Int) -> Boolean = { n -> if n == 0 { true } else { odd(n - 1) } }
            val odd: (Int) -> Boolean = { n -> if n == 0 { false } else { even(n - 1) } }
        """.trimIndent()
        assertEquals("3 R(2, 8) L(4) 6 [6] true", main("println(\"${'$'}{a} ${'$'}{r} ${'$'}{l} ${'$'}{late} ${'$'}{fs.map { g -> g() }} ${'$'}{even(10)}\")", vals))
        // What only a type or an effect tells: the rules behind JSON and `copy`, and the default of an operation.
        for ((value, shown) in listOf(
            "recover({ \"{\\\"n\\\":3}\".parseJson[Small].toString }) { e -> e.message }" to "Small(3)",
            "recover({ tiny.copy(n = 7).toString }) { e -> e.message }" to "Small(7)",
            "(handle ask() with Ask { ask(n) -> resume(n + 1) }).toString" to "11",
        )) assertEquals(shown, main("println(v)", "val v = $value\nval tiny = Small(3)\nval limit = 5 + 5\nrecord Small(n: Int) where n < limit\neffect Ask { ask(n: Int = limit): Int }"))
        // Those that use each other only in functions, where the one that is further up needs the other at once.
        assertEquals("12", main("println(go(1).toString)", "val go: (Int) -> Int = add(step)\nval step: (Int) -> Int = { n -> if n > 10 { n } else { go(n + 1) } }\nfun add(f: (Int) -> Int): (Int) -> Int = { n -> f(n + 1) }"))
        fun error(vals: String) = assertFailsWith<CompileErrors> { main("()", vals) }.errors.joinToString("\n") { "${it.pos.line}:${it.pos.col} ${it.msg}" }
        assertEquals("1:1 'a' needs its own value before it has one", error("val a: Int = a + 1"))
        assertEquals("1:1 'a' and 'b' and 'c' need each other, so none of them can have its value first", error("val a: Int = b\nval b: Int = if true { 1 } else { c }\nval c: Int = [a].size"))
        // What functions do is only known when they run.
        assertEquals("'a' is used before it is defined", panic("()", "val a: Int = f()\nfun f(): Int = a + 1"))
    }

    @Test
    fun `what cannot work with values that are known is refused`() {
        fun errors(body: String, top: String = "") = try {
            main(body, top)
            emptyList()
        } catch (e: CompileErrors) {
            e.errors.map { it.msg }
        }
        val zero = "division by zero"
        for (e in listOf("1 / 0", "1 % 0", "1.second / 0", "5 / -0", "1 / none", "1 % again", "1.second / again"))
            assertEquals(listOf(zero), errors("println(($e).toString)", "val again = none\nval none = 0"), e)
        assertEquals(listOf(zero), errors("val n = 0\nval m = n\nprintln((1 / m).toString)"))
        assertEquals(listOf(zero), errors("if args().size == 0 { println((1 / 0).toString) }"))
        // Not where it can work.
        assertEquals(emptyList(), errors("println((1.0 / 0.0).toString)\nprintln((0 / 1).toString)"))
        assertEquals(emptyList(), errors("var n = 0\nn = 1\nprintln((1 / n).toString)", "val n = 0"))
        assertEquals(emptyList(), errors("[1].forEach { n -> println((1 / n).toString) }", "val n = 0"))
        assertEquals(emptyList(), errors("val n = 0\n{ val n = 1; println((1 / n).toString) }"))
        for (code in listOf("256", "code = -1", "high")) assertContains(errors("exit(\"no\", $code)", "val high = 300").single(), "an exit code is from 0 to 255, but this is ")
        assertEquals(emptyList(), errors("recover({ exit(\"no\", 255) }) { _: Exit -> () }"))
        assertEquals(emptyList(), errors("println(exit(\"no\", 256).toString)", "fun exit(s: String, n: Int): Int = s.size + n"))
        assertEquals(listOf("this pattern makes no sense: it has a ( without a )"), errors("println(\"a\".matches(form).toString)", "val form = \"(a\""))
        assertEquals(listOf("this pattern makes no sense: it has a ( without a )"), errors("val form = \"(a\"\nprintln(\"a\".matches(form).toString)"))
        assertEquals(listOf("there is no time zone \"Mars\""), errors("println(Clock.now().toDate(home).toString)", "val home = \"Mars\""))
    }

    @Test
    fun `failure in a clause of a direct handler ends its handle expression`() = assertEquals(
        "cleanup\ncaught no",
        main(
            """
            println(recover({
              handle { try { lookup("k").toString } finally { println("cleanup") } } with Db {
                lookup(k) -> if k == "ok" { resume(1) } else { fail("no") }
              }
            }) { e -> "caught " + e })
            """,
            "effect Db { lookup(k: String): Int }",
        ),
    )

    @Test
    fun `strings can be searched and cut`() = assertEquals(
        """
        (true, false, true, true, false, true)
        ["a", "", "b", ""]
        [""]
        ["a", "😀", "b"]
        []
        ["x.y"]
        ("a b", "")
        ("ell", "hello", "", "lo", "")
        ("b.b.", "aXb", "-a-")
        """.trimIndent(),
        main(
            """
            println(("hello".contains("ell"), "hello".contains("L"), "hello".startsWith("he"), "hello".endsWith("lo"), "lo".endsWith("hello"), "".contains("")).toString)
            println("a,,b,".split(",").toString)
            println("".split(",").toString)
            println("a😀b".split("").toString)
            println("".split("").toString)
            println("x.y".split("|").toString)
            println((" \t a b\n".trim, "  ".trim).toString)
            println(("hello".substring(1, 4), "hello".substring(-3, 99), "hello".substring(4, 2), "hello".substring(3, 9223372036854775807), "hello".substring(9, 12)).toString)
            println(("aba.".replace("a", "").replace("b", "b.b"), "a.b".replace(".", "X"), "a".replace("", "-")).toString)
            """,
        ),
    )

    @Test
    fun `strings become numbers`() = assertEquals(
        """
        [Some(42), Some(-7), Some(7), Some(9223372036854775807), None, None, None, None, None, None, None]
        [Some(1.5), Some(3.0), Some(-200.0), Some(0.0), None, None, None, None, None, None, None, None]
        [None, None, None, None]
        [false, false, false, true, true]
        true
        """.trimIndent(),
        main(
            """
            println(["42", "-7", "+7", "9223372036854775807", "9223372036854775808", "", "-", " 1", "1.0", "1_000", "٣"].map({ s -> s.toInt }).toString)
            println(["1.5", "3", "-2e2", "-0.0", "1e999", "", ".5", "1.", " 1.0", "1.0f", "0x1p3", "٣"].map({ s -> s.toDouble }).toString)
            val largest = "1.7976931348623157E308".toDouble.orElse { 0.0 }
            val xs = [0.1, 1.0 / 3.0, 0.000000000123, 123456789012.125, largest]
            println(["NaN", "Infinity", "-Infinity", "-1e999"].map({ s -> s.toDouble }).toString)
            println([0.0 / 0.0, 1.0 / 0.0, -1.0 / 0.0, 0.0, largest].map({ x -> x.isFinite }).toString)
            println((xs.map({ x -> x.toString.toDouble }) == xs.map({ x -> Some(x) })).toString)
            """,
        ),
    )

    @Test
    fun `standard input`() {
        // The end is no empty line, and stays the end.
        assertEquals("[Some(\"a\"), Some(\"\"), Some(\"b\"), None, None]", run("fun main() = println([1, 2, 3, 4, 5].map({ _ -> readLine() }).toString)", listOf("a", "", "b")))
    }

    /** What a program that prints its lines says if [input] is its standard input. */
    private fun reads(dir: File, input: File): Pair<String, String> {
        val err = File(dir, "err")
        val source = File(dir, "a.krv").also { it.writeText("fun lines(n: Int): Int / {Console} = match readLine() { Some(l) -> { println(\"[\" + l + \"]\"); lines(n + 1) }; None -> n }\nfun main() = println(lines(0).toString)") }
        val command = if (isNative) listOf(NATIVE_KORVAI) else listOf(System.getProperty("java.home") + "/bin/java", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-cp", System.getProperty("java.class.path"), "korvai.MainKt")
        val p = ProcessBuilder(listOf("sh", "-c", "exec \"\$@\" < '$input'", "sh") + command + listOf("run", source.path)).redirectError(err).start()
        val out = try {
            assertTrue(p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS), "it waits for ever")
            p.inputStream.readBytes().decodeToString().trim()
        } finally {
            p.destroyForcibly()
        }
        return out to err.readLines().filter { !it.startsWith("Picked up") }.joinToString("\n")
    }

    @Test
    fun `an input that is no text, or cannot be read, does not stop a program for ever`(@org.junit.jupiter.api.io.TempDir dir: File) {
        val input = File(dir, "in").also { it.writeBytes("ok\ncaf".toByteArray() + byteArrayOf(0xe9.toByte(), 10, 0xff.toByte(), 0xfe.toByte()) + "\nend".toByteArray()) }
        assertEquals("[ok]\n[caf\uFFFD]\n[\uFFFD\uFFFD]\n[end]\n4" to "", reads(dir, input))
        assertEquals("0" to "", reads(dir, File("/dev/null")))
        assertEquals("0" to "cannot read the input: Is a directory", reads(dir, dir))
    }
}

/** What compiling could get wrong: how values are held, order of evaluation, tail calls and the stack. */
class CompilerTest : KorvaiTest() {
    @Test
    fun `there is one zero`() = assertEquals(
        "(0.0, true, true, false, 0, Some(1), true, 0.0, 0.0)",
        main(
            """
            val z = 0.0 * id(-1.0)
            val m = emptyMap[Double, Int]().put(0.0, 1)
            println((z, z == 0.0, z <= 0.0 && z >= 0.0, z != 0.0, match z { 0.0 -> 0; _ -> 1 }, m.get(-id(0.0)), (z, 1) == (0.0, 1), id(-1.0) % 1.0, z / id(-1.0)).toString)
            """,
            "fun id[A](x: A): A = x",
        ),
    )

    @Test
    fun `long lists and strings are split up`() {
        val text = "\u20ac".repeat(70_000)
        assertEquals(
            "(9000, 9000, 70000, true)",
            main(
                """
                var n = 0
                val next = ({ n = n + 1; n })
                val xs = [${"next(), ".repeat(9_000)}]
                val s = "$text"
                println((xs.size, n, s.size, xs == [${(1..9_000).joinToString()}]).toString)
                """,
            ),
        )
    }

    @Test
    fun `code that is too large is an error with a position`() {
        val lines = List(8_000) { "  n = n + f(${it + 100_000})\n" }.joinToString("")
        val m = Korvai.load("test.krv", "fun f(n: Int): Int = n\nfun main() = {\n  var n = 0\n$lines  println(n.toString)\n}")
        assertContains(assertFailsWith<CompileErrors> { m.compiled }.message!!, "test.krv:2:1: error: this is too large to compile")
        assertContains(errors("fun f(${List(101) { "a$it: Int" }.joinToString()}) = 1").single(), "there can be at most 100 parameters")
        val most = List(100) { "a$it: Int" }.joinToString()
        assertEquals("99", run("fun f($most = 99): Int = a99\nfun main() = println(f(${(0..98).joinToString()}).toString)"))
    }

    @Test
    fun `numbers and booleans keep their values in every position`() = assertEquals(
        "(7, 2.5, true) [1, 2] Some(3) P(4, 0.5, false) 12 3.5 true\n-9223372036854775808 true false",
        main(
            """
            var n = 5
            val inc = { k -> n = n + k }
            inc(2)
            val d = 2.5
            println((n, d, n > 6 && !(d > 3.0)).toString + " " + [1, id(2)].toString + " " + Some(id(1) + 2).toString + " "
              + P(4, id(0.5), !id(true)).toString + " " + apply2({ a, b -> a * b }, 3, 4).toString + " " + P(1, 3.5, true).d.toString + " " + pick(P(1, 1.0, true)).toString)
            println((9223372036854775807 + 1).toString + " " + (0.0 / 0.0 == 0.0 / 0.0).toString + " " + (0.0 / 0.0 < 1.0 || 0.0 / 0.0 >= 1.0).toString)
            """,
            """
            record P(n: Int, d: Double, b: Boolean)
            fun id[A](x: A): A = x
            fun apply2[A, B, C](f: (A, B) -> C, a: A, b: B): C = f(a, b)
            fun pick(p: P): Boolean = match p { P(1, _, b) -> b; P(_, d, _) if d > 2.0 -> true; _ -> false }
            """,
        ),
    )

    @Test
    fun `arguments run in the order written, then the defaults`() = assertEquals(
        "b\na\nd\n(1, 2, 3)\n(5, 6, 11)",
        main(
            """
            println(f(b = say("b", 2), a = say("a", 1), c = say("d", 3)).toString)
            println(f(5, 6).toString)
            """,
            """
            fun say(s: String, n: Int): Int / {Console} = { println(s); n }
            fun f(a: Int, b: Int = a + 1, c: Int = a + b): (Int, Int, Int) = (a, b, c)
            """,
        ),
    )

    @Test
    fun `functions with many parameters work as values`() = assertEquals(
        "15 21 E(1, 2, 3, 4, 5)",
        main(
            """
            val base = 6
            val g = { a, b, c, d, e -> a + b + c + d + e + base }
            println(use(sum5).toString + " " + use(g).toString + " " + use(E).toString)
            """,
            """
            type E = E(a: Int, b: Int, c: Int, d: Int, e: Int)
            fun sum5(a: Int, b: Int, c: Int, d: Int, e: Int): Int = a + b + c + d + e
            fun use[R](f: (Int, Int, Int, Int, Int) -> R): R = f(1, 2, 3, 4, 5)
            """,
        ),
    )

    @Test
    fun `loops made of tail calls capture fresh variables`() = assertEquals(
        "[3, 2, 1] [30, 20, 10]",
        main(
            "println(collect(3, []).map { f -> f() }.toString + \" \" + cells(3, []).map { f -> { f(); f() } }.toString)",
            """
            fun collect(n: Int, fs: List[() -> Int]): List[() -> Int] = if n == 0 { fs } else { collect(n - 1, fs.append({ n })) }
            fun cells(n: Int, fs: List[() -> Int / {Mutation}]): List[() -> Int / {Mutation}] =
              if n == 0 { fs } else { var x = n * 5; cells(n - 1, fs.append({ x = x + n * 5 / 2 * 0; x = x; x * 2 })) }
            """,
        ),
    )

    @Test
    fun `swapping arguments in a self call`() =
        assertEquals("(2, 1)", main("println(swap(3, 1, 2).toString)", "fun swap(n: Int, a: Int, b: Int): (Int, Int) = if n == 0 { (a, b) } else { swap(n - 1, b, a) }"))

    /** Nor does resuming, but only a continuation can wait for the rest of the body off the stack. */
    @Test
    fun `tail calls of every kind take no stack`() = assertEquals(
        "true\n0\n0\ndone",
        main(
            """
            println(even(1000000).toString)
            println(through({ n -> n }, 1000000).toString)
            println(viaLambda(1000000).toString)
            println(handle { ticks(200000); "done" } with Tick { tick() -> { val u = resume(()); u } })
            """,
            """
            effect Tick { tick(): Unit }
            fun ticks(n: Int): Unit / {Tick} = if n > 0 { tick(); ticks(n - 1) }
            fun even(n: Int): Boolean = if n == 0 { true } else { odd(n - 1) }
            fun odd(n: Int): Boolean = if n == 0 { false } else { even(n - 1) }
            fun through(f: (Int) -> Int, n: Int): Int = if n == 0 { f(0) } else { apply({ m -> through(f, m) }, n - 1) }
            fun apply(f: (Int) -> Int, n: Int): Int = f(n)
            fun viaLambda(n: Int): Int = { val g = { m -> if m == 0 { 0 } else { viaLambda(m - 1) } }; g(n) }
            """,
        ),
    )

    @Test
    fun `a full stack is a panic, whatever filled it`() {
        // The interpreter gets as deep, and takes longer for it.
        val (often, step) = if (INTERPRET) 20 to 5_000 else 200 to 500
        val out = main(
            """
            [0, 1, 2, 3].forEach { kind -> {
              var died = 0
              var i = 0
              count(if kind == 3 { ${often / 20} } else { $often }, { n -> {
                val sink = spawn("sink") { drain(0) }
                val a = spawn("w") { if kind == 3 { flood(sink, n * 40) } else { once(kind, 1000 + n * $step) }; () }
                watch(a) { e -> match e { Down(Crashed(_)) -> 1; _ -> 0 } }
                died = died + receive()
              } })
              println((died > 0).toString)
            } }
            """,
            """
            effect Gen { emit(n: Int): Int }
            fun drain(n: Int): Unit / {Actor[Int]} = drain(n + receive())
            fun flood(to: Ref[Int], pause: Int): Int / {Actors} = if pause > 0 { 1 + flood(to, pause - 1) } else { send(to, 1); 1 + flood(to, 1) }
            fun count[e](n: Int, f: (Int) -> Unit / e): Unit / e = if n > 0 { f(n); count(n - 1, f) }
            fun pad(k: Int): Int / {Gen} = if k == 0 { emit(1) } else { 1 + pad(k - 1) }
            fun plain(k: Int, f: () -> Int): Int = if k == 0 { f() } else { 1 + plain(k - 1, f) }
            fun once(kind: Int, k: Int): Int =
              if kind == 0 { handle pad(k) with Gen { emit(n) -> { val r = resume(n); r } } }
              else { if kind == 1 { handle pad(k) with Gen { emit(n) -> if n < 0 { 0 } else { resume(n) } } }
              else { plain(k, { handle emit(1) with Gen { emit(n) -> { val r = resume(n); r } } }) } }
            """,
        )
        // Only the recursion without an end is too deep.
        assertEquals("false\nfalse\nfalse\ntrue", out)
    }

    @Test
    fun `an actor can wait for a message at any depth`() = assertEquals(
        "false\ntrue",
        main(
            """
            var died = 0
            var lived = 0
            count(300, { n -> {
              val a = spawn("w") { deep(n * 200); () }
              watch(a) { e -> match e { Down(Crashed(_)) -> 1; _ -> 0 } }
              if n < 150 { Clock.sleep(1.millis) }
              send(a, 1)
              if receive() == 1 { died = died + 1 } else { lived = lived + 1 }
            } })
            println((died > 0).toString)
            println((lived > 0).toString)
            """,
            """
            fun count[e](n: Int, f: (Int) -> Unit / e): Unit / e = if n > 0 { f(n); count(n - 1, f) }
            fun deep(k: Int): Int / {Actor[Int]} = if k == 0 { receive() } else { 1 + deep(k - 1) }
            """,
        ),
    )

    @Test
    fun `a deterministic run survives a full stack`() {
        val out = main(
            """
            var died = 0
            count(150, { n -> {
              val a = spawn("w") { Runtime.deterministic(n).run { scope { par([1, 2]) { i -> deep(500 + n * 200) } } }; () }
              watch(a) { e -> match e { Down(Crashed(_)) -> 1; _ -> 0 } }
              died = died + receive()
            } })
            println((died > 0).toString)
            """,
            """
            fun count[e](n: Int, f: (Int) -> Unit / e): Unit / e = if n > 0 { f(n); count(n - 1, f) }
            fun deep(k: Int): Int / {Clock} = if k == 0 { Clock.sleep(1.millis); 0 } else { 1 + deep(k - 1) }
            """,
        )
        assertEquals("false", out)
    }

    @Test
    fun `the same program gives the same classes`() {
        val source = (1..40).joinToString("\n") { "fun f$it(n: Int): Int = [n].map { x -> x + $it }.size + ${1000 + it}" } + "\nfun main() = ()"
        val (a, b) = List(2) { Korvai.load("test.krv", source).compiled.bytes }
        assertTrue(a.contentEquals(b))
    }

    @Test
    fun `a function can use any number of variables from outside`() {
        val vals = (1..150).joinToString("\n") { "val i$it = $it; val d$it = 0.5; val s$it = \"a\"" }
        fun all(name: String) = (1..150).joinToString(", ", "[", "]") { "$name$it" }
        val body = """
            $vals
            var n = 0
            try { println("${'$'}{${all("i")}.fold(0) { a, b -> a + b }}") } finally {
              n = n + 1
              println("${'$'}{${all("d")}.fold(0.0) { a, b -> a + b }} ${'$'}{${all("s")}.size} ${'$'}{n}")
            }
            val f = ({ k: Int ->
              n = n + k
              "${'$'}{${all("i")}.fold(k) { a, b -> a + b }} ${'$'}{${all("d")}.size} ${'$'}{${all("s")}.size} ${'$'}{n}"
            })
            println(f(1))
        """
        assertEquals("11325\n75.0 150 1\n11326 150 150 2", main(body))
    }

    @Test
    fun `there is one zero in literals too`() = assertEquals(
        "true zero Some(1) Infinity",
        main("val z = match -0.0 { 0.0 -> \"zero\"; _ -> \"other\" }\nprintln(\"${'$'}{-0.0 == 0.0} ${'$'}{z} ${'$'}{emptyMap().put(-0.0, 1).get(0.0)} ${'$'}{1.0 / -0.0}\")"),
    )

    @Test
    fun `a build does not replace the program's source`(@org.junit.jupiter.api.io.TempDir dir: File) {
        val source = File(dir, "server").also { it.writeText("fun main() = ()") }
        File(dir, "lib").mkdir()
        assertEquals("it is one of the files that the program is made from", unwritable(listOf(source), source))
        assertEquals("it is one of the files that the program is made from", unwritable(listOf(source), File(dir, "lib/../server")))
        val module = File(dir, "lib/module.krv").also { it.writeText("") }
        assertEquals("it is one of the files that the program is made from", unwritable(listOf(source, module), module))
        assertEquals("it is a folder", unwritable(listOf(source), File(dir, "lib")))
        assertEquals(null, unwritable(listOf(source), File(dir, "server.jar")))
        File(dir, "old").writeText("")
        assertEquals(null, unwritable(listOf(source), File(dir, "old")))
    }

    @Test
    fun `a built jar runs on its own`(@org.junit.jupiter.api.io.TempDir dir: File) {
        fun java(jar: File): Triple<Int, String, String> {
            val p = ProcessBuilder((System.getProperty("java.home") ?: System.getenv("JAVA_HOME")) + "/bin/java", "-jar", jar.path).directory(dir)
                .redirectError(File(dir, "err")).redirectOutput(File(dir, "out")).start()
            return Triple(p.waitFor(), File(dir, "out").readText().trim(), File(dir, "err").readText())
        }
        val lib = "pub val base: Int = twice(20)\npub fun twice(n: Int): Int = n * 2"
        val good = Korvai.load("app.krv", "import util.lib.{base, twice}\nval n = base + 1\nfun main() = { println(twice(n).toString); println(recover({ fail(\"no\") }) { e -> e }) }") {
            if (it == listOf("util", "lib")) "util/lib.krv" to lib else null
        }
        val jar = File(dir, "app.jar")
        buildJar(good, Korvai.prelude, jar, "app")
        assertEquals(0 to "82\nno", java(jar).let { it.first to it.second })
        // Or a native node would go on using old addresses.
        val settings = java.util.jar.JarFile(jar).use { j -> j.getInputStream(j.getEntry("META-INF/native-image/korvai/app/native-image.properties")).readBytes().decodeToString() }
        assertContains(settings, "--initialize-at-run-time=sun.net.InetAddressCachePolicy")
        val again = File(dir, "again.jar")
        buildJar(good, Korvai.prelude, again, "app")
        assertTrue(jar.readBytes().contentEquals(again.readBytes()))

        buildJar(Korvai.load("bad.krv", "fun main() = {\n  val zero = [].size\n  println((1 / zero).toString)\n}"), Korvai.prelude, jar, "app")
        val (code, _, err) = java(jar)
        assertEquals(1, code)
        assertTrue("division by zero (at bad.krv:3:" in err, err)
    }

    @Test
    fun `both engines run the same schedules`() {
        val module = Korvai.load("test.krv", """
            type M = Go(r: Ref[Int]) | Boom
            fun w(n: Int): Unit / {Actor[M], Actors, Clock, Random, Fail[String]} = match receive() {
              Go(r) -> { Clock.sleep(Random.nextInt(50).millis); send(r, n); w(n + 1) }
              Boom -> fail("boom")
            }
            val k: ChildKey[M] = childKey("w")
            effect Count { count(): Int }
            fun scenario() = {
              val sup = spawn("sup") { supervise(OneForOne(5, 10.seconds), [child(k, { w(0) })]) }
              val c = findChild(sup, k, 1.second)
              var n = 0
              val xs = handle par([1, 2, 3, 4]) { i -> {
                if i == 3 { send(c, Boom) }
                Clock.sleep(Random.nextInt(9).millis)
                (i, recover({ ask(c, { r -> Go(r) }, 90.millis) }) { _ -> -1 }, count(), Clock.now())
              } } with Count { count() -> { n = n + 1; Clock.sleep(1.millis); resume(n) } }
              (xs, n, Random.nextInt(1000))
            }
            fun upTo(n: Int, acc: List[Int]): List[Int] = if n == 0 { acc } else { upTo(n - 1, acc.append(n)) }
            fun main() = handle all() with e: AskError -> println(e.toString)
            fun all() = upTo(100, []).forEach { s -> println(Runtime.deterministic(s).run { scenario() }.toString) }
        """)
        fun output(interpret: Boolean) = ByteArrayOutputStream().also { Korvai.program(module, Host(PrintStream(it)), interpret).runMain() }.toString()
        val compiled = output(false)
        assertEquals(output(true), compiled)
        assertEquals(100, compiled.trim().lines().size)
    }
}

/** Handlers whose body started other fibers, which then need a handler that belongs to somebody else's thread. */
class SharedHandlerTest : KorvaiTest() {
    private val state = """
        effect St { get(): Int; put(n: Int): Unit; log(s: String): Unit }
        fun st[A, e](n: Int, body: () -> A / {St | e}): A / {Console | e} = {
          var s = n
          handle body() with St {
            get() -> resume(s)
            put(n) -> { s = n; resume(()) }
            log(m) -> { println(m); s = s + 1; resume(()) }
          }
        }
        effect Ask { ask1(): Int }
    """

    @Test
    fun `a clause fails while other fibers wait for the handler`() {
        val log = """
            effect Log { put(s: String): Unit; no(): Int; clean(): Unit }
            fun upTo(n: Int): List[Int] = if n == 0 { [] } else { upTo(n - 1).append(n) }
            // How often put() has run after no() has failed, and whether the `finally` blocks were still served.
            fun one(k: Int): String / {Fiber, Clock} = {
              var failed = false
              var late = 0
              var cleaned = 0
              val r = recover({
                sleep(0.millis)
                handle par(upTo(k)) { n -> try { if n == 2 { no() } else { put("a"); 1 } } finally { clean() } } with Log {
                  put(s) -> { if failed { late = late + 1 }; resume(()) }
                  no() -> { failed = true; fail("no") }
                  clean() -> { cleaned = cleaned + 1; resume(()) }
                }
                "ended"
              }) { e -> e }
              "${'$'}{r} ${'$'}{late} ${'$'}{cleaned > 0}"
            }
        """
        assertEquals("0", main("println(upTo(200).filter { _ -> one(5) != \"no 0 true\" }.size.toString)", log))
        assertEquals("no 0 true", main("println(one(300))", log))
        assertEquals("0", main("println(upTo(300).filter { seed -> Runtime.deterministic(seed).run { one(4) } != \"no 0 true\" }.size.toString)", log))
    }

    /** By its type `recover` does not pause here. */
    @Test
    fun `a run inside a handler inside a function whose type does not show it`() {
        val log = """
            effect Log { put(s: String): Unit; all(): List[String]; twice(): Int; no(): Int }
            fun keep[A, e](body: () -> A / {Log | e}): A / {Fail[String] | e} = {
              var xs = []
              handle body() with Log {
                put(s) -> { xs = xs.append(s); resume(()) }
                all() -> resume(xs)
                twice() -> { val a = resume(2); xs = []; a }
                no() -> fail("no")
              }
            }
            effect Out { out(): Int }
            fun upTo(n: Int): List[Int] = if n == 0 { [] } else { upTo(n - 1).append(n) }
        """
        for (rt in listOf("Runtime.live", "Runtime.deterministic(1)")) {
            fun inside(body: String) = "recover({ keep { $rt.run { $body } } }) { e -> \"failed: ${'$'}{e}\" }"
            assertEquals(
                "[\"a\"]\n300\nfailed: no\nfailed: no\nfailed: x\n2",
                main(
                    """
                    println(${inside("put(\"a\"); all().toString")})
                    println(${inside("par(upTo(300)) { n -> put(\"a\") }; all().size.toString")})
                    println(${inside("put(\"a\"); no().toString")})
                    println(${inside("par(upTo(300)) { n -> if n == 7 { no() } else { put(\"a\"); 1 } }; \"\"")})
                    println(${inside("put(\"a\"); if all().size == 1 { fail(\"x\") } else { \"\" }")})
                    println(${inside("twice().toString")})
                    """,
                    log,
                ),
            )
            // Others need a handler that is further out, whose frames are still on the stack. Its clause has to take turns, or they
            // would run it themselves.
            assertEquals(
                "100 100 100",
                main(
                    """
                    var turns = 0
                    val r = handle scope {
                      val others = fork { upTo(100).map { i -> out() }.size }
                      val n = upTo(100).map { i -> ${inside("put(\"a\"); all().size.toString")} }.filter { x -> x == "1" }.size
                      "${'$'}{n} ${'$'}{others.join()}"
                    } with Out { out() -> { turns = turns + 1; resume(1) } }
                    println("${'$'}{r} ${'$'}{turns}")
                    """,
                    log,
                ),
            )
            // It is asked while it is in there, and has nothing to do afterwards but to wait for who has asked.
            assertEquals(
                "1 7",
                main(
                    """
                    var turns = 0
                    val r = handle scope {
                      val other = fork { Clock.sleep(5.millis); out() }
                      val n = ${inside("Clock.sleep(20.millis); put(\"a\"); all().size.toString")}
                      "${'$'}{n} ${'$'}{other.join()}"
                    } with Out { out() -> { turns = turns + 1; resume(turns + 6) } }
                    println(r)
                    """,
                    log,
                ),
            )
        }
        assertEquals("[\"a\"]", main("println(Runtime.deterministic(1).run { recover({ keep { Runtime.live().run { put(\"a\"); all().toString } } }) { e -> e } })", log))
    }

    @Test
    fun `a fiber is asked for two of its handlers at once`() = assertEquals(
        "0",
        main(
            """
            var wrong = 0
            count(100, { seed -> Runtime.deterministic(seed).run {
              var x = 0
              var y = 0
              handle par([1, 2, 3, 4]) { i -> if i % 2 == 0 { a() } else { b() } } with B { b() -> { x = x + 1; resume(x) } } with A { a() -> { y = y + 1; resume(y) } }
              if x != 2 || y != 2 { wrong = wrong + 1 }
            } })
            println(wrong.toString)
            """,
            """
            effect A { a(): Int }
            effect B { b(): Int }
            fun count[e](n: Int, f: (Int) -> Unit / e): Unit / e = if n > 0 { f(n); count(n - 1, f) }
            """,
        ),
    )

    @Test
    fun `a body moves from fiber to fiber while something in it waits`() = assertEquals(
        // What the inner body waits for wakes the first fiber that had it.
        "0",
        main(
            """
            var wrong = 0
            count(100, { seed -> Runtime.deterministic(seed).run {
              if once() != [3, 3, 3] { wrong = wrong + 1 }
            } })
            println(wrong.toString)
            """,
            """
            effect P { p(): Int }
            effect Q { q(): Int }
            fun once(): List[Int] / {Fiber, Clock} =
              handle par([1, 2, 3]) { _ -> scope { val a = fork { p() }; val b = fork { q() }; join(a) + join(b) + p() } }
                with P { p() -> scope { val t = fork { resume(1) }; join(t) } }
                with Q { q() -> scope { val t = fork { resume(1) }; join(t) } }
            fun count[e](n: Int, f: (Int) -> Unit / e): Unit / e = if n > 0 { f(n); count(n - 1, f) }
            """,
        ),
    )

    @Test
    fun `other fibers go on with a body whose inner handler is in its clause`() = assertEquals(
        // The clause of the inner handler performs p while its own body waits for `resume`, and another fiber takes over both.
        "again 5\n2\n6",
        main(
            """
            println((handle {
              handle { try { q(1) } finally { q(5); () } } with Q { q(n) -> { if n == 5 { println("again 5") }; p(n) } }
            } with P { p(n) -> scope { val t = fork { resume(n + 1) }; join(t) } }).toString)
            println((handle {
              handle q(1) + p(2) with Q { q(n) -> try { resume(n + p(1)) } finally { p(0); () } }
            } with P { p(n) -> scope { val t = fork { resume(n + 1) }; join(t) } }).toString)
            """,
            "effect P { p(n: Int): Int }\neffect Q { q(n: Int): Int }",
        ),
    )

    @Test
    fun `a fiber can end the body while that is in a finally block`() = assertEquals(
        // The block goes on to its end, and the clause's result counts. It waits for the clause and not for some time, as after a stall
        // of the JVM two times are over at once.
        "started\ngiven up\nended\n5",
        main(
            """
            var over = false
            handle {
              println((handle scope {
                val t = fork { Clock.sleep(20.millis); p(5) }
                timeout(1.millis) { try { Clock.sleep(1.minute) } finally { println("started"); untilOver(5000); println("ended") } }
                println("not this")
                join(t)
              } with P { p(n) -> { println("given up"); setOver(); n } }).toString)
            } with Over { setOver() -> { over = true; resume(()) }; isOver() -> resume(over) }
            """,
            """
            effect P { p(n: Int): Int }
            effect Over { setOver(): Unit; isOver(): Boolean }
            fun untilOver(tries: Int): Unit / {Over, Clock} = if tries > 0 && !isOver() { Clock.sleep(1.millis); untilOver(tries - 1) }
            """,
        ),
    )

    @Test
    fun `clauses of every kind for twenty fibers at once`() = assertEquals(
        "(40, 230) (40, 230) (40, 230) (16, 44) 24 500 true",
        main(
            """
            var a = 0
            val ra = handle total(20) with Add { add(n) -> { a = a + n; resume(1) }; end(n) -> n }
            var b = 0
            val rb = handle total(20) with Add { add(n) -> { val r = resume(1); b = b + n; r }; end(n) -> n }
            var c = 0
            val rc = handle total(20) with Add { add(n) -> { c = c + n; Clock.sleep(1.millis); resume(1) }; end(n) -> n }
            var d = 0
            val rd = handle total(8) with Add { add(n) -> { d = d + n; scope { val t = fork { resume(1) }; join(t) } }; end(n) -> n }
            var e = 0
            val re = handle {
              handle sum(par(upTo(12)) { n -> add(n) + out(n) }) with Add { add(n) -> { val r = resume(out(1)); r }; end(n) -> n }
            } with Out { out(n) -> { e = e + 1; scope { val t = fork { resume(1) }; join(t) } } }
            val rf = handle sum(par(upTo(20)) { n -> try { if n == 7 { end(500) } else { add(n) } } finally { add(1); () } })
              with Add { add(n) -> resume(1); end(n) -> n }
            var opened = 0
            var closed = 0
            handle timeout(5.millis) { par(upTo(20)) { n -> { add(0); try { Clock.sleep(1.minute) } finally { end(0); () } } } } with Add {
              add(n) -> { opened = opened + 1; resume(1) }
              end(n) -> { closed = closed + 1; resume(1) }
            }
            println("${'$'}{(ra, a)} ${'$'}{(rb, b)} ${'$'}{(rc, c)} ${'$'}{(rd, d)} ${'$'}{re} ${'$'}{rf} ${'$'}{opened == closed}")
            """,
            """
            effect Add { add(n: Int): Int; end(n: Int): Int }
            effect Out { out(n: Int): Int }
            fun upTo(n: Int): List[Int] = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20].filter { x -> x <= n }
            fun sum(xs: List[Int]): Int = xs.fold(0) { a, b -> a + b }
            fun total(n: Int): Int / {Add, Fiber, Clock} = sum(par(upTo(n)) { i -> { if i % 3 == 0 { Clock.sleep(1.millis) }; add(i) + add(1) } })
            """,
        ),
    )

    @Test
    fun `clauses that change a var through a function take turns`() = assertEquals(
        "20000\n20000\n20000",
        main(
            """
            var a = 0
            val next = ({ a = a + 1; a })
            handle { ticks() } with Tick { tick() -> resume(next()) }
            println(a.toString)
            var b = 0
            drive({ b = b + 1; b })
            println(b.toString)
            var c = 0
            val box = Box({ c = c + 1; c })
            handle { ticks() } with Tick { tick() -> match box { Box(f) -> resume(f()) } }
            println(c.toString)
            """,
            """
            effect Tick { tick(): Int }
            record Box(f: () -> Int / {Mutation})
            fun count[e](n: Int, f: () -> Int / e): Unit / e = if n > 0 { f(); count(n - 1, f) }
            fun ticks(): Unit / {Tick, Fiber} = { par([1, 2, 3, 4]) { _ -> count(5000, { tick() }) }; () }
            fun drive(next: () -> Int / {Mutation}): Unit / {Fiber, Mutation} = handle { ticks() } with Tick { tick() -> resume(next()) }
            """,
        ),
    )

    @Test
    fun `a busy body still lets others in`() = assertEquals(
        "7",
        main("st(0) { scope { fork { put(7) }; spin() }; println(get().toString) }", state + "fun spin(): Unit / {St} = if get() == 0 { spin() }"),
    )

    @Test
    fun `a blocked body still lets others in`() = assertEquals(
        "from a fiber\n101",
        main("st(0) { par([1]) { _ -> { log(\"from a fiber\"); put(get() + 100) } }; println(get().toString) }", state),
    )

    @Test
    fun `others reach outer handlers through inner ones`() = assertEquals(
        "15",
        main(
            """
            st(0) {
              handle {
                handle { par([3]) { i -> put(get() + ask1() * i) }; () } with Ask { ask1() -> { val r = resume(2); r } }
              } with Fail[Int] { fail(e) -> println(e.toString) }
              put(get() + 9)
              println(get().toString)
            }
            """,
            state,
        ),
    )

    @Test
    fun `an operation of another fiber can end the handler`() = assertEquals(
        "cleanup\nstopped",
        main(
            """
            println(handle {
              try { par([1]) { _ -> stop() }; Clock.sleep(1.minute); "not reached" } finally { println("cleanup") }
            } with Stop { stop() -> "stopped" })
            """,
            "effect Stop { stop(): Unit }",
        ),
    )

    @Test
    fun `resume can be called by another fiber`() = assertEquals(
        "(2, 3)",
        main("println((handle (ask1() + ask1(), 3) with Ask { ask1() -> scope { join(fork { resume(ask2) }) } }).toString)", "effect Ask { ask1(): Int }\nval ask2 = 1"),
    )

    @Test
    fun `resume can be called inside another handler or function`() = assertEquals(
        "caught 3\ncaught 4",
        handled("Int", 
            """
            fun1(3)
            fun2(4)
            """,
            """
            effect Ask { ask1(): Int }
            fun body(): String / {Ask, Fail[Int]} = fail(ask1())
            fun fun1(n: Int) = println(handle body2() with Ask { ask1() -> handle resume(n) with Fail[Int] { fail(e) -> "caught " + e.toString } })
            fun fun2(n: Int) = println(handle body2() with Ask { ask1() -> recover({ resume(n) }) { e -> "caught " + e.toString } })
            fun body2(): String / {Ask, Fail[Int]} = body()
            """,
        ),
    )

    @Test
    fun `many fibers share a handler that blocks`() = assertEquals(
        "4950",
        main(
            """
            var total = 0
            handle { par(upTo(100, [])) { i -> add(i) }; () } with Sum { add(n) -> { Clock.sleep(1.millis); total = total + n; resume(()) } }
            println(total.toString)
            """,
            """
            effect Sum { add(n: Int): Unit }
            fun upTo(n: Int, acc: List[Int]): List[Int] = if n == 0 { acc } else { upTo(n - 1, acc.append(n - 1)) }
            """,
        ),
    )
}

class FiberTest : KorvaiTest() {
    @Test
    fun `par joins in order`() = assertEquals(
        "[3, 2, 1]", main("println(par([3, 2, 1]) { n -> { Clock.sleep((n * 10).millis); n } }.toString)"),
    )

    @Test
    fun `a scope waits for tasks nobody joined`() =
        assertEquals("task\ndone", main("scope { fork { Clock.sleep(30.millis); println(\"task\") }; () }\nprintln(\"done\")"))

    @Test
    fun `a failing task cancels its siblings and the scope body, and the scope re-raises`() = assertEquals(
        "sibling cleanup\nbody cleanup\ncaught bad".lines().toSet(),
        main(
            """
            println(recover({ scope {
              fork { try { Clock.sleep(1.minute) } finally { println("sibling cleanup") } }
              fork { Clock.sleep(20.millis); fail("bad") }
              try { Clock.sleep(1.minute) } finally { println("body cleanup") }
              "finished"
            } }) { e -> "caught " + e })
            """,
        ).lines().also { assertEquals("caught bad", it.last()) }.toSet(),
    )

    @Test
    fun `cancellation cannot be recovered`() = assertEquals(
        "None",
        main(
            """
            println(scope {
              val t = fork { recover({ Clock.sleep(1.minute); fail("x") }) { _ -> "swallowed" } }
              cancel(t)
              joinOption(t)
            }.toString)
            """,
        ),
    )

    @Test
    fun `joining a cancelled task is a panic`() =
        assertContains(panic("scope { val t = fork { Clock.sleep(1.minute) }; cancel(t); join(t) }"), "joined a task that was cancelled")

    @Test
    fun `finally blocks can block while cancelled`() = assertEquals(
        "flushed\nend",
        main("scope {\n val t = fork { try { Clock.sleep(1.minute) } finally { Clock.sleep(10.millis); println(\"flushed\") } }\n Clock.sleep(20.millis)\n cancel(t)\n}\nprintln(\"end\")"),
    )

    @Test
    fun `a crash in a finally block does not replace what came first, and is reported`() {
        fun prints(body: String, out: String) = run("fun crash(s: String): Unit = assert(false, s)\nfun main() = {\n$body\n}", emptyList()) { o, e ->
            assertEquals(out, o.trimEnd())
            assertEquals("a 'finally' block crashed: cleanup", e.trim().replace(Regex(" \\(at .*"), ""))
        }
        val sibling = "fork { try { Clock.sleep(1.minute) } finally { crash(\"cleanup\") } }; Clock.sleep(20.millis)"
        prints("println(recover({ scope { $sibling; fork { fail(\"first\") }; Clock.sleep(1.minute); \"\" } }) { e -> e })", "first")
        prints("println(recover({ scope { $sibling; fail(\"body\") } }) { e -> e })", "body")
        // The scope itself is cancelled.
        prints("scope { val t = fork { scope { $sibling; Clock.sleep(1.minute) } }; Clock.sleep(50.millis); cancel(t) }\nprintln(\"end\")", "end")
        // A handler discards its body.
        prints("println(recover({ try { fail(\"x\") } finally { crash(\"cleanup\") } }) { e -> e })", "x")
        // An actor is stopped.
        prints("spawn(\"a\") { try { Clock.sleep(1.minute) } finally { crash(\"cleanup\") } }; Clock.sleep(20.millis); println(\"end\")", "end")
    }

    @Test
    fun `fork needs a scope`() {
        // Where nobody can have called it from one, the compiler says so. Everywhere else it is a panic.
        val wrong = "fork can only be used inside a scope, which waits for the fiber"
        for (source in listOf("fun main() = { fork { 1 }; () }", "fun main() = if 1 < 2 { val t = fork { 1 }; join(t); () }", "test \"a\" { fork { 1 }; () }", "effect L { l(): Unit }\nfun main() = { handle { fork { 1 }; () } with L { l() -> () } }"))
            assertEquals(listOf(wrong), errors(source).map { it.substringAfter(" ") }, source)
        assertEquals("fork can only be used inside a scope", panic("f(); ()", "fun f(): Task[Int] / {Fiber} = fork { 1 }"))
        assertEquals("1 2 3", main("val a = scope { join(fork { 1 }) }\nval b = scope { f() }\nval c = timeout(1.minute) { join(fork { 3 }) }.orElse { 0 }\nprintln(\"\${a} \${b} \${c}\")", "fun f(): Int / {Fiber} = join(fork { 2 })"))
    }

    @Test
    fun `handler state shared by fibers does not race`() = assertEquals(
        "2000",
        main(
            """
            var n = 0
            handle par([1, 2, 3, 4]) { _ -> many(500) } with Tick { tick() -> { n = n + 1; resume(()) } }
            println(n.toString)
            """,
            "effect Tick { tick(): Unit }\nfun many(k) = if k > 0 { tick(); many(k - 1) }",
        ),
    )

    @Test
    fun `a blocking clause does not hold up other fibers`() = assertEquals(
        "fast\nslow",
        main(
            """
            handle { scope {
              fork { slow(); println("slow") }
              Clock.sleep(20.millis)
              fast()
              println("fast")
            } } with Io { slow() -> resume(Clock.sleep(300.millis)); fast() -> resume(()) }
            """,
            "effect Io { slow(): Unit; fast(): Unit }",
        ),
    )
}

class RaceTest : KorvaiTest() {
    /** What [body] prints in a deterministic run, which has to be the same for every seed. */
    private fun always(expected: String, body: String, decls: String = "") {
        val out = main("[" + (0 until 60).joinToString() + "].forEach { s -> println(\"#\"); Runtime.deterministic(s).run { $body } }", decls)
        assertEquals(setOf(expected), out.split("#\n").drop(1).map { it.trim() }.toSet())
    }

    private val slow = "fun slow(name: String, ms: Int): String / {Clock, Console} = try { Clock.sleep(ms.millis); name } finally { Clock.sleep(5.millis); println(\"end \" + name) }"

    @Test
    fun `the first to end wins, and the others have ended by then`() {
        // Each takes 5 ms to clean up after itself, which the race waits for.
        val run = "val t = Clock.now(); val w = race([{ slow(\"a\", 30) }, { slow(\"b\", 10) }, { slow(\"c\", 20) }]); println(w + \" \" + (Clock.now() - t).toString)"
        always("b 20ms", run, slow.replace("println(\"end \" + name)", "()"))
        val lines = main("Runtime.deterministic(1).run { $run }", slow).lines()
        assertEquals(setOf("end a", "end b", "end c"), lines.dropLast(1).toSet())
    }

    @Test
    fun `a race goes to the first failure too`() {
        always("caught x", "println(recover({ race([{ Clock.sleep(20.millis); \"a\" }, { Clock.sleep(10.millis); fail(\"x\") }]) }) { e -> \"caught \" + e })")
        always("a", "println(recover({ race([{ Clock.sleep(5.millis); \"a\" }, { Clock.sleep(10.millis); fail(\"x\") }]) }) { e -> \"caught \" + e })")
        // A failure in the `finally` block of a loser is too late.
        always("a", "println(recover({ race([{ Clock.sleep(5.millis); \"a\" }, { try { Clock.sleep(1.minute); \"b\" } finally { fail(\"x\") } }]) }) { e -> \"caught \" + e })")
        assertContains(panic("race([{ Clock.sleep(1.minute) }, { assert(false, \"bug\") }])"), "bug")
        assertEquals("race needs at least one function", panic("val none: List[() -> Int] = []; race(none)"))
    }

    @Test
    fun `a timeout gives what its body does, or None`() {
        always("Some(1) 10ms", "val t = Clock.now(); val r = timeout(1.second) { Clock.sleep(10.millis); 1 }; println(r.toString + \" \" + (Clock.now() - t).toString)")
        always("cleanup\nNone 1s", "val t = Clock.now(); val r = timeout(1.second) { try { Clock.sleep(1.minute) } finally { println(\"cleanup\") } }; println(r.toString + \" \" + (Clock.now() - t).toString)")
        assertEquals("None", main("println(timeout(20.millis) { Clock.sleep(1.minute) }.toString)"))
    }

    @Test
    fun `a timeout is a scope`() {
        always("cleanup\nNone", "println(timeout(1.second) { fork { try { Clock.sleep(1.minute) } finally { println(\"cleanup\") } }; 1 }.toString)")
        always("Some(1) 20ms", "val t = Clock.now(); val r = timeout(1.second) { fork { Clock.sleep(20.millis) }; 1 }; println(r.toString + \" \" + (Clock.now() - t).toString)")
    }

    @Test
    fun `what comes first counts, not what is noticed first`() {
        // The body fails in time, and its cleanup goes on until after the limit.
        val late = "fork { try { Clock.sleep(1.minute) } finally { Clock.sleep(10.seconds) } }; Clock.sleep(1.millis)"
        always("caught x", "println(recover({ timeout(1.second) { $late; fail(\"x\") }.toString }) { e -> \"caught \" + e })")
        always("caught x", "println(recover({ timeout(1.second) { $late; fork { fail(\"x\") }; Clock.sleep(1.minute) }.toString }) { e -> \"caught \" + e })")
        // The time is up first here, but this is the caller's own fiber, so a `finally` block can still fail as in any scope.
        always("caught x", "println(recover({ timeout(1.second) { try { Clock.sleep(1.minute) } finally { fail(\"x\") } }.toString }) { e -> \"caught \" + e })")
    }

    @Test
    fun `a timeout hides no failure, whenever cleanup ends`() {
        val slow = "finally { Clock.sleep(10.seconds) }"
        assertContains(panic("Runtime.deterministic(1).run { timeout(1.second) { try { assert(false, \"bug\") } $slow } }"), "bug")
        // Here the time was up first, so the crash is only printed, as for any `finally` block that runs because of a cancel.
        run("fun main() = Runtime.deterministic(1).run { println(timeout(1.second) { try { Clock.sleep(1.minute) } finally { assert(false, \"bug\") } }.toString) }", emptyList()) { o, e ->
            assertEquals("None", o.trimEnd())
            assertContains(e, "a 'finally' block crashed: bug")
        }
        assertContains(panic("Runtime.deterministic(1).run { timeout(1.second) { timeout(1.minute) { try { assert(false, \"bug\") } $slow } } }"), "bug")
        // The failure ends a fiber here, as no handler is in between.
        always("caught x", "println(recover({ scope { join(fork { timeout(1.second) { try { fail(\"x\") } $slow }.toString }) } }) { e -> \"caught \" + e })")
        always("caught x", "println(recover({ timeout(1.second) { fork { try { fail(\"x\") } $slow }; 1 }.toString }) { e -> \"caught \" + e })")
        // This failure is still the inner scope's own when the time is up.
        always("None", "println(recover({ timeout(1.second) { scope { fork { try { Clock.sleep(1.minute) } $slow }; fork { fail(\"x\") }; Clock.sleep(1.minute) } }.toString }) { e -> \"caught \" + e })")
    }

    @Test
    fun `a finally block inside a finally block is not interrupted either`() {
        val cleanup = "try { Clock.sleep(1.minute) } finally { Clock.sleep(1.millis); println(\"closed\") }"
        always("closed\nNone", "try { () } finally { println(timeout(1.second) { $cleanup }.toString) }")
        always("closed\ncaught x", "println(recover({ try { () } finally { scope { fork { fail(\"x\") }; $cleanup } }; \"\" }) { e -> \"caught \" + e })")
    }

    @Test
    fun `a panic that comes too late to count is reported`() {
        fun prints(expected: String, body: String) = run("fun main() = Runtime.deterministic(1).run { println(recover({ $body }) { e -> \"caught \" + e }) }", emptyList()) { o, e ->
            assertEquals(expected, o.trimEnd())
            assertEquals("a fiber crashed, but its scope already had another result: bug", e.trim().replace(Regex(" \\(at .*"), ""))
        }
        val late = "try { () } finally { Clock.sleep(10.millis); assert(false, \"bug\") }"
        val fails = "Clock.sleep(5.millis); fail(\"x\")"
        prints("a", "race([{ Clock.sleep(5.millis); \"a\" }, { $late; \"b\" }])")
        prints("caught x", "race([{ $fails }, { $late; \"b\" }])")
        // Each of several is printed once.
        run("fun main() = Runtime.deterministic(1).run { println(race([{ Clock.sleep(5.millis); \"a\" }, { $late; \"b\" }, { $late; \"c\" }, { $late; \"d\" }])) }", emptyList()) { o, e ->
            assertEquals("a", o.trimEnd())
            assertEquals(3, e.lines().count { "bug" in it })
        }
        prints("caught x", "scope { fork { $fails }; fork { $late }; \"\" }")
        prints("caught x", "scope { fork { $fails }; $late; \"\" }")
    }

    @Test
    fun `each function of a race is a scope`() {
        always("saved\n1", "println(race([{ fork { Clock.sleep(10.millis); println(\"saved\") }; 1 }, { Clock.sleep(1.second); 2 }]).toString)")
        always("2", "println(race([{ fork { Clock.sleep(1.minute) }; 1 }, { Clock.sleep(1.second); 2 }]).toString)")
    }

    @Test
    fun `a timeout stops the actors spawned in it`() = always(
        "stopped\nSome(1)",
        "println(timeout(1.second) { spawn(\"a\") { try { Clock.sleep(1.minute) } finally { println(\"stopped\") } }; Clock.sleep(1.millis); 1 }.toString)",
    )

    @Test
    fun `the body of a timeout can use a var and the mailbox`() {
        assertEquals("3 Some(3)", main("var n = 0; val r = timeout(1.second) { n = n + 3; n }; println(n.toString + \" \" + r.toString)"))
        always("Some(\"hi\") None", """
            val me: Ref[String] = self()
            send(me, "hi")
            val a = timeout(1.second) { receive() }
            println(a.toString + " " + timeout(1.second) { receive() }.toString)
        """)
    }

    /** Only real threads get in between the end of the body and that of the `timeout`. About one in 15 was lost there. */
    @Test
    fun `a message that comes just as the time is up is not lost`() = assertEquals(
        "1000",
        main(
            "val me: Ref[Int] = self(); scope { fork { sendAll(me, 1000) }; println(drain(0, 0).toString) }",
            """
            fun sendAll(to: Ref[Int], n: Int): Unit / {Actors, Clock} = if n > 0 { send(to, n); Clock.sleep(1.millis); sendAll(to, n - 1) } else { () }
            fun drain(got: Int, misses: Int): Int / {Actor[Int], Fiber, Clock} = if got == 1000 || misses > 5000 { got } else {
              match (timeout(1.millis) { receive() }) {
                Some(_) -> drain(got + 1, 0)
                None -> drain(got, misses + 1)
              }
            }
            """,
        ),
    )

    @Test
    fun `timeouts in each other, and cancelled from outside`() {
        always("Some(None) 1s", "val t = Clock.now(); val r = timeout(5.seconds) { timeout(1.second) { Clock.sleep(1.minute) } }; println(r.toString + \" \" + (Clock.now() - t).toString)")
        always("None 1s", "val t = Clock.now(); val r = timeout(1.second) { timeout(5.seconds) { Clock.sleep(1.minute) } }; println(r.toString + \" \" + (Clock.now() - t).toString)")
        always("None", "println(scope { val t = fork { timeout(1.minute) { Clock.sleep(2.minutes) } }; Clock.sleep(1.second); cancel(t); joinOption(t) }.toString)")
    }

    @Test
    fun `a handler around a timeout can drop it, even if the time is up meanwhile`() {
        val ask = "effect Quit { quit(): Unit }"
        always("quit", """println(handle timeout(1.second) { quit(); "went on" }.toString with Quit { quit() -> { Clock.sleep(5.seconds); "quit" } })""", ask)
        always("None", """println(handle timeout(1.second) { quit(); Clock.sleep(1.millis); "went on" }.toString with Quit { quit() -> { val r = resume(Clock.sleep(5.seconds)); r } })""", ask)
    }

    @Test
    fun `the clock of a timeout is the one around it`() = assertEquals(
        "None",
        main("println(handle timeout(1.minute) { stuck() }.toString with Clock { now() -> resume(Instant(0)); sleep(d) -> resume(()) })", "fun stuck(): Unit / {Fiber} = { yield(); stuck() }"),
    )
}

class ActorTest : KorvaiTest() {
    @Test
    fun `a handler for Actor outside an actor or runtime is not for its mailbox`() = assertEquals(
        "7\n8\nmocked",
        handled("String", 
            """
            handle {
              spawn("child") { match receive() { Msg(n) -> println(n.toString) } }.send(Msg(7))
              sleep(50.millis)
              Runtime.live.run { send(self(), Msg(8)); match receive() { Msg(n) -> println(n.toString) } }
              println(receive())
            } with Actor[String] {
              receive() -> resume("mocked")
              receiveWithin(d) -> resume(None)
              self() -> fail("no")
              watch(r, m) -> resume(())
            }
            """,
            "type Msg = Msg(n: Int)",
        ),
    )

    @Test
    fun `a scope stops the latest actor first, whichever have ended before`() = assertEquals(
        "b\nd\ne\nc\na",
        main(
            """
            val me = self()
            scope {
              start("a", me)
              val b = start("b", me)
              start("c", me)
              val d = start("d", me)
              start("e", me)
              end(b)
              end(d)
            }
            """,
            """
            fun start(x: String, to: Ref[Int]) = { val a = spawn(x) { try { send(to, 0); val m: Int = receive(); () } finally { println(x) } }; receive(); a }
            fun end(a: Ref[Int]) = { watch(a) { _ -> 1 }; send(a, 0); receive(); () }
            """,
        ),
    )

    @Test
    fun `a crash is reported even if nobody waits for its actor or body`() {
        val out = run(
            """
            effect Halt { halt(): Unit }
            fun work(): String / {Halt, Actors, Clock} = {
              spawn("other") { Clock.sleep(1.second); halt() }
              try { () } finally { Clock.sleep(2.seconds); assert(false, "in the body") }
              "finished"
            }
            fun main() = {
              Runtime.deterministic(1).run {
                spawn("bank") { try { () } finally { Clock.sleep(2.seconds); assert(false, "in the bank") } }
                Clock.sleep(1.second)
              }
              Runtime.deterministic(1).run { println(handle scope { work() } with Halt { halt() -> "abandoned" }) }
            }
            """, emptyList(),
        ) { _, err ->
            assertContains(err, "actor 'bank' crashed: in the bank")
            assertContains(err, "the body of a handler that did not resume it crashed: in the body")
        }
        assertEquals("abandoned", out)
    }

    @Test
    fun `an actor never waits for room in its own mailbox`() = assertEquals(
        "ok",
        // Others fill it at the same time. When there was a gap between looking and sending, one of the first few hundred rounds would mostly hang.
        run(
            """
            type M = Ended(e: WatchEvent)
            fun offer(a: Ref[Int], n: Int): Unit / {Actors} = if n > 0 { recover({ sendWithin(a, 0, 0.seconds) }) { _ -> () }; offer(a, n - 1) }
            fun round(i: Int): Unit / {Actor[M], Actors, Console, Clock} = if i == 0 { println("ok") } else {
              val a = spawn("selfish", mailbox = Bounded(1)) { send(self(), 1) }
              watch(a) { e -> Ended(e) }
              offer(a, 1)
              match receiveWithin(5.seconds) { None -> println("round ${'$'}{i} hangs"); Some(_) -> round(i - 1) }
            }
            fun main() = round(20000)
            """,
        ),
    )

    @Test
    fun `a cancelled readLine leaves the line to the next one`() {
        val typed = java.util.concurrent.LinkedBlockingQueue<String>()
        val out = ByteArrayOutputStream()
        val module = Korvai.load("test.krv", """
            fun main() = {
              scope { val t = fork { readLine() }; sleep(50.millis); cancel(t) }
              println("ready")
              println(readLine().toString + readLine().toString)
            }
        """)
        val runner = kotlin.concurrent.thread(isDaemon = true) { program(module, Host(PrintStream(out, true)) { typed.take() }).runMain() }
        while ("ready" !in out.toString()) Thread.sleep(5)
        typed += listOf("one", "two")
        runner.join(10_000)
        assertEquals("ready\nSome(\"one\")Some(\"two\")", out.toString().trimEnd())
    }

    @Test
    fun `an actor can fail with a value of any depth`() = run(
        """
        type L = Nil | Cons(h: Int, t: L)
        type E = End(e: WatchEvent)
        fun mk(n: Int, l: L): L = if n == 0 { l } else { mk(n - 1, Cons(n, l)) }
        fun main() = {
          spawn("quiet") { fail(mk(300000, Nil)) }
          val t = spawn("t") { sleep(1500.millis); fail(mk(300000, Nil)) }
          watch(t) { e -> End(e) }
          receive()
          println("told")
        }
        """, emptyList(),
    ) { out, err ->
        assertEquals("told\n", out)
        assertContains(err, "actor 'quiet' crashed: uncaught failure: Cons(1, Cons(2,")
        assertTrue(err.length < 11_000)
    }.let {}

    private val counter = """
        type Msg = Inc(by: Int) | Get(replyTo: Ref[Int]) | Quit
        fun counter(n) = match receive() {
          Inc(k) if k < 0 -> fail("negative")
          Inc(k) -> counter(n + k)
          Get(r) -> { send(r, n); counter(n) }
          Quit -> ()
        }
        fun get(c) = ask(c, { r -> Get(r) }, 5.seconds)
        val a: ChildKey[Msg] = childKey("a")
        val b: ChildKey[Msg] = childKey("b")
        val c: ChildKey[Msg] = childKey("c")
        fun find(sup, key) = findChild(sup, key, 5.seconds)
    """

    @Test
    fun `messages arrive in order`() = assertEquals(
        "3", handled("AskError", "val c = spawn(\"c\") { counter(0) }\nsend(c, Inc(1)); send(c, Inc(2))\nprintln(get(c).toString)", counter),
    )

    @Test
    fun `ask times out`() = assertEquals(
        "TimedOut", main("val c = spawn(\"c\") { receive() ; receive() }\nprintln(recover({ ask(c, { r -> Get(r) }, 20.millis).toString }) { e -> e.toString })", counter),
    )

    @Test
    fun `ask fails as soon as the actor has ended without an answer`() = run(
        """
        type M = Answer(r: Ref[Int]) | Fail1(r: Ref[Int]) | Quit(r: Ref[Int]) | Bye(r: Ref[Int])
        fun server(): Unit / {Actor[M], Actors, Fail[String]} = match receive() {
          Answer(r) -> { send(r, 1); server() }
          Fail1(_) -> fail("no")
          Quit(_) -> ()
          Bye(r) -> send(r, 2)
        }
        val key: ChildKey[M] = childKey("server")
        fun attempt[T](to: Ref[T], mk: (Ref[Int]) -> T): Unit / {Actors, Clock, Console} = {
          val start = Clock.now()
          val said = recover({ ask(to, mk, 30.seconds).toString }) { e -> e.toString }
          println(said + (if Clock.now() - start < 1.second { "" } else { " late" }))
        }
        fun main() = handle all() with e: AskError -> println(e.toString)
        fun all() = Runtime.deterministic(1).run {
          val a = spawn("a") { server() }
          attempt(a, { r -> Answer(r) })
          attempt(a, { r -> Fail1(r) })
          attempt(a, { r -> Answer(r) })
          attempt(spawn("b") { server() }, { r -> Quit(r) })
          // What it says before it ends still counts.
          attempt(spawn("c") { server() }, { r -> Bye(r) })
          // A supervised actor is not gone, only the request that it failed on.
          val sup = spawn("sup") { supervise(OneForOne(3, 10.seconds), [child(key, { server() }, decide = { _ -> Restart })]) }
          val s = findChild(sup, key, 1.second)
          attempt(s, { r -> Fail1(r) })
          attempt(s, { r -> Answer(r) })
        }
        """, emptyList(),
    ) { out, err ->
        assertEquals("1\nGone(Failed(\"no\"))\nGone(Failed(\"no\"))\nGone(Normal)\n2\nTimedOut late\n1\n", out)
        // Somebody who asks is not somebody who watches.
        assertEquals("actor 'a' crashed: uncaught failure: \"no\"\n", err)
    }.let {}

    @Test
    fun `an answer counts even if the actor ends right after it, whenever that is noticed`() = assertEquals(
        // In every fourth round the answer takes longer than `ask` yields for, so mostly the actor is watched by then.
        "ok",
        main(
            "rounds(400)",
            """
            type M = Bye(r: Ref[Int], n: Int)
            fun once(): Unit / {Actor[M], Actors, Clock} = match receive() {
              Bye(r, n) -> { if n % 4 == 0 { Clock.sleep(1.millis) }; send(r, n) }
            }
            fun rounds(n: Int): Unit / {Actors, Clock, Console} = if n == 0 { println("ok") } else {
              val a = spawn("once") { once() }
              val said = recover({ ask(a, { r -> Bye(r, n) }, 30.seconds).toString }) { e -> e.toString }
              if said == n.toString { rounds(n - 1) } else { println("round ${'$'}{n}: ${'$'}{said}") }
            }
            """,
        ),
    )

    @Test
    fun `receiveWithin gives None on timeout`() = assertEquals("None", main("println(receiveWithin(10.millis).toString)"))

    @Test
    fun `watch reports how an actor ended, even if it already had`() = assertEquals(
        "(\"x\", Down(Normal))\n(\"again\", Down(Normal))\n(\"y\", Down(Failed(\"negative\")))\n(\"z\", Down(Crashed(\"division by zero (at test.krv:18:27)\")))",
        main(
            """
            val x = spawn("x") { counter(0) }
            watch(x) { e -> ("x", e) }; send(x, Quit); println(receive().toString)
            watch(x) { e -> ("again", e) }; println(receive().toString)
            val y = spawn("y") { counter(0) }
            watch(y) { e -> ("y", e) }; send(y, Inc(-1)); println(receive().toString)
            val z = spawn("z") { crash() }
            watch(z) { e -> ("z", e) }; println(receive().toString)
            """,
            "$counter\nfun crash() = println((1 / (1 - 1)).toString)",
        ).replace(Regex("at test.krv:\\d+:\\d+"), "at test.krv:18:27"),
    )

    @Test
    fun `a crash nobody watches is reported`() {
        run("fun main() = { spawn(\"x\") { fail(\"oops\") }; Clock.sleep(50.millis) }", emptyList()) { _, err ->
            assertEquals("actor 'x' crashed: uncaught failure: \"oops\"", err.trim())
        }
    }

    @Test
    fun `actors stop with their owner, last started first`() = assertEquals(
        "end\nb\na",
        main("spawn(\"a\") { idle(\"a\") }; spawn(\"b\") { idle(\"b\") }\nClock.sleep(50.millis)\nprintln(\"end\")", "fun idle(n) = try { receive() } finally { println(n) }"),
    )

    @Test
    fun `one for one restarts only the failed child and keeps its queue`() = assertEquals(
        "2 5",
        handled("AskError", 
            """
            val sup = spawn("sup") { supervise(OneForOne(3, 10.seconds), [child(a, { counter(0) }), child(b, { counter(0) })]) }
            val x = find(sup, a)
            val y = find(sup, b)
            send(y, Inc(5)); send(x, Inc(1)); send(x, Inc(-1)); send(x, Inc(2))
            println(get(x).toString + " " + get(y).toString)
            """,
            counter,
        ),
    )

    @Test
    fun `one for all and rest for one restart the right siblings`() {
        fun program(strategy: String) = handled("AskError", 
            """
            val sup = spawn("sup") { supervise($strategy(3, 10.seconds), [a, b, c].map { k -> child(k, { counter(0) }) }) }
            val refs = [a, b, c].map { k -> find(sup, k) }
            refs.forEach { r -> { send(r, Inc(1)); get(r) } }
            watch(find(sup, c)) { e -> e }
            send(find(sup, b), Inc(-1))
            receive()
            println(refs.map { r -> get(r) }.toString)
            """,
            counter,
        )
        assertEquals("[0, 0, 0]", program("OneForAll"))
        assertEquals("[1, 0, 0]", program("RestForOne"))
    }

    @Test
    fun `too many restarts make the supervisor give up`() = assertEquals(
        "Down(Failed(SupervisorGaveUp(\"a\", Failed(\"negative\"))))",
        handled("AskError", 
            """
            val sup = spawn("sup") { supervise(OneForOne(2, 10.seconds), [child(a, { counter(0) })]) }
            watch(sup) { e -> e }
            val x = find(sup, a)
            send(x, Inc(-1)); send(x, Inc(-1)); send(x, Inc(-1))
            println(receive().toString)
            """,
            counter,
        ),
    )

    @Test
    fun `backoff doubles, keeps messages and does not hold up the other children`() = assertEquals(
        "a: [100ms, 200ms, 300ms]\nb answered while a was down: true\nDown(Failed(SupervisorGaveUp(\"a\", Failed(\"negative\"))))",
        handled("AskError", 
            """
            Runtime.deterministic(1).run {
              val sup = spawn("sup") {
                supervise(OneForOne(4, 1.minute), [child(a, { counter(0) }), child(b, { counter(0) })], backoff = Backoff(100.millis, 300.millis))
              }
              val x = find(sup, a)
              val y = find(sup, b)
              watch(sup) { e -> e }
              println("a: " + [down(x), down(x), down(x)].toString)
              send(x, Inc(-1))
              val start = Clock.now()
              get(y)
              println("b answered while a was down: " + (Clock.now() == start).toString)
              assert(get(x) == 0)
              send(x, Inc(-1))
              println(receive().toString)
            }
            """,
            """
            $counter
            fun down(x: Ref[Msg]) = {
              val start = Clock.now()
              send(x, Inc(-1)); send(x, Inc(7))
              assert(get(x) == 7)
              Clock.now() - start
            }
            """,
        ),
    )

    /** While `c` waits for its restart, `b` fails, and then `a`. */
    @Test
    fun `a sibling's failure starts the wait of halted children anew`() {
        fun starts(strategy: String) = handled("AskError", 
            """
            Runtime.deterministic(1).run {
              val sup = spawn("sup") {
                supervise($strategy(9, 1.minute), [a, b, c].map { k -> child(k, { println(k.name + " " + Clock.now().sinceEpoch.toString); counter(0) }) }, Backoff(100.millis, 1.second))
              }
              val refs = [a, b, c].map { k -> find(sup, k) }
              refs.forEach { r -> get(r) }
              refs.drop(2).append(find(sup, b)).append(find(sup, a)).forEach { r -> { send(r, Inc(-1)); Clock.sleep(50.millis) } }
              println(refs.map { r -> get(r) }.toString)
            }
            """,
            counter,
        ).lines().drop(3)
        assertEquals(listOf("c 100ms", "b 250ms", "a 500ms", "[0, 0, 0]"), starts("OneForOne"))
        assertEquals(listOf("[0, 0, 0]", "a 500ms", "b 500ms", "c 500ms"), starts("RestForOne").sorted())
        // The others are halted with the first, so their messages wait, and fail them only after the restart.
        assertEquals("[0, 0, 0]", starts("OneForAll").last())
    }

    @Test
    fun `decide sees the child's own error type and can stop it`() = assertEquals(
        "Down(Failed(\"negative\"))",
        handled("AskError", 
            """
            val sup = spawn("sup") {
              supervise(OneForOne(2, 10.seconds), [child(a, { counter(0) }, decide = { e -> if e == "negative" { Stop } else { Restart } })])
            }
            val x = find(sup, a)
            watch(x) { e -> e }; send(x, Inc(-1))
            println(receive().toString)
            """,
            counter,
        ),
    )

    @Test
    fun `another key with the same name does not find the child`() = assertEquals(
        "not found",
        main(
            """
            val sup = spawn("sup") { supervise(OneForOne(2, 10.seconds), [child(a, { counter(0) })]) }
            println(recover({ findChild(sup, fake, 50.millis); "found" }) { _ -> "not found" })
            """,
            "$counter\nval fake: ChildKey[String] = childKey(\"a\")",
        ),
    )
}

class CheckerTest : KorvaiTest() {
    private val applies = "fun apply[e](f: () -> Int / e): Int / e = f()\n"

    /** What is wrong with a program that must not have the effects in [deny]. */
    private fun denied(source: String, vararg deny: String, modules: Map<String, String> = emptyMap()): List<String> = try {
        Korvai.load("test.krv", source, deny.toSet()) { path -> modules[path.joinToString(".")]?.let { path.joinToString("/") + ".krv" to it } }
        emptyList()
    } catch (e: CompileErrors) {
        e.errors.map { "${it.pos.file.removeSuffix(".krv")} ${it.pos.line}:${it.pos.col} ${it.msg.removeSuffix(", which is denied")}" }
    }

    @Test
    fun `a denied effect is an error where main or a test performs it`() {
        val source = "fun log() = println(\"x\")\nfun main() = {\n  log()\n  [1].forEach { n -> spawn(\"w\") { log() } }\n}\ntest \"t\" { nextInt(2) }"
        assertEquals(emptyList(), denied(source))
        assertEquals(emptyList(), denied(source, "Cluster", "Clock"))
        assertEquals(listOf("test 3:3 log performs Console", "test 4:7 forEach performs Console"), denied(source, "Console"))
        assertEquals(listOf("test 6:12 Random.nextInt performs Random"), denied(source, "Random"))
        assertEquals(3, denied(source, "Random", "Console").size)
        // Nothing stays denied for the next program.
        assertEquals(emptyList(), denied(source))
    }

    @Test
    fun `a denied effect can be handled`() {
        val fixed = "fun fixed(body) = handle body() with Clock { now() -> resume(Instant(1)); sleep(d) -> resume(()) }\n"
        assertEquals(emptyList(), denied(fixed + "fun late() = Clock.now()\nfun main() = fixed({ println(late().toString) })", "Clock"))
        assertEquals(emptyList(), denied("fun main() = handle Clock.sleep(1.second) with Clock { now() -> resume(Instant(1)); sleep(d) -> resume(()) }", "Clock"))
        assertEquals(
            listOf("test 3:23 Clock.sleep performs Clock"),
            denied("fun main(): Unit / {Clock} = handle Clock.sleep(1.second) with Clock {\n  now() -> resume(Instant(1))\n  sleep(d) -> { Clock.sleep(d); resume(()) }\n}", "Clock"),
        )
    }

    private fun why(source: String, effect: String, from: String? = null, modules: Map<String, String> = emptyMap()) =
        Korvai.why("test.krv", source, effect, from) { path -> modules[path.joinToString(".")]?.let { path.joinToString("/") + ".krv" to it } }.joinToString("\n")

    @Test
    fun `why follows an effect call by call`() {
        val lib = "pub fun peers(): Int / {Cluster} = count()\nfun count(): Int / {Cluster} = nodes().size"
        assertEquals(
            "'main' performs Cluster:\n  test.krv:2:22: 'main' calls peers\n  lib.krv:1:36: 'peers' calls count\n  lib.krv:2:32: 'count' calls Cluster.nodes",
            why("import lib.{peers}\nfun main() = println(peers().toString)", "Cluster", modules = mapOf("lib" to lib)),
        )
        val passed = "fun log(s: String) = println(s)\nfun main() = {\n  val f = { x -> log(x) }\n  spawn(\"w\") { [\"a\"].forEach(f) }\n}"
        assertEquals(
            "'main' performs Console:\n  test.krv:4:3: 'main' calls Actors.spawn with a function\n  test.krv:4:22: the function calls forEach with a function\n" +
                "  test.krv:3:18: the function calls log\n  test.krv:1:22: 'log' calls Console.println",
            why(passed, "Console"),
        )
    }

    @Test
    fun `why finds functions that are kept or made elsewhere`() {
        val log = "\n  test.krv:1:22: 'log' calls Console.println"
        fun last(source: String) = why("fun log(s: String) = println(s)\n$source", "Console", "f").also { assertTrue(it.endsWith(log), it) }
        last("record Hook(run: (String) -> Unit / {Console})\nfun f() = { val h = Hook({ x -> log(x) }); val g = h.run; g(\"a\") }")
        last("fun f() = { var g = { x -> () }; g = { x -> log(x) }; g(\"a\") }")
        last("fun f() = { val g = match 1 { 1 -> log; _ -> { x -> () } }; g(\"a\") }")
        last("fun maker() = { x -> log(x) }\nfun f() = maker()(\"a\")")
        last("fun resume() = log(\"a\")\nfun f() = resume()")
        last("fun f(): Unit / {Console} = if 1 == 2 { f() } else { g() }\nfun g(): Unit / {Console} = if 1 == 1 { f() } else { log(\"a\") }")
    }

    @Test
    fun `why stops where an effect is handled`() {
        val source = "fun fixed(body) = handle body() with Clock { now() -> resume(Instant(1)); sleep(d) -> { println(\"x\"); resume(()) } }\n" +
            "fun main() = fixed({ Clock.sleep(1.second) })"
        assertEquals("nothing performs Clock, or the program handles it", why(source, "Clock"))
        assertEquals("'fixed' does not perform Clock", why(source, "Clock", "fixed"))
        assertEquals("'main' performs Console:\n  test.krv:2:14: 'main' calls fixed\n  test.krv:1:89: 'fixed' calls Console.println", why(source, "Console"))
    }

    @Test
    fun `why says that a rule can fail`() {
        val source = "value E(s: String) where s.size > 1\nfun a(s: String): E / {Fail[Invalid[Any]]} = E(s)\nfun b(e: E): E / {Fail[Invalid[Any]]} = e.copy(s = \"abc\")\nfun c(ss: List[String]): List[E] / {Fail[Invalid[Any]]} = ss.map(E)\nfun d(): E = E(\"ab\")"
        assertEquals("'a' performs Fail:\n  test.krv:2:46: 'a' calls E, which fails if a rule of E is broken", why(source, "Fail", "a"))
        assertEquals("'b' performs Fail:\n  test.krv:3:43: 'b' calls copy, which fails if a rule of E is broken", why(source, "Fail", "b"))
        assertEquals("'c' performs Fail:\n  test.krv:4:62: 'c' calls map with 'E', which fails if a rule of it is broken", why(source, "Fail", "c"))
        assertEquals("'d' does not perform Fail", why(source, "Fail", "d"))
        assertEquals(3, why(source, "Fail").split("' performs Fail").size - 1)
    }

    @Test
    fun `why says so if it cannot follow an effect further`() {
        assertEquals("'f' performs Clock:\n  test.krv:1:50: 'f' calls g, which performs it by its type", why("fun f(g: () -> Unit / {Clock}): Unit / {Clock} = g()", "Clock"))
        assertEquals("'f' has Clock in its row, but nothing in it performs it", why("fun f(): Unit / {Clock} = ()", "Clock"))
        assertEquals("the file has no function 'g'", assertFailsWith<Panic> { why("fun f() = ()", "Clock", "g") }.msg)
        assertEquals("neither the program nor the prelude has an effect named Clocks", assertFailsWith<Panic> { why("fun f() = ()", "Clocks") }.msg)
    }

    @Test
    fun `why works for a row that is wrong`() {
        assertEquals(
            "'main' performs Console:\n  test.krv:1:27: 'main' calls Console.println\nthe program has errors, so this can be incomplete; korvai check shows them",
            why("fun main(): Unit / {} = { println(\"x\") }", "Console"),
        )
    }

    @Test
    fun `a denied effect may not be in a row or an entry either`() {
        assertEquals(listOf("test 1:1 'main' has Clock in its row"), denied("fun main(): Unit / {Console, Clock} = println(\"x\")", "Clock"))
        val entry = "val e: Entry[Int, Int] = entry { n -> println(n.toString) }\n"
        assertEquals(listOf("test 1:39 Console.println performs Console"), denied(entry + "fun main() = ()", "Console"))
        assertEquals(emptyList(), denied(entry + "fun main() = ()", "Clock"))
        val named = "fun work(n: Int) = println(n.toString)\nval e: Entry[Int, Int] = entry(work)\nfun main() = ()"
        assertEquals(emptyList(), denied(named, "Clock"))
        assertContains(denied(named, "Console").single(), "test 2:32 expected (Int) -> ")
    }

    @Test
    fun `denied effects are found through imports, and in every function of a file without main`() {
        val lib = "pub fun peers(): Int / {Cluster} = nodes().size\npub fun one(): Int = 1"
        fun main(name: String) = "import lib.{$name}\nfun main() = println($name().toString)"
        assertEquals(listOf("test 2:22 peers performs Cluster"), denied(main("peers"), "Cluster", modules = mapOf("lib" to lib)))
        assertEquals(emptyList(), denied(main("one"), "Cluster", modules = mapOf("lib" to lib)))
        assertEquals(listOf("test 1:36 Cluster.nodes performs Cluster"), denied(lib, "Cluster"))
        val entry = "pub val e: Entry[Int, Int] = entry { n -> println(n.toString) }\npub fun one(): Int = 1"
        assertEquals(listOf("lib 1:43 Console.println performs Console"), denied(main("one"), "Console", modules = mapOf("lib" to entry)))
        // The effects that a program declares can be denied too.
        assertEquals(listOf("test 2:24 Net.get performs Net"), denied("effect Net { get(): Int }\nfun f(): Int / {Net} = get()", "Net"))
    }

    @Test
    fun `effects that a function gets later count where it was called`() {
        rejects("h performs Console, but 'f' must be pure", applies + "fun f(): Int = { val h = { g -> apply(g) }; h({ println(\"x\"); 1 }) }")
        rejects("k performs Console, but 'f' must be pure", applies + "fun f(): Int = { val h = { g -> apply(g) }; val k = { g -> h(g) }; k({ println(\"x\"); 1 }) }")
        rejects(
            "nothing handles Int, ",
            applies + "fun hof[e](b: (() -> Int / {Fail[Int] | e}) -> Int / {Fail[Int] | e}, g: () -> Int / {Fail[Int] | e}): Int / {Fail[Int] | e} = b(g)\n" +
                "fun main() = println(recover({ hof({ g -> apply(g) }, { fail(\"s\") }) }) { s: String -> 0 }.toString)",
        )
        ok(applies + "fun one(): Int = 1\nfun f(): Int = { val h = { g -> apply(g) }; h(one) + h({ 2 }) }")
        ok(applies + "fun f(): Int / {Console} = { val h = { g -> apply(g) }; h({ println(\"x\"); 1 }) }")
    }

    @Test
    fun `values of an operation's own type stay in its clause`() {
        val wrap = "effect Wrap { wrap[A](x: A): A }\n"
        rejects(
            "a value of type A cannot leave the clause for 'wrap'",
            wrap + "fun f() = { var saved = None; handle { wrap(1); wrap(2.5) } with Wrap {\n" +
                "  wrap(x) -> match saved { None -> { saved = Some(x); resume(x) }; Some(y) -> resume(y) } } }",
        )
        ok(wrap + "fun f() = handle { (wrap(1), wrap(2.5)) } with Wrap { wrap(x) -> { val y = Some(x); resume(match y { Some(z) -> z; None -> x }) } }")
    }

    @Test
    fun `a generic function that sends messages is checked where it is used`() {
        val mk = "fun mk[M](body: () -> Unit / {Actor[M]}): Ref[M] / {Actors} = spawn(\"x\") { body() }\n"
        rejects("mk sends messages of this type, but () -> Unit cannot be a message type", mk + "fun f(r: Ref[Int]): Ref[() -> Unit] / {Actors} = mk({ (receive())() })")
        // Neither its requests nor its answers.
        rejects("ask sends messages of this type, but () -> Int cannot be a message type", "fun f[A](r: Ref[A], a: A) = { var got = []; recover({ ask(r, { to: Ref[() -> Int] -> { got = [to]; a } }, 1.second)() }) { _ -> 0 } }")
        rejects("ask sends messages of this type, but () -> Int cannot be a message type", "fun f(r: Ref[() -> Int]) = recover({ ask(r, { to: Ref[Int] -> { 1 } }, 1.second) }) { _ -> 0 }")
        rejects(
            "cannot be a message type",
            mk + "fun mk2[M](body: () -> Unit / {Actor[M]}): Ref[M] / {Actors} = mk(body)\nfun f(): Ref[() -> Unit] / {Actors} = mk2({ (receive())() })",
        )
        ok(mk + "fun f(): Ref[Int] / {Actors} = mk({ receive(); () })")
    }

    @Test
    fun `types that grow with each call are an error`() = rejects(
        "f is used with ever larger types",
        "fun f[A, e](x: A, n: Int, g: () -> Int / e): Int / e =\n" +
            "  if n == 0 { g() } else { [{ if n == 5 { fail([x]) }; g() + f([x], n - 1, g) }].fold(0) { _, h -> recover(h) { z -> 0 } } }",
    )

    @Test
    fun `a function in a var does not get the effects that are handled where it is called`() {
        val log = "effect Log { log(): Unit }\n"
        val handled = "handle { c(); log() } with Log { log() -> resume(()) }"
        ok(log + "fun f(): Int = { var c = ({ 1 }); $handled; c() }")
        ok(log + "fun f(): Int = { val g = ({ 1 }); var c = g; $handled; g() }")
        ok(log + "fun f(): Int = { var c = ({ 1 }); handle { c = ({ log(); 2 }); c() } with Log { log() -> resume(()) } }")
        // But it has those that it gets later.
        rejects("2:43 c performs Log, but 'f' must be pure", log + "fun f(): Int = { var c = ({ 1 }); val a = c(); c = ({ log(); 2 }); a }")
        rejects("c performs Log, but 'f' must be pure", log + "fun f(): Int = { var c = ({ 1 }); $handled; c = ({ log(); 2 }); c() }")
    }

    /** This went on for ever: the row of `h` is that of `g` and `Log`, so the one that lacked it was put at its own end. */
    @Test
    fun `a function goes to where one is that handles an effect of it`() = assertTimeoutPreemptively(Duration.ofSeconds(20)) {
        val log = "effect Log { log(): Unit }\n"
        assertEquals("a", main("handle quiet({ log(); println(\"a\") })() with Log { log() -> resume(()) }", log + "fun quiet(h) = { val g = ({ handle h() with Log { log() -> resume(()) } }); if 1 > 0 { g } else { h } }"))
        ok(log + "fun f(h) = { var g = ({ handle h() with Log { log() -> resume(()) } }); g = h; g }")
    }

    @Test
    fun `functions that call each other are generic together`() = ok(
        "fun a[A](x: A, n) = if n == 0 { x } else { b(x, n - 1) }\nfun b(x, n) = a(x, n)\n" +
            "fun f(): Int = b(4, 2)\nfun g(): String = b(\"s\", 2) + a(\"t\", 1)",
    )

    private val sharing = """
        fun bg[e](f: () -> Unit / e): Unit / {Fiber | e} = { fork { f() }; () }
        fun counter(): (() -> Int / {Mutation}) = { var n = 0; ({ n = n + 1; n }) }
        fun forker(): ((() -> Unit / {Mutation}) -> Unit / {Fiber, Mutation}) = { f -> { fork { f() }; () } }
        fun applyTo[e](g: (() -> Unit / {Mutation}) -> Unit / e, f: () -> Unit / {Mutation}): Unit / e = g(f)
        fun pick[A](a: A, b: A): A = a
        record Box(f: () -> Unit / {Mutation})
        effect Reg { reg(f: () -> Unit / {Mutation}): Unit }
        effect Src { src(): (() -> Unit / {Mutation}) }
        effect Tick { tick(): Unit }
    """

    @Test
    fun `race and timeout keep tasks and vars in`() {
        rejects("the functions of a race cannot use the actor's mailbox", "fun f(): Int / {Actor[Int], Fiber} = race([{ receive() }, { 1 }])")
        ok("fun f(): Option[Int] / {Actor[Int], Fiber, Clock} = timeout(1.second) { receive() }")
        rejects("a Task cannot leave the scope", "fun main() = { timeout(1.second) { fork { 1 } }; () }")
        rejects("a Task cannot leave the scope", "fun main() = scope { race([{ fork { 1 } }]); () }")
        rejects("cannot be shared", "fun main() = { var n = 0; race([{ n = 1 }, { () }]) }")
        ok("fun main() = { var n = 0; timeout(1.second) { n = 1 }; () }")
    }

    private fun whyVar(name: String, source: String) = Korvai.whyVar("test.krv", source, name).joinToString("\n")

    @Test
    fun `why follows a var to another fiber`() {
        val bg = "fun bg[e](f: () -> Unit / e): Unit / {Fiber | e} = { fork { f() }; () }\n"
        assertEquals(
            "var 'x' at test.krv:3:7 reaches another fiber or actor:\n  test.krv:4:16: a function uses 'x'\n  test.krv:4:14: 'main' passes it to 'bg'\n" +
                "  test.krv:1:59: 'bg' passes 'f' to Fiber.fork, which hands it to another fiber or actor",
            whyVar("x", bg + "fun main() = {\n  var x = 0\n  scope { bg { x = x + 1 } }\n}"),
        )
        // The other way round: what is passed on is the function that shares.
        val count = bg + "fun count[e](each: (() -> Unit) -> Unit / e): Unit / e = {\n  var n = 0\n  each({ n = n + 1 })\n}\n" +
            "fun twice[e](g: (() -> Unit) -> Unit / e): Unit / e = count(g)\nfun main() = { var m = 0; scope { twice(bg) }; m = 1 }"
        assertEquals(
            "var 'n' at test.krv:3:7 reaches another fiber or actor:\n  test.krv:4:10: a function uses 'n'\n  test.krv:4:8: 'count' gives it to 'each'\n" +
                "  test.krv:6:61: 'twice' passes 'g' to 'count', as the one that gets it\n  test.krv:7:41: 'main' passes 'bg' to 'twice', as the one that gets it\n" +
                "  test.krv:1:59: 'bg' passes 'f' to Fiber.fork, which hands it to another fiber or actor",
            whyVar("n", count),
        )
        assertEquals("var 'm' at test.krv:7:20 does not reach another fiber or actor, as far as can be seen before the other errors are gone", whyVar("m", count))
        assertEquals("var 'm' at test.krv:1:20 does not reach another fiber or actor", whyVar("m", "fun main() = { var m = 0; m = 1 }"))
        assertFailsWith<Panic> { whyVar("k", count) }
        // What the prelude does with it stays out.
        assertContains(whyVar("x", "fun main() = { var x = 0; par([1]) { n -> x = n }; () }"), "passes it to 'par', which hands it to another fiber or actor")
    }

    private fun shares(body: String) {
        val source = sharing + "\nfun main() = { var x = 0; $body }"
        rejects("cannot be shared with another fiber or actor", source)
        // If the function in the error is what uses the var, there is no way to show.
        if (assertFailsWith<CompileErrors> { Korvai.load("test.krv", source) }.errors.any { "gets there from here" in it.msg }) {
            val way = whyVar(if ("counter()" in body) "n" else "x", source)
            assertContains(way, "hands it to another fiber or actor")
            assertTrue(Natives.PRELUDE !in way, way)
        }
    }
    private fun fine(body: String) = ok(sharing + "\nfun main() = { var x = 0; $body }")

    @Test
    fun `a var does not get to another fiber in a function`() {
        shares("val f = ({ x = x + 1 }); scope { fork(f); () }")
        shares("scope { bg { x = x + 1 } }")
        shares("par([1, 2]) { n -> x = x + n }; ()")
        shares("par([({ x = x + 1 }), ({ x = x + 2 })]) { f -> f() }; ()")
        shares("val g = Box({ x = x + 1 }).f; scope { fork { g() }; () }")
        shares("scope { fork { match Box({ x = x + 1 }) { Box(f) -> f() } }; () }")
        shares("val fs = [({ x = x + 1 })]; scope { fs.forEach { f -> fork { f() }; () } }")
        shares("val c = counter(); scope { fork { c() }; c(); () }")
        shares("scope { val g = forker(); g({ x = x + 1 }) }")
        shares("scope { applyTo(forker(), { x = x + 1 }) }")
        shares("scope { applyTo(bg, { x = x + 1 }) }")
        shares("scope { handle { reg({ x = x + 1 }) } with Reg { reg(f) -> { fork { f() }; resume(()) } } }")
        shares("scope { handle { val f = src(); fork { f() }; () } with Src { src() -> resume({ x = x + 1 }) } }")
        shares("scope { handle { tick(); x = x + 1 } with Tick { tick() -> { fork { resume(()) }; () } } }")
        shares("var g = ({ () }); g = ({ x = x + 1 }); val h = g; scope { fork { h() }; () }")
        shares("scope { val f = pick({ x = x + 1 }, { () }); fork(f); () }")
        shares("scope { val (_, f) = (1, ({ x = x + 1 })); fork(f); () }")
        shares("val f = ({ x = x + 1 }); spawn(\"a\") { val m: Int = receive(); f() }; ()")
        shares("val f = ({ x = x + 1; x }); val k = childKey[Int](\"k\"); val c = child(k, { val m = receive(); f() }); ()")
        rejects("var 'n' cannot be shared", sharing + "\nval c = counter()\nfun hit(): Unit = { c(); () }\nfun main() = { par([1, 2]) { _ -> hit() }; () }")
    }

    @Test
    fun `a var can be used by functions that stay in its fiber`() {
        fine("[1, 2].forEach { n -> x = x + n }; val s = [1, 2].fold(0) { a, b -> x = x + 1; a + b }; scope { fork { s }; () }")
        fine("scope { x = x + 1; val t = fork { 3 }; x = x + join(t) }")
        fine("val c = counter(); c(); par([1, 2]) { n -> val d = counter(); d() }; ()")
        fine("par([1, 2]) { n -> var y = n; [1, 2].forEach { k -> y = y + k }; y }; ()")
        fine("applyTo({ f -> f() }, { x = x + 1 }); scope { applyTo(forker(), { () }) }")
        fine("val fs = [({ println(\"a\") })]; scope { fs.forEach { f -> fork { f() }; () } }")
        fine("val m = [1, 2].map { n -> x = x + 1; n }; par(m) { n -> n + 1 }; val y = x; scope { fork { y }; () }")
        fine("handle { scope { fork { tick() }; tick() } } with Tick { tick() -> { x = x + 1; resume(()) } }")
        fine("recover({ x = x + 1; fail(\"q\") }) { _ -> x = 5 }; scope { fork { recover({ fail(\"q\") }) { _ -> () } }; () }")
        fine("spawn(\"a\") { var n = 0; val add = { k: Int -> n = n + k }; val m: Int = receive(); add(m) }; ()")
    }

    private val calls = """
        record Box(f: () -> Unit / {Mutation})
        record Job(name: String, run: () -> Unit)
        effect Reg { reg(f: () -> Unit / {Mutation}): Unit }
        effect Src { src(): () -> Unit }
        fun id[A](a: A): A = a
        fun twice[A, e](f: () -> A / e): A / e = { f(); f() }
        fun compose[A, B, C, e](f: (A) -> B / e, g: (B) -> C / e): ((A) -> C / e) = { a -> g(f(a)) }
        fun counted[A, e](n: Int, f: () -> A / e): (Int, A) / e = (n, f())
        fun withLog[A, e](log: (String) -> Unit / e, f: () -> A / e): A / e = { log("start"); f() }
    """

    @Test
    fun `what a function that is passed only does is not in the result`() {
        for ((_, source) in listOf(
            "map counts and gives functions" to """fun t() = { var n = 0; val fs = [1, 2].map { x -> n = n + 1; { k: Int -> x + k } }; scope { fs.forEach { f -> fork { f(1); () }; () } } }""",
            "map counts and gives records with functions" to """fun t() = { var n = 0; val js = ["a", "b"].map { s -> n = n + 1; Job(s, { () }) }; scope { js.forEach { j -> fork { val r = j.run; r() }; () } } }""",
            "fold with a var, gives a function" to """fun t() = { var n = 0; val f = [1, 2].fold({ k: Int -> k }) { g, x -> n = n + 1; { k: Int -> x + k } }; scope { fork { f(1); () }; () } }""",
            "named arguments in another order, and it counts" to """fun mk[A, e](n: Int = 1, a: A, f: () -> Unit / e): A / e = { f(); a }
                fun t() = { var n = 0; val g = mk(f = { n = n + 1 }, a = { k: Int -> () }); scope { fork { g(1) }; () } }""",
            "fold with named arguments counts" to """fun t() = { var n = 0; val g = [1].fold(f = { a, x -> n = n + 1; a }, init = { k: Int -> () }); scope { fork { g(1) }; () } }""",
            "twice counts, gives a function" to """fun t() = { var n = 0; val f = twice { n = n + 1; { k: Int -> k } }; scope { fork { f(1); () }; () } }""",
            "counted at the top of a chain" to """fun t() = { var n = 0; val (_, f) = counted(1) { n = n + 1; { k: Int -> k } }; scope { fork { f(1); () }; () } }""",
            "recover around making a function" to """fun t() = { var n = 0; val f = recover({ n = n + 1; { k: Int -> k } }) { _: String -> { k: Int -> 0 } }; scope { fork { f(1); () }; () } }""",
            "recover, only the fallback counts" to """fun t() = { var n = 0; val f = recover({ { k: Int -> k } }) { _: String -> { n = n + 1; { k: Int -> 0 } } }; scope { fork { f(1); () }; () } }""",
            "scope gives a function" to """fun t() = { var n = 0; val f = scope { n = n + 1; { k: Int -> k } }; scope { fork { f(1); () }; () } }""",
            "withLog logs to a var" to """fun t() = { var log = ""; val f = withLog({ s -> log = log + s }) { { k: Int -> k } }; scope { fork { f(1); () }; () } }""",
            "filter with a var over functions" to """fun t() = { var n = 0; val js = [Job("a", { () })].filter { j -> n = n + 1; j.name == "a" }; scope { js.forEach { j -> fork { val r = j.run; r() }; () } } }""",
            "id called with both" to """fun t() = { var n = 0; val a = id({ n = n + 1 }); val b = id({ () }); a(); scope { fork(b); () } }""",
            "id on boxes" to """fun t() = { var n = 0; val a = id(Box({ n = n + 1 })); val b = id(Box({ () })); val g = a.f; g(); val h = b.f; scope { fork(h); () } }""",
            "twice given both" to """fun t() = { var n = 0; twice { n = n + 1 }; scope { fork { twice { () } }; () } }""",
            "own function with callback and task" to """fun each[e](on: (Int) -> Unit / e, task: () -> Unit): Unit / {Fiber | e} = { on(1); fork(task); on(2) }
                fun t() = { var n = 0; scope { each({ k -> n = n + k }, { () }) } }""",
            "function parameter that is given a callback" to """fun apply2[e](f: (() -> Unit / e) -> Unit / e, x: () -> Unit / e): Unit / e = f(x)
                fun t() = { var n = 0; apply2({ g -> g() }, { n = n + 1 }); scope { apply2({ g -> g() }, { () }) } }""",
            "par over the results of a counting map" to """fun t() = { var n = 0; val ts = ["a"].map { s -> n = n + 1; (s, { () }) }; par(ts) { p -> val (_, f) = p; f() }; () }""",
            "child specs made in a counting map" to """fun w(i: Int): Unit / {Actor[String]} = { receive(); () }
                fun t() = { var n = 0; val s = ["a", "b"].map { k -> n = n + 1; val i = n; child(childKey[String](k), { w(i) }) }; spawn("sup") { supervise(OneForOne(1, 1.seconds), s) }; () }""",
            "handler that keeps functions of its fiber" to """fun t() = { var n = 0; handle { reg({ n = n + 1 }) } with Reg { reg(f) -> { f(); resume(()) } }; scope { handle scope { fork { reg({ () }) }; () } with Reg { reg(f) -> { f(); resume(()) } } } }""",
            "compose with a var elsewhere" to """fun t() = { var n = 0; val a = compose({ x: Int -> n = n + x; x }, { x: Int -> x }); a(1); val b = compose({ x: Int -> x }, { x: Int -> x }); scope { fork { b(1); () }; () } }""",
            "user map, counts" to """fun mymap[A, B, e](xs: List[A], f: (A) -> B / e): List[B] / e = xs.map { x -> f(x) }
                fun t() = { var n = 0; val fs = mymap([1]) { x -> n = n + 1; { k: Int -> x + k } }; scope { fs.forEach { f -> fork { f(1); () }; () } } }""",
            "user map, passes f by name" to """fun mymap[A, B, e](xs: List[A], f: (A) -> B / e): List[B] / e = xs.map(f)
                fun t() = { var n = 0; val fs = mymap([1]) { x -> n = n + 1; { k: Int -> x + k } }; scope { fs.forEach { f -> fork { f(1); () }; () } } }""",
            "local maker that counts" to """fun t() = { var n = 0; val mk = { k: Int -> n = n + 1; { j: Int -> j + k } }; val f = mk(1); scope { fork { f(1); () }; () } }""",
            "local maker passed by name" to """fun t() = { var n = 0; val mk = { k: Int -> n = n + 1; { j: Int -> j + k } }; val fs = [1].map(mk); scope { fs.forEach { f -> fork { f(1); () }; () } } }""",
            "callback before a function is made" to """fun make[e](on: () -> Unit / e, k: Int): (Int) -> Int / e = { on(); { j: Int -> j + k } }
                fun t() = { var n = 0; val f = make({ n = n + 1 }, 1); scope { fork { f(1); () }; () } }""",
            "callback before a record is made" to """fun make[e](on: () -> Unit / e, run: () -> Unit): Job / e = { on(); Job("a", run) }
                fun t() = { var n = 0; val j = make({ n = n + 1 }, { () }); val r = j.run; scope { fork { r() }; () } }""",
            "timeout around making a function" to """fun t() = { var n = 0; val o = timeout(1.seconds) { n = n + 1; { k: Int -> k } }; match o { Some(f) -> scope { fork { f(1); () }; () }; None -> () } }""",
        )) ok("$calls\n$source\nfun main() = ()")
    }

    @Test
    fun `a call can give what it is given`() {
        for ((name, source) in listOf(
            "map gives functions that count" to """fun t() = { var n = 0; val fs = [1, 2].map { x -> { n = n + x } }; val gs = [1].map { x -> { k: Int -> n = n + k } }; scope { gs.forEach { f -> fork { f(1) }; () } } }""",
            "map gives each its own var, used twice" to """fun t() = { val fs = [1].map { x -> var n = 0; { k: Int -> n = n + k } }; scope { fs.forEach { f -> fork { f(1) }; fork { f(2) }; () } } }""",
            "id of a counting function" to """fun t() = { var n = 0; val b = id({ n = n + 1 }); scope { fork(b); () } }""",
            "twice gives a counting function" to """fun t() = { var n = 0; val f = twice { { k: Int -> n = n + k } }; scope { fork { f(1) }; () } }""",
            "composed function counts" to """fun t() = { var n = 0; val b = compose({ x: Int -> n = n + x; x }, { x: Int -> x }); scope { fork { b(1); () }; () } }""",
            "recover gives a counting function" to """fun t() = { var n = 0; val f = recover({ { k: Int -> k } }) { _: String -> { k: Int -> n = n + k; k } }; scope { fork { f(1); () }; () } }""",
            "keeps it in a lambda" to """fun later(f: (Int) -> Unit): (Int) -> Unit = { k -> f(k + 1) }
                fun t() = { var n = 0; val g = later { k -> n = n + k }; scope { fork { g(1) }; () } }""",
            "through fold" to """fun t() = { var n = 0; val f = [1].fold({ k: Int -> n = n + k }) { g, x -> { k: Int -> g(k + x) } }; scope { fork { f(1) }; () } }""",
            "returns the function from an if" to """fun pick2(c: Boolean, a: () -> Unit, b: () -> Unit): () -> Unit = if c { a } else { b }
                fun t() = { var n = 0; val f = pick2(true, { () }, { n = n + 1 }); scope { fork(f); () } }""",
            "through a local lambda" to """fun t() = { var n = 0; val wrap = { f: () -> Unit -> { k: Int -> f() } }; val g = wrap({ n = n + 1 }); scope { fork { g(1) }; () } }""",
            "through a parameter function" to """fun via(w: (() -> Unit) -> Box, f: () -> Unit): Box = w(f)
                fun t() = { var n = 0; val b = via({ f -> Box(f) }, { n = n + 1 }); val g = b.f; scope { fork(g); () } }""",
            "through a record of functions" to """record W(w: (() -> Unit) -> Box)
                fun t() = { var n = 0; val r = W({ f -> Box(f) }); val w = r.w; val b = w({ n = n + 1 }); val g = b.f; scope { fork(g); () } }""",
            "recursion hands it over" to """fun deep(n: Int, f: () -> Unit): Box = if n == 0 { Box(f) } else { deep(n - 1, f) }
                fun t() = { var n = 0; val b = deep(3, { n = n + 1 }); val g = b.f; scope { fork(g); () } }""",
            "a var in the callee holds it" to """fun hold(f: () -> Unit): Box = { var h = f; h = f; Box(h) }
                fun t() = { var n = 0; val b = hold({ n = n + 1 }); val g = b.f; scope { fork(g); () } }""",
            "own parameter comes back" to """fun t() = { var n = 0; val fs = [({ n = n + 1 })].map { f -> f }; scope { fs.forEach { f -> fork(f); () } } }""",
            "own parameter comes back in a function" to """fun t() = { var n = 0; val fs = [({ n = n + 1 })].map { f -> { k: Int -> f() } }; scope { fs.forEach { f -> fork { f(1) }; () } } }""",
            "user map by name, parameter comes back" to """fun mymap[A, B, e](xs: List[A], f: (A) -> B / e): List[B] / e = xs.map(f)
                fun t() = { var n = 0; val fs = mymap([({ n = n + 1 })]) { f -> f }; scope { fs.forEach { f -> fork(f); () } } }""",
            "fold gives an element" to """fun t() = { var n = 0; val f = [({ n = n + 1 })].fold({ () }) { a, x -> x }; scope { fork(f); () } }""",
            "named arguments in another order, and it gives a counting one" to """fun mk[A, e](n: Int = 1, a: A, f: () -> Unit / e): A / e = { f(); a }
                fun t() = { var n = 0; val g = mk(f = { () }, a = { k: Int -> n = n + k }); scope { fork { g(1) }; () } }""",
            "fold gives a named start" to """fun t() = { var n = 0; val g = [1].fold(f = { a, x -> a }, init = { k: Int -> n = n + k }); scope { fork { g(1) }; () } }""",
            "fold gives an element, with named arguments" to """fun t() = { var n = 0; val g = [({ k: Int -> n = n + k })].fold(f = { a, x -> x }, init = { k: Int -> () }); scope { fork { g(1) }; () } }""",
            "fold gives the start" to """fun t() = { var n = 0; val f = [1].fold({ n = n + 1 }) { a, x -> a }; scope { fork(f); () } }""",
            "filter keeps them" to """fun t() = { var n = 0; val fs = [({ n = n + 1 })].filter { f -> true }; scope { fs.forEach { f -> fork(f); () } } }""",
            "failure carries it to the fallback" to """fun t() = { var n = 0; val f = recover({ fail({ n = n + 1 }) }) { g: () -> Unit -> g }; scope { fork(f); () } }""",
            "local maker gives a counting one" to """fun t() = { var n = 0; val mk = { k: Int -> { j: Int -> n = n + k } }; val f = mk(1); scope { fork { f(1) }; () } }""",
            "local maker with its own var" to """fun t() = { val mk = { k: Int -> var n = 0; { j: Int -> n = n + k } }; val f = mk(1); scope { fork { f(1) }; fork { f(1) }; () } }""",
            "local maker returns its parameter" to """fun t() = { var n = 0; val mk = { f: () -> Unit -> f }; val f = mk({ n = n + 1 }); scope { fork(f); () } }""",
            "callback goes to a parameter" to """fun via[A](x: () -> Unit, f: (() -> Unit) -> A): A = f(x)
                fun t() = { var n = 0; val b = via({ n = n + 1 }) { g -> g }; scope { fork(b); () } }""",
            "callback goes to a parameter inside a lambda" to """fun via[A](x: () -> Unit, f: (() -> Unit) -> A): A = f({ x() })
                fun t() = { var n = 0; val b = via({ n = n + 1 }) { g -> g }; scope { fork(b); () } }""",
            "continuation style gives it" to """fun cps[A](k: ((A) -> Unit) -> Unit, z: A): A = { var r = z; k({ a -> r = a }); r }
                fun t() = { var n = 0; val f = cps({ put -> put({ n = n + 1 }) }, { () }); scope { fork(f); () } }""",
            "out of a handler" to """fun get(): () -> Unit / {Src} = src()
                fun t() = { var n = 0; scope { handle scope { val f = get(); fork(f); () } with Src { src() -> resume({ n = n + 1 }) } } }""",
            "out of a handler, called in another fiber" to """fun get(): () -> Unit / {Src} = src()
                fun t() = { var n = 0; handle { par([1, 2]) { _ -> val f = get(); f() }; () } with Src { src() -> resume({ n = n + 1 }) } }""",
            "in and out of a handler" to """effect Slot { put(f: () -> Unit): Unit; take(): () -> Unit }
                fun slot[A, e](body: () -> A / {Slot | e}): A / e = {
                  var f = ({ () })
                  handle body() with Slot { put(g) -> { f = g; resume(()) }; take() -> resume(f) }
                }
                fun swap(f: () -> Unit): () -> Unit / {Slot} = { put(f); take() }
                fun t() = { var n = 0; slot { val g = swap({ n = n + 1 }); scope { fork(g); () } } }""",
            "generic effect gives it" to """effect Cell[A] { get(): A }
                fun read[A](): A / {Cell[A]} = get()
                fun t() = { var n = 0; handle { val f: () -> Unit = read(); scope { fork(f); () } } with Cell { get() -> resume({ n = n + 1 }) } }""",
            "two levels of functions" to """fun t() = { var n = 0; val f = [1].map { x -> { y: Int -> { z: Int -> n = n + z } } }; scope { f.forEach { g -> val h = g(1); fork { h(1) }; () } } }""",
            "wrapped twice" to """fun inner[A](f: () -> List[A]): List[A] = f()
                fun outer[A](f: () -> List[A]): List[A] = inner { f() }
                fun t() = { var n = 0; val fs = outer { [({ n = n + 1 })] }; scope { fs.forEach { f -> fork(f); () } } }""",
            "out of a handler through a lambda" to """fun t() = { var n = 0; scope { handle scope { val g = { k: Int -> src() }; val f = g(1); fork(f); () } with Src { src() -> resume({ n = n + 1 }) } } }""",
            "out of a handler through a passed lambda" to """fun t() = { var n = 0; scope { handle scope { val f = twice { src() }; fork(f); () } with Src { src() -> resume({ n = n + 1 }) } } }""",
            "a clause gives its parameter" to """fun back(f: () -> Unit): () -> Unit = handle { reg(f); ({ () }) } with Reg { reg(g) -> g }
                fun t() = { var n = 0; val f = back({ n = n + 1 }); scope { fork(f); () } }""",
            "a clause gives it to the caller" to """fun keep(b: () -> Unit / {Reg}): () -> Unit = handle { b(); ({ () }) } with Reg { reg(g) -> g }
                fun t() = { var n = 0; val f = keep { reg({ n = n + 1 }) }; scope { fork(f); () } }""",
            "a lambda puts it in a var" to """fun t() = { var n = 0; var g = ({ () }); [({ n = n + 1 })].forEach { f -> g = f }; val h = g; scope { fork(h); () } }""",
            "a lambda puts it in a var, called itself" to """fun t() = { var n = 0; var g = ({ () }); val set = { f: () -> Unit -> g = f }; set({ n = n + 1 }); val h = g; scope { fork(h); () } }""",
            "a lambda forks what it gets from a callee" to """fun each(on: (() -> Unit) -> Unit / {Fiber}): Unit / {Fiber} = { var n = 0; on({ n = n + 1 }); n = 2 }
                fun t() = scope { each { f -> fork(f); () } }""",
            "a lambda keeps what a callee gives it" to """fun each(on: (() -> Unit) -> Unit): Unit = { var n = 0; on({ n = n + 1 }) }
                fun t() = { var g = ({ () }); each { f -> g = f }; val h = g; scope { fork(h); fork(h); () } }""",
            "a parameter named again" to """fun f(xs: List[() -> Unit]): Unit / {Fiber} = { var g = ({ () }); xs.forEach { x -> g = x }; val h = g; scope { fork(h); () } }
                fun t() = { var n = 0; scope { f([({ n = n + 1 })]) } }""",
        )) assertContains(errors("$calls\n$source\nfun main() = ()").joinToString("\n"), "cannot be shared with another fiber or actor", message = name)
    }

    @Test
    fun `true and false are not all there is in an Any`() {
        rejects("match does not cover _", "fun f(e: Any): Int = match e { true -> 1; false -> 0 }")
        ok("fun f(e: Any): Int = match e { true -> 1; false -> 0; _ -> 2 }")
        ok("fun f(e: Any): Int = match e { () -> 1; _ -> 2 }")
        ok("fun f(e: Boolean): Int = match e { true -> 1; false -> 0 }")
    }

    @Test
    fun `operations do not hide methods`() {
        val effects = "effect Db { get(k: Int): Int }\neffect Cache { get(k: Int): Int }\n"
        ok(effects + "fun f(m: Map[Int, Int]) = m.get(1)")
        rejects("'get' is ambiguous: write Cache.get or Db.get", effects + "fun f() = get(1)")
        rejects("'get' is ambiguous: write Cache.get or Db.get", effects + "fun f(n: Int) = n.get()")
    }

    @Test
    fun `a function that receives does not get to another fiber`() {
        val message = "uses the actor's mailbox, but"
        val receives = "{ spawn(\"a\") { scope { F({ val m: Int = receive(); () }) }; () }; () }"
        fun all(decl: String) = rejects(message, "$decl\nfun main() = " + receives.replace("F", "bg"))
        all("fun bg[e](f: () -> Unit / e): Unit / {Fiber | e} = { par([1]) { _ -> f() }; () }")
        all("fun bg[e](f: () -> Unit / e): Unit / {Fiber | e} = race([f])")
        all("fun bg(f) = { fork { f() }; () }")
        all("fun bg[e](f: () -> Unit / e): Unit / {Fiber | e} = other(f)\nfun other[e](f: () -> Unit / e): Unit / {Fiber | e} = { fork(f); () }")
        ok("fun main() = { spawn(\"a\") { val m: Int = receive(); par([m]) { n -> println(\"${'$'}{n}\") }; val n = receive(); timeout(1.second) { receive() }; () }; () }")
        ok("fun bg[e](f: () -> Unit / e): Unit / {Fiber | e} = { fork(f); () }\nfun main() = scope { bg { spawn(\"a\") { val m: Int = receive(); () }; () } }")
    }

    @Test
    fun `denied effects do not hide in a live runtime`() {
        val stamp = "fun stamp(): Int = Runtime.live.run { Clock.sleep(5.millis); nextInt(10) }\nfun main() = println(\"${'$'}{stamp()}\")"
        assertEquals(listOf("test 1:45 Clock.sleep performs Clock"), denied(stamp, "Clock"))
        assertEquals(emptyList(), denied(stamp, "Cluster"))
        assertEquals("Runtime.live.run at test.krv:1:33 performs Clock:\n  test.krv:1:45: the function calls Clock.sleep", why(stamp, "Clock"))
        // Simulated time is no clock, and what the program handles around the run is handled.
        assertEquals(emptyList(), denied(stamp.replace("live", "deterministic(1)"), "Clock"))
        val handled = "fun main(): Unit / {} = handle Runtime.live.run { println(\"a\") } with Console { println(s) -> resume(()); readLine() -> resume(None) }"
        assertEquals(emptyList(), denied(handled, "Console", "Clock"))
    }

    @Test
    fun `a name is in a pattern or clause only once`() {
        val p = "type P = P(a: Int, b: Int)\neffect Put { put(a: Int, b: Int): Int }\n"
        rejects("the name 'a' is in this pattern twice", p + "fun f(x: P) = match x { P(a, a) -> a }")
        rejects("the name 'a' is in this pattern twice", p + "fun f(x: P) = { val (a, P(_, a)) = (1, x); a }")
        rejects("the clause for 'put' has the name 'a' twice", p + "fun f() = handle put(1, 2) with Put { put(a, a) -> resume(a) }")
        ok(p + "fun f(x: P) = match (x, x) { (P(_, _), P(a, _)) -> a }\nfun g() = handle put(1, 2) with Put { put(_, _) -> resume(1) }")
        // It would not be clear which one is meant.
        val taken = "'resume' is what a handler clause goes on with"
        rejects(taken, p + "fun f() = handle put(1, 2) with Put { put(resume, b) -> resume(b) }")
        rejects(taken, p + "fun f() = handle put(1, 2) with Put { put(a, b) -> { val r = resume(1); val resume = { x: Int -> x }; resume(r) } }")
        rejects(taken, p + "fun f() = handle put(1, 2) with Put { put(a, b) -> { val g = ({ resume: Int -> resume }); resume(g(1)) } }")
        ok("fun f(resume: Int) = resume")
    }

    @Test
    fun `calls with the wrong arguments are errors and nothing worse`() {
        rejects("answer takes no arguments, so it cannot be called on a value", "fun answer(): Int = 42\nfun main() = println(1.answer().toString)")
        rejects("actorName takes 1 argument(s) but got 2", "fun main() = {\n  actorName(\"a\", \"b\")\n  ()\n}")
    }

    @Test
    fun `a var does not get to another fiber through a handler`() {
        val box = "effect Slot { put(f: () -> Unit / {Mutation}): Unit; take(): (() -> Unit / {Mutation}) }\n" +
            "fun slot[A, e](body: () -> A / {Slot | e}): A / e = {\n  var f: () -> Unit / {Mutation} = ({ () })\n" +
            "  handle body() with Slot { put(g) -> { f = g; resume(()) }; take() -> resume(f) }\n}\n"
        val rejected = "cannot be shared with another fiber or actor"
        fun all(body: String) = rejects(rejected, sharing + "\n" + box + "fun main() = { var x = 0; $body }")
        fun none(body: String) = ok(sharing + "\n" + box + "fun main() = { var x = 0; $body }")
        // What an operation gives to whoever performs it.
        shares("handle { par([1, 2]) { _ -> val f = src(); f() }; () } with Src { src() -> resume({ x = x + 1 }) }")
        shares("handle { par([1, 2]) { _ -> val f = src(); f() }; () } with Src { src() -> { val r = resume; r({ x = x + 1 }) } }")
        shares("handle { val s = src; par([1, 2]) { _ -> val f = s(); f() }; () } with Src { src() -> resume({ x = x + 1 }) }")
        // What a clause keeps, from either side.
        all("slot { put({ x = x + 1 }); scope { fork { val f = take(); f() }; () } }")
        all("slot { scope { fork { var y = 0; put({ y = y + 1 }); y = 2 }; () }; val f = take(); f() }")
        all("slot { val p = put; scope { fork { var y = 0; p({ y = y + 1 }); y = 2 }; () }; val f = take(); f() }")
        assertContains(
            whyVar("x", sharing + "\n" + box + "fun main() = { var x = 0; slot { put({ x = x + 1 }); scope { fork { val f = take(); f() }; () } } }"),
            "'main' passes a function that performs Slot.take to Fiber.fork, which hands it to another fiber or actor",
        )
        // These stay in one fiber, or use no var.
        none("slot { put({ x = x + 1 }); val f = take(); f() }")
        none("scope { fork { slot { var y = 0; put({ y = y + 1 }); val f = take(); f() } }; x = 1 }")
        none("slot { put({ () }); scope { fork { val f = take(); f() }; () } }")
        fine("scope { fork { var y = 0; handle { val f = src(); f() } with Src { src() -> resume({ y = y + 1 }) } }; x = 1 }")
        fine("scope { handle scope { fork { var y = 0; reg({ y = y + 1 }) }; () } with Reg { reg(f) -> { f(); resume(()) } } }; x = 1")
    }

    @Test
    fun `a type is not an address because of its name`() {
        for (name in listOf("Ref", "ActorName", "ChildKey"))
            rejects("cannot be shared", "record $name[A](value: A)\nfun main() = { var n = 0; val r = $name({ n = n + 1 }); par([1, 2]) { _ -> val f = r.value; f() }; () }")
    }

    @Test
    fun `no mailbox takes functions`() {
        val use = "fun use(me: Ref[() -> Unit]): Unit / {Actors} = { var n = 0; send(me, { n = n + 1 }) }\n"
        rejects("cannot be a message type", use + "fun main() = { val me = self(); use(me); val f = receive(); f() }")
        rejects("cannot be a message type", use + "fun main() = { val s = self; use(s()); val f = receive(); f() }")
        rejects("cannot be a message type", use + "test \"t\" { use(self()) }")
        ok("fun main() = { val me = self(); send(me, 1); println(\"${'$'}{receive() + 1}\") }")
    }

    @Test
    fun `the first failure counts, also if it is that of the scope's body`() {
        val source = """
            fun main() = Runtime.deterministic(1).run { scope {
              fork { try { () } finally { Clock.sleep(2.seconds); assert(false, "second") } }
              Clock.sleep(1.second)
              assert(false, "first")
            } }
        """
        assertEquals("first", assertFailsWith<Panic> { run(source) }.msg)
    }

    @Test
    fun `a finally block goes on after joining a task that has failed`() {
        fun body(use: String) = """
            Runtime.deterministic(1).run { println(recover({ scope {
              val t: Task[Int] = fork { Clock.sleep(1.second); fail("boom") }
              try { Clock.sleep(1.minute); "x" } finally { $use; println("closed") }
            } }) { e -> e }) }
        """
        assertEquals("None\nclosed\nboom", main(body("println(joinOption(t).toString)")))
        run("fun main() = {\n${body("join(t)")}\n}", emptyList()) { out, err ->
            assertEquals("boom", out.trimEnd())
            assertContains(err, "a 'finally' block crashed: joined a task that has failed; use joinOption")
        }
        // In a scope of its own, that scope says what is wrong, and only once.
        run("fun main() = {\n${body("recover({ scope { val u: Task[Int] = fork { fail(\"inner\") }; join(u); () } }) { e -> println(e) }")}\n}", emptyList()) { out, err ->
            assertEquals("inner\nclosed\nboom", out.trimEnd())
            assertEquals("", err)
        }
    }

    @Test
    fun `too many steps end the whole run, whoever takes them`() = assertEquals(
        "still running after 1000000 steps; Runtime.deterministic(seed, maxSteps = ...) allows more",
        // `main` never gets to a next step, and a supervisor would start the actor again.
        panic("Runtime.deterministic(1).run { spawn(\"sup\") { supervise(OneForOne(3, 10.seconds), [child(k, { spin() })]) }; Clock.sleep(1.second) }", "val k: ChildKey[Int] = childKey(\"k\")\nfun spin(): Unit / {Fiber} = { yield(); spin() }"),
    )

    @Test
    fun `output is not ASCII`() {
        val (out, err) = System.out to System.err
        val bytes = ByteArrayOutputStream()
        try {
            System.setOut(PrintStream(bytes, true, Charsets.US_ASCII))
            fixOutput()
            kotlin.io.print("h\u00e9")
            assertEquals("h\u00e9", bytes.toString(Charsets.UTF_8))
            // Someone chose this one.
            bytes.reset()
            System.setOut(PrintStream(bytes, true, Charsets.ISO_8859_1))
            fixOutput()
            kotlin.io.print("\u00e9")
            assertEquals(1, bytes.size())
            bytes.reset()
            fixOutput(always = true)
            kotlin.io.print("\u00e9")
            assertEquals(2, bytes.size())
        } finally {
            System.setOut(out)
            System.setErr(err)
        }
    }

    @Test
    fun `a failure in a fiber does not get to a handler inside its scope`() {
        val rejected = "a failure of this fiber goes to its scope, past the handler for Fail that is around the fork"
        rejects(rejected, "fun main() = scope { recover({ fork { fail(\"a\") }; () }) { _ -> () } }")
        rejects(rejected, "fun main() = scope { recover({ [1].forEach { n -> fork { fail(n) }; () } }) { _ -> () } }")
        rejects(rejected, "fun main() = recover({ scope { mapFail({ fork { fail(1) }; () }) { n -> \"b\" } } }) { _ -> () }")
        rejects(rejected, "fun main() = scope { handle { fork { fail(\"a\") }; () } with Fail { fail(_) -> () } }")
        val bg = "fun bg[e](f: () -> Unit / e): Unit / {Fiber | e} = { fork { f() }; () }"
        // Not seen before it happens. The Int that the outer handler expects must not be a String.
        val hidden = "recover({ scope { recover({ bg { fail(\"a\") } }) { s -> println(s) }; if 1 > 2 { fail(1) } } }) { n -> println(\"${'$'}{n + 1}\") }"
        assertEquals("a forked fiber failed inside a handler for Fail that is inside its scope: uncaught failure: \"a\"", panic(hidden, bg))
        assertEquals("a", main("recover({ scope { bg { fail(\"a\") } } }) { s -> println(s) }", bg))
        assertEquals("a", main("scope { recover({ scope { fork { fail(\"a\") }; () } }) { s -> println(s) } }"))
        assertEquals("a", main("scope { recover({ par([1]) { _ -> fail(\"a\") }; () }) { s -> println(s) } }"))
        assertEquals("a", main("scope { fork { recover({ fail(\"a\") }) { s -> println(s) } }; () }"))
    }

    @Test
    fun `a handler gets errors of its own type only, in functions with inferred rows too`() {
        val call = "\nfun main() = { val r = recover({ a({ fail(\"boom\") }) }) { s: String -> s.size }; println(\"${'$'}{r}\") }"
        assertEquals("4", run("fun a(g) = { val x = g(); x + (handle g() + fail(1) with Fail { fail(n) -> n + 1 }) }$call"))
        // A function that is kept has its own errors and those of g in one row, so whoever handles them gets both.
        // Here that is this handler, which only gets those that the row names.
        assertEquals("4", run("fun a[e](g: () -> Int / e): Int / e = [{ g() + fail(1) }].fold(0) { _, f -> recover(f) { n -> n + 1 } }$call"))
        assertEquals("4", run("fun a[e](g: () -> Int / e): Int / e = [{ g() }, { fail(1) }].fold(0) { _, f -> recover(f) { n -> n + 1 } }$call"))
        // A lambda before a dot is not kept. But if what comes after that does not handle its errors, they are in one row again.
        assertEquals("4", run("fun a[e](g: () -> Int / e): Int / e = ({ g() + fail(1) }).recover({ n -> n + 1 })$call"))
        rejects("nothing handles Int, ", "fun twice[e](g: () -> Int / e): Int / e = g() + g()\nfun a[e](g: () -> Int / e): Int / {Fail[Int] | e} = ({ g() + fail(1) }).twice()$call")
        rejects(
            "'n' has no type, as it can be Int | String",
            "fun a(k: Int) = {\n  if k > 0 { handle { a(k - 1); fail(1) } with Fail { fail(n) -> println(\"${'$'}{n + 1}\") } }\n  if k == 0 { fail(\"s\") }\n}\nfun main() = recover({ a(1) }) { s -> println(s) }",
        )
        val state = "effect State[S] { get(): S }\nfun a(g) = { g(); handle { g(); println(\"${'$'}{get() + 1}\") } with State { get() -> resume(1) } }\n"
        assertEquals("s!\ns!\n2", run(state + "fun main() = handle a({ println(get() + \"!\") }) with State { get() -> resume(\"s\") }"))
        // The same types, or errors that the handler never sees.
        assertEquals("8", run("fun a(g) = { val x = g(); x + (handle g() + fail(1) with Fail { fail(n) -> n + 1 }) }\nfun main() = println(\"${'$'}{recover({ a({ if 1 > 0 { 6 } else { fail(3) } }) }) { n -> n }}\")"))
        assertEquals("s", run("fun h[A, e](body: () -> A / {Fail[Int] | e}, or: () -> A / e): A / e = recover(body) { _ -> or() }\nfun main() = recover({ h({ fail(1) }, { fail(\"s\") }) }) { s -> println(s) }"))
    }

    @Test
    fun `a handler that gets nothing`() {
        val log = "effect Log { log(s: String): Unit }\n"
        val rest = "fun quiet[A, e](f: () -> A / e): A / e = "
        val nothing = "this handler gets nothing: the Log of a function that is passed in goes to the caller"
        rejects(nothing, log + rest + "handle f() with Log { log(_) -> resume(()) }")
        // What `resume` can perform by its type is not what is performed, and a clause is not inside of its handler.
        rejects(nothing, log + rest + "handle { handle { State.get(); f() } with State { get() -> resume(1) } } with Log { log(_) -> resume(()) }\neffect State { get(): Int }")
        rejects(nothing, log + rest + "handle f() with Log { log(_) -> { log(\"a\"); resume(()) } }".let { "handle { $it } with Log { log(_) -> resume(()) }".replace("handle f() ", "handle { log(\"b\"); f() } ") }.replace("log(_) -> { log(\"a\"); resume(()) }", "log(_) -> resume(())"))
        ok(log + rest + "handle { log(\"a\"); f() } with Log { log(_) -> resume(()) }")
        ok(log + rest + "handle { [f].map({ g -> { log(\"a\"); g() } }); f() } with Log { log(_) -> resume(()) }")
        ok(log + rest.replace("/ e)", "/ {Log | e})") + "handle f() with Log { log(_) -> resume(()) }")
        ok(log + "fun one() = handle { 1 } with Log { log(_) -> resume(()) }")
        val errors = "this handler gets nothing: the errors of a function that is passed in go to the caller"
        for (body in listOf("{ f() }", "f")) for (case in listOf("_ -> 1", "x: E -> 1")) {
            val f = "record E(n: Int)\nfun quiet[E1, e](f: () -> Int / e): Int / e = recover($body) { $case }"
            rejects(errors, f)
            ok(f.replace("/ e)", "/ {Fail[${if ("E" in case) "E" else "E1"}] | e})"))
        }
        ok("fun quiet[e](f: () -> Int / e): Int / e = recover({ f() + fail(\"a\") }) { s -> s.size }")
    }

    @Test
    fun `defaults of operations are checked`() {
        rejects("1:30 expected String but found Int", "effect Log { log(s: String = 5): Unit }")
        rejects("must be pure", "effect Log { log(s: String = stamp()): Unit }\nfun stamp(): String / {Console} = { println(\"a\"); \"b\" }")
        rejects("must be pure", "effect Log { log(n: Int = fail(\"x\")): Unit }")
        assertEquals("12 1", run("effect Eff { op(a: Int, b: String = \"${'$'}{a}\" + (a + 1).toString, c: Int = [a].size): String }\nfun main() = println(handle op(1) with Eff { op(a, b, c) -> resume(\"${'$'}{b} ${'$'}{c}\") })"))
        ok("effect Get[S] { get[T](s: S, all: List[T] = [], or: Option[S] = Some(s)): Unit }")
    }

    private fun ok(source: String) {
        Korvai.load("test.krv", source)
    }

    private fun rejects(message: String, source: String) = assertContains(errors(source).joinToString("\n"), message)

    // ---- Types ----

    @Test
    fun `there are no implicit conversions`() =
        rejects("1:26 '+' needs both sides to have the same type, but found String and Int", "fun f() = println(\"n = \" + 1)")

    @Test
    fun `wrong argument, missing argument and unknown parameter`() {
        val f = "fun f(n: Int, s: String): Unit = ()\n"
        rejects("expected Int but found String", f + "fun g() = f(\"a\", \"b\")")
        rejects("f is missing 's'", f + "fun g() = f(1)")
        rejects("f has no parameter 'x'", f + "fun g() = f(1, x = 2)")
    }

    @Test
    fun `inferred functions are generic`() = ok(
        "fun id(x) = x\nfun f(): Int = id(1)\nfun g(): String = id(\"a\")\n" +
            "fun even(n) = n == 0 || odd(n - 1)\nfun odd(n) = n != 0 && even(n - 1)\nfun h(): Boolean = even(3)",
    )

    @Test
    fun `type parameters are opaque inside`() = rejects("expected A but found Int", "fun f[A](x: A): A = 1")

    @Test
    fun `infinite types are rejected`() = rejects("", "fun f(x) = x(x)").also { assertFailsWith<CompileErrors> { ok("fun f(x) = x(x)") } }

    @Test
    fun `if without else gives Unit`() = rejects("expected Unit but found Int", "fun f(b: Boolean): Int = if b { 1 }")

    @Test
    fun `methods need a known type`() = rejects("the type of this value is not known here", "fun f(x) = x.size()")

    @Test
    fun `pub functions write their types`() = rejects("pub fun 'f' must write", "pub fun f(x) = x")

    @Test
    fun `only the prelude has extern and its private names stay private`() {
        rejects("only the prelude can declare extern", "extern fun f(): Int")
        rejects("unknown name 'superviseLoop'", "fun f() = superviseLoop")
    }

    @Test
    fun `a copy names fields of a record`() {
        val r = "record R(i: Int, s: String)\ntype T = A(i: Int) | B\nrecord Box[A](value: A)\n"
        rejects("R has no field 'x'", r + "fun f(r: R): R = r.copy(x = 1)")
        rejects("expected Int but found String", r + "fun f(r: R): R = r.copy(i = \"a\")")
        rejects("expected Int but found String", r + "fun f(b: Box[Int]): Box[Int] = b.copy(value = \"a\")")
        rejects("'i' is given twice", r + "fun f(r: R): R = r.copy(i = 1, i = 2)")
        rejects("copy needs the name of the field that this is for", r + "fun f(r: R): R = r.copy(1)")
        rejects("copy needs a field to change", r + "fun f(r: R): R = r.copy()")
        rejects("copy takes no type arguments", r + "fun f(r: R): R = r.copy[Int](i = 1)")
        rejects("R has no field or method 'copy'", r + "fun f(r: R) = r.copy")
        rejects("T has no field or method 'copy'", r + "fun f(t: T) = t.copy(i = 1)")
        rejects("the type of this value is not known here, so 'copy' cannot be looked up", r + "fun f() = { x -> x.copy(i = 1) }")
        rejects("performs Console, but 'f' must be pure", r + "fun f(r: R): R = r.copy(i = { println(\"x\"); 1 }())")
        // For others the name is free.
        ok(r + "fun copy(t: T, n: Int): T = match t { A(i) -> A(i + n); B -> B }\nfun f(t: T, r: R): (T, R) = (t.copy(1), r.copy(i = 1))")
    }

    @Test
    fun `copy says how to call it, and wins over a function of the program`() {
        val r = "record R(i: Int, s: String)\n"
        val own = "fun copy(r: R, n: Int): R = R(r.i + n, r.s)\n"
        fun fix(call: String, decls: String = r) = assertFailsWith<CompileErrors> { Korvai.load("test.krv", decls + "fun f(r: R) = $call") }.errors.single().fix
        val named = "call it with named values for the fields to change, as in copy(i = ...)"
        val other = "; to call the function 'copy' of this program, write copy(value, ...)"
        for (call in listOf("r.copy(1)", "r.copy()")) {
            assertEquals(named, fix(call))
            assertEquals(named + other, fix(call, r + own))
        }
        assertEquals(named, fix("r.copy"))
        assertEquals("its fields are i, s", fix("r.copy(n = 1)"))
        assertEquals("its fields are i, s$other", fix("r.copy(n = 1)", r + own))
        assertEquals("R(3, \"a\") R(5, \"a\")", main("val r = R(1, \"a\")\nprintln(\"${'$'}{copy(r, 2)} ${'$'}{r.copy(i = 5)}\")", r + own))
    }

    @Test
    fun `a copy holds what its fields do`() {
        val r = "record R(run: () -> Unit / {Mutation}, n: Int)\n"
        val fork = "scope { fork { (b.run)() }; () }"
        rejects("var 'x' cannot be shared with another fiber", r + "fun f() = { var x = 0; val a = R({ () }, 1); val b = a.copy(run = { x = x + 1 }); $fork }")
        rejects("var 'x' cannot be shared with another fiber", r + "fun f() = { var x = 0; val a = R({ x = x + 1 }, 1); val b = a.copy(n = 2); $fork }")
    }

    @Test
    fun `bytes are a type of their own`() {
        rejects("expected List[Int] but found List[String]", "fun f() = [\"a\"].toBytes")
        rejects("Bytes", "fun f(a: Bytes, b: Bytes) = a < b")
        // A program can still have a type of this name.
        ok("type Bytes = Few | Many\nfun f(b: Bytes): Int = match b { Few -> 1; Many -> 2 }")
    }

    // ---- Matching ----

    @Test
    fun `match must be exhaustive`() {
        val t = "type T = A | B(x: Option[Boolean])\n"
        rejects("match does not cover B(Some(false))", t + "fun f(t: T): Int = match t { A -> 1; B(None) -> 2; B(Some(true)) -> 3 }")
        rejects("match does not cover _", "fun f(n: Int): Int = match n { 1 -> 1 }")
        rejects("match does not cover A", t + "fun f(t: T): Int = match t { A if 1 == 1 -> 1; B(_) -> 2 }")
        rejects("this case can never match", t + "fun f(t: T): Int = match t { A -> 1; B(_) -> 2; _ -> 3 }")
        ok(t + "fun f(t: T, b: Boolean): Int = match (t, b) { (A, true) -> 1; (_, false) -> 2; (B(_), true) -> 3 }")
    }

    @Test
    fun `a match on a list has to cover every length`() {
        fun f(arms: String, item: String = "Int") = "fun f(xs: List[$item]): Int = match xs { $arms }"
        rejects("match does not cover []", f("[_, .._] -> 1"))
        rejects("match does not cover [_, ..]", f("[] -> 1"))
        rejects("match does not cover [_]", f("[] -> 1; [_, _, ..] -> 2"))
        rejects("match does not cover [_, _, _, ..]", f("[] -> 1; [_] -> 2; [_, _] -> 3"))
        rejects("match does not cover [_, _]", f("[1, ..] -> 1; [] -> 2; [_] -> 3; [_, _, _, ..] -> 4"))
        rejects("match does not cover [Some(_), None, ..]", f("[] -> 1; [None, ..] -> 2; [_, Some(_), ..] -> 3; [_] -> 4", "Option[Int]"))
        rejects("this case can never match", f("[] -> 1; [_, ..] -> 2; [_, _] -> 3"))
        rejects("this case can never match", f("[_] -> 1; [] -> 2; [_, _, ..] -> 3; _ -> 4"))
        rejects("this case can never match", f("[..all] -> 1; [] -> 2"))
        ok(f("[] -> 1; [true, ..] -> 2; [false] -> 3; [false, x, ..rest] -> if x { 4 } else { f(rest) }", "Boolean"))
        rejects("this pattern does not match []", "fun f(xs: List[Int]): Int = { val [x, ..] = xs; x }")
        ok("fun f(xs: List[Int]): List[Int] = { val [..all] = xs; all }")
    }

    @Test
    fun `list patterns are for lists, and the rest comes last`() {
        rejects("expected List[?1] but found Int", "fun f(n: Int): Int = match n { [] -> 1; _ -> 2 }")
        rejects("expected Int but found List[Int]", "fun f(xs: List[Int]): Int = match xs { [_, ..rest] -> rest; _ -> 2 }")
        rejects("expected String but found Int", "fun f(xs: List[String]): Int = match xs { [1] -> 1; _ -> 2 }")
        rejects("the name 'x' is in this pattern twice", "fun f(xs: List[Int]): Int = match xs { [x, ..x] -> 1; _ -> 2 }")
        for (p in listOf("[..xs, x]", "[.., x]", "[..a, ..b]", "[a, ..b, c, ..d]"))
            rejects("the rest of a list has to be the last thing in its pattern", "fun f(xs: List[Int]): Int = match xs { $p -> 1; _ -> 2 }")
        rejects("expected a name for the rest of the list after '..', but found '1'", "fun f(xs: List[Int]): Int = match xs { [..1] -> 1; _ -> 2 }")
    }

    /** Against trying all values, for patterns that look at no more than two items of a list. */
    @Test @Tag(RANDOM)
    fun `what a match covers is what its patterns match`() {
        val pos = Pos("test.krv", 1, 1)
        fun lists(items: List<Any?>): List<Any?> = (0..3).flatMap { n -> (0 until n).fold(listOf(emptyList<Any?>())) { all, _ -> all.flatMap { l -> items.map { l + it } } } }.map { listOf(it.toTypedArray()) }
        val inner = lists(listOf(true, false))
        val values = lists(inner)
        var random = java.util.SplittableRandom()
        fun list(item: () -> Pattern) = ListPat(List(random.nextInt(3)) { item() }, listOf(null, WildPat(pos), VarPat("r", pos))[random.nextInt(3)], pos)
        fun pattern(depth: Int): Pattern = when {
            random.nextInt(4) == 0 -> WildPat(pos)
            depth == 0 -> LitPat(random.nextInt(2) == 0, pos)
            else -> list { pattern(depth - 1) }
        }
        var covered = 0
        var all = 0
        forSeeds(1500) { seed ->
            all++
            random = java.util.SplittableRandom(seed.toLong())
            val rows = List(1 + random.nextInt(7)) { pattern(2) }
            var left = values
            rows.forEachIndexed { i, p ->
                val (now, later) = left.partition { match(p, it, null) !== NO_MATCH }
                assertEquals(now.isNotEmpty(), Exhaustive().useful(rows.take(i), p), "seed $seed, $rows")
                left = later
            }
            assertEquals(left.isEmpty(), Exhaustive().missing(rows) == null, "seed $seed, $rows")
            if (left.isEmpty()) covered++
        }
        assertTrue(SECONDS != null || covered in all / 15..all * 14 / 15, "$covered of $all")
    }

    @Test
    fun `val patterns must always match`() = rejects("this pattern does not match None", "fun f(o: Option[Int]): Int = { val Some(x) = o; x }")

    @Test
    fun `a value of type Any can be tested but never covered`() {
        ok("fun f(a: Any): Int = match a { Timeout -> 1; _ -> 2 }")
        rejects("match does not cover _", "fun f(a: Any): Int = match a { Timeout -> 1 }")
    }

    // ---- Effects ----

    @Test
    fun `no row means pure`() {
        rejects("2:3 Console.println performs Console, but 'f' must be pure", "fun f(): Unit =\n  println(\"x\")")
        ok("fun f(): Unit / {Console, Clock} = println(\"x\")")
    }

    @Test
    fun `an undeclared effect is found through inferred functions and lambdas`() {
        rejects("g performs Console, but 'f' must be pure", "fun g() = println(\"x\")\nfun f(): Unit = g()")
        rejects("performs Console", "fun f(): Unit = [1].forEach { _ -> println(\"x\") }")
        rejects("performs Console", "fun f(): Unit = { val g = { println(\"x\") }; g() }")
        rejects("performs Console", "fun f(): Unit = { val g = { println(\"x\") }; val h = [g]; h.forEach { k -> k() } }")
    }

    @Test
    fun `effects cannot be hidden in a fiber, an actor or a var`() {
        rejects("performs Console", "fun f(): Unit / {Fiber} = scope { fork { println(\"x\") }; () }")
        rejects("performs Console", "fun f(): Unit / {Actors} = { spawn(\"a\") { println(receive()) }; () }")
        rejects("Console", "fun f(n: Int): Unit = { var g = { () }; g(); g = { println(\"x\") }; g() }")
        rejects("Console", "fun f(): Unit = { var g = { () }; loop { g(); g = { println(\"x\") } } }")
    }

    @Test
    fun `effects pass through higher-order functions`() {
        val twice = "fun twice(f) = { f(); f() }\n"
        ok(twice + "fun f(): Unit / {Console} = twice { println(\"x\") }\nfun g(): Int = twice { 1 }")
        rejects("twice performs Console", twice + "fun f(): Unit = twice { println(\"x\") }")
        ok("fun both[A, e](a: () -> A / e, b: () -> A / e): A / e = { a(); b() }\nfun f(): Unit / {Console, Clock} = both({ println(\"x\") }, { Clock.sleep(1.second) })")
    }

    @Test
    fun `a named effect variable does not close a row`() = ok(
        "effect S { s(): Int }\nfun withS[A, e](b: () -> A / {S | e}): A / e = handle b() with S { s() -> resume(1) }\n" +
            "fun f[e](b: () -> Int / e): Int / {Console | e} = withS { b(); println(\"x\"); s() }",
    )

    @Test
    fun `an effect variable must be declared and must be allowed`() {
        rejects("unknown effect variable 'e'", "fun f(b: () -> Int / e): Int = 1")
        rejects("performs e, but 'f' must be pure", "fun f[e](b: () -> Int / e): Int = b()")
    }

    @Test
    fun `handling an effect removes it`() {
        val s = "effect S { s(): Int }\n"
        ok(s + "fun f(): Int = handle s() with S { s() -> resume(1) }")
        rejects("performs S", s + "fun f(): Int = handle s() with S { s() -> resume(s()) }")
        rejects("'main' performs S, which has no default handler", s + "fun main() = s()")
    }

    @Test
    fun `clauses and resume are typed`() {
        val s = "effect S { s(n: Int): String }\n"
        rejects("expected String but found Int", s + "fun f(): String = handle s(1) with S { s(n) -> resume(n) }")
        rejects("expected Int but found String", s + "fun f(): Int = handle { s(1); 1 } with S { s(n) -> \"x\" }")
    }

    // ---- One instance of each effect ----

    @Test
    fun `a row holds one Fail`() {
        rejects("a row can have only one Fail", "fun f(): Int / {Fail[Int], Fail[String]} = 1")
        val two = "fun a(): Int / {Fail[Int]} = fail(1)\nfun b(): Int / {Fail[String]} = fail(\"\")\n"
        rejects("b performs Fail[String], but 'f' allows only {Fail[Int]}", two + "fun f(): Int / {Fail[Int]} = a() + b()")
        ok(two + "fun f() = a() + b()\nfun g(): Int / {Fail[String | Int]} = f()")
        ok(
            two + "type E = N(n: Int) | S(s: String)\nfun f(): Int / {Fail[E]} = mapFail({ a() }) { n -> N(n) } + mapFail({ b() }) { s -> S(s) }",
        )
    }

    @Test
    fun `a handler cannot catch an error of another type through an effect variable`() {
        rejects("performs e, but", "fun a[e](g: () -> Int / e): Int / e = recover({ g() + fail(1) }) { n -> n + 1 }".replace("Int / e = ", "Int = "))
        val a = "fun a[e](g: () -> Int / e): Int / e = recover({ g() + fail(1) }) { n -> n + 1 }\n"
        ok(a + "fun f(): Int / {Fail[String]} = a { fail(\"x\") }")
        rejects("a performs Fail[String], but 'f' ", a + "fun f(): Int = a { fail(\"x\") }")
        ok(a + "fun f(): Int / {Fail[Int], Console} = a { println(\"x\"); fail(2) }")
        // If both are in the same row, whoever calls it gets both. The callee may come later in the file, and the limit passes through other generic functions.
        val both = "fun a[e](g: () -> Int / e): Int / {Fail[Int] | e} = g() + fail(1)\n"
        for (f in listOf(both + "fun f() = a { fail(\"x\") }", "fun f() = b { fail(\"x\") }\nfun b[e](g: () -> Int / e): Int / {Fail[Int] | e} = a(g)\n" + both)) {
            rejects("nothing handles Int | String", "$f\nfun main() = println(\"${'$'}{f()}\")")
            rejects("nothing handles Int, ", "$f\nfun main() = println(\"${'$'}{recover({ f() }) { s: String -> s.size }}\")")
        }
        // They have to be the same if only what is in the brackets tells them apart, as an error does not know that.
        rejects("performs Fail[Box[String]], but a runs it where Fail is Fail[Box[Int]]", "record Box[A](a: A)\nfun a[e](g: () -> Int / e): Int / {Fail[Box[Int]] | e} = g() + fail(Box(1))\nfun f() = a { fail(Box(\"x\")) }")
        rejects("nothing here fails with Int, only with String", "fun f(): Int = recover({ fail(\"x\") }) { n: Int -> n }")
    }

    // ---- Fibers and actors ----

    @Test
    fun `tasks cannot leave their scope`() = rejects("a Task cannot leave the scope", "fun f() = scope { fork { 1 } }")

    @Test
    fun `a forked fiber cannot receive`() = rejects("a forked fiber cannot use the actor's mailbox", "fun f() = scope { fork { receive() }; () }")

    @Test
    fun `fibers cannot share a var`() {
        rejects("var 'n' cannot be shared", "fun f() = { var n = 0; scope { fork { n = 1 }; () } }")
        rejects("var 'n' cannot be shared", "fun f() = { var n = 0; spawn(\"a\") { send(receive(), n) } }")
        ok("fun f() = scope { fork { var n = 0; n = 1 }; () }")
    }

    @Test
    fun `messages must be sendable`() {
        rejects("cannot be a message type: it contains a function", "type M = Run(f: () -> Unit)\nfun f() = spawn(\"a\") { match receive() { Run(g) -> g() } }")
        rejects("cannot be a message type: it contains a Task", "record M(t: Task[Int])\nfun g(): Unit / {Actor[M]} = { receive(); () }\nfun f() = spawn(\"a\") { g() }")
    }

    @Test
    fun `sends and watches are typed`() {
        val a = "fun a(): Unit / {Actor[Int]} = { receive(); () }\n"
        rejects("expected Int but found String", a + "fun f() = send(spawn(\"a\") { a() }, \"x\")")
        rejects("performs Actor[WatchEvent], but the Actor here is Actor[Int]", a + "fun f(): Unit / {Actor[Int], Actors} = watch(spawn(\"a\") { a() }) { e -> e }")
        rejects("must be pure", a + "fun f() = watch(spawn(\"a\") { a() }) { e -> { println(\"x\"); 1 } }")
    }

    @Test
    fun `an actor's failure does not reach whoever spawned it`() = ok("fun f(): Unit / {Actors} = { spawn(\"a\") { send(receive(), 1); fail(\"x\") }; () }")
}

class SimulationTest : KorvaiTest() {
    private fun det(body: String, decls: String = "", seed: Int = 1) = main("Runtime.deterministic($seed).run {\n$body\n}", decls)

    private val noisy = """
        fun scenario() = scope {
          val log = par([1, 2, 3, 4, 5]) { i -> { Clock.sleep(Random.nextInt(5).millis); yield(); (i, Clock.now(), Random.nextInt(100)) } }
          log.toString
        }
    """

    @Test
    fun `a seed fixes the run and seeds differ`() {
        val runs = (1..5).map { det("println(scenario())", noisy, seed = 7) }
        assertEquals(1, runs.toSet().size)
        assertEquals(5, (1..5).map { det("println(scenario())", noisy, seed = it) }.toSet().size)
    }

    @Test
    fun `resuming very often inside of a resume does not change a run`() {
        val decls = """
            effect Tick { tick(n: Int): Unit }
            fun ticks(n: Int): Unit / {Tick} = if n > 0 { tick(n); ticks(n - 1) }
            fun received(n: Int): String / {Actor[String]} = if n == 0 { "" } else { val x = receive(); x + received(n - 1) }
            fun order() = {
              val me = self()
              scope { ["a", "b", "c"].forEach { x -> fork {
                handle ticks(200) with Tick { tick(n) -> { if n % 20 == 0 { send(me, x) }; val u = resume(()); u } }
              } } }
              received(30)
            }
        """
        assertEquals(1, (1..5).map { det("println(order())", decls, seed = 7) }.toSet().size)
        assertEquals(5, (1..5).map { det("println(order())", decls, seed = it) }.toSet().size)
    }

    @Test
    fun `seeds explore different interleavings`() = assertEquals(
        6,
        main(
            """
            forAllSeeds(200) { seed -> {
              println(Runtime.deterministic(seed).run { order() })
            } }
            """,
            """
            fun order() = {
              val me = self()
              scope { ["a", "b", "c"].forEach { x -> fork { send(me, x) } } }
              receive() + receive() + receive()
            }
            """,
        ).lines().toSet().size,
    )

    @Test
    fun `time is virtual`() = assertEquals("1970-01-01T02:00:00Z", det("Clock.sleep(2.minutes); Clock.sleep(118.minutes)\nprintln(Clock.now().toString)"))

    @Test
    fun `timers fire in order`() = assertEquals(
        "[1, 2, 3]",
        det("val me = self()\nscope { [3, 1, 2].forEach { n -> fork { Clock.sleep(n.seconds); send(me, n) } } }\nprintln([receive(), receive(), receive()].toString)"),
    )

    @Test
    fun `a deadlock is reported`() {
        assertEquals("deadlock: everything is waiting (main, a)", panic("Runtime.deterministic(1).run { spawn(\"a\") { receive() == 1 }; receive() == 1 }"))
        assertContains(panic("Runtime.deterministic(1).run { try { receive() == 1 } finally { println(\"x\") } }"), "deadlock")
    }

    @Test
    fun `a run that never ends is reported`() =
        assertContains(panic("Runtime.deterministic(1).run { loop { Clock.sleep(1.second) } }"), "still running after")

    @Test
    fun `a run can be allowed more steps or fewer`() {
        val sleeps = "fun sleeps(n: Int): Unit / {Clock} = if n > 0 { Clock.sleep(1.millis); sleeps(n - 1) }"
        assertEquals("ok", main("Runtime.deterministic(1, maxSteps = 1_100_000).run { sleeps(1_000_001) }\nprintln(\"ok\")", sleeps))
        assertEquals("ok", main("Runtime.deterministic(1, maxSteps = 10).run { sleeps(10) }\nprintln(\"ok\")", sleeps))
        for (run in listOf("run { sleeps(11) }", "cluster([\"a\"]) { _ -> sleeps(11) }"))
            assertContains(panic("Runtime.deterministic(1, maxSteps = 10).$run", sleeps), "still running after 10 steps")
        assertContains(panic("Runtime.deterministic(1, maxSteps = 0).run { () }"), "maxSteps must be at least 1")
    }

    @Test
    fun `the schedule does not depend on how many steps a run may take`() = assertEquals(
        "true",
        main(
            """
            val runs = [1_000_000, 500].map { max -> [1, 2, 3, 4, 5, 6, 7, 8, 9].map { s -> Runtime.deterministic(s, maxSteps = max).run {
              val me = self()
              scope { [1, 2, 3, 4].forEach { n -> fork { yield(); send(me, n) } } }
              [receive(), receive(), receive(), receive()]
            } } }
            println((runs.first() == runs.drop(1).first()).toString)
            """,
        ),
    )

    @Test
    fun `failures, handlers and cancellation work as in the live runtime`() = assertEquals(
        "cleanup\ncaught bad\n(3, 3)\nouter 5",
        main(
            """
            println(recover({ Runtime.deterministic(1).run { scope {
              fork { try { Clock.sleep(1.minute) } finally { println("cleanup") } }
              fork { Clock.sleep(1.second); fail("bad") }
              "done"
            } } }) { e -> "caught " + e })
            println(Runtime.deterministic(2).run {
              var n = 0
              handle { par([1, 2, 3]) { _ -> tick() }; n } with Tick { tick() -> { n = n + 1; resume(()) }; return m -> (m, n) }
            }.toString)
            handle Runtime.deterministic(3).run { par([1, 2, 3, 4, 5]) { _ -> tick() }; () } with Tick {
              tick() -> resume(())
            }
            var outer = 0
            handle Runtime.deterministic(3).run { par([1, 2, 3, 4, 5]) { _ -> tick() }; () } with Tick {
              tick() -> { outer = outer + 1; resume(()) }
            }
            println("outer " + outer.toString)
            """,
            "effect Tick { tick(): Unit }",
        ),
    )

    private val outside = """
        effect T { t(n: Int): Int }
        fun work(): String / {T, Fiber, Clock, Console} = scope {
          val f = fork { try { Clock.sleep(1.minute); 1 } finally { println("cleanup f") } }
          val r = try { t(1) + t(2) } finally { println("cleanup main") }
          cancel(f)
          "work ${'$'}{r}"
        }
        fun order(): String / {T, Fiber, Actor[String], Actors} = {
          val me = self()
          scope { ["a", "b", "c"].forEach { x -> fork { [1, 2, 3].forEach { n -> { t(n); send(me, x) } } } } }
          [1, 2, 3, 4, 5, 6, 7, 8, 9].map({ _ -> receive() }).fold("") { a, b -> a + b }
        }
    """

    @Test
    fun `a handler around a run can do anything with it`() {
        fun handled(clause: String) = main("println(recover({ handle Runtime.deterministic(1).run { work() } with T { t(n) -> $clause } }) { e -> \"failed \" + e })", outside)
        val cleanup = "cleanup main\ncleanup f\n"
        assertEquals(cleanup + "work 3", handled("{ Clock.sleep(1.millis); resume(n) }"))
        assertEquals(cleanup + "after 2\nafter 1\nwork 30!!", handled("{ val r = resume(n * 10); println(\"after \" + n.toString); r + \"!\" }"))
        assertEquals(cleanup + "gave up", handled("if n == 2 { \"gave up\" } else { resume(n) }"))
        assertEquals("clause\n" + cleanup + "failed bad", handled("{ if n == 2 { println(\"clause\"); fail(\"bad\") }; resume(n) }"))
        assertContains(assertFailsWith<Panic> { handled("resume(1 / (n - 2))") }.msg, "division by zero")
    }

    @Test
    fun `how long a handler around a run takes changes nothing in it`() {
        assertEquals(
            "true true 45 180",
            main(
                """
                fun same(xs: List[String]): Boolean = xs.fold(true) { all, x -> all && Some(x) == xs.first }
                val slow = [0, 3, 1, 0, 2].map { k -> handle Runtime.deterministic(5).run { order() } with T { t(n) -> { Clock.sleep((k * n % 4).millis); resume(n) } } }
                var k = 0
                val turns = [1, 2, 3, 4, 5].map { _ -> handle Runtime.deterministic(5).run { order() } with T { t(n) -> { k = k + 1; yield(); resume(k) } } }
                // One fiber has the handler, and each run is in another.
                var all = 0
                handle par([1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10]) { seed -> Runtime.deterministic(seed).run { order() } } with T { t(n) -> { all = all + 1; resume(n) } }
                println("${'$'}{same(slow)} ${'$'}{same(turns)} ${'$'}{k} ${'$'}{all}")
                """.replace("fun same(xs: List[String]): Boolean = xs", "val same = { xs: List[String] -> xs").replace("== xs.first }\n", "== xs.first } }\n"),
                outside,
            ),
        )
    }

    @Test
    fun `cancelling reaches a run`() {
        assertEquals(
            "cleanup\ntrue",
            main("val r = timeout(30.millis) { Runtime.deterministic(1).run { try { spin(900000) } finally { println(\"cleanup\") } } }\nprintln((r == None).toString)",
                "fun spin(n: Int): Int / {Clock} = if n == 0 { 1 } else { pure(3000); Clock.sleep(1.millis); spin(n - 1) }\nfun pure(n: Int): Int = if n == 0 { 0 } else { pure(n - 1) }"),
        )
    }

    @Test
    fun `a run cannot resume the body of a handler around it`() {
        assertContains(panic("handle p(1) with P { p(n) -> Runtime.deterministic(1).run { resume(n) } }", "effect P { p(n: Int): Int }"), "a deterministic run cannot resume the body")
        // And the other way round.
        assertContains(
            panic(
                "handle mid() with O { o(f) -> resume(7) }",
                """
                effect O { o(f: () -> Int / {Fiber, Clock, O}): Int }
                effect I { i(): Int }
                fun body(): Int / {I, O} = i() + 1
                fun go(): Int / {O, Fiber, Clock} = handle body() with I { i() -> o({ resume(5) }) }
                fun mid(): Int / {O, Fiber, Clock} = handle Runtime.deterministic(1).run { go() } with O { o(f) -> { val r = f(); resume(r) } }
                """,
            ),
            "the body of a handler in a deterministic run cannot be resumed outside of it",
        )
    }

    @Test
    fun `a runtime in a function whose type does not say so`() {
        val depth = 1500
        val decls = """
            fun live(n: Int): Int = Runtime.live.run { val xs = par([1, 2, 3]) { i -> { Clock.sleep(1.millis); i * n } }; xs.fold(0) { a, b -> a + b } }
            fun det(n: Int): Int = Runtime.deterministic(n).run { val xs = par([1, 2, 3]) { i -> { Clock.sleep(1.minute); i * n } }; xs.fold(0) { a, b -> a + b } }
            fun apply(f: () -> Int): Int = f() + 1
            fun deep(n: Int, f: () -> Int): Int = if n == 0 { f() } else { deep(n - 1, f) + 0 }
        """
        val body = """
            println("${'$'}{live(1)} ${'$'}{det(1)} ${'$'}{apply({ live(2) })} ${'$'}{apply({ det(2) })} ${'$'}{deep($depth, { live(3) + det(3) })}")
            println("${'$'}{[1, 2].map { n -> live(n) + det(n) }}")
            // Many more at once than there are threads, and each needs others to run meanwhile.
            println(par(upTo(60)) { n -> apply({ live(n) }) + apply({ det(n) }) }.fold(0) { a, b -> a + b }.toString)
        """
        val upTo = "fun upTo(n: Int): List[Int] = if n == 0 { [] } else { upTo(n - 1).append(n) }"
        assertEquals("6 6 13 13 36\n[12, 24]\n22080", main(body, decls + upTo))
        // The same inside a deterministic run, which has one thread only.
        assertEquals(
            "6 13 18\n[6, 12]\n11040",
            det(
                """
                println("${'$'}{live(1)} ${'$'}{apply({ live(2) })} ${'$'}{deep($depth, { live(3) })}")
                println("${'$'}{[1, 2].map { n -> live(n) }}")
                println(par(upTo(60)) { n -> apply({ live(n) }) }.fold(0) { a, b -> a + b }.toString)
                """,
                decls + upTo,
            ),
        )
        assertContains(panic("Runtime.deterministic(1).run { println(apply({ Runtime.live.run { receive() + 1 } }).toString) }", decls), "deadlock")
    }

    @Test
    fun `a failing seed is reported, replayed and simplified`() {
        val source = """
            property "p" {
              forAllSeeds(1000) { seed -> Runtime.deterministic(seed).run {
                val c = spawn("last") { last("") }
                par(["a", "b", "c", "d"]) { x -> send(c, Set(x)) }
                val x = recover({ ask(c, { r -> Get(r) }, 1.second) }) { _ -> "" }
                if x == "b" { fail("b was last") }
              } }
            }
            type M = Set(s: String) | Get(r: Ref[String])
            fun last(s: String): Unit / {Actor[M], Actors} = match receive() { Set(x) -> last(x); Get(r) -> { send(r, s); last(s) } }
        """
        val m = Korvai.load("test.krv", source)
        fun problem(seed: Long?) = assertFailsWith<Panic> { program(m, Host(seed = seed)).runTest(m.tests[0]) }.msg
        val first = problem(null)
        assertContains(first, "failed: uncaught failure: \"b was last\"")
        // "b" can only be last if both "c" and "d" overtake it, or it is held back once.
        val choices = Regex("with (\\d+) forced").find(first)!!.groupValues[1].toInt()
        kotlin.test.assertTrue(choices in 1..3, first)
        assertEquals(first, problem(Regex("seed (\\d+) failed").find(first)!!.groupValues[1].toLong()))
    }

    @Test
    fun `a schedule can be saved and replayed`() {
        fun source(test: String, add: String = "val n = ask(c, { r -> Get(r) }, 1.second); send(c, Set(n + 1))") = """
            type M = Set(n: Int) | Add(n: Int) | Get(r: Ref[Int])
            fun cell(n: Int): Unit / {Actor[M], Actors} = match receive() { Set(x) -> cell(x); Add(x) -> cell(n + x); Get(r) -> { send(r, n); cell(n) } }
            fun body(seed: Int) = Runtime.deterministic(seed).run {
              val c = spawn("cell") { cell(0) }
              par([1, 2, 3]) { _ -> { $add } }
              assert(ask(c, { r -> Get(r) }, 1.second) == 3, "lost")
            }
            fun main() = $test { seed -> body(seed) }
        """
        val found = assertFailsWith<Panic> { run(source("forAllSeeds(100)")) }.msg
        val saved = Regex("replay\\((\".*\")\\)").find(found)!!.groupValues[1]
        val replay = "replay($saved)"
        val again = assertFailsWith<Panic> { run(source(replay)) }.msg
        assertContains(again, "the saved schedule failed: lost")
        // It is the same one.
        fun steps(s: String) = s.lines().filter { it.startsWith("  ") }
        assertEquals(steps(found), steps(again))
        run(source(replay, "send(c, Add(1))"))
        // The program does not come to that many decisions.
        for (at in listOf(9999, 20_000_000)) run(source("replay(\"0:$at=1/2\")", "send(c, Add(1))"), emptyList()) { _, err ->
            assertContains(err, "the program has changed since the schedule at test.krv:")
        }
        run(source("replay(\"3:\")", "send(c, Add(1))"), emptyList()) { _, err -> assertEquals("", err) }
        for (bad in listOf("", "x", "1", "1:2", "1:2=1/2,", "1:2=1/2,x")) assertContains(panic("replay(\"$bad\") { _ -> () }"), "not a schedule")
    }

    @Test
    fun `the chat room works for every interleaving`() {
        val source = File("examples/chat.krv").readText().replace("fun main()", "fun live()") + """
            fun main() = forAllSeeds(300) { seed -> Runtime.deterministic(seed).run {
              val r = spawn("room") { room(emptyMap()) }
              watch(connect("ada", ["hello", "bye"], r)) { _ -> "ada" }
              watch(connect("bob", ["hi"], r)) { _ -> "bob" }
              val gone = [receive(), receive()]
              assert(gone == ["ada", "bob"] || gone == ["bob", "ada"])
            } }
        """
        run(source)
    }
}

class LifetimeTest : KorvaiTest() {
    private val decls = """
        effect Log { log(line: String): Unit }
        effect Other { other(): Unit }
        fun silent[A, e](body: () -> A / {Log | e}): A / e = handle body() with Log { log(_) -> resume(()) }
        fun silentScoped[A, e](body: () -> A / {Log, Fiber | e}): A / {Fiber | e} = handle scope { body() } with Log { log(_) -> resume(()) }
        fun logger(): Unit / {Actor[String], Log} = { log(receive()); logger() }
        fun quiet(): Unit / {Actor[String]} = { receive(); quiet() }
        fun start(): Ref[String] / {Actors, Log} = spawn("logger") { logger() }
        fun starting[e](f: () -> Unit / e): Ref[String] / {Actors | e} = spawn("x") { f() }
        fun twice[A, e](body: () -> A / {Log | e}): A / e = silent { body() }
    """

    private fun problems(source: String) = try {
        Korvai.load("test.krv", decls + source + "\nfun main() = ()")
        emptyList()
    } catch (e: CompileErrors) {
        e.errors.map { it.msg }
    }

    @Test
    fun `what is started inside a handler that it uses has to end first`() {
        for ((what, source) in listOf(
            "this actor" to """fun direct() = handle { spawn("a") { logger() } } with Log { log(_) -> resume(()) }""",
            "this actor" to """fun named() = handle { spawn("a", logger) } with Log { log(_) -> resume(()) }""",
            "what 'start' starts here" to """fun viaFun() = silent { start() }""",
            "what 'start' starts here" to """fun viaValue() = silent(start)""",
            "what 'starting' starts here" to """fun viaRow() = silent { starting { log("x") } }""",
            "what 'start' starts here" to """fun viaTwice() = twice { start() }""",
            "what 'f' starts here" to """fun viaLocal() = { val f = { n: Int -> start() }; silent { f(1) } }""",
            "this fiber" to """fun forked() = scope { silent { fork { log("x") } }; () }""",
            "this actor" to """fun parent() = silent { val s = [childKey[String]("k")].map { k -> child(k, { logger() }) }; spawn("sup") { supervise(OneForOne(1, 1.seconds), s) } }""",
        )) assertEquals(listOf("$what can outlive the handler for Log, which it uses"), problems(source), source)
    }

    @Test
    fun `a scope inside the handler is enough, and other handlers do not matter`() {
        for (source in listOf(
            """fun unused() = silent { log("a"); spawn("a") { quiet() } }""",
            """fun inScope() = silent { scope { spawn("a") { logger() } } }""",
            """fun viaScoped() = silentScoped { start() }""",
            """fun logger2(): Unit / {Actor[String], Fail[String]} = { receive(); fail("x") }
               fun failing(): Ref[String] / {Actors} = recover({ spawn("a") { logger2() } }) { _: String -> spawn("b") { quiet() } }""",
            """fun own() = silent { spawn("a") { silent { logger() } } }""",
            """fun outer(): Unit / {Log, Fiber, Actors} = { start(); scope { silent { log("x") }; fork { log("y") }; () } }""",
            """fun other() = silent { log("x"); starting { () } }""",
            """fun parred() = silent { par([1, 2]) { x -> log(x.toString) } }""",
            """fun raced() = silent { race([{ log("a") }, { log("b") }]) }""",
            """fun run() = silent { Runtime.deterministic(1).run { start(); log("x") } }""",
            """fun inClause() = handle { Other.other() } with Other { other() -> { spawn("a") { quiet() }; resume(()) } }""",
        )) assertEquals(emptyList(), problems(source), source)
    }

    @Test
    fun `other names for functions and parameters are followed`() {
        val f = "fun f[e](body: () -> Unit / {Log | e}): Unit"
        for ((what, source) in listOf(
            "start" to "$f / e = { val g = { n: Int -> body() }; silent { g(1) } }\nfun t() = f { start(); () }",
            "start" to "$f / e = { val g = body; silent { g() } }\nfun t() = f { start(); () }",
            "start" to "$f / e = { val g = body; val h = { n: Int -> g() }; val i = h; silent { i(1) } }\nfun t() = f { start(); () }",
            "g" to "fun t() = { val g = start; silent { g(); () } }",
            "start" to "fun t() = { val s = silent; s({ start(); () }) }",
            "start" to "fun t() = { val h = { b: () -> Unit / {Log, Actors} -> silent { b() } }; h({ start(); () }) }",
            "start" to "fun t() = { val h = { n: Int, b: () -> Unit / {Log, Actors} -> silent { b() } }; 1.h({ start(); () }) }",
        )) assertEquals(listOf("what '$what' starts here can outlive the handler for Log, which it uses"), problems(source), source)
        for (source in listOf(
            "$f / {Fiber | e} = { val g = { n: Int -> body() }; silent { scope { g(1) } } }\nfun t() = scope { f { start(); () } }",
            "$f / {Fiber | e} = { val g = { n: Int -> scope { body() } }; silent { g(1) } }\nfun t() = scope { f { start(); () } }",
            "fun t(): Unit / {Log, Actors} = { val g = start; g(); silent { log(\"x\") } }",
            "fun t() = { val g = start; { val g = { n: Int -> n }; silent { log(\"x\"); g(1) } } }",
            "fun t() = { val h = { n: Int, b: () -> Unit / {Log, Actors, Fiber} -> silent { scope { b() } } }; scope { 1.h({ start(); () }) } }",
        )) assertEquals(emptyList(), problems(source), source)
    }

    @Test
    fun `a function out of a record is not followed, so there it is a panic`() = assertEquals(
        "Down(Crashed(\"the handler for Log has already returned (at test.krv:6:55)\"))",
        run(
            decls + """
            record Starter[e](go: () -> Ref[String] / e)
            fun main() = Runtime.deterministic(1).run {
              val s = Starter({ spawn("logger") { logger() } })
              val a = silent { val go = s.go; go() }
              watch(a) { event -> event.toString }
              send(a, "too late")
              println(receive())
            }
            """,
        ),
    )
}

class JdkTest {
    @Test
    fun `a JDK that loses wake-ups is turned down`() {
        fun loses(version: String) = losesWakeUps(Runtime.Version.parse(version))
        for (v in listOf("25", "25.0.1+8-LTS", "25.0.2+10")) kotlin.test.assertTrue(loses(v), v)
        for (v in listOf("25.0.3+9-LTS", "25.0.5.1", "26", "26.0.1")) kotlin.test.assertFalse(loses(v), v)
    }
}

class GenTest : KorvaiTest() {
    private fun failure(body: String, decls: String = "", count: Int = 1000) =
        assertFailsWith<Panic> { run("$decls\nfun main() = forAllSeeds($count) { seed -> { $body } }") }.msg

    /** What a failure says about its inputs, without their places. */
    private fun inputs(message: String) = message.lines().dropWhile { it != "simplest inputs found:" }.drop(1).takeWhile { it.startsWith("  ") }.map { it.trim().substringAfter(" ").trim() }

    private fun found(body: String, decls: String = "") = inputs(failure(body, decls))

    @Test
    fun `a failure is made as simple as it gets`() {
        assertEquals(listOf("[5000]"), found("val xs = Gen.list(30) { Gen.int(0, 1_000_000) }; assert(xs.fold(0, { a, x -> a + x }) < 5000)"))
        assertEquals(listOf("[-1]"), found("val xs = Gen.list(20) { Gen.int(-1000, 1000) }; assert(xs.filter { x -> x < 0 }.size == 0)"))
        assertEquals(listOf("-123456789"), found("assert(Gen.int(-9000000000000000000, 100) > -123456789)"))
        assertEquals(listOf("78", "true", "\"\\\"\""), found("val n = Gen.int(5, 900); val b = Gen.bool(); val s = Gen.string(10); assert(!(n > 77 && b && s.contains(\"\\\"\")))"))
        // Only what is outermost is an input, and what does not matter is the simplest there is.
        assertEquals(
            listOf("[[(\"x\", false), (\"x\", false)], [(\"x\", false), (\"x\", false)]]"),
            found("val xs = Gen.list(8) { Gen.list(8) { (Gen.oneOf([\"x\", \"y\"]), Gen.bool()) } }; assert(xs.filter { ys -> ys.size > 1 }.size < 2)"),
        )
    }

    @Test
    fun `inputs keep to what was asked for`() {
        run(
            """
            fun within(from: Int, to: Int): Unit / {Gen} = { val x = Gen.int(from, to); assert(from <= x && x <= to, x.toString) }
            fun main() = forAllSeeds(2000) { _ -> {
              within(-3, 3); within(-3, -1); within(-5, 0); within(0, 0); within(7, 7); within(1, 9000000000000000000); within(-9000000000000000000, -5)
              assert(Gen.list(3) { Gen.bool() }.size <= 3)
              assert(Gen.list(0) { Gen.bool() } == [])
              assert(Gen.string(0) == "")
              val s = Gen.oneOf(["a", "b"]); assert(s == "a" || s == "b")
            } }
            """,
        )
        // Both ends and all in between turn up.
        for (n in listOf(-2, -1, 0, 1, 2)) assertEquals(listOf("$n"), found("assert(Gen.int(-2, 2) != $n)"))
        assertEquals(listOf("[false, false, false]"), found("assert(Gen.list(3) { Gen.bool() }.size < 3)"))
    }

    @Test
    fun `inputs that make no sense are a panic`() {
        assertContains(failure("Gen.int(5, 1)"), "Gen.int needs a range, but 5 is more than 1")
        assertContains(failure("Gen.int(-9000000000000000000, 9000000000000000000)"), "the range of Gen.int is too wide")
        assertContains(failure("val e: List[Int] = []; Gen.oneOf(e)"), "Gen.oneOf needs at least one value")
        assertContains(failure("Gen.string(-1)"), "the longest length must not be negative, but it is -1")
    }

    private val cell = """
        type Msg = Add(n: Int) | Set(n: Int) | Get(r: Ref[Int])
        fun cell(n: Int): Unit / {Actor[Msg], Actors} = match receive() { Add(k) -> cell(n + k); Set(k) -> cell(k); Get(r) -> { send(r, n); cell(n) } }
        fun add(c: Ref[Msg], k: Int): Unit / {Actors, Fail[AskError]} = { val n = ask(c, { r -> Get(r) }, 1.second); send(c, Set(n + k)) }
    """

    // Adding 0 loses nothing, so this takes two numbers, one of them not 0, and fibers in the wrong order.
    private val lost = """
        Runtime.deterministic(seed).run {
          val c = spawn("cell") { cell(0) }
          val adds = Gen.list(6) { Gen.int(-50, 50) }
          par(adds) { k -> add(c, k) }
          val total = ask(c, { r -> Get(r) }, 1.second)
          assert(total == adds.fold(0, { a, x -> a + x }), "lost: " + total.toString)
        }
    """

    @Test
    fun `inputs and schedule are made simple together, and replayed together`() {
        val message = failure(lost, cell)
        assertContains(setOf("[0, 1]", "[1, 0]", "[1, 1]"), inputs(message).single())
        assertContains(message, "simplest schedule found, with 1 forced choice(s):")
        val saved = Regex("replay\\((\".*\")\\)").find(message)!!.groupValues[1]
        fun again(body: String) = assertFailsWith<Panic> { run("$cell\nfun main() = replay($saved) { seed -> { $body } }") }.msg
        val replayed = again(lost)
        assertContains(replayed, "the saved schedule failed: lost: ")
        assertContains(replayed, "\nthe inputs:\n")
        fun steps(s: String) = s.lines().filter { it.startsWith("  ") }.map { it.replace(Regex("\\d+:\\d+"), "").trim() }
        assertEquals(steps(message), steps(replayed))
        assertContains(again(lost.replace("-50, 50", "-40, 50")), "the program has changed since it was saved, so this is another set of inputs:")
    }

    @Test
    fun `the message may speak of the inputs, but the failure stays the same one`() {
        val message = failure("val x = Gen.int(0, 100); if x > 13 { fail(\"no \" + x.toString) }")
        assertContains(message, "uncaught failure: \"no 14\"")
        // 1 would fail too, but somewhere else.
        val other = failure("val x = Gen.int(0, 100); assert(x < 50, \"a\" + x.toString); assert(x < 1 || x > 40, \"b\")")
        assertContains(setOf("50", "1"), inputs(other).single())
        assertEquals(if (" a50 " in other) "50" else "1", inputs(other).single())
        // The same goes for errors that have no constructor.
        for (seed in 0L..20) {
            val m = Korvai.load("test.krv", "property \"p\" { forAllSeeds(1) { _ -> { val x = Gen.int(0, 100); if x > 40 { fail(\"a\") }; if x < 1 { fail(\"b\") } } } }")
            val msg = try { program(m, Host(seed = seed)).runTest(m.tests[0]); continue } catch (e: Panic) { e.msg }
            assertEquals(listOf(if ("\"a\"" in msg) "41" else "0"), inputs(msg))
            if ("\"a\"" in msg) return
        }
        kotlin.test.fail("no seed gives a number over 40")
    }

    @Test
    fun `an error with a constructor is told apart by it`() {
        assertContains(failure("type_error()", "type E = A(n: Int) | B\nfun type_error(): Unit / {Gen, Fail[E]} = { val x = Gen.int(0, 100); if x > 30 { fail(A(x)) } else if x > 20 { fail(B) } }"), Regex("A\\(31\\)|B"))
    }

    @Test
    fun `the same failure is found whichever way the program runs`() {
        // Compiled or not, and with a pause at every operation.
        val message = failure(lost, cell)
        assertEquals("2:0=1/2,1=1/101,2=1/2,10=1/2", Regex("replay\\(\"(.*)\"\\)").find(message)!!.groupValues[1])
        assertEquals(message, failure(lost, cell))
    }

    @Test
    fun `a report says if there was no time to look for the simplest failure`() {
        fun report(seconds: Int) = assertFailsWith<Panic> {
            for (a in forAllSeeds(listOf(1L), seconds)) if (a.exploration.number(0, 1_000_000, Pos("t.krv", 1, 1)) >= 0) a.exit = Panic("no", null)
        }.msg
        val note = "the search was stopped after 0 seconds, so there may be a simpler one"
        assertContains(report(0).lines(), note)
        assertFalse("the search was stopped" in report(60))
    }

    @Test
    fun `a failure in an item, or in a handler around it all`() = assertEquals(
        "item 1\nitem 1\nclause\n303\n0 0 7\n0 1 7\n1 0 7\n1 1 7",
        main(
            """
            forAllSeeds(2) { _ -> println(recover({ Gen.list(3) { if Gen.int(0, 9) >= 0 { fail("item") } else { 1 } }.toString }) { e: String -> e } + " " + Gen.int(1, 1).toString) }
            println(recover({ handle forAllSeeds(5) { s -> { o(s); () } } with O { o(n) -> if n == 2 { fail("clause") } else { resume(n) } }; "no" }) { e: String -> e })
            println((handle { forAllSeeds(5) { s -> { o(s); () } }; 0 } with O { o(n) -> if n == 3 { n } else { val r = resume(n); r + 100 } }).toString)
            forAllSeeds(2) { s -> forAllSeeds(2) { t -> println("${'$'}{s} ${'$'}{t} ${'$'}{Gen.int(7, 7)}") } }
            """,
            "effect O { o(n: Int): Int }",
        ),
    )

    @Test
    fun `cancelling ends a search`() {
        for (body in listOf("pure(1000); ()", "Runtime.deterministic(s).run { Clock.sleep(1.second) }")) assertEquals(
            "None",
            main("println((timeout(30.millis) { forAllSeeds(1_000_000_000) { s -> { $body } } }).toString)", "fun pure(n: Int): Int = if n == 0 { 0 } else { pure(n - 1) }"),
        )
    }

    @Test
    fun `a property in a function whose type does not say that it waits`() = assertEquals(
        "ok",
        main(
            "prop(); apply({ prop() }); println(\"ok\")",
            """
            fun prop(): Unit = forAllSeeds(5) { s -> { Runtime.deterministic(s).run { Clock.sleep(1.second) }; Runtime.live.run { Clock.sleep(1.millis) } } }
            fun apply(f: () -> Unit): Unit = f()
            """,
        ),
    )

    @Test
    fun `fibers and nested runs can draw, whatever handles Gen outside`() {
        run("fun main() = forAllSeeds(20) { seed -> Runtime.deterministic(seed).run { assert(par([1, 2, 3]) { _ -> Gen.int(1, 5) }.filter { x -> x < 1 }.size == 0) } }")
        run("fun main() = forAllSeeds(20) { _ -> Runtime.live.run { assert(par([1, 2, 3]) { _ -> Gen.int(1, 5) }.size == 3) } }")
        // Like a program's own effect, it can be handled, and that does not reach into forAllSeeds.
        assertEquals(
            "9",
            main(
                """
                println(handle { forAllSeeds(50) { _ -> assert(Gen.int(1, 5) <= 5) }; Gen.int(1, 9) } with Gen {
                  int(a, b) -> resume(b); bool() -> resume(true); oneOf(xs) -> resume(panic()); string(n) -> resume(""); list(n, f) -> resume([])
                }.toString)
                """,
                "fun panic[A](): A = { assert(false); panic() }",
            ),
        )
    }

    @Test
    fun `a program can have its own int, bool, list and string`() = assertEquals(
        "3 1 s",
        main("val bool = int(3); println(bool.toString + \" \" + list([1]).toString + \" \" + string())", "fun int(a: Int): Int = a\nfun list(xs: List[Int]): Int = xs.size\nfun string() = \"s\""),
    )

    @Test
    fun `there are no inputs outside forAllSeeds`() {
        val e = assertFailsWith<CompileErrors> { Korvai.load("test.krv", "fun main() = println(Gen.int(1, 2).toString)") }
        assertContains(e.message!!, "'main' performs Gen, which has no default handler")
        assertContains(e.errors.single().fix!!, "generate inputs in the body of forAllSeeds")
        val t = assertFailsWith<CompileErrors> { Korvai.load("test.krv", "property \"p\" { assert(Gen.int(1, 2) > 0) }") }
        assertContains(t.errors.single().fix!!, "generate inputs in the body of forAllSeeds")
    }
}


class ClusterTest : KorvaiTest() {
    @Test
    fun `simulated clusters can run at the same time`() = assertEquals(
        "[[Some(1), Some(1)], [Some(1), Some(1)], [Some(1), Some(1)], [Some(1), Some(1)]]",
        main(
            """
            println(par([1, 2, 3, 4]) { s ->
              Runtime.deterministic(s).cluster(["a" + s.toString, "b" + s.toString]) { me ->
                sleep(1.second)
                partition(Node("a" + s.toString), Node("b" + s.toString))
                sleep(20.seconds)
                nodes().size
              }
            }.toString)
            """,
        ),
    )

    private val lib = """
        type P = Ping(n: Int, r: Ref[Int]) | Die | Lost | Won
        val name: ActorName[P] = actorName("p")
        val a = Node("a")
        val b = Node("b")
        val c = Node("c")
        fun server(): Unit / {Actor[P], Actors, Fail[String]} = match receive() {
          Ping(n, r) -> { send(r, n + 1); server() }
          Die -> fail("boom")
          _ -> server()
        }
        fun serve(): Unit / {Actor[P], Actors, Cluster, Fail[String]} = { register(name, { _ -> Lost }); server() }
        fun find(): Ref[P] / {Cluster, Clock} = match lookup(name) { Found(r) -> r; _ -> { Clock.sleep(10.millis); find() } }
    """

    private fun cluster(nodes: String, body: String, decls: String = "", seed: Int = 1, error: String? = null) =
        handled(error, "println(Runtime.deterministic($seed).cluster($nodes) { me -> {\n$body\n} }.toString)", lib + decls)

    @Test
    fun `actors are found by name and answer across nodes`() = assertEquals(
        "[Some(0), Some(42)]",
        cluster(
            """["a", "b"]""",
            """if me == a { spawn("server") { serve() }; 0 } else { recover({ ask(find(), { r -> Ping(41, r) }, 1.second) }) { _ -> -1 } }""",
        ),
    )

    @Test
    fun `ask notices that an actor on another node has ended or was lost`() = assertEquals(
        """[None, Some("Gone(Failed(\"boom\")) Gone(NodeLost) true")]""",
        cluster(
            """["a", "b"]""",
            """
            if me == a {
              spawn("server") { serve() }
              spawn("quiet") { register(other, { _ -> Lost }); loop { receive() } }
              Clock.sleep(1.second)
              crash(a)
              ""
            } else {
              val start = Clock.now()
              // The server gets this first, so it has ended by the time it could answer.
              val s = find()
              send(s, Die)
              val one = recover({ ask(s, { r -> Ping(1, r) }, 1.minute).toString }) { e -> e.toString }
              val two = match lookup(other) {
                Found(q) -> recover({ ask(q, { r -> Ping(1, r) }, 1.minute).toString }) { e -> e.toString }
                _ -> "not found"
              }
              one + " " + two + " " + (Clock.now() - start < 10.seconds).toString
            }
            """,
            "val other: ActorName[P] = actorName(\"other\")",
        ),
    )

    @Test
    fun `messages between two actors stay in order`() = main(
        """
        forAllSeeds(100) { seed -> {
          val r = Runtime.deterministic(seed).cluster(["a", "b"]) { me ->
            if me == a {
              register(box, { _ -> -1 })
              [receive(), receive(), receive(), receive()]
            } else {
              Clock.sleep(1.second)
              match lookup(box) { Found(x) -> [1, 2, 3, 4].forEach { n -> send(x, n) }; _ -> fail("not found") }
              []
            }
          }
          assert(r == [Some([1, 2, 3, 4]), Some([])], r.toString)
        } }
        """,
        lib + "val box: ActorName[Int] = actorName(\"box\")",
    ).let { assertEquals("", it) }

    @Test
    fun `watching sees how a remote actor ended`() = assertEquals(
        """[Some(""), Some("Down(Failed(\"boom\"))")]""",
        cluster(
            """["a", "b"]""",
            """
            if me == a { spawn("server") { serve() }; "" } else {
              val s = find()
              watch(s) { e -> e.toString }
              send(s, Die)
              receive()
            }
            """,
        ),
    )

    @Test
    fun `a crash runs no cleanup and is noticed as a lost node`() = assertEquals(
        """[None, Some("Down(NodeLost) [Node(\"b\")] NotFound")]""",
        cluster(
            """["a", "b"]""",
            """
            if me == a {
              spawn("server") { serve() }
              Clock.sleep(1.second)
              try { crash(a); "not reached" } finally { println("cleanup") }
            } else {
              watch(find()) { e -> e.toString }
              receive() + " " + nodes().toString + " " + lookup(name).toString
            }
            """,
        ),
    )

    @Test
    fun `nothing of a crashed node goes on, wherever it waits`() = assertEquals(
        """[None, Some("[]")]""",
        cluster(
            """["a", "b"]""",
            """
            if me == a {
              spawn("sleeper") { try { Clock.sleep(60.minutes) } finally { println("cleanup 1") }; receive() == 1 }
              scope {
                fork { try { recover({ ask(spawn("mute") { receive(); receive() == Mute }, { _ -> Mute }, 60.minutes) }) { _ -> Mute } } finally { println("cleanup 2") } }
                inside().toString
              }
            } else {
              Clock.sleep(1.second)
              crash(a)
              Clock.sleep(120.minutes)
              "[]"
            }
            """,
            """
            type Q = Mute
            // Its type does not say that it waits, so the fiber has to keep its stack.
            fun inside(): Int = Runtime.live().run { Clock.sleep(60.minutes); 1 }
            """,
        ),
    )

    @Test
    fun `a cancelled cluster cleans up on every node that is there`() {
        val out = ByteArrayOutputStream()
        // The cluster is cancelled when both nodes are in their bodies, however long that takes.
        val host = Host(PrintStream(out), System.err) { while (out.toString().lines().count { it.startsWith("in ") } < 2) Thread.sleep(1); "go" }
        val module = Korvai.load("test.krv", """
            $lib
            fun main() = {
              val done = race([
                { Runtime.deterministic(1).cluster(["a", "b", "c"]) { me -> {
                  if me == c { crash(c) }
                  try { println("in ${'$'}{me.name}"); loop { Clock.sleep(1.second) } } finally { println(me.name) }
                } }; Some(1) },
                { readLine(); None },
              ])
              println(done.toString)
            }
        """)
        assertTimeoutPreemptively(Duration.ofSeconds(20)) { program(module, host).runMain() }
        val lines = out.toString().trimEnd().lines()
        assertEquals("None", lines.last())
        assertEquals(listOf("None", "a", "b", "in a", "in b"), lines.sorted())
    }

    @Test
    fun `no failure of nodes and connections leaves anybody waiting`() {
        run(
            """
            type P = Ping(n: Int, r: Ref[Int]) | Die | Lost | Ended(e: WatchEvent)
            val name: ActorName[P] = actorName("p")
            val all: ActorName[P] = actorName("all")
            val w: Entry[Int, P] = entry({ k -> { joinGroup(all); serve(k) } }, mailbox = Bounded(3))
            fun serve(k: Int): Unit / {Actor[P], Actors, Fail[String]} = match receive() { Ping(n, r) -> { send(r, n + k); serve(k) }; Die -> fail("boom"); Lost -> serve(k + 1); Ended(_) -> serve(k) }
            fun pick(ns: List[Node]): Node / {Random} = match ns.drop(nextInt(ns.size)).first() { Some(n) -> n; None -> Node("a") }
            fun act(i: Int, ns: List[Node]): Unit / {Random, Cluster, Network, Actors, Clock, Actor[P], Fiber} = if i > 0 {
              match nextInt(9) {
                0 -> partition(pick(ns), pick(ns))
                1 -> heal(pick(ns), pick(ns))
                2 -> if nextInt(6) == 0 { crash(pick(ns)) }
                3 -> { recover({ val r = spawnOn(pick(ns), w, i); watch(r) { e -> Ended(e) }; () }) { _ -> () } }
                4 -> { register(name, { _ -> Lost }); () }
                5 -> match lookup(name) { Found(r) -> { val t = Clock.now(); recover({ ask(r, { to -> Ping(1, to) }, 5.seconds); () }) { _ -> () }; assert(Clock.now() - t < 5001.millis, "late") }; _ -> () }
                6 -> members(all).forEach { r -> send(r, if nextInt(4) == 0 { Die } else { Lost }) }
                7 -> { timeout(300.millis, { members(all).forEach { r -> recover({ ask(r, { to -> Ping(1, to) }, 10.seconds) }) { _ -> 0 } } }); () }
                _ -> { receiveWithin(500.millis); () }
              }
              act(i - 1, ns)
            }
            fun main() = {
              forAllSeeds(200) { seed -> {
                val ns = [Node("a"), Node("b"), Node("c")]
                val out = Runtime.deterministic(seed).cluster(["a", "b", "c"]) { me -> { act(25, ns); me.name } }
                assert(out.size == 3, "size")
              } }
            }
            """,
        )
    }

    @Test
    fun `a partition is noticed on both sides and heals`() = assertEquals(
        "[Some((2, 1, 2)), Some((2, 1, 2))]",
        cluster(
            """["a", "b"]""",
            """
            val before = nodes().size
            if me == a { partition(a, b) }
            Clock.sleep(10.seconds)
            val during = nodes().size
            if me == a { heal(a, b) }
            Clock.sleep(1.second)
            (before, during, nodes().size)
            """,
        ),
    )

    @Test
    fun `groups list members of every node and forget those that stop`() = assertEquals(
        "[Some((3, 2)), Some((3, 2)), Some((3, 2))]",
        cluster(
            """["a", "b", "c"]""",
            """
            spawn("member") { joinGroup(g); if me == b { Clock.sleep(5.seconds) } else { Clock.sleep(1.minute) } }
            Clock.sleep(2.seconds)
            val n = members(g).size
            Clock.sleep(5.seconds)
            (n, members(g).size)
            """,
            "val g: ActorName[P] = actorName(\"g\")",
        ),
    )

    @Test
    fun `a failure that cannot be sent is still a failure`() = assertEquals(
        """[Some(""), Some("Down(Crashed(\"it failed with a value that cannot be sent to another node: Down(Failed(<function>))\"))")]""",
        cluster(
            """["a", "b"]""",
            """
            if me == a { spawn("server") { register(name, { _ -> Lost }); receive(); fail({ x -> x + 1 }) }; Clock.sleep(5.seconds); "" } else {
              val s = find()
              watch(s) { e -> e.toString }
              send(s, Die)
              receive()
            }
            """,
        ),
    )

    @Test
    fun `an actor that has ended still says how`() = assertEquals(
        """[Some(""), Some("Down(Failed(\"boom\"))")]""",
        cluster(
            """["a", "b"]""",
            """
            if me == a { spawn("server") { serve() }; Clock.sleep(20.seconds); "" } else {
              val s = find()
              send(s, Die)
              Clock.sleep(5.seconds)
              watch(s) { e -> e.toString }
              receive()
            }
            """,
        ),
    )

    @Test
    fun `a node remembers the claim that lost`() = main(
        """
  forAllSeeds(20) { seed -> {
    val r = Runtime.deterministic(seed).cluster(["a", "b", "c"]) { me -> {
      if me == Node("a") { partition(Node("a"), Node("b")) }
      Clock.sleep(10.seconds)
      if me != Node("c") {
        if me == Node("b") { Clock.sleep(1.second) }
        spawn("h") { val ok = register(n, { _ -> Lost }); assert(ok || me == Node("b")); if me == Node("a") { Clock.sleep(5.seconds) } else { Clock.sleep(60.minutes) } }
        ()
      }
      Clock.sleep(20.seconds)
      lookup(n) != NotFound
    } }
    assert(r == [Some(false), Some(true), Some(true)], r.toString)
  } }

        """,
        """
        type M = Lost
        val n: ActorName[M] = actorName("n")
        """,
    ).let { assertEquals("", it) }

    @Test
    fun `a name held with another message type is taken, and lookup says where`() = assertEquals(
        "(false, OtherType(Node(\"a\")), NotFound)",
        main(
            """
            Runtime.deterministic(1).cluster(["a", "b"]) { me ->
              if me == a { spawn("server") { serve() }; Clock.sleep(2.seconds) } else {
                Clock.sleep(1.second)
                println((register(wrong, { _ -> 0 }), lookup(wrong), lookup(missing)).toString)
              }
            }
            """,
            lib + "val wrong: ActorName[Int] = actorName(\"p\")\nval missing: ActorName[Int] = actorName(\"q\")",
        ),
    )

    private val workers = """
        record Job(from: Int, tags: List[String])
        val worker: Entry[Job, P] = entry { job -> { println(node().name + " " + self().toString); work(job.from) } }
        fun work(n: Int): Unit / {Actor[P], Actors, Fail[String]} = match receive() {
          Ping(k, r) -> { send(r, n + k); work(n) }
          Die -> fail("boom")
          Won -> ()
          Lost -> work(n)
        }
        fun start(n: Node): Result / {Cluster} = recover({ Started(spawnOn(n, worker, Job(40, ["x"]))) }) { e -> Not(e) }
        fun begin(n: Node, k: Int): Ref[P] / {Cluster, Fail[AskError]} = mapFail({ spawnOn(n, worker, Job(k, [])) }) { _ -> TimedOut }
        type Result = Started(r: Ref[P]) | Not(e: SpawnError)
    """

    @Test
    fun `an actor can be started on another node`() = assertEquals(
        "b Ref(b/worker)\nb Ref(b/worker)\n[Some([\"42\", \"Down(Failed(\\\"boom\\\"))\", \"42\"]), Some([])]",
        cluster(
            """["a", "b"]""",
            """
            if me == b { [] } else {
              val r = begin(b, 40)
              val x = ask(r, { to -> Ping(2, to) }, 1.second)
              watch(r) { d -> d.toString }
              send(r, Die)
              val why = receive()
              [x.toString, why, ask(begin(b, 1), { to -> Ping(41, to) }, 1.second).toString]
            }
            """,
            workers, error = "AskError",
        ),
    )

    @Test
    fun `a node can start an entry on itself`() = assertEquals(
        "a Ref(a/worker)\n[Some(42)]",
        cluster("""["a"]""", "ask(begin(me, 2), { r -> Ping(40, r) }, 1.second)", workers, error = "AskError"),
    )

    @Test
    fun `an actor on another node outlives its spawner`() = assertEquals(
        "[Some(2), Some(0)]",
        cluster(
            """["a", "b"]""",
            """
            if me == a {
              spawn("short") { spawnOn(b, keeper, ()) }
              Clock.sleep(5.seconds)
              match lookup(name) { Found(r) -> ask(r, { to -> Ping(1, to) }, 1.second); _ -> 0 }
            } else { 0 }
            """,
            "val keeper: Entry[Unit, P] = entry { _ -> { register(name, { _ -> Lost }); server() } }", error = "AskError",
        ),
    )

    @Test
    fun `spawnOn says when it cannot`() = assertEquals(
        "b Ref(b/worker)\n[Some([\"Not(Unreachable)\", \"Not(Unreachable)\", \"Started(Ref(b/worker))\"]), Some([])]",
        cluster(
            """["a", "b"]""",
            """
            if me == b { [] } else {
              val unknown = start(c).toString
              partition(a, b)
              val lost = start(b).toString
              heal(a, b)
              [unknown, lost, start(b).toString]
            }
            """,
            workers,
        ),
    )

    @Test
    fun `spawnOn always answers whatever happens to the node`() {
        main(
            """
            forAllSeeds(300) { seed -> {
              val r = Runtime.deterministic(seed).cluster(["a", "b", "c"]) { me ->
                if me == a {
                  match start(b) {
                    Started(r) -> { watch(r) { d -> d }; receive().toString }
                    Not(e) -> e.toString
                  }
                } else {
                  if me == c { Clock.sleep(5.millis); crash(b) }
                  Clock.sleep(10.seconds)
                  ""
                }
              }
              assert(r.first == Some(Some("Down(NodeLost)")) || r.first == Some(Some("Unreachable")), r.toString)
            } }
            """,
            lib + workers.replace("""println(node().name + " " + self().toString); """, ""),
        )
    }

    @Test
    fun `an entry is a top-level val with known types`() {
        val body = "{ n -> { println((n + 1).toString); () } }"
        assertContains(errors("fun main() = { val e: Entry[Int, Int] = entry $body; () }").single(), "an entry has to be the value of a top-level val")
        assertContains(errors("val e: List[Entry[Int, Int]] = [entry $body]\nfun main() = ()").single(), "an entry has to be the value of a top-level val")
        assertContains(errors("val e: Entry[(Int) -> Int, Int] = entry { _ -> () }\nfun main() = ()").single(), "a function")
        assertContains(errors("val e = entry { n -> () }\nfun main() = ()").last(), "needs to know the types")
        assertContains(errors("val e: Int = entry { n -> () }\nfun main() = ()").single(), "expected Int")
        assertContains(errors("effect S { s(): Int }\nval e: Entry[Int, Int] = entry { _ -> { s(); () } }\nfun main() = ()").single(), "performs S")
        assertContains(errors("val e: Entry[Int, Int] = entry { n -> () }\nfun main() = handle { spawnOn(Node(\"a\"), e, \"x\"); () } with _: SpawnError -> ()").first(), "expected Int but found String")
    }

    @Test
    fun `cluster effects need a cluster`() {
        assertContains(errors("fun main() = crash(Node(\"a\"))")[0], "Network")
        for (f in listOf("fun f(s: String) = { val x = actorName(s); () }", "fun f[M](s: String): ActorName[M] = actorName[M](s)"))
            assertContains(errors("$f\nfun main() = ()")[0], "actorName needs to know the message type")
    }
}

class ModuleTest : KorvaiTest() {
    private val shapes = """
        pub type Shape = Square(side: Int)
        pub effect Log { log(s: String): Unit }
        pub fun area(s: Shape): Int = match s { Square(n) -> times(n, n) }
        pub val unitSquare: Shape = Square(1)
        fun times(a, b) = a * b
    """

    private fun load(main: String, vararg files: Pair<String, String>) =
        Korvai.load("main.krv", main) { path -> files.toMap()[path.joinToString("/")]?.let { path.joinToString("/") + ".krv" to it } }

    private fun rejects(message: String, main: String, vararg files: Pair<String, String>) =
        assertContains(assertFailsWith<CompileErrors> { load(main, *files) }.message!!, message)

    @Test
    fun `public names can be imported`() {
        val out = ByteArrayOutputStream()
        val m = load(
            """
            import geo.shapes.{Shape, Log, area, unitSquare}
            fun main() = handle { log((area(Square(3)) + unitSquare.area()).toString) } with Log { log(s) -> resume(println(s)) }
            """,
            "geo/shapes" to shapes,
        )
        program(m, Host(PrintStream(out))).runMain()
        assertEquals("10", out.toString().trim())
    }

    @Test
    fun `a record of another module can be copied`() {
        val out = ByteArrayOutputStream()
        val m = load("import a.{origin}\nfun main() = println(origin.copy(y = 2).toString)", "a" to "pub record P(x: Int, y: Int)\npub val origin: P = P(0, 0)")
        program(m, Host(PrintStream(out))).runMain()
        assertEquals("P(0, 2)", out.toString().trim())
    }

    @Test
    fun `bad imports are rejected`() {
        rejects("'times' is private to shapes", "import shapes.{times}\nfun main() = ()", "shapes" to shapes)
        rejects("shapes has no 'volume'", "import shapes.{volume}\nfun main() = ()", "shapes" to shapes)
        rejects("unknown name 'area'", "import shapes.{Shape}\nfun main() = area(Square(1))", "shapes" to shapes)
        rejects("there is no module nowhere", "import nowhere.{x}\nfun main() = ()")
        rejects("a imports itself", "import a.{x}\nfun main() = ()", "a" to "import b.{y}\npub val x: Int = y", "b" to "import a.{x}\npub val y: Int = x")
        rejects("imports go at the top", "fun main() = ()\nimport shapes.{area}", "shapes" to shapes)
    }

    @Test
    fun `an import that does not exist says what to import instead`() {
        val files = arrayOf(
            "events" to """
                pub effect Events { emit(s: String): Unit }
                pub effect Other { emit(s: String): Unit; only(): Int }
                pub type Shade = Dark | Light
                type Hidden = Inside
                pub fun hello(): Int = 1
                fun helper(): Int = 1
            """.trimIndent(),
        )
        fun fix(names: String) = assertFailsWith<CompileErrors> { load("import events.{$names}\nfun main() = ()", *files) }.errors.single().let { it.msg to it.fix }
        assertEquals("events has no 'only'" to "import Other instead, which brings its operations along", fix("only"))
        assertEquals("events has no 'emit'" to "import Events instead, which brings its operations along", fix("emit"))
        assertEquals("events has no 'emit'" to "leave it out: Other is imported, which brings its operations along", fix("Other, emit"))
        assertEquals("events has no 'Dark'" to "import Shade instead, which brings its constructors along", fix("Dark"))
        assertEquals("events has no 'Dark'" to "leave it out: Shade is imported, which brings its constructors along", fix("Dark, Shade"))
        for ((wrong, right) in listOf("helo" to "hello", "hlelo" to "hello", "Hello" to "hello", "shade" to "Shade", "Event" to "Events"))
            assertEquals("events has no '$wrong'" to "did you mean '$right'?", fix(wrong))
        // What is private is not offered.
        for (other in listOf("Inside", "Hiden", "volume", "x")) assertEquals("events has no '$other'" to null, fix(other))
        assertEquals("'helper' is private to events" to null, fix("helper"))
        load("import events.{Events, Shade}\nfun f(): Shade / {Events} = { emit(\"x\"); Dark }\nfun main() = ()", *files)
    }

    @Test
    fun `constructors of the same name are ambiguous`() {
        val files = arrayOf("a" to "pub type T = X(n: Int) | Y", "b.c" to "", "b/c" to "pub type U = X(s: String) | Z")
        val imports = "import a.{T}\nimport b.c.{U}\n"
        rejects("main.krv:3:14: error: 'X' is ambiguous: both T (a) and U (b.c) have a constructor of that name", imports + "fun main() = X(1)", *files)
        rejects("'X' is ambiguous", imports + "fun f(t: T) = match t { X(_) -> 1; _ -> 2 }", *files)
        load(imports + "fun f(t: T) = match t { Y -> 1; _ -> 2 }", *files)
        load(imports + "type V = X\nfun f(): V = X", *files)
        load("import a.{T}\nimport a.{T}\nfun f() = X(1)", *files)
    }

    @Test
    fun `there is only one prelude`() = rejects("a module cannot be called prelude", "import prelude.{hi}\nfun main() = hi()", "prelude" to "pub fun hi(): Int = 1")

    @Test
    fun `errors in an imported module name its file`() =
        rejects("shapes.krv:1:20: error: expected Int but found String", "import shapes.{f}\nfun main() = ()", "shapes" to "pub fun f(): Int = \"x\"")

    /** A process can load any number of them, as these tests do. One takes 50 kB or more while something refers to it. */
    @Test
    fun `nothing of a program stays behind`() {
        val lib = "pub type E = E1\npub record P[A](x: A)\npub effect Log { log(s: String): Unit }\n" +
            "pub fun over[e](g: () -> Int / e): Int / e = recover({ g() + fail(E1) }) { _: E -> 1 }\n" + (1..30).joinToString("\n") { "fun f$it(a, b) = (a, [b], $it)" }
        val good = "import lib.{over, P, Log}\nval one = P(1)\nfun f(g) = over(g)\nfun main() = { var n = one.x; n = n + f({ 2 }); println(n.toString) }"
        fun loads(times: Int) = repeat(times) {
            load(good, "lib" to lib)
            rejects("expected Int but found String", "import lib.{over}\nfun main() = { over({ \"x\" }); () }", "lib" to lib)
            Korvai.why("main.krv", good, "Console") { "lib.krv" to lib }
            assertFailsWith<Panic> { Korvai.whyVar("main.krv", good, "m") { "lib.krv" to lib } }
        }
        fun used(): Long {
            repeat(3) { System.gc() }
            return Runtime.getRuntime().run { totalMemory() - freeMemory() }
        }
        loads(20)
        val before = used()
        loads(100)
        val more = (used() - before) / 1024
        assertTrue(more < 4 * 1024, "400 more programs leave $more kB behind")
    }
}

class ExamplesTest : KorvaiTest() {
    private fun example(name: String) = File("examples/$name.krv").readText()

    @Test
    fun counter() = assertEquals("2", run(example("counter")))

    @Test
    fun state() = assertEquals("counted to 1000\nrecovered from boom", run(example("state")))

    @Test
    fun chat() {
        val lines = run(example("chat")).lines()
        for (l in listOf("[ada] ada: hello", "[ada] *: bob joined", "[ada] bob: hi ada", "[bob] bob: hi ada", "[ada] *: bob left", "[ada] ada: bye"))
            assertContains(lines, l)
    }

    @Test
    fun `test blocks`() {
        for (name in listOf("counter", "state")) {
            val m = Korvai.load(name, example(name))
            assertEquals(1, m.tests.size)
            m.tests.forEach(program(m)::runTest)
        }
    }

    @Test
    fun leader() {
        val m = Korvai.load("leader", example("leader"))
        m.tests.forEach(program(m)::runTest)
    }

    @Test
    fun `cluster work`() {
        val m = Korvai.load("cluster-work", example("cluster-work"))
        m.tests.forEach(program(m)::runTest)
    }

    @Test
    fun booking() {
        val m = Korvai.load("booking", example("booking"))
        m.tests.forEach(program(m)::runTest)
        assertEquals(6, run(example("booking")).lines().size)
    }

    @Test
    fun shop() {
        val m = Korvai.load("shop", example("shop"))
        m.tests.forEach(program(m)::runTest)
        assertEquals("tea for ann\ntea for bob\nsorry cem, no tea left", run(example("shop")))
    }

    @Test
    fun clerk() {
        val m = Korvai.load("clerk", example("clerk"))
        m.tests.forEach(program(m)::runTest)
        assertEquals("sold 2 cups to 3 customers", run(example("clerk")))
    }

    @Test
    fun `self-service`() {
        val m = Korvai.load("self-service", example("self-service"))
        assertContains(assertFailsWith<Panic> { program(m).runTest(m.tests[0]) }.msg, "cups left")
    }

    @Test
    fun race() {
        val m = Korvai.load("race", example("race"))
        val message = assertFailsWith<Panic> { program(m).runTest(m.tests[0]) }.msg
        assertContains(message, "an increment was lost")
        program(m).runTest(m.tests[1])
    }
}

class MailboxTest : KorvaiTest() {
    private fun det(body: String, decls: String = "", error: String? = null) = handled(error, "Runtime.deterministic(1).run {\n$body\n}", decls)

    /** An actor that prints what it gets, one message a second, from the first second on. */
    private val slow = """
        fun slow(): Unit / {Actor[Int], Clock, Console} = loop { Clock.sleep(1.second); println("got " + receive().toString) }
    """

    @Test
    fun `a sender waits for room`() = assertEquals(
        // 1 and 2 have room at once, and 3 and 4 once 1 and 2 are taken.
        "sent 1\nsent 2\ngot 1\nsent 3\ngot 2\nsent 4\ngot 3\ngot 4",
        det("""
            val a = spawn("a", mailbox = Bounded(2)) { slow() }
            [1, 2, 3, 4].forEach { n -> { send(a, n); println("sent " + n.toString) } }
            Clock.sleep(5.seconds)
        """, slow),
    )

    @Test
    fun `messages that do not fit can be dropped`() {
        for ((policy, kept) in listOf("DropNewest" to "[1, 2]", "DropOldest" to "[4, 5]")) assertEquals(
            kept,
            det("""
                val me = self()
                val a = spawn("a", { Clock.sleep(1.second); val x = receive(); val y = receive(); send(me, [x, y]); receive() == 0 }, Bounded(2, $policy))
                [1, 2, 3, 4, 5].forEach { n -> send(a, n) }
                println(receive().toString)
            """),
        )
    }

    @Test
    fun `sendWithin gives up`() = assertEquals(
        "Timeout\nTimeout\nsent\ngot 1\ngot 4",
        det("""
            val a = spawn("a", mailbox = Bounded(1)) { Clock.sleep(1500.millis); val x = receive(); Clock.sleep(1.second); slow(x) }
            val attempt = { n: Int, d: Duration -> println(recover({ sendWithin(a, n, d); "sent" }) { t -> t.toString }) }
            send(a, 1)
            attempt(2, 0.seconds)
            attempt(3, 1.second)
            attempt(4, 1.second)
            Clock.sleep(5.seconds)
        """, """
            fun slow(first: Int): Unit / {Actor[Int], Console} = { println("got " + first.toString); println("got " + receive().toString) }
        """),
    )

    @Test
    fun `the time limit of ask includes the wait for room`() = assertEquals(
        "TimedOut after 2 seconds: true",
        det("""
            val a = spawn("a", mailbox = Bounded(1)) { Clock.sleep(1500.millis); val _ = receive(); Clock.sleep(60.seconds) }
            send(a, None)
            val start = Clock.now()
            val r = recover({ ask(a, { to -> Some(to) }, 2.seconds) }) { t -> t.toString }
            println(r + " after 2 seconds: " + (Clock.now() - start == 2.seconds).toString)
        """),
    )

    @Test
    fun `waiting senders keep their order and go on when the actor ends`() = assertEquals(
        "[1, 2, 3]\ndone",
        det("""
            val me = self()
            val a = spawn("a", mailbox = Bounded(1)) { Clock.sleep(1.second); val x = receive(); val y = receive(); val z = receive(); send(me, [x, y, z]) }
            scope { [1, 2, 3, 4, 5, 6].forEach { n -> fork { Clock.sleep(n.millis); send(a, n) } } }
            println(receive().toString)
            println("done")
        """),
    )

    @Test
    fun `a cancelled sender takes its message back`() = assertEquals(
        "got 1\ngot 3",
        det("""
            val a = spawn("a", mailbox = Bounded(1)) { slow() }
            send(a, 1)
            scope {
              val t = fork { send(a, 2) }
              Clock.sleep(10.millis)
              t.cancel()
            }
            send(a, 3)
            Clock.sleep(5.seconds)
        """, slow),
    )

    @Test
    fun `what the runtime sends always has room`() = assertEquals(
        "[-1, 2, 3]",
        det("""
            val me = self()
            val a = spawn("a", mailbox = Bounded(2, DropOldest)) {
              watch(spawn("b") { () }) { _ -> -1 }
              Clock.sleep(2.seconds)
              send(me, [receive(), receive(), receive()])
            }
            Clock.sleep(1.second)
            [1, 2, 3].forEach { n -> send(a, n) }
            println(receive().toString)
        """),
    )

    @Test
    fun `a finally block does not wait for room`() = assertEquals(
        "[1, 2]",
        det("""
            val me = self()
            val a = spawn("a", mailbox = Bounded(1)) {
              scope {
                val t = fork { try { Clock.sleep(60.seconds) } finally { send(me, []) } }
                Clock.sleep(1.second)
                t.cancel()
              }
              val x = receive()
              send(me, [x, receive()])
            }
            send(a, 1); send(a, 2)
            val _ = receive()
            println(receive().toString)
        """),
    )

    @Test
    fun `waiting forever for room is reported`() {
        assertContains(
            panic("""
                Runtime.deterministic(1).run {
                  val me = self()
                  val a = spawn("a", mailbox = Bounded(1)) { val b = receive(); send(b, 1); send(b, 2); send(b, 3) }
                  val b = spawn("b", mailbox = Bounded(1)) { Clock.sleep(1.second); send(a, self()); send(a, self()); send(a, self()) }
                  receive() == 0
                }
            """),
            "deadlock: everything is waiting (main, a, b)",
        )
        assertContains(
            run("fun main() = { val a = spawn(\"a\", mailbox = Bounded(1)) { send(self(), 1); send(self(), 2) }; watch(a) { d -> d }; println(receive().toString) }"),
            "'a' would wait forever: its own mailbox is full",
        )
    }

    @Test
    fun `a supervised child keeps its bound and its messages`() = assertEquals(
        "0\n1\n2\n3",
        det("""
            val sup = spawn("sup") { supervise(OneForOne(5, 1.minute), [child(key, mailbox = Bounded(1)) { work() }]) }
            val a = recover({ findChild(sup, key, 1.second) }) { _ -> fail("none") }
            [0, 1, 2, 3].forEach { n -> send(a, n) }
            Clock.sleep(5.seconds)
        """, """
            val key: ChildKey[Int] = childKey("w")
            fun work(): Unit / {Actor[Int], Fail[String], Clock, Console} = { Clock.sleep(100.millis); println(receive().toString); fail("again") }
        """, error = "String"),
    )

    @Test
    fun `a mailbox needs room`() = assertContains(panic("spawn(\"a\", mailbox = Bounded(0)) { receive() == 1 }"), "capacity of at least 1")

    @Test
    fun `many senders lose nothing`() = assertEquals(
        "20000",
        main("""
            val me = self()
            val a = spawn("a", mailbox = Bounded(3)) { send(me, total(20000, 0)) }
            scope { [1, 2, 3, 4, 5, 6, 7, 8, 9, 10].forEach { _ -> fork { many(a, 2000) } } }
            println(receive().toString)
        """, """
            fun many(a: Ref[Int], n: Int): Unit / {Actors} = if n > 0 { send(a, 1); many(a, n - 1) }
            fun total(left: Int, sum: Int): Int / {Actor[Int]} = if left == 0 { sum } else { total(left - 1, sum + receive()) }
        """),
    )

    /** A cluster in which "a" has an actor with a bounded mailbox and the others run [body] with its ref, `x`. */
    private fun remote(bounded: String, actor: String, body: String, nodes: String = """["a", "b"]""") = main(
        """
        forAllSeeds(30) { seed -> {
          val r = Runtime.deterministic(seed).cluster($nodes) { me ->
            if me == Node("a") {
              spawn("x", mailbox = $bounded) { val _ = register(box, { _ -> -1 }); $actor }
              Clock.sleep(60.seconds)
              ""
            } else {
              Clock.sleep(1.second)
              match lookup(box) { Found(x) -> { $body }; _ -> fail("not found") }
            }
          }
          println(r.toString)
        } }
        """,
        """
        val box: ActorName[Int] = actorName("box")
        fun many(a: Ref[Int], from: Int, to: Int): Unit / {Actors} = if from <= to { send(a, from); many(a, from + 1, to) }
        fun take(n: Int, got: List[Int]): List[Int] / {Actor[Int], Clock} = if n == 0 { got } else { Clock.sleep(10.millis); take(n - 1, got.append(receive())) }
        """,
    ).lines().toSet()

    @Test
    fun `a sender on another node waits for room and nothing is lost`() {
        for (capacity in listOf(1, 3, 1000)) assertEquals(
            setOf("""[Some(""), Some("true")]"""),
            remote(
                "Bounded($capacity)",
                "val got = take(40, []); val next = receive(); assert(got.fold(0) { acc, n -> if n == acc + 1 { n } else { -1 } } == 40 && next == 41, got.toString)",
                "many(x, 1, 41); val start = Clock.now(); Clock.sleep(5.seconds); (Clock.now() - start == 5.seconds).toString",
            ),
        )
    }

    @Test
    fun `sending to a full mailbox on another node can time out`() = assertEquals(
        // Two get into the mailbox and two may wait on the way.
        setOf("""[Some(""), Some("Timeout 4")]"""),
        remote(
            "Bounded(2)", "Clock.sleep(50.seconds)",
            """
            var sent = 0
            val r = recover({ loop { sendWithin(x, 1, 1.second); sent = sent + 1 } }) { t -> t.toString }
            r + " " + sent.toString
            """,
        ),
    )

    @Test
    fun `senders go on when the node or the actor is gone`() {
        for (end in listOf("crash(Node(\"a\"))", "send(x, 7)")) assertEquals(
            setOf(if ("crash" in end) """[None, Some("done")]""" else """[Some(""), Some("done")]"""),
            remote(
                "Bounded(2)", "Clock.sleep(20.seconds)",
                """
                scope {
                  [1, 2, 3, 4, 5, 6, 7, 8, 9, 10].forEach { n -> fork { send(x, n) } }
                  fork { Clock.sleep(5.seconds); $end }
                  ()
                }
                many(x, 1, 20)
                "done"
                """,
            ),
        )
    }

    @Test
    fun `an actor that is slow does not hold up others on its node`() = assertEquals(
        setOf("""[Some("true"), Some("")]"""),
        main("""
            forAllSeeds(30) { seed -> println(Runtime.deterministic(seed).cluster(["a", "b"]) { me ->
              if me == Node("a") {
                spawn("slow", mailbox = Bounded(1)) { val _ = register(slow, { _ -> -1 }); Clock.sleep(60.seconds) }
                val _ = register(quick, { _ -> -1 })
                val start = Clock.now()
                val _ = receive()
                (Clock.now() - start < 3.seconds).toString
              } else {
                Clock.sleep(1.second)
                match (lookup(slow), lookup(quick)) {
                  (Found(s), Found(q)) -> scope { val t = fork { [1, 2, 3, 4, 5, 6].forEach { n -> send(s, n) } }; Clock.sleep(1.second); send(q, 1); Clock.sleep(1.second); t.cancel() }
                  _ -> fail("not found")
                }
                ""
              }
            }.toString) }
        """, "val slow: ActorName[Int] = actorName(\"slow\")\nval quick: ActorName[Int] = actorName(\"quick\")").lines().toSet(),
    )
}

/** Compiled code has a class for each constructor, with unboxed fields. */
class DataTest : KorvaiTest() {
    private val decls = "record R(i: Int, d: Double, b: Boolean, s: String, o: Option[Int])\ntype T = Leaf | Node(l: T, v: Int, r: T)"

    @Test
    fun `fields of every kind can be shown, taken and compared`() = assertEquals(
        "R(1, 2.5, true, \"x\", Some(7))\n1 2.5 true x Some(7)\ntrue false false",
        main(
            """
            val r = R(1, 2.5, true, "x", Some(7))
            println(r.toString)
            println("${'$'}{r.i} ${'$'}{r.d} ${'$'}{r.b} ${'$'}{r.s} ${'$'}{r.o}")
            println("${'$'}{r == R(1, 2.5, true, "x", Some(7))} ${'$'}{r == R(2, 2.5, true, "x", Some(7))} ${'$'}{r == R(1, 2.5, false, "x", Some(7))}")
            """,
            decls,
        ),
    )

    @Test
    fun `there is some maths`() = assertEquals(
        """
        [-2.0, -1.0, 0.0, 0.0, 0.0, 1.0, 3.0]
        [-1.0, 0.0, 0.0, 0.0, 1.0, 1.0, 3.0]
        [-1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 3.0]
        1.5 NaN Infinity 9007199254740993
        3.0 NaN 1024.0 0.0 1.0 -Infinity 0.0 1.0 0.0
        """.trimIndent(),
        main(
            """
            val xs = [-1.5, -0.5, -0.0, 0.0, 0.49999999999999994, 1.0, 3.0]
            println(xs.map({ x -> x.floor }).toString)
            println(xs.map({ x -> x.ceil }).toString)
            println(xs.map({ x -> x.round }).toString)
            println("${'$'}{(-1.5).abs} ${'$'}{(-1.0).sqrt.round} ${'$'}{(1.0 / 0.0).round} ${'$'}{4503599627370497.0.pow(1.0).round.toInt * 2 - 1}")
            println("${'$'}{9.0.sqrt} ${'$'}{(-1.0).log} ${'$'}{2.0.pow(10.0)} ${'$'}{1.0.log} ${'$'}{0.0.exp} ${'$'}{0.0.log} ${'$'}{0.0.sin} ${'$'}{0.0.cos} ${'$'}{0.0.tan}")
            """,
        ),
    )

    @Test
    fun `lists can be taken apart and put together`() = assertEquals(
        """
        Some(3) None Some(1) None None
        [1, 2] [] [1, 2, 3] true false
        [0, 1, 2, 3] [1, 2, 3, 4, 5] [1, 2, 3]
        [3, 1, 2] [(1, "a"), (2, "b")] a, b ab []
        """.trimIndent(),
        main(
            """
            val xs = [1, 2, 3]
            val none: List[Int] = []
            println("${'$'}{xs.last} ${'$'}{none.last} ${'$'}{xs.get(0)} ${'$'}{xs.get(3)} ${'$'}{xs.get(-1)}")
            println("${'$'}{xs.take(2)} ${'$'}{xs.take(-1)} ${'$'}{xs.take(9)} ${'$'}{xs.contains(2)} ${'$'}{xs.contains(4)}")
            println("${'$'}{xs.prepend(0)} ${'$'}{xs.concat([4, 5])} ${'$'}{none.concat(xs)}")
            println("${'$'}{[3, 1, 3, 2, 1].distinct} ${'$'}{xs.zip(["a", "b"])} ${'$'}{["a", "b"].join(", ")} ${'$'}{["a", "b"].join()} ${'$'}{none.flatMap({ x -> [x] })}")
            """,
        ),
    )

    @Test
    fun `lists are matched by their items`() = assertEquals(
        """
        nothing; one 7; 1 and 2; 1, then [2, 3]; zero first
        add 2 3; say "a, b"; quit; ? ["add", "x"]
        6 [1, 2, 3] 2.5 true
        (1, [(2, 3)]) [[2], [3]] none
        """.trimIndent(),
        main(
            """
            println([[], [7], [1, 2], [1, 2, 3], [0, 5, 6]].map({ xs -> tell(xs) }).join("; "))
            println(["add,2,3", "say,a,b", "quit", "add,x"].map({ s -> command(s.split(",")) }).join("; "))
            val [..all] = [1, 2, 3]
            println("${'$'}{sum(all, 0)} ${'$'}{all} ${'$'}{match [2.5, 1.0] { [d, ..] -> d; [] -> 0.0 }} ${'$'}{match [true] { [b] if b -> b; _ -> false }}")
            val a = match [(1, 0), (2, 3)] { [(x, 0), ..rest] -> (x, rest); _ -> (0, []) }
            val b = match [[1, 2], [1, 3]] { [[1, ..p], [1, ..q]] -> [p, q]; _ -> [] }
            println("${'$'}{a} ${'$'}{b} ${'$'}{match [Some([1])] { [Some([2, ..])] -> "two"; [Some([]), ..] -> "empty"; _ -> "none" }}")
            """,
            """
            fun tell(xs: List[Int]): String = match xs {
              [] -> "nothing"
              [0, ..] -> "zero first"
              [x] -> "one ${'$'}{x}"
              [x, y] -> "${'$'}{x} and ${'$'}{y}"
              [x, ..rest] -> "${'$'}{x}, then ${'$'}{rest}"
            }
            fun command(words: List[String]): String = match words {
              ["add", a, b] -> "add ${'$'}{a} ${'$'}{b}"
              ["say", ..rest] -> "say \"${'$'}{rest.join(", ")}\""
              ["quit"] -> "quit"
              other -> "? ${'$'}{other}"
            }
            fun sum(xs: List[Int], acc: Int): Int = match xs { [] -> acc; [x, ..rest] -> sum(rest, acc + x) }
            """,
        ),
    )

    /** Items and rest are variables like any other: a fiber keeps them while it waits, and functions can take them along. */
    @Test
    fun `parts of a list outlive a pause`() = assertEquals(
        "[1, 2, 3, 4] 10\n[2, 3, 4]",
        main(
            """
            println("${'$'}{slow([1, 2, 3, 4])} ${'$'}{total([1, 2, 3, 4])}")
            val later = match [1, 2, 3, 4] { [_, ..rest] -> ({ rest }); [] -> ({ [] }) }
            println("${'$'}{later()}")
            """,
            """
            fun slow(xs: List[Int]): List[Int] / {Clock} = match xs { [x, ..rest] -> { Clock.sleep(1.millis); slow(rest).prepend(x) }; [] -> [] }
            fun total(xs: List[Int]): Int / {Clock} = match xs { [x, ..rest] if later(x) > 0 -> x + total(rest); _ -> 0 }
            fun later(x: Int): Int / {Clock} = { Clock.sleep(1.millis); x }
            """,
        ),
    )

    /** It would take minutes if each step copied the list. */
    @Test
    fun `to go through a list one by one takes linear time`() = assertEquals(
        "300000 300000 400000",
        main(
            """
            val xs = "x".repeated(300_000).split("")
            println("${'$'}{count(xs, 0)} ${'$'}{drops(xs, 0)} ${'$'}{queue(xs, 400_000)}")
            """,
            """
            fun repeated(s: String, n: Int): String = if n == 0 { "" } else if n % 2 == 1 { s + s.repeated(n - 1) } else { (s + s).repeated(n / 2) }
            fun count(xs: List[String], n: Int): Int = match xs { [] -> n; [_, ..rest] -> count(rest, n + 1) }
            fun drops(xs: List[String], n: Int): Int = if xs.isEmpty { n } else { drops(xs.drop(1), n + 1) }
            fun queue(xs: List[String], n: Int): Int = match xs { [x, ..rest] if n > 0 -> queue(rest.append(x), n - 1); _ -> 400_000 - n }
            """,
        ),
    )

    @Test @Tag(RANDOM)
    fun `what is left of a list is a list like any other`() {
        var shared = 0
        forSeeds(300) { seed ->
            val random = java.util.SplittableRandom(seed.toLong())
            var mine: Any = listOf(Array(random.nextInt(200)) { it })
            var model = List(list(mine).size) { it as Any? }
            repeat(30) {
                val n = random.nextInt(-1, 12)
                val at = random.nextInt(model.size + 1)
                val some = List(random.nextInt(3)) { "s" }
                val l = list(mine)
                when (random.nextInt(9)) {
                    0 -> { mine = l.adding(n); model = model + n }
                    1 -> { mine = l.addingAll(some); model = model + some }
                    2 -> { mine = l.addingAt(at, n); model = model.take(at) + n + model.drop(at) }
                    3 -> { mine = l.builder().apply { add(n) }.build(); model = model + n }
                    else -> { mine = Suffix.drop(mine, n); model = model.drop(maxOf(n, 0)) }
                }
                if (mine is Suffix) shared++
                val now = list(mine)
                assertEquals(model, now.toList())
                assertEquals(model.size, now.size)
                assertTrue(now == model && model == now && now.hashCode() == model.hashCode())
                val plain = listOf(model.toTypedArray())
                assertTrue(mine == plain && plain == mine)
                assertEquals(model.lastOrNull(), now.lastOrNull())
                if (at < model.size) assertEquals(listOf(model[at], model.subList(at, model.size)), listOf(now[at], now.subList(at, now.size)))
                assertFailsWith<IndexOutOfBoundsException> { now[model.size] }
                assertFailsWith<IndexOutOfBoundsException> { now[-1] }
                assertFailsWith<IndexOutOfBoundsException> { now.subList(-1, 0) }
            }
        }
        assertTrue(SECONDS != null || shared > 1000, "$shared")
    }

    @Test
    fun `lists are sorted by what has an order`() = assertEquals(
        """
        [1, 2, 3] ["B", "a", "b"] [1.5, 2.0, NaN] [1s, 60s]
        [(1, "b"), (2, "a"), (2, "b")]
        ["bb", "aa", "b", "a"] ["b", "a", "bb", "aa"]
        """.trimIndent(),
        main(
            """
            println("${'$'}{[3, 1, 2].sort} ${'$'}{["b", "a", "B"].sort} ${'$'}{[0.0 / 0.0, 2.0, 1.5].sort} ${'$'}{[1.minute, 1.second].sort}")
            println([(2, "b"), (1, "b"), (2, "a")].sort.toString)
            val words = ["b", "bb", "a", "aa"]
            println("${'$'}{words.sortBy({ w -> -w.size })} ${'$'}{words.sortBy { w -> w.size }}")
            """,
        ),
    )

    @Test
    fun `lists ask a function about their items`() = assertEquals(
        "asked 1\nasked 2\ntrue\nasked 1\nfalse\nfalse true\n[1, 1, 2, 2]\n[1, 0] [[1, 3], [2]]\nkey 2\nkey 1\n[1, 2]",
        main(
            """
            val xs = [1, 2, 3]
            val none: List[Int] = []
            println(xs.any({ x -> { println("asked ${'$'}{x}"); x == 2 } }).toString)
            println(xs.all({ x -> { println("asked ${'$'}{x}"); x > 1 } }).toString)
            println("${'$'}{none.any({ x -> true })} ${'$'}{none.all({ x -> false })}")
            println([1, 2].flatMap({ x -> [x, x] }).toString)
            val byRest = xs.groupBy({ x -> x % 2 })
            println("${'$'}{byRest.keys} ${'$'}{byRest.values}")
            println([2, 1].sortBy({ x -> { println("key ${'$'}{x}"); x } }).toString)
            """,
        ),
    )

    @Test
    fun `functions that lists ask can wait`() = assertEquals(
        """
        [1, 2, 3] 6s
        [1, 0] 6s
        [[3, 1], [2]] 6s
        [3, 3, 1, 1, 2, 2] 6s
        true 4s
        false 4s
        false 6s
        true 6s
        """.trimIndent(),
        main(
            """
            val xs = [3, 1, 2]
            Runtime.deterministic(1).run {
              timed { xs.sortBy { x -> wait(x, x) } }
              timed { xs.groupBy({ x -> wait(x, x % 2) }).keys }
              timed { xs.groupBy({ x -> wait(x, x % 2) }).values }
              timed { xs.flatMap { x -> wait(x, [x, x]) } }
              timed { xs.any { x -> wait(x, x == 1) } }
              timed { xs.all { x -> wait(x, x > 1) } }
              timed { xs.any { x -> wait(x, x == 9) } }
              timed { xs.all { x -> wait(x, x > 0) } }
            }
            """,
            """
            fun wait[A](n: Int, x: A): A / {Clock} = { Clock.sleep(n.seconds); x }
            fun timed[A](body: () -> A / {Clock, Console}): Unit / {Clock, Console} = {
              val start = Clock.now()
              val x = body()
              println("${'$'}{x} ${'$'}{Clock.now() - start}")
            }
            """,
        ),
    )

    @Test
    fun `what has no order cannot be sorted`() {
        fun problem(body: String, last: String = "xs.last") =
            assertFailsWith<CompileErrors> { main(body, "record P(x: Int)\nfun biggest[A](xs: List[A]): Option[A] = $last") }.errors.single().msg
        assertEquals("'sort' needs values that have an order, but P has none", problem("println([P(1)].sort.toString)"))
        assertEquals("'sort' needs values that have an order, but Boolean has none", problem("println([(1, true)].sort.toString)"))
        assertEquals("'sortBy' needs values that have an order, but Option[Int] has none", problem("println([1].sortBy({ x -> Some(x) }).toString)"))
        assertEquals("'sort' needs values that have an order, but A has none", problem("()", "xs.sort.last"))
        assertEquals("functions cannot be compared", problem("println([{ x: Int -> x }].distinct.size.toString)"))
    }

    @Test
    fun `durations become numbers and are multiplied and divided by them`() {
        assertEquals(
            "90500 90 1 -1\n180s 20s 90s",
            main(
                """
                val d = 90_500.millis
                println("${'$'}{d.toMillis} ${'$'}{d.toSeconds} ${'$'}{d.toMinutes} ${'$'}{(-d).toMinutes}")
                println("${'$'}{1.minute * 3} ${'$'}{1.minute / 3} ${'$'}{[30.seconds, 1.minute].fold(0.seconds, { a, b -> a + b })}")
                """,
            ),
        )
        fun problem(body: String) = assertFailsWith<Exception> { main("println(($body).toString)") }.let { (it as? CompileErrors)?.errors?.single()?.msg ?: it.message!! }
        assertContains(problem("1.minute / (1 - 1)"), "division by zero")
        // What would be longer than the longest one is that one, in both directions, and none turns around.
        val longest = "9223372036854775807ns"
        val lowest = "-9223372036854775808ns"
        for (long in listOf("1_000_000.minutes * 1_000_000", "(-1_000_000).minutes * -1_000_000", "9_999_999.hours", "2_000_000.hours + 2_000_000.hours", "2_000_000.hours - (-2_000_000).hours", "(-9_999_999).hours / -1", "-((-9_999_999).hours)", "0.hours - (-9_999_999).hours"))
            assertEquals(longest, main("println(($long).toString)"), long)
        for (low in listOf("1_000_000.minutes * -1_000_000", "(-9_999_999).hours", "(-2_000_000).hours - 2_000_000.hours", "(-2_000_000).hours + (-2_000_000).hours")) assertEquals(lowest, main("println(($low).toString)"), low)
        assertEquals("true -1ns 0s", main("val a = 9_999_999.hours\nprintln(\"${'$'}{a - 1.hour < a} ${'$'}{(-9_999_999).hours + a} ${'$'}{a - a}\")"))
        assertEquals("'*' takes a Duration and an Int, but found Duration and Double", problem("1.minute * 1.5"))
        assertEquals("'*' needs both sides to have the same type, but found Int and Duration", problem("3 * 1.minute"))
        assertEquals("'%' does not work on Duration", problem("1.minute % 1.minute"))
    }

    @Test
    fun `patterns look into fields of every kind`() = assertEquals(
        "zero\nfalse 2.5\nleft 3\nleaf",
        main(
            """
            for1(R(0, 1.0, true, "", None))
            for1(R(1, 2.5, false, "", None))
            println(match Node(Node(Leaf, 3, Leaf), 4, Leaf) { Node(Node(_, n, Leaf), 4, _) -> "left ${'$'}{n}"; _ -> "other" })
            println(match Leaf { Node(_, _, _) -> "node"; Leaf -> "leaf" })
            """,
            decls + "\nfun for1(r: R): Unit / {Console} = println(match r { R(0, _, _, _, _) -> \"zero\"; R(_, d, false, _, None) -> \"false ${'$'}{d}\"; _ -> \"other\" })",
        ),
    )

    @Test
    fun `bytes`() {
        assertEquals(
            """
            Bytes(68 c3 a9) 3 false true Some(195) None None
            Bytes(68) Bytes(c3 a9) Bytes(68 c3 a9) Bytes() Bytes(68 c3 a9) Bytes()
            Some("h${'\u00e9'}") Some("${'\u00e9'}") None None Some("")
            [0, 255] Bytes(00 ff) Bytes(68 c3 a9 01) Some("x")
            true false true 7
            Bytes(61 61 61 61 61 61 61 61 61 61 61 61 61 61 61 61 ... 100 in all)
            200000
            """.trimIndent(),
            main(
                """
                val b = "h${'\u00e9'}".toBytes
                println("@{b} @{b.size} @{b.isEmpty} @{"".toBytes.isEmpty} @{b.get(1)} @{b.get(3)} @{b.get(-1)}")
                println("@{b.take(1)} @{b.drop(1)} @{b.take(9)} @{b.drop(9)} @{b.drop(-1)} @{b.take(-1)}")
                println("@{b.toText} @{b.drop(1).toText} @{b.take(2).toText} @{b.drop(2).toText} @{b.take(0).toText}")
                println("@{[0, 255].toBytes.toList} @{[0, 255].toBytes} @{b.concat([1].toBytes)} @{b.take(0).concat("xy".toBytes.take(1)).toText}")
                println("@{b.drop(1).take(1) == [195].toBytes} @{b == b.drop(1)} @{b.drop(3) == "".toBytes} @{emptyMap().put(b.take(1), 7).get("h".toBytes).orZero()}")
                val long = many("a", 100).toBytes
                println("@{long}")
                println("@{count(many("abcdefghij", 20000).toBytes, 0)}")
                """.replace("@{", "${'$'}{"),
                """
                fun orZero(o: Option[Int]): Int = match o { Some(n) -> n; None -> 0 }
                fun many(s: String, n: Int): String = if n == 0 { "" } else { if n % 2 == 1 { s + many(s, n - 1) } else { val h = many(s, n / 2); h + h } }
                fun count(b: Bytes, n: Int): Int = if b.isEmpty { n } else { count(b.drop(1), n + 1) }
                """,
            ),
        )
        assertContains(assertFailsWith<Panic> { main("println([1, 256].toBytes.toString)") }.msg, "a byte is from 0 to 255, but item 1 is 256")
    }

    @Test
    fun `a record can be copied with other values in some fields`() = assertEquals(
        """
        R(1, 2.5, false, "x", Some(7)) R(2, 5.0, true, "y", None) R(1, 2.5, true, "x", Some(7))
        s d R(9, 1.0, true, "z", Some(7))
        Box("b", [2]) Two(R(5, 2.5, true, "x", Some(7)), 3)
        R(3, 4.0, true, "x", Some(7)) 12 true mine
        """.trimIndent(),
        main(
            """
            val r = R(1, 2.5, true, "x", Some(7))
            println("${'$'}{r.copy(b = false)} ${'$'}{r.copy(s = "y", i = r.i + 1, o = None, d = r.d * 2.0)} ${'$'}{r}")
            var order = ""
            val told = r.copy(s = { order = order + "s "; "z" }(), d = { order = order + "d"; 1.0 }(), i = 9)
            println("${'$'}{order} ${'$'}{told}")
            println("${'$'}{Box("a", [1]).copy(value = [2]).copy(label = "b")} ${'$'}{Two(r, 3).copy(r = r.copy(i = 5))}")
            val add = Act(2, { n -> n }).copy(run = { n -> n + 10 })
            println("${'$'}{r.copy(i = slow(3), d = slow(4).toDouble)} ${'$'}{(add.run)(add.n)} ${'$'}{r.copy(i = 1) == r} ${'$'}{Named({ n -> "mine" }).copy(2)}")
            """,
            decls + """

            record Box[A](label: String, value: A)
            record Two(r: R, n: Int)
            record Act(n: Int, run: (Int) -> Int)
            record Named(copy: (Int) -> String)
            fun slow(n: Int): Int / {Clock} = { Clock.sleep(1.millis); n }
            """,
        ),
    )

    @Test
    fun `equal data is the same key, however it was made`() = assertEquals(
        "true true",
        main("val xs = [1, 2].map { n -> Node(Leaf, n, Leaf) }\nprintln(\"${'$'}{xs.first == Some(Node(Leaf, 1, Leaf))} ${'$'}{emptyMap().put(Node(Leaf, 1, Leaf), 5).get(orLeaf(xs.first)) == Some(5)}\")", decls + "\nfun orLeaf(o: Option[T]): T = match o { Some(x) -> x; None -> Leaf }"),
    )

    @Test
    fun `a constructor can have as many parameters as there can be, of the kind that takes most room`() {
        val wide = "Wide(${(1..100).joinToString { "$it.5" }})"
        assertEquals(
            "102.0 true false",
            main(
                "val w = $wide\nval sum = match w { Wide(${(1..100).joinToString { "p$it" }}) -> p1 + p100; Slim -> 0.0 }\nprintln(\"${'$'}{sum} ${'$'}{w == $wide} ${'$'}{w == Slim}\")",
                "type W = Slim | Wide(${(1..100).joinToString { "p$it: Double" }})",
            ),
        )
    }
}

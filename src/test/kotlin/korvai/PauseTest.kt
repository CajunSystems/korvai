package korvai

import java.lang.classfile.ClassFile
import java.lang.classfile.Instruction
import java.lang.classfile.Opcode
import java.lang.classfile.instruction.ConstantInstruction
import java.lang.classfile.instruction.FieldInstruction
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/** Functions that go on after they have waited, which means that they return and come back (Pause.kt). */
class PauseTest : KorvaiTest() {
    @Test
    fun `a wait a thousand calls deep`() = assertEquals(
        "1007",
        main("send(self(), 7)\nprintln(deep(1000).toString)", "fun deep(n: Int): Int / {Actor[Int], Clock} = if n == 0 { Clock.sleep(1.millis); receive() } else { 1 + deep(n - 1) }"),
    )

    @Test
    fun `deeper than any stack if it waits`() {
        assertEquals("300000", main("println(deep(300000).toString)", "fun deep(n: Int): Int / {Clock} = if n == 0 { Clock.sleep(1.millis); 0 } else { 1 + deep(n - 1) }"))
    }

    @Test
    fun `recursion without an end is a panic`() {
        val decls = "fun f(n: Int): Int / {Clock} = 1 + f(n + 1)\nfun g[e](f: () -> Int / e): Int / e = 1 + g(f)\nfun pure(n: Int): Int = 1 + pure(n + 1)"
        for (call in listOf("f(0)", "g({ 1 })", "g({ Clock.sleep(1.millis); 1 })", "pure(0)")) assertContains(panic("println($call.toString)", decls), "stack overflow")
    }

    /** The fiber blocks its thread for the run, and runs the clause meanwhile for the one that asks. */
    @Test
    fun `recursion without an end in a clause for somebody else`() {
        val decls = """
            effect Op { op(): Int }
            fun hide(f: () -> Int): Int = f()
            fun f(n: Int): Int / {Clock} = { Clock.sleep(0.millis); 1 + f(n + 1) }
            fun pure(n: Int): Int = 1 + pure(n + 1)
        """
        for (rt in listOf("Runtime.live", "Runtime.deterministic(1)")) for (call in listOf("pure(0)", "Runtime.live().run { f(0) }")) {
            val run = "hide({ var n = 0; handle $rt.run { par([1, 2]) { _ -> op() }.size } with Op { op() -> { n = n + 1; resume($call) } } })"
            assertContains(panic("println($run.toString)", decls), "stack overflow", message = "$rt $call")
        }
    }

    @Test
    fun `variables of every kind survive`() = assertEquals(
        "7 2.5 true text 3 [1, 2] 9223372036854775807 0.1 false 10",
        main(
            """
            val i = 3 + 4
            val d = 2.5
            val b = i > 3
            val s = "text"
            var v = 1
            var shared = 1
            val add = { n: Int -> shared = shared + n }
            Clock.sleep(1.millis)
            v = v + 1
            add(4)
            val big = 9223372036854775807
            val small = 0.1
            nap()
            v = v + 1
            add(5)
            val no = !b
            Clock.sleep(1.millis)
            println("${'$'}{i} ${'$'}{d} ${'$'}{b} ${'$'}{s} ${'$'}{v} ${'$'}{[1, 2]} ${'$'}{big} ${'$'}{small} ${'$'}{no} ${'$'}{shared}")
            """,
            "fun nap(): Unit / {Clock} = Clock.sleep(1.millis)",
        ),
    )

    @Test
    fun `operands are evaluated once and in order`() = assertEquals(
        "a b c d 1234 | e f 3.5 | g h true | i j k [1, 2, 3] | l m (4, 5) | n o P(6, 7) | p q 10 | r s false",
        main(
            """
            println(show4(w("a", 1), w("b", 2), w("c", 3), w("d", 4)) + " | " + (w("e", 1.5) + w("f", 2.0)).toString + " | " +
              (w("g", 1) < w("h", 2)).toString + " | " + [w("i", 1), w("j", 2), w("k", 3)].toString + " | " + (w("l", 4), w("m", 5)).toString + " | " +
              P(w("n", 6), w("o", 7)).toString + " | " + pick(w("p", { a: Int, b: Int -> a + b }))(3, w("q", 7)).toString + " | " +
              (w("r", true) && !w("s", true)).toString)
            """,
            """
            record P(x: Int, y: Int)
            fun pick(f) = f
            fun show4(a: Int, b: Int, c: Int, d: Int): String = "${'$'}{a}${'$'}{b}${'$'}{c}${'$'}{d}"
            fun w[A](name: String, x: A): A / {Clock, Console} = { println(name); Clock.sleep(1.millis); x }
            """,
        ).lines().let { l -> l.last().split(" | ").let { parts ->
            // What was printed on the way comes first: put each name before the part that it belongs to.
            val names = l.dropLast(1).toMutableList()
            listOf(4, 2, 2, 3, 2, 2, 2, 2).zip(parts).joinToString(" | ") { (n, p) -> (List(n) { names.removeAt(0) } + p).joinToString(" ") }
        } },
    )

    @Test
    fun `a failure after a wait gets to the handler from before it`() = assertEquals(
        "caught late\nno error 5\ncaught Timeout",
        main(
            """
            println(recover({ Clock.sleep(1.millis); inner() }) { e: String -> { Clock.sleep(1.millis); "caught " + e } })
            println(recover({ Clock.sleep(1.millis); "no error 5" }) { e: String -> e })
            println(recover({ mapFail({ Clock.sleep(1.millis); fail(1) }) { n: Int -> "Timeout" } }) { e: String -> "caught " + e })
            """,
            "fun inner(): String / {Clock, Fail[String]} = { Clock.sleep(1.millis); fail(\"late\") }",
        ),
    )

    @Test
    fun `finally runs when cancelled during a wait, and may wait itself`() = assertEquals(
        "waiting\ncleaning\nclean\nouter\ndone",
        main(
            """
            scope {
              val t = fork {
                try { try { println("waiting"); Clock.sleep(60.seconds); println("no") } finally { println("cleaning"); Clock.sleep(5.millis); println("clean") } }
                finally { println("outer") }
              }
              Clock.sleep(30.millis)
              cancel(t)
              joinOption(t)
              println("done")
            }
            """,
        ),
    )

    @Test
    fun `a million tail calls that receive`() = assertEquals(
        "500000500000",
        main(
            "val me = self()\nscope { fork { feed(me, 1000000) }; println(sum(1000000, 0).toString) }",
            """
            fun feed(to: Ref[Int], n: Int): Unit / {Actors} = if n > 0 { send(to, n); feed(to, n - 1) }
            fun sum(n: Int, acc: Int): Int / {Actor[Int]} = if n == 0 { acc } else { sum(n - 1, acc + receive()) }
            """,
        ),
    )

    @Test
    fun `tail calls between functions and of values take no stack, with waits and without`() = assertEquals(
        "true\ntrue\n100000\n100000\ndone",
        main(
            """
            println(even(200000).toString)
            println(evenNap(100000).toString)
            println(count(100000, 0, { () }).toString)
            println(count(100000, 0, { yield() }).toString)
            var left = 100000
            loopWhile({ yield(); left = left - 1; left > 0 })
            println("done")
            """,
            """
            fun even(n: Int): Boolean = if n == 0 { true } else { odd(n - 1) }
            fun odd(n: Int): Boolean = if n == 0 { false } else { even(n - 1) }
            fun evenNap(n: Int): Boolean / {Fiber} = { yield(); if n == 0 { true } else { oddNap(n - 1) } }
            fun oddNap(n: Int): Boolean / {Fiber} = { yield(); if n == 0 { false } else { evenNap(n - 1) } }
            fun count[e](n: Int, acc: Int, f: () -> Unit / e): Int / e = { f(); if n == 0 { acc } else { count(n - 1, acc + 1, f) } }
            fun loopWhile[e](f: () -> Boolean / e): Unit / e = if f() { loopWhile(f) }
            """,
        ),
    )

    @Test
    fun `functions that call others for each item wait in them`() = assertEquals(
        "[2, 4, 6]\n[2]\nSome(2)\n6\nx1x2x3",
        main(
            """
            val xs = [1, 2, 3]
            println(xs.map { x -> nap(x) * 2 }.toString)
            println(xs.filter { x -> nap(x) == 2 }.toString)
            println(xs.find { x -> nap(x) == 2 }.toString)
            println(xs.fold(0) { a, x -> a + nap(x) }.toString)
            println(xs.fold("") { a, x -> nap(a) + "x" + nap(x).toString })
            """,
            "fun nap[A](x: A): A / {Clock} = { Clock.sleep(1.millis); x }",
        ),
    )

    @Test
    fun `matches with waits in guards and arms`() = assertEquals(
        "neg\nzero\nbig 12\nsmall 3",
        main(
            "[-1, 0, 12, 3].forEach { n -> println(what(n)) }",
            """
            fun nap[A](x: A): A / {Clock} = { Clock.sleep(1.millis); x }
            fun what(n: Int): String / {Clock} = match nap(n) {
              0 -> nap("zero")
              x if nap(x) < 0 -> "neg"
              x if nap(x) > 10 && nap(true) || nap(false) -> nap("big ") + x.toString
              x -> "small " + nap(x).toString
            }
            """,
        ),
    )

    @Test
    fun `the depth of the stack goes down as often as it goes up`() {
        if (isNative) return // which has no class files to look at
        val module = Korvai.load(
            "test.krv",
            """
            fun nap(n: Int): Int / {Fiber} = { yield(); n }
            fun last(n: Int): Int / {Fiber} = nap(n)
            fun value[e](f: () -> Int / e): Int / e = 1 + f()
            fun main() = { val a = last(1) + nap(2); println((value({ last(a) }) + value({ 1 })).toString) }
            """,
        )
        var calls = 0
        for (m in inOrder(module, Korvai.prelude)) for (method in ClassFile.of().parse(m.compiled.bytes).methods()) {
            val code = method.code().orElse(null)?.filterIsInstance<Instruction>().orEmpty()
            val steps = code.windowed(3).filter { (_, _, i) -> i is FieldInstruction && i.opcode() == Opcode.PUTFIELD && i.name().stringValue() == "depth" }
                .map { ((it[0] as ConstantInstruction).constantValue() as Number).toInt() }
            assertEquals(0, steps.sum(), method.methodName().stringValue())
            calls += steps.count { it > 0 }
        }
        assertTrue(calls > 0)
    }

    @Test
    fun `long lists of what has waited`() = assertEquals(
        "300 45150",
        main(
            "val xs = [${(1..300).joinToString { "nap($it)" }}]\nprintln(\"\${xs.size} \${xs.fold(0) { a, x -> a + x }}\")",
            "fun nap(x: Int): Int / {Fiber} = { yield(); x }",
        ),
    )

    @Test
    fun `the interpreter needs no stack for long expressions`() {
        assumeTrue(INTERPRET, "the others keep what is not done yet on the stack, or in one method")
        val decls = "fun nap(x: Int): Int / {Fiber} = { yield(); x }"
        val n = 1000
        // The checker does need some for this one.
        assertEquals("200", main("println((${List(200) { "nap(1)" }.joinToString(" + ")}).toString)", decls))
        assertEquals("$n", main("println([${List(n) { "nap(1)" }.joinToString()}].size.toString)", decls))
        assertEquals("$n", main("var i = 0\n${"i = i + nap(1)\n".repeat(n)}println(i.toString)", decls))
        assertEquals("$n", main("println((match nap($n) { ${(0..n).joinToString("; ") { "x if x == $it -> nap(x)" }}; _ -> 0 }).toString)", decls))
    }

    @Test
    fun `the interpreter has all operations that compiled code calls`() = assertEquals(
        Korvai.prelude.effects.values.filter { it.tag.builtin }.flatMap { e -> e.ops.map { "${e.name}.${it.name}" } }.toSet(),
        Interpreter.OPERATIONS.keys,
    )
}

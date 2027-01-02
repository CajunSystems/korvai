package korvai

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag

/** The effect `Mutation`: functions that use a `var` from outside. */
class MutationTest : KorvaiTest() {
    private fun ok(source: String) {
        Korvai.load("test.krv", source)
    }

    private fun wrong(source: String) = errors(source).single()

    @Test
    fun `a var that stays inside is in no row`() {
        ok("fun sum(xs: List[Int]): Int = { var n = 0; xs.forEach { x -> n = n + x }; n }")
        ok("fun f(): Int = { var n = 0; val add = { k: Int -> n = n + k }; add(1); [1].forEach { _ -> [2].forEach(add) }; n }")
        ok("fun f(): Int = { var g = ({ 1 }); var n = 0; g = ({ n = n + 1; n }); g() }")
        ok("fun f(): (() -> Int) = { var n = 0; [1, 2].forEach { x -> n = n + x }; val m = n; ({ m }) }")
        // A handler with state, and one that goes on in a function of its own.
        ok(
            "effect St { get(): Int; put(n: Int): Unit }\n" +
                "fun st[A, e](body: () -> A / {St | e}): A / e = { var s = 0; handle body() with St { get() -> resume(s); put(n) -> { s = n; resume(()) } } }\n" +
                "fun two(): Int = st { put(1); { var k = 0; st { k = get() + 1 }; put(get() + k) }; get() }",
        )
        ok("effect Add { add(): Int }\nfun f(): Int / {Fiber} = { var n = 0; handle { add() } with Add { add() -> { n = n + 1; scope { val t = fork { resume(1) }; join(t) } } } }")
    }

    @Test
    fun `a function that uses a var from outside says so`() {
        val counter = "fun counter(): ((Int) -> Int / {Mutation}) = { var n = 0; { x -> { n = n + x; n } } }\n"
        assertEquals("1 3", main("val add = counter(); println(\"${'$'}{add(1)} ${'$'}{add(2)}\")", counter))
        // Also if it only reads it, and where nothing says what the type is.
        assertContains(wrong("fun f(): (() -> Int) = { var n = 0; n = 1; ({ n }) }"), "using the var 'n' from outside performs Mutation, but the function passed here must be pure")
        assertContains(wrong("fun counter() = { var n = 0; ({ n = n + 1; n }) }\nfun f(): Int = counter()()"), "performs Mutation, but 'f' must be pure")
        assertContains(wrong("fun two() = { var n = 0; [(1, { n = n + 1 })] }\nfun f(): Unit = two().forEach { p -> { val (_, g) = p; g() } }"), "performs Mutation, but 'f' must be pure")
        ok(counter + "fun three(): Int / {Mutation} = { val add = counter(); add(1); add(2) }")
        ok(counter + "val shared = counter()\nfun hit(): Int / {Mutation} = shared(1)\ntest \"t\" { hit() }")
        ok(counter + "val e: Entry[Int, Int] = entry { n -> val add = counter(); add(receive()) }")
    }

    @Test
    fun `a type that has Mutation takes any of them`() {
        val box = "record Box(fs: List[() -> Int / {Mutation}])\n"
        assertEquals("1\n5", main("var n = 0; val fs = [({ n = n + 1; n }), ({ 5 })]; Box(fs).fs.forEach { f -> println(f().toString) }", box))
        ok("record Button[e](run: () -> Unit / e)\nfun f(): Int = { var n = 0; val b = Button({ n = n + 1 }); val run = b.run; run(); n }")
        assertContains(wrong("record Box(fs: List[() -> Int])\nfun f() = { var n = 0; val fs = [({ n = n + 1; n })]; Box(fs) }"), "expected List[() -> Int] but found List[() -> Int / {Mutation}]")
    }

    @Test
    fun `there is one error for each function and var`() {
        assertEquals(1, errors("fun ap(f: () -> Unit): Unit = f()\nfun f() = { var n = 0; ap { n = n + 1; n = n * 2 } }").size)
        assertEquals(3, errors("fun ap(f: () -> Unit): Unit = f()\nfun f() = { var n = 0; var m = 0; ap { n = n + m }; ap { n = 2 } }").size)
        fun fix(source: String) = assertFailsWith<CompileErrors> { Korvai.load("test.krv", source) }.errors.single().fix
        assertEquals("write the type that it goes to with / {Mutation}", fix("record Box(f: () -> Unit)\nfun f() = { var n = 0; Box({ n = 1 }) }"))
        // Its own var is no Mutation that it allows.
        assertContains(
            wrong("record Box(run: () -> Int / {Mutation})\nfun f(): Int = { var n = 0; val b = Box({ n = n + 1; n }); (b.run)() }"),
            "performs Mutation, but 'f' must be pure",
        )
        assertEquals("add Mutation to the row of 'f', or write / _", fix("fun f(g: () -> Int / {Mutation}): Int = g()"))
    }

    @Test
    fun `that a var gets to another fiber is said first`() {
        val source = "record Box(f: () -> Unit)\nfun main() = { var n = 0; val b = Box({ n = n + 1 }); val g = b.f; scope { fork(g); () } }"
        assertContains(wrong(source), "var 'n' cannot be shared with another fiber or actor")
        assertContains(Korvai.whyVar("test.krv", source, "n").single(), "hands it to another fiber or actor")
    }

    @Test
    fun `a function cannot get out of the block of its var unnoticed`() {
        val out = "gets out of the block of 'n', to where its type does not have Mutation"
        assertContains(wrong("fun f() = { var g = ({ 1 }); if 1 > 0 { var n = 0; g = ({ n = n + 1; n }) }; g }"), out)
        assertContains(wrong("fun f() = recover({ var n = 0; fail(({ n = n + 1; n })) }) { g -> g }"), out)
        assertContains(wrong("effect Cell[A] { get(): A }\nfun f() = handle { get()() + 1 } with Cell { get() -> { var n = 0; resume({ n = n + 1; n }) } }"), out)
        assertContains(wrong("fun even(k, g) = if k == 0 { g() } else { odd(k - 1, g) }\nfun odd(k, g) = { var n = 0; even(k - 1, { n = n + 1; g() + n }) }"), out)
        // Through the row of a function, and through a val whose type is found together with that of the function.
        assertContains(wrong("fun f() = { var n = 0; fail(({ n = n + 1; n })) }"), out)
        assertContains(errors("fun f() = { var n = 0; keep({ n = n + 1; n })(); () }\nval keep = { var g = ({ 1 }); if 1 > 2 { f() }; { h -> { g = h; g } } }").joinToString("\n"), out)
        // What the fix says helps.
        ok("fun f() = recover({ var n = 0; val g: () -> Int / {Mutation} = ({ n = n + 1; n }); fail(g) }) { g -> g }")
        ok("fun f() = { var g: () -> Int / {Mutation} = ({ 1 }); if 1 > 0 { var n = 0; g = ({ n = n + 1; n }) }; g }")
    }

    @Test
    fun `deny and why know it`() {
        val source = "fun counter() = { var n = 0; ({ n = n + 1; n }) }\nfun main() = { val add = counter(); add(); () }"
        val e = assertFailsWith<CompileErrors> { Korvai.load("test.krv", source, setOf("Mutation")) }.errors.single()
        assertContains(e.msg, "add performs Mutation, which is denied")
        Korvai.load("test.krv", "fun main() = { var n = 0; [1].forEach { x -> n = n + x }; println(n.toString) }", setOf("Mutation"))
        assertEquals(
            "'main' performs Mutation:\n  test.krv:2:37: 'main' calls add\n  test.krv:1:33: the function uses the var 'n' from outside",
            Korvai.why("test.krv", source, "Mutation").single(),
        )
        val inside = "fun main() = { var n = 0; [1].forEach { x -> n = n + x } }"
        assertEquals("nothing performs Mutation, or the program handles it", Korvai.why("test.krv", inside, "Mutation").single())
    }

    /**
     * Makes functions in many ways. If the checker says that one is pure, it has to give the same each time, and a `tick` that nothing
     * handles would end the run. No error can be about `Cell`, as each program handles that.
     */
    @Test @Tag(RANDOM)
    fun `random functions without Mutation always give the same`() {
        var pure = 0
        var not = 0
        forSeeds(600) { seed ->
            val source = RandomFunctions(Random(seed)).program()
            val module = try {
                Korvai.load("test.krv", source)
            } catch (e: CompileErrors) {
                assertTrue(e.errors.all { it.mutation || "Tick" in it.msg }, "seed $seed: $e\n\n$source")
                not++
                return@forSeeds
            }
            pure++
            val out = ByteArrayOutputStream().also { program(module, Host(PrintStream(it))).runMain() }
            val (a, b) = out.toString().trim().split(" ")
            assertEquals(a, b, "seed $seed\n\n$source")
        }
        assertTrue(SECONDS != null || pure > 50 && not > 50, "$pure pure and $not not")
    }
}

/** Makes programs that have a function of type `() -> Int`, made in a random way from others and from `var`s. */
private class RandomFunctions(private val random: Random) {
    private var names = 0

    /** What is in view: `var`s with a number, `var`s with a function, and all that is a function. */
    private class View(val numbers: List<String>, val vars: List<String>, val functions: List<String>)

    fun program() = """
        record Box[e](f: () -> Int / e)
        effect Cell[A] { get(): A; put(a: A): Unit }
        effect Tick { tick(): Int }
        fun id[A](a: A): A = a
        fun once[A, e](f: () -> A / e): A / e = f()
        fun wrap[e](f: () -> Int / e): (() -> Int / e) = ({ f() + 1 })
        fun hold(f) = { val g = ({ f() }); g }
        fun each(f, g) = { var h = f; h = g; h }
        fun main() = {
          var v0 = 0
          val g0 = ({ v0 = v0 + 1; v0 })
          val f: () -> Int = ${function(1 + random.nextInt(4), View(listOf("v0"), emptyList(), listOf("g0")))}
          val a = f()
          g0()
          f()
          val b = f()
          println("${'$'}{a} ${'$'}{b}")
        }
    """.trimIndent()

    private fun name(c: Char) = "$c${++names}"

    private fun function(depth: Int, v: View): String {
        fun f(view: View = v) = function(depth - 1, view)
        if (depth == 0 || random.nextInt(8) == 0) return when (random.nextInt(9)) {
            in 0..3 -> v.numbers.last().let { "({ $it = $it + 1; $it })" }
            4 -> "({ ${v.numbers.random(random)} })"
            5 -> v.functions.random(random)
            6 -> "({ tick() })"
            else -> "({ ${random.nextInt(9)} })"
        }
        return when (random.nextInt(20)) {
            0 -> "id(${f()})"
            1 -> "wrap(${f()})"
            2 -> "hold(${f()})"
            3 -> "each(${f()}, ${f()})"
            4 -> "(if ${v.numbers.random(random)} > 0 { ${f()} } else { ${f()} })"
            5 -> "(match [${f()}, ${f()}].first { Some(x) -> x; None -> ({ 0 }) })"
            6 -> "(match Box(${f()}) { Box(x) -> x })"
            7 -> name('t').let { "({ val $it = ${f()}; $it() + $it() })" }
            // Calls it now, and keeps only what it gives.
            8 -> name('t').let { "once { val $it = (${f()})(); ({ $it }) }" }
            9 -> name('v').let { "once { var $it = ${random.nextInt(9)}; ${f(View(v.numbers + it, v.vars, v.functions))} }" }
            // A function with a var of its own, which each call makes anew.
            10 -> name('v').let { n -> name('t').let { t -> "({ var $n = 0; val $t = ${f(View(v.numbers + n, v.vars, v.functions))}; $t() + $t() })" } }
            11 -> name('h').let { "once { var $it = ${f()}; $it = ${f(View(v.numbers, v.vars + it, v.functions))}; ${f(View(v.numbers, v.vars + it, v.functions + it))} }" }
            12 -> if (v.vars.isEmpty()) f() else name('v').let { "once { if 1 > 0 { var $it = 0; ${v.vars.random(random)} = ${f(View(v.numbers + it, v.vars, v.functions))} }; ${f()} }" }
            13 -> name('v').let { "recover({ var $it = 0; if ${v.numbers.random(random)} > 0 { ${f()} } else { fail(${f(View(v.numbers + it, v.vars, v.functions))}) } }) { x -> x }" }
            14 -> name('v').let { "once { handle { get() } with Cell { get() -> { var $it = 0; resume(${f(View(v.numbers + it, v.vars, v.functions))}) }; put(_) -> resume(()) } }" }
            15 -> name('c').let { "once { var $it = ${f()}; handle { put(${f()}); get() } with Cell { get() -> resume($it); put(x) -> { $it = x; resume(()) } } }" }
            16 -> "({ handle { (${f()})() + tick() } with Tick { tick() -> resume(1) } })"
            17 -> name('t').let { "once { val $it = handle { (${f()})() } with Tick { tick() -> resume(1) }; ({ $it }) }" }
            // Calls what is in a variable before something else gets there.
            18 -> name('h').let { h -> name('t').let { t -> "once { var $h = ${f()}; val $t = handle { $h() + tick() } with Tick { tick() -> resume(1) }; $h = ${f()}; if $t > 3 { $h } else { ({ $t }) } }" } }
            else -> name('t').let { "once { val $it = ${f()}; ${f(View(v.numbers, v.vars, v.functions + it))} }" }
        }
    }
}

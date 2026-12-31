package korvai

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/** Random functions that fail in several ways, for which a model knows the set of errors. The checker has to find the same one, whatever the order of the lines. */
class ErrorSetsTest {
    private val prefix = buildString {
        for (i in 0 until TYPES) append("type E$i = C$i | D$i(n: Int)\nfun f$i(): Int / {Fail[E$i]} = fail(C$i)\n")
        append("fun apply[e](g: () -> Int / e): Int / e = g()\n")
        append("fun given[A, e](g: (A) -> Int / e, x: A): Int / e = g(x)\n")
        append("fun swapped[E, e](h: (E) -> Int / e, g: () -> Int / {Fail[E] | e}): Int / e = recover(g, h)\n")
    }

    /** An expression of the type `Int`, and what it can fail with. */
    private class Code(val text: String, val errors: Set<Int>)

    private class Programs(val r: Random, val functions: List<Set<Int>>, val recursive: Boolean = false) {
        fun part(depth: Int): Code = when (r.nextInt(if (depth == 0) 4 else 16)) {
            0 -> Code("1", emptySet())
            1, 2 -> r.nextInt(TYPES).let { Code("f$it()", setOf(it)) }
            3 -> if (functions.isEmpty()) part(depth) else functions.indices.random(r).let { Code("p$it()", functions[it]) }
            4, 5 -> body(depth).let { b -> Code("apply({ ${b.text} })", b.errors) }
            6 -> body(depth).let { b -> Code("apply({ val g = ({ ${b.text} }); g() + g() })", b.errors) }
            7, 8, 9 -> recover(depth, "recover")
            10 -> recover(depth, "mapFail")
            11 -> r.nextInt(TYPES).let { Code(if (r.nextBoolean()) "given({ x -> fail(x) }, C$it)" else "given(x = C$it, g = { x -> fail(x) })", setOf(it)) }
            12 -> { val a = body(depth - 1); val b = body(depth - 1); Code("race([{ ${a.text} }, { ${b.text} }])", a.errors + b.errors) }
            13 -> { val a = body(depth - 1); val b = body(depth - 1); Code("(if ${if (r.nextBoolean()) "1 < 2" else "2 < 1"} { ${a.text} } else { ${b.text} })", a.errors + b.errors) }
            14 -> { val a = part(depth - 1); val b = part(depth - 1); Code("(${a.text} + ${b.text})", a.errors + b.errors) }
            else -> swapped(depth)
        }

        fun body(depth: Int): Code {
            val parts = List(r.nextInt(1, 4)) { part(maxOf(depth - 1, 0)) }
            return Code(parts.joinToString("; ") { it.text }, parts.flatMapTo(HashSet()) { it.errors })
        }

        /** With cases for some of the types, or for all. */
        private fun recover(depth: Int, by: String): Code {
            val b = body(depth)
            if (b.errors.isEmpty()) return b.let { Code("apply({ ${it.text} })", it.errors) }
            val all = by != "recover" || r.nextInt(3) == 0
            val rest = !all && r.nextInt(3) == 0
            val taken = b.errors.shuffled(r).let { if (all) it else it.take(r.nextInt(1, it.size + 1)) }
            var out = if (all || rest) emptySet() else b.errors - taken.toSet()
            val cases = taken.map { t ->
                if (by == "mapFail") return@map "x: E$t -> C0"
                val c = if (r.nextInt(3) == 0) part(0) else Code("2", emptySet())
                out = out + c.errors
                "x: E$t -> ${c.text}"
            } + if (rest) listOf("_ -> 3") else emptyList()
            // One type can also have a name without a type.
            val text = if (b.errors.size == 1 && by == "recover" && r.nextBoolean()) "{ x -> match x { C${taken[0]} -> ${cases[0].substringAfter("-> ")}; D${taken[0]}(n) -> n } }" else cases.joinToString("\n", "{ ", " }")
            return Code("$by({ ${b.text} }) $text", if (by == "mapFail") setOf(0) else out)
        }

        /** The function that takes the errors comes first. */
        private fun swapped(depth: Int): Code {
            val b = body(depth)
            if (b.errors.isEmpty()) return b.let { Code("apply({ ${it.text} })", it.errors) }
            return Code("swapped({ ${b.errors.shuffled(r).joinToString("\n") { "x: E$it -> 1" }} }) { ${b.text} }", emptySet())
        }
    }

    private fun row(errors: Set<Int>, r: Random) = if (errors.isEmpty()) " / {Fiber}" else errors.shuffled(r).joinToString(" | ", " / {Fiber, Fail[", "]}") { "E$it" }

    private fun mistakes(source: String) = try {
        Korvai.load("test.krv", source)
        emptyList()
    } catch (e: CompileErrors) {
        e.errors.map { "${it.pos}: ${it.msg}" }
    }

    @Test
    fun `the checker finds the set of errors that a program can fail with`() {
        val first = Integer.getInteger("korvai.first", 0)
        val sizes = IntArray(TYPES + 1)
        for (seed in first until first + Integer.getInteger("korvai.programs", 300)) {
            val r = Random(seed)
            val functions = ArrayList<Set<Int>>()
            val lines = ArrayList<String>()
            repeat(r.nextInt(1, 5)) { i ->
                val b = Programs(r, functions.toList()).body(r.nextInt(1, 4))
                lines += "fun p$i() = { ${b.text} }"
                functions += b.errors
                sizes[b.errors.size]++
            }
            // Written down it is the same, and with one less it is not.
            val written = functions.mapIndexed { i, e -> "fun q$i(): Int${row(e, r)} = p$i()" }
            val source = prefix + (lines + written).shuffled(r).joinToString("\n") + "\nfun main() = ()\n"
            assertEquals(emptyList(), mistakes(source), "seed $seed\n$source")
            val i = functions.indices.filter { functions[it].isNotEmpty() }.randomOrNull(r) ?: continue
            val less = source.replace(written[i], "fun q$i(): Int${row(functions[i] - functions[i].random(r), r)} = p$i()")
            if (mistakes(less).size != 1) fail("seed $seed: ${mistakes(less)}\n$less")
        }
        println("sizes of the sets: ${sizes.toList()}")
    }

    // ---- Functions that call each other ----

    private sealed interface Part
    private class Leaf(val error: Int) : Part
    private class ToFunction(val index: Int) : Part
    private class Around(val parts: List<Part>, val taken: Int?) : Part

    private fun parts(r: Random, depth: Int, functions: Int): List<Part> = List(r.nextInt(1, 4)) {
        when (r.nextInt(if (depth == 0) 3 else 6)) {
            0, 1 -> Leaf(r.nextInt(TYPES))
            2 -> ToFunction(r.nextInt(functions))
            3 -> Around(parts(r, depth - 1, functions), null)
            else -> r.nextInt(TYPES).let { t -> Around(parts(r, depth - 1, functions) + Leaf(t), t) }
        }
    }

    private fun errors(ps: List<Part>, known: List<Set<Int>>): Set<Int> = ps.flatMapTo(HashSet()) { p ->
        when (p) {
            is Leaf -> setOf(p.error)
            is ToFunction -> known[p.index]
            is Around -> errors(p.parts, known) - setOfNotNull(p.taken)
        }
    }

    private fun calls(ps: List<Part>): Set<Int> = ps.flatMapTo(HashSet()) { p ->
        when (p) {
            is Leaf -> emptySet()
            is ToFunction -> setOf(p.index)
            is Around -> calls(p.parts)
        }
    }

    private fun text(ps: List<Part>, r: Random): String = ps.shuffled(r).joinToString("; ") { p ->
        when (p) {
            is Leaf -> "f${p.error}()"
            is ToFunction -> "p${p.index}()"
            is Around -> if (p.taken == null) "apply({ ${text(p.parts, r)} })" else "recover({ ${text(p.parts, r)} }) { x: E${p.taken} -> 1 }"
        }
    }

    @Test
    fun `functions that call each other are the same in any order`() {
        val first = Integer.getInteger("korvai.first", 0)
        val verdicts = IntArray(2)
        for (seed in first until first + Integer.getInteger("korvai.programs", 300)) {
            val r = Random(seed)
            val n = r.nextInt(1, 5)
            val functions = List(n) { parts(r, 2, n) }
            var known = List(n) { emptySet<Int>() }
            repeat(n * TYPES) { known = functions.map { errors(it, known) } }
            // Which functions each one gets to.
            val to = List(n) { calls(functions[it]).toMutableSet() }
            repeat(n) { for (a in to) a += a.flatMap { to[it] } }
            val inCircle = functions.indices.any { i -> handledCalls(functions[i], false).any { it == i || i in to[it] } }
            verdicts[if (inCircle) 1 else 0]++
            repeat(4) {
                val lines = functions.mapIndexed { i, f -> "fun p$i() = { ${text(f, r)} }" } + if (inCircle) emptyList() else known.mapIndexed { i, e -> "fun q$i(): Int${row(e, r)} = p$i()" }
                val source = prefix + lines.shuffled(r).joinToString("\n") + "\nfun main() = ()\n"
                val found = mistakes(source)
                if (if (inCircle) found.none { "as it calls this function in turn" in it } else found.isNotEmpty()) fail("seed $seed: $found\n$source")
            }
        }
        println("sizes of the sets: accepted and not ${verdicts.toList()}")
    }

    private fun handledCalls(ps: List<Part>, handled: Boolean): Set<Int> = ps.flatMapTo(HashSet()) { p ->
        when (p) {
            is Leaf -> emptySet()
            is ToFunction -> if (handled) setOf(p.index) else emptySet()
            is Around -> handledCalls(p.parts, handled || p.taken != null)
        }
    }

    private companion object { const val TYPES = 5 }
}

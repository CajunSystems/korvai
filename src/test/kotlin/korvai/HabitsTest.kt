package korvai

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Errors for what people and agents write out of habit from other languages. `site/check.py` tries all of those that the guide for agents has. */
class HabitsTest : KorvaiTest() {
    private fun first(src: String) = assertFailsWith<CompileErrors>(src) { Korvai.load("test.krv", src) }.errors.first()

    private fun inMain(line: String) = first("fun main() = {\n  val xs = [1, 2]\n  val i = 0\n  val m = emptyMap().put(\"a\", 1)\n  $line\n  ()\n}")

    @Test
    fun `an index is not taken for a type`() {
        for ((code, fix) in listOf(
            "xs[0]" to "write xs.get(0), which is an Option",
            "xs[i]" to "write xs.get(i), which is an Option",
            "xs[i + 1]" to "write xs.get(i + 1), which is an Option",
            "xs[(i + 1)]" to "write xs.get((i + 1)), which is an Option",
            "xs[{ 1 }]" to "write xs.get({ 1 }), which is an Option",
            "m[Key(1)]" to "write m.get(Key(1)), which is an Option",
            "m[Key(1), Key(2)]" to "write m.get(i), which is an Option",
            "xs[1, 2]" to "write xs.get(i), which is an Option",
            "xs[max(1, 2)]" to "write xs.get(max(1, 2)), which is an Option",
            "xs[Int.max]" to "write xs.get(Int.max), which is an Option",
            "xs[-1]" to "write xs.get(-1), which is an Option",
            "m[\"a\"]" to "write m.get(\"a\"), which is an Option",
            "xs.reverse[i]" to "write .get(i) in place of [i], which is an Option",
            "xs[[1, 2].size - 1]" to "write xs.get([1, 2].size - 1), which is an Option",
            "[1, 2][i]" to "write .get(i) in place of [i], which is an Option",
        )) {
            val e = inMain("val v = $code")
            assertEquals("[ ] after a value is for types, and not for an item of a list or map" to fix, e.msg to e.fix, code)
        }
        // In a text, and as the result of a function, where the whole list was the answer.
        assertEquals("write xs.get(i), which is an Option", inMain("println(\"\${xs[i]}\")").fix)
        assertEquals("write xs.get(i), which is an Option", first("fun at(xs: List[Int], i: Int): List[Int] = xs[i]\nfun main() = ()").fix)
    }

    @Test
    fun `a program that is not finished is an error and no crash`() {
        for (line in listOf("val v = xs[i + 1]", "val v = xs[[1, 2].size]", "val v = xs[Int.max]", "val v = xs[(i + 1)]", "val v = m[Key(1)]", "println(\"\${xs[0]}\")", "for (x in xs) { () }", "fn(x) x", "match xs { [x, ...r] -> 1 }", "val v: List<Int> = (1, 2).0", "xs += 1")) {
            val src = "fun main() = {\n  $line"
            for (n in 1..src.length) assertFailsWith<CompileErrors>(src.take(n)) { Korvai.load("test.krv", src.take(n)) }
        }
    }

    @Test
    fun `a value takes no types`() {
        assertEquals("'xs' is a value, so it takes no types", inMain("val v = xs[Int]").msg)
        assertEquals("for an item of a list or map, write m.get(Key), which is an Option", inMain("val v = m[Key]").fix)
        // Here the types of a call are wrong.
        assertEquals("write types in square brackets, as in List[Int]", inMain("val v = id[List<Int>](xs)").fix)
        assertEquals("'top' is a value, so it takes no types", first("val top = 1\nfun main() = println(\"\${top[Int]}\")").msg)
        assertEquals("'n' is a field, so it takes no types", first("record R(n: Int)\nfun main() = println(\"\${R(1).n[Int]}\")").msg)
        assertEquals("None [] 1", main("println(\"\${none[Int]()} \${empty[(Int, String)]()} \${same[{ x: Int }]}\")".replace("same[{ x: Int }]", "same[Int](1)"), "fun none[A](): Option[A] = None\nfun empty[A](): List[A] = []\nfun same[A](a: A): A = a"))
    }

    @Test
    fun `each has a fix`() {
        for ((line, fix) in listOf(
            "return 1" to Habits.RETURN,
            "for x in xs { () }" to Habits.VALUES["for"],
            "for (x in xs) { () }" to Habits.VALUES["for"],
            "while i < 1 { () }" to Habits.VALUES["while"],
            "while (i < 1) { () }" to Habits.VALUES["while"],
            "val v: Option[Int] = null" to Habits.VALUES["null"],
            "val f = fn(x) x" to Habits.VALUES["fn"],
            "throw(1)" to Habits.VALUES["throw"],
            "i += 1" to "write n = n + ...",
            "xs.first = 1" to Habits.CHANGE,
            "val v = { m with x = 1 }" to Habits.CHANGE,
            "val v = [0, ...xs]" to Habits.SPREAD,
            "xs.map((x) => x)" to Habits.ARROW,
            "xs.map { x => x }" to Habits.ARROW,
            "match i { 0 => 1; _ => 2 }" to Habits.ARROW,
            "match xs { x :: r -> 1; _ -> 2 }" to Habits.REST,
            "match xs { [x, *r] -> 1; _ -> 2 }" to Habits.REST,
            "match xs { [x, ...r] -> 1; _ -> 2 }" to Habits.REST,
            "val v = xs + xs" to "write xs.concat(ys), or xs.prepend(x) for one item",
            "val v = xs.sortByDescending { x -> x }" to Habits.METHODS.getValue("sortedBy").second,
            "val v = xs.first.getOrElse(0)" to Habits.METHODS.getValue("getOrElse").second,
            "val v = xs.sorted" to "write sort",
            "val v = xs.length" to "write size",
            "val v = (1, 2)._1" to Habits.TUPLE,
            "val v = (1, 2).0" to Habits.TUPLE,
            "val v = i + 1.5" to "write .toDouble after the Int",
            "val v = 1.second / 2.seconds" to "for a number, divide d1.toMillis by d2.toMillis",
            "println(i)" to "write it in quotes, as in \"\${n}\"",
            "val v: List<Int> = xs" to "write types in square brackets, as in List[Int]",
            "val v: Int? = 1" to Habits.symbol('?'),
            "val v = 'a'" to Habits.symbol('\''),
            "/* a */" to Habits.BLOCK_COMMENT,
            "try { 1 } catch { 2 }" to "write recover({ ... }) { err -> ... }",
        )) assertEquals(fix, inMain(line).fix, "$line: ${inMain(line).msg}")
        for ((decl, fix) in listOf("class C" to "class", "let x = 1" to "let", "def f() = 1" to "def")) assertEquals(Habits.DECLARATIONS.getValue(fix), first(decl).fix)
        assertEquals("write = before the body", first("fun f(x: Int): Int { x }").fix)
    }

    @Test
    fun `a program can use these names itself`() {
        assertEquals(
            "3 2 1 4 6",
            main(
                "val data = 1\nval null = 4\nprintln(\"\${fn(2)} \${while(1, 1)} \${data} \${null} \${R(6).length}\")",
                "fun fn(n: Int): Int = n + 1\nfun while(a: Int, b: Int): Int = a + b\nrecord R(length: Int)",
            ),
        )
        // Without a method to write in its place, there is no fix.
        assertTrue(inMain("val v = i.getOrElse(0)").fix == null)
    }
}

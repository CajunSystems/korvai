package korvai

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import org.junit.jupiter.api.Tag

/** Random functions that fail in several ways, for which a model knows the set of errors. The checker has to find the same one, whatever the order of the lines. */
class ErrorSetsTest {
    private val prefix = buildString {
        for (i in 0 until 3) append("type E$i = C$i | D$i(n: Int)\nfun f$i(): Int / {Fail[E$i]} = fail(C$i)\nfun c$i(): E$i = C$i\n")
        for (i in 3 until TYPES) append("${if (i == 5) "" else "record R$i(n: Int) where n > $i\n"}fun f$i() = \"1\".parseJson[${of(i)}].toString.size\nfun c$i(): ${name(i)} = Invalid([])\nfun use$i(r: ${of(i)}): Int = 1\n")
        append("fun no(): Nothing = no()\nfun f0OrNot(n: Int): Int = n\n")
        append("fun apply[e](g: () -> Int / e): Int / e = g()\n")
        append("fun given[A, e](g: (A) -> Int / e, x: A): Int / e = g(x)\n")
        append("fun swapped[E, e](h: (E) -> Int / e, g: () -> Int / {Fail[E] | e}): Int / e = recover(g, h)\n")
    }

    /** An expression of the type `Int`, and what it can fail with. */
    private class Code(val text: String, val errors: Set<Int>)

    private class Programs(val r: Random, val functions: List<Set<Int>>, val recursive: Boolean = false) {
        fun part(depth: Int): Code = when (r.nextInt(if (depth == 0) 4 else 19)) {
            0 -> Code("1", emptySet())
            1, 2 -> r.nextInt(TYPES).let { Code("f$it()", setOf(it)) }
            3 -> if (functions.isEmpty()) part(depth) else functions.indices.random(r).let { Code("p$it()", functions[it]) }
            4, 5 -> body(depth).let { b -> Code("apply({ ${b.text} })", b.errors) }
            6 -> body(depth).let { b -> Code("apply({ val g = ({ ${b.text} }); g() + g() })", b.errors) }
            7, 8, 9 -> recover(depth, "recover")
            10 -> recover(depth, "mapFail")
            11 -> r.nextInt(TYPES).let { Code(if (r.nextBoolean()) "given({ x -> fail(x) }, c$it())" else "given(x = c$it(), g = { x -> fail(x) })", setOf(it)) }
            12 -> { val a = body(depth - 1); val b = body(depth - 1); Code("race([{ ${a.text} }, { ${b.text} }])", a.errors + b.errors) }
            13 -> { val a = body(depth - 1); val b = body(depth - 1); Code("(if ${if (r.nextBoolean()) "1 < 2" else "2 < 1"} { ${a.text} } else { ${b.text} })", a.errors + b.errors) }
            14 -> { val a = part(depth - 1); val b = part(depth - 1); Code("(${a.text} + ${b.text})", a.errors + b.errors) }
            15 -> swapped(depth)
            16 -> any(depth)
            // What was to be read is only known after the cases.
            17 -> r.nextInt(3, TYPES).let { t -> body(depth).let { b -> Code("apply({ val l = recover({ ${b.text}; \"1\".parseJson }) { x: ${name(t)} -> no() }; f0(); use$t(l) })", b.errors - t + 0) } }
            else -> swapped(depth)
        }

        /** With one case for whatever is invalid. */
        private fun any(depth: Int): Code {
            val b = body(depth).let { b -> if (b.errors.any { it >= 3 }) b else r.nextInt(3, TYPES).let { t -> Code("${b.text}; f$t()", b.errors + t) } }
            val (all, others) = b.errors.partition { it >= 3 }
            val first = all.shuffled(r).take(r.nextInt(all.size))
            val cases = (first.map { "x: ${name(it)} -> 1" } + "x: Invalid[Any] -> 2").joinToString("\n", "{ ", " }")
            return Code("recover({ ${b.text} }) $cases", others.toSet())
        }

        fun body(depth: Int): Code {
            val parts = List(r.nextInt(1, 4)) { part(maxOf(depth - 1, 0)) }
            // The type that is read is only known at the end.
            if (r.nextInt(4) == 0) r.nextInt(3, TYPES).let { t -> return Code("val l = \"1\".parseJson; ${parts.joinToString("; ") { it.text }}; use$t(l)", parts.flatMapTo(HashSet()) { it.errors } + t) }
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
                if (by == "mapFail") return@map "x: ${name(t)} -> C0"
                val c = if (r.nextInt(3) == 0) part(0) else Code("2", emptySet())
                out = out + c.errors
                "x: ${name(t)} -> ${c.text}"
            } + if (rest) listOf("_ -> 3") else emptyList()
            // One type can also have a name without a type.
            val text = if (b.errors.size == 1 && by == "recover" && taken[0] < 3 && r.nextBoolean()) "{ x -> match x { C${taken[0]} -> ${cases[0].substringAfter("-> ")}; D${taken[0]}(n) -> n } }" else cases.joinToString("\n", "{ ", " }")
            return Code("$by({ ${b.text} }) $text", if (by == "mapFail") setOf(0) else out)
        }

        /** The function that takes the errors comes first. */
        private fun swapped(depth: Int): Code {
            val b = body(depth)
            if (b.errors.isEmpty()) return b.let { Code("apply({ ${it.text} })", it.errors) }
            return Code("swapped({ ${b.errors.shuffled(r).joinToString("\n") { "x: ${name(it)} -> 1" }} }) { ${b.text} }", emptySet())
        }
    }

    private fun row(errors: Set<Int>, r: Random) = if (errors.isEmpty()) " / {Fiber}" else errors.shuffled(r).joinToString(" | ", " / {Fiber, Fail[", "]}") { name(it) }

    private fun mistakes(source: String) = try {
        Korvai.load("test.krv", source)
        emptyList()
    } catch (e: CompileErrors) {
        e.errors.map { "${it.pos}: ${it.msg}" }
    }

    @Test @Tag(RANDOM)
    fun `the checker finds the set of errors that a program can fail with`() {
        val sizes = IntArray(TYPES + 1)
        forSeeds(300) { seed ->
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
            val i = functions.indices.filter { functions[it].isNotEmpty() }.randomOrNull(r) ?: return@forSeeds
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
        when (r.nextInt(if (depth == 0) 3 else 8)) {
            0, 1 -> Leaf(r.nextInt(TYPES))
            2 -> ToFunction(r.nextInt(functions))
            3 -> Around(parts(r, depth - 1, functions), null)
            4 -> Around(parts(r, depth - 1, functions) + Leaf(0), ALL)
            5 -> parts(r, depth - 1, functions).let { ps -> Around(ps + if (r.nextBoolean()) listOf(Leaf(1)) else emptyList(), ONLY).takeIf { a -> a.parts.any { it is Leaf } } ?: Around(ps + Leaf(2), ONLY) }
            else -> r.nextInt(TYPES).let { t -> Around(parts(r, depth - 1, functions) + Leaf(t), t) }
        }
    }

    private fun errors(ps: List<Part>, known: List<Set<Int>>): Set<Int> = ps.flatMapTo(HashSet()) { p ->
        when (p) {
            is Leaf -> setOf(p.error)
            is ToFunction -> known[p.index]
            is Around -> errors(p.parts, known) .let { if (p.taken == ALL || p.taken == ONLY) emptySet() else it - setOfNotNull(p.taken) }
        }
    }

    private fun text(ps: List<Part>, r: Random): String = ps.shuffled(r).joinToString("; ") { p ->
        when (p) {
            is Leaf -> if (p.error >= 3 && r.nextBoolean()) "apply({ val l = \"1\".parseJson; f0OrNot(1); use${p.error}(l) })" else "f${p.error}()"
            is ToFunction -> "p${p.index}()"
            is Around -> if (p.taken == null) "apply({ ${text(p.parts, r)} })" else if ((p.taken == ALL || p.taken == ONLY) && r.nextBoolean()) "(handle { ${text(p.parts, r)} } with Fail { fail(${if (p.taken == ALL) "_" else "x"}) -> 1 })"
            else "recover({ ${text(p.parts, r)} }) " + when (p.taken) {
                ALL -> "{ _ -> 1 }"
                ONLY -> "{ x -> 1 }"
                else -> "{ x: ${name(p.taken)} -> 1 }"
            }
        }
    }

    private fun accepted(source: String) = assertEquals(emptyList(), mistakes(two + source))

    private fun refused(message: String, source: String) = mistakes(two + source).let { found -> if (found.size != 1 || message !in found[0]) fail("$found") }

    private val two = "type A = A1\ntype B = B1\ntype G[X] = G1(x: X)\nfun a(): Int / {Fail[A]} = fail(A1)\nfun b(): Int / {Fail[B]} = fail(B1)\n"

    @Test
    fun `sets of errors`() {
        accepted("fun f() = a() + b()\nfun g(): Int / {Fail[B | A]} = f()\nfun h(): Int / {Fail[A | B]} = g()")
        accepted("fun f() = { val fs = [a, b]; fs.map({ g -> g() }) }\nfun g(): List[Int] / {Fail[A | B]} = f()")
        accepted("fun f(): Int / {Fail[A | G[Int]]} = a() + fail(G1(1))\nfun g(): Int / {Fail[A]} = recover(f) { x: G[Int] -> 1 }")
        refused("performs Fail[G[String]], but the Fail here is Fail[G[Int]]", "fun f() = if 1 < 2 { fail(G1(1)) } else { fail(G1(\"x\")) }")
        refused("B is in this Fail twice", "fun f(): Int / {Fail[B | A | B]} = 1")
        refused("(Int, Int) can only be the one type of a Fail", "fun f(): Int / {Fail[A | (Int, Int)]} = 1")
        refused("the cases do not cover B", "fun f(): Int / {Fail[Int]} = mapFail({ a() + b() + fail(1) }) {\n x: A -> 1\n x: Int -> 2\n}")
        refused("the result of result has the type of the error, which can be A | B", "fun result[E, e](g: () -> Int / {Fail[E] | e}): Option[E] / e = recover({ g(); None }) { x -> Some(x) }\nfun f() = result({ a() + b() })")
        refused("nothing here fails with B, only with A", "fun f() = recover(a) { x: B -> 1 }")
        refused("this recover, which has no case for B, performs Fail[B]", "fun f(): Int = recover({ a() + b() }) { x: A -> 1 }")
        refused("G takes 1 type argument(s) but got 0", "fun f() = recover({ a() + fail(G1(1)) }) {\n x: A -> 1\n x: G -> 2\n}")
        refused("this is a case for G[String], but the error is G[Int]", "fun f() = recover({ a() + fail(G1(1)) }) {\n x: A -> 1\n x: G[String] -> 2\n}")
        accepted("fun f(): Int = recover({ a() + fail(G1(1)) }) {\n x: G[Int] -> match x { G1(n) -> n }\n x: A -> 1\n}")
        refused("'x' has no type, as it can be A | B", "fun f() = handle a() + b() with Fail { fail(x) -> 1 }")
    }

    @Test
    fun `only recover lets an error pass`() {
        val why = "the cases do not cover B, and only recover lets an error pass"
        refused(why, "fun f() = mapFail({ a() + b() }) { x: A -> 1 }")
        refused(why, "fun f() = mapFail({ a() + b() + fail(1) }) {\n x: A -> 1\n x: Int -> 2\n}")
        refused(why, "fun own[E, e](g: () -> Int / {Fail[E] | e}, h: (E) -> Int / e): Int / e = recover(g, h)\nfun f() = own({ a() + b() }) { x: A -> 1 }")
        refused(why, "fun f() = child(childKey(\"c\"), { a(); b(); () }, decide = { _: A -> Stop })")
        accepted("fun f() = child(childKey(\"c\"), { a(); b(); () }, decide = {\n _: A -> Stop\n _ -> Restart\n})")
        accepted("fun f() = child(childKey(\"c\"), { a(); b(); () })")
        refused("'x' has no type, as it can be A | B", "fun f() = mapFail({ a() + b() }) { x -> 1 }")
        refused("only a Fail can be one of several types", "fun f(x: Option[A | B]): Int = 1")
        refused("nothing says which error this is: it can be A | B", "fun f() = recover({ a() + b() + fail(fail(A1)) }) {\n x: A -> 1\n x: B -> 2\n}")
    }

    /** Its failure goes to the scope. A handler in between must not be one that is for it, as it never gets there. */
    @Test
    fun `a fork inside a recover`() {
        val why = "a failure of this fiber goes to its scope, past the handler for Fail that is around the fork"
        fun inside(fork: String, cases: String) = "fun f(): Int / {Fiber, Fail[A]} = scope { recover({ fork { $fork }; b() }) { $cases } }"
        accepted(inside("a()", "_: B -> 1"))
        accepted(inside("recover({ recover({ a() + b() }) { _: B -> 1 } }) { _: A -> 2 }", "_ -> 1"))
        accepted(inside("scope { fork { a() }; 1 }", "_: B -> 1"))
        accepted("fun f(): Int / {Fiber, Fail[A]} = scope { recover({ recover({ fork { a() }; b() }) { _: B -> fail(1) } }) { _: Int -> 1 } }")
        for (case in listOf("_ -> 1", "_: A -> 1\n _: B -> 2")) refused(why, inside("a()", case).replace("b() }", "a() + b() }").replace(", Fail[A]", ""))
        // The outer one of two is asked too, and so is a `handle`.
        refused(why, "fun f(): Int / {Fiber} = scope { recover({ recover({ fork { a() }; a() + b() }) { _: B -> 1 } }) { _: A -> 1 } }")
        refused(why, "fun f(): Int / {Fiber, Fail[A]} = scope { handle recover({ fork { a() }; b() }) { _: B -> 1 } with Fail { fail(_) -> 1 } }")
        // Whatever it can fail with, also if the case is only for one of it.
        refused(why, "fun f(): Int / {Fiber, Fail[A | B]} = scope { recover({ fork { a() + b() }; b() }) { _: B -> 1 } }")
    }

    /** An error knows the name of its type, but not of what it is. So a case for `G[Int]` must not get the `G[String]` of a function that is passed in, and does not. */
    @Test
    fun `the errors of a function that is passed in`() {
        val over = "fun over[e](g: () -> Int / e): Int / e = recover({ g() + fail(G1(1)) }) { x: G[Int] -> match x { G1(n) -> n + 1 } }\n" +
            "fun via[e](g: () -> Int / e): Int / e = over(g)\nfun s(): Int / {Fail[G[String]]} = fail(G1(\"x\"))\n"
        accepted(over + "fun f(): Int / {Fail[A | G[Int]]} = via({ a() + fail(G1(2)) })")
        // The case never gets it, so it does not matter that an error does not know which of the two it is.
        for (f in listOf("over", "via")) accepted(over + "fun f(): Int / {Fail[G[String]]} = $f(s)")
        accepted(over + "fun f[E, e](g: () -> Int / {Fail[E] | e}): Int / {Fail[E] | e} = over(g)")
        fun nested(case: String) = "fun f[e](g: () -> Int / e): Int / e = recover({ recover({ g() + b() }) { _: B -> 1 } + b() }) { $case -> 2 }\nfun h(): Int / {Fail[A]} = f(a)"
        for (case in listOf("_: B", "_", "e")) accepted(nested(case))
    }

    /** Whether each handler without a type gets a single one. */
    private fun clear(ps: List<Part>, known: List<Set<Int>>): Boolean = ps.all { it !is Around || (it.taken != ONLY || errors(it.parts, known).size == 1) && clear(it.parts, known) }

    @Test @Tag(RANDOM)
    fun `functions that call each other are the same in any order`() {
        val verdicts = IntArray(2)
        forSeeds(300) { seed ->
            val r = Random(seed)
            val n = r.nextInt(1, 5)
            val functions = List(n) { parts(r, 2, n) }
            var known = List(n) { emptySet<Int>() }
            // It can only grow.
            repeat(n * TYPES + 1) { known = functions.map { errors(it, known) } }
            val right = functions.all { clear(it, known) }
            verdicts[if (right) 0 else 1]++
            repeat(4) {
                val lines = functions.mapIndexed { i, f -> "fun p$i()${if (r.nextBoolean()) ": Int / _" else ""} = { ${text(f, r)} }" }
                val written = known.mapIndexed { i, e -> "fun q$i(): Int${row(e, r)} = p$i()" }
                val source = prefix + (lines + written).shuffled(r).joinToString("\n") + "\nfun main() = ()\n"
                System.getenv("KORVAI_TRACE")?.let { java.io.File(it).writeText("// $seed\n$source") }
                val found = mistakes(source)
                if (found.isEmpty() != right) fail("seed $seed: right is $right, but $found\n$source")
                val i = known.indices.filter { known[it].isNotEmpty() }.randomOrNull(r)
                if (right && i != null) {
                    val less = source.replace(written[i], "fun q$i(): Int${row(known[i] - known[i].random(r), r)} = p$i()")
                    if (mistakes(less).size != 1) fail("seed $seed: ${mistakes(less)}\n$less")
                }
            }
        }
        println("sizes of the sets: accepted and not ${verdicts.toList()}")
    }

    /** What to do about each mistake in [source], after the two functions. */
    private fun fixes(source: String) = try {
        Korvai.load("test.krv", two + source)
        emptyList()
    } catch (e: CompileErrors) {
        e.errors.map { "${it.msg} => ${it.fix}" }
    }

    @Test
    fun `the message says which errors to write`() {
        val invalid = "record R(n: Int) where n > 0\nrecord S(n: Int) where n > 0\n"
        for ((source, expected) in listOf(
            "fun f(): Int / {Fail[A]} = b()" to "b performs Fail[B], but 'f' allows only {Fail[A]} => write Fail[A | B], or handle it here",
            "type C = C1\nfun f(): Int / {Clock, Fail[A | C]} = b()" to "b performs Fail[B], but 'f' allows only {Clock, Fail[A | C]} => write Fail[A | B | C], or handle it here",
            "fun g() = a() + b()\nfun f(): Int / {Fail[A]} = g()" to "g performs Fail[A | B], but 'f' allows only {Fail[A]} => write Fail[A | B], or handle it here",
            "fun g(h: () -> Int / {Fail[A]}): Int / {Fail[A]} = h()\nfun f() = g({ b() })" to "b performs Fail[B], but the function passed here allows only {Fail[A]} => write Fail[A | B], or handle it here",
            "${invalid}fun f(s: String): R / {Fail[Invalid[S]]} = s.parseJson[R]" to
                "parseJson performs Fail[Invalid[R]], but 'f' allows only {Fail[Invalid[S]]} => write Fail[Invalid[R] | Invalid[S]], or handle it here",
            "fun f(): Int / {Fail[A], Fail[B]} = a() + b()" to "a row can have only one Fail => write Fail[A | B]",
            "type C = C1\nfun f(): Int / {Fail[C | A], Clock, Fail[B | A]} = a() + b()" to "a row can have only one Fail => write Fail[A | B | C]",
            // Here one Fail cannot have both.
            "fun f(): Int / {Fail[G[Int]]} = fail(G1(\"x\"))" to "Fail.fail performs Fail[G[String]], but 'f' allows only {Fail[G[Int]]} => make another error of it with mapFail, or handle it here",
            "fun f(): Int / {Fail[A]} = fail((1, 2))" to "Fail.fail performs Fail[(Int, Int)], but 'f' allows only {Fail[A]} => make another error of it with mapFail, or handle it here",
            "fun f[E](g: () -> Int / {Fail[E]}): Int / {Fail[E]} = g() + a()" to "a performs Fail[A], but 'f' allows only {Fail[E]} => make another error of it with mapFail, or handle it here",
            "fun f(): Int / {Fail[G[Int]], Fail[G[String]]} = 1" to "G is in this Fail twice => null",
            // These have no row.
            "val v = b()" to "b performs Fail[B], but top-level val 'v' must be pure => handle it here, as top-level val 'v' has no row",
            "fun f(n: Int = b()): Int = n" to "b performs Fail[B], but a default argument must be pure => handle it here, as a default argument has no row",
            "fun f(): Int = b()" to "b performs Fail[B], but 'f' must be pure => add Fail[B] to the row of 'f', write / _, or handle it here",
        )) assertEquals(listOf(expected), fixes(source), source)
        // What else is wrong with such a row is said once.
        assertEquals(
            listOf("unknown effect variable 'e'; add it to the type parameters => null", "a row can have only one Fail => write Fail[A | B]"),
            fixes("fun f(g: () -> Int / {Fail[A], Fail[B] | e}): Int = 1").sortedByDescending { it },
        )
        // What it says to write is right.
        accepted("fun f(): Int / {Fail[A | B]} = b()\nfun g(): Int / {Fail[A | B]} = a() + b()")
    }

    // ---- Generic functions that call each other ----

    private sealed interface Piece
    private class Failing(val error: Int) : Piece
    /** Calls what the function gets, whose effects are [OWN] in its row. */
    private object Given : Piece
    private class Calling(val index: Int, val given: List<Piece>) : Piece
    private class Taking(val pieces: List<Piece>, val taken: Int) : Piece

    private fun pieces(r: Random, depth: Int, functions: Int): List<Piece> = List(r.nextInt(1, 4)) {
        when (r.nextInt(if (depth == 0) 3 else 8)) {
            0 -> Failing(r.nextInt(3))
            1, 2 -> Given
            3, 4, 5 -> Calling(r.nextInt(functions), pieces(r, depth - 1, functions))
            else -> r.nextInt(-1, 3).let { t -> Taking(pieces(r, depth - 1, functions) + Failing(maxOf(t, 0)), t) }
        }
    }

    private fun row(ps: List<Piece>, known: List<Set<Int>>): Set<Int> = ps.flatMapTo(HashSet()) { p ->
        when (p) {
            is Failing -> setOf(p.error)
            Given -> setOf(OWN)
            is Calling -> known[p.index].let { if (OWN in it) it - OWN + row(p.given, known) else it }
            // What comes from outside goes past all cases.
            is Taking -> row(p.pieces, known).let { if (p.taken < 0) it intersect setOf(OWN) else it - p.taken }
        }
    }

    private fun code(ps: List<Piece>, r: Random): String = ps.shuffled(r).joinToString("; ") { p ->
        when (p) {
            is Failing -> "f${p.error}()"
            Given -> "g()"
            is Calling -> "p${p.index}(x, { ${code(p.given, r)} })"
            is Taking -> "recover({ ${code(p.pieces, r)} }) { ${if (p.taken < 0) "_" else "x: ${name(p.taken)}"} -> 1 }"
        }
    }

    @Test @Tag(RANDOM)
    fun `generic functions that call each other have the right rows in any order`() {
        val sizes = IntArray(5)
        forSeeds(300) { seed ->
            val r = Random(seed)
            val n = r.nextInt(1, 5)
            val functions = List(n) { pieces(r, 2, n) }
            var known = List(n) { emptySet<Int>() }
            repeat(n * 4 + 1) { known = functions.map { row(it, known) } }
            known.forEach { sizes[it.size]++ }
            fun text(e: Set<Int>) = (e - OWN).let { es ->
                val fail = if (es.isEmpty()) "" else "Fail[${es.shuffled(r).joinToString(" | ") { name(it) }}]"
                if (OWN in e) "{$fail | e}" else "{$fail}"
            }
            repeat(4) {
                // The types of each call are others than those of the function.
                val lines = functions.mapIndexed { i, f -> "fun p$i[A, e](x: A, g: () -> Int / e): Int / _ = { ${code(f, r).replace("(x, ", "(${if (r.nextBoolean()) "x" else "[x]"}, ")} }" }
                fun written(i: Int, e: Set<Int>) = "fun q$i[e](g: () -> Int / e): Int / ${text(e)} = p$i(1, g)"
                val all = known.mapIndexed(::written)
                val source = prefix + (lines + all).shuffled(r).joinToString("\n") + "\nfun main() = ()\n"
                mistakes(source).let { if (it.isNotEmpty()) fail("seed $seed: $it\n$source") }
                // With any of it left out, it is too little.
                val i = known.indices.filter { known[it].isNotEmpty() }.randomOrNull(r) ?: return@repeat
                val less = source.replace(all[i], written(i, known[i] - known[i].random(r)))
                if (mistakes(less).size != 1) fail("seed $seed: ${mistakes(less)}\n$less")
            }
        }
        println("sizes of the rows: ${sizes.toList()}")
    }

    private companion object {
        /** In a row, the effects of the function that is passed in. */
        const val OWN = 9

        /** The last three are each an `Invalid` of something else. */
        fun name(i: Int) = if (i < 3) "E$i" else "Invalid[${of(i)}]"
        fun of(i: Int) = if (i == 5) "List[R4]" else "R$i"
        const val TYPES = 6; const val ALL = -1; const val ONLY = -2 }
}

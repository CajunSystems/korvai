package korvai

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** `korvai show`, and `korvai check --warn`. */
class ShowTest : KorvaiTest() {
    private val dir = Files.createTempDirectory("korvai-show").toFile()

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private fun file(path: String, text: String) = File(dir, path).also { it.parentFile.mkdirs(); it.writeText(text) }
    private val missing = ArrayList<String>()
    private fun show(name: String, folder: String = "") = Show.show(name, File(dir, folder)) { missing += it }

    @Test
    fun `what the library has`() {
        assertEquals("fun appendText(path: String, text: String): Unit / {Files, Fail[FileError]}", show("appendText"))
        assertEquals("fun Option.map[A, B, e](o: Option[A], f: (A) -> B / e): Option[B] / e\nfun List.map[A, B, e](xs: List[A], f: (A) -> B / e): List[B] / e", show("map"))
        assertEquals("fun List.map[A, B, e](xs: List[A], f: (A) -> B / e): List[B] / e", show("List.map"))
        assertEquals("fun createFolder(path: String): Unit / {Files, Fail[FileError]}   // also those above it", show("createFolder"))
        // A default value, in braces too, is part of what one has to know.
        assertEquals("fun assert(condition: Boolean, message: String = \"assertion failed\"): Unit", show("assert"))
        val random = "effect Random {\n  nextInt(bound: Int): Int   // from 0 up to, not including, bound\n}"
        for (name in listOf("Random", "nextInt", "Random.nextInt")) assertEquals(random, show(name), name)
        assertTrue(show("WrongKind")!!.startsWith("type FileProblem =\n  | Missing\n"))
        assertContains(show("replaceText")!!, "// Gives the file another content in one step")
        // A type comes with its methods.
        val bytes = show("Bytes")!!.lines()
        assertEquals("type Bytes   // any number of them, each from 0 to 255", bytes[0])
        assertContains(bytes, "fun Bytes.take(b: Bytes, n: Int): Bytes   // the first n")
        // What only the library itself can use is not for programs.
        for (name in listOf("nope", "orFail", "DiskState", "List.nope", "map.", ".map", "")) assertEquals(null, show(name), name)
    }

    /** Each has to come out whole and alone, however it is written. */
    @Test
    fun `all that the library has can be shown`() {
        val kinds = listOf("fun ", "type ", "record ", "value ", "effect ", "val ")
        for (d in Korvai.prelude.decls.filter { it.isPub && (it as? FunDecl)?.ruled == null && it !is CtorDecl }) {
            val text = show((d as? FunDecl)?.fullName ?: d.name)
            val code = text.orEmpty().lines().filter { !it.startsWith("//") }.joinToString("\n") { it.substringBefore("   //") }.trim()
            assertTrue(kinds.any { code.startsWith(it) }, "${d.name}: $text")
            for ((open, close) in listOf('(' to ')', '[' to ']', '{' to '}')) assertEquals(code.count { it == open }, code.count { it == close }, "${d.name}: $text")
            assertTrue("extern" !in code && "pub " !in code && !code.endsWith("="), "${d.name}: $text")
        }
    }

    private val money = """
        // Amounts of money.
        // Counted in cents.
        pub value Money(cents: Int) where cents >= 0

        // ---- Sums ----
        pub fun plus(a: Money, b: Money): Money / {Fail[Invalid[Money]]} = { // no comment of plus
          Money(a.cents + b.cents)
        }
        fun secret(): Int = 1
        pub fun apply[A, e](
          a: Money,   // what
          f: (Money) -> A / e = { m -> m },
        ): A / e = f(a)   // at the end
        pub val none: Money = Money(0)
        pub effect Bank { pay(m: Money): Unit }
        test "x" { assert(true) }
    """.trimIndent()

    private fun project() {
        file("money/korvai.toml", "[project]\nname = \"money\"")
        file("money/src/money.krv", money)
        file("money/src/more/rates.krv", "// About the rates of a day.\n\n// One.\npub fun rate(): Int = 1\npub fun plus(a: Int, b: Int): Int = a + b\n")
        file("parts/korvai.toml", "[project]\nname = \"parts\"")
        file("parts/src/a.krv", "fun own(): Int = 1")
        file("shop/korvai.toml", "[project]\nname = \"shop\"\n[libraries]\nmoney = { folder = \"../money\" }\nparts = { folder = \"../parts\" }")
        file("shop/src/main.krv", "import money.{plus}\npub fun total(): Int = \"no\"\nfun main() = ()")
    }

    @Test
    fun `a module of a library, or something in it`() {
        project()
        val plus = "fun plus(a: Money, b: Money): Money / {Fail[Invalid[Money]]}"
        assertEquals(
            """
            // Amounts of money.
            // Counted in cents.
            value Money(cents: Int) where cents >= 0
            $plus
            fun apply[A, e](
              a: Money,   // what
              f: (Money) -> A / e = { m -> m },
            ): A / e   // at the end
            val none: Money
            effect Bank { pay(m: Money): Unit }
            """.trimIndent(),
            show("money", "shop"),
        )
        assertEquals("// About the rates of a day.\n\n// One.\nfun rate(): Int\nfun plus(a: Int, b: Int): Int", show("money.more.rates", "shop"))
        assertEquals("import money.{plus}\n$plus\n\nimport money.more.rates.{plus}\nfun plus(a: Int, b: Int): Int", show("plus", "shop/src"))
        assertEquals(plus, show("money.plus", "shop"))
        assertEquals("import money.{Bank}\neffect Bank { pay(m: Money): Unit }", show("pay", "shop"))
        assertEquals("// parts has these modules:\nkorvai show parts.a", show("parts", "shop"))
        assertEquals("// Nothing in parts.a is pub.", show("parts.a", "shop"))
        for (name in listOf("secret", "money.secret", "own", "money.more")) assertEquals(if (name == "money.more") "// money.more has these modules:\nkorvai show money.more.rates" else null, show(name, "shop"), name)
        // The library itself, and the project with an error in its types.
        assertEquals("import more.rates.{rate}\n// One.\nfun rate(): Int".lines().toSet(), show("rate", "money")!!.lines().filter { it != "" }.toSet())
        assertEquals("fun total(): Int", show("main", "shop"))
        assertEquals(null, show("money"))
        assertEquals(emptyList(), missing)
    }

    @Test
    fun `a library that is not there, and a file that cannot be read`() {
        project()
        file("shop/korvai.toml", "[project]\nname = \"shop\"\n[libraries]\nfar = { git = \"https://example.invalid/far\", version = \"1.0\", commit = \"${"a".repeat(40)}\" }\nmoney = { folder = \"../money\" }")
        file("shop/src/broken.krv", "pub fun a( = 1")
        assertContains(show("plus", "shop")!!, "import money.{plus}")
        assertEquals(listOf("far"), missing)
        assertContains(assertFailsWith<CompileErrors> { show("a", "shop") }.errors.single().pos.file, "broken.krv")
        file("shop/korvai.toml", "[project")
        assertFailsWith<CompileErrors> { show("plus", "shop") }
    }

    private fun unseen(source: String) = Unseen.find(Korvai.load("t.krv", source)).map { it.message }

    @Test
    fun `where any error is dropped`() {
        val all = "this drops every error unseen"
        val rest = "this drops every other error unseen"
        val source = """
            type A = A1
            type B = B1
            fun f(): Int / {Fail[A | B]} = fail(A1)
            val top: Int = recover({ f() }) { _ -> 1 }
            fun late(n: Int = recover({ f() }) { _ -> 1 }): Int = n
            fun main() = {
              println(recover({ f() }, { _ -> 1 }).toString)
              println(recover({ f() }) { _: A -> 1; _ -> 2 }.toString)
              println(recover({ f() }) { _: A -> 1; _: B -> 2 }.toString)
              println(recover({ if true { fail(A1) } else { 1 } }) { e -> 2 }.toString)
              println((handle f() with _: A -> 1 with _ -> 2).toString)
              println((handle f() with _: A -> 1 with _: B -> 2).toString)
              [1].map { _ -> if true { match Some(1) { Some(_) -> recover({ try { f() } finally { recover({ f(); () }) { _ -> () } } }) { _ -> 1 }; _ -> 2 } } else { 3 } }
              ()
            }
            test "a" { assert(recover({ f() }) { _ -> 1 } == 1) }
        """.trimIndent()
        assertEquals(
            listOf("4:33: warning: $all", "5:36: warning: $all", "7:28: warning: $all", "8:41: warning: $rest", "11:43: warning: $all", "13:108: warning: $all", "13:125: warning: $all", "16:36: warning: $all").map { "t.krv:$it" },
            unseen(source),
        )
        // One of the program's own is another function.
        assertEquals(emptyList(), unseen("fun recover(f: () -> Int, g: (Int) -> Int): Int = g(f())\nfun main() = println(recover({ 1 }) { _ -> 2 }.toString)"))
    }

    @Test
    fun `the commands, and how they end`() {
        if (isNative) return // which has no class path; what main does is the same
        fun command(folder: String, vararg args: String): Triple<Int, String, String> {
            val err = File(dir, "err")
            val p = ProcessBuilder(listOf(System.getProperty("java.home") + "/bin/java", "-cp", System.getProperty("java.class.path"), "korvai.MainKt") + args).directory(File(dir, folder)).redirectError(err).start()
            val out = p.inputStream.readBytes().decodeToString().trim()
            return Triple(p.waitFor(), out, err.readLines().filter { !it.startsWith("Picked up") }.joinToString("\n"))
        }
        project()
        assertEquals(Triple(0, "fun List.size[A](xs: List[A]): Int", ""), command("shop", "show", "List.size"))
        assertEquals(Triple(2, "", "korvai: nothing public is called nope, neither in Korvai's library nor in a project in this folder"), command("shop", "show", "nope"))
        for (args in listOf(listOf("show"), listOf("show", "a", "b"), listOf("show", "--json", "a"), listOf("run", "--warn", "a.krv"))) command("shop", *args.toTypedArray()).let { (code, _, err) ->
            assertEquals(2, code, args.toString())
            assertTrue(err.startsWith("usage: korvai"), args.toString())
        }
        file("warn/korvai.toml", "[project]\nname = \"warn\"\n[libraries]\nlib = { folder = \"../lib\" }")
        file("lib/korvai.toml", "[project]\nname = \"lib\"")
        val drops = "pub fun %s(): Int = recover({ fail(1) }) { _ -> 2 }\n"
        file("lib/src/lib.krv", drops.format("of"))
        file("warn/src/part.krv", drops.format("part"))
        file("warn/src/main.krv", "import lib.{of}\nimport part.{part}\nfun main() = println((of() + part()).toString)\n")
        val line = "src/part.krv:1:42: warning: this drops every error unseen\n 1 | pub fun part(): Int = recover({ fail(1) }) { _ -> 2 }\n   |"
        // Once, with the project or with a program that has the module in it. Without the option nothing is said.
        for (args in listOf(listOf("check", "--warn"), listOf("check", "--warn", "src/main.krv"))) command("warn", *args.toTypedArray()).let { (code, out, err) ->
            assertEquals(0 to "", code to out)
            assertEquals(1, Regex("warning").findAll(err).count(), err)
            assertContains(err.replace('\\', '/').replace(Regex(":1:\\d+:"), ":1:42:"), line)
        }
        assertEquals(Triple(0, "", ""), command("warn", "check"))
        assertEquals(Triple(0, "[]", ""), command("warn", "check", "--json"))
        val (code, out, err) = command("warn", "check", "--json", "--warn")
        assertEquals(0 to "", code to err)
        assertContains(out, "\"message\": \"this drops every error unseen\", \"fix\": null, \"severity\": \"warning\"}]")
        file("warn/src/part.krv", "pub fun part(): Int = \"a\"")
        command("warn", "check", "--json", "--warn").let { (code, out, _) -> assertEquals(1, code); assertContains(out, "\"severity\": \"error\"}]") }
        command("warn", "check", "--json").let { (code, out, _) -> assertEquals(1, code); assertTrue("severity" !in out, out) }
    }
}

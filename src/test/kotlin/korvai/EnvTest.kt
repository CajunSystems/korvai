package korvai

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.api.io.TempDir

/** The effect `Env`: arguments and environment variables. */
class EnvTest : KorvaiTest() {
    /** What [source] prints if it is started with [args], and `A` and `EMPTY` are the only variables. */
    private fun started(source: String, vararg args: String): String {
        val out = ByteArrayOutputStream()
        val vars = mapOf("A" to "1", "EMPTY" to "")
        val module = Korvai.load("test.krv", source)
        assertTimeoutPreemptively(Duration.ofSeconds(20)) { program(module, Host(PrintStream(out, false, Charsets.UTF_8), args = args.toList(), env = vars::get)).runMain() }
        return out.toString(Charsets.UTF_8).trim()
    }

    @Test
    fun `a program sees what it was started with`() {
        assertEquals("[] Some(\"1\") Some(\"\") None None", started("fun main() = println(\"${'$'}{args()} ${'$'}{env(\"A\")} ${'$'}{env(\"EMPTY\")} ${'$'}{env(\"a\")} ${'$'}{env(\"\")}\")"))
        val source = "fun main() = println(match args() { [] -> \"none\"; [\"--n\", n, ..rest] -> n + rest.toString; all -> all.size.toString })"
        assertEquals("none", started(source))
        assertEquals("--n[\"\", \"\u00e9 \u20ac\"]", started(source, "--n", "--n", "", "\u00e9 \u20ac"))
        assertEquals("1000", started(source, *Array(1000) { "$it" }))
    }

    @Test
    fun `it is the same wherever the program asks`() = assertEquals(
        """
            [Some("1"), None]
            [Some("1"), Some("1")]
            Some("1")
            ["x"]
            Some("1") at the end
            None
        """.trimIndent(),
        started(
            """
            type M = Get(r: Ref[Option[String]])
            fun main() = {
              println(["A", "B"].map(env).toString)
              println(par([1, 2]) { _ -> env("A") }.toString)
              val a = spawn("a") { match receive() { Get(r) -> send(r, env("A")) } }
              println(recover({ ask(a, { r -> Get(r) }, 5.seconds).toString }) { _ -> "no answer" })
              println(Env.args().toString)
              println(timeout(1.millis) { try { Clock.sleep(1.hour) } finally { println("${'$'}{env("A")} at the end") } }.toString)
            }
            """,
            "x",
        ),
    )

    // To ask does not wait, but whoever does nothing else can still be cancelled.
    @Test
    fun `a loop that only asks can be cancelled`() {
        for (ask in listOf("env(\"A\")", "args()")) for (with in listOf("asks()", "withEnv(emptyMap()) { asks() }")) assertEquals(
            lines("cleaned", "None", "cleaned", "None"),
            started(
                """
                fun asks(): Int / {Env} = { $ask; asks() }
                fun main() = {
                  println(timeout(5.millis) { try { $with } finally { println("cleaned") } }.toString)
                  scope {
                    val t = fork { try { $with } finally { println("cleaned") } }
                    Clock.sleep(5.millis)
                    cancel(t)
                    println(joinOption(t).toString)
                  }
                }
                """,
            ),
            "$ask $with",
        )
    }

    @Test
    fun `withEnv can end while other fibers ask`() {
        val body = "scope { fork { asks() }; fork { asks() }; Clock.sleep(2.millis); fail(\"over\") }"
        for (run in listOf("Runtime.live", "Runtime.deterministic(1)", "Runtime.deterministic(2)")) assertEquals(
            lines("cleaned", "cleaned", "over", "[\"outside\"]"),
            started(
                """
                fun asks(): Int / {Env, Clock, Console} = try { again() } finally { println(if env("A") == Some("2") { "cleaned" } else { "wrong" }) }
                fun again(): Int / {Env, Clock} = { env("A"); Clock.sleep(1.millis); again() }
                fun main() = {
                  println($run.run { recover({ withEnv(emptyMap().put("A", "2")) { $body } }) { e: String -> e } })
                  println(args().toString)
                }
                """,
                "outside",
            ),
            run,
        )
    }

    @Test
    fun `a test says what the program is started with`() {
        val fix = "put it in withEnv(emptyMap(), args = []) { ... }, with what the program is started with"
        for (what in listOf("args()", "env(\"A\")")) {
            val error = assertFailsWith<CompileErrors> { Korvai.load("test.krv", "test \"a\" { println($what.toString) }") }.errors.single()
            assertEquals(fix, error.fix)
        }
        assertEquals(
            lines("Some(\"2\") None []", "None None [\"x\"]", "Some(\"2\") None []", "Some(\"1\") None [\"real\"]"),
            started(
                """
                fun all(): String / {Env} = "${'$'}{env("A")} ${'$'}{env("B")} ${'$'}{args()}"
                fun main() = {
                  withEnv(emptyMap().put("A", "2")) {
                    println(all())
                    withEnv(emptyMap(), args = ["x"]) { println(all()) }
                    println(par([1]) { _ -> all() }.join(""))
                  }
                  println(all())
                }
                """,
                "real",
            ),
        )
    }

    private fun lines(vararg s: String) = s.joinToString("\n")

    @Test
    fun `a deterministic run needs a handler, inside or around it`() {
        for (what in listOf("args().toString", "env(\"A\").toString"))
            assertContains(panic("println(Runtime.deterministic(1).run { $what })"), "a deterministic run cannot see what the program was started with; handle Env, as withEnv does")
        val with = "withEnv(emptyMap().put(\"A\", \"3\"), args = [\"x\"])"
        val work = "par([1, 2]) { _ -> \"${'$'}{env(\"A\")} ${'$'}{args()}\" }.join(\" \")"
        for (body in listOf("Runtime.deterministic(1).run { $with { $work } }", "$with { Runtime.deterministic(1).run { $work } }"))
            assertEquals("Some(\"3\") [\"x\"] Some(\"3\") [\"x\"]", started("fun main() = println($body)"))
    }

    @Test
    fun `nothing hides that a program asks`() {
        val asks = "fun f(): Int / {Env} = args().size\nfun main() = println(f().toString)"
        assertContains(assertFailsWith<CompileErrors> { Korvai.load("test.krv", asks, setOf("Env")) }.message!!, "which --deny rules out")
        Korvai.load("test.krv", "fun main() = println(withEnv(emptyMap()) { args().size }.toString)", setOf("Env"))
        assertContains(Korvai.why("test.krv", asks, "Env").joinToString("\n"), "'f' calls Env.args")
        assertEquals(listOf("1:14 Env.args performs Env, but 'f' must be pure"), errors("fun f(): Int = args().size").map { it.replace(Regex("^1:\\d+"), "1:14") })
        assertEquals("handle it here, as top-level val 'v' has no row", assertFailsWith<CompileErrors> { Korvai.load("test.krv", "val v = env(\"A\")\nfun main() = ()") }.errors.single().fix)
    }

    @Test
    fun `names of the program come first`() {
        val own = "effect Env { args(): Int }\nfun env(n: Int): Int = n\nfun main() = println((handle args() with Env { args() -> resume(env(4)) }).toString)"
        assertEquals("4", started(own))
        assertEquals("5", started("fun main() = { val args = 5; println(args.toString) }"))
    }

    @Test
    fun `a program that does not ask takes no arguments`() {
        fun reads(source: String, lib: String = "") =
            inOrder(Korvai.load("test.krv", source) { if (it == listOf("lib")) "lib.krv" to lib else null }, Korvai.prelude).any { it.readsArgs }
        for (source in listOf(
            "fun main() = println(args().size.toString)", "fun main() = println(Env.args().size.toString)", "fun main() = { val f = args; println(f().size.toString) }",
        )) assertEquals(true, reads(source), source)
        assertEquals(true, reads("import lib.{n}\nfun main() = println(n().toString)", "pub fun n(): Int / {Env} = args().size"))
        for (source in listOf(
            "fun main() = println(env(\"A\").toString)", "fun main() = { val args = 1; println(args.toString) }", "effect Env { args(): Int }\nfun main() = println((handle args() with Env { args() -> resume(1) }).toString)",
        )) assertEquals(false, reads(source), source)
        assertEquals(emptyList(), arguments(emptyList(), false))
        assertEquals(listOf("--", "a"), arguments(listOf("--", "a"), true))
        assertEquals("this program takes no arguments, but got --node ann; so", assertFailsWith<Panic> { arguments(listOf("--node", "ann"), false, "; so") }.msg)
    }

    /** What the command prints on both streams, and its exit code. */
    private fun execute(dir: File, vararg command: String): String {
        val p = ProcessBuilder(*command).directory(dir).redirectErrorStream(true).apply { environment()["GREETING"] = "Hey"; environment()["KORVAI_HOME"] = dir.path }.start()
        p.outputStream.close()
        return p.inputStream.readBytes().decodeToString().lines().filter { !it.startsWith("Picked up") && " listens on " !in it }.joinToString("\n").trim() + " " + p.waitFor()
    }

    @Test
    fun `arguments come after the file, or after the options of a jar`(@TempDir dir: File) {
        if (isNative) return // NativeBuild does it with the executables
        val java = System.getProperty("java.home") + "/bin/java"
        val korvai = arrayOf(java, "-cp", System.getProperty("java.class.path"), "korvai.MainKt")
        File(dir, "asks.krv").writeText("fun main() = println(\"${'$'}{args()} ${'$'}{env(\"GREETING\")}\")")
        File(dir, "no.krv").writeText("fun main() = println(\"hello\")")
        val engine = listOfNotNull("--interpret".takeIf { INTERPRET }).toTypedArray()
        fun run(vararg args: String) = execute(dir, *korvai, "run", *engine, *args)
        assertEquals("[] Some(\"Hey\") 0", run("asks.krv"))
        assertEquals("[\"a b\", \"--node\", \"--\", \"--json\"] Some(\"Hey\") 0", run("asks.krv", "a b", "--node", "--", "--json"))
        assertEquals("[\"--node\", \"y\"] Some(\"Hey\") 0", run("--node", "x", "asks.krv", "--node", "y"))
        assertEquals("hello 0", run("no.krv"))
        assertEquals("korvai: this program takes no arguments, but got --node ann; options of korvai itself come before the file 1", run("no.krv", "--node", "ann"))
        assertContains(run("--nonsense", "asks.krv"), "usage: korvai <command> <file>")
        assertContains(execute(dir, *korvai, "test", "asks.krv", "a"), "usage: korvai <command> <file>")

        for (name in listOf("asks", "no")) buildJar(Korvai.load("$name.krv", File(dir, "$name.krv").readText()), Korvai.prelude, File(dir, "$name.jar"), name)
        fun jar(name: String, vararg args: String) = execute(dir, java, "-jar", "$name.jar", *args)
        assertEquals("[] Some(\"Hey\") 0", jar("asks"))
        assertEquals("[\"a\", \"--node\", \"x\"] Some(\"Hey\") 0", jar("asks", "a", "--node", "x"))
        assertEquals("[\"a\"] Some(\"Hey\") 0", jar("asks", "--node", "x", "a"))
        assertEquals("[\"--node\", \"y\"] Some(\"Hey\") 0", jar("asks", "--node", "x", "--", "--node", "y"))
        assertEquals("[\"cluster\", \"status\"] Some(\"Hey\") 0", jar("asks", "--", "cluster", "status"))
        assertEquals("[\"--\"] Some(\"Hey\") 0", jar("asks", "--", "--"))
        assertEquals("korvai: --node needs a value 1", jar("asks", "--node"))
        assertEquals("korvai: this program takes no arguments, but got a 1", jar("no", "a"))
        assertEquals("hello 0", jar("no", "--"))
    }
}

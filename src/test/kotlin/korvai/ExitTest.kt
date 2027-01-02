package korvai

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/** `exit`, which is an error that `main` may end with. */
class ExitTest : KorvaiTest() {
    /** What `korvai run` prints and ends with: the output, what is on the error stream, and the code. */
    private fun ends(source: String): String {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val before = System.err
        System.setErr(PrintStream(err, true))
        val code = try {
            exitCode { program(Korvai.load("test.krv", source), Host(PrintStream(out))).runMain() }
        } finally {
            System.setErr(before)
        }
        return "${out.toString().trim()}|${err.toString().trim()}|$code"
    }

    @Test
    fun `main ends with a message and a code`() {
        assertEquals("a||0", ends("fun main() = println(\"a\")"))
        assertEquals("a|no|1", ends("fun main() = { println(\"a\"); exit(\"no\"); println(\"b\") }"))
        assertEquals("|no|255", ends("fun main() = exit(\"no\", 255)"))
        assertEquals("|enough|0", ends("fun main() = exit(\"enough\", 0)"))
        assertEquals("||3", ends("fun main() = exit(\"\", 3)"))
        assertEquals("|no|2", ends("fun main() = fail(Exit(\"no\", 2))"))
        assertEquals("|no|1", ends("fun main(): Unit / {Fail[Exit]} = exit(\"no\")"))
        for (code in listOf(-1, 256)) assertEquals("|korvai: an exit code is from 0 to 255, but this is $code|1", ends("fun main() = exit(\"no\", code())\nfun code(): Int = $code"))
        // Whoever makes one without `exit` does not get a 0 out of it either.
        for (code in listOf(-1, 256, 300, 4294967296)) assertEquals("|no\nkorvai: an exit code is from 0 to 255, but this is $code|1", ends("fun main() = fail(Exit(\"no\", $code))"))
    }

    @Test
    fun `it is an error like any other`() {
        assertEquals("inner\nouter|no|4", ends("fun main() = try { scope { fork { try { Clock.sleep(1.hour) } finally { println(\"inner\") } }; fork { exit(\"no\", 4) }; Clock.sleep(1.hour) } } finally { println(\"outer\") }"))
        assertEquals("|gone: it is not there, or its folder is not|1", ends("fun main() = withFilesInMemory(emptyMap()) { recover({ println(readText(\"gone\")) }) { e: FileError -> exit(e.message) } }"))
        assertEquals("no 5||0", ends("fun f(): Int / {Fail[Exit]} = exit(\"no\", 5)\nfun main() = println(recover({ f().toString }) { e -> \"${'$'}{e.message} ${'$'}{e.code}\" })"))
        assertEquals("Some(1)|late|1", ends("fun main() = { println(timeout(1.hour) { 1 }.toString); Runtime.live.run { exit(\"late\") } }"))
        // The program goes on without that actor.
        assertEquals("on|actor 'a' crashed: uncaught failure: Exit(\"no\", 1)|0", ends("fun main() = { val a: Ref[Int] = spawn(\"a\") { exit(\"no\") }; Clock.sleep(50.millis); println(\"on\") }"))
    }

    @Test
    fun `only this error may be left, and only in main`() {
        val others = "type E = X\ntype F = Y\nfun f(): Int / {Fail[E]} = fail(X)\nfun g(): Int / {Fail[F]} = fail(Y)\n"
        assertEquals(listOf("5:1 nothing handles E, which 'main' can fail with"), errors(others + "fun main() = { f(); exit(\"no\") }"))
        assertEquals(listOf("5:1 nothing handles E | F, which 'main' can fail with"), errors(others + "fun main() = { f(); g(); exit(\"no\") }"))
        assertEquals("|korvai: uncaught failure: X|1", ends(others + "fun main(): Unit / {Fail[E | Exit]} = { f(); exit(\"no\") }"))
        assertContains(errors("fun f(): Int = exit(\"no\")\nfun main() = ()").single(), "'f' must be pure")
        // One of the program is not that of the prelude.
        assertEquals(listOf("2:1 nothing handles Exit, which 'main' can fail with"), errors("record Exit(message: String, code: Int)\nfun main() = fail(Exit(\"no\", 2))"))
        assertEquals("7||0", ends("fun exit(n: Int): Int = n + 1\nfun main() = println(exit(6).toString)"))
    }

    @Test
    fun `the command and a jar end with the code`(@TempDir dir: File) {
        if (isNative) return // NativeBuild does it with the executables
        val java = System.getProperty("java.home") + "/bin/java"
        File(dir, "a.krv").writeText("fun main() = { println(\"a\"); exit(\"no\", 7) }")
        buildJar(Korvai.load("a.krv", File(dir, "a.krv").readText()), Korvai.prelude, File(dir, "a.jar"), "a")
        for (command in listOf(listOf("-cp", System.getProperty("java.class.path"), "korvai.MainKt", "run", "a.krv"), listOf("-jar", "a.jar"))) {
            val err = File(dir, "err")
            val p = ProcessBuilder(listOf(java) + command).directory(dir).redirectError(err).start()
            assertEquals("a", p.inputStream.readBytes().decodeToString().trim())
            assertEquals(7, p.waitFor())
            assertEquals("no", err.readLines().filter { !it.startsWith("Picked up") }.joinToString("\n"))
        }
    }

    /** What `| head` and a full disk do. */
    @Test
    fun `a program hears that nobody gets its output`(@TempDir dir: File) {
        if (isNative || !File("/dev/full").exists()) return
        val java = System.getProperty("java.home") + "/bin/java"
        val endless = File(dir, "a.krv").apply { writeText("fun main() = try { loop { println(\"x\") } } finally { writeText(\"${File(dir, "late")}\", \"\") }") }
        val short = File(dir, "b.krv").apply { writeText("fun main() = { println(\"x\"); println(\"y\"); writeText(\"${File(dir, "done")}\", \"\") }") }
        for (f in listOf(endless, short)) f.writeText(f.readText().replace("fun main() = ", "fun main(): Unit / {Console, Files, Fail[FileError]} = "))
        fun commands(source: File): List<List<String>> {
            val jar = File(dir, source.nameWithoutExtension + ".jar")
            buildJar(Korvai.load(source.name, source.readText()), Korvai.prelude, jar, source.nameWithoutExtension)
            return listOf(listOf(java, "-cp", System.getProperty("java.class.path"), "korvai.MainKt", "run", source.path), listOf(java, "-jar", jar.path))
        }
        val err = File(dir, "err")
        fun said() = err.readLines().filter { !it.startsWith("Picked up") }.joinToString("\n")
        for (command in commands(endless)) {
            val p = ProcessBuilder(command).redirectError(err).start()
            p.inputStream.bufferedReader().use { assertEquals("x", it.readLine()) }
            // Less than it would have if somebody had asked it to end.
            assertTrue(p.waitFor(8, TimeUnit.SECONDS).also { if (!it) p.destroyForcibly() }, "it goes on")
            assertEquals(141, p.exitValue())
            assertEquals("", said())
            assertFalse(File(dir, "late").exists())
        }
        for (command in commands(short)) {
            val p = ProcessBuilder(command).redirectError(err).redirectOutput(File("/dev/full")).start()
            assertEquals(1, p.waitFor())
            assertEquals("korvai: cannot write the output: No space left on device", said())
            assertTrue(File(dir, "done").delete())
        }
        val korvai = listOf(java, "-cp", System.getProperty("java.class.path"), "korvai.MainKt")
        for (command in listOf(listOf("check", "--json"), listOf("why", "Files"), listOf("build", "-o", File(dir, "c.jar").path), listOf("test"))) {
            val p = ProcessBuilder(korvai + command + short.path).redirectError(err).redirectOutput(File("/dev/full")).start()
            assertEquals(1, p.waitFor(), command[0])
            assertEquals("korvai: cannot write the output: No space left on device", said())
        }
    }
}

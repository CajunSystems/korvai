package korvai

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What `korvai run [--interpret] --node <name> <file>` does, on the new runtime. */
object NodeMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val file = File(args.last())
        val cluster = ClusterOptions().apply { take("--node", args[args.size - 2]) }.config(file.nameWithoutExtension)
        val module = Korvai.load(file.path, file.readText())
        val program = if ("--interpret" in args) FiberInterpreter(module, Korvai.prelude, Host(cluster = cluster)) else OnFibers(module, Korvai.prelude, Host(cluster = cluster))
        if (!reportingExit(program::runMain)) kotlin.system.exitProcess(1)
    }
}

/** Nodes in processes of their own, which can be paused and killed. */
@OptIn(ExperimentalPathApi::class)
class ClusterProcessTest {
    private val home = Files.createTempDirectory("korvai-cluster")
    private val processes = ArrayList<Process>()

    @AfterTest
    fun cleanUp() {
        processes.forEach { it.destroyForcibly().waitFor() }
        home.deleteRecursively()
    }

    private inner class Node(val process: Process, private val log: File) {
        fun await(text: String, count: Int = 1, seconds: Int = 20) {
            val end = System.nanoTime() + seconds * 1_000_000_000L
            while (log.readText().windowed(text.length).count { it == text } < count) {
                if (System.nanoTime() > end || !process.isAlive) throw AssertionError("no '$text' in:\n${log.readText()}")
                Thread.sleep(20)
            }
        }
        fun signal(name: String) = assertEquals(0, ProcessBuilder("kill", "-$name", "${process.pid()}").start().waitFor())
        fun text() = log.readText()
    }

    private fun launch(name: String, file: File): Node {
        val log = home.resolve("$name.log").toFile()
        val korvai = if (isNative) listOf(NATIVE_KORVAI) else {
            val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
            listOf(java, "--add-exports=java.base/jdk.internal.vm=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), if (FIBERS) "korvai.NodeMain" else "korvai.MainKt")
        }
        val command = korvai + listOfNotNull("run", "--interpret".takeIf { System.getProperty("korvai.interpret") != null }, "--node", name, file.path)
        val p = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).apply { environment()["KORVAI_HOME"] = home.resolve("home").toString() }.start()
        processes += p
        return Node(p, log)
    }

    @Test
    fun `a paused node loses its name and a killed one is lost`() {
        val file = home.resolve("app.krv").toFile()
        file.writeText(
            """
            type Msg = Beaten(by: Ref[Msg]) | Ended(why: String) | Never
            val name: ActorName[Msg] = actorName("leader")
            fun candidate(): Unit / {Actor[Msg], Actors, Cluster, Console, Clock} =
              if register(name, { w -> Beaten(w) }) {
                println("leading")
                match receive() { Beaten(w) -> { println("beaten by " + w.toString); follow(w) }; _ -> () }
              } else {
                match lookup(name) { Found(l) -> follow(l); _ -> candidate() }
              }
            fun follow(l: Ref[Msg]): Unit / {Actor[Msg], Actors, Cluster, Console, Clock} = {
              watch(l) { d -> Ended(d.toString) }
              println("following")
              match receive() { Ended(why) -> println(why); _ -> () }
              candidate()
            }
            fun main() = { spawn("candidate") { candidate() }; Clock.sleep(1000.seconds) }
            """.trimIndent(),
        )
        val a = launch("a", file)
        a.await("leading")
        val b = launch("b", file)
        b.await("following")
        a.signal("STOP")
        b.await("Down(NodeLost)")
        b.await("leading")
        a.signal("CONT")
        // The claim of a is older.
        b.await("beaten by Ref(a/candidate)")
        b.await("following", 2)
        assertTrue("beaten" !in a.text())
        val began = System.nanoTime()
        a.signal("KILL")
        b.await("leading", 2)
        assertTrue(System.nanoTime() - began < 2_000_000_000, "a broken connection is noticed at once")
        val c = launch("a", file)
        c.await("following")
        b.signal("TERM")
        c.await("leading")
    }
}

package korvai

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/** Programs that are asked to end: as processes, and as nodes of a simulated cluster. */
class ShutdownTest : KorvaiTest() {
    // ---- Processes ----

    private val korvai = if (isNative) listOf(NATIVE_KORVAI) else listOf(System.getProperty("java.home") + "/bin/java", "-cp", System.getProperty("java.class.path"), "korvai.MainKt")

    /** One that has printed "up". */
    private inner class Running(dir: File, source: String, vararg options: String) : AutoCloseable {
        private val log = File.createTempFile("log", "", dir)
        private val p = File.createTempFile("program", ".krv", dir).apply { writeText(source) }.let { f ->
            ProcessBuilder(korvai + listOfNotNull("run", "--interpret".takeIf { System.getProperty("korvai.interpret") != null }) + options + f.path)
                .redirectErrorStream(true).redirectOutput(log).start()
        }
        private var asked = 0L
        val lines get() = log.readLines().filter { "listen" !in it && it != "up" }

        fun up() = apply { eventually("it runs: ${log.readText()}", 60) { "up" in log.readLines() || !p.isAlive } }
        fun says(line: String) = apply { eventually("'$line' in $lines", 20) { line in lines } }

        fun ask(signal: String = "TERM") = apply {
            if (asked == 0L) asked = System.nanoTime()
            assertEquals(0, ProcessBuilder("kill", "-$signal", p.pid().toString()).start().waitFor())
        }

        /** What it has printed, its code, and how many seconds that took. */
        fun end(): Triple<List<String>, Int, Double> {
            assertTrue(p.waitFor(60, TimeUnit.SECONDS), "it still runs: $lines")
            return Triple(lines, p.exitValue(), (System.nanoTime() - asked) / 1e9)
        }

        fun ends(code: Int, vararg expected: String) {
            val (out, c, time) = end()
            assertEquals(expected.toList() to code, out to c)
            assertTrue(time < 8, "it took $time s")
        }

        override fun close() { p.destroyForcibly().waitFor() }
    }

    private val closing = """
        fun main() = {
          spawn("store") { try { Clock.sleep(1.hour) } finally { Clock.sleep(50.millis); println("store: closed") } }
          spawn("orders") { try { Clock.sleep(1.hour) } finally { println("orders: closed") } }
          try { scope { fork { try { Clock.sleep(1.hour) } finally { println("fiber: closed") } }; Clock.sleep(20.millis); println("up") } } finally { println("main: closed") }
        }
    """

    @Test
    fun `all finally blocks run, in the order in which a program ends by itself`(@TempDir dir: File) {
        val order = arrayOf("fiber: closed", "main: closed", "orders: closed", "store: closed")
        Running(dir, closing).use { it.up().ask().ends(143, *order) }
        Running(dir, closing).use { it.up().ask("INT").ends(130, *order) }
        Running(dir, closing).use { it.up().ask("HUP").ends(129, *order) }   // the terminal is closed
        Running(dir, closing, "--node", "a").use { it.up().ask().ends(143, *order) }
    }

    private val store = """
        type Msg = Save(n: Int) | Finish(r: Ref[Int])
        fun store(sum: Int): Unit / {Actor[Msg], Actors, Clock} = match receive() {
          Save(n) -> { Clock.sleep(50.millis); store(sum + n) }
          Finish(r) -> send(r, sum)
        }
    """

    @Test
    fun `whoever waits for it can finish what it has`(@TempDir dir: File) = Running(
        dir,
        """
        $store
        fun main() = {
          val s = spawn("store") { store(0) }
          [1, 2, 3, 4, 5, 6, 7, 8].forEach { n -> send(s, Save(n)) }
          println("up")
          waitForStop()
          println(recover({ "saved ${'$'}{ask(s, { r -> Finish(r) }, 5.seconds)}" }) { e: AskError -> "${'$'}{e}" })
        }
        """,
    ).use { it.up().ask().ends(143, "saved 36") }

    @Test
    fun `everybody who waits hears of it, and whoever asks later does so at once`(@TempDir dir: File) = Running(
        dir,
        """
        fun main() = {
          spawn("actor") { waitForStop(); println("actor") }
          timeout(1.millis) { waitForStop() }
          par([1, 2, 3].concat([0]), { n -> if n == 0 { println("up") } else { waitForStop() } })
          waitForStop()
          Clock.sleep(200.millis)
          println("main")
        }
        """,
    ).use { it.up().ask().ends(143, "actor", "main") }

    @Test
    fun `what it ends with is still printed, and the code is that of the signal`(@TempDir dir: File) {
        Running(dir, "fun main() = { println(\"up\"); waitForStop(); exit(\"not saved\", 7) }").use { it.up().ask().ends(143, "not saved") }
        Running(dir, "fun main() = { println(\"up\"); waitForStop(); println((1 / args().size).toString) }").use {
            it.up().ask()
            val (out, code) = it.end()
            assertEquals(143, code)
            assertContains(out.joinToString(), "zero")
        }
    }

    @Test
    fun `a server answers first, and then the rest can end`(@TempDir dir: File) = Running(
        dir,
        """
        fun main() = scope {
          fork { serve(0) { _ -> HttpResponse(200) }; println("served") }
          Clock.sleep(300.millis)
          println("up")
          waitForStop()
          println("main")
        }
        """,
    ).use {
        it.up().ask()
        assertEquals(setOf("served", "main") to 143, it.end().let { (out, code) -> out.toSet() to code })
    }

    /** They all need the time, so they do so at once. */
    @Test
    fun `nothing can hold it up for ever`(@TempDir dir: File) {
        val cleanup = Running(dir, "fun main() = { println(\"up\"); try { Clock.sleep(1.hour) } finally { println(\"cleanup\"); Clock.sleep(1.hour) } }")
        val work = Running(dir, "fun main() = { println(\"up\"); waitForStop(); try { Clock.sleep(1.hour) } finally { println(\"cleanup\") } }")
        val computing = Running(dir, "fun spin(n: Int): Int = if n < 0 { 0 } else { spin(n + 1) }\nfun main() = { println(\"up\"); println(spin(0).toString) }")
        val served = Running(dir, "fun main() = scope { fork { serve(0) { _ -> HttpResponse(200) } }; Clock.sleep(300.millis); println(\"up\"); try { Clock.sleep(1.hour) } finally { println(\"cleanup\") } }")
        val all = listOf(cleanup, work, computing, served)
        try {
            all.forEach { it.up() }
            all.forEach { it.ask() }
            for (p in all) {
                val (out, code, time) = p.end()
                assertEquals((if (p == computing) listOf() else listOf("cleanup")) to 143, out to code)
                assertTrue(time in 9.5..18.0, "it took $time s")
            }
        } finally {
            all.forEach { it.close() }
        }
    }

    @Test
    fun `asked once more, it ends at once`(@TempDir dir: File) {
        val hangs = "fun main() = { println(\"up\"); try { Clock.sleep(1.hour) } finally { println(\"cleanup\"); Clock.sleep(1.hour) } }"
        for ((signal, code) in listOf("INT" to 130, "TERM" to 143)) Running(dir, hangs).use {
            it.up().ask(signal).says("cleanup").ask(signal)   // the same Ctrl-C, by way of somebody else
            Thread.sleep(1_000)
            it.ask(signal).ends(code, "cleanup")
        }
    }

    // ---- Nodes of a simulated cluster ----

    private val lib = """
        $store
        type Seen = Said(text: String) | Lost
        val a = Node("a")
        val b = Node("b")
        val c = Node("c")
        val seen: ActorName[Seen] = actorName("seen")
        fun text(s: Seen): String = match s { Said(t) -> t; Lost -> "lost" }
        fun tell(t: String): Unit / {Actors, Cluster} = match lookup(seen) { Found(r) -> send(r, Said(t)); _ -> () }
        fun since(t: Instant): String / {Clock} = (Clock.now() - t).toMillis.toString
        fun gone(): Unit / {Cluster, Clock} = if nodes() != [b] { Clock.sleep(1.second); gone() }
        fun hears(n: Int): List[String] / {Actor[Seen]} = if n == 0 { [] } else { val t = text(receive()); [t].concat(hears(n - 1)) }
    """

    private fun cluster(nodes: String, body: String, seed: Int = 1, storm: String = "") =
        main("println(Runtime.deterministic($seed).cluster($nodes$storm) { me -> {\n$body\n} }.toString)", lib)

    @Test
    fun `a node that is stopped runs its finally blocks, and can still talk to the others`() = assertEquals(
        """[None, Some(["b: up", "main: closed", "store: closed", "lost"])]""",
        cluster(
            """["a", "b"]""",
            """
            if me == a {
              Clock.sleep(1.second)
              val s = spawn("store") { register(actorName("store"), { _ -> Save(0) }); try { store(0) } finally { Clock.sleep(1.second); tell("store: closed") } }
              try { Clock.sleep(1.hour); [] } finally { tell("main: closed") }
            } else {
              register(seen, { _ -> Lost })
              tell("b: up")
              Clock.sleep(2.seconds)
              match lookup(actorName[Msg]("store")) { Found(s) -> watch(s) { _ -> Lost }; _ -> () }
              stop(a)
              hears(4)
            }
            """,
        ),
    )

    @Test
    fun `the others hear at once that it is gone, and after all that it has sent`() {
        for (seed in 1..40) assertEquals(
            """[None, Some(["1", "2", "3", "gone true"])]""",
            cluster(
                """["a", "b"]""",
                """
                if me == a { try { Clock.sleep(1.hour); [] } finally { [1, 2, 3].forEach { n -> tell(n.toString) } } } else {
                  register(seen, { _ -> Lost })
                  Clock.sleep(1.second)
                  val t = Clock.now()
                  stop(a)
                  val all = hears(3)
                  Clock.sleep(200.millis)
                  all.concat(["gone ${'$'}{nodes() == [b]}"])
                }
                """,
                seed,
            ),
            "seed $seed",
        )
    }

    @Test
    fun `it has ten seconds to finish, and ten more to clean up`() {
        fun ends(body: String) = cluster(
            """["a", "b"]""",
            """
            if me == a { $body } else {
              Clock.sleep(1.second)
              val t = Clock.now()
              stop(a)
              gone()
              since(t)
            }
            """,
        )
        assertEquals("[Some(\"done\"), Some(\"1000\")]", ends("waitForStop(); \"done\""))
        assertEquals("[Some(\"done\"), Some(\"9000\")]", ends("waitForStop(); Clock.sleep(8.seconds); \"done\""))
        assertEquals("[None, Some(\"11000\")]", ends("waitForStop(); Clock.sleep(1.hour); \"done\""))
        assertEquals("[None, Some(\"15000\")]", ends("waitForStop(); try { Clock.sleep(1.hour) } finally { Clock.sleep(4500.millis) }; \"done\""))
        assertEquals("[None, Some(\"21000\")]", ends("waitForStop(); try { Clock.sleep(1.hour) } finally { Clock.sleep(1.hour) }; \"done\""))
        // Nobody waits any more, so there is nothing to finish.
        assertEquals("[None, Some(\"1000\")]", ends("timeout(1.millis) { waitForStop() }; Clock.sleep(1.hour); \"done\""))
        assertEquals("[None, Some(\"11000\")]", ends("try { Clock.sleep(1.hour) } finally { Clock.sleep(1.hour) }; \"done\""))
    }

    @Test
    fun `no message is lost if it waits for the end`() = assertEquals(
        """[Some(36), Some(0)]""",
        cluster(
            """["a", "b"]""",
            """
            if me == a {
              val s = spawn("store") { store(0) }
              [1, 2, 3, 4, 5, 6, 7, 8].forEach { n -> send(s, Save(n)) }
              waitForStop()
              recover({ ask(s, { r -> Finish(r) }, 5.seconds) }) { _: AskError -> -1 }
            } else { Clock.sleep(10.millis); stop(a); 0 }
            """,
        ),
    )

    @Test
    fun `it starts again only once the old one has ended`() = assertEquals(
        """[Some(["new"]), Some(["old closed", "new up"])]""",
        cluster(
            """["a", "b"]""",
            """
            if me == a {
              if Clock.now().sinceEpoch < 1.second { try { Clock.sleep(1.hour) } finally { Clock.sleep(3.seconds); tell("old closed") } } else { Clock.sleep(1.second); tell("new up") }
              ["new"]
            } else {
              register(seen, { _ -> Lost })
              Clock.sleep(500.millis)
              stop(a)
              restart(a)
              restart(a)
              hears(2)
            }
            """,
        ),
    )

    @Test
    fun `a rolling deploy`() {
        for (seed in 1..20) assertEquals(
            "[Some(3), Some(3), Some(3)] 3",
            main(
                """
                var closed = 0
                val r = Runtime.deterministic($seed).cluster(["a", "b", "c", "deploy"]) { me ->
                  if me.name == "deploy" {
                    Clock.sleep(1.second)
                    [a, b, c].forEach { n -> {
                      stop(n)
                      restart(n)
                      Clock.sleep(3.seconds)
                    } }
                    3
                  } else if Clock.now().sinceEpoch < 1.second {
                    try { Clock.sleep(1.hour); 0 } finally { Clock.sleep(500.millis); closed = closed + 1 }
                  } else {
                    Clock.sleep(20.seconds)
                    nodes().filter { n -> n.name != "deploy" }.size
                  }
                }
                println(r.take(3).toString + " " + closed.toString)
                """,
                lib,
            ),
            "seed $seed",
        )
    }

    @Test
    fun `who is asked to end in an unusual moment`() {
        fun ends(a: String, b: String) = cluster("""["a", "b"]""", "if me == a { $a } else { Clock.sleep(1.second); $b; Clock.sleep(40.seconds); nodes().size.toString }")
        val cleans = "try { Clock.sleep(1.hour); \"late\" } finally { Clock.sleep(3.seconds); println(\"closed\") }"
        // By itself, twice, after a crash, and when it has returned already.
        assertEquals("closed\n[None, Some(\"1\")]", ends("try { stop(me); Clock.sleep(1.hour); \"late\" } finally { println(\"closed\") }", "()"))
        assertEquals("closed\n[None, Some(\"1\")]", ends(cleans, "stop(a); stop(a); Clock.sleep(1.second); stop(a)"))
        assertEquals("[None, Some(\"1\")]", ends(cleans, "crash(a); stop(a)"))
        assertEquals("[Some(\"done\"), Some(\"1\")]", ends("\"done\"", "stop(a)"))
        // It crashes meanwhile.
        assertEquals("[None, Some(\"1\")]", ends(cleans, "stop(a); Clock.sleep(1.second); crash(a)"))
        assertEquals("closed\n[Some(\"new\"), Some(\"2\")]", ends("if Clock.now().sinceEpoch < 1.second { $cleans } else { Clock.sleep(1.minute); \"new\" }", "stop(a); restart(a); Clock.sleep(1.second)"))
        assertEquals("[Some(\"new\"), Some(\"2\")]", ends("if Clock.now().sinceEpoch < 1.second { $cleans } else { Clock.sleep(1.minute); \"new\" }", "stop(a); restart(a); Clock.sleep(1.second); crash(a)"))
        // Nobody reaches it, or it stands still and hears of it later.
        assertEquals("closed\n[None, Some(\"1\")]", ends(cleans, "partition(a, b); stop(a)"))
        assertEquals("closed\n[None, Some(\"1\")]", ends(cleans, "freeze(a, 20.seconds); stop(a)"))
        // Its time is up while it stands still, and another one takes its place as soon as it goes on.
        val hangs = "if Clock.now().sinceEpoch < 1.second { try { Clock.sleep(1.hour); \"late\" } finally { Clock.sleep(1.hour) } } else { Clock.sleep(1.minute); \"new\" }"
        assertEquals("[Some(\"new\"), Some(\"2\")]", ends(hangs, "stop(a); restart(a); Clock.sleep(8.seconds); freeze(a, 5.seconds)"))
        // Its work is done, but not that of an actor: that ends as always.
        assertEquals("actor\n[Some(\"done\"), Some(\"1\")]", ends("spawn(\"x\") { try { Clock.sleep(1.hour) } finally { println(\"actor\") } }; waitForStop(); \"done\"", "stop(a)"))
    }

    @Test
    fun `whoever is cancelled does not wait any more`() = assertEquals(
        "[Some(\"None done\"), Some(\"\")]",
        cluster(
            """["a", "b"]""",
            "if me == a { val t = timeout(1.second) { waitForStop() }; race([{ waitForStop(); 1 }, { waitForStop(); 1 }]); try { waitForStop() } finally { waitForStop() }; \"\${t} done\" } else { Clock.sleep(2.seconds); stop(a); \"\" }",
        ),
    )

    @Test
    fun `in storms too`() {
        // Whoever is asked when the storm is over stays away.
        val ends = (1..150).map { seed ->
            cluster(
                """["a", "b", "c"]""",
                """
                val other = match me.name { "a" -> b; "b" -> c; _ -> a }
                var open = 1
                try {
                  if Clock.now().sinceEpoch < 1.minute {
                    Clock.sleep(5.seconds)
                    stop(other)
                    if nextInt(2) == 0 { restart(other) }
                    if nextInt(2) == 0 { timeout(30.seconds) { waitForStop() }; Clock.sleep(nextInt(12).seconds) }
                  }
                  Clock.sleep(3.minutes)
                } finally { Clock.sleep(nextInt(12).seconds); open = 0 }
                open == 0 && nodes().size > 0
                """,
                seed, ", storm = 40.seconds",
            )
        }
        assertEquals(setOf("None", "Some(true)"), ends.flatMap { it.removeSurrounding("[", "]").split(", ") }.toSet())
    }

    // ---- Programs that say so themselves ----

    @Test
    fun `a program can say when the end comes`() = assertEquals(
        "waits\nends\n[\"stop a\"]",
        main(
            """
            handle { println("waits"); waitForStop(); println("ends") } with Shutdown { waitForStop() -> { Clock.sleep(1.millis); resume(()) } }
            var log: List[String] = []
            handle { stop(a) } with Network {
              stop(n) -> { log = log.concat(["stop ${'$'}{n.name}"]); resume(()) }
              partition(x, y) -> resume(())
              heal(x, y) -> resume(())
              crash(n) -> resume(())
              restart(n) -> resume(())
              freeze(n, d) -> resume(())
              shiftClock(n, d) -> resume(())
            }
            println(log.toString)
            """,
            lib,
        ),
    )

    private val network = "partition(_, _) -> resume(()); heal(_, _) -> resume(()); crash(_) -> resume(()); restart(_) -> resume(()); freeze(_, _) -> resume(()); shiftClock(_, _) -> resume(())"

    @Test
    fun `a clause for the end that waits, gives up or fails while others wait for it`() {
        fun ends(clause: String, fails: String = "", run: (String) -> String) = main(
            """
            var open = 0
            handle println(${run("all()")}) with Count { begins(k) -> { open = open + k; resume(()) } }
            println(open.toString)
            """,
            """
            effect Count { begins(k: Int): Unit }
            fun all(): String / {Fiber, Count, Clock$fails} = {
              var n = 0
              handle { par([1, 2, 3]) { _ -> { begins(1); try { waitForStop() } finally { Clock.sleep(1.millis); begins(-1) } } }; "all" } with Shutdown { waitForStop() -> { n = n + 1; Clock.sleep(2.millis); $clause } }
            }
            """,
        )
        for (run in listOf<(String) -> String>({ it }, { "Runtime.deterministic(1).run { $it }" })) {
            assertEquals("all\n0", ends("resume(())", run = run))
            assertEquals("gave up\n0", ends("if n > 1 { \"gave up\" } else { resume(()) }", run = run))
            assertEquals("failed x\n0", ends("if n > 1 { fail(\"x\") } else { resume(()) }", ", Fail[String]") { run("recover({ $it }) { e: String -> \"failed \" + e }") })
        }
    }

    @Test
    fun `whoever is cancelled stops no node, and a clause for it can fail`() {
        assertEquals(
            "[Some(\"1\"), Some(\"2\")]",
            cluster(
                """["a", "b"]""",
                "if me == a { Clock.sleep(3.seconds); \"1\" } else { timeout(1.millis) { Clock.sleep(1.hour); stop(a) }; Clock.sleep(1.second); nodes().size.toString }",
            ),
        )
        assertEquals(
            "failed no\nclosed",
            main(
                "recover({ handle { try { stop(a) } finally { println(\"closed\") } } with Network { stop(_) -> fail(\"no\"); $network } }) { e: String -> println(\"failed \" + e) }",
                lib,
            ).lines().let { l -> listOf(l.first { "failed" in it }, l.first { it == "closed" }).joinToString("\n") },
        )
    }

    @Test
    fun `where nobody would ask`() {
        assertContains(assertFailsWith<Panic> { main("Runtime.deterministic(1).run { waitForStop() }") }.message!!, "stop(node)")
        assertContains(assertFailsWith<Panic> { cluster("[\"a\"]", "stop(b)") }.message!!, "there is no node 'b'")
        assertContains(assertFailsWith<CompileErrors> { Korvai.load("test.krv", "test \"x\" { waitForStop() }") }.errors.single().fix!!, "stop(node)")
        // Its own functions of these names stay what they are.
        assertEquals("1 2", main("println(\"\${stop()} \${waitForStop()}\")", "fun stop(): Int = 1\nfun waitForStop(): Int = 2"))
    }
}

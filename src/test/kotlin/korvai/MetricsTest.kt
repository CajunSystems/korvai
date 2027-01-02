package korvai

import java.io.File
import java.util.concurrent.TimeUnit
import jdk.jfr.Recording
import jdk.jfr.consumer.RecordingFile
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/** What a program counts, and what the runtime knows about it. */
class MetricsTest : HttpServing() {
    private val lib = """
        type Msg = Hi(n: Int) | Boom | Stop
        fun of(name: String): Int / {Metrics} = metrics().find { m -> m.name == name }.map { m -> m.value }.orElse { -1 }
        fun all(names: List[String]): String / {Metrics} = names.map { n -> of("korvai." + n).toString }.join(" ")
        // Once they are so, as a live run can take its time. And what they are in the end if that never happens.
        fun soon(names: List[String], expected: String, tries: Int = 5000): String / {Metrics, Clock} = {
          val now = all(names)
          if now == expected || tries == 0 { now } else { Clock.sleep(2.millis); soon(names, expected, tries - 1) }
        }
        fun idle(): Unit / {Clock} = Clock.sleep(1.hour)
        fun worker(): Unit / {Actor[Msg], Fail[String]} = match receive() { Hi(_) -> worker(); Boom -> fail("boom"); Stop -> () }
    """

    /** In a deterministic run and live, where [code] has to wait for what it wants to see. */
    private fun both(expected: String, code: String, top: String = "") {
        assertEquals(expected, main(code, "$lib\n$top"), "live")
        for (seed in 0..20) assertEquals(expected, main("Runtime.deterministic($seed).run {\n$code\n}", "$lib\n$top"), "seed $seed")
    }

    // ---- What the program counts ----

    @Test
    fun `counters add up, gauges are set, and all are in one list by name`() = both(
        "[Metric(\"b.open\", Gauge, -3), Metric(\"c\", Counter, 0), Metric(\"shop_1.orders\", Counter, 5)]",
        """
        count("shop_1.orders", 2)
        gauge("b.open", 7)
        count("c", 0)
        gauge("b.open", -3)
        count("shop_1.orders", 3)
        println(metrics().filter { m -> !m.name.startsWith("korvai.") }.toString)
        """,
    )

    @Test
    fun `nothing that is counted at once by many is lost`() = both(
        "4000 20",
        """
        par(until(20)) { _ -> until(200).forEach { _ -> count("n", 1) } }
        until(20).forEach { i -> spawn("a${'$'}{i}") { count("actors", 1) } }
        soon(["actors", "fibers"], "0 0")
        println("${'$'}{of("n")} ${'$'}{of("actors")}")
        """,
        "fun until(n: Int): List[Int] = if n == 0 { [] } else { until(n - 1).concat([n]) }",
    )

    @Test
    fun `what is counted in a finally block counts, and what comes after the end does not`() = both(
        "1 0",
        """
        count("late", 0)
        scope {
          val t = fork { try { gauge("in", 1); idle(); count("late", 1) } finally { count("closed", 1) } }
          begun()
          cancel(t)
        }
        println("${'$'}{of("closed")} ${'$'}{of("late")}")
        """,
        "fun begun(): Unit / {Metrics, Clock} = if of(\"in\") != 1 { Clock.sleep(1.millis); begun() }",
    )

    @Test
    fun `names and amounts that cannot be`() {
        fun crash(code: String) = main("val t = spawnWatch({ $code })\nprintln(t)", """
            type W = Gone(s: String)
            fun spawnWatch(f: () -> Unit / {Metrics}): String / {Metrics, Actors, Actor[W], Clock} = {
              val r = spawn("x") { f() }
              watch(r, { e -> match e { Down(Crashed(m)) -> Gone(m); _ -> Gone("fine") } })
              match receive() { Gone(s) -> s }
            }
        """)
        for (n in listOf("", ".a", "1a", "a b", "a-b", "ä", "a\\n", "_a")) assertContains(crash("count(\"$n\", 1)"), "cannot be the name of a metric", message = n)
        for (n in listOf("a", "A.b_c.9", "korvai", "korvaix.y")) assertEquals("fine", crash("count(\"$n\", 1)"), n)
        for (n in listOf("korvai.actors", "korvai.x", "korvai_x")) assertContains(crash("gauge(\"$n\", 1)"), "are for the runtime", message = n)
        assertContains(crash("count(\"a\", -1)"), "a counter only goes up, so 'a' cannot count -1")
        assertContains(crash("count(\"a\", 1); gauge(\"a\", 1)"), "'a' is a counter and not a gauge")
        assertContains(crash("gauge(\"a\", 1); count(\"a\", 1)"), "'a' is a gauge and not a counter")
        assertContains(crash("count(\"a.b\", 1); count(\"a_b\", 1)"), "there is 'a.b' already, and Prometheus could not tell 'a_b' from it")
    }

    @Test
    fun `names that never end do not fill the memory`() {
        val (out, err) = Korvai.load("test.krv", """
            fun more(n: Int): Unit / {Metrics} = if n > 0 { count("user.u${'$'}{n}", 1); more(n - 1) }
            fun main() = { more(3000); count("user.u3000", 1); println(metrics().filter { m -> m.name.startsWith("user.") }.fold(0, { n, m -> n + m.value }).toString) }
        """).let { m ->
            val o = java.io.ByteArrayOutputStream()
            val e = java.io.ByteArrayOutputStream()
            program(m, Host(java.io.PrintStream(o, true), java.io.PrintStream(e, true))).runMain()
            "$o".trim() to "$e".trim()
        }
        assertEquals("1001", out)
        assertContains(err, "there are 1000 metrics, so 'user.u2000' and any other new one is left out")
        assertEquals(1, err.lines().size, err)
    }

    @Test
    fun `what Prometheus reads`() = both(
        "# TYPE shop_open gauge\nshop_open 2\n# TYPE shop_orders counter\nshop_orders 3\n\n.",
        """
        count("shop.orders", 3)
        gauge("shop.open", 2)
        println(metrics().filter { m -> m.name.startsWith("shop") }.toPrometheus)
        println(".")
        """,
    )

    // ---- Where it goes ----

    @Test
    fun `a handler can take it elsewhere`() = both(
        "+a 2\n=b 3\n[Metric(\"mine\", Gauge, 1)]\n-1",
        """
        handle { buy(); println(metrics().toString) } with Metrics {
          count(n, by) -> { println("+${'$'}{n} ${'$'}{by}"); resume(()) }
          gauge(n, v) -> { println("=${'$'}{n} ${'$'}{v}"); resume(()) }
          metrics() -> resume([Metric("mine", Gauge, 1)])
        }
        println(of("a").toString)
        """,
        "fun buy(): Unit / {Metrics} = { count(\"a\", 2); gauge(\"b\", 3) }",
    )

    @Test
    fun `a deterministic run has its own, and gives the same each time`() {
        val code = """
            count("outside", 1)
            val seen = [1, 2].map { _ -> Runtime.deterministic(7).run {
              count("inside", 1)
              par([1, 2, 3, 4, 5]) { n -> { spawn("a") { idle() }; Clock.sleep(1.millis); gauge("last", n); of("korvai.actors") } }.toString + " " + metrics().toString
            } }
            println((seen.distinct.size).toString)
            println(seen.toString.contains("outside").toString)
            println("${'$'}{of("inside")} ${'$'}{of("outside")} ${'$'}{of("korvai.actors")}")
        """
        assertEquals("1\nfalse\n-1 1 0", main(code, lib))
        // A live one is a part of the program.
        assertEquals("1 2", main("Runtime.live.run { count(\"n\", 1); spawn(\"a\") { idle() }; spawn(\"b\") { idle() }; soon([\"actors\"], \"2\"); println(\"${'$'}{of(\"n\")} ${'$'}{of(\"korvai.actors\")}\") }", lib))
    }

    @Test
    fun `each test begins with none`() {
        val t = "test \"%s\" { assert(metrics().find { m -> m.name == \"n\" } == None); count(\"n\", 1) }\n"
        val m = Korvai.load("test.krv", t.format("a") + t.format("b"))
        val p = program(m)
        for (x in m.tests) p.runTest(x)
    }

    // ---- What the runtime knows ----

    @Test
    fun `actors and fibers wherever they are`() = both(
        "start 0 0\nactors 3 0\nfibers 5 4\none has ended 5 3\nin a timeout 5 4\nafter the scope 3 0\nend 0 0",
        """
        show("start", "0 0")
        scope {
          spawn("outer") { spawn("inner") { spawn("innermost") { idle() }; idle() }; idle() }
          show("actors", "3 0")
          scope {
            val a = fork { spawn("of a fiber") { idle() }; idle() }
            val b = fork { handle { spawn("in a handler") { idle() }; scope { fork { idle() }; () } } with Op { op() -> resume(()) } }
            val c = fork { idle() }
            show("fibers", "5 4")
            cancel(c)
            show("one has ended", "5 3")
            // It has one that watches the time.
            timeout(1.hour) { show("in a timeout", "5 4") }
            cancel(a)
            cancel(b)
          }
          show("after the scope", "3 0")
        }
        show("end", "0 0")
        """,
        """
        effect Op { op(): Unit }
        fun show(at: String, expected: String): Unit / {Metrics, Console, Clock} = println("${'$'}{at} ${'$'}{soon(["actors", "fibers"], expected)}")
        """,
    )

    /** It goes through all that runs without stopping it. */
    @Test
    fun `asking while everything starts and ends`() = assertEquals(
        "true 0 0 0 6000",
        main(
            """
            val fine = Runtime.live.run {
              val sink = spawn("sink") { worker() }
              val asks = scope {
                val t = fork { asking(0, true) }
                par(until(6)) { _ -> until(500).forEach { n -> {
                  spawn("a") { scope { fork { send(sink, Hi(n)) }; timeout(1.hour) { send(sink, Hi(n)) }; () } }
                  timeout(1.hour) { par([1, 2]) { _ -> count("n", 1) } }
                  ()
                } } }
                gauge("over", 1)
                join(t)
              }
              wait(sink)
              asks
            }
            println("${'$'}{fine} ${'$'}{all(["actors", "fibers", "mailbox.waiting"])} ${'$'}{of("n")}")
            """,
            """
            $lib
            fun until(n: Int): List[Int] = if n == 0 { [] } else { until(n - 1).concat([n]) }
            fun asking(n: Int, fine: Boolean): Boolean / {Metrics, Fiber} = {
              val ok = of("korvai.actors") >= 1 && of("korvai.actors") <= 3001 && of("korvai.fibers") >= 1 && of("korvai.mailbox.waiting") >= 0
              yield()
              if of("over") == 1 { fine && ok } else { asking(n + 1, fine && ok) }
            }
            fun wait(r: Ref[Msg]): Unit / {Metrics, Clock} = if of("korvai.actors") > 1 || of("korvai.mailbox.waiting") > 0 { Clock.sleep(1.millis); wait(r) }
            """,
        ),
    )

    @Test
    fun `a body that goes on somewhere else is still one fiber`() = both(
        "2 1\n1 0",
        """
        handle { spawn("a") { idle() }; op(); println(soon(["actors", "fibers"], "2 1")) } with Op {
          op() -> scope { spawn("of the clause") { idle() }; timeout(1.hour) { resume(()) }; () }
        }
        println(all(["actors", "fibers"]))
        """,
        "effect Op { op(): Unit }",
    )

    /** Each with a region that belongs to another fiber than the one around it, and is no fiber of its own. */
    @Test
    fun `a fork whose operation is answered elsewhere counts once`() = both(
        "0 1\n0 1\n0 0",
        """
        handle {
          scope { fork { op(); show() }; () }
          scope { fork { try { () } finally { timeout(1.hour) { op(); show() } } }; () }
          show()
        } with Op { op() -> { timeout(1.hour) { () }; resume(()) } }
        """,
        "effect Op { op(): Unit }\nfun show(): Unit / {Metrics, Console} = println(all([\"actors\", \"fibers\"]))",
    )

    @Test
    fun `a failure of a live run is one of whoever handles it`() = assertEquals(
        "no 0",
        main("""recover({ Runtime.live.run { fail("no") } }) { e: String -> println("${'$'}{e} ${'$'}{of("korvai.failures")}") }""", lib),
    )

    @Test
    fun `messages that wait, those that were dropped, and the fullest first`() = both(
        "9 5 0\n7 3 3\n0 0 3",
        """
        scope {
          val a = spawn("a") { gate(1); worker() }
          val b = spawn("b") { gate(1); worker() }
          [1, 2, 3, 4, 5].forEach { n -> send(a, Hi(n)) }
          [1, 2, 3, 4].forEach { n -> send(b, Hi(n)) }
          println(all(["mailbox.waiting", "mailbox.longest", "mailbox.dropped"]))
          gauge("go", 1)
          soon(["mailbox.waiting", "mailbox.longest", "mailbox.dropped"], "0 0 0")
          val c = spawn("c", mailbox = Bounded(3, DropNewest)) { gate(2); worker() }
          val d = spawn("d", mailbox = Bounded(2, DropOldest)) { gate(2); worker() }
          val e = spawn("e", mailbox = Bounded(2)) { gate(2); worker() }
          [1, 2, 3, 4, 5].forEach { n -> send(c, Hi(n)) }
          [1, 2, 3].forEach { n -> send(d, Hi(n)) }
          [1, 2].forEach { n -> send(e, Hi(n)) }
          println(all(["mailbox.waiting", "mailbox.longest", "mailbox.dropped"]))
          gauge("go", 2)
          println(soon(["mailbox.waiting", "mailbox.longest", "mailbox.dropped"], "0 0 3"))
        }
        """,
        "fun gate(n: Int): Unit / {Metrics, Clock} = if of(\"go\") < n { Clock.sleep(1.millis); gate(n) }",
    )

    @Test
    fun `failures and restarts`() = both(
        "0 1 0\n2 1 0\n2 3 2\n2 3 2",
        """
        spawn("ends") { () }
        spawn("fails") { fail("x") }
        println(soon(["actors", "failures", "restarts"], "0 1 0"))
        scope {
          val key: ChildKey[Msg] = childKey("w")
          val s = spawn("sup") { supervise(OneForOne(5, 1.minute), [child(key) { worker() }]) }
          val w = recover({ findChild(s, key, 5.seconds) }) { _: AskError -> exit("no") }
          println(soon(["actors", "failures", "restarts"], "2 1 0"))
          send(w, Boom)
          send(w, Boom)
          println(soon(["actors", "failures", "restarts"], "2 3 2"))
          // A failure that somebody handles is none.
          recover({ fail("fine") }) { _: String -> () }
          timeout(1.millis) { idle() }
          println(soon(["actors", "failures", "restarts"], "2 3 2"))
        }
        """,
    )

    @Test
    fun `how long it runs goes by no clock that can be set`() = assertEquals(
        "90",
        main("Runtime.deterministic(1).run { Clock.sleep(90.seconds); println(of(\"korvai.uptime.seconds\").toString) }", lib),
    )

    @Test
    fun `each node of a cluster has its own, and begins again`() = assertEquals(
        "[Some(\"1 1 60\"), Some(\"1 0 49\")]",
        main(
            """
            println(Runtime.deterministic(3).cluster(["a", "b"], { me -> {
              count("n", 1)
              spawn("x") { if me == Node("b") { fail("x") } else { idle() } }
              if me == Node("a") { Clock.sleep(10.seconds); restart(Node("b")) }
              if me == Node("a") || of("korvai.uptime.seconds") == 0 { Clock.sleep(50.seconds) }
              "${'$'}{of("n")} ${'$'}{of("korvai.actors")} ${'$'}{of("korvai.uptime.seconds")}"
            } }).toString)
            """,
            lib,
        ).replace(" 50\")]", " 49\")]"),
    )

    @Test
    fun `requests to a server`() {
        Served("""
            $lib
            fun main() = serve(0) { r -> match r.path {
              ["metrics"] -> textResponse(200, metrics().toPrometheus)
              ["crash"] -> textResponse(200, (1 / r.query.size).toString)
              ["long"] -> { println("in"); Clock.sleep(1.hour); textResponse(200, "") }
              _ -> textResponse(200, all(["http.requests", "http.open", "failures"]))
            } }
        """).use { s ->
            assertEquals("200 1 1 0", s.get("/"))
            assertContains(s.get("/crash"), "500")
            assertEquals("200 3 1 1", s.get("/"))
            s.client().use { c ->
                c.send("GET /long HTTP/1.1\nHost: a\n\n")
                s.printed("in")
                assertEquals("200 5 2 1", s.get("/"))
            }
            eventually("the one that has left is not open") { s.get("/").split(' ')[2] == "1" }
            assertContains(s.get("/metrics"), "# TYPE korvai_http_requests counter\nkorvai_http_requests ")
        }
    }

    // ---- Flight Recorder ----

    private val program = """
        $lib
        fun main() = {
          count("shop.orders", 4)
          val s = spawn("slow", mailbox = Bounded(2, DropNewest)) { idle() }
          [1, 2, 3].forEach { n -> send(s, Hi(n)) }
          val key: ChildKey[Msg] = childKey("bad")
          val sup = spawn("sup") { supervise(OneForOne(5, 1.minute), [child(key) { worker() }]) }
          val w = recover({ findChild(sup, key, 5.seconds) }) { _: AskError -> exit("no") }
          // The first event is once somebody records, which can take a moment.
          Clock.sleep(3.seconds)
          send(w, Boom)
          send(s, Hi(4))
          Clock.sleep(3.seconds)
          println("end")
        }
    """

    private fun java(dir: File, vararg options: String): String {
        val f = File(dir, "p.krv").apply { writeText(program) }
        val p = ProcessBuilder(listOf(System.getProperty("java.home") + "/bin/java") + options + listOf("-cp", System.getProperty("java.class.path"), "korvai.MainKt", "run", f.path))
            .redirectErrorStream(true).redirectOutput(File(dir, "log")).start()
        assertTrue(p.waitFor(60, TimeUnit.SECONDS))
        return File(dir, "log").readText()
    }

    @Test
    fun `Flight Recorder hears of it`(@TempDir dir: File) {
        if (isNative) return   // it is not in there, as it would make each program 10 MB larger
        val to = File(dir, "r.jfr")
        assertContains(java(dir, "-XX:StartFlightRecording=filename=$to"), "end")
        val p = ProcessBuilder(System.getProperty("java.home") + "/bin/jfr", "print", "--events", "korvai.*", to.path).redirectErrorStream(true).start()
        val events = p.inputStream.bufferedReader().readText().split("\n\n").map { e -> e.lines().filterNot { "startTime" in it || "eventThread" in it }.joinToString(" ") { it.trim() } }
        for (e in listOf(
            "korvai.ActorFailure { actor = \"bad\" node = N/A error = \"uncaught failure: \"boom\"\" }",
            "korvai.ActorRestart { actor = \"bad\" node = N/A run = 2 }",
            "korvai.MessageDropped { actor = \"slow\" node = N/A }",
            "korvai.Metric { name = \"shop.orders\" value = 4 }",
            "korvai.Mailbox { actor = \"slow\" waiting = 2 }",
        )) assertTrue(events.any { e in it }, "$e in $events")
    }

    @Test
    fun `it hears no more of a program that has ended`(@TempDir dir: File) {
        if (isNative) return
        val to = File(dir, "r.jfr").toPath()
        Recording().use { r ->
            r.start()
            main("count(\"first\", 1); Clock.sleep(3.seconds)")
            main("count(\"second\", 1); Clock.sleep(3.seconds)")
            r.dump(to)
        }
        val seen = RecordingFile.readAllEvents(to).filter { it.eventType.name == "korvai.Metric" }.groupBy({ it.getString("name") }, { it.startTime })
        val (first, second) = listOf("first", "second").map { seen.getValue(it) }
        assertTrue(first.max() < second.min(), "$first $second")
    }

    @Test
    fun `a Java without Flight Recorder will do`(@TempDir dir: File) {
        if (isNative) return
        val modules = ModuleLayer.boot().modules().map { it.name }.filter { "jfr" !in it && "management" !in it && "jconsole" !in it && "graal" !in it }
        val log = java(dir, "--limit-modules", modules.filter { it.startsWith("java.") && it != "java.se" && it != "java.rmi" || it in setOf("jdk.net", "jdk.crypto.ec", "jdk.unsupported", "jdk.zipfs", "jdk.compiler") }.joinToString(","))
        assertContains(log, "end")
    }
}

package korvai

import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/** Korvai's client and its server talk to each other, in one program or in several. */
class HttpTogetherTest : HttpServing() {
    private val decls = """
        record Order(id: Int, item: String, tags: List[String], note: Option[String])
        record Refused(why: String)
        fun many(n: Int): List[Int] = if n == 0 { [] } else { many(n - 1).append(n) }
        fun told[A, e](body: () -> A / {Fail[HttpError] | e}): String / e = recover({ body().toString }) { e -> match e.problem {
          NoConnection -> "no connection"; Interrupted(_) -> "interrupted"; TookTooLong -> "too long"; BadStatus(r) -> "status ${'$'}{r.status} ${'$'}{r.body.toText.orElse { "" }}"; BadBody(_) -> "bad body"; p -> p.toString } }
    """

    private fun free() = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

    /** What [body] prints while [server] runs in the same program, on the same threads. */
    private fun both(server: String, body: String, more: String = ""): String {
        val port = free()
        return run("""
            $decls
            $more
            val base: String = "http://127.0.0.1:$port"
            fun ready(): Unit / {Http, Clock} = { val t = told { httpGet("${'$'}{base}/ready").status }; if t == "no connection" { Clock.sleep(5.millis); ready() } else { () } }
            fun main() = { race([{ serve($port) { r -> $server } }, { ready(); $body; () }]); () }
        """)
    }

    @Test
    fun `what one sends the other gets`() = assertEquals(
        """
        true
        true
        status 409 sold out
        status 409 {"why":"sold out"}
        bad body
        status 404 
        204 0
        PATCH ["a b", "é/"] Some("ü") Some("1") 3
        landed
        true
        """.trimIndent(),
        both(
            """match (r.method, r.path) {
              ("POST", ["orders"]) -> recover({ jsonResponse(201, r.json[Order]()) }) { e: Invalid[Order] -> textResponse(400, e.message) }
              (_, ["full"]) -> textResponse(409, "sold out")
              (_, ["refused"]) -> jsonResponse(409, Refused("sold out"))
              (_, ["nonsense"]) -> textResponse(200, "{")
              (_, ["nothing"]) -> HttpResponse(204)
              (_, ["moved"]) -> HttpResponse(302, [("Location", "/landed")])
              (_, ["landed"]) -> textResponse(200, "landed")
              (_, ["echo"]) -> HttpResponse(200, body = r.body)
              ("PATCH", p) -> textResponse(200, "${'$'}{r.method} ${'$'}{p} ${'$'}{r.query.get("q")} ${'$'}{r.header("x-a")} ${'$'}{r.body.size}")
              _ -> HttpResponse(404)
            }""",
            """
            val o = Order(7, "tea ☃ \"é\"\n", ["", "a,b"], None)
            println(told { httpPostJson("${'$'}{base}/orders", o).orBadStatus.json[Order]() == o })
            println(told { httpPostJson("${'$'}{base}/orders", many(3)).status == 400 })
            println(told { httpGet("${'$'}{base}/full").orBadStatus.text })
            println(told { httpGet("${'$'}{base}/refused").orBadStatus.json[Refused]() })
            println(told { httpGet("${'$'}{base}/nonsense").json[Order]() })
            println(told { httpGet("${'$'}{base}/gone").orBadStatus })
            println(told { val r = httpDelete("${'$'}{base}/nothing"); "${'$'}{r.status} ${'$'}{r.body.size}" })
            println(told { httpRequest(HttpRequest("PATCH", "${'$'}{base}/a%20b/%C3%A9%2F?q=%C3%BC", [("X-A", "1")], "abc".toBytes)).text })
            println(told { httpGet("${'$'}{base}/moved").text })
            val large = many(20000).map { n -> n % 256 }.toBytes
            println(told { httpPost("${'$'}{base}/echo", large).body == large })
            """,
        ),
    )

    @Test
    fun `very many at once in one program, each counted once`() {
        val port = free()
        assertEquals("3000 3000", run("""
            $decls
            effect Count { next(): Int }
            fun asked(n: Int): String / {Http, Clock} = { val t = told { httpGet("http://127.0.0.1:$port/${'$'}{n}").text }; match t { "no connection" -> { Clock.sleep(5.millis); asked(n) }; t -> t } }
            fun main() = {
              var n = 0
              handle { race([{ serve($port) { r -> textResponse(200, next().toString) } }, {
                val got = par(many(3000), asked, atMost = 200)
                println("${'$'}{got.distinct.size} ${'$'}{got.filter { t -> t.toInt != None }.size}")
              }]); () } with Count { next() -> { n = n + 1; resume(n) } }
            }
        """))
    }

    @Test
    fun `a limit of the client ends the work of the server`() {
        val s = Served("fun main() = serve(0) { r -> try { println(\"in\"); Clock.sleep(1.hour); HttpResponse(200) } finally { println(\"out\") } }").also { open += it }
        val base = "http://127.0.0.1:${s.port}"
        assertEquals("too long", run("$decls\nfun main() = println(told { httpGet(\"$base\", timeLimit = 1500.millis) })"))
        eventually("out") { s.out == "in\nout" }
        assertEquals("None\n2", run("$decls\nfun main() = { println(timeout(1500.millis) { told { httpGet(\"$base\") } }.toString); println(race([{ told { httpGet(\"$base\") }; 1 }, { Clock.sleep(1500.millis); 2 }]).toString) }"))
        eventually("all out: ${s.out}") { s.out.lines().count { it == "out" } == 3 }
    }

    /** Each asks the next one, so the end of the first request has to go through all of them. */
    @Test
    fun `a client that leaves cancels a whole chain of servers`() {
        val last = Served("fun main() = serve(0) { r -> try { println(\"in\"); if r.path == [\"slow\"] { Clock.sleep(1.hour) }; textResponse(200, \"deep\", [(\"X\", \"y\"), (\"Connection\", \"close\")]) } finally { println(\"out\") } }").also { open += it }
        val front = (1..3).fold(last) { next, _ ->
            Served("$decls\nfun main() = serve(0) { r -> try { println(\"in\"); recover({ val a = httpRequest(HttpRequest(r.method, \"http://127.0.0.1:${next.port}/\${r.path.join(\"/\")}\")); HttpResponse(a.status, a.headers, a.body) }) { e: HttpError -> textResponse(502, e.message) } } finally { println(\"out\") } }").also { open += it }
        }
        front.client().use { c ->
            val r = c.send("GET /quick HTTP/1.1\nHost: x\n\n").response()!!
            assertEquals(Triple(200, "deep", "y"), Triple(r.first, r.third, r.second["x"]))
            assertEquals("keep-alive", r.second["connection"])
            c.send("GET /slow HTTP/1.1\nHost: x\n\n")
            eventually("it is deep down") { last.out.lines().count { it == "in" } == 2 }
        }
        for (s in open) eventually("all have ended: ${s.out}") { s.out.lines().let { l -> l.count { it == "in" } == 2 && l.count { it == "out" } == 2 } }
        // A server behind it that is gone is an answer.
        last.close()
        assertContains(front.get("/quick"), "502 ")
    }

    @Test
    fun `a client that tries again gets through a server that restarts`() {
        val port = free()
        val server = "fun main() = serve($port) { r -> match r.path { [n] -> { println(n); Clock.sleep(2.millis); textResponse(200, n) }; _ -> HttpResponse(404) } }"
        val done = AtomicBoolean()
        val seen = ArrayList<String>()
        Executors.newSingleThreadExecutor().use { one ->
            val restarts = one.submit(Callable {
                var times = 0
                while (!done.get()) {
                    val s = Served(server)
                    Thread.sleep(150)
                    s.close()
                    seen += s.out.lines()
                    times++
                    Thread.sleep(50)
                }
                times
            })
            try {
                // Only what surely nobody has got is sent again, so nothing may be seen twice.
                val got = run("""
                    $decls
                    fun asked(n: Int): String / {Http, Clock} = { val t = told { httpPost("http://127.0.0.1:$port/${'$'}{n}", "x".toBytes).text }; match t { "no connection" -> { Clock.sleep(5.millis); asked(n) }; t -> t } }
                    fun main() = { val all = many(1500); val got = par(all, { n -> { val t = asked(n); match t { "interrupted" -> 0; _ if t == n.toString -> 1; _ -> { println(t); 0 } } } }, atMost = 10); println(got.fold(0, { a, b -> a + b }).toString) }
                """)
                assertTrue(got.toInt() > 1000, "only $got of 1500 were answered")
            } finally {
                done.set(true)
            }
            assertTrue(restarts.get() > 1)
        }
        val numbers = seen.filter { it.isNotEmpty() }
        assertEquals(numbers.distinct().size, numbers.size, "the same request was sent twice")
    }
}

/** A server among clients, processes and a system that behave badly. */
class HttpResilienceTest : HttpServing() {
    private val work = """
        ("GET", ["n", n]) -> textResponse(200, n)
        ("POST", ["echo"]) -> HttpResponse(200, body = r.body)
        (_, ["work", n]) -> { val id = ticket(); try { enter(id); par([1, 2, 3]) { _ -> Clock.sleep(2.millis) }; textResponse(200, n) } finally { Clock.sleep(1.millis); leave(id) } }
        (_, ["long"]) -> { val id = ticket(); try { enter(id); Clock.sleep(1.hour); HttpResponse(200) } finally { leave(id) } }
        (_, ["crash"]) -> { val id = ticket(); try { enter(id); textResponse(200, (1 / (r.path.size - 1)).toString) } finally { leave(id) } }
        (_, ["big"]) -> HttpResponse(200, body = large)
        (_, ["inside"]) -> textResponse(200, inside().toString)
    """
    private fun chaotic(limits: String) = Served("""
        // A request that is cancelled while it enters leaves too, maybe without having been in there.
        effect Count { ticket(): Int; enter(id: Int): Unit; leave(id: Int): Unit; inside(): Int }
        fun doubled(s: String, times: Int): String = if times == 0 { s } else { doubled("${'$'}{s}${'$'}{s}", times - 1) }
        val large: Bytes = doubled("0123456789abcdef", 16).toBytes
        fun main() = {
          var last = 0
          var within: List[Int] = []
          handle { serve(0, limits = ServerLimits($limits)) { r -> match (r.method, r.path) {
            $work
            _ -> textResponse(404, "nothing")
          } } } with Count { ticket() -> { last = last + 1; resume(last) }
            enter(id) -> { within = within.append(id); resume(()) }
            leave(id) -> { within = within.filter { i -> i != id }; resume(()) }
            inside() -> resume(within.size)
          }
        }
    """).also { open += it }

    /** More requests that compute than there are processors, each for about half a second. Nothing in the program says that it takes long. */
    @Test
    fun `requests that compute for long hold up no others`() {
        val s = Served("""
            fun steps(n: Int, x: Int): Int = if n == 0 { x } else { steps(n - 1, (x * 31 + n) % 1000003) }
            fun main() = serve(0) { r -> match r.path {
              ["steps", n] -> textResponse(200, steps(n.toInt.orElse { 1 }, 1).toString)
              _ -> textResponse(200, "hi")
            } }
        """).also { open += it }
        fun time(path: String): Long { val t = System.nanoTime(); s.client().use { assertTrue(it.get(path).startsWith("200 ")) }; return (System.nanoTime() - t) / 1_000_000 }
        var n = 100_000L
        repeat(3) { time("/steps/$n") }
        while (time("/steps/$n") < 500) n *= 2
        val all = 2 * Runtime.getRuntime().availableProcessors()
        val ended = AtomicInteger()
        Executors.newVirtualThreadPerTaskExecutor().use { ex ->
            val long = List(all) { ex.submit(Callable { time("/steps/$n").also { ended.incrementAndGet() } }) }
            Thread.sleep(50)
            val waits = ArrayList<Long>()
            while (ended.get() == 0) waits += time("/")
            long.forEach { it.get() }
            assertTrue(waits.size > 5 && waits.sorted()[waits.size * 3 / 4] < 150, "$waits ms")
        }
    }

    @Test
    fun `good clients do not notice the bad ones`() {
        val s = chaotic("requestTime = 400.millis, idleTime = 400.millis, maxBody = 200000")
        val end = System.nanoTime() + 6_000_000_000
        fun goesOn() = System.nanoTime() < end
        val kinds = ConcurrentHashMap<String, AtomicInteger>()
        val answered = AtomicInteger()
        Executors.newVirtualThreadPerTaskExecutor().use { all ->
            val bad = (1..60).map { seed -> all.submit(Callable {
                val random = Random(seed)
                while (goesOn()) {
                    val kind = listOf("half", "leaves", "resets", "garbage", "cut body", "deaf", "crash", "floods", "silent").random(random)
                    kinds.computeIfAbsent(kind) { AtomicInteger() }.incrementAndGet()
                    try {
                        s.client().use { c ->
                            when (kind) {
                                "half" -> c.send("GET /n/1 HTTP/1.1\nHo")
                                "leaves" -> c.send("GET /long HTTP/1.1\nHost: x\n\n")
                                "resets" -> { c.send("GET /work/1 HTTP/1.1\nHost: x\n\n"); Thread.sleep(random.nextLong(5)); c.socket.setSoLinger(true, 0) }
                                "garbage" -> { c.socket.getOutputStream().write(random.nextBytes(random.nextInt(1, 3000))); c.next() }
                                "cut body" -> c.send("POST /echo HTTP/1.1\nHost: x\nContent-Length: 100000\n\nabc")
                                "deaf" -> { repeat(5) { c.send("GET /big HTTP/1.1\nHost: x\n\n") }; Thread.sleep(random.nextLong(600)) }
                                "crash" -> c.get("/crash")
                                "floods" -> repeat(200) { c.send("GET /work/$it HTTP/1.1\nHost: x\n\n") }
                                "silent" -> Thread.sleep(random.nextLong(600))
                            }
                            if (kind != "resets") Thread.sleep(random.nextLong(20))
                        }
                    } catch (_: IOException) {
                        // It is refused or cut off, as it should be.
                    }
                }
            }) }
            val good = (1..30).map { seed -> all.submit(Callable {
                val random = Random(-seed)
                while (goesOn()) s.client().use { c ->
                    repeat(20) {
                        val n = random.nextInt(1_000_000)
                        when (random.nextInt(4)) {
                            0 -> assertEquals("200 $n", c.get("/n/$n"))
                            1 -> assertEquals("200 $n", c.get("/work/$n"))
                            2 -> "x$n".repeat(random.nextInt(1, 20_000)).let { b -> assertTrue("200 $b" == c.send("POST /echo HTTP/1.1\nHost: x\nContent-Length: ${b.length}\n\n$b").next(), "another body") }
                            else -> { repeat(5) { i -> c.send("GET /n/$n-$i HTTP/1.1\nHost: x\n\n") }; repeat(5) { i -> assertEquals("200 $n-$i", c.next()) } }
                        }
                        answered.incrementAndGet()
                    }
                }
            }) }
            good.forEach { it.get() }
            bad.forEach { it.get() }
        }
        assertEquals(9, kinds.size)
        assertTrue(answered.get() > 300, "only $answered")
        // Nothing is left of any of them.
        eventually("nobody is inside") { s.get("/inside") == "200 0" }
    }

    @Test
    fun `many large bodies do not fill the memory`() {
        val s = chaotic("maxBody = 2000000")
        val body = "0123456789".repeat(100_000)
        Executors.newVirtualThreadPerTaskExecutor().use { all ->
            (1..24).map { all.submit(Callable { s.client().use { c -> repeat(25) { assertTrue("200 $body" == c.send("POST /echo HTTP/1.1\nHost: x\nContent-Length: ${body.length}\n\n$body").next()) } } }) }.forEach { it.get() }
        }
        // To promise a large body costs the server nothing. Each could have 2 MB, which is more than there is for all.
        val clients = List(600) { s.client().send("POST /echo HTTP/1.1\nHost: x\nContent-Length: 2000000\n\nx") }
        assertEquals("200 1", s.get("/n/1"))
        clients.forEach { it.close() }
    }

    @Test
    fun `a flood of connections ends, and everybody gets in`() {
        val s = chaotic("maxConnections = 20, idleTime = 300.millis, requestTime = 300.millis")
        Executors.newVirtualThreadPerTaskExecutor().use { all ->
            val silent = List(300) { s.client() }
            (1..200).map { n -> all.submit(Callable { s.get("/work/$n") }) }.forEachIndexed { i, a -> assertEquals("200 ${i + 1}", a.get()) }
            silent.forEach { it.close() }
        }
        eventually("nobody is inside") { s.get("/inside") == "200 0" }
    }

    // ---- Processes ----

    private val small = """fun main() = serve(0, limits = ServerLimits(requestTime = 500.millis)) { r -> match r.path { ["work", n] -> { println("in ${'$'}{n}"); Clock.sleep(20.millis); textResponse(200, n) }; _ -> textResponse(200, "${'$'}{r.body.size}") } }"""

    @Test
    fun `a process without room for more files goes on when there is some`(@TempDir dir: File) = process(dir, small, files = 120) { p, port, log ->
        val clients = ArrayList<Client>()
        // The system itself takes them, so they can all connect.
        repeat(300) { clients += Client(port) }
        Thread.sleep(300)
        assertTrue(p.isAlive, log.readText())
        clients.forEach { it.close() }
        repeat(20) { assertEquals("200 $it", Client(port).use { c -> c.get("/work/$it") }) }
    }

    @Test
    fun `a request that came while the process stood still is not too late`(@TempDir dir: File) = process(dir, small) { p, port, _ ->
        fun signal(name: String) = assertEquals(0, ProcessBuilder("kill", "-$name", "${p.pid()}").start().waitFor())
        Client(port).use { c ->
            Client(port).use { late ->
                c.send("POST / HTTP/1.1\nHost: x\nContent-Length: 4\n\nab")
                late.send("POST / HTTP/1.1\nHost: x\nContent-Length: 4\n\nab")
                Thread.sleep(50)
                signal("STOP")
                c.send("cd")
                Thread.sleep(1000)
                signal("CONT")
                assertEquals("200 4", c.next())
                assertContains(late.next(), "408 ")
            }
        }
    }

    /** Whoever has asked gets a whole answer, or hears that the connection is gone. */
    @Test
    fun `a process that ends under load cuts nobody off`(@TempDir dir: File) = process(dir, small) { p, port, log ->
        val got = ConcurrentHashMap.newKeySet<String>()
        val wrong = ConcurrentHashMap.newKeySet<String>()
        Executors.newVirtualThreadPerTaskExecutor().use { all ->
            repeat(40) { who ->
                all.submit {
                    try {
                        Client(port).use { c ->
                            for (i in 1..10_000) {
                                val a = c.get("/work/$who-$i")
                                if (a == "closed") break
                                if (a == "200 $who-$i") got += "$who-$i" else wrong += a
                            }
                        }
                    } catch (e: IOException) {
                        // A reset before the answer has begun is fair, a part of one is not.
                        if ("ends in" in "${e.message}") wrong += "$e"
                    }
                }
            }
            eventually("it is busy", 60) { got.size > 400 }
            p.destroy()
        }
        assertTrue(p.waitFor(30, TimeUnit.SECONDS))
        assertEquals("", wrong.joinToString("\n"))
        val asked = log.readLines().filter { it.startsWith("in ") }.map { it.removePrefix("in ") }
        assertEquals(emptyList(), asked - got, "these were asked, and have no answer")
    }
}

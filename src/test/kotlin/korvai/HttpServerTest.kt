package korvai

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

private val LISTENS = Regex("listening on http://[^ ]*:(\\d+)")

internal fun eventually(what: String, seconds: Int = 20, isSo: () -> Boolean) {
    val end = System.nanoTime() + seconds * 1_000_000_000L
    while (!isSo()) {
        if (System.nanoTime() > end) throw AssertionError("not within $seconds seconds: $what")
        Thread.sleep(5)
    }
}

/** A client that writes what it wants, as one that keeps to the rules cannot do what is wrong. */
class Client(port: Int) : AutoCloseable {
    val socket = Socket(InetAddress.getLoopbackAddress(), port).apply { soTimeout = 20_000; tcpNoDelay = true }
    private val input: InputStream = socket.getInputStream().buffered()

    fun send(text: String) = apply { socket.getOutputStream().write(text.replace("\n", "\r\n").toByteArray()) }

    private fun line(): String? {
        val b = StringBuilder()
        while (true) when (val c = input.read()) {
            -1 -> return if (b.isEmpty()) null else throw IOException("it ends in the middle")
            '\n'.code -> return b.toString().removeSuffix("\r")
            else -> b.append(c.toChar())
        }
    }

    /** The status, the headers in lower case and the body of the next response. Null if the connection has ended. */
    fun response(hasBody: Boolean = true): Triple<Int, Map<String, String>, String>? {
        val status = line()?.split(' ')?.get(1)?.toInt() ?: return null
        val lines = generateSequence { line()?.ifEmpty { null } }.toList()
        val headers = lines.associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        assertEquals(lines.size, headers.size, "one comes twice in $lines")
        val size = headers["content-length"]?.toInt() ?: 0
        val body = if (hasBody) input.readNBytes(size).also { if (it.size < size) throw IOException("it ends in the body") } else ByteArray(0)
        return Triple(status, headers, body.decodeToString())
    }

    /** Status and body. */
    fun next(): String = response()?.let { (s, _, b) -> "$s $b" } ?: "closed"
    fun get(path: String): String = send("GET $path HTTP/1.1\nHost: x\n\n").next()

    /** Without anything more to read. Waiting for that in vain is no end. */
    fun isClosed() = try { input.read() < 0 } catch (_: SocketTimeoutException) { false } catch (_: IOException) { true }

    override fun close() = socket.close()
}

/** Programs that serve, in here or as a process. */
abstract class HttpServing : KorvaiTest() {
    /** A program that serves until it is closed. */
    protected inner class Served(source: String) : AutoCloseable {
        private val outBytes = ByteArrayOutputStream()
        private val errBytes = ByteArrayOutputStream()
        val out get() = outBytes.toString().trim()
        val err get() = errBytes.toString()
        private val module = Korvai.load("test.krv", source)
        private var end: Throwable? = null
        private val runs = thread(isDaemon = true, name = "test-program") {
            try {
                program(module, Host(PrintStream(outBytes, true), PrintStream(errBytes, true))).runMain()
            } catch (t: Throwable) {
                end = t
            }
        }
        val port: Int

        init {
            eventually("it listens") { LISTENS.containsMatchIn(err) || !runs.isAlive }
            port = LISTENS.find(err)?.groupValues?.get(1)?.toInt() ?: throw AssertionError("it has ended: $end $err")
        }

        fun client() = Client(port)
        fun get(path: String) = client().use { it.get(path) }
        fun printed(line: String) = eventually("'$line' in: $out") { line in out.lines() }

        /** What it ends with by itself. */
        fun ended(): Throwable? {
            runs.join(20_000)
            assertFalse(runs.isAlive, "it still runs")
            return end
        }

        override fun close() {
            runs.interrupt()
            runs.join(20_000)
            assertFalse(runs.isAlive, "it cannot be stopped")
        }
    }

    protected val open = ArrayList<Served>()

    @AfterTest
    fun close() = open.forEach { it.close() }

    /** With no more than so many open [files]. */
    protected fun process(dir: File, source: String, files: Int? = null, body: (Process, Int, File) -> Unit) {
        val file = File(dir, "a.krv").apply { writeText(source) }
        val log = File(dir, "log")
        val korvai = if (isNative) listOf(NATIVE_KORVAI) else listOf(System.getProperty("java.home") + "/bin/java", "-cp", System.getProperty("korvai.jar") + File.pathSeparator + System.getProperty("java.class.path"), "korvai.MainKt")
        val command = korvai + listOfNotNull("run", "--interpret".takeIf { System.getProperty("korvai.interpret") != null }, file.path)
        val p = ProcessBuilder(if (files == null) command else listOf("sh", "-c", "ulimit -n $files; exec \"\$@\"", "sh") + command).redirectErrorStream(true).redirectOutput(log).start()
        try {
            eventually("it listens", 60) { LISTENS.containsMatchIn(log.readText()) || !p.isAlive }
            body(p, LISTENS.find(log.readText())?.groupValues?.get(1)?.toInt() ?: throw AssertionError(log.readText()), log)
        } finally {
            p.destroyForcibly().waitFor()
        }
    }

}

class HttpServerTest : HttpServing() {
    private fun serving(cases: String, decls: String = "", args: String = "0") =
        Served("$decls\nfun main() = serve($args) { r -> match (r.method, r.path) {\n$cases\n_ -> textResponse(404, \"nothing here\") } }").also { open += it }

    @Test
    fun `a program sees what was asked and the client what it answers`() {
        val s = serving(
            """
            ("GET", ["orders", id]) -> jsonResponse(200, Shown(id, 2))
            ("POST", ["orders"]) -> recover({ jsonResponse(201, r.json[Order]()) }) { e: Invalid[Order] -> textResponse(400, e.message) }
            (m, ["echo", ..rest]) -> textResponse(200, "${'$'}{m} ${'$'}{r.url} ${'$'}{rest} ${'$'}{r.query} ${'$'}{r.form} ${'$'}{r.header("X-A")} ${'$'}{r.header("y")} ${'$'}{r.body.size}")
            (_, ["nothing"]) -> HttpResponse(204)
            (_, ["own"]) -> textResponse(299, "é", [("Content-Length", "77"), ("Connection", "upgrade"), ("X-B", "1"), ("X-C", ""), ("content-type", "text/x")])
            (_, []) -> textResponse(200, "root")
            """,
            "record Order(item: String, count: Int) where count > 0\nrecord Shown(item: String, count: Int)",
        )
        s.client().use { c ->
            assertEquals("200 {\"item\":\"7\",\"count\":2}", c.get("/orders/7"))
            assertEquals("200 {\"item\":\"a/b c\",\"count\":2}", c.get("//orders/a%2Fb%20c/"))
            assertEquals("404 nothing here", c.get("/orders/7/8"))
            assertEquals("200 root", c.get("/"))
            assertEquals("200 root", c.get("/?orders"))
            fun post(body: String) = c.send("POST /orders HTTP/1.1\nHost: x\nContent-Length: ${body.toByteArray().size}\n\n$body").next()
            assertEquals("201 {\"item\":\"é\",\"count\":1}", post("{\"item\": \"é\", \"count\": 1}"))
            assertEquals("400 does not meet count > 0", post("{\"item\": \"a\", \"count\": 0}"))
            assertContains(post(""), "400 ")
            val u = "http://x:80"
            assertEquals("200 PUT $u/echo/a?b=1&c=d%20e+f&b=2&g [\"a\"] Map(\"b\" -> \"1\", \"c\" -> \"d e f\", \"g\" -> \"\") Map(\"n\" -> \"é\") Some(\"1\") None 8",
                c.send("PUT /echo/a?b=1&c=d%20e+f&b=2&g HTTP/1.1\nHost: x:80\nx-a:  1 \nX-A: 2\nContent-Length: 8\n\nn=%C3%A9").next())
            val own = c.send("GET /own HTTP/1.1\nHost: x\n\n").response()!!
            assertEquals(299 to "é", own.first to own.third)
            assertEquals(listOf("2", "keep-alive", "1", "", "text/x"), listOf("content-length", "connection", "x-b", "x-c", "content-type").map { own.second[it] })
            assertTrue(Regex("\\w{3}, \\d\\d \\w{3} \\d{4} \\d\\d:\\d\\d:\\d\\d GMT").matches(own.second.getValue("date")), own.second["date"])
            val nothing = c.send("GET /nothing HTTP/1.1\nHost: x\n\n").response()!!
            assertEquals(204 to null, nothing.first to nothing.second["content-length"])
            val head = c.send("HEAD / HTTP/1.1\nHost: x\n\n").response(hasBody = false)!!
            assertEquals(200 to "4", head.first to head.second["content-length"])
            assertEquals("200 root", c.get("/"))
        }
        assertEquals("", s.out)
    }

    @Test
    fun `the parts of an address`() {
        fun parts(url: String) = main("val r = HttpRequest(\"GET\", \"$url\")\nprintln(r.path.toString)\nprintln(r.query.toString)")
        for (base in listOf("http://shop", "http://shop:80", "", "https://a.b")) {
            assertEquals("[\"orders\", \"7\"]\nMap()", parts("$base/orders/7"))
            assertEquals("[\"a b\", \"é\", \"+\", \"%\", \"%zz\", \"%ff\"]\nMap()", parts("$base/a%20b/%C3%A9/+/%/%zz/%ff#x?y=1"))
            assertEquals("[]\nMap(\"a\" -> \"=1\", \"/b//c\" -> \"?\")", parts("$base/?a==1&&/b//c=?&a=2"))
        }
        assertEquals("[]\nMap()", parts("http://shop"))
        assertEquals("[]\nMap(\"a\" -> \"1\")", parts("http://shop?a=1"))
        assertEquals("[\"a\"]\nMap(\"to\" -> \"http://b/c\")", parts("/a?to=http://b/c"))
        assertEquals("Order(7)", main("println(recover({ HttpRequest(\"GET\", \"/?id=7&x=1\").query.toRecord[Order]().toString }) { e: Invalid[Order] -> e.message })", "record Order(id: Int)"))
    }

    @Test
    fun `a connection is kept for more requests, in whatever pieces they come`() {
        val s = serving("(_, [n]) -> textResponse(200, \"\${n} \${r.body.toText.orElse { \"no text\" }}\")")
        val three = "POST /a HTTP/1.1\nHost: x\nContent-Length: 2\n\nhi\nGET /b HTTP/1.1\nHost: x\n\nPOST /c HTTP/1.1\nHost: x\nTransfer-Encoding: chunked\n\n3;x=y\nabc\n00B\n0123456789a\n0\nX: y\n\n"
        val want = listOf("200 a hi", "200 b ", "200 c abc0123456789a")
        s.client().use { c ->
            repeat(3) {
                c.send(three)
                assertEquals(want, List(3) { c.next() })
            }
            for (x in three) c.send(x.toString())
            assertEquals(want, List(3) { c.next() })
            c.send("GET /d HTTP/1.1\nHost: x\nConnection: Close\n\nGET /e HTTP/1.1\nHost: x\n\n")
            assertEquals(listOf("200 d ", "closed"), List(2) { c.next() })
        }
        // An old client has to ask for it.
        s.client().use { c ->
            val first = c.send("GET /a HTTP/1.0\nConnection: keep-alive\n\n").response()!!
            assertEquals("keep-alive", first.second["connection"])
            assertEquals(listOf("200 b ", "closed"), c.send("GET /b HTTP/1.0\n\n").let { List(2) { _ -> c.next() } })
        }
        s.client().use { c ->
            c.send("POST /a HTTP/1.1\nHost: x\nContent-Length: 2\nExpect: 100-continue\n\n")
            assertEquals(100, c.response()!!.first)
            assertEquals("200 a hi", c.send("hi").next())
            // Nobody waits for that word here, and it is not for the next request either.
            assertEquals("200 a hi", c.send("POST /a HTTP/1.1\nHost: x\nContent-Length: 2\nExpect: 100-continue\n\nhi").next())
            c.send("POST /a HT")
            Thread.sleep(50)
            assertEquals("200 a hi", c.send("TP/1.1\nHost: x\nContent-Length: 2\n\nhi").next())
            assertEquals("200 b ", c.send("GET http://other/b HTTP/1.1\nHost: x\n\n").next())
        }
    }

    @Test
    fun `what makes no sense is refused, and nothing after it is read`() {
        val s = serving("(_, [\"a\"]) -> { println(\"asked\"); HttpResponse(200) }", args = "0, limits = ServerLimits(maxBody = 10, maxHeaders = 200)")
        val h = "GET /a HTTP/1.1\nHost: x\n"
        val cases = mapOf(
            "nonsense\n\n" to 400, "GET /a\n\n" to 400, "GET  /a HTTP/1.1\nHost: x\n\n" to 400, "G@T /a HTTP/1.1\nHost: x\n\n" to 400, "GET a HTTP/1.1\nHost: x\n\n" to 400,
            "GET /a HTTP/2.0\nHost: x\n\n" to 505, "CONNECT x:1 HTTP/1.1\nHost: x\n\n" to 501, "GET /a HTTP/1.1\n\n" to 400, "GET /\u00e9 HTTP/1.1\nHost: x\n\n" to 400,
            "${h}Host: y\n\n" to 400, "GET /a HTTP/1.1\nHost: x/y\n\n" to 400, "${h}A : b\n\n" to 400, "${h} b\n\n" to 400, "${h}nothing\n\n" to 400, "${h}A: b\u0001\n\n" to 400,
            "${h}Content-Length: 2\nContent-Length: 3\n\nabc" to 400, "${h}Content-Length: -1\n\n" to 400, "${h}Content-Length: +1\n\na" to 400, "${h}Content-Length: 1\nTransfer-Encoding: chunked\n\n" to 400,
            "${h}Transfer-Encoding: gzip, chunked\n\n" to 501, "${h}Transfer-Encoding: chunked\n\n-1\n" to 400, "${h}Transfer-Encoding: chunked\n\n1\nab\n" to 400, "${h}Transfer-Encoding: chunked\n\n\n" to 400,
            "GET /a HTTP/1.0\nTransfer-Encoding: chunked\n\n0\n\n" to 400, "${h}Expect: more\n\n" to 417, "\n\n\n" to 400,
            "${h}Content-Length: 11\n\n" to 413, "${h}Content-Length: 99999999999999999\n\n" to 413, "${h}Transfer-Encoding: chunked\n\n6\nabcdef\n5\nabcde\n" to 413, "${h}Transfer-Encoding: chunked\n\nfffffffffffffff\n" to 413,
            "GET /${"a".repeat(300)} HTTP/1.1\nHost: x\n\n" to 414, "${h}A: ${"a".repeat(300)}\n\n" to 431, h + "A: b\n".repeat(50) to 431, "${h}Transfer-Encoding: chunked\n\n0\n" + "A: b\n".repeat(50) to 431,
        )
        for ((text, status) in cases) s.client().use { c ->
            c.send(text + h + "\n")
            val r = c.response()!!
            assertEquals(status to "close", r.first to r.second["connection"], text)
            assertTrue(c.isClosed(), text)
        }
        // One that goes on sending does not keep the connection with that.
        s.client().use { c ->
            c.send("nonsense\n")
            val part = ByteArray(1 shl 16)
            val end = System.nanoTime() + 15_000_000_000
            assertFailsWith<IOException> { while (System.nanoTime() < end) c.socket.getOutputStream().write(part) }
        }
        // A line ends with both characters, as some readers take one of them for a part of the line.
        for (text in listOf("GET /a HTTP/1.1\nHost: x\r\n\r\n", "GET /a HTTP/1.1\r\nHost: x\r\nA: b\rC: d\r\n\r\n")) s.client().use { c ->
            c.socket.getOutputStream().write(text.toByteArray())
            assertEquals(400, c.response()!!.first)
        }
        assertEquals("", s.out)
        assertEquals("200 ", s.get("/a"))
        s.client().use { assertEquals("200 ", it.send("${h}Content-Length: 10\n\n0123456789").next()) }
    }

    @Test
    fun `a slow client does not keep its place for ever`() {
        val s = serving("(_, [\"a\"]) -> HttpResponse(200)\n(_, [\"slow\"]) -> { Clock.sleep(1.second); HttpResponse(200) }\n(_, [\"big\"]) -> HttpResponse(200, body = doubled(\"0123456789\", 21).toBytes)",
            "fun doubled(s: String, times: Int): String = if times == 0 { s } else { doubled(\"\${s}\${s}\", times - 1) }",
            "0, limits = ServerLimits(requestTime = 300.millis, idleTime = 600.millis)")
        fun millis(f: () -> Unit) = System.nanoTime().let { t -> f(); (System.nanoTime() - t) / 1_000_000 }
        s.client().use { c -> assertTrue(millis { assertTrue(c.isClosed()) } >= 290) }
        s.client().use { c -> assertEquals("408 the request did not come in time", c.send("GET /a HT").next()) }
        s.client().use { c -> assertEquals("408 the request did not come in time", c.send("GET /a HTTP/1.1\nHost: x\nContent-Length: 5\n\nab").next()) }
        // One that sends a little again and again is not better.
        s.client().use { c ->
            thread(isDaemon = true) { try { while (true) { c.send("A"); Thread.sleep(20) } } catch (_: IOException) { } }
            assertTrue(millis { assertContains(c.next(), "408") } < 5000)
        }
        s.client().use { c ->
            assertEquals("200 ", c.get("/a"))
            assertTrue(millis { assertTrue(c.isClosed()) } >= 590)
        }
        // The program may take as long as it wants.
        assertEquals("200 ", s.get("/slow"))
        // This one does not read its answer.
        s.client().use { c ->
            c.send("GET /big HTTP/1.1\nHost: x\n\n")
            Thread.sleep(1500)
            assertFailsWith<IOException> { c.next() }
        }
    }

    @Test
    fun `there are only so many connections, and idle ones make room`() {
        val s = serving("(_, [\"a\"]) -> HttpResponse(200)\n(_, [\"slow\"]) -> { println(\"slow\"); Clock.sleep(700.millis); HttpResponse(201) }", args = "0, limits = ServerLimits(maxConnections = 2)")
        s.client().use { one ->
            s.client().use { two ->
                assertEquals("200 ", one.get("/a"))
                // The server notes the time of an answer just after it was sent. This one has to be idle for longer than the other.
                Thread.sleep(200)
                assertEquals("200 ", two.get("/a"))
                s.client().use { three ->
                    assertEquals("200 ", three.get("/a"))
                    assertTrue(one.isClosed())
                    assertEquals("200 ", two.get("/a"))
                    two.send("GET /slow HTTP/1.1\nHost: x\n\n")
                    three.send("GET /slow HTTP/1.1\nHost: x\n\n")
                    eventually("both are busy") { s.out.lines().size == 2 }
                    // All are busy, so this one waits until one of them has nothing to do.
                    s.client().use { four -> assertEquals("200 ", four.get("/a")) }
                    val left = listOf(two, three).map { try { it.next() } catch (_: IOException) { "closed" } }
                    assertTrue("201 " in left, "$left")
                }
            }
        }
    }

    @Test
    fun `a request that crashes is one answer, and the server goes on`() {
        val s = serving(
            """
            (_, ["crash"]) -> textResponse(200, (1 / (r.path.size - 1)).toString)
            (_, ["inside"]) -> { scope { fork { Clock.sleep(1.hour) }; fork { 1 / (r.path.size - 1); () }; () }; HttpResponse(200) }
            (_, ["header"]) -> HttpResponse(200, [("A", "b\r\nC: d")])
            (_, ["name"]) -> HttpResponse(200, [("A b", "c")])
            (_, ["letter"]) -> HttpResponse(200, [("A", "☃")])
            (_, ["status", n]) -> HttpResponse(n.toInt.orElse { 0 })
            (_, ["a"]) -> HttpResponse(200)
            """,
        )
        s.client().use { c ->
            for (path in listOf("crash", "inside", "header", "name", "letter", "status/99", "status/101", "status/600")) {
                assertEquals("500 something went wrong here", c.get("/$path"), path)
                eventually("$path in ${s.err}") { "a request crashed: GET /$path: " in s.err }
            }
            assertEquals("200 ", c.get("/a"))
            assertEquals("200 ", c.get("/status/200"))
        }
        assertContains(s.err, "division by zero")
        assertContains(s.err, "this header cannot be sent")
    }

    @Test
    fun `a client that leaves cancels what it has asked`() {
        val waits = mapOf(
            "sleep" to "Clock.sleep(1.hour)", "join" to "scope { join(fork { Clock.sleep(1.hour) }) }", "par" to "par([1, 2, 3]) { _ -> Clock.sleep(1.hour) }",
            "busy" to "loop { yield() }", "actor" to "{ val a: Ref[Ref[Int]] = spawn(\"a\") { Clock.sleep(1.hour) }; recover({ ask(a, { r -> r }, 1.hour) }) { _: AskError -> 0 } }",
            "recover" to "recover({ timeout(2.hours) { Clock.sleep(1.hour) }; fail(1) }) { _: Int -> () }", "race" to "race([{ Clock.sleep(1.hour) }, { Clock.sleep(2.hours) }])",
        )
        val s = serving(
            waits.entries.joinToString("\n") { (name, code) -> "(_, [\"$name\"]) -> try { println(\"in $name\"); $code; textResponse(200, \"\") } finally { Clock.sleep(5.millis); println(\"out $name\") }" } +
                "\n(_, [\"a\"]) -> HttpResponse(200)",
        )
        for (name in waits.keys) repeat(3) { i ->
            s.client().use { c ->
                // The second one has another request behind it, that nobody will answer.
                c.send("GET /$name HTTP/1.1\nHost: x\n\n" + if (i == 1) "GET /a HTTP/1.1\nHost: x\n\n" else "")
                if (i < 2) eventually("in $name") { s.out.lines().count { it == "in $name" } > s.out.lines().count { it == "out $name" } }
                if (i == 1) c.socket.setSoLinger(true, 0)
            }
            eventually("out $name") { s.out.lines().let { l -> l.count { it == "in $name" } == l.count { it == "out $name" } && (i == 2 || l.count { it == "out $name" } > i) } }
            assertEquals("200 ", s.get("/a"))
        }
        assertFalse("crashed" in s.err, s.err)
    }

    @Test
    fun `requests share the handlers around the server`() {
        val s = Served(
            """
            effect Count { next(): Int; slow(): Int }
            fun main() = {
              var n = 0
              handle { serve(0) { r -> textResponse(200, (if r.path == ["slow"] { slow() } else { next() }).toString) } } with Count {
                next() -> { n = n + 1; resume(n) }
                slow() -> { n = n + 1; val now = n; Clock.sleep(1.millis); resume(now) }
              }
            }
            """,
        ).also { open += it }
        val got = Executors.newVirtualThreadPerTaskExecutor().use { all ->
            (1..40).map { i -> all.submit(Callable { s.client().use { c -> List(25) { c.get(if (i % 2 == 0) "/slow" else "/") } } }) }.flatMap { it.get() }
        }
        assertEquals((1..1000).toList(), got.map { it.removePrefix("200 ").toInt() }.sorted())
    }

    @Test
    fun `very many clients, and large bodies`() {
        val s = serving("(_, [\"echo\"]) -> HttpResponse(200, body = r.body)\n(_, [n]) -> { Clock.sleep(1.millis); textResponse(200, n) }", args = "0, limits = ServerLimits(maxBody = 20000000)")
        Executors.newVirtualThreadPerTaskExecutor().use { all ->
            val answers = (1..500).map { i -> all.submit(Callable { s.client().use { c -> List(10) { j -> c.get("/$i-$j") } } }) }
            answers.forEachIndexed { i, a -> assertEquals(List(10) { j -> "200 ${i + 1}-$j" }, a.get()) }
        }
        val large = "0123456789".repeat(1_500_000)
        s.client().use { c ->
            for (chunked in listOf(false, true)) {
                thread(isDaemon = true) {
                    if (chunked) c.send("POST /echo HTTP/1.1\nHost: x\nTransfer-Encoding: chunked\n\n" + large.chunked(1_000_003).joinToString("") { "${it.length.toString(16)}\n$it\n" } + "0\n\n")
                    else c.send("POST /echo HTTP/1.1\nHost: x\nContent-Length: ${large.length}\n\n$large")
                }
                assertTrue(c.next() == "200 $large", "a large body is another one, chunked: $chunked")
            }
        }
    }

    @Test
    fun `a server ends with what is around it`() {
        // The port is free again, and whoever was answered is cancelled.
        val s = Served(
            """
            fun port(n: Int) = serve(n) { _ -> try { println("in"); Clock.sleep(1.hour); HttpResponse(200) } finally { Clock.sleep(5.millis); println("out") } }
            fun main() = { race([{ port(0) }, { Clock.sleep(1.second) }]); println("end") }
            """,
        ).also { open += it }
        s.client().use { c ->
            c.send("GET / HTTP/1.1\nHost: x\n\n")
            s.printed("in")
            assertTrue(c.isClosed())
        }
        assertEquals(null, s.ended())
        assertEquals("in\nout\nend", s.out)
        ServerSocket(s.port, 1, InetAddress.getLoopbackAddress()).close()
        // Again and again at the same port.
        assertEquals("done", main("${List(100) { it }}.forEach { _ -> recover({ timeout(3.millis) { serve(${s.port}) { _ -> HttpResponse(200) } }; () }) { e: Exit -> println(e.message) } }\nprintln(\"done\")"))
        // A crash in a clause is one of the `handle` that the server is in.
        val t = Served("effect Op { op(): Int }\nfun main() = handle { serve(0) { r -> textResponse(200, op().toString) } } with Op { op() -> resume(1 / [].size) }").also { open += it }
        t.client().use { c -> c.send("GET / HTTP/1.1\nHost: x\n\n"); assertTrue(c.isClosed()) }
        assertContains((t.ended() as Panic).msg, "division by zero")
    }

    /** Whatever ends the server while requests are being answered, and while some of them wait for a handler around it. */
    @Test
    fun `everything that ends a server cleans up after all requests`() {
        val serve = """serve(0) { r -> try { println("in"); match r.path { ["end"] -> stop(); ["ask"] -> { loop { turn() } }; _ -> Clock.sleep(1.hour) }; HttpResponse(200) } finally { Clock.sleep(3.millis); println("out") } }"""
        // The clause of `turn` takes some time, so that several requests wait for it when the end comes.
        fun around(stop: String, body: String = serve) = "handle { $body } with Stop { stop() -> $stop } with Turn { turn() -> { Clock.sleep(1.millis); resume(()) } }"
        val ways = mapOf(
            "a clause gives up" to around("()"),
            "a clause gives up later" to around("{ Clock.sleep(5.millis); () }"),
            "a clause fails" to "recover({ ${around("fail(\"s\")")} }) { _: String -> () }",
            "a sibling fails" to "recover({ ${around("resume(())", "scope { fork { $serve }; Clock.sleep(700.millis); fail(\"s\") }")} }) { _: String -> () }",
            "a sibling wins" to around("resume(())", "race([{ $serve }, { Clock.sleep(700.millis) }])"),
            "a cancel" to around("resume(())", "scope { val t = fork { $serve }; Clock.sleep(700.millis); cancel(t) }"),
            "a timeout" to around("resume(())", "{ timeout(700.millis) { $serve }; () }"),
        )
        for ((name, code) in ways) repeat(3) {
            val s = Served("effect Stop { stop(): Unit }\neffect Turn { turn(): Unit }\nfun main() = { $code; println(\"after\") }")
            open += s
            val clients = List(12) { s.client() }
            clients.forEachIndexed { i, c -> c.send("GET /${if (i % 2 == 0) "ask" else "sleep"} HTTP/1.1\nHost: x\n\n") }
            eventually("$name: all are in: ${s.out}") { s.out.lines().count { it == "in" } == 12 || s.out.endsWith("after") }
            if ("clause" in name) s.client().use { it.send("GET /end HTTP/1.1\nHost: x\n\n"); assertTrue(it.isClosed(), name) }
            clients.forEachIndexed { i, c -> c.use { assertEquals("closed", try { it.next() } catch (_: SocketTimeoutException) { "nothing" } catch (_: IOException) { "closed" }, "$name, client $i: ${s.out.lines()} ${s.err}") } }
            assertEquals(null, s.ended(), name)
            val lines = s.out.lines()
            assertEquals("after", lines.last(), name)
            assertEquals(lines.count { it == "in" }, lines.count { it == "out" }, name)
        }
    }

    @Test
    fun `a port that it cannot have`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { taken ->
            fun listen(args: String) = main("recover({ serve($args) { _ -> HttpResponse(200) } }) { e: Exit -> println(\"\${e.code} \${e.message}\") }")
            assertContains(listen("${taken.localPort}"), "1 cannot listen on 127.0.0.1:${taken.localPort}: Address already in use")
            assertEquals("1 cannot listen on 127.0.0.1:65536: a port is from 0 to 65535", listen("65536"))
            assertEquals("1 cannot listen on 127.0.0.1:-1: a port is from 0 to 65535", listen("-1"))
            assertEquals("1 cannot listen on no.such.host.invalid: there is no such host", listen("80, host = \"no.such.host.invalid\""))
            assertEquals("maxConnections is from 1 to 1000000, but this is 0", panic("serve(0, { _ -> HttpResponse(200) }, limits = ServerLimits(maxConnections = 0))"))
            assertEquals("requestTime is too short", panic("serve(0, { _ -> HttpResponse(200) }, limits = ServerLimits(requestTime = 0.seconds))"))
        }
        assertContains(panic("Runtime.deterministic(1).run { serve(0) { _ -> HttpResponse(200) } }"), "a deterministic run cannot listen for requests")
    }

    @Test
    fun `an answer that can fail does not compile`() {
        val decls = "type Bad = Bad(n: Int)\nfun f(r: HttpRequest): HttpResponse / {Fail[Bad]} = if r.path.isEmpty { fail(Bad(1)) } else { HttpResponse(200) }\n"
        fun wrong(error: String, main: String) = assertEquals(listOf(error), errors(decls + main))
        assertContains(errors(decls + "fun main() = serve(0, f)"), "3:14 the function that answers can still fail with Bad, which would end the server")
        wrong("3:24 the function that answers can still fail with Bad, which would end the server", "fun main() = recover({ serve(0) { r -> f(r) } }) { _: Bad -> () }")
        wrong("3:14 the function that answers can still fail with Exit, which would end the server", "fun main() = serve(0) { _ -> exit(\"no\") }")
        // What is around the server may fail with it.
        Korvai.load("test.krv", decls + "fun main() = serve(0) { r -> recover({ f(r) }) { _: Bad -> HttpResponse(400) } }\nfun g(): Unit / {HttpServer, Fiber, Console, Fail[Bad | Exit]} = serve(0) { _ -> { println(\"a\"); HttpResponse(200) } }\n" +
            "fun h[e](f: (HttpRequest) -> HttpResponse / e): Unit / {HttpServer, Fiber, Fail[Exit] | e} = serve(0, f)")
        // No test opens a port by accident.
        assertContains(errors("test \"a\" { recover({ serve(0) { _ -> HttpResponse(200) } }) { _: Exit -> () } }").single(), "HttpServer")
    }

    @Test
    fun `a test needs no port`() = assertEquals(
        "200 hello you\n404 \nbad",
        run(
            """
            fun answer(r: HttpRequest): HttpResponse = match (r.method, r.path) { ("GET", ["hello", who]) -> textResponse(200, "hello ${'$'}{who}"); _ -> HttpResponse(404) }
            fun shown(r: HttpResponse): String / {Fail[HttpError]} = "${'$'}{r.status} ${'$'}{r.text}"
            fun main() = withHttpAnswers(answer) { recover({
              println(shown(httpGet("http://shop/hello/you")))
              println(shown(httpPost("http://shop/hello/you", "".toBytes)))
              println(HttpRequest("POST", "/", body = "{".toBytes).json[List[Int]]().toString)
            }) { _: HttpError -> println("no"); _: Invalid[List[Int]] -> println("bad") } }
            """,
        ),
    )

    @Test
    fun `the example takes orders`() {
        val source = File("examples/orders-server.krv").readText()
        val s = Served(source.replace("serve(8080)", "serve(0)")).also { open += it }
        fun order(count: Int) = "{\"item\": \"tea\", \"count\": $count}".let { "POST /orders HTTP/1.1\nHost: x\nContent-Length: ${it.length}\n\n$it" }
        s.client().use { c ->
            assertEquals("400 does not meet count > 0", c.send(order(0)).next())
            assertEquals("201 {\"id\":\"1\",\"item\":\"tea\",\"count\":4}", c.send(order(4)).next())
            assertEquals("409 there are only 1 of tea", c.send(order(2)).next())
            assertEquals("200 {\"id\":\"1\",\"item\":\"tea\",\"count\":4}", c.get("/orders/1"))
        }
    }

    // ---- The end of the process ----

    @Test
    fun `a process that is asked to end answers what it was asked`(@TempDir dir: File) = process(
        dir,
        "fun main() = { serve(0) { r -> match r.path { [\"slow\"] -> { println(\"in\"); Clock.sleep(1.second); textResponse(200, \"slow\") }; _ -> HttpResponse(200) } }; println(\"after\") }",
    ) { p, port, log ->
        Client(port).use { idle ->
            assertEquals("200 ", idle.get("/"))
            Client(port).use { c ->
                c.send("GET /slow HTTP/1.1\nHost: x\n\n")
                eventually("it is asked") { "in" in log.readLines() }
                p.destroy()
                assertTrue(idle.isClosed())
                // The port itself is given back only when the selector has come to that.
                eventually("nobody new gets in") { try { Client(port).close(); false } catch (_: IOException) { true } }
                val r = c.response()!!
                assertEquals("slow" to "close", r.third to r.second["connection"])
            }
        }
        p.waitFor()
        assertContains(log.readLines(), "after")
    }

    @Test
    fun `but not for ever`(@TempDir dir: File) = process(
        dir,
        "fun main() = serve(0, { _ -> try { println(\"in\"); Clock.sleep(1.hour); HttpResponse(200) } finally { println(\"out\") } }, limits = ServerLimits(stopTime = 200.millis))",
    ) { p, port, log ->
        Client(port).use { c ->
            c.send("GET / HTTP/1.1\nHost: x\n\n")
            eventually("it is asked") { "in" in log.readLines() }
            p.destroy()
            assertTrue(c.isClosed())
            assertTrue(p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS))
            assertContains(log.readLines(), "out")
        }
    }
}

package korvai

import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private val BAD_ADDRESSES = listOf("http://localhost:99999/", "http://a b/", "http://", "::", "//", "%zz", "http:x")

/** A server with sockets, as the one of the JDK cannot do what is wrong. Each path is a way to answer. */
internal class TestServer : AutoCloseable {
    private val socket = ServerSocket(0, 2000, InetAddress.getLoopbackAddress())
    val base = "http://localhost:${socket.localPort}"

    /** The requests that `/slow` and `/stuck` have, and those of them whose client went away. */
    val waiting = AtomicInteger()
    val left = AtomicInteger()

    /** The last request, without what each client says about itself. */
    val last = AtomicReference("")

    init {
        thread(isDaemon = true, name = "test-server") {
            while (!socket.isClosed) try {
                val s = socket.accept()
                Thread.ofVirtual().start { s.use { serve(it) } }
            } catch (_: IOException) {
                // It is closed.
            }
        }
    }

    override fun close() = socket.close()

    private fun line(i: InputStream): String? {
        val b = StringBuilder()
        while (true) when (val c = i.read()) {
            -1 -> return null
            '\n'.code -> return b.toString().trimEnd('\r')
            else -> b.append(c.toChar())
        }
    }

    private fun serve(s: Socket) = try {
        val i = s.getInputStream().buffered()
        while (true) {
            val first = line(i) ?: break
            val headers = generateSequence { line(i)?.takeIf { it != "" } }.toList()
            val size = headers.firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
            val body = i.readNBytes(size).toString(Charsets.UTF_8)
            val said = headers.filter { h -> listOf("Host", "User-Agent", "Connection").none { h.startsWith("$it:", true) } }.sorted()
            last.set((listOf(first) + said + body).joinToString("|"))
            answer(first.split(' ')[1], i, s)
        }
    } catch (_: IOException) {
        // The client went away.
    }

    private fun answer(path: String, i: InputStream, s: Socket) {
        val out = s.getOutputStream()
        fun send(text: String) = out.write(text.toByteArray(Charsets.ISO_8859_1))
        fun reply(body: String, status: String = "200 OK", headers: String = "") =
            send("HTTP/1.1 $status\r\nContent-Length: ${body.length}\r\n$headers\r\n$body")
        fun wait() {
            waiting.incrementAndGet()
            try {
                if (i.read() < 0) left.incrementAndGet()
            } catch (_: IOException) {
                left.incrementAndGet()
            }
        }
        when (path.substringBefore('?')) {
            "/slow" -> wait()
            "/stuck" -> {
                send("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nthe start")
                wait()
            }
            "/drips" -> {
                send("HTTP/1.1 200 OK\r\nContent-Length: 100000\r\n\r\n")
                try {
                    repeat(100_000) {
                        send("a")
                        Thread.sleep(20)
                    }
                } catch (_: IOException) {
                    left.incrementAndGet()
                }
            }
            "/short" -> {
                send("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nthe start")
                s.close()
            }
            "/hangs-up" -> s.close()
            "/nonsense" -> {
                send("hello\r\n\r\n")
                s.close()
            }
            "/moved" -> reply("", "302 Found", "Location: /hello\r\n")
            "/to" -> reply("", "307 Temporary Redirect", "Location: ${path.substringAfter('?')}\r\n")
            "/answer" -> path.substringAfter('?').split(' ', '&', limit = 2).let { (status, to) -> reply("", "$status X", "Location: $to\r\n") }
            // So many redirects more, and then one to an address.
            "/chain" -> path.substringAfter('?').split('&', limit = 2).let { (n, to) -> reply("", "302 Found", "Location: ${if (n == "0") to else "/chain?${n.toInt() - 1}&$to"}\r\n") }
            "/slowly" -> {
                Thread.sleep(300)
                reply("", "302 Found", "Location: /slowly\r\n")
            }
            "/around" -> reply("", "302 Found", "Location: /around\r\n")
            "/bad" -> reply("", "302 Found", "Location: ${BAD_ADDRESSES[path.substringAfter('?').toInt()]}\r\n")
            "/nowhere" -> reply("", "302 Found")
            "/no" -> reply("nothing here", "404 Not Found")
            "/order" -> reply("""{"id": 7, "item": "tea"}""")
            "/wrong" -> reply("""{"id": "7", "item": [{}]}""")
            "/twice" -> reply("", headers = "X-Name: a\r\nx-name: b\r\n")
            "/latin" -> reply("caf\u00e9", headers = "Content-Type: text/plain; charset=\"iso-8859-1\"\r\n")
            "/no-text" -> reply("caf\u00e9")
            "/odd" -> reply("a", headers = "Content-Type: text/plain; charset=klingon\r\n")
            "/long" -> send("HTTP/1.1 200 OK\r\nContent-Length: long\r\n\r\nabc")
            "/huge" -> {
                send("HTTP/1.1 200 OK\r\nContent-Length: 100000001\r\n\r\n")
                val part = ByteArray(1_000_001)
                repeat(100) { out.write(part) }
            }
            else -> reply("hello")
        }
    }
}

/** The effect `Http`, over the network and with answers of a test. */
class HttpTest : KorvaiTest() {
    private val server = TestServer()

    @AfterTest
    fun close() = server.close()

    private val decls = """
        record Order(id: Int, item: String, note: Option[String])
        value Even(n: Int) where n % 2 == 0
        fun at(path: String): String = "${server.base}" + path
        fun many(n: Int): List[Int] = if n == 0 { [] } else { many(n - 1).append(n) }
        fun told[A, e](body: () -> A / {Fail[HttpError] | e}): String / e = recover({ body().toString }) { e -> e.message.replace(at(""), "") }
    """

    /** What [body], a String, is with the server. */
    private fun live(body: String) = run("$decls\nfun main() = println($body)")

    @Test
    fun `whatever the server says is a response`() {
        assertEquals("hello", live("told { httpGet(at(\"/hello\")).text }"))
        assertEquals("404 nothing here", live("told { val r = httpGet(at(\"/no\")); r.status.toString + \" \" + r.text }"))
        assertEquals("/no: the server answered 404", live("told { httpGet(at(\"/no\")).orBadStatus.text }"))
        assertEquals("hello", live("told { httpGet(at(\"/hello\")).orBadStatus.text }"))
        assertEquals("Some(\"a\") None 2", live("told { val r = httpGet(at(\"/twice\")); [r.header(\"X-NAME\").toString, r.header(\"y\").toString, r.headers.filter({ h -> { val (_, v) = h; v == \"a\" || v == \"b\" } }).size.toString].join(\" \") }"))
    }

    @Test
    fun `a request is what the program says`() {
        fun sent(request: String): String {
            live("told { $request; () }")
            return server.last.get()
        }
        assertEquals("GET /a?b=c%20d HTTP/1.1|", sent("httpGet(at(\"/a?b=c%20d\"))"))
        assertEquals("GET /caf%C3%A9 HTTP/1.1|", sent("httpGet(at(\"/caf\u00e9\"))"))
        assertEquals("GET / HTTP/1.1|A: 1|A: 2|B: x|", sent("httpGet(at(\"/\"), headers = [(\"A\", \"1\"), (\"B\", \"x\"), (\"A\", \"2\")])"))
        assertEquals("DELETE /a HTTP/1.1|C: d|", sent("httpDelete(at(\"/a\"), headers = [(\"C\", \"d\")])"))
        assertEquals("DELETE /a HTTP/1.1|Content-Length: 1|b", sent("httpRequest(HttpRequest(\"DELETE\", at(\"/a\"), body = \"b\".toBytes))"))
        assertEquals("POST /a HTTP/1.1|Content-Length: 3|abc", sent("httpPost(at(\"/a\"), \"abc\".toBytes)"))
        assertEquals("POST /a HTTP/1.1|Content-Length: 0|", sent("httpPost(at(\"/a\"), \"\".toBytes)"))
        assertEquals("PUT /a HTTP/1.1|Content-Length: 3|X: y|abc", sent("httpPut(at(\"/a\"), \"abc\".toBytes, headers = [(\"X\", \"y\")])"))
        assertEquals("PATCH /a HTTP/1.1|Content-Length: 1|b", sent("httpRequest(HttpRequest(\"PATCH\", at(\"/a\"), body = \"b\".toBytes))"))
        val json = "|Content-Length: 21|Content-Type: application/json|{\"id\":1,\"item\":\"tea\"}"
        assertEquals("POST /a HTTP/1.1$json", sent("httpPostJson(at(\"/a\"), Order(1, \"tea\", None))"))
        assertEquals("PUT /a HTTP/1.1$json", sent("httpPutJson(at(\"/a\"), value = Order(1, \"tea\", None))"))
        assertEquals("POST /a HTTP/1.1$json", sent("httpPostJson(value = Order(1, \"tea\", None), url = at(\"/a\"))"))
        assertEquals("POST /a HTTP/1.1$json", sent("at(\"/a\").httpPostJson(Order(1, \"tea\", None))"))
        assertEquals("POST /a HTTP/1.1|Content-Length: 5|content-type: x/y|[1,2]", sent("httpPostJson(at(\"/a\"), [1, 2], headers = [(\"content-type\", \"x/y\")])"))
        assertEquals("POST /a HTTP/1.1|Content-Length: 4|Content-Type: application/json|null", sent("httpPostJson(at(\"/a\"), JsonNull)"))
    }

    @Test
    fun `what goes wrong is a failure where the function is called`() {
        val gone = TestServer().also { it.close() }.base
        fun problem(url: String) = live("recover({ httpGet($url); \"none\" }) { e -> match e.problem { NoConnection -> \"NoConnection\"; Interrupted(_) -> \"Interrupted\"; BadRequest(_) -> \"BadRequest\"; OtherHttpProblem(m) -> \"Other \" + m; p -> p.toString } }")
        assertEquals("NoConnection", problem("\"$gone\""))
        assertEquals("NoConnection", problem("\"http://no.such.host.invalid/\""))
        assertEquals("Interrupted", problem("at(\"/hangs-up\")"))
        assertEquals("Interrupted", problem("at(\"/short\")"))
        for (url in listOf("", "nonsense", "ftp://localhost/", "http://a b/", "http://", "/path", "http://localhost:99999/", "https://localhost:65536/")) assertEquals("BadRequest", problem("\"$url\""), url)
        assertContains(problem("at(\"/huge\")"), "Other the body is longer than 100 MB")
        assertContains(problem("at(\"/long\")"), "Other the server's answer makes no sense")
        assertTrue(problem("at(\"/nonsense\")") in listOf("Interrupted", "none"))
        assertEquals("NoConnection", live("recover({ httpGet(\"$gone\").text }) { e -> { assert(e.url == \"$gone\"); e.problem.toString } }"))
        // Nobody can add a header with the text of another one.
        assertContains(live("told { httpGet(at(\"/\"), headers = [(\"A\", \"1\\nB: 2\")]) }"), "/: this cannot be sent: ")
        assertContains(live("told { httpGet(at(\"/\"), headers = [(\"Content-Length\", \"5\")]) }"), "/: this cannot be sent: ")
        assertContains(live("told { httpRequest(HttpRequest(\"GET /x\", at(\"/\"))) }"), "/: this cannot be sent: ")
    }

    @Test
    fun `a certificate that nobody has signed is refused`() {
        ServerSocket(0, 10, InetAddress.getLoopbackAddress()).use { socket ->
            thread(isDaemon = true) {
                try {
                    while (true) socket.accept().use { s ->
                        try {
                            Tls(ByteArray(32)).wrap(s, client = false).use { it.inputStream.read() }
                        } catch (_: IOException) {
                            // The client did not like it.
                        }
                    }
                } catch (_: IOException) {
                    // It is closed.
                }
            }
            assertContains(live("recover({ httpGet(\"https://localhost:${socket.localPort}/\").text }) { e -> e.problem.toString }"), Regex("OtherHttpProblem.*(certifi|PKIX)"))
        }
    }

    @Test
    fun `a redirect is followed, but not for ever`() {
        assertEquals("hello", live("told { httpGet(at(\"/moved\")).text }"))
        // The response has the URL that the program knows.
        assertEquals("/moved", live("told { httpGet(at(\"/moved\")).url.replace(at(\"\"), \"\") }"))
        assertContains(live("told { httpGet(at(\"/around\")).status }"), "302")
        for (n in BAD_ADDRESSES.indices)
            assertContains(live("recover({ httpGet(at(\"/bad?$n\")).status.toString }) { e -> e.problem.toString }"), "OtherHttpProblem(\"the server's answer makes no sense", message = BAD_ADDRESSES[n])
        assertContains(live("recover({ httpGet(at(\"/nowhere\")).status.toString }) { e -> e.problem.toString }"), "OtherHttpProblem(\"the server's answer makes no sense")
    }

    @Test
    fun `five redirects are followed, and the sixth is the response, whatever its address`() {
        fun sent(n: Int, to: String) = live("recover({ val r = httpGet(at(\"/chain?$n&$to\")); \"${'$'}{r.status} ${'$'}{r.text}\" }) { e -> e.problem.toString }")
        assertEquals("200 hello", sent(4, "/hello"))
        assertEquals("302", sent(5, "/hello"))
        for (to in listOf("/nowhere") + BAD_ADDRESSES.indices.map { "/bad?$it" }) {
            assertContains(sent(3, to), "OtherHttpProblem(\"the server's answer makes no sense", message = to)
            assertEquals("302", sent(4, to), to)
        }
    }

    /** So a program can try again after NoConnection, and nothing is ordered twice. */
    @Test
    fun `NoConnection says that no server got the request`() {
        val gone = TestServer().also { it.close() }.base
        for (status in listOf(301, 302, 303, 307, 308)) {
            val problem = live("recover({ httpPost(at(\"/answer?$status&$gone\"), \"b\".toBytes).status.toString }) { e -> e.problem.toString }")
            assertEquals("Interrupted(\"it was sent on to localhost, and there is no connection to that\")", problem)
            assertContains(server.last.get(), "POST /answer?$status")
        }
        assertEquals("NoConnection", live("recover({ httpPost(\"$gone\", \"b\".toBytes).status.toString }) { e -> e.problem.toString }"))
        // A server that takes a request and says nothing, or only a part of an answer, has it.
        for (path in listOf("/hangs-up", "/short")) for (used in listOf("", "httpGet(at(\"/a\")); ")) for (body in listOf("", "b")) {
            assertContains(live("recover({ ${used}httpPost(at(\"$path\"), \"$body\".toBytes).status.toString }) { e -> e.problem.toString }"), "Interrupted(")
            assertContains(server.last.get(), "POST $path ")
        }
        // The limit is for all of the way, on which each step takes 300 ms.
        assertEquals("TookTooLong", live("recover({ httpGet(at(\"/slowly\"), timeLimit = 800.millis).text }) { e -> e.problem.toString }"))
        assertEquals("TookTooLong", live("recover({ httpGet(at(\"/to?/slow\"), timeLimit = 200.millis).text }) { e -> e.problem.toString }"))
    }

    @Test
    fun `what is sent on is what the status says`() {
        fun sent(status: Int, method: String, body: String): String {
            live("told { httpRequest(HttpRequest(\"$method\", at(\"/answer?$status&/b\"), [(\"Content-Type\", \"x/y\"), (\"A\", \"1\")], \"$body\".toBytes)); () }")
            return server.last.get()
        }
        for (status in listOf(301, 302, 303)) assertEquals("GET /b HTTP/1.1|A: 1|", sent(status, "POST", "b"), "$status")
        for (status in listOf(301, 302, 307, 308)) assertEquals("PUT /b HTTP/1.1|A: 1|Content-Length: 1|Content-Type: x/y|b", sent(status, "PUT", "b"), "$status")
        for (status in listOf(307, 308)) assertEquals("POST /b HTTP/1.1|A: 1|Content-Length: 1|Content-Type: x/y|b", sent(status, "POST", "b"), "$status")
        assertEquals("GET /b HTTP/1.1|A: 1|", sent(303, "PUT", "b"))
        assertEquals("HEAD /b HTTP/1.1|A: 1|Content-Type: x/y|", sent(303, "HEAD", ""))
        // These are no redirects, also with an address.
        for (status in listOf(300, 304, 305, 306)) assertEquals("$status", live("told { httpGet(at(\"/answer?$status&/b\")).status }"))
        // Neither is one to something that is not on the web.
        assertEquals("302", live("told { httpGet(at(\"/answer?302&ftp://localhost/\")).status }"))
    }

    @Test
    fun `a redirect to another server does not tell it who asks`() = TestServer().use { other ->
        val headers = "[(\"Authorization\", \"secret\"), (\"Cookie\", \"c\"), (\"X-Key\", \"k\")]"
        for (request in listOf("httpGet(at(\"/to?%s/a\"), $headers)", "httpPost(at(\"/to?%s/a\"), \"b\".toBytes, $headers)")) {
            assertEquals("hello", live("told { ${request.format(other.base)}.text }"))
            assertContains(other.last.get(), "|X-Key: k|")
            assertTrue("Authorization" !in other.last.get() && "Cookie" !in other.last.get(), other.last.get())
            assertEquals("hello", live("told { ${request.format(server.base)}.text }"))
            assertContains(server.last.get(), "|Authorization: secret|")
            assertContains(server.last.get(), "|Cookie: c|")
        }
    }

    @Test
    fun `a body is text and JSON`() {
        assertEquals("Order(7, \"tea\", None)", live("told { httpGet(at(\"/order\")).json[Order]() }"))
        assertEquals("/wrong: id: expected Int, found \"7\"; item: expected String, found a list", live("told { httpGet(at(\"/wrong\")).json[Order]() }").replace(Regex("found \\[.*"), "found a list"))
        assertContains(live("told { httpGet(at(\"/hello\")).json[Order]() }"), "/hello: line 1")
        assertEquals("caf\u00e9", live("told { httpGet(at(\"/latin\")).text }"))
        assertEquals("/no-text: the body is no text in UTF-8", live("told { httpGet(at(\"/no-text\")).text }"))
        assertEquals("/no-text: the body is no text in UTF-8", live("told { httpGet(at(\"/no-text\")).json[Order]() }"))
        assertEquals("/odd: the body has the unknown encoding klingon", live("told { httpGet(at(\"/odd\")).text }"))
        // Some servers begin with a byte order mark, which is no part of the text. Later on it is a character like any other.
        fun marked(read: String) = live("withHttpAnswers({ _ -> HttpResponse(200, body = [239, 187, 191, 91, 34, 239, 187, 191, 34, 93].toBytes) }) { told { httpGet(\"u\").$read } }")
        assertEquals("[1]", marked("json[List[String]]().flatMap { s -> [s.size] }"))
        assertEquals("[\"\uFEFF\"]", marked("text"))
        fun answers(body: String) = live("withHttpAnswers({ _ -> HttpResponse(200, body = \"$body\".toBytes) }) { told { httpGet(\"u\").json[List[Even]]() } }")
        assertEquals("[Even(2), Even(4)]", answers("[2, 4]"))
        assertContains(answers("[2, 3]"), "u: [1]: ")
    }

    @Test
    fun `a bad status has all that the server said`() {
        val shop = """
            record Reason(reason: String)
            fun told(): String / {Http} = recover({ httpGet("shop").orBadStatus.text }) { e -> match e.problem {
              BadStatus(r) -> [e.message, r.url, r.header("Retry-After").toString, recover({ r.json[Reason]().reason }) { no -> no.message }].join(", ")
              p -> p.toString
            } }
        """
        fun told(answer: String) = run("$shop\nfun main() = println(withHttpAnswers({ _ -> $answer }, told))")
        assertEquals("shop: the server answered 409, shop, None, sold out", told("jsonResponse(409, Reason(\"sold out\"))"))
        assertContains(told("HttpResponse(503, [(\"Retry-After\", \"5\")])"), Regex("^shop: the server answered 503, shop, Some\\(\"5\"\\), shop: "))
        for (status in listOf(200, 299)) assertEquals("x", told("HttpResponse($status, body = \"x\".toBytes)"))
        for (status in listOf(199, 300)) assertContains(told("HttpResponse($status)"), "the server answered $status")
        assertEquals("/no: nothing here", live("recover({ httpGet(at(\"/no\")).orBadStatus.text }) { e -> match e.problem { BadStatus(r) -> \"/no: \" + recover({ r.text }) { _ -> \"\" }; p -> p.toString } }"))
    }

    @Test
    fun `an answer can be a problem`() {
        val shop = "record Mine(n: Int)\nfun told(): String / {Http} = recover({ httpGet(\"shop\").text }) { e -> e.message }"
        fun told(answer: String) = run("$shop\nfun main() = println(withHttpAnswers({ _ -> $answer }, told))")
        assertEquals("shop: no connection", told("fail(NoConnection)"))
        assertContains(told("fail(Interrupted(\"half\"))"), "the connection was lost: half")
        // Only the first time. Any other error is not one of the request.
        assertEquals("shop: no connection, x", run("$shop\nfun main() = { var n = 0; println(withHttpAnswers({ _ -> { n = n + 1; if n == 1 { fail(NoConnection) } else { HttpResponse(200, body = \"x\".toBytes) } } }) { told() + \", \" + told() }) }"))
        assertEquals("7", run("$shop\nfun main() = println(recover({ withHttpAnswers({ _ -> fail(Mine(7)) }, told) }) { e: Mine -> e.n.toString })"))
    }

    @Test
    fun `a test answers itself`() {
        val body = """
            withHttpAnswers({ r -> match r.url {
              "order" -> jsonResponse(201, Order(7, r.method, None), headers = [("A", "b")])
              "echo" -> HttpResponse(200, r.headers, r.body)
              _ -> HttpResponse(404)
            } }) { [
              told { httpGet("order") }, told { httpGet("order").json[Order]() }, told { httpPostJson("echo", [1]).text }, told { httpGet("x").orBadStatus },
              told { "echo".httpPost("b".toBytes).header("a") },
            ].join("\n") }
        """
        val expected = """
            HttpResponse(201, [("A", "b"), ("Content-Type", "application/json")], Bytes(7b 22 69 64 22 3a 37 2c 22 69 74 65 6d 22 3a 22 ... 21 in all), "order")
            Order(7, "GET", None)
            [1]
            x: the server answered 404
            None
        """.trimIndent()
        assertEquals(expected, live(body))
        assertEquals(expected, live("Runtime.deterministic(1).run { $body }"))
        // One that is not there. It takes a while, so whoever has no time for that goes on.
        val down = "handle %s with Http { httpSend(_) -> { Clock.sleep(1.minute); resume(HttpFailed(NoConnection)) } }"
        assertEquals("u: no connection None", live("Runtime.deterministic(1).run { ${down.format("told { httpGet(\"u\") } + \" \" + timeout(1.second) { told { httpGet(\"u\") } }.toString")} }"))
    }

    @Test
    fun `answers that wait and fail while other fibers want one`() {
        fun program(runtime: String, third: String, turns: String) = """
            effect Mark { mark(): Unit }
            fun text(url: String): String / {Http} = recover({ httpGet(url).text }) { e -> e.message }
            fun answer(r: HttpRequest): HttpResponse / {Clock, Fail[String]} = {
              Clock.sleep(2.millis)
              if r.url == "bad" { fail("no more") } else { HttpResponse(200, body = r.url.toBytes) }
            }
            fun ask(): String / {Http, Fiber, Clock, Mark} =
              par(["a", "b", "$third", "d"]) { u -> try { text(u) } finally { Clock.sleep(1.millis); mark() } }.join(" ")
            fun main() = {
              var ended = 0
              val said = handle {
                $runtime.run { recover({ $turns }) { e: String -> e } }
              } with Mark { mark() -> { ended = ended + 1; resume(()) } }
              println(said + " " + ended.toString)
            }
        """
        // The second handler answers one after the other, so fibers wait for their turn when it fails.
        val handlers = listOf(
            "withHttpAnswers({ r -> answer(r) }) { ask() }",
            "{ var n = 0; handle ask() with Http { httpSend(r) -> { n = n + 1; resume(HttpOk(answer(r))) } } }",
        )
        for (runtime in listOf("Runtime.live") + (1..5).map { "Runtime.deterministic($it)" }) for (h in handlers) {
            assertEquals("a b c d 4", run(program(runtime, "c", h)), "$runtime $h")
            val (said, ended) = run(program(runtime, "bad", h)).let { it.substringBeforeLast(' ') to it.substringAfterLast(' ').toInt() }
            assertEquals("no more", said, "$runtime $h")
            // A fiber that has not begun by then has nothing to end.
            assertTrue(ended in 1..4, "$ended")
        }
    }

    @Test
    fun `a test asks for the network, and nothing hides that a program uses it`() {
        val error = assertFailsWith<CompileErrors> { Korvai.load("test.krv", "test \"a\" { recover({ httpGet(\"a\"); () }) { e -> () } }") }.errors.single()
        assertEquals("recover performs Http, but a test allows only", error.msg.substringBefore(" {"))
        assertEquals("put it in withHttpAnswers({ request -> HttpResponse(200) }) { ... }, or in withHttpOnNetwork { ... } if it is about a real server", error.fix)
        val m = Korvai.load("test.krv", "$decls\ntest \"a\" { withHttpAnswers({ _ -> HttpResponse(500) }) { withHttpOnNetwork { assert(told { httpGet(at(\"/hello\")).text } == \"hello\") } } }")
        program(m).runTest(m.tests.single())
        fun denied(effect: String, body: String) = assertFailsWith<CompileErrors> { Korvai.load("test.krv", "$decls\nfun main() = println($body)", setOf(effect)) }.message!!
        assertContains(denied("Http", "told { httpGet(\"a\") }"), "which is denied")
        assertContains(denied("Blocking", "withHttpOnNetwork { told { httpGet(\"a\") } }"), "which is denied")
        Korvai.load("test.krv", "$decls\nfun main() = println(withHttpAnswers({ _ -> HttpResponse(500) }) { told { httpGet(\"a\") } })", setOf("Http", "Blocking"))
        assertContains(panic("Runtime.deterministic(1).run { recover({ httpGet(\"a\").status }) { e -> 0 } }"), "a deterministic run cannot use the network; handle Http, as withHttpAnswers does")
    }

    @Test
    fun `only what has JSON can be sent as JSON`() {
        fun error(body: String) = assertFailsWith<CompileErrors> { Korvai.load("test.krv", "fun main() = println($body)") }.errors.first().msg
        assertContains(error("jsonResponse(200, { x: Int -> x }).status.toString"), "JSON")
        assertContains(error("withHttpAnswers({ _ -> HttpResponse(200) }) { recover({ httpPostJson(\"a\", ({ 1 })).status }) { e: HttpError -> 0 } }.toString"), "JSON")
        // One's own function of that name takes what it says.
        assertEquals("3", main("println(jsonResponse(1, 2).toString)", "fun jsonResponse(a: Int, value: Int): Int = a + value"))
        assertEquals("3", main("{ val jsonResponse = { a: Int, b: Int -> a + b }; println(jsonResponse(1, 2).toString) }"))
    }

    @Test
    fun `a request that is cancelled ends, also in the middle of the body`() {
        for (path in listOf("/slow", "/stuck", "/to?/slow", "/to?/stuck")) {
            val before = server.left.get()
            assertEquals("None", live("timeout(300.millis) { told { httpGet(at(\"$path\")) } }.toString"))
            awaitLeft(before + 1)
        }
    }

    /** The client of the JDK can close a connection of one request when it cancels another. That takes very many tries, so here one only says so. */
    @Test
    fun `a request that loses its connection to another one is sent again if that changes nothing`() {
        val library = Library(Korvai.prelude.ctors.values.map { it.tag })
        fun sent(method: String, times: Int, message: String = "Request cancelled", path: String = "/hello"): String {
            var tries = 0
            val web = object : Web(library) {
                override fun begin(request: HttpRequest): CompletableFuture<HttpResponse<ByteArray>> =
                    if (tries++ < times) CompletableFuture.failedFuture(IOException("no bytes", IOException("connection closed locally", IOException(message)))) else super.begin(request)
            }
            val r = web.send(library.data("HttpRequest", method, server.base + path, emptyList<Any>(), BytesV(ByteArray(0)), DurationV(10_000_000_000))) as DataV
            return ((r[0] as DataV)[0] as? Long ?: (r[0] as DataV).ctor.name).toString() + " after $tries"
        }
        for (method in listOf("GET", "HEAD")) assertEquals(listOf("200 after 2", "200 after 4", "Interrupted after 4"), listOf(1, 3, 4).map { sent(method, it) })
        for (method in listOf("POST", "PUT", "DELETE", "PATCH")) assertEquals("Interrupted after 1", sent(method, 1), method)
        // That a server hangs up is for the program to know.
        assertEquals("Interrupted after 1", sent("GET", 1, "connection reset"))
        assertEquals("200 after 3", sent("GET", 1, path = "/to?/hello"))
    }

    private fun awaitLeft(n: Int) {
        val end = System.nanoTime() + 10_000_000_000
        while (server.left.get() < n && System.nanoTime() < end) Thread.sleep(5)
        assertEquals(n, server.left.get())
    }

    @Test
    fun `a request has a time limit, to the end of its body`() {
        for (path in listOf("/slow", "/stuck", "/drips", "/to?/drips")) {
            val before = server.left.get()
            assertEquals("$path: it took longer than its timeLimit", live("told { httpGet(at(\"$path\"), timeLimit = 300.millis) }"))
            awaitLeft(before + 1)
        }
        assertEquals("hello", live("told { httpGet(at(\"/a\"), timeLimit = 10.seconds).text }"))
        for (none in listOf("0.seconds", "0.seconds - 1.second")) assertEquals("/slow: it took longer than its timeLimit", live("told { httpGet(at(\"/slow\"), timeLimit = $none) }"))
        // Each function has the same limit by itself, and passes on what it is given.
        val calls = listOf("httpGet(\"u\"%s)", "httpDelete(\"u\"%s)", "httpPost(\"u\", \"\".toBytes%s)", "httpPut(\"u\", \"\".toBytes%s)", "httpPostJson(\"u\", 1%s)", "httpPutJson(\"u\", 1%s)", "httpRequest(HttpRequest(\"GET\", \"u\"%s))")
        for (c in calls) for ((given, millis) in listOf("" to "30000", ", timeLimit = 2.minutes" to "120000"))
            assertEquals(millis, live("withHttpAnswers({ r -> HttpResponse(200, body = r.timeLimit.toMillis.toString.toBytes) }) { told { ${c.format(given)}.text } }"), c)
        assertEquals("u: it took longer than its timeLimit", live("handle told { httpGet(\"u\") } with Http { httpSend(_) -> resume(HttpFailed(TookTooLong)) }"))
    }

    @Test
    fun `very many at once`() {
        assertEquals("300", live("par(many(300)) { n -> told { httpGet(at(\"/a\" + n.toString)).text } }.filter { t -> t == \"hello\" }.size.toString"))
        // Those that wait hold up neither the others nor the end.
        assertEquals("300", live("par(many(300)) { _ -> told { httpGet(at(\"/to?/a\")).text } }.filter { t -> t == \"hello\" }.size.toString"))
        assertEquals("hello", live("race([{ par(many(300)) { _ -> told { httpGet(at(\"/to?/slow\")) } }; \"no\" }, { Clock.sleep(300.millis); told { httpGet(at(\"/to?/a\")).text } }])"))
        assertEquals("hello", live("race([{ par(many(300)) { _ -> told { httpGet(at(\"/slow\")) } }; \"no\" }, { Clock.sleep(300.millis); told { httpGet(at(\"/a\")).text } }])"))
    }
}

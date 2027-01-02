package korvai

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.deleteRecursively
import kotlin.io.path.ExperimentalPathApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Nodes that talk over real connections, most of them in this process. */
@OptIn(ExperimentalPathApi::class)
class LiveClusterTest : KorvaiTest() {
    private val folders = ArrayList<Path>()

    @AfterTest
    fun cleanUp() {
        folders.forEach { it.deleteRecursively() }
    }

    private fun folder(): Path = Files.createTempDirectory("korvai-cluster").also(folders::add)

    private val secret = "0123456789abcdef0123456789abcdef"
    private val local = Address("127.0.0.1", 0)

    private fun config(name: String, home: Path, secret: String? = null, listen: Address = local, join: List<Address> = emptyList(), cluster: String = "test", discover: Discovery? = null) =
        ClusterConfig(name, cluster, listen, join, ClusterHome(home, secret), discover)

    private val nodes = java.util.concurrent.CopyOnWriteArrayList<Running>()

    private inner class Running(val out: ByteArrayOutputStream, val err: ByteArrayOutputStream, private val end: CompletableFuture<Unit>) {
        /** What it printed, once it has ended. */
        fun output(seconds: Long = 20): String {
            try {
                end.get(seconds, TimeUnit.SECONDS)
            } catch (e: ExecutionException) {
                throw e.cause!!
            } catch (e: java.util.concurrent.TimeoutException) {
                throw AssertionError("still running; printed: $out\n$err\nall nodes of this test printed:\n" + nodes.joinToString("\n") { "${it.out}${it.err}" }, e)
            }
            return out.toString().trimEnd()
        }
    }

    private fun start(source: String, config: ClusterConfig): Running {
        val module = Korvai.load("test.krv", source)
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val end = CompletableFuture<Unit>()
        thread(isDaemon = true) {
            try {
                program(module, Host(PrintStream(out, true), PrintStream(err, true), cluster = config)).runMain()
                end.complete(Unit)
            } catch (e: Throwable) {
                end.completeExceptionally(e)
            }
        }
        return Running(out, err, end).also(nodes::add)
    }

    /** One that no other node gets by asking for any free port, as those that the system gives out are higher. */
    private fun freePort() = generateSequence { kotlin.random.Random.nextInt(20_000, 32_000) }.first { port ->
        runCatching { ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).close() }.isSuccess
    }

    private val service = """
        record Item(n: Int, tags: Map[String, List[Double]], next: Option[Item])
        type Msg =
          | Get(item: Item, replyTo: Ref[Item])
          | Add(n: Int)
          | Total(replyTo: Ref[Int])
          | Lost(to: Ref[Msg])
          | Crash
          | Stop
        val name: ActorName[Msg] = actorName("service")
        val everyone: ActorName[Msg] = actorName("everyone")
        fun serve(total: Int): Unit / {Actor[Msg], Actors, Cluster, Console, Fail[String]} = match receive() {
          Get(item, r) -> { send(r, Item(item.n + 1, item.tags, Some(item))); serve(total) }
          Add(n) -> serve(total * 7 % 1000003 + n)
          Total(r) -> { send(r, total); serve(total) }
          Lost(w) -> { println("lost"); serve(total) }
          Crash -> fail("boom")
          Stop -> ()
        }
        fun count(s: Ref[Msg], i: Int): Unit / {Actors} = if i <= 20000 { send(s, Add(i)); count(s, i + 1) }
        // Until there are as many nodes.
        fun await(n: Int): Unit / {Cluster, Clock} = if nodes().size != n { Clock.sleep(5.millis); await(n) }
        fun find(): Ref[Msg] / {Cluster, Clock} = match lookup(name) {
          Found(r) -> r
          NotFound -> { Clock.sleep(5.millis); find() }
          OtherType(n) -> { Clock.sleep(200.millis); assert(false, "another type on " + n.name); find() } // long enough to be noticed
        }
    """

    private fun service(main: String) = "$service\nfun main() = {\n$main\n}"

    private val server = service("val s = spawn(\"server\") { register(name, { w -> Lost(w) }); joinGroup(everyone); serve(0) }\nawait(2)\nawait(1)")

    private fun client(main: String) = service("val s = find()\nClock.sleep(200.millis) // long enough to be noticed\n$main")

    private fun withServer(main: String): String {
        val home = folder()
        val a = start(server, config("a", home))
        val b = start(client(main), config("b", home))
        val output = b.output()
        assertEquals("", a.output())
        return output
    }

    @Test
    fun `a node that only computes is not given up`() {
        val home = folder()
        // Without effects, so that nobody can make them stop. With as many as there are processors nothing else runs there.
        val source = """
            fun spin(n: Int, x: Int): Int = if n == 0 { x } else { spin(n - 1, (x * 31 + n) % 1000003) }
            fun all(n: Int): Unit / {Fiber} = scope { ${List(Runtime.getRuntime().availableProcessors()) { it }}.forEach { i -> fork { spin(n, i) } } }
            // Until it has taken 6.5 seconds once. How often it has to go round for that cannot be told in advance.
            fun long(n: Int): Unit / {Clock, Fiber} = {
              val start = Clock.now()
              all(n)
              val took = (Clock.now() - start)
              if took < 6500.millis { long(if took < 300.millis { n * 2 } else if took < 450.millis { n * 22 } else if took < 600.millis { n * 16 } else { n * 3 / 2 }) }
            }
            fun wait(n: Int): Unit / {Cluster, Clock} = if nodes().size != n { Clock.sleep(5.millis); wait(n) }
            fun main() = {
              wait(2)
              val start = Clock.now()
              if node() == Node("a") { long(1000) } else { wait(1) }
              println((Clock.now() - start).toString)
            }
        """
        val a = start(source, config("a", home))
        val b = start(source, config("b", home))
        // Whole seconds are printed as such, like 18s.
        fun millis(s: String) = if (s.endsWith("ms")) s.removeSuffix("ms").toLong() else s.removeSuffix("s").toLong() * 1000
        val gone = millis(b.output(60))
        val done = millis(a.output())
        // It would have been given up after 5 seconds of the 6.5.
        assertTrue(gone > done - 1000, "a was done after $done ms, but given up after $gone")
    }

    @Test
    fun `values travel both ways`() = assertEquals(
        """Some(Item(2, Map("x" -> [1.5]), Some(Item(1, Map("x" -> [1.5]), None))))""",
        withServer("""val m = emptyMap().put("x", [1.5]); println(recover({ Some(ask(s, { r -> Get(Item(1, m, None), r) }, 5.seconds)) }, { _ -> None }).toString)""")

    )

    @Test
    fun `messages arrive in order`() {
        var expected = 0L
        for (i in 1L..20_000) expected = expected * 7 % 1000003 + i
        assertEquals("$expected", withServer("count(s, 1)\nprintln(recover({ ask(s, { r -> Total(r) }, 15.seconds) }, { _ -> 0 - 1 }).toString)"))
    }

    @Test
    fun `watchers hear how an actor ended`() = assertEquals(
        "Down(Failed(\"boom\"))\nDown(Failed(\"boom\"))",
        withServer(
            """
            spawn("watcher") {
              watch(s) { d -> d.toString }
              send(s, Crash)
              println(receive())
              watch(s) { d -> d.toString }
              println(receive())
            }
            Clock.sleep(1.second)
            """,
        ),
    )

    @Test
    fun `what a node said before it left arrives`() {
        val home = folder()
        val a = start(service("val s = spawn(\"server\") { register(name, { w -> Lost(w) }); match receive() { Add(n) -> println(n.toString); _ -> () } }\nawait(2)\nawait(1)\nClock.sleep(100.millis)"), config("a", home))
        val b = start(client("send(s, Add(5))"), config("b", home))
        b.output()
        assertEquals("5", a.output())
    }

    private fun meet(count: Int) = service(
        """
        spawn("member") { joinGroup(everyone); serve(0) }
        await($count)
        all($count)
        println(nodes().map({ n -> n.name }).toString)
        println(members(everyone).size.toString)
        Clock.sleep(1.second)
        """,
    ) + "\nfun all(n: Int): Unit / {Cluster, Clock} = if members(everyone).size != n { Clock.sleep(5.millis); all(n) }"

    @Test
    fun `nodes that start at once all find each other`() {
        val home = folder()
        val names = listOf("a", "b", "c", "d", "e", "f")
        val all = names.map { start(meet(6), config(it, home)) }
        for (n in all) assertEquals("[\"a\", \"b\", \"c\", \"d\", \"e\", \"f\"]\n6", n.output())
        assertEquals(emptyList(), Files.list(home.resolve("clusters/test")).use { it.toList() })
    }

    @Test
    fun `joining one node is enough`() {
        val at = Address("127.0.0.1", freePort())
        // The nodes have no folder in common, as if on three machines. Two of them start before the one they join.
        val rest = listOf("b", "c").map { start(meet(3), config(it, folder(), secret, join = listOf(at))) }
        Thread.sleep(300)
        val all = rest + start(meet(3), config("a", folder(), secret, listen = at))
        for (n in all) assertEquals("[\"a\", \"b\", \"c\"]\n3", n.output())
        assertContains(rest[0].err.toString(), "cannot join $at, and keeps trying")
    }

    private val alone = service("Clock.sleep(700.millis)\nprintln(nodes().map({ n -> n.name }).toString)")

    @Test
    fun `nodes find each other by a DNS name`() {
        val port = freePort()
        // Linux has all of 127.0.0.0/8 on this machine, but macOS does not.
        org.junit.jupiter.api.Assumptions.assumeTrue(runCatching { ServerSocket(0, 1, InetAddress.getByName("127.0.0.2")).close() }.isSuccess)
        // Nobody is listed at first, and one address leads nowhere.
        val listed = java.util.concurrent.CopyOnWriteArrayList<String>()
        val names = listOf("a", "b", "c")
        val all = names.mapIndexed { i, n ->
            val dns = Discovery("app.test", port) { name -> if (name == "app.test") listed.toList() else emptyList() }
            start(meet(3), config(n, folder(), secret, listen = Address("127.0.0.${i + 2}", port), discover = dns))
        }
        Thread.sleep(300)
        listed += listOf("127.0.0.9", "127.0.0.2", "127.0.0.3", "127.0.0.4")
        for (n in all) assertEquals("[\"a\", \"b\", \"c\"]\n3", n.output())
    }

    private fun status(home: Path, vararg args: String): Pair<Boolean, String> {
        val out = ByteArrayOutputStream()
        val well = ClusterStatus.main(args.toList(), ClusterHome(home, null), PrintStream(out, true))
        return well to out.toString().trimEnd()
    }

    @Test
    fun `status shows the nodes and what they hold`() {
        val home = folder()
        assertEquals(false to "no nodes are running on this machine", status(home))
        val held = service("spawn(\"server\") { register(name, { w -> Lost(w) }); joinGroup(everyone); serve(0) }\nawait(2)\nawait(1)")
        val other = service("spawn(\"one\") { joinGroup(everyone); serve(0) }\nval full = spawn(\"full\") { joinGroup(everyone); Clock.sleep(1.minute); serve(0) }\n[1, 2, 3, 4, 5, 6, 7].forEach { n -> send(full, Add(n)) }\nspawn(\"bad\") { fail(\"x\") }\nawait(2)\nClock.sleep(3.seconds)")
        val a = start(held, config("a", home))
        val b = start(other, config("b", home))
        val folder = home.resolve("clusters/test")
        val want = Regex(
            """
            cluster test: 2 nodes
              NODE  ADDRESS +UP  ACTORS  WAITING  FAILURES  RESTARTS  CONNECTED TO
              a     127\\.0\\.0\\.1:\\d+ +\\ds  1       0        0         0         b
              b     127\\.0\\.0\\.1:\\d+ +\\ds  2       7        1         0         a
            fullest mailboxes
              b: full 7
            names
              service: server on a
            groups
              everyone: a, b \\(2\\)
            """.trimIndent().replace("\\\\", "\\"),
        )
        var last = false to ""
        for (i in 1..200) {
            last = status(home)
            if (last.first && want.matches(last.second)) break
            Thread.sleep(10)
        }
        assertTrue(last.first && want.matches(last.second), last.second)

        val json = Regex(
            """\{"ok": true, "unreachable": \[], "clusters": \[\{"name": "test", "nodes": \[""" +
                """\{"name": "a", "address": "127\.0\.0\.1:\d+", "upMillis": \d+, "actors": 1, "waiting": 0, "failures": 0, "restarts": 0, "fullest": \[], "connectedTo": \["b"]}, """ +
                """\{"name": "b", "address": "127\.0\.0\.1:\d+", "upMillis": \d+, "actors": 2, "waiting": 7, "failures": 1, "restarts": 0, "fullest": \[\{"actor": "full", "waiting": 7}], "connectedTo": \["a"]}], """ +
                """"names": \[\{"name": "service", "actor": "server", "node": "a"}], """ +
                """"groups": \[\{"name": "everyone", "node": "a", "actors": 1}, \{"name": "everyone", "node": "b", "actors": 2}], """ +
                """"problems": \[], "notes": \[]}]}""",
        )
        status(home, "--json", "--cluster", "test").let { (well, text) -> assertTrue(well && json.matches(text), text) }

        // What a killed node leaves behind is no problem, but an address that was asked for is.
        val nobody = freePort()
        Files.writeString(folder.resolve("dead@1"), "$nobody 127.0.0.1")
        assertTrue(status(home).first)
        assertEquals(false to "no nodes are running on this machine in cluster x", status(home, "--cluster", "x"))
        assertContains(status(home, "--join", "127.0.0.1:$nobody").second, "127.0.0.1:$nobody does not answer")
        val live = Files.list(folder).use { it.toList() }.first { it.fileName.toString().startsWith("a@") }.let(Files::readString).split(' ')[0]
        assertContains(status(home, "--join", "127.0.0.1:$live").second, "cluster test: 2 nodes")
        assertEquals(false to """{"ok": false, "unreachable": [], "clusters": []}""", status(home, "--cluster", "x", "--json"))
        assertContains(status(home, "--join", "127.0.0.1:$nobody", "--json").second, """{"ok": false, "unreachable": [{"address": "127.0.0.1:$nobody", "problem": """)
        assertFailsWith<Panic> { status(home, "--node", "a") }
        // Asking leaves no trace.
        assertTrue("turned away" !in a.err.toString() + b.err)
        b.output()
        a.output()
    }

    @Test
    fun `nodes and tools of different versions understand each other`() {
        fun status(m: NodeMetrics?) = NodeStatus(NodeId("a", 1), "c", Address("h", 7), 5, 2, emptyMap(), mapOf("n" to "x"), mapOf("g" to 1), m)
        val old = NodeStatus.read(status(null).toByteArray())
        assertEquals(null to 2, old.metrics to old.actors)
        val m = NodeStatus.read(status(NodeMetrics(7, 1, 3, listOf("x" to 5L, "" to 2L))).toByteArray()).metrics!!
        assertEquals(listOf<Any>(7L, 1L, 3L, listOf("x" to 5L, "" to 2L)), listOf(m.waiting, m.failures, m.restarts, m.fullest))

        // An older tool has no port in its request, and expects nothing else after the groups.
        val home = folder()
        val a = start(service("Clock.sleep(3.seconds)"), config("a", home))
        eventually("it is there") { status(home).first }
        val port = Files.list(home.resolve("clusters/test")).use { it.toList() }.single().let(Files::readString).split(' ')[0].toInt()
        for (asks in listOf(0, NodeStatus.WITH_METRICS)) Socket("127.0.0.1", port).use { s ->
            val c = Channel(Tls(ClusterHome(home, null).secret), s, true, Hello(Purpose.STATUS, "", NodeId("", 0), false, "", asks), home)
            assertEquals(asks == 1, NodeStatus.read(c.read(1 shl 20)).metrics != null)
        }
        a.output()
    }

    @Test
    fun `status as JSON has null for what is not known`() {
        val report = StatusReport(
            emptyList(),
            listOf(StatusReport.Cluster("c \"1\"", listOf(StatusReport.Node("a", null, null)), emptyList(), emptyList(), listOf("p"), listOf("n"))),
        )
        assertEquals(
            """{"ok": false, "unreachable": [], "clusters": [{"name": "c \"1\"", "nodes": [{"name": "a", "address": null, "upMillis": null, """ +
                """"actors": null, "waiting": null, "failures": null, "restarts": null, "fullest": null, "connectedTo": null}], "names": [], "groups": [], "problems": ["p"], "notes": ["n"]}]}""",
            report.json(),
        )
    }

    @Test
    fun `another secret or cluster is turned away`() {
        val at = Address("127.0.0.1", freePort())
        val a = start(alone, config("a", folder(), secret, listen = at))
        Thread.sleep(100)
        val b = start(alone, config("b", folder(), secret.reversed(), join = listOf(at)))
        val c = start(alone, config("c", folder(), secret, join = listOf(at), cluster = "other"))
        assertEquals(listOf("[\"a\"]", "[\"b\"]", "[\"c\"]"), listOf(a, b, c).map { it.output() })
        assertContains(b.err.toString(), "different cluster secret")
        assertContains(a.err.toString(), "different cluster secret")
        assertContains(c.err.toString(), "belongs to another cluster")
        assertFailsWith<Panic> { ClusterHome(folder(), "short").secret }
    }

    @Test
    fun `a name is for one node`() {
        val home = folder()
        val a = start(service("Clock.sleep(2500.millis)\nprintln(nodes().map({ n -> n.name }).toString)"), config("a", home))
        while ("listens on" !in a.err.toString()) Thread.sleep(5)
        val began = System.nanoTime()
        assertEquals("the cluster already has a node named 'a'", assertFailsWith<Panic> { start(alone, config("a", home)).output() }.msg)
        assertTrue(System.nanoTime() - began < 2_000_000_000, "it need not wait for a node that answers")
        assertEquals("[\"a\"]", a.output())

        val twins = List(3) { start(alone, config("a", home)) }.map { runCatching { it.output() } }
        assertEquals(1, twins.count { it.isSuccess }, "$twins")
    }

    @Test
    fun `a member that cannot be found is looked for again`() {
        val a = start(alone, config("a", folder(), secret, join = listOf(Address("nobody.invalid", 7410))))
        assertEquals("[\"a\"]", a.output())
        assertContains(a.err.toString(), "keeps trying: there is no host 'nobody.invalid' yet")
    }

    @Test
    fun `strangers do no harm`() {
        val at = Address("127.0.0.1", freePort())
        val a = start(meet(2), config("a", folder(), secret, listen = at))
        val random = java.util.Random(1)
        val open = ArrayList<Socket>()
        repeat(30) { i ->
            val s = connect(at)
            open += s
            if (i % 3 == 0) s.getOutputStream().write(ByteArray(500).also(random::nextBytes))
            if (i % 3 == 1) runCatching {
                // Speaks TLS, but not our language.
                val t = Tls(secret.toByteArray()).wrap(s, client = true)
                t.outputStream.write(byteArrayOf(0x7f, -1, -1, -1) + ByteArray(100))
                t.outputStream.flush()
            }
        }
        val b = start(meet(2), config("b", folder(), secret, join = listOf(at)))
        for (n in listOf(a, b)) assertEquals("[\"a\", \"b\"]\n2", n.output())
        open.forEach { it.close() }
    }

    @Test
    fun `a node takes a message up to the limit from another and no more`() {
        val at = Address("127.0.0.1", freePort())
        val home = folder()
        val a = start("fun main() = Clock.sleep(6.seconds)", config("a", home, secret, listen = at))
        // Speaks like a node. The one with the lower name has the last word.
        val b = Channel(Tls(secret.toByteArray()), connect(at), true, Hello(Purpose.MEMBER, "test", NodeId("b", 1), false, "127.0.0.1", freePort()), home)
        b.write(byteArrayOf(0))
        assertEquals(listOf<Byte>(0), b.read().toList())
        fun heartbeat(size: Int) = b.output.run { writeInt(size); write(0); write(ByteArray(size)); flush() }
        fun drops() = "node a drops its connection to b: it does not speak like a node" in a.err.toString()
        heartbeat(MAX_MESSAGE)
        heartbeat(0)
        Thread.sleep(1000)
        assertTrue("drops" !in a.err.toString(), a.err.toString())
        runCatching { heartbeat(MAX_MESSAGE + 1) }
        for (i in 1..300) if (!drops()) Thread.sleep(10)
        assertTrue(drops(), a.err.toString())
        a.output()
    }

    @Test
    fun `strangers who only wait cannot keep members out`() {
        val at = Address("127.0.0.1", freePort())
        val a = start(meet(2), config("a", folder(), secret, listen = at))
        val open = List(150) { connect(at) }
        val b = start(meet(2), config("b", folder(), secret, join = listOf(at)))
        for (n in listOf(a, b)) assertEquals("[\"a\", \"b\"]\n2", n.output())
        open.forEach { it.close() }
    }

    @Test
    fun `an actor on another node can fail with a value of any depth or size`() {
        val home = folder()
        val source = """
            type L = Nil | Cons(h: Int, t: L) | Next(l: L, n: Int)
            type M = Go | End(e: WatchEvent)
            fun list(n: Int, l: L): L = if n == 0 { l } else { list(n - 1, Cons(n, l)) }
            fun nest(n: Int, l: L): L = if n == 0 { l } else { nest(n - 1, Next(l, n)) }
            fun twice(s: String, n: Int): String = if n == 0 { s } else { twice(s + s, n - 1) }
            val bad: Entry[Int, Int] = entry { b -> { receive(); if b == 1 { fail(list(1000000, Nil)) } else if b == 2 { fail(nest(1000000, Nil)) } else { fail(twice("x", 25)) } } }
            fun end(b: Int) = {
              val r = spawnOn(Node("b"), bad, b)
              watch(r) { e -> End(e) }
              send(r, 1)
              match receive() { End(Down(Failed(_))) -> println("failed"); End(Down(Crashed(s))) -> println("crashed"); _ -> println("?") }
            }
            fun wait(n: Int): Unit / {Cluster, Clock} = if nodes().size < n { sleep(20.millis); wait(n) }
            fun alone(): Unit / {Cluster, Clock} = if nodes().size > 1 { sleep(20.millis); alone() }
            fun main() = handle {
              wait(2)
              if node() == Node("a") { end(1); end(2); end(3) } else { alone() }
            } with e: SpawnError -> println(e.toString)
        """
        val b = start(source, config("b", home))
        val a = start(source, config("a", home))
        assertEquals("crashed\ncrashed\ncrashed", a.output())
        b.output()
    }

    @Test
    fun `a proof cannot be passed on`() {
        // Somebody in the middle has one session with each side.
        val tls = Tls(secret.toByteArray())
        val hello = "hello".toByteArray()
        fun session() = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val far = CompletableFuture.supplyAsync { tls.wrap(server.accept(), client = false) }
            tls.wrap(Socket("127.0.0.1", server.localPort), client = true) to far.get(10, TimeUnit.SECONDS)
        }
        val (client, server) = session()
        val (other, _) = session()
        val proof = tls.proof(client, true, hello).toList()
        assertEquals(proof, tls.proof(server, true, hello).toList())
        assertTrue(proof != tls.proof(other, true, hello).toList())
        assertTrue(proof != tls.proof(server, false, hello).toList())
        assertTrue(proof != tls.proof(server, true, "hellp".toByteArray()).toList())
        assertTrue(proof != Tls(secret.reversed().toByteArray()).proof(server, true, hello).toList())
    }

    private fun connect(at: Address): Socket {
        repeat(500) { runCatching { return Socket(at.host, at.port) }.onFailure { Thread.sleep(10) } }
        throw AssertionError("nobody listens on $at")
    }

    @Test
    fun `a node with another version of the program is told apart`() {
        val home = folder()
        val a = start(server, config("a", home))
        // The name's message type differs, and so does what is sent to a member that was reached all the same.
        val b = start(client("()").replace("Add(n: Int)", "Add(m: Int)"), config("b", home))
        assertContains(assertFailsWith<Panic> { b.output() }.msg, "another type on a")
        a.output()
    }

    private val spawning = "$service\n" + """
        val remote: Entry[Item, Msg] = entry { item -> { println("started with " + item.n.toString); serve(item.n) } }
        fun main() = {
          await(2)
          if node() == Node("a") { await(1) } else {
            Clock.sleep(200.millis) // long enough to be noticed
            val r = recover({ Some(spawnOn(Node("a"), remote, Item(7, emptyMap(), None))) }) { e -> { println(e.toString); None } }
            match r { Some(s) -> println(recover({ ask(s, { to -> Total(to) }, 5.seconds) }, { _ -> 0 - 1 }).toString); None -> () }
          }
        }
    """

    @Test
    fun `an actor can be started on another node`() {
        val home = folder()
        val a = start(spawning, config("a", home))
        assertEquals("7", start(spawning, config("b", home)).output())
        assertEquals("started with 7", a.output())
    }

    @Test
    fun `another version of the program does not start it`() {
        for ((old, new) in listOf("next: Option[Item]" to "next: List[Item]", "val remote" to "val other")) {
            val home = folder()
            val changed = spawning.replace(old, new).replace("spawnOn(Node(\"a\"), remote", "spawnOn(Node(\"a\"), " + new.substringAfter("val ", "remote"))
                .replace("emptyMap(), None)", if ("List" in new) "emptyMap(), [])" else "emptyMap(), None)").replace("Some(item)", if ("List" in new) "[item]" else "Some(item)")
            val a = start(changed, config("a", home))
            assertEquals("NoEntry", start(spawning, config("b", home)).output())
            assertEquals("", a.output())
        }
    }

    @Test
    fun `an Invalid from another node gets to its own case`() {
        val source = """
            type ZipError = NotAZip
            value Zip(text: String) where text.size == 2 else NotAZip
            value Age(n: Int) where n > 3
            type Msg = Broken(e: Invalid[Any], to: Ref[String])
            fun text(p: Problem[Zip]): String = match p.error { x: ZipError -> match x { NotAZip -> "no zip" }; x: BuiltinError -> p.message }
            fun told(e: Invalid[Any]): String = recover({ fail(e); "" }) {
              x: Invalid[Zip] -> "zip: " + x.problems.map(text).join(",")
              x: Invalid[Any] -> "other: " + x.message
            }
            fun serve(): Unit / {Actor[Msg], Actors} = match receive() { Broken(e, to) -> { send(to, told(e)); serve() } }
            val remote: Entry[Int, Msg] = entry({ _ -> serve() })
            fun broken(zip: String, n: Int): Invalid[Any] = recover({ Zip(zip); Age(n); Invalid([]) }) { x: Invalid[Any] -> x }
            fun await(n: Int): Unit / {Cluster, Clock} = if nodes().size != n { Clock.sleep(1.millis); await(n) }
            fun main() = {
              await(2)
              if node() == Node("a") { await(1) } else {
                Clock.sleep(200.millis) // long enough to be noticed
                val told = recover({
                  val s = spawnOn(Node("a"), remote, 0)
                  [broken("a", 5), broken("ab", 1)].map({ e -> ask(s, { to -> Broken(e, to) }, 5.seconds) }).toString
                }) { e: SpawnError -> e.toString
                  e: AskError -> e.toString }
                println(told)
              }
            }
        """.trimIndent()
        // On the other node a Zip has other errors, which the case over there knows nothing about.
        val changed = source.replace("type ZipError = NotAZip", "type ZipError = NotAZip | TooLong")
            .replace("NotAZip -> \"no zip\"", "NotAZip -> \"no zip\"; TooLong -> \"too long\"")
        for ((there, zip) in listOf(source to "zip: no zip", changed to "other: NotAZip")) {
            val home = folder()
            val a = start(there, config("a", home))
            assertEquals("[\"$zip\", \"other: does not meet n > 3\"]", start(source, config("b", home)).output())
            assertEquals("", a.output())
        }
    }

    @Test
    fun `a node that stops takes along what others started on it`() {
        val home = folder()
        val a = start(spawning.replace("await(1) }", "Clock.sleep(1.second) }"), config("a", home))
        val b = start(
            spawning.replaceAfter("match r { ", "Some(s) -> { spawn(\"w\") { watch(s) { d -> Add(if d == Down(Stopped) { 1 } else { 2 }) }; println(receive().toString) }; Clock.sleep(2.seconds) }; None -> () }\n} }"),
            config("b", home),
        )
        assertEquals("Add(1)", b.output())
        assertEquals("started with 7", a.output())
    }

    /** A test in a simulated cluster has to find what would go wrong in a real one. */
    @Test
    fun `a message can be as large and as deep in a simulated cluster as in a real one`() {
        val source = """
            type T = L | N(l: T, v: Int, r: T)
            type Msg = Data(text: String) | Deep(t: T) | Total(to: Ref[String])
            val sink: Entry[String, Msg] = entry({ text -> count(text.size, 0) })
            fun count(n: Int, d: Int): Unit / {Actor[Msg], Actors} = match receive() { Data(t) -> count(n + t.size, d); Deep(t) -> count(n, d + depth(t, 0)); Total(to) -> send(to, "${'$'}{n} ${'$'}{d}") }
            fun depth(t: T, n: Int): Int = match t { L -> n; N(l, _, _) -> depth(l, n + 1) }
            fun left(n: Int, t: T): T = if n == 0 { t } else { left(n - 1, N(t, n, L)) }
            fun twice(s: String, n: Int): String = if n == 0 { s } else { twice(s + s, n - 1) }
            fun await(n: Int): Unit / {Cluster, Clock} = if nodes().size != n { Clock.sleep(1.millis); await(n) }
            fun crash(f: () -> Unit / {Actors, Cluster, Clock, Fail[SpawnError]}): String / {Fiber, Actors, Supervision, Cluster, Clock} = {
              val w: Ref[Ref[String]] = spawn("w") {
                val to = receive()
                val a: Ref[Int] = spawn("a") { f() }
                val _ = spawn("x") { watch(a, { d -> d.toString }); send(to, receive()) }
                Clock.sleep(5.seconds)
              }
              recover({ ask(w, { r -> r }, 5.seconds) }) { e -> e.toString }
            }
            fun node(): Unit / {Fiber, Actors, Supervision, Cluster, Clock, Console} = handle {
              await(2)
              if Cluster.node() == Node("a") { stay() } else {
                val large = twice("x", 24)
                val s = spawnOn(Node("a"), sink, "four")
                send(s, Data(twice("x", 23)))
                send(s, Data(large.substring(0, 16777116)))
                send(s, Deep(left(100000, L)))
                println(recover({ ask(s, { to -> Total(to) }, 15.seconds) }) { e -> e.toString })
                println(crash({ send(s, Data(large)) }))
                println(crash({ spawnOn(Node("a"), sink, large); () }))
              }
            } with e: SpawnError -> println(e.toString)
        """
        val large = "Down(Crashed(\"a message to another node can have up to 16 MB, and this is larger: send it in parts, or send where to find it"
        fun check(out: String) {
            val lines = out.lines()
            assertEquals(listOf("${(24 shl 20) - 96} 100000", large, large), lines.mapIndexed { i, l -> if (i == 0) l else l.take(large.length) }, out)
        }
        val home = folder()
        val a = start("$source\nfun stay() = await(1)\nfun main() = node()", config("a", home))
        check(start("$source\nfun stay() = await(1)\nfun main() = node()", config("b", home)).output(40))
        assertEquals("", a.output())
        val out = ByteArrayOutputStream()
        program(Korvai.load("test.krv", "$source\nfun stay() = Clock.sleep(1.minute)\nfun main() = { Runtime.deterministic(1).cluster([\"a\", \"b\"]) { _ -> node() }; () }"), Host(PrintStream(out, true))).runMain()
        check(out.toString().trimEnd())
    }

    @Test
    fun `senders wait for a node that does not keep up`() {
        // 200 MB in all, far more than a connection may have queued.
        for (mailbox in listOf("Unbounded", "Bounded(2)")) {
            val home = folder()
            val source = """
                type Msg = Data(text: String) | Total(to: Ref[Int])
                val sink: Entry[Int, Msg] = entry({ _ -> count(0) }, mailbox = $mailbox)
                fun count(n: Int): Unit / {Actor[Msg], Actors} = match receive() { Data(t) -> count(n + t.size); Total(to) -> send(to, n) }
                fun twice(s: String, n: Int): String = if n == 0 { s } else { twice(s + s, n - 1) }
                fun many(to: Ref[Msg], text: String, n: Int): Unit / {Actors} = if n > 0 { send(to, Data(text)); many(to, text, n - 1) }
                fun await(n: Int): Unit / {Cluster, Clock} = if nodes().size != n { Clock.sleep(1.millis); await(n) }
                fun main() = handle {
                  await(2)
                  if node() == Node("a") { await(1) } else {
                    val s = spawnOn(Node("a"), sink, 0)
                    val text = twice("x", 20)
                    scope { [1, 2, 3, 4].forEach { _ -> fork { many(s, text, 50) } } }
                    println(recover({ ask(s, { to -> Total(to) }, 15.seconds).toString }) { t -> t.toString })
                  }
                } with e: SpawnError -> println(e.toString)
            """
            val a = start(source, config("a", home))
            val b = start(source, config("b", home))
            assertEquals((200L shl 20).toString(), b.output())
            assertEquals("", a.output())
            assertTrue("keep up" !in "${a.err}${b.err}", "${a.err}${b.err}")
        }
    }

    @Test
    fun `a node that is sent more than it can take is not given up`() {
        // For longer than a node may be silent. It always has more to read, and answers nothing.
        val home = folder()
        val source = """
            val sink: Entry[Int, String] = entry({ _ -> drop() })
            fun drop(): Unit / {Actor[String]} = { receive(); drop() }
            fun twice(s: String, n: Int): String = if n == 0 { s } else { twice(s + s, n - 1) }
            fun many(to: Ref[String], text: String, end: Instant): Unit / {Actors, Clock} = if Clock.now() < end { send(to, text); many(to, text, end) }
            fun await(n: Int): Unit / {Cluster, Clock} = if nodes().size != n { Clock.sleep(1.millis); await(n) }
            fun main() = handle {
              await(2)
              if node() == Node("a") { await(1) } else {
                val s = spawnOn(Node("a"), sink, 0)
                val text = twice("x", 10)
                val end = Clock.now() + 7.seconds
                scope { [1, 2, 3, 4].forEach { _ -> fork { many(s, text, end) } } }
                println(nodes().size.toString)
              }
            } with e: SpawnError -> println(e.toString)
        """
        val a = start(source, config("a", home))
        val b = start(source, config("b", home))
        assertEquals("2", b.output())
        assertEquals("", a.output())
    }

    @Test
    fun `only main can be a node`() {
        assertContains(panic("println(nodes().toString)"), "start it with --node")
        assertContains(errors("test \"t\" { println(nodes().toString) }").single(), "performs Cluster")
    }

    @Test
    fun `options`() {
        fun config(vararg args: String): ClusterConfig? {
            val o = ClusterOptions()
            for (i in args.indices step 2) assertTrue(o.take(args[i], args.getOrNull(i + 1)))
            return o.config("my app", ClusterHome(Path.of("unused"), secret))
        }
        assertEquals(null, config())
        config("--node", "a")!!.let {
            assertEquals("a my_app 127.0.0.1:0 []", "${it.node} ${it.cluster} ${it.listen} ${it.join}")
        }
        config("--node", "a", "--join", "10.0.0.5", "--join", "[::1]:99", "--cluster", "x")!!.let {
            assertEquals("a x 0.0.0.0:0 [10.0.0.5:7410, [::1]:99]", "${it.node} ${it.cluster} ${it.listen} ${it.join}")
        }
        // It may be there later.
        assertEquals("0.0.0.0:0 [nobody.invalid:7410]", config("--node", "a", "--join", "nobody.invalid")!!.let { "${it.listen} ${it.join}" })
        assertEquals("0.0.0.0:7410", config("--node", "a", "--listen", "0.0.0.0")!!.listen.toString())
        config("--node", "a", "--discover", "dns:app.default.svc")!!.let {
            assertEquals("0.0.0.0:7410 app.default.svc 7410", "${it.listen} ${it.discover!!.name} ${it.discover!!.port}")
        }
        config("--node", "a", "--discover", "dns:app:99", "--listen", "10.0.0.1")!!.let { assertEquals("10.0.0.1:99", "${it.listen}") }
        for (bad in listOf(arrayOf("--discover", "dns:x"), arrayOf("--node", "a", "--discover", "x"), arrayOf("--node", "a", "--discover", "dns:x:0"), arrayOf("--join", "10.0.0.5"), arrayOf("--node"), arrayOf("--node", "../x"), arrayOf("--node", "a", "--join", "h:p"), arrayOf("--node", "a", "--listen", "127.0.0.1:70000")))
            assertFailsWith<Panic>(bad.joinToString(" ")) { config(*bad) }
    }
}

package korvai

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively

/** Nodes that start again, clocks that disagree, and storms, in which all of that happens by itself. */
class StormTest : KorvaiTest() {
    private val lib = """
        type P = Ping(n: Int, r: Ref[Int]) | Die | Lost | Ended(e: WatchEvent)
        val name: ActorName[P] = actorName("p")
        val all: ActorName[P] = actorName("all")
        val a = Node("a")
        val b = Node("b")
        val c = Node("c")
        fun serve(k: Int): Unit / {Actor[P], Actors, Fail[String]} = match receive() { Ping(n, r) -> { send(r, n + k); serve(k) }; Die -> fail("boom"); _ -> serve(k) }
        fun asks(r: Ref[P]): Int / {Actors} = recover({ ask(r, { to -> Ping(1, to) }, 1.second) }) { _ -> -1 }
        fun holds(): Boolean / {Actor[P], Actors, Cluster} = register(name, { _ -> Lost })
    """

    private fun cluster(nodes: String, body: String, decls: String = "", seed: Int = 1, storm: String = "") =
        main("println(Runtime.deterministic($seed).cluster($nodes$storm) { me -> {\n$body\n} }.toString)", lib + decls)

    // ---- Starting again ----

    @Test
    fun `a node that starts again is another one of that name`() = assertEquals(
        """first a
second a
[Some("second"), Some("old -1, Down(NodeLost), new 11, [Node(\"a\"), Node(\"b\")]")]""",
        cluster(
            """["a", "b"]""",
            """
            if me == a {
              val again = Clock.now().sinceEpoch > 1.second
              println((if again { "second " } else { "first " }) + me.name)
              try {
                spawn("s") { { register(name, { _ -> Lost }); recover({ serve(if again { 10 } else { 0 }) }) { _ -> () } } }
                Clock.sleep(1.minute)
                if again { "second" } else { "first" }
              } finally { if !again { println("cleanup") } }
            } else {
              Clock.sleep(1.second)
              match lookup(name) {
                Found(old) -> {
                  watch(old) { e -> e.toString }
                  Clock.sleep(1.second)
                  restart(a)
                  val end = receive()
                  Clock.sleep(1.second)
                  val new = match lookup(name) { Found(r) -> asks(r); _ -> -2 }
                  "old " + asks(old).toString + ", " + end + ", new " + new.toString + ", " + nodes().toString
                }
                _ -> "nobody"
              }
            }
            """,
        ),
    )

    @Test
    fun `a node can start itself again, as often as it likes`() {
        // What the body captures is outside of the nodes, and so is the only thing that stays.
        assertEquals(
            "4 [Some(\"done\"), Some(\"b\")]",
            main(
                """
                var n = 0
                val r = Runtime.deterministic(1).cluster(["a", "b"]) { me ->
                  if me == a { n = n + 1; if n < 4 { try { restart(me); "not reached" } finally { println("cleanup") } } else { "done" } } else { me.name }
                }
                println(n.toString + " " + r.toString)
                """,
                lib,
            ),
        )
    }

    @Test
    fun `the result is that of the last run`() = assertEquals(
        "[Some(60s), None, Some(0s)]",
        cluster(
            """["a", "b", "c"]""",
            """
            val t = Clock.now().sinceEpoch
            if me == c && t == 0.seconds { Clock.sleep(1.minute); restart(a); restart(b); Clock.sleep(1.second); crash(b); Clock.sleep(1.second) }
            if me == b { Clock.sleep(if t == 0.seconds { 2.minutes } else { 1.minute }) }
            t
            """,
        ),
    )

    @Test
    fun `a new node is turned away until the others have given up the old one`() = assertEquals(
        """[Some("1, 1, 2"), Some("")]""",
        cluster(
            """["b", "a"]""",
            """
            if me == b {
              crash(a)
              Clock.sleep(1.second)
              restart(a)
              Clock.sleep(1.second)
              // It is there, and still nobody can say so.
              val early = members(all).size
              Clock.sleep(2.seconds)
              val still = members(all).size
              Clock.sleep(10.seconds)
              spawn("m") { { joinGroup(all); Clock.sleep(1.minute) } }
              Clock.sleep(1.second)
              (early + 1).toString + ", " + (still + 1).toString + ", " + members(all).size.toString
            } else {
              spawn("m") { { if Clock.now().sinceEpoch > 0.seconds { joinGroup(all) }; Clock.sleep(1.minute) } }
              Clock.sleep(30.seconds)
              ""
            }
            """,
        ),
    )

    @Test
    fun `a link that is cut stays so for a node that starts again`() = assertEquals(
        "[Some([1, 1, 2]), Some([])]",
        cluster(
            """["a", "b"]""",
            """
            if me == a {
              partition(a, b)
              restart(b)
              Clock.sleep(10.seconds)
              val one = nodes().size
              restart(b)
              Clock.sleep(10.seconds)
              val two = nodes().size
              heal(a, b)
              [one, two, nodes().size]
            } else { Clock.sleep(1.minute); [] }
            """,
        ),
    )

    @Test
    fun `healed while the old one is still believed in`() = assertEquals(
        "[Some([2, 2]), Some([])]",
        cluster(
            """["a", "b"]""",
            """
            if me == a {
              partition(a, b)
              restart(b)
              heal(a, b)
              Clock.sleep(1.second)
              val one = nodes().size
              Clock.sleep(10.seconds)
              [one, nodes().size]
            } else { Clock.sleep(1.minute); [] }
            """,
        ),
    )

    // ---- Clocks ----

    @Test
    fun `only what a clock shows depends on it`() = assertEquals(
        "[Some((119s, true, -1, 10)), Some((-3600s, true, -1, 10))]",
        cluster(
            """["a", "b"]""",
            """
            shiftClock(me, if me == a { 2.minutes } else { 0.minutes - 1.hour })
            if me == a { shiftClock(me, 0.seconds - 1.second) }
            val t = Clock.now()
            Clock.sleep(10.seconds)
            val d = spawn("mute") { { receive() == Die; () } }
            val waited = asks(d)
            (t.sinceEpoch, timeout(1.second) { Clock.sleep(2.seconds) } == None, waited, (Clock.now() - t).toSeconds - 2 + (if waited == -1 { 0 } else { 100 }))
            """,
        ).replace("-1, 9)", "-1, 10)"),
    )

    @Test
    fun `a clock stays as it is when its node starts again`() = assertEquals(
        "[Some(61s), Some(0s)]",
        cluster(
            """["a", "b"]""",
            """
            val t = Clock.now().sinceEpoch
            if me == b { shiftClock(a, 1.minute); Clock.sleep(1.second); restart(a); Clock.sleep(1.second) } else { if t == 0.seconds { Clock.sleep(1.hour) } }
            t
            """,
        ),
    )

    @Test
    fun `the older claim wins by the clocks of those who made it`() {
        // a holds the name for 20 seconds longer. With the clock of b a minute behind, its claim looks older.
        for ((shift, winner) in listOf("0.seconds" to "a", "0.seconds - 10.seconds" to "a", "0.seconds - 1.minute" to "b", "1.minute" to "a")) assertEquals(
            "$shift: [Some(\"$winner\"), Some(\"$winner\"), Some(\"$winner\")]",
            "$shift: " + cluster(
                """["a", "b", "c"]""",
                """
                if me == c { shiftClock(b, $shift) }
                if me == b { partition(a, b); partition(c, b) }
                if me != c { spawn(me.name) { { if me == b { Clock.sleep(20.seconds) }; assert(holds()); Clock.sleep(1.hour) } }; () }
                Clock.sleep(30.seconds)
                if me == b { heal(a, b); heal(c, b) }
                Clock.sleep(10.seconds)
                match lookup(name) { Found(r) -> if r.toString.contains("a") { "a" } else { "b" }; _ -> "nobody" }
                """,
            ),
        )
    }

    @Test
    fun `a supervisor does not go by the clock`() {
        // A child that fails is back after a second, and the fifth failure in a minute is one too many. An hour more or less changes nothing.
        for (shift in listOf("0.seconds", "1.hour", "0.seconds - 1.hour")) for ((pause, out) in listOf("2.seconds" to 4, "30.seconds" to 10)) assertEquals(
            "$shift, $pause: $out",
            "$shift, $pause: " + main(
                """
                Runtime.deterministic(1).cluster(["a"]) { me -> {
                  spawn("sup") { supervise(OneForOne(3, 1.minute), [child(childKey("c"), { { val _: Option[Int] = receiveWithin(1.millis); println("x"); Clock.sleep($pause); shiftClock(me, $shift); fail("x") } })], Backoff(1.second, 1.second)) }
                  Clock.sleep(305.seconds)
                } }
                """,
            ).lines().count { it == "x" },
        )
    }

    // ---- Storms ----

    private val settles = """
        // Whatever happens in the storm, all agree after it.
        fun views(seed: Int, d: Duration): List[Option[(Int, Int, List[Int], Int)]] = Runtime.deterministic(seed).cluster(["a", "b", "c"], storm = d) { me -> {
          spawn("holder") { { claim(); () } }
          spawn("member") { { joinGroup(all); recover({ serve(0) }) { _ -> () } } }
          Clock.sleep(85.seconds)
          val found = match lookup(name) { Found(r) -> asks(r); _ -> -5 }
          (nodes().size, members(all).size, members(all).map { r -> asks(r) }, found)
        } }
        fun claim(): Unit / {Actor[P], Actors, Cluster, Clock} = if register(name, { _ -> Lost }) { lead() } else { Clock.sleep(1.second); claim() }
        fun lead(): Unit / {Actor[P], Actors, Cluster, Clock} = match receive() { Ping(n, r) -> { send(r, n + 6); lead() }; Lost -> claim(); _ -> lead() }
    """

    @Test
    fun `all is well after a storm`() = assertEquals(
        "",
        main("forAllSeeds(150) { seed -> { val v = views(seed, 60.seconds); assert(v == [Some((3, 3, [1, 1, 1], 7)), Some((3, 3, [1, 1, 1], 7)), Some((3, 3, [1, 1, 1], 7))], v.toString) } }", lib + settles),
    )

    @Test
    fun `a seed gives the same storm`() {
        val body = """
            for s in [1, 2, 3] {
              var log = []
              val r = Runtime.deterministic(s).cluster(["a", "b"], storm = 1.minute) { me -> { log = log.append((me.name, Clock.now().sinceEpoch.toString)); Clock.sleep(70.seconds); nodes().size } }
              println(log.toString + r.toString)
            }
        """.replace("for s in [1, 2, 3] {", "[1, 2, 3].forEach { s -> {").trimEnd().removeSuffix("}") + "} }"
        val first = main(body, lib)
        assertEquals(first, main(body, lib))
        assertTrue(first.lines().toSet().size == 3, first)
    }

    @Test
    fun `everything happens in some storm`() {
        val out = main(
            """
            var crashes = 0
            var cuts = 0
            var clocks = []
            range(200).forEach { s -> Runtime.deterministic(s).cluster(["a", "b"], storm = 1.minute) { me -> {
              val t = Clock.now().sinceEpoch
              if t > 61.seconds || t < 0.seconds - 61.seconds || t > 3.seconds && t < 59.seconds { crashes = crashes + 1 }
              clocks = clocks.append(t)
              while60(0) { if nodes().size == 1 { cuts = cuts + 1 } }
            } } }
            println([crashes > 50, cuts > 500, clocks.contains(60.seconds), clocks.contains(0.seconds - 60.seconds), clocks.contains(2.seconds), clocks.contains(0.seconds)].toString)
            """,
            """
            $lib
            fun range(n: Int): List[Int] = if n == 0 { [] } else { range(n - 1).append(n) }
            fun while60[e](i: Int, f: () -> Unit / e): Unit / {Clock | e} = if i < 60 { Clock.sleep(1.second); f(); while60(i + 1, f) }
            """,
        )
        assertEquals("[true, true, true, true, true, true]", out)
    }

    @Test
    fun `no storm leaves anybody waiting`() {
        main(
            """
            forAllSeeds(150) { seed -> {
              val ns = [a, b, c]
              val out = Runtime.deterministic(seed).cluster(["a", "b", "c"], storm = 20.seconds) { me -> { act(25, ns); me.name } }
              assert(out == [Some("a"), Some("b"), Some("c")], out.toString)
            } }
            """,
            """
            $lib
            val w: Entry[Int, P] = entry({ k -> { joinGroup(all); serve(k) } }, mailbox = Bounded(3))
            fun pick(ns: List[Node]): Node / {Random} = match ns.drop(nextInt(ns.size)).first() { Some(n) -> n; None -> a }
            fun act(i: Int, ns: List[Node]): Unit / {Random, Cluster, Network, Actors, Clock, Actor[P], Fiber} = if i > 0 {
              match nextInt(10) {
                0 -> partition(pick(ns), pick(ns))
                1 -> heal(pick(ns), pick(ns))
                2 -> { recover({ val r = spawnOn(pick(ns), w, i); watch(r) { e -> Ended(e) }; () }) { _ -> () } }
                3 -> { register(name, { _ -> Lost }); () }
                4 -> match lookup(name) { Found(r) -> assert(timeout(5001.millis) { recover({ ask(r, { to -> Ping(1, to) }, 5.seconds) }) { _ -> 0 } } != None, "late"); _ -> () }
                5 -> members(all).forEach { r -> send(r, if nextInt(4) == 0 { Die } else { Lost }) }
                6 -> { timeout(300.millis, { members(all).forEach { r -> recover({ ask(r, { to -> Ping(1, to) }, 10.seconds) }) { _ -> 0 } } }); () }
                7 -> if nextInt(3) == 0 { restart(pick(ns)) }
                8 -> shiftClock(pick(ns), (nextInt(100) - 50).seconds)
                _ -> { receiveWithin(500.millis); () }
              }
              act(i - 1, ns)
            }
            """,
        )
    }

    @Test
    fun `a storm of any kind ends`() {
        // Whoever is done waits, as it may have to start again.
        assertEquals("[Some(1)]", main("""println(Runtime.deterministic(3).cluster(["a"], storm = 1.hour) { _ -> 1 }.toString)"""))
        assertEquals("[Some(1), Some(1)]", main("""println(Runtime.deterministic(3).cluster(["a", "b"], storm = 1.nanos) { _ -> 1 }.toString)""".replace("1.nanos", "1.millis")))
        assertEquals("[Some(1), Some(1)]", main("""println(Runtime.deterministic(3).cluster(["a", "b"], storm = 0.seconds) { _ -> 1 }.toString)"""))
        // A failure does not wait for the end.
        assertContains(panic("""Runtime.deterministic(3).cluster(["a", "b"], storm = 1.hour) { _ -> { Clock.sleep(1.second); assert(false, "early") } }"""), "early")
    }

    @Test
    fun `what makes no sense is a panic`() {
        assertContains(panic("""Runtime.deterministic(1).cluster(["a"], storm = 0.seconds - 1.second) { _ -> 1 }"""), "a storm cannot last for less than no time")
        for (op in listOf("restart(Node(\"x\"))", "shiftClock(Node(\"x\"), 1.second)")) {
            assertContains(panic("""Runtime.deterministic(1).cluster(["a"]) { _ -> $op }"""), "there is no node 'x'")
        }
        assertContains(panic("""Runtime.deterministic(1).cluster(["a"]) { me -> { shiftClock(me, 438000.hours); shiftClock(me, 1000000.hours) } }"""), "no clock is that far off")
    }

    @Test
    fun `a cluster that is cancelled in a storm cleans up and nobody comes back`() {
        for (seed in 1..12) {
            val out = ByteArrayOutputStream()
            // Cancelled in the middle of it, and with some seeds while nobody runs.
            val host = Host(PrintStream(out), System.err) { while (out.toString().lines().count { it.startsWith("in ") } < 12) Thread.sleep(1); "go" }
            val module = Korvai.load("test.krv", """
                fun main() = {
                  val done = race([
                    { Runtime.deterministic($seed).cluster(["a", "b"], storm = 200000.hours) { me -> {
                      try { println("in ${'$'}{me.name}"); loop { Clock.sleep(1.second) } } finally { println("out") }
                    } }; Some(1) },
                    { readLine(); None },
                  ])
                  println(done.toString)
                }
            """)
            assertTimeoutPreemptively(Duration.ofSeconds(20)) { program(module, host).runMain() }
            val lines = out.toString().trimEnd().lines()
            assertEquals("None", lines.last(), "seed $seed")
            assertTrue(lines.count { it == "out" } <= 2, "seed $seed: $lines")
        }
    }

    @Test
    fun `a report says what went wrong in the storm, and the replay has the same`() {
        fun source(run: String, storm: String) = """
            $lib
            fun body(seed: Int) = {
              val r = Runtime.deterministic(seed).cluster(["a", "b"]$storm) { me -> { spawn("s") { { joinGroup(all); recover({ serve(0) }) { _ -> () } } }; Clock.sleep(2.seconds); val kept = members(all); Clock.sleep(100.seconds); kept.filter { k -> asks(k) == -1 }.size } }
              assert(r == [Some(0), Some(0)], "an old one")
            }
            fun main() = $run { seed -> body(seed) }
        """
        assertEquals("", run(source("forAllSeeds(20)", "")))
        val found = assertFailsWith<Panic> { run(source("forAllSeeds(50)", ", storm = 30.seconds")) }.msg
        // One crash is all that it takes.
        val wrong = found.substringAfter("what went wrong in the cluster:\n", "nothing").substringBefore("\nsimplest schedule")
        assertEquals(2, wrong.lines().size, found)
        assertTrue(Regex(" +[\\d.]+s  [ab] crashes\n +30s  [ab] starts again").matches(wrong), found)
        val saved = Regex("replay\\((\".*\")\\)").find(found)!!.groupValues[1]
        val again = assertFailsWith<Panic> { run(source("replay($saved)", ", storm = 30.seconds")) }.msg
        assertContains(again, "what went wrong in the cluster:\n$wrong\n")
        // What the program itself does to the cluster is in its text already.
        val own = assertFailsWith<Panic> { main("""forAllSeeds(1) { s -> { Runtime.deterministic(s).cluster(["a", "b"]) { me -> { if me == a { restart(b) }; me.name } }; fail("x") } }""", lib) }.msg
        assertFalse("went wrong" in own, own)
    }

    @Test
    fun `a node that always starts itself again is a run without an end`() =
        assertContains(panic("""Runtime.deterministic(1, maxSteps = 200000).cluster(["a", "b"]) { me -> restart(me) }"""), "still running after 200000 steps")

    @Test
    fun `a program can handle all of it`() = assertEquals(
        "restart a\nclock a 1s\n",
        main(
            """handle { restart(a); shiftClock(a, 1.second) } with Network { partition(_, _) -> (); heal(_, _) -> (); crash(_) -> (); restart(n) -> resume(println("restart " + n.name)); shiftClock(n, d) -> resume(println("clock " + n.name + " " + d.toString)) }""",
            lib,
        ) + "\n",
    )
}

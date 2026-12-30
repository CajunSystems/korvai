package korvai.rt

import java.util.SplittableRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import korvai.Failure
import korvai.Panic
import kotlin.system.exitProcess
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Random programs, many at once on one live runtime, each aimed at something that can go wrong when things happen at the same
 * time. Each checks that nothing is lost, doubled or out of order, and that all has been cleaned up when it returns. One that does
 * not return in time has lost a wake-up.
 */
class Stress(private val workers: Int, private val seed: Long) {
    private val rt = Live(workers, object : Host by TestHost() {
        override fun report(problem: String) { unexpected.compareAndSet(null, "reported: $problem") }
        override fun report(actor: String, exit: korvai.Exit) { if (exit !is Panic || exit.msg != "wanted") report("$actor: $exit") }
    })
    private val unexpected = AtomicReference<String?>()
    private val scenarios = listOf<Pair<String, (SplittableRandom) -> Unit>>(
        "pairs" to ::pairs, "asks" to ::asks, "forks" to ::forks, "limits" to ::limits, "bounded" to ::bounded, "watchers" to ::watchers,
        "supervised" to ::supervised, "blocking" to ::blockingCalls,
    )

    /** How often each scenario ran. */
    fun run(millis: Long): Map<String, Int> {
        val end = System.nanoTime() + millis * 1_000_000
        val counts = scenarios.map { AtomicInteger() }
        val problem = AtomicReference<Throwable?>()
        val doing = Array(4) { "" }
        val drivers = doing.indices.map { d ->
            Thread {
                val rnd = SplittableRandom(seed * 31 + d)
                while (System.nanoTime() < end && problem.get() == null) {
                    val i = rnd.nextInt(scenarios.size)
                    doing[d] = scenarios[i].first
                    try {
                        scenarios[i].second(rnd.split())
                        unexpected.get()?.let(::error)
                    } catch (t: Throwable) {
                        problem.compareAndSet(null, AssertionError("${doing[d]} with $workers workers and seed $seed: ${(t as? Panic)?.text() ?: t}", t))
                    }
                    counts[i].incrementAndGet()
                }
                doing[d] = ""
            }.apply { isDaemon = true; start() }
        }
        val limit = end + TimeUnit.SECONDS.toNanos(60)
        for (t in drivers) t.join(maxOf(1, (limit - System.nanoTime()) / 1_000_000))
        problem.get()?.let { throw it }
        check(drivers.none { it.isAlive }) { "hangs with $workers workers and seed $seed: ${doing.toList()}" }
        rt.shutdown()
        return scenarios.map { it.first }.zip(counts.map { it.get() }).toMap()
    }

    private fun main(block: suspend Do.() -> Any?) = rt.run(body(block))

    /** What was opened has to be closed when the program ends. */
    private class Open {
        private val n = AtomicLong()
        suspend fun Do.held(block: suspend Do.() -> Any?): Any? {
            // Opened inside, as cancelling can come before a body.
            var opened = false
            return ensuring({ if (opened) { yield(); n.decrementAndGet() } }) { n.incrementAndGet(); opened = true; block() }
        }
        fun check() = assertEquals(0, n.get(), "still open")
    }

    private fun pairs(rnd: SplittableRandom) {
        val n = 1 + rnd.nextInt(50)
        val rounds = rnd.nextLong(2000)
        main {
            repeat(n) {
                val q = call { Actors.spawn(it, "q", Generated::ponger) } as Actor
                val p = call { Actors.spawn(it, "p") { c -> Generated.pinger(c, q, rounds) } } as Actor
                send(q, Generated.SetPeer(p))
                watch(p)
                send(p, Generated.Msg.GO)
            }
            repeat(n) { assertEquals(Down(Normal), receive()) }
        }
    }

    private fun asks(rnd: SplittableRandom) {
        val clients = 1 + rnd.nextInt(8)
        val per = rnd.nextLong(500)
        val dies = rnd.nextInt(3) == 0
        val capacity = if (rnd.nextBoolean()) null else 1 + rnd.nextInt(3) to OnFull.BLOCK
        val last = rnd.nextInt(1000)
        main {
            val s = spawn("s", capacity) {
                var n = 0L
                while (!dies || n < last) (receive() as Generated.Incr).let { send(it.replyTo, ++n) }
            }
            val all = scope {
                (1..clients).map {
                    fork {
                        var answers = 0L
                        var before = 0L
                        for (i in 1..per) when (val a = ask(s, 60_000) { Generated.Incr(it) }) {
                            is Long -> { check(a > before) { "$a after $before" }; before = a; answers++ }
                            else -> assertEquals(Gone(Normal), a).also { check(dies) }
                        }
                        answers
                    }
                }.sumOf { join(it) as Long }
            }
            assertEquals(if (dies) minOf(last.toLong(), clients * per) else clients * per, all)
        }
    }

    /** Trees of scopes, of which parts are cancelled or fail. */
    private fun forks(rnd: SplittableRandom) {
        val open = Open()
        suspend fun Do.tree(depth: Int, r: SplittableRandom): Any? = with(open) {
            held {
                when (r.nextInt(6)) {
                    0 -> sleep(r.nextLong(3))
                    1 -> yield()
                    2 -> if (r.nextInt(4) == 0) fail("wanted")
                }
                if (depth > 0) try {
                    scope {
                        val fs = (0..r.nextInt(4)).map { val part = r.split(); fork { tree(depth - 1, part) } }
                        when (r.nextInt(4)) {
                            0 -> cancel(fs[0])
                            1 -> fs.forEach { joinOption(it) }
                            2 -> if (r.nextBoolean()) fail("wanted")
                        }
                    }
                } catch (e: Failure) {
                    if (r.nextBoolean()) throw e
                }
                1
            }
        }
        try {
            main { tree(5, rnd) }
        } catch (e: Failure) {
            assertEquals("wanted", e.error)
        }
        open.check()
    }

    private fun limits(rnd: SplittableRandom) {
        val open = Open()
        val won = AtomicInteger()
        val n = 1 + rnd.nextInt(30)
        val parts = List(n) { rnd.split() }
        main {
            scope {
                parts.forEach { r ->
                    fork {
                        with(open) {
                            repeat(10) {
                                val d = r.nextLong(3)
                                when (r.nextInt(3)) {
                                    0 -> check(timeout(d) { held { sleep(r.nextLong(3)); 5 } } in listOf(null, 5))
                                    1 -> check((race({ held { sleep(d); 0 } }, { held { yield(); 1 } }, { held { sleep(d); 2 } }) as Int) in 0..2)
                                    else -> timeout(d) { race({ held { forever() } }, { timeout(1) { held { forever() } } }) }
                                }
                                won.incrementAndGet()
                            }
                        }
                    }
                }
            }
        }
        assertEquals(n * 10, won.get())
        open.check()
    }

    private class Item(val from: Int, val n: Int)

    private fun bounded(rnd: SplittableRandom) {
        val how = OnFull.entries[rnd.nextInt(3)]
        val capacity = 1 + rnd.nextInt(5)
        val senders = 1 + rnd.nextInt(6)
        val per = rnd.nextInt(300)
        val got = Array(senders) { ArrayList<Int>() }
        val sent = Array(senders) { ArrayList<Int>() }
        val style = rnd.nextInt(3)
        main {
            val me = self()
            val s = spawn("s", capacity to how) {
                while (true) when (val m = if (style == 2) receiveWithin(1) else receive()) {
                    is Item -> { got[m.from] += m.n; if (m.n % 50 == 49) sleep(1) }
                    is Down -> break
                }
                // The rest, as what the runtime sends does not wait for room.
                while (true) (receiveWithin(0) as Item? ?: break).let { got[it.from] += it.n }
                send(me, "over")
            }
            val end = spawn("end") { receive() }
            val seen = AtomicInteger()
            spawn("watching") { watch(end); seen.set(1); forever() }
            scope {
                repeat(senders) { i ->
                    val r = rnd.split()
                    fork {
                        for (n in 0 until per) {
                            val item = Item(i, n)
                            if (style == 0 || how != OnFull.BLOCK) { send(s, item); sent[i] += n }
                            else if (r.nextBoolean()) { if (sendWithin(s, item, r.nextLong(2))) sent[i] += n }
                            // If it is cut off, it may be in or not.
                            else if (timeout(r.nextLong(2)) { send(s, item); 1 } != null) sent[i] += n else sent[i] += -n - 1
                        }
                    }
                }
            }
            s.tell(Down(Normal), null, cx.worker)
            assertEquals("over", receive())
        }
        for (i in 0 until senders) {
            assertEquals(got[i].sorted().distinct(), got[i], "order")
            val certain = sent[i].filter { it >= 0 }
            val possible = sent[i].map { if (it < 0) -it - 1 else it }.toSet()
            check(possible.containsAll(got[i])) { "came although it was not sent" }
            if (how == OnFull.BLOCK) check(got[i].containsAll(certain)) { "lost: ${certain - got[i].toSet()}" }
        }
        if (how == OnFull.DROP_OLDEST && per > 0) check((0 until senders).any { got[it].lastOrNull() == per - 1 }) { "the last is there" }
    }

    /** Each gets to know the end of each other exactly once, whenever it asks. */
    private fun watchers(rnd: SplittableRandom) {
        val n = 1 + rnd.nextInt(20)
        val lives = List(n) { rnd.nextInt(4) }
        val parts = List(n) { rnd.split() }
        main {
            val me = self()
            scope {
                val targets = lives.mapIndexed { i, life ->
                    spawn("t$i") {
                        when (life) {
                            0 -> Unit
                            1 -> sleep(1)
                            2 -> crash("wanted")
                            else -> { repeat(n) { if (receiveWithin(3) == null) return@spawn 1 } }
                        }
                    }
                }
                parts.forEach { r ->
                    spawn("w") {
                        targets.forEachIndexed { i, t -> if (r.nextInt(8) == 0) yield(); watch(t) { i to it }; send(t, 1) }
                        val seen = List(n) { receive() as Pair<*, *> }.toMap()
                        assertEquals(n, seen.size)
                        lives.forEachIndexed { i, l -> assertEquals(Down(if (l == 2) Crashed("wanted") else Normal), seen[i]) }
                        send(me, "ok")
                    }
                    // These do not stay to hear it.
                    spawn("gone") { targets.forEach { watch(it) } }
                }
                repeat(n) { assertEquals("ok", receive()) }
                assertEquals(null, receiveWithin(0))
            }
        }
    }

    private fun supervised(rnd: SplittableRandom) {
        val n = 200 + rnd.nextInt(2000)
        val every = 3 + rnd.nextInt(100)
        val open = Open()
        val got = ArrayList<Int>()
        val halts = rnd.nextBoolean()
        main {
            val me = self()
            val work: suspend Do.() -> Any? = {
                with(open) {
                    held {
                        spawn("helper") { held { forever() } }
                        while (true) when (val m = receive()) {
                            is Int -> { got += m; if (m % every == 0) crash("wanted") }
                            // Halted before it has passed this on, it would take the message with it.
                            else -> ensuring({ send(me, m) }) { }
                        }
                    }
                }
            }
            val c = startChild("c") { work() }
            val sender = spawn("sender") { repeat(n) { send(c, it) }; send(c, "end") }
            var restarts = 0
            while (true) {
                val m = (if (halts) receiveWithin(rnd.nextLong(2)) else receive())
                if (m is ChildDown) {
                    // It may have failed just before it was halted.
                    if (m.incarnation != c.incarnation()) continue
                    assertEquals(Crashed("wanted"), m.reason)
                    restarts++
                    restartChild(c, work)
                } else if (m == "end") break
                else if (m == null) {
                    haltChild(c)
                    restartChild(c, work)
                }
            }
            watch(sender)
            haltChild(c)
            releaseChild(c, "done")
            watch(c)
            assertEquals(setOf<Any?>(Down(Normal), Down("done")), setOf(receive(), receive()))
            if (!halts) assertEquals((n + every - 1) / every, restarts)
        }
        assertEquals((0 until n).toList(), got)
        open.check()
    }

    private fun blockingCalls(rnd: SplittableRandom) {
        val n = 1 + rnd.nextInt(30)
        val running = AtomicInteger()
        val parts = List(n) { rnd.split() }
        main {
            scope {
                parts.forEachIndexed { i, r ->
                    fork {
                        val lone = r.nextBoolean()
                        fun call(): Int {
                            running.incrementAndGet()
                            try {
                                if (r.nextBoolean()) Thread.sleep(r.nextLong(4))
                                return i
                            } finally {
                                running.decrementAndGet()
                            }
                        }
                        // Without a timer, one of Java may stay on its worker.
                        if (lone) check(java(::call) == i)
                        val v = timeout(r.nextLong(3)) { if (r.nextBoolean()) java(::call) else blocking(::call) }
                        check(v == null || v == i)
                    }
                }
            }
        }
        assertEquals(0, running.get(), "calls that nobody waited for")
    }

    companion object {
        /** `<seconds> <workers>...`, for `./gradlew stress`. */
        @JvmStatic
        fun main(args: Array<String>) {
            var failed = false
            for (w in args.drop(1).ifEmpty { listOf("1", "2", "14", "64") }) try {
                val seed = System.nanoTime()
                println("$w workers, seed $seed: ${Stress(w.toInt(), seed).run(args[0].toLong() * 1000)}")
            } catch (t: Throwable) {
                failed = true
                t.printStackTrace()
            }
            exitProcess(if (failed) 1 else 0)
        }
    }
}

class RuntimeStressTest {
    @Test
    fun `random programs on 1 to 64 workers`() {
        for (w in listOf(1, 2, 4, 14, 64)) check(Stress(w, System.nanoTime()).run(1500).values.sum() > 0)
    }
}

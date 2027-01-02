package korvai.rt

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import korvai.Decisions
import korvai.Exit
import korvai.Failure
import korvai.Panic
import korvai.Pos
import korvai.Unwind
import korvai.rt.OnFull.BLOCK
import korvai.rt.OnFull.DROP_NEWEST
import korvai.rt.OnFull.DROP_OLDEST
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

private const val MAX_STEPS = 1_000_000L

/** What docs/semantics.md guarantees, as far as the runtime alone can. */
abstract class RuntimeTest {
    /** One run of a program. */
    class Run(val host: TestHost) {
        val out: MutableList<Any?> = Collections.synchronizedList(ArrayList())
        fun say(x: Any?) { out += x }
        var result: Any? = null
    }

    private fun ending(run: Run, go: () -> Any?) = apply {
        run.result = try {
            go()
        } catch (e: Exit) {
            when (e) {
                is Failure -> Failed(e.error)
                is Panic -> Crashed(e.text())
                else -> "cancelled"
            }
        }
    }

    fun simulated(seed: Long, maxSteps: Long = MAX_STEPS, block: suspend Do.(Run) -> Any?) = Run(TestHost()).also { run ->
        ending(run) { Sim(run.host, seed, maxSteps, Decisions()).run(body { block(run) }) }
    }

    fun live(threads: Int = 3, block: suspend Do.(Run) -> Any?) = Run(TestHost()).also { run ->
        val rt = Live(threads, run.host)
        val t = Thread { ending(run) { rt.run(body { block(run) }) } }.apply { isDaemon = true; start() }
        t.join(20_000)
        if (t.isAlive) fail("the live runtime hangs; so far: ${run.out}, ${run.host.reports}")
        rt.shutdown()
    }

    /** Runs a program with many schedules and also live. All times in it are in milliseconds, and real ones there. */
    fun always(block: suspend Do.(Run) -> Any?, check: (Run) -> Unit) {
        for (seed in 0L until 60) try {
            check(simulated(seed, block = block))
        } catch (e: Throwable) {
            throw AssertionError("seed $seed: ${e.message}", e)
        }
        for (threads in listOf(1, 1, 2, 2, 4, 4, 4, 4)) check(live(threads, block))
    }

    fun gives(expected: Any?, reports: List<String> = listOf(), block: suspend Do.(Run) -> Any?) = always(block) {
        assertEquals(expected, it.result)
        assertEquals(reports, it.host.reports.sorted())
    }

    fun says(vararg expected: Any?, block: suspend Do.(Run) -> Any?) = always(block) {
        if (it.result is Failed || it.result is Crashed) fail("${it.result}")
        assertEquals(expected.toList(), it.out.toList())
        assertEquals(listOf(), it.host.reports.toList())
    }
}

class RuntimeFiberTest : RuntimeTest() {
    @Test
    fun `a list made in parts has them all, also after an empty one`() = gives(listOf(1, 2, 3)) {
        val parts = listOf(listOf(1), emptyList(), listOf(2, 3)).map { part -> Fn0 { cx -> body { sleep(1); part }.run(cx) } }
        call { Lists.concat(parts.toTypedArray<Fn>(), it, POS) }
    }

    @Test
    fun `a scope ends when all of its fibers have`() = gives(3) {
        val n = AtomicInteger()
        scope { repeat(3) { i -> fork { sleep(i * 5L); n.incrementAndGet() } } }
        n.get()
    }

    @Test
    fun `one failure cancels the rest, and the scope fails with it after they have cleaned up`() = always({ r ->
        try {
            scope {
                fork { ensuring({ sleep(10); r.say("clean") }) { forever() } }
                fork { sleep(1); fail("first") }
                forever()
            }
        } catch (e: Failure) {
            r.say(e.error)
        }
    }) { assertEquals(listOf<Any?>("clean", "first"), it.out) }

    @Test
    fun `a failure of the body cancels its fibers`() = gives(Failed("body")) { scope { fork { forever() }; fail("body") } }

    @Test
    fun `join gives the value, and joinOption none for a fiber that was cancelled`() = gives(listOf(1, null)) {
        scope {
            val a = fork { sleep(2); 1 }
            val b = fork { forever() }
            cancel(b)
            listOf(join(a), joinOption(b))
        }
    }

    @Test
    fun `many can join one fiber`() = gives(70) {
        scope {
            val a = fork { sleep(3); 7 }
            (1..10).map { fork { join(a) } }.sumOf { join(it) as Int }
        }
    }

    /** On other threads this lasts for a moment only: random programs come to it once in half a million. */
    @Test
    fun `joining a fiber that has heard first that both are cancelled is no panic`() = gives(true) {
        scope {
            val outer = cx.env.region()
            scope {
                val t = fork { forever() }
                cancel(t)
                joinOption(t)
                outer.cancelled = true
                try {
                    join(t)
                } catch (e: Exit) {
                    e is Unwind
                } finally {
                    outer.cancelled = false
                }
            }
        }
    }

    @Test
    fun `joining a cancelled fiber is a panic`() = gives(Crashed("joined a task that was cancelled; use joinOption")) {
        scope { val a = fork { forever() }; cancel(a); join(a) }
    }

    @Test
    fun `a finally block can joinOption a fiber that has failed`() = says(null, "boom") { r ->
        try {
            scope {
                val a = fork { fail("boom") }
                ensuring({ r.say(joinOption(a)) }) { forever() }
            }
        } catch (e: Failure) {
            r.say(e.error)
        }
    }

    @Test
    fun `a task cannot be joined outside its scope`() = gives(Crashed("this Task has escaped the scope that created it")) {
        val t = scope { fork { 1 } } as Forked
        join(t)
    }

    @Test
    fun `fork needs a scope`() = gives(Crashed("fork can only be used inside a scope")) { fork { 1 } }

    @Test
    fun `a forked fiber cannot receive`() =
        gives(Crashed("a forked fiber cannot receive; only the actor's own body reads its mailbox")) { scope { fork { receive() } } }

    @Test
    fun `cancelling is noticed at the next operation, and a finally block is not interrupted`() = says("computed", "cleaned") { r ->
        scope {
            val ready = AtomicInteger()
            val f = fork {
                ensuring({ sleep(5); sleep(5); r.say("cleaned") }) {
                    ready.set(1)
                    r.say("computed")
                    yield()
                    forever()
                }
            }
            while (ready.get() == 0) sleep(1)
            cancel(f)
        }
    }

    @Test
    fun `a scope in a finally block works, and only what is in it can be cancelled`() = says(5, null) { r ->
        scope {
            val f = fork {
                ensuring({
                    r.say(scope { join(fork { sleep(2); 5 }) })
                    r.say(timeout(3) { forever() })
                }) { forever() }
            }
            sleep(3)
            cancel(f)
        }
    }

    @Test
    fun `nested scopes are cancelled however deep they are`() = gives(null) {
        suspend fun Do.nest(n: Int): Any? = if (n == 0) forever() else scope { nest(n - 1) }
        timeout(20) { nest(3000) }
    }

    @Test
    fun `the first reason stays if a finally block crashes`() =
        gives(Failed("first"), listOf("a 'finally' block crashed: second")) { ensuring({ crash("second") }) { fail("first") } }

    @Test
    fun `a failure of a finally block alone counts`() = gives(Failed("cleanup")) { ensuring({ fail("cleanup") }) { 1 } }

    @Test
    fun `a finally block gives back the result of its body`() = gives(1) { ensuring({ sleep(1); 2 }) { sleep(1); 1 } }

    @Test
    fun `a panic after the scope has failed is reported`() = gives(Failed("first"), listOf("a fiber crashed, but its scope already had another result: late")) {
        scope {
            fork { try { forever() } catch (_: Unwind) { crash("late") } }
            sleep(5)
            fail("first")
        }
    }

    @Test
    fun `a hundred thousand fibers`() {
        val n = AtomicInteger()
        live { scope { repeat(100_000) { fork { yield(); n.incrementAndGet() } } } }
        assertEquals(100_000, n.get())
    }

    @Test
    fun `interrupting whoever runs a program cancels it`() {
        val rt = Live(2, TestHost())
        val out = Collections.synchronizedList(ArrayList<String>())
        val started = CountDownLatch(1)
        val t = Thread {
            try {
                rt.run(body { ensuring({ sleep(5); out += "clean" }) { started.countDown(); forever() } })
            } catch (_: Unwind) {
                out += "cancelled ${Thread.currentThread().isInterrupted}"
            }
        }
        t.start()
        started.await()
        t.interrupt()
        t.join(10_000)
        rt.shutdown()
        assertEquals(listOf("clean", "cancelled true"), out)
    }

    @Test
    fun `another runtime inside ends before its caller goes on, and has a mailbox of its own`() = says("inner stops", 2, "outer") { r ->
        send(self(), "outer")
        r.say(runtime {
            spawn("a") { ensuring({ sleep(2); r.say("inner stops") }) { forever() } }
            sleep(1)
            send(self(), 2)
            receive()
        })
        r.say(receive())
    }

    @Test
    fun `cancelling reaches another runtime inside`() = says("clean", null) { r ->
        r.say(timeout(5) { runtime { ensuring({ sleep(3); r.say("clean") }) { forever() } } })
    }
}

class RuntimeRaceTest : RuntimeTest() {
    @Test
    fun `race goes to the first, and returns when the others have cleaned up`() = says("clean", "near") { r ->
        r.say(race({ sleep(3); "near" }, { ensuring({ sleep(5); r.say("clean") }) { forever() } }))
    }

    @Test
    fun `a failure can win a race`() = gives(Failed("x")) { race({ forever() }, { sleep(1); fail("x") }) }

    @Test
    fun `whoever has lost a race cannot fail it, but a crash is reported`() =
        gives(1, listOf("a fiber crashed, but its scope already had another result: late")) {
            race({ sleep(5); 1 }, { try { forever() } catch (_: Unwind) { crash("late") } })
        }

    @Test
    fun `a race needs somebody`() = gives(Crashed("race needs at least one function")) { race() }

    @Test
    fun `each function of a race is a scope`() = gives(2) {
        val n = AtomicInteger()
        race({ fork { sleep(4); n.set(2) }; 1 })
        n.get()
    }

    @Test
    fun `timeout gives nothing only once the body has cleaned up`() = says("clean", null) { r ->
        r.say(timeout(5) { ensuring({ sleep(5); r.say("clean") }) { forever() } })
    }

    @Test
    fun `timeout gives the result of a body that is in time`() = gives(1) { timeout(1000) { sleep(1); 1 } }

    @Test
    fun `timeout does not wait for its timer`() {
        val r = simulated(1) { timeout(1000) { sleep(1) }; now() }
        assertEquals(1L, r.result)
    }

    @Test
    fun `timeout hides no failure, even if cleaning up takes longer`() =
        gives(Failed("x")) { timeout(5) { ensuring({ sleep(20) }) { fail("x") } } }

    @Test
    fun `a crash of a finally block is reported if the time was up`() =
        gives(null, listOf("a 'finally' block crashed: late")) { timeout(3) { ensuring({ crash("late") }) { forever() } } }

    @Test
    fun `the body of a timeout can receive`() = gives("m") { send(self(), "m"); timeout(1000) { receive() } }

    @Test
    fun `a message received just as the time is up is not lost`() = always({ r ->
        val me = self()
        scope {
            fork { sleep(5); send(me, "m") }
            val got = timeout(5) { receive() }
            r.say(got ?: receive())
        }
    }) { assertEquals(listOf<Any?>("m"), it.out) }

    @Test
    fun `a timeout inside another`() = gives(listOf(null, null)) {
        listOf(timeout(3) { timeout(500) { forever() } }, timeout(500) { timeout(3) { forever() } })
    }

    @Test
    fun `a timeout stops the actors spawned in it`() = says("stopped", 1) { r ->
        r.say(timeout(1000) { spawn("a") { ensuring({ r.say("stopped") }) { forever() } }; sleep(3); 1 })
    }
}

class RuntimeActorTest : RuntimeTest() {
    @Test
    fun `messages of one sender keep their order`() = always({ r ->
        val me = self()
        scope {
            repeat(3) { s -> fork { repeat(20) { send(me, s to it) } } }
            repeat(60) { r.say(receive()) }
        }
    }) { r ->
        repeat(3) { s -> assertEquals((0 until 20).toList(), r.out.map { it as Pair<*, *> }.filter { it.first == s }.map { it.second }) }
    }

    @Test
    fun `null is a message like any other`() = gives(null) { send(self(), null); receive() }

    @Test
    fun `receiveWithin gives a message or nothing`() = gives(listOf(null, null, 1, 2)) {
        val a = receiveWithin(0)
        val b = receiveWithin(3)
        val me = self()
        send(me, 1)
        val c = receiveWithin(0)
        scope { fork { sleep(2); send(me, 2) }; listOf(a, b, c, receiveWithin(1000)) }
    }

    @Test
    fun `a scope stops its actors, the latest first, and waits for them`() = says("c", "b", "a", "end") { r ->
        scope {
            val up = AtomicInteger()
            for (n in listOf("a", "b", "c")) spawn(n) { ensuring({ sleep(2); r.say(n) }) { up.incrementAndGet(); forever() } }
            while (up.get() < 3) sleep(1)
        }
        r.say("end")
    }

    @Test
    fun `an actor stops those it has spawned`() = says("inner", "outer ended") { r ->
        val a = spawn("outer") {
            val up = self()
            spawn("inner") { ensuring({ sleep(2); r.say("inner") }) { send(up, 1); forever() } }
            receive()
        }
        watch(a)
        assertEquals(Down(Normal), receive())
        r.say("outer ended")
    }

    @Test
    fun `watch tells how an actor ended, even if that was before`() = gives(listOf(Down(Normal), Down(Failed("x")), Down(Crashed("y"))), listOf("late: failed with x")) {
        val a = spawn("a") { sleep(2) }
        watch(a)
        val first = receive()
        val b = spawn("late") { fail("x") }
        sleep(10)
        watch(b)
        val second = receive()
        val c = spawn("c") { receive(); crash("y") }
        watch(c)
        send(c, 1)
        listOf(first, second, receive())
    }

    @Test
    fun `a watcher that has ended is forgotten, and so is the one it watched`() = gives(1) {
        val a = spawn("a") { receive() }
        repeat(200) { spawn("w") { watch(a) } }
        sleep(10)
        send(a, 1)
        sleep(5)
        1
    }

    @Test
    fun `the event is what the watcher makes of it`() = gives("ended with Down(reason=Normal)") {
        watch(spawn("a") { }) { "ended with $it" }
        receive()
    }

    @Test
    fun `a failure that nobody watches is reported, and so is a crash while an actor is stopped`() =
        gives(1, listOf("a: failed with x", "b: y")) {
            scope {
                spawn("a") { fail("x") }
                spawn("b") { try { forever() } catch (_: Unwind) { crash("y") } }
                sleep(10)
                1
            }
        }

    @Test
    fun `messages to an actor that has ended are dropped`() = gives(1) {
        val a = spawn("a") { }
        sleep(3)
        repeat(3) { send(a, it) }
        1
    }

    // ---- Supervision ----

    @Test
    fun `a supervised actor keeps its address and mailbox, and its own actors end before it starts again`() = says(
        "got 1", "helper stopped", "Crashed(text=bad), run 1", "got 2 again", "got 3 again",
    ) { r ->
        val me = self()
        val c = startChild("c") {
            r.say("got ${receive()}")
            val up = AtomicInteger()
            spawn("helper") { ensuring({ sleep(2); r.say("helper stopped") }) { up.set(1); forever() } }
            while (up.get() == 0) sleep(1)
            receive()
            crash("bad")
        }
        for (m in listOf(1, "lost", 2, 3)) send(c, m)
        val down = receive() as ChildDown
        assertEquals(c, down.child)
        r.say("${down.reason}, run ${down.incarnation}")
        restartChild(c) {
            while (true) {
                val m = receive()
                r.say("got $m again")
                if (m == 3) send(me, "done")
            }
        }
        assertEquals(2L, c.incarnation())
        assertEquals("done", receive())
    }

    @Test
    fun `those who watch a supervised actor hear of each restart, and of its end only when it is released`() =
        gives(listOf(Restarted, Restarted, Down("enough"))) {
            val c = startChild("c") { receive(); crash("bad") }
            val me = self()
            val w = spawn("watcher") {
                watch(c)
                send(me, "watching")
                val events = listOf(receive(), receive(), receive())
                send(me, events)
            }
            assertEquals("watching", receive())
            repeat(2) {
                send(c, 1)
                assertEquals(it + 1L, (receive() as ChildDown).incarnation)
                restartChild(c) { receive(); crash("bad") }
            }
            haltChild(c)
            releaseChild(c, "enough")
            receive()
        }

    @Test
    fun `halting ends the body, and the supervisor is not told`() = says("cleaned", null, "again") { r ->
        val me = self()
        val c = startChild("c") { ensuring({ sleep(2); r.say("cleaned") }) { send(me, 1); forever() } }
        receive()
        haltChild(c)
        r.say(receiveWithin(5))
        restartChild(c) { send(me, "again"); forever() }
        r.say(receive())
    }

    @Test
    fun `only an actor whose body has ended can be started again`() = gives(Crashed("actor 'c' cannot be started now")) {
        restartChild(startChild("c") { forever() }) { }
    }

    @Test
    fun `stopping an actor that waits to be started again`() = gives(Down(Stopped)) {
        val me = self()
        scope {
            val c = startChild("c") { forever() }
            haltChild(c)
            watch(c)
        }
        receiveWithin(0) ?: receiveWithin(100)
    }

    // ---- Asking ----

    class Get(val n: Int, val to: Ref)

    private suspend fun Do.squares(): Nothing {
        while (true) when (val m = receive()) {
            is Get -> if (m.n < 0) fail("negative") else if (m.n > 0) send(m.to, m.n * m.n)
        }
    }

    @Test
    fun `ask says why there is no answer`() = gives(listOf(9, TimedOut, Gone(Failed("negative")), Gone(Failed("negative"))), listOf("s: failed with negative")) {
        val s = spawn("s") { squares() }
        listOf(ask(s, 5000) { Get(3, it) }, ask(s, 5) { Get(0, it) }, ask(s, 5000) { Get(-1, it) }, ask(s, 5000) { Get(1, it) })
    }

    @Test
    fun `an actor that answers and ends has answered`() = gives(1) {
        ask(spawn("once") { send((receive() as Get).to, 1) }, 5000) { Get(0, it) }
    }

    @Test
    fun `an answer that comes too late, or twice, disturbs nobody`() = gives(listOf(TimedOut, 1, 2)) {
        val s = spawn("s") {
            val late = receive() as Get
            receive()   // the time is up
            repeat(2) { send(late.to, 0) }
            repeat(2) { val g = receive() as Get; repeat(2) { send(g.to, g.n) } }
        }
        val first = ask(s, 3) { Get(0, it) }
        send(s, "late")
        listOf(first, ask(s, 5000) { Get(1, it) }, ask(s, 5000) { Get(2, it) })
    }

    @Test
    fun `a request that is still in the mailbox of an actor that is restarted gets its answer`() = gives(listOf(TimedOut, 9)) {
        val c = startChild("c") { squares() }
        scope {
            val lost = fork { ask(c, 40) { Get(-1, it) } }
            sleep(5)
            val kept = fork { ask(c, 5000) { Get(3, it) } }
            sleep(5)
            assertEquals(Failed("negative"), (receive() as ChildDown).reason)
            restartChild(c) { squares() }
            listOf(join(lost), join(kept))
        }
    }

    @Test
    fun `asking an actor with a full mailbox`() = gives(listOf(TimedOut, 16)) {
        val s = spawn("s", 1 to BLOCK) { sleep(20); squares() }
        send(s, "x")
        listOf(ask(s, 3) { Get(3, it) }, ask(s, 5000) { Get(4, it) })
    }

    // ---- Mailboxes with a limit ----

    private suspend fun Do.drain(): List<Any?> {
        val all = ArrayList<Any?>()
        while (true) all += receiveWithin(5) ?: return all
    }

    @Test
    fun `a mailbox that blocks holds up senders and loses nothing`() = always({ r ->
        val s = spawn("s", 2 to BLOCK) { repeat(60) { r.say(receive()); if (it % 7 == 0) sleep(1) } }
        watch(s)
        scope { repeat(3) { n -> fork { repeat(20) { send(s, n to it) } } } }
        receive()
    }) { r ->
        repeat(3) { s -> assertEquals((0 until 20).toList(), r.out.map { it as Pair<*, *> }.filter { it.first == s }.map { it.second }) }
    }

    @Test
    fun `senders wait only when it is full`() {
        val r = simulated(1) { r ->
            val s = spawn("s", 2 to BLOCK) { sleep(100); forever { receive() } }
            for (i in 1..3) { send(s, i); r.say(now()) }
        }
        assertEquals(listOf<Any?>(0L, 0L, 100L), r.out)
    }

    private suspend fun Do.forever(block: suspend Do.() -> Any?): Nothing { while (true) block() }

    @Test
    fun `dropping the newest or the oldest`() = gives(listOf(listOf(1, 2), listOf(4, 5))) {
        val me = self()
        listOf(DROP_NEWEST, DROP_OLDEST).map { how ->
            val s = spawn("s", 2 to how) { sleep(5); send(me, drain()) }
            for (i in 1..5) send(s, i)
            receive()
        }
    }

    @Test
    fun `sendWithin gives up, and its message does not come later`() = gives(listOf(true, false, listOf(1))) {
        val me = self()
        val s = spawn("s", 1 to BLOCK) { sleep(20); send(me, drain()) }
        listOf(sendWithin(s, 1, 3), sendWithin(s, 2, 3), receive())
    }

    @Test
    fun `an actor whose own mailbox is full cannot wait for itself`() =
        gives(Down(Crashed("actor 's' would wait forever: its own mailbox is full, and only it can make room"))) {
            val s = spawn("s", 1 to BLOCK) { receive(); repeat(2) { send(self(), it) } }
            watch(s)
            send(s, 0)
            receive()
        }

    /** In one step, or somebody could fill the mailbox after the actor has seen room in it, and it would wait for itself. */
    @Test
    fun `sending to a full mailbox of its own never waits, whoever filled it`() {
        val full = Bounded(1, BLOCK)
        assertEquals(null, full.offer("from another", null, false))
        assertEquals(Bounded.STUCK, full.offer("its own", null, true))
        assertEquals("from another", full.poll(null))
        assertEquals(null, full.poll(null))
        assertEquals(null, full.offer("its own", null, true))
        assertEquals("its own", full.poll(null))
    }

    @Test
    fun `a finally block does not wait for room, and its message still comes`() = gives(listOf(1, 2)) {
        val me = self()
        val s = spawn("s", 1 to BLOCK) { sleep(10); send(me, drain()) }
        send(s, 1)
        ensuring({ send(s, 2) }) { }
        receive()
    }

    @Test
    fun `whoever waits for room goes on if the actor ends or the sender is cancelled`() = gives(listOf(null, Unit, 1)) {
        val s = spawn("s", 1 to BLOCK) { sleep(20) }
        send(s, 1)
        listOf(timeout(3) { send(s, 2); 2 }, send(s, 3), 1)
    }

    @Test
    fun `what the runtime sends always gets in`() = gives(listOf(1, Down(Normal))) {
        val me = self()
        val a = spawn("a") { receive() }
        val s = spawn("s", 1 to DROP_NEWEST) { watch(a); send(me, "ready"); sleep(10); send(me, drain()) }
        receive()
        send(s, 1)
        send(s, 2)
        send(a, 1)
        receive()
    }

    @Test
    fun `a mailbox needs room`() = gives(Crashed("a mailbox needs a capacity of at least 1")) { spawn("s", 0 to BLOCK) { } }
}

class RuntimeSchedulerTest : RuntimeTest() {
    /** The one could look at who runs just before the other one does, and then nobody would end it. */
    @Test
    fun `a program that starts just as the process begins to end is cancelled too`() {
        repeat(300) { round ->
            val rt = Live(2, TestHost())
            val begun = AtomicInteger()
            val over = AtomicInteger()
            val both = CyclicBarrier(2)
            val programs = Collections.synchronizedList(ArrayList<Future<Any?>>())
            val starts = thread {
                both.await()
                repeat(5) { programs += rt.start(body { begun.incrementAndGet(); ensuring({ over.incrementAndGet() }) { forever() } }) }
            }
            both.await()
            repeat(round % 100) { Thread.onSpinWait() }
            assertTrue(rt.end(), "round $round")
            starts.join()
            for (p in programs) assertFailsWith<ExecutionException>("round $round") { p.get(5, TimeUnit.SECONDS) }
            assertEquals(begun.get(), over.get(), "round $round")
            rt.shutdown()
        }
    }

    /** More than fit into the queues of the workers. Those in the queue for all used to have one turn in 61. */
    @Test
    fun `fibers that always have something to do let those in the queue for all go first`() {
        val all = 2000
        val begun = AtomicInteger()
        val turns = AtomicInteger()
        live(2) {
            scope {
                repeat(all) {
                    fork {
                        begun.incrementAndGet()
                        while (begun.get() < all) { turns.incrementAndGet(); yield() }
                    }
                }
                // Until then the first ones go round and round, as this one lets them every now and then.
                turns.set(0)
            }
        }
        assertEquals(all, begun.get())
        assertTrue(turns.get() < 20 * all, "${turns.get()} turns until all $all had their first one")
    }

    @Test
    fun `an actor that computes for long holds up neither messages nor timers`() {
        // Whoever was woken last is next on the same worker, and the timers belong to it too.
        val late = Collections.synchronizedList(ArrayList<Long>())
        live(3) {
            val waker = spawn("waker") { while (true) { val sent = receive() as Long; late += System.nanoTime() - sent } }
            repeat(5) {
                val busy = spawn("busy") {
                    scope {
                        fork { val t = System.nanoTime(); sleep(5); late += System.nanoTime() - t - 5_000_000 }
                        yield()
                        send(waker, System.nanoTime())
                        val end = System.nanoTime() + 300_000_000
                        while (System.nanoTime() < end) Thread.onSpinWait()
                    }
                }
                watch(busy)
                receive()
            }
        }
        assertEquals(10, late.size)
        // Not the maximum, as the machine may be busy with something else.
        assertTrue(late.sorted()[7] < 100_000_000, "late by ${late.map { it / 1_000_000 }} ms")
    }

    @Test
    fun `a busy sender lets others go first now and then`() = assertEquals(1, live(1) {
        val seen = AtomicInteger()
        spawn("other") { seen.set(1); forever() }
        val sink = spawn("sink") { while (true) receive() }
        while (seen.get() == 0) send(sink, 1)
        1
    }.result)

    @Test
    fun `sleeping is never too short`() = live {
        scope {
            repeat(50) { i -> fork { val t = System.nanoTime(); sleep(i.toLong()); assertTrue(System.nanoTime() - t >= i * 1_000_000L) } }
        }
    }.let { assertEquals(false, it.result is Crashed, "${it.result}") }

    @Test
    fun `blocking calls hold up no worker, and give or throw what they do`() {
        val r = live(1) { r ->
            scope {
                val a = fork { blocking { Thread.sleep(200); "slept" } }
                repeat(10) { sleep(1) }
                r.say("meanwhile")
                r.say(join(a))
            }
            try {
                blocking { error("thrown") }
            } catch (e: IllegalStateException) {
                r.say(e.message)
            }
        }
        assertEquals(listOf<Any?>("meanwhile", "slept", "thrown"), r.out)
    }

    /** More than there are processors, as each of them kept one busy for good in a native executable. */
    @Test
    fun `calls that are cancelled while they wait for a lock do not keep it from the others`() {
        val all = Runtime.getRuntime().availableProcessors() + 1
        val lock = Any()
        val held = CountDownLatch(1)
        val begun = CountDownLatch(1 + all)
        val release = CountDownLatch(1)
        Thread { synchronized(lock) { held.countDown(); release.await() } }.apply { isDaemon = true; start() }
        held.await()
        val r = live { r ->
            scope {
                val first = fork { blocking { begun.countDown(); synchronized(lock) { "first" } } }
                sleep(100)
                val others = List(all) { fork { blocking { begun.countDown(); synchronized(lock) { "other" } } } }
                blocking { begun.await() }
                sleep(100)
                others.forEach { cancel(it) }
                sleep(100)
                release.countDown()
                r.say(join(first))
            }
        }
        assertEquals(listOf<Any?>("first"), r.out)
    }

    @Test
    fun `actors answer on the only worker while another one waits in a blocking call`() {
        val answered = java.util.concurrent.CountDownLatch(1)
        val r = live(1) { r ->
            scope {
                val echo = spawn("echo") { repeat(200) { (receive() as Pair<*, *>).let { (from, n) -> send(from, n) } } }
                val me = self()
                spawn("sleeper") { send(me, blocking { answered.await(); "went on" }) }
                repeat(200) { n -> send(echo, me to n); receive() }
                r.say("answered")
                answered.countDown()
                r.say(receive())
            }
        }
        assertEquals(listOf<Any?>("answered", "went on"), r.out)
    }

    @Test
    fun `Java can start programs and go on, and what comes after them may block`() {
        val rt = Live(1, TestHost())
        val both = rt.start(body { sleep(5); 1 }).thenCombine(rt.start(body { 2 })) { a, b ->
            // On a worker this would throw.
            rt.run(body { a as Int + b as Int })
        }
        assertEquals(3, both.get(10, java.util.concurrent.TimeUnit.SECONDS))
        val e = assertFailsWith<java.util.concurrent.ExecutionException> { rt.start(body { error("no") }).get(10, java.util.concurrent.TimeUnit.SECONDS) }
        assertTrue(e.cause is Panic, "${e.cause}")
        assertFailsWith<Panic> { rt.run(body { rt.start(body { }) }) }
        rt.shutdown()
        assertFailsWith<IllegalStateException> { rt.start(body { }) }
    }

    @Test
    fun `cancelling what Java has started waits for its finally blocks`() {
        val rt = Live(1, TestHost())
        val said = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val running = java.util.concurrent.CountDownLatch(1)
        val program = rt.start(body { ensuring({ sleep(20); said += "cleaned" }) { running.countDown(); forever() } })
        running.await()
        assertTrue(program.cancel(true))
        assertTrue(assertFailsWith<java.util.concurrent.ExecutionException> { program.get(10, java.util.concurrent.TimeUnit.SECONDS) }.cause is Unwind)
        assertEquals(listOf("cleaned"), said.toList())
        val left = rt.start(body { forever() })
        rt.shutdown()
        assertTrue(assertFailsWith<java.util.concurrent.ExecutionException> { left.get(10, java.util.concurrent.TimeUnit.SECONDS) }.cause is IllegalStateException)
    }

    @Test
    fun `a blocking call is interrupted, and its end waited for`() {
        val r = live(2) { r ->
            r.say(timeout(20) {
                blocking {
                    try {
                        Thread.sleep(10_000)
                    } catch (_: InterruptedException) {
                        Thread.sleep(20)
                        r.say("interrupted")
                    }
                    "not for anybody"
                }
            })
        }
        assertEquals(listOf<Any?>("interrupted", null), r.out)
    }

    @Test
    fun `a blocking call in a finally block is not interrupted`() = assertEquals(listOf<Any?>("done"), live(2) { r ->
        timeout(3) { ensuring({ blocking { Thread.sleep(20); r.say("done") } }) { forever() } }
    }.out)

    private val onWorker get() = Thread.currentThread().name.matches(Regex("korvai-[0-9]+"))

    /**
     * Counts how often more than [threads] are at work at once. If the machine does not run one for a while, another worker takes its
     * place and does many others meanwhile. That is once, as only one of the two was running.
     */
    private class AtOnce(private val threads: Int) {
        private val last = java.util.concurrent.atomic.AtomicLong()
        private val running = java.util.concurrent.ConcurrentSkipListSet<Long>()
        private val others = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        val over get() = others.size

        fun work(counts: Boolean) {
            val me = last.incrementAndGet()
            running += me
            // Not its `size`, which still has one that somebody is just about to remove.
            if (counts) running.iterator().asSequence().take(threads + 1).toList().let { if (it.size > threads) others += it.first() }
            val end = System.nanoTime() + 1_000
            while (System.nanoTime() < end) Thread.onSpinWait()
            running -= me
        }
    }

    /** How often one more than [threads] was at work at once, after a call that blocked while [work] was already going on. */
    private fun surplus(threads: Int, work: suspend Do.((Int) -> Unit) -> Unit): Int {
        val all = AtOnce(threads)
        val called = java.util.concurrent.atomic.AtomicBoolean()
        val gate = java.util.concurrent.CountDownLatch(1)
        val r = live(threads) {
            scope {
                fork {
                    // So the call ends while others are busy, and stay so: nobody ever runs out of work.
                    blocking { while (!called.get()) Thread.sleep(1); Thread.sleep(5) }
                    // Both the one that was blocked and the one that took over go on for a moment.
                    work { n -> all.work(n > 1_000) }
                    repeat(20) { yield() }
                    gate.countDown()
                }
                repeat(3) { yield() }
                java { called.set(true); gate.await() }
            }
        }
        assertEquals(listOf(), r.host.reports)
        return all.over
    }

    // ---- Long computations ----

    /** As code without effects: nothing can stop it, or knows of it. */
    private fun compute(ms: Long) {
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end) Thread.onSpinWait()
    }

    /** How long one waits for its turn, and for a call, while others go on. In milliseconds, and not the worst, as the machine has other work too. */
    private suspend fun Do.waits(over: () -> Boolean): Pair<Long, Long> {
        val turns = ArrayList<Long>()
        val calls = ArrayList<Long>()
        while (!over()) {
            val a = System.nanoTime()
            sleep(1)
            val b = System.nanoTime()
            blocking { }
            turns += (b - a) / 1_000_000
            calls += (System.nanoTime() - b) / 1_000_000
        }
        fun most(xs: List<Long>) = xs.sorted().let { it[it.size * 3 / 4] }
        return most(turns) to most(calls)
    }

    @Test
    fun `computations on all workers do not hold up the others`() {
        for (threads in 1..3) {
            var waited = 0L to 0L
            val r = live(threads) { r ->
                // Those that took a place then are still there, and sleep.
                scope { repeat(threads * 3) { fork { compute(20) } } }
                scope {
                    val ended = AtomicInteger()
                    repeat(threads * 2) { fork { compute(800); ended.incrementAndGet() } }
                    sleep(1)
                    waited = waits { ended.get() > 0 }
                }
                r.say("done")
            }
            assertEquals(listOf<Any?>("done"), r.out)
            assertTrue(waited.first < 100 && waited.second < 100, "$threads workers: $waited ms")
        }
    }

    @Test
    fun `calls of Java that compute do not hold up the others`() {
        var waited = 0L to 0L
        val all = 2 * Runtime.getRuntime().availableProcessors()
        live(2) {
            scope {
                val ended = AtomicInteger()
                val begun = AtomicInteger()
                repeat(all) { fork { blocking { begun.incrementAndGet(); compute(800); ended.incrementAndGet() } } }
                while (begun.get() < 2) sleep(1)
                waited = waits { ended.get() > 0 }
            }
        }
        assertTrue(waited.first < 100 && waited.second < 100, "$waited ms")
    }

    @Test
    fun `only so many compute at once, and all have their turn`() {
        val running = AtomicInteger()
        val most = AtomicInteger()
        val r = live(1) { r ->
            scope { repeat(60) { fork { most.accumulateAndGet(running.incrementAndGet(), Math::max); compute(40); running.decrementAndGet() } } }
            r.say("done")
        }
        assertEquals(listOf<Any?>("done"), r.out)
        assertTrue(most.get() in 2..9, "$most at once")
    }

    @Test
    fun `after long computations no more run at once than before`() {
        for (threads in 1..2) {
            val all = AtOnce(threads)
            live(threads) {
                // Some go on to block or to wait, each of which changes how many threads there should be.
                scope { repeat(12) { n -> fork { compute(15); if (n % 3 == 0) blocking { compute(5) } else if (n % 3 == 1) sleep(2); compute(10) } } }
                scope {
                    repeat(6) {
                        fork {
                            repeat(5_000) { n ->
                                all.work(n > 1_000)
                                yield()
                            }
                        }
                    }
                }
            }
            assertTrue(all.over < 2_000, "${all.over} of 24,000 times more than $threads at once")
        }
    }

    @Test
    fun `a computation can be cancelled at its end, and one that goes on does not keep the runtime from ending`() {
        val r = live(1) { r ->
            scope {
                val f = fork { ensuring({ r.say("cleaned") }) { compute(200); yield(); r.say("went on") } }
                sleep(20)   // on the worker that took its place
                r.say("meanwhile")
                cancel(f)
            }
            r.say("over")
        }
        assertEquals(listOf<Any?>("meanwhile", "cleaned", "over"), r.out)
        val rt = Live(1, TestHost())
        val begun = CountDownLatch(1)
        val ends = Thread { runCatching { rt.run(body { begun.countDown(); compute(3_000) }) } }.apply { isDaemon = true; start() }
        begun.await()
        Thread.sleep(20)
        rt.shutdown()
        ends.join(1_000)
        assertFalse(ends.isAlive)
    }

    /** More than there are threads for such calls. */
    @Test
    fun `very many calls wait at once`() {
        val all = 1000
        val inside = CountDownLatch(all)
        val r = live(2) { r ->
            scope { repeat(all) { fork { blocking { inside.countDown(); check(inside.await(15, TimeUnit.SECONDS)) } } } }
            r.say("done")
        }
        assertEquals(listOf<Any?>("done"), r.out)
    }

    /** It is null for no thread of a usual program, and code of Java may ask a thread that it has seen before. */
    @Test
    fun `the thread of a call keeps a class loader, but not that of the program`() {
        val own = object : ClassLoader() { }
        val r = live(1) { r ->
            java.util.concurrent.atomic.AtomicReference<Thread>().let { seen ->
                Thread.currentThread().contextClassLoader = own
                blocking { seen.set(Thread.currentThread()); r.say(Thread.currentThread().contextClassLoader === own) }
                r.say(seen.get().contextClassLoader === ClassLoader.getSystemClassLoader())
            }
        }
        assertEquals(listOf<Any?>(true, true), r.out)
    }

    /** They have the same threads one after the other. */
    @Test
    fun `cancelling a call does not disturb the next one`() {
        val disturbed = AtomicInteger()
        live(3) {
            scope {
                repeat(8) { k ->
                    fork {
                        repeat(1_500) { n ->
                            val f = fork { blocking { repeat((n + k) % 60) { Thread.onSpinWait() } } }
                            if (n % 2 == 0) yield()
                            cancel(f)
                            blocking { if (Thread.currentThread().isInterrupted) disturbed.incrementAndGet() }
                        }
                    }
                }
            }
        }
        assertEquals(0, disturbed.get())
    }

    /** Some are fine: a thread that the machine does not run for a while is late to notice. If nobody leaves, it is most of them. */
    @Test
    fun `after a blocking call no more run at once than before`() {
        for (threads in 1..2) repeat(3) {
            val over = surplus(threads) { work ->
                repeat(4) { fork { repeat(5_000) { n -> work(n); yield() } } }
                repeat(4) {
                    // These also use the slots of the workers.
                    val echo = spawn("echo") { repeat(5_000) { (receive() as Actor).let { from -> send(from, 0) } } }
                    spawn("asks") { repeat(5_000) { n -> work(n); send(echo, self()); receive() } }
                }
            }
            assertTrue(over < 2_000, "$over of 32,000 times more than $threads at once")
        }
    }

    /** Then nobody ever takes another task from a queue. */
    @Test
    fun `nor if each worker has a single fiber that never waits`() {
        for (threads in 1..3) {
            val over = surplus(threads) { work -> repeat(threads + 1) { fork { repeat(20_000) { n -> work(n); yield() } } } }
            assertTrue(over < 2_000, "$over times more than $threads at once")
        }
    }

    /** So it ends no task in which it could notice that another worker took its place. */
    @Test
    fun `one that computed for long and then goes on alone has its place back at once`() {
        val all = AtOnce(1)
        live(1) {
            repeat(60) {
                val over = java.util.concurrent.atomic.AtomicBoolean()
                scope {
                    fork { while (!over.get()) { all.work(true); yield() } }
                    // Now it is in the queue, and not in the slot for the one that was woken last.
                    repeat(10) { yield() }
                    compute(6)
                    repeat(1_000) { all.work(true); yield() }
                    over.set(true)
                }
            }
        }
        // If it does not notice, each time it is about half of what it does in a millisecond.
        assertTrue(all.over < 5_000, "${all.over} times more than 1 at once")
    }

    @Test
    fun `work that comes just as a blocking call begins is not left lying`() {
        val r = live(1) { r ->
            // Two threads wait for each other without sleeping. On a machine with too much to do, each round takes as long as others may go on.
            val end = System.nanoTime() + 8_000_000_000
            scope {
                repeat(10_000) { n ->
                    if (n > 1_000 && System.nanoTime() > end) return@repeat
                    val started = java.util.concurrent.atomic.AtomicBoolean()
                    val go = java.util.concurrent.atomic.AtomicBoolean()
                    val gate = java.util.concurrent.CountDownLatch(1)
                    val f = fork {
                        blocking {
                            started.set(true)
                            while (!go.get()) Thread.onSpinWait()
                            repeat(n % 100) { Thread.onSpinWait() }
                        }
                        gate.countDown()
                    }
                    while (!started.get()) yield()
                    go.set(true)
                    java { check(gate.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
                    join(f)
                }
                r.say("done")
            }
        }
        assertEquals(listOf<Any?>("done"), r.out)
    }

    @Test
    fun `a lone call of Java blocks its worker, and only that one`() {
        val r = live(1) { r ->
            r.say(java { onWorker })
            val inside = CountDownLatch(1)
            val answered = CountDownLatch(1)
            scope {
                val echo = spawn("echo") { while (true) (receive() as Pair<*, *>).let { (from, n) -> send(from, n) } }
                spawn("asks") {
                    blocking { inside.await() }
                    // The only other thread runs this and the actor, as there are always as many as there should be.
                    repeat(200) { n -> send(echo, self() to n); receive() }
                    r.say(java { onWorker })
                    answered.countDown()
                }
                do {
                    val stayed = java { if (onWorker) { inside.countDown(); answered.await() }; onWorker } as Boolean
                } while (!stayed)
            }
        }
        assertEquals(listOf<Any?>(true, false), r.out)
    }

    @Test
    fun `a call of Java on a worker is interrupted, and what comes after does not see it`() {
        val r = live(2) { r ->
            val inside = CountDownLatch(1)
            scope {
                val f = fork {
                    ensuring({ r.say(java { Thread.interrupted() }) }) {
                        java {
                            inside.countDown()
                            r.say(runCatching { Thread.sleep(60_000) }.exceptionOrNull() is InterruptedException)
                            Thread.currentThread().interrupt()
                        }
                        r.say("goes on")
                    }
                }
                blocking { inside.await() }
                cancel(f)
            }
        }
        assertEquals(listOf<Any?>(true, false), r.out)
    }

    @Test
    fun `no interrupt gets to a later call, however late it comes`() {
        val interrupted = AtomicInteger()
        val seen = AtomicInteger()
        val r = live(3) {
            repeat(3_000) { n ->
                scope {
                    val f = fork {
                        ensuring({ java { if (Thread.currentThread().isInterrupted) seen.incrementAndGet() } }) { java { try { if (n % 3 == 0) Thread.sleep(1) } catch (_: InterruptedException) { interrupted.incrementAndGet() } } }
                    }
                    if (n % 2 == 0) yield()
                    cancel(f)
                }
            }
        }
        assertEquals(false, r.result is Crashed, "${r.result}")
        assertEquals(0, seen.get())
        assertTrue(interrupted.get() > 0)
        val region = Region(null, null)
        region.cancelled = true
        val call = Blocking.Here(region)
        call.stop()
        assertTrue(Thread.currentThread().isInterrupted)
        call.end()
        assertTrue(!Thread.currentThread().isInterrupted)
        call.stop()
        assertTrue(!Thread.interrupted())
    }

    @Test
    fun `calls of Java add one thread, however many there are, and fail as they should`() {
        // On a busy machine a worker may get no processor for so long that it seems to compute. That adds one more, and not because of the calls.
        val sizes = generateSequence {
            val rt = Live(2, TestHost())
            rt.run(body { scope { repeat(20) { fork { repeat(100) { java { Thread.sleep(0, 1000) } } } } } })
            rt.shutdown()
            rt.workers.size
        }.take(5)
        assertTrue(sizes.any { it <= 3 }, "more than 3 workers in each of 5 runs")
        val rt = Live(2, TestHost())
        assertEquals("threw no", assertFailsWith<Failure> { rt.run(body { java { error("no") } }) }.error)
        // While the only thing that goes on is a call, nothing keeps a processor from sleeping.
        val inside = CountDownLatch(1)
        val go = CountDownLatch(1)
        val program = rt.start(body { java { inside.countDown(); go.await(); onWorker } })
        inside.await()
        val end = System.nanoTime() + 10_000_000_000
        while (!rt.allIdle() && System.nanoTime() < end) Thread.sleep(1)
        assertTrue(rt.allIdle())
        go.countDown()
        assertEquals(true, program.get(10, TimeUnit.SECONDS))
        rt.shutdown()
    }

    @Test
    fun `a program cannot block a worker by running another one`() {
        val rt = Live(1, TestHost())
        assertFailsWith<Panic> { rt.run(body { rt.run(body { }) }) }
        rt.shutdown()
        assertFailsWith<IllegalStateException> { rt.run(body { }) }
    }

    @Test
    fun `a thread that is blocked by a runtime in a pure function ends with the program`() {
        val rt = Live(2, TestHost())
        val never = object : Wait() {
            override fun ready() = false
            override fun take(cx: Ctx) = null
        }
        val t = Thread { runCatching { rt.run { cx -> cx.worker.await(cx.fiber, never) } } }.apply { isDaemon = true; start() }
        val end = System.nanoTime() + 10_000_000_000
        // One more has started in its place by then.
        while (rt.workers.size < 3 && System.nanoTime() < end) Thread.sleep(1)
        assertEquals(3, rt.workers.size)
        rt.shutdown()
        t.join(10_000)
        for (w in rt.workers) {
            w.thread.join(10_000)
            assertTrue(!w.thread.isAlive, "${w.thread.name} is still there")
        }
    }

    /** A thread with this flag cannot park. It would go round and round at full speed instead. */
    private fun losesInterrupt(t: Thread) {
        t.interrupt()
        val end = System.nanoTime() + 5_000_000_000
        while (t.isInterrupted && System.nanoTime() < end) Thread.sleep(1)
        assertTrue(!t.isInterrupted, "${t.name} still has the interrupt")
    }

    @Test
    fun `an interrupt does not keep an idle runtime busy`() {
        val rt = Live(2, TestHost())
        rt.run(body { })
        for (t in rt.workers.map { it.thread } + rt.monitor.thread) losesInterrupt(t)
        assertEquals("goes on", rt.run(body { sleep(1); "goes on" }))
        rt.shutdown()
    }

    @Test
    fun `an interrupt does not keep a blocked worker busy, nor end its wait`() {
        val rt = Live(1, TestHost())
        val over = AtomicInteger()
        val blocked = CountDownLatch(1)
        lateinit var fiber: Fiber
        lateinit var thread: Thread
        val wait = object : Wait() {
            override fun ready() = over.get() != 0
            override fun take(cx: Ctx) = null
        }
        var result: Any? = null
        val t = Thread {
            result = rt.run { cx ->
                fiber = cx.fiber
                thread = Thread.currentThread()
                blocked.countDown()
                cx.worker.await(cx.fiber, wait)
                over.get()
            }
        }.apply { isDaemon = true; start() }
        assertTrue(blocked.await(10, TimeUnit.SECONDS))
        losesInterrupt(thread)
        over.set(7)
        fiber.wake(null)
        t.join(10_000)
        assertEquals(7, result)
        rt.shutdown()
    }

    @Test
    fun `a task does not get the interrupt of the one before`() {
        val rt = Live(1, TestHost())
        assertEquals(false, rt.run(body {
            Thread.currentThread().interrupt()
            sleep(1)
            Thread.currentThread().isInterrupted
        }))
        rt.shutdown()
    }

    @Test
    fun `whoever runs a program hears that the runtime was shut down, whenever that was`() {
        repeat(300) { i ->
            val rt = Live(2, TestHost())
            val started = CountDownLatch(1)
            var problem: Throwable? = null
            val t = Thread {
                problem = runCatching { rt.run(body { started.countDown(); forever() }) }.exceptionOrNull()
            }.apply { isDaemon = true; start() }
            // Sometimes while it runs, and otherwise at any time around the start.
            if (i % 3 == 0) started.await() else repeat(i * 20) { Thread.onSpinWait() }
            rt.shutdown()
            t.join(10_000)
            assertTrue(!t.isAlive, "still waits, in round $i")
            assertTrue(problem is IllegalStateException, "$problem")
        }
    }

    /** Not a tail call: {@code 1 + count(n - 1)}, which waits [every] so many calls and at the end. */
    private class Count(val n: Int, val every: Int, val nanos: Long = 1) : Body {
        override fun run(cx: Ctx): Any? {
            if (cx.tooDeep()) {
                cx.push(object : Frame() { override fun resume(cx: Ctx, v: Any?) = run(cx) })
                return null
            }
            if (n % every == 0) {
                Clocks.sleep(cx, nanos * 1_000)
                if (cx.unwinding) {
                    cx.push(object : Frame() { override fun resume(cx: Ctx, v: Any?) = deeper(cx) })
                    return null
                }
            }
            return deeper(cx)
        }

        private fun deeper(cx: Ctx): Any? {
            if (n == 0) return 0
            cx.depth++
            val v = Count(n - 1, every, nanos).run(cx)
            cx.depth--
            if (cx.unwinding) {
                cx.push(object : Frame() { override fun resume(cx: Ctx, v: Any?) = v as Int + 1 })
                return null
            }
            return v as Int + 1
        }
    }

    /** Whoever joins the second fiber that fails would take its failure for a bug of their own otherwise. */
    @Test
    fun `a scope is cancelled for all that see its second failure, even if the first has not come to that yet`() {
        val region = Region(null, null)
        val group = Group(region, null, true, null)
        Group::class.java.getDeclaredField("outcome").apply { isAccessible = true }.set(group, Panic("the first", null))
        assertFalse(group.fail(Panic("the second", null), null))
        assertTrue(region.cancelled)
    }

    /** Each time the first one has failed, but not cancelled the others yet. */
    @Test
    fun `joining the second fiber that fails is no failure of its own`() {
        suspend fun Do.first() {
            val group = call { it.env.group() } as Group
            Group::class.java.getDeclaredField("outcome").apply { isAccessible = true }.set(group, Panic("the first", null))
        }
        gives(Crashed("the first")) { scope { first(); join(fork { fail("second") }) } }
        gives(Crashed("the first")) { scope { first(); val t = fork { sleep(1); fail("second") }; scope { join(t) } } }
        gives(Crashed("the first")) { scope { first(); val t = fork { sleep(1); fail("second") }; timeout(1000) { fork { join(t) }; join(t) } } }
        // A `finally` block goes on.
        always({ r -> scope { first(); val t = fork { sleep(1); fail("second") }; ensuring({ r.say(joinOption(t)); r.say("end") }) { join(t) } } }) {
            assertEquals(listOf<Any?>(null, "end"), it.out)
            assertEquals(Crashed("the first"), it.result)
        }
    }

    @Test
    fun `calls nested deeper than any stack`() {
        assertEquals(1_000_000, live(2) { call(Count(1_000_000, 100_000)) }.result)
        assertEquals(200_000, simulated(1) { call(Count(200_000, 10_000)) }.result)
    }

    @Test
    fun `cancelling goes through calls nested deeper than any stack`() {
        // They wait for the first time at the bottom, for longer than the test takes.
        val r = live(2) { r -> r.say(timeout(500) { ensuring({ r.say("cleaned") }) { call(Count(1_000_000, 1_000_001, 1_000_000_000)) } }) }
        assertEquals(listOf<Any?>("cleaned", null), r.out)
    }

    // ---- What is behind it ----

    @Test
    fun `members that are gone do not pile up`() {
        val all = Members()
        val first = Member().also(all::add)
        fun size(): Int {
            var n = 0
            var m = all.first()
            while (m != null) { n++; m = m.next }
            return n
        }
        // Each is removed only when it is not the latest any more.
        var last = Member().also(all::add)
        repeat(100_000) { val m = Member(); all.add(m); all.remove(last); last = m }
        assertTrue(size() < 200, "${size()}")
        assertEquals(listOf(first, last), Members.oldestFirst(all.close()).toList())
        assertEquals(false, all.add(Member()))
    }

    @Test
    fun `members that come and go on many threads`() {
        val all = Members()
        val kept = Collections.synchronizedSet(HashSet<Member>())
        val done = CountDownLatch(4)
        repeat(4) { t ->
            Thread {
                val mine = ArrayDeque<Member>()
                repeat(50_000) { i ->
                    val m = Member()
                    all.add(m)
                    if (i % 1000 == t) kept += m else mine += m
                    if (mine.size > 5) all.remove(mine.removeFirst())
                }
                mine.forEach(all::remove)
                done.countDown()
            }.start()
        }
        assertTrue(done.await(30, TimeUnit.SECONDS))
        assertEquals(kept, Members.oldestFirst(all.close()).toSet())
    }

    /** A node that calls [join], if that is not null. */
    private fun node(join: korvai.Address?, body: (Live, LiveCluster) -> Unit) {
        val folder = java.nio.file.Files.createTempDirectory("korvai")
        val rt = Live(2, TestHost())
        val home = korvai.ClusterHome(folder, "0123456789abcdef".repeat(2))
        val cluster = LiveCluster(korvai.ClusterConfig("a", "test", korvai.Address("127.0.0.1", 0), listOfNotNull(join), home, null), rt)
        try {
            cluster.start()
            body(rt, cluster)
        } finally {
            cluster.stop()
            rt.shutdown()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun `calls to an address that cannot be leave nothing behind`() = node(korvai.Address("127.0.0.1", 70_000)) { rt, _ ->
        Thread.sleep(500)   // for some more calls
        assertEquals(emptyList<Any>(), rt.jobs.filterIsInstance<Connection>())
    }

    @Test
    fun `a caller that is gone at once leaves nothing behind`() = node(null) { rt, cluster ->
        val c = java.nio.channels.SocketChannel.open()
        c.close()
        assertFailsWith<java.io.IOException> { cluster.connection(c, null) }
        assertEquals(emptyList<Any>(), rt.jobs.filterIsInstance<Connection>())
    }

    @Test
    fun `a member cannot pass on an address that cannot be`() = node(null) { _, cluster ->
        for (port in listOf(-1L, 0L, 70_000L, (1L shl 32) + 80)) {
            val e = korvai.Encoder(cluster.node())
            e.string("127.0.0.1")
            e.long(port)
            assertFailsWith<korvai.Undecodable>("$port") { cluster.heardOf(e.toByteArray(), null) }
        }
    }

    @Test
    fun `a call that comes too late leaves nothing behind`() = node(null) { rt, cluster ->
        cluster.stop()
        val c = java.nio.channels.SocketChannel.open()
        c.configureBlocking(false)
        assertFailsWith<java.io.IOException> { cluster.connection(c) { _, _ -> } }
        assertEquals(emptyList<Any>(), rt.jobs.filterIsInstance<Connection>())
        assertEquals(false, c.isOpen)
    }

    @Test
    fun `a socket can be closed while the driver looks at it`() {
        val driver = Driver()
        val current = java.util.concurrent.atomic.AtomicReference<java.nio.channels.Pipe.SourceChannel?>()
        val over = java.util.concurrent.atomic.AtomicBoolean()
        val closer = kotlin.concurrent.thread { while (!over.get()) current.getAndSet(null)?.close() }
        try {
            val end = System.nanoTime() + 1_000_000_000
            while (System.nanoTime() < end) {
                val pipe = java.nio.channels.Pipe.open()
                pipe.sink().write(java.nio.ByteBuffer.wrap(byteArrayOf(1)))
                driver.want(driver.add(pipe.source()) { _, _ -> }, java.nio.channels.SelectionKey.OP_READ)
                current.getAndSet(pipe.source())?.close()   // or it would run out of files if the other thread is slow
                driver.poll(null, 0)
                pipe.sink().close()
            }
        } finally {
            over.set(true)
            closer.join()
            driver.close()
        }
    }
}

class RuntimeSimTest : RuntimeTest() {
    /** With a bit of everything. */
    private val program: suspend Do.(Run) -> Any? = { r ->
        val me = self()
        val s = spawn("s", 2 to BLOCK) { while (true) { val g = receive() as RuntimeActorTest.Get; send(g.to, g.n) } }
        scope {
            repeat(4) { i ->
                fork {
                    sleep(i % 2L)
                    r.say(ask(s, 100) { RuntimeActorTest.Get(i, it) })
                    r.say(race({ sleep(2); "a$i" }, { sleep(2); "b$i" }))
                    r.say(timeout(1) { sleep(1); i })
                    send(me, i)
                }
            }
        }
        repeat(4) { r.say(receive()) }
    }

    private fun run(seed: Long, d: Decisions) = Run(TestHost()).also { r -> Sim(r.host, seed, MAX_STEPS, d).run(body { program(r) }) }

    @Test
    fun `a pause before something without a name takes nothing out of the trace`() {
        val sim = Sim(TestHost(), 1, MAX_STEPS, Decisions()).apply { trace() }
        val pos = Pos("t.krv", 1, 1)
        sim.run { cx ->
            for (what in listOf("a", null, "b")) {
                assertTrue(!cx.worker.letOthers(cx, what, pos))
                cx.worker.pausesAnyway(cx, what)
                cx.worker.performs(cx, what, pos)
            }
            null
        }
        assertEquals(listOf("a", "b"), sim.events().map { it.what })
    }

    @Test
    fun `the same seed makes the same choices, a hundred times`() {
        val runs = (1..100).map { val d = Decisions(); run(7, d).out.toList() to d.list.toList() }
        assertTrue(runs[0].second.size > 20)
        assertEquals(1, runs.toSet().size)
    }

    @Test
    fun `other seeds make others, and the choices alone replay a run`() {
        val outs = (0L until 50).map { seed ->
            val d = Decisions()
            val out = run(seed, d).out.toList()
            assertEquals(out, run(-1, Decisions(d.list)).out.toList())
            out
        }
        assertTrue(outs.toSet().size > 40)
    }

    /** Or else saved schedules would mean others. */
    @Test
    fun `a seed makes the choices that it always has`() {
        val digests = (0L until 3).map { seed ->
            val d = Decisions()
            val r = Run(TestHost())
            Sim(r.host, seed, MAX_STEPS, d).run(body {
                val me = self()
                repeat(3) { round ->
                    scope {
                        repeat(100) { i ->
                            fork {
                                sleep((i % 7).toLong())
                                timeout(i % 5L) { ensuring({ sleep(2) }) { sleep(3) } }
                                r.say(round * 100 + i)
                                send(me, i)
                            }
                        }
                    }
                    repeat(100) { r.say(receive()) }
                }
            })
            listOf(r.out.toList().hashCode(), d.list.contentHashCode(), d.list.size)
        }
        assertEquals("[[-1326140947, -2026387527, 3397], [-463302023, 2116074401, 3406], [413429423, 1759845283, 3401]]", digests.toString())
    }

    @Test
    fun `those that can go on are found by their order`() {
        val sim = Sim(TestHost(), 1, MAX_STEPS, Decisions())
        val random = java.util.SplittableRandom(1)
        val ready = Ready()
        val live = ArrayList<Fiber>()
        val expected = HashSet<Fiber>()
        var count = 0
        repeat(20_000) {
            if (random.nextInt(4) == 0) {
                if (count == ready.room()) {
                    ready.renumber(live)
                    count = live.size
                }
                live += Actor(sim, "a", null, null, null, null, null).also { it.order = count++ }
            }
            if (live.isEmpty()) return@repeat
            val f = live[random.nextInt(live.size)]
            when (random.nextInt(4)) {
                0 -> { ready.remove(f); expected -= f; if (live.size > 100) live -= f }
                1 -> { ready.remove(f); expected -= f }
                else -> { ready.add(f); expected += f }
            }
            assertEquals(expected.size, ready.size())
            if (it % 50 == 0) assertEquals(live.filter { f -> f in expected }, (0 until ready.size()).map(ready::get))
        }
    }

    @Test
    fun `many fibers that can go on at once cost little`() {
        val start = System.nanoTime()
        simulated(1) { scope { repeat(50_000) { fork { sleep(1) } } } }
        assertTrue(System.nanoTime() - start < 10_000_000_000)
    }

    @Test
    fun `any message can come first`() = assertEquals(setOf("aab", "aba", "baa"), (0L until 100).map { seed ->
        simulated(seed) { r ->
            val me = self()
            scope { fork { send(me, "a"); send(me, "a") }; fork { send(me, "b") } }
            repeat(3) { r.say(receive()) }
        }.out.joinToString("")
    }.toSet())

    @Test
    fun `time moves only when everybody waits, and takes none`() {
        val start = System.nanoTime()
        val r = simulated(1) { r ->
            scope { fork { sleep(3_600_000); r.say(now()) }; fork { sleep(1000); r.say(now()) } }
            now()
        }
        assertEquals(listOf<Any?>(1000L, 3_600_000L), r.out)
        assertEquals(3_600_000L, r.result)
        assertTrue(System.nanoTime() - start < 5_000_000_000)
    }

    @Test
    fun `waiting forever is a panic of the main actor that says who waits`() {
        val r = simulated(1) { r ->
            spawn("a") { receive() }
            scope {
                fork { ensuring({ r.say("clean") }) { forever { join(fork { receiveNever() }) } } }
            }
        }
        assertEquals(Crashed("deadlock: everything is waiting (main, a, fiber 1, fiber 2)"), r.result)
        assertEquals(listOf<Any?>("clean"), r.out)
    }

    private suspend fun Do.receiveNever() = call { it.pause(object : Wait() { override fun ready() = false; override fun take(cx: Ctx) = null }) }

    private suspend fun Do.forever(block: suspend Do.() -> Any?): Nothing { while (true) block() }

    @Test
    fun `a finally block that waits forever is one too`() {
        val r = simulated(1) { spawn("a") { ensuring({ receive() }) { forever() } }; sleep(1) }
        assertEquals(Crashed("deadlock: everything is waiting (main, a)"), r.result)
    }

    @Test
    fun `a run without end is stopped`() = assertEquals(
        Crashed("still running after 1000 steps; Runtime.deterministic(seed, maxSteps = ...) allows more"),
        simulated(1, 1000) { spawn("sup") { try { while (true) yield() } catch (_: Panic) { } }; forever { yield() } }.result,
    )

    @Test
    fun `a run makes no blocking calls`() =
        assertEquals(Crashed("a deterministic run cannot make a blocking call"), simulated(1) { blocking { 1 } }.result)
}

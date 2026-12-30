package korvai.rt

import com.sun.management.OperatingSystemMXBean
import java.lang.management.ManagementFactory
import korvai.Korvai
import korvai.Module
import korvai.Program
import kotlin.system.exitProcess

/** The same as in Generated.java, for the compiler. */
private const val SOURCE = """
type Msg = SetPeer(p: Ref[Msg]) | Go | Ping | Pong
type Req = Incr(replyTo: Ref[Int])

fun ponger(): Nothing / {Actor[Msg], Actors} = match receive() { SetPeer(p) -> pongLoop(p); _ -> ponger() }
fun pongLoop(p: Ref[Msg]): Nothing / {Actor[Msg], Actors} = { receive(); send(p, Pong); pongLoop(p) }
fun pinger(q: Ref[Msg], n: Int): Unit / {Actor[Msg], Actors} = { receive(); pingLoop(q, n) }
fun pingLoop(q: Ref[Msg], left: Int): Unit / {Actor[Msg], Actors} = if left > 0 { send(q, Ping); receive(); pingLoop(q, left - 1) }

fun counter(n: Int): Nothing / {Actor[Req], Actors} = match receive() { Incr(to) -> { send(to, n + 1); counter(n + 1) } }
fun askLoop(s: Ref[Req], left: Int): Unit / {Actors, Fail[AskError]} = if left > 0 { ask(s, Incr, 5.seconds); askLoop(s, left - 1) }

test "ping_pong" {
  val q = spawn("q") { ponger() }
  val p = spawn("p") { pinger(q, ROUNDS) }
  send(q, SetPeer(p))
  watch(p) { e -> e }
  send(p, Go)
  receive()
}
test "ask" { askLoop(spawn("s") { counter(0) }, ROUNDS) }
"""

private fun compiled(platform: String, rounds: Long, load: (Module) -> Program) {
    val module = Korvai.load("bench.krv", SOURCE.replace("ROUNDS", "$rounds"))
    val program = load(module)
    for ((t, per) in module.tests.zip(listOf(2, 1))) {
        repeat(3) { program.runTest(t) }
        val times = List(5) { val s = System.nanoTime(); program.runTest(t); (System.nanoTime() - s) / (rounds * per) }.sorted()
        println("compiled ${t.name} on $platform: ${times[2]} ns (${times.first()} to ${times.last()})")
    }
}

/** The two benchmarks that docs/runtime-rewrite.md has limits for: `./gradlew runtimeBench`. */
fun main() {
    val os = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean::class.java)
    for (threads in listOf(Runtime.getRuntime().availableProcessors(), 1)) {
        val rt = Live(threads, TestHost())
        fun measure(name: String, n: Long, per: Int, program: Body) {
            repeat(5) { rt.run(program) }
            val cpu = os.processCpuTime
            val start = System.nanoTime()
            val times = List(5) { val t = System.nanoTime(); rt.run(program); (System.nanoTime() - t) / (n * per) }.sorted()
            val busy = (os.processCpuTime - cpu).toDouble() / (System.nanoTime() - start)
            println("$name, $threads threads: ${times[2]} ns (${times.first()} to ${times.last()}), %.1f cores busy".format(busy))
        }
        val rounds = 2_000_000L
        measure("ping_pong", rounds, 2, body {
            val q = call { Actors.spawn(it, "q", Generated::ponger) } as Actor
            val p = call { Actors.spawn(it, "p") { c -> Generated.pinger(c, q, rounds) } } as Actor
            send(q, Generated.SetPeer(p))
            watch(p)
            send(p, Generated.Msg.GO)
            receive()
        })
        measure("ask", rounds, 1, body {
            val s = call { Actors.spawn(it, "s", Generated::counter) } as Actor
            check(call { Generated.askLoop(it, s, rounds, null) } == rounds)
        })
        measure("spawn", 300_000, 1, body {
            repeat(300_000) { call { Actors.spawn(it, "a") { null } } }
        })
        fun fanIn(name: String) = measure(name, 8 * 250_000, 1, body {
            val sink = spawn("sink") { repeat(8 * 250_000) { receive() } }
            repeat(8) { spawn("source") { repeat(250_000) { n -> send(sink, n) } } }
            watch(sink)
            receive()
        })
        fanIn("fan_in")
        rt.run(body { java { Thread.sleep(5) } })
        fanIn("fan_in after a blocking call")
        rt.shutdown()
    }
    compiled("korvai.rt", 2_000_000) { Korvai.program(it) }
    exitProcess(0)
}

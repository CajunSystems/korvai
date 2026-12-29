package korvai.rt

import com.sun.management.OperatingSystemMXBean
import java.lang.management.ManagementFactory
import kotlin.system.exitProcess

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
        rt.shutdown()
    }
    exitProcess(0)
}

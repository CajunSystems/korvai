package korvai

import java.lang.invoke.MethodHandles
import java.util.concurrent.ArrayBlockingQueue
import korvai.rt.Actor
import korvai.rt.Code
import korvai.rt.Fn
import korvai.rt.Foreign
import korvai.rt.Lists
import korvai.rt.Live
import korvai.rt.Native
import korvai.rt.Operations
import korvai.rt.Properties
import korvai.rt.Regions
import kotlinx.collections.immutable.toPersistentList

/** A program compiled for the runtime `korvai.rt`, which does not have everything yet: docs/runtime-rewrite.md says what comes when. */
class OnFibers(private val main: Module, prelude: Module, host: Host) : Program {
    private val entry: Class<*>
    private val fibers: Fibers
    private val tests: Array<*>

    init {
        if (host.cluster != null) throw NotYet("clusters", null)
        val modules = inOrder(main, prelude).map { it.compiled(Platform.FIBERS) }
        val loader = FiberLoader(modules.flatMap { it.classes.entries }.associate { it.toPair() })
        val classes = modules.map { Class.forName(it.className, true, loader) }
        fibers = Fibers((classes.first().getMethod("\$constructors").invoke(null) as Array<*>).map { it as Ctor }, host)
        loader.fibers = fibers
        fibers.running { classes.forEach { invoke(it, "\$init", fibers) } }
        entry = classes.last()
        tests = entry.getMethod("\$tests").invoke(null) as Array<*>
    }

    override fun runMain() {
        if ("main" !in main.values) throw Panic("there is no 'main' function", null)
        fibers.running { invoke(entry, "\$main", fibers) }
    }

    override fun runTest(t: TestDecl) {
        fibers.running { fibers.root(tests[main.tests.indexOf(t)] as Fn, t.pos) }
    }
}

private class FiberLoader(classes: Map<String, ByteArray>) : ProgramLoader(classes) {
    lateinit var fibers: Fibers
}

/** For compiled code: the function of the prelude that [name] stands for. Apart from what does this for the old runtime, as jars need only that. */
@Suppress("UNUSED_PARAMETER")
fun fiberNative(lookup: MethodHandles.Lookup, name: String, type: Class<*>): Native =
    (lookup.lookupClass().classLoader as FiberLoader).fibers.extern(name.replace('-', '.'))

/** What calls the Java method that [call] describes. */
@Suppress("UNUSED_PARAMETER")
fun fiberJava(lookup: MethodHandles.Lookup, name: String, type: Class<*>, call: String): Native =
    (lookup.lookupClass().classLoader as FiberLoader).fibers.java(JavaCall(call))

/** What [Natives] is for the other runtime: the functions of the prelude that are not written in Korvai, and the world outside. */
class Fibers(prelude: List<Ctor>, private val host: Host) : korvai.rt.Host {
    private val library = Library(prelude)
    private val natives = library.functions.mapValues { (_, f) -> Native { _, a, pos -> f(a, pos) } } + waiting + mapOf(
        "forAllSeeds" to Native { cx, a, pos -> Properties.explore(cx, forAllSeeds(host.seeds(int(a[0], pos))), a[1], pos) },
        "replay" to Native { cx, a, pos -> Properties.explore(cx, replay(string(a[0], pos), pos, ::report), a[1], pos) },
    )

    /** While something runs. */
    private var live: Live? = null

    /** Has the threads for what [block] runs. */
    fun <A> running(block: () -> A): A {
        val threads = Live(Runtime.getRuntime().availableProcessors(), this)
        live = threads
        try {
            return block()
        } finally {
            live = null
            threads.shutdown()
        }
    }

    // ---- For compiled code ----

    fun root(body: Fn, pos: Pos): Any? = live!!.run(Code.body(body, pos))
    fun main(body: Fn, pos: Pos) { root(body, pos) }
    fun externVal(name: String): Any? = if (name == "Runtime") RuntimesV else error("extern val $name is not implemented")
    fun extern(name: String): Native = natives[name] ?: error("extern fun $name is not implemented")

    fun java(call: JavaCall): Native {
        val option = library::option
        return Native { cx, args, pos ->
            Operations.java(cx, call.name, call.refusal, {
                val given = call.given(args, option, pos)
                object : Foreign {
                    override fun blocks() = call.blocks || !QuickJava.isQuickOn(call.kind, args)
                    override fun call() = call.call(given, option, pos)
                    override fun failure(e: Throwable): Any {
                        val (kinds, message) = call.failure(e, pos)
                        return library.data("JavaError", kinds.toPersistentList(), message)
                    }
                }
            }, pos)
        }
    }

    // ---- For the runtime ----

    override fun down(reason: Any?) = library.data("Down", reason)
    override fun restarted() = library.data("Restarted")
    override fun childDown(child: Actor, incarnation: Long, reason: Any?) = library.data("ChildDown", child, incarnation, reason)
    override fun normal() = library.data("Normal")
    override fun stopped() = library.data("Stopped")
    override fun failed(exit: Exit) = if (exit is Failure) library.data("Failed", exit.error) else library.data("Crashed", (exit as Panic).text())
    override fun timedOut() = library.data("TimedOut")
    override fun gone(reason: Any?) = library.data("Gone", reason)
    override fun some(value: Any?) = library.some(value)
    override fun none() = library.none
    override fun timeout() = library.data("Timeout")

    override fun println(line: String) = host.out.println(line)
    override fun readLine(): String {
        val line = ArrayBlockingQueue<List<String?>>(1)
        return host.readLine({ line.add(listOf(it)) }) { line.take().single() } ?: ""
    }

    override fun report(actor: String, exit: Exit) = report("actor '$actor' crashed: ${describe(exit)}")
    override fun report(problem: String) = host.err.println(problem)
    override fun describe(exit: Exit) = Natives.describe(exit)

    companion object {
        /** The built-in effects that `Operations` has. */
        val effects = setOf("Console", "Fail", "Clock", "Random", "Fiber", "Actor", "Actors", "Supervision", "Gen")

        /** The functions that may pause, or that call the program. */
        private val waiting = mapOf(
            "List.map" to Native { cx, a, pos -> Lists.map(cx, a[0], a[1], pos) },
            "List.filter" to Native { cx, a, pos -> Lists.filter(cx, a[0], a[1], pos) },
            "List.find" to Native { cx, a, pos -> Lists.find(cx, a[0], a[1], pos) },
            "List.forEach" to Native { cx, a, pos -> Lists.forEach(cx, a[0], a[1], pos) },
            "List.fold" to Native { cx, a, pos -> Lists.fold(cx, a[0], a[1], a[2], pos) },
            "scope" to Native { cx, a, pos -> Regions.scope(cx, Code.body(a[0], pos)) },
            "race" to Native { cx, a, pos -> Operations.race(cx, a[0], pos) },
            "timeLimit" to Native { cx, a, pos -> Operations.timeLimit(cx, a[0], a[1], pos) },
            "RuntimeStack.run" to Native { cx, a, pos -> Regions.runtime(cx, Code.body(a[1], pos)) },
            "DeterministicRuntime.run" to Native { cx, a, pos -> Regions.deterministic(cx, (a[0] as SeedV).seed, Code.body(a[1], pos), pos) },
            "ask" to Native(Operations::ask),
            "boot" to Native(Operations::boot),
            "Boot.decide" to Native(Operations::decide),
        )

        /** All that there is for [Platform.FIBERS]. */
        val functions = Library(emptyList()).functions.keys + waiting.keys + "forAllSeeds" + "replay"
    }
}

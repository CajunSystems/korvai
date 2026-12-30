package korvai

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import korvai.rt.Actor
import korvai.rt.Code
import korvai.rt.Ctx
import korvai.rt.Fn
import korvai.rt.Foreign
import korvai.rt.Lists
import korvai.rt.Live
import korvai.rt.Native
import korvai.rt.Nodes
import korvai.rt.Operations
import korvai.rt.Properties
import korvai.rt.Regions
import korvai.rt.Rules
import kotlinx.collections.immutable.toPersistentList

/**
 * What a program has besides its own code: the functions of the prelude that are not written in Korvai, and the world outside. [all]
 * are the constructors of the whole program, those of the [prelude] included.
 */
class Natives(prelude: List<Ctor>, all: List<Ctor>, private val host: Host, private val libraries: LibraryLoader? = null) : korvai.rt.Host {
    private val library = Library(prelude)
    private val disk = Disk(library)
    private val byType = all.associateBy { it.type to it.name }
    private val jsons = Jsons(library) { type, name -> byType[type to name] }

    /** Complete once the program's top-level vals have their values. */
    private val entries = ConcurrentHashMap<String, EntryV>()
    private val natives = library.functions.mapValues { (_, f) -> Native { _, a, pos -> f(a, pos) } } + waiting + mapOf(
        "forAllSeeds" to Native { cx, a, pos -> Properties.explore(cx, forAllSeeds(host.seeds(int(a[0], pos))), a[1], pos) },
        "replay" to Native { cx, a, pos -> Properties.explore(cx, replay(string(a[0], pos), pos, ::report), a[1], pos) },
        *FILES.map { op -> "disk${op.replaceFirstChar(Char::uppercase)}" to Native { cx, a, pos -> Operations.disk(cx, op, pos, *a) } }.toTypedArray(),
        "String.parseJson" to json { a, pos -> jsons.parse(string(a[0], pos)) },
        "Json.to" to json { a, _ -> a[0] as DataV },
        "Any.toJson" to Native { _, a, pos -> jsons.json(a[0], a[1] as String, pos) },
        "Invalid.message" to Native { _, a, _ ->
            list((a[0] as DataV)[0]).joinToString("\n") { p -> (p as DataV).let { if (it[0] == "") it[1] as String else "${it[0]}: ${it[1]}" } }
        },
        "Json.toText" to Native { _, a, pos -> jsons.text(a[0] as DataV, pos) },
        "entry" to Native { _, a, pos ->
            if (a.size == 2) throw Panic("entry must be called directly", pos)
            EntryV(a[2] as String, a[3] as String, a[0], Operations.limit(a[1]), pos).also { entries[it.name] = it }
        },
    )

    /** Reads the JSON that [of] gives. The arguments after the first are its [JsonShape] and what checks the types with rules in it. */
    private fun json(of: (Array<Any?>, Pos) -> DataV) = Native { cx, a, pos ->
        try {
            val reading = jsons.read(of(a, pos), a[1] as String)
            if (reading.isDone) reading.value() else Rules.ask(cx, questions(reading, a[2] as List<*>, pos), pos)
        } catch (e: JsonProblems) {
            invalid(cx, e, pos)
        }
    }

    private fun questions(reading: Jsons.Reading, checks: List<*>, pos: Pos) = object : Rules.Questions {
        override fun next() = reading.next()
        override fun check() = checks[reading.check] as Fn
        override fun fields() = reading.record.fields
        override fun answer(broken: List<*>) = broken.forEach { ms -> (ms as List<*>).forEach { reading.problem(it as String) } }
        override fun end(cx: Ctx) = try {
            reading.value()
        } catch (e: JsonProblems) {
            invalid(cx, e, pos)
        }
    }

    private fun invalid(cx: Ctx, e: JsonProblems, pos: Pos) =
        Operations.fail(cx, library.data("Invalid", e.problems.map { (at, message) -> library.data("Problem", at, message) }.toPersistentList()), pos)

    /** While something runs. */
    private var live: Live? = null

    /** Starts the threads, which stay until whoever calls this shuts them down. */
    fun open(): Live = Live(Runtime.getRuntime().availableProcessors(), this).also { live = it }

    /** Has the threads for what [block] runs. */
    fun <A> running(block: () -> A): A {
        val threads = open()
        try {
            return block()
        } finally {
            live = null
            threads.shutdown()
        }
    }

    // ---- For compiled code ----

    fun root(body: Fn, pos: Pos): Any? = live!!.run(Code.body(body, pos))

    /** Runs the program's main function. */
    fun main(body: Fn, pos: Pos) {
        val cluster = host.cluster?.let { korvai.rt.LiveCluster(it, live!!) }
        if (cluster == null) {
            root(body, pos)
            return
        }
        // Without this the node would leave its file behind when it is interrupted.
        val hook = Thread(cluster::stop)
        Runtime.getRuntime().addShutdownHook(hook)
        try {
            val join = {
                cluster.start()
                report("node ${cluster.node().name()} of cluster ${host.cluster.cluster} listens on ${cluster.address()}")
            }
            live!!.run(Nodes.program(cluster.node(), join, Code.body(body, pos)), cluster.node())
        } finally {
            cluster.stop()
            try {
                Runtime.getRuntime().removeShutdownHook(hook)
            } catch (_: IllegalStateException) {
                // It is running already.
            }
        }
    }
    /** [v] as an `Option`, where null is `None`. */
    fun option(v: Any?) = library.option(v)

    fun externVal(name: String): Any? = if (name == "Runtime") RuntimesV else error("extern val $name is not implemented")
    fun extern(name: String): Native = natives[name] ?: error("extern fun $name is not implemented")

    /** Calls Java. Without [canLoad] it only says so: a native `korvai` does not have the classes that a program names. */
    fun java(call: JavaCall, canLoad: Boolean = true): Native {
        val option = library::option
        return Native { cx, args, pos ->
            Operations.java(cx, call.name, call.refusal, {
                if (!canLoad) throw Panic("${call.unloaded}; put it behind an effect of your own to test without it, or use a korvai that runs on a JVM", pos)
                val given = call.given(args, libraries, option, pos)
                object : Foreign {
                    private val blocks = call.blocks || !QuickJava.isQuickOn(call.kind, args) || libraries != null && !QuickJava.isQuickWithLibraries(call.member, args)
                    override fun blocks() = blocks
                    override fun call() = if (blocks) call.callBlocking(given, option, pos) else call.call(given, option, pos)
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

    override fun data(constructor: String, vararg fields: Any?) = library.data(constructor, *fields)
    override fun constructor(type: String, name: String) = byType[type to name]
    override fun entry(name: String) = entries[name]

    override fun println(line: String) = host.out.println(line)
    override fun disk(operation: String, args: Array<Any?>) = disk.perform(operation, args)
    override fun readLine(): String {
        val line = ArrayBlockingQueue<List<String?>>(1)
        return host.readLine({ line.add(listOf(it)) }) { line.take().single() } ?: ""
    }

    override fun report(actor: String, exit: Exit) = report("actor '$actor' crashed: ${describe(exit)}")
    override fun report(problem: String) = host.err.println(problem)
    override fun describe(exit: Exit) = Natives.describe(exit)

    companion object {
        const val PRELUDE = "prelude.krv"

        /** The operations of the effect `Files`. */
        private val FILES = listOf("fileRead", "fileWrite", "fileList", "fileStat", "folderCreate", "fileDelete", "fileMove")

        fun describe(exit: Exit) = when (exit) {
            is Failure -> "uncaught failure: ${brief(exit.error, true, 10_000)}"
            is Panic -> exit.text() + exit.trace.joinToString("") { "\n  $it" }
            is Unwind, is Killed -> "cancelled"
        }

        /** The functions that may pause, or that call the program. */
        private val waiting = mapOf(
            "List.map" to Native { cx, a, pos -> Lists.map(cx, a[0], a[1], pos) },
            "List.filter" to Native { cx, a, pos -> Lists.filter(cx, a[0], a[1], pos) },
            "List.flatMap" to Native { cx, a, pos -> Lists.flatMap(cx, a[0], a[1], pos) },
            "List.sortBy" to Native { cx, a, pos -> Lists.sortBy(cx, a[0], a[1], pos) },
            "List.groupBy" to Native { cx, a, pos -> Lists.groupBy(cx, a[0], a[1], pos) },
            "List.any" to Native { cx, a, pos -> Lists.any(cx, a[0], a[1], pos) },
            "List.all" to Native { cx, a, pos -> Lists.all(cx, a[0], a[1], pos) },
            "List.find" to Native { cx, a, pos -> Lists.find(cx, a[0], a[1], pos) },
            "List.forEach" to Native { cx, a, pos -> Lists.forEach(cx, a[0], a[1], pos) },
            "List.fold" to Native { cx, a, pos -> Lists.fold(cx, a[0], a[1], a[2], pos) },
            "scope" to Native { cx, a, pos -> Regions.scope(cx, Code.body(a[0], pos)) },
            "race" to Native { cx, a, pos -> Operations.race(cx, a[0], pos) },
            "timeLimit" to Native { cx, a, pos -> Operations.timeLimit(cx, a[0], a[1], pos) },
            "RuntimeStack.run" to Native { cx, a, pos -> Regions.runtime(cx, Code.body(a[1], pos)) },
            "DeterministicRuntime.run" to Native { cx, a, pos -> (a[0] as DeterministicV).let { Regions.deterministic(cx, it.seed, it.maxSteps, Code.body(a[1], pos), pos) } },
            "DeterministicRuntime.cluster" to Native { cx, a, pos ->
                val names = (a[1] as List<*>).map { string(it, pos) }
                (a[0] as DeterministicV).let { Regions.cluster(cx, it.seed, it.maxSteps, names, a[2], pos) }
            },
            "ask" to Native(Operations::ask),
            "boot" to Native(Operations::boot),
            "Boot.decide" to Native(Operations::decide),
        )
    }
}

package korvai

import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import korvai.rt.Actor
import korvai.rt.Code
import korvai.rt.Ctx
import korvai.rt.Fn
import korvai.rt.Foreign
import korvai.rt.Lists
import korvai.rt.HttpServer
import korvai.rt.Live
import korvai.rt.Native
import korvai.rt.Nodes
import korvai.rt.Operations
import korvai.rt.Past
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
    private val web = Web(library)
    private val byType = all.associateBy { it.type to it.name }
    private val jsons = Jsons(library) { type, name -> byType[type to name] }

    /** Complete once the program's top-level vals have their values. */
    private val entries = ConcurrentHashMap<String, EntryV>()
    private val natives = library.functions.mapValues { (_, f) -> Native { _, a, pos -> f(a, pos) } } + waiting + mapOf(
        "forAllSeeds" to Native { cx, a, pos -> Properties.explore(cx, forAllSeeds(host.seeds(int(a[0], pos))), a[1], pos) },
        "replay" to Native { cx, a, pos -> Properties.explore(cx, replay(string(a[0], pos), pos, ::report), a[1], pos) },
        "attempt" to Native { cx, a, pos -> Properties.attempt(cx, a[0], pos) },
        *FILES.map { op -> "disk${op.replaceFirstChar(Char::uppercase)}" to Native { cx, a, pos -> Operations.disk(cx, op, pos, *a) } }.toTypedArray(),
        "httpListen" to Native { cx, a, pos -> HttpServer.listen(cx, a[0], a[1], limits(a[2] as DataV, pos), pos) },
        "httpAddress" to Native { cx, a, pos -> HttpServer.address(cx, a[0], pos) },
        "httpNext" to Native { cx, a, pos -> HttpServer.next(cx, a[0], pos) },
        "httpAnswer" to Native { cx, a, pos -> HttpServer.answer(cx, a[0], a[1] as Fn, pos) },
        "httpClose" to Native { cx, a, pos -> HttpServer.close(cx, a[0], pos) },
        "HttpRequest.header" to Native { _, a, pos -> library.option(header(list((a[0] as DataV)[2]), string(a[1], pos))) },
        "HttpRequest.path" to Native { _, a, _ -> HttpForms.path((a[0] as DataV)[1] as String).toPersistentList() },
        "HttpRequest.query" to Native { _, a, _ -> HttpForms.fields(HttpForms.query((a[0] as DataV)[1] as String)) },
        "HttpRequest.form" to Native { _, a, _ -> HttpForms.fields(((a[0] as DataV)[3] as BytesV).text().orEmpty()) },
        "HttpRequest.json" to json(::invalid) { a, _ ->
            jsons.parse(((a[0] as DataV)[3] as BytesV).text() ?: throw JsonProblems(listOf("" to library.data("Unreadable", "the body is no text in UTF-8"))))
        },
        "networkHttpSend" to Native { cx, a, pos -> Operations.network(cx, pos, a[0]) },
        "String.parseJson" to json(::invalid) { a, pos -> jsons.parse(string(a[0], pos)) },
        "Json.to" to json(::invalid) { a, _ -> a[0] as DataV },
        "Map.toRecord" to reading(::invalid) { a, _ -> jsons.readTexts(map(a[0]), described(a)) },
        "HttpResponse.json" to json(::badBody) { a, _ -> jsons.parse(text(a[0] as DataV)) },
        "HttpResponse.text" to Native { cx, a, pos ->
            try {
                text(a[0] as DataV)
            } catch (e: JsonProblems) {
                Operations.fail(cx, badBody(a, e), pos)
            }
        },
        "HttpResponse.header" to Native { _, a, pos -> library.option(header(list((a[0] as DataV)[1]), string(a[1], pos))) },
        "HttpResponse.orBadStatus" to Native { cx, a, pos ->
            val r = a[0] as DataV
            if (int(r[0], pos) in 200..299) r else Operations.fail(cx, library.data("HttpError", r[3], library.data("BadStatus", r)), pos)
        },
        "HttpError.message" to Native { _, a, _ -> (a[0] as DataV).let { "${it[0]}: ${httpProblem(it[1] as DataV)}" } },
        "Any.toJson" to Native { _, a, pos -> jsons.json(a[0], described(a), pos) },
        "Invalid.message" to Native { _, a, _ -> lines(a[0] as DataV).joinToString("\n") },
        "Problem.message" to Native { _, a, _ -> errorText((a[0] as DataV)[1]) },
        "broken" to Native { cx, a, pos -> Rules.broken(cx, a[0] as String, a[1] as List<*>, { library.data("Broken", it) }, pos) },
        "panic" to Native { _, a, _ -> throw Panic(a[0] as String, null) },
        "describe" to Native { _, a, _ -> Jsons.Description(a[0] as String, a[1] as List<*>, a[2] as List<*>, a.drop(3)) },
        "Json.toText" to Native { _, a, pos -> jsons.text(a[0] as DataV, pos) },
        "entry" to Native { _, a, pos ->
            if (a.size == 2) throw Panic("entry must be called directly", pos)
            EntryV(a[2] as String, a[3] as String, a[0], Operations.limit(a[1]), pos).also { entries[it.name] = it }
        },
    )

    /**
     * Reads the JSON that [of] gives. The arguments after the first are its [JsonShape] and what checks the types with rules in it. If
     * something is wrong, it fails with what [error] makes of that and of the arguments.
     */
    private fun json(error: (Array<Any?>, JsonProblems) -> DataV, of: (Array<Any?>, Pos) -> DataV) =
        reading(error) { a, pos -> jsons.read(of(a, pos), described(a)) }

    private fun reading(error: (Array<Any?>, JsonProblems) -> DataV, of: (Array<Any?>, Pos) -> Jsons.Reading) = Native { cx, a, pos ->
        try {
            val reading = of(a, pos)
            if (reading.isDone) reading.value() else Rules.ask(cx, questions(reading, pos) { error(a, it) }, pos)
        } catch (e: JsonProblems) {
            Operations.fail(cx, error(a, e), pos)
        }
    }

    /** The second of [args] is a [Jsons.Description], or a text with what checks the types with rules in it as the third. */
    private fun described(args: Array<Any?>) = args[1].let { if (it is String && args.size > 2) Jsons.Description(it, args[2] as List<*>) else Jsons.description(it) }

    private fun questions(reading: Jsons.Reading, pos: Pos, error: (JsonProblems) -> DataV) = object : Rules.Questions {
        override fun next() = reading.next()
        override fun check() = reading.check
        override fun fields() = reading.record.fields
        override fun answer(broken: List<*>) = broken.forEach { reading.problem(it) }
        override fun end(cx: Ctx) = try {
            reading.value()
        } catch (e: JsonProblems) {
            Operations.fail(cx, error(e), pos)
        }
    }

    /** The second of [args] says of what, if it is there. */
    private fun invalid(args: Array<Any?>, e: JsonProblems) =
        library.data("Invalid", e.problems.map { (at, error) -> library.data("Problem", at, error) }.toPersistentList(), args.getOrNull(1)?.let { Jsons.description(it).name } ?: "prelude.String")

    private fun lines(invalid: DataV) = list(invalid[0]).map { p -> (p as DataV).let { if (it[0] == "") errorText(it[1]) else "${it[0]}: ${errorText(it[1])}" } }

    // ---- HTTP ----

    private fun limits(l: DataV, pos: Pos): HttpServer.Limits {
        fun count(i: Int, name: String, range: LongRange) =
            int(l[i], pos).also { if (it !in range) throw Panic("$name is from ${range.first} to ${range.last}, but this is $it", pos) }.toInt()
        fun time(i: Int, name: String, least: Long) =
            (l[i] as DurationV).nanos.also { if (it < least) throw Panic("$name is too short", pos) }.coerceAtMost(MAX_TIME)
        return HttpServer.Limits(
            count(0, "maxBody", 0L..1_000_000_000), count(1, "maxHeaders", 100L..1_000_000), count(2, "maxConnections", 1L..1_000_000),
            time(3, "requestTime", 1), time(4, "idleTime", 1), time(5, "stopTime", 0),
        )
    }

    /** The `HttpError` for the response that is the first argument. */
    private fun badBody(args: Array<Any?>, e: JsonProblems) = library.data("HttpError", (args[0] as DataV)[3], library.data("BadBody", invalid(args, e)))

    private fun header(headers: List<Any?>, name: String): String? =
        headers.firstNotNullOfOrNull { h -> (h as TupleV).items.let { (n, value) -> (value as String).takeIf { name.equals(n as String, ignoreCase = true) } } }

    /** The body as text, in the encoding that the server says or else in UTF-8, and without a byte order mark. */
    private fun text(response: DataV): String {
        val encoding = header(list(response[1]), "Content-Type")?.split(';')?.drop(1)?.map { it.trim() }?.firstOrNull { it.startsWith("charset=", ignoreCase = true) }
            ?.substring("charset=".length)?.trim('"', ' ') ?: "UTF-8"
        val charset = try {
            Charset.forName(encoding)
        } catch (_: IllegalArgumentException) {
            throw JsonProblems(listOf("" to library.data("Unreadable", "the body has the unknown encoding $encoding")))
        }
        return try {
            charset.newDecoder().decode((response[2] as BytesV).buffer()).toString().removePrefix("\uFEFF")
        } catch (_: CharacterCodingException) {
            throw JsonProblems(listOf("" to library.data("Unreadable", "the body is no text in $encoding")))
        }
    }

    private fun httpProblem(p: DataV): String = when (p.ctor.name) {
        "BadRequest" -> "this cannot be sent: ${p[0]}"
        "NoConnection" -> "no connection"
        "Interrupted" -> "the connection was lost: ${p[0]}"
        "TookTooLong" -> "it took longer than its timeLimit"
        "BadStatus" -> "the server answered ${(p[0] as DataV)[0]}"
        "BadBody" -> lines(p[0] as DataV).joinToString("; ")
        else -> p[0] as String
    }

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
        val running = live!!
        val signals = EndSignals()
        // For every end of the process, or a node would leave its file behind. What the program does last may still need the cluster.
        val hook = Thread {
            if (signals.isAsked) sayIfItTakesLong()
            val hasEnded = signals.isAsked && running.end()
            cluster?.stop()
            if (hasEnded) lastWords.await(1, TimeUnit.SECONDS)
        }
        Runtime.getRuntime().addShutdownHook(hook)
        try {
            if (cluster == null) {
                root(body, pos)
                return
            }
            val join = {
                cluster.start()
                report("node ${cluster.node().name()} of cluster ${host.cluster.cluster} listens on ${cluster.address()}")
            }
            live!!.run(Nodes.program(cluster.node(), join, Code.body(body, pos)), cluster.node())
        } finally {
            cluster?.stop()
            signals.close()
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
                var tooLarge: ArithmeticException? = null
                val given = try {
                    call.given(args, libraries, option, pos)
                } catch (e: ArithmeticException) {
                    tooLarge = e
                    emptyArray()
                }
                object : Foreign {
                    private val blocks = tooLarge == null && (call.blocks || !QuickJava.isQuickOn(call.kind, args) || libraries != null && !QuickJava.isQuickWithLibraries(call.member, args))
                    override fun blocks() = blocks
                    override fun call() = if (tooLarge != null) throw tooLarge else if (blocks) call.callBlocking(given, option, pos) else call.call(given, option, pos)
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
    override fun http(args: Array<Any?>) = web.send(args[0] as DataV)
    override fun httpRequest(method: String, url: String, headers: List<String>, body: ByteArray): Any =
        library.data("HttpRequest", method, url, headers.chunked(2) { TupleV(arrayOf<Any?>(it[0], it[1])) }.toPersistentList(), BytesV(body), DurationV(30_000_000_000))
    override fun httpAnswer(response: Any) = HttpForms.answer(response as DataV)
    override fun env(name: String): Any = library.option(host.env(name))
    override fun args(): Any = host.args.toPersistentList()

    override fun readLine(): Any {
        val line = ArrayBlockingQueue<List<String?>>(1)
        return host.readLine({ line.add(listOf(it)) }) { line.take().single() }.let(library::option)
    }

    override fun report(actor: String, exit: Exit) = report("actor '$actor' crashed: ${describe(exit)}")
    override fun report(problem: String) = host.err.println(problem)
    override fun describe(exit: Exit) = Natives.describe(exit)

    companion object {
        const val PRELUDE = "prelude.krv"

        /** A hundred years, so that no sum of two times is too large. */
        private const val MAX_TIME = 3_155_760_000_000_000_000L

        /** The operations of the effects `Files` and `Sync`. */
        private val FILES = listOf("fileRead", "fileWrite", "fileList", "fileStat", "folderCreate", "fileDelete", "fileMove", "fileSync")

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
            "handlersHere" to Native { cx, a, _ -> Past.mark(cx, a[0]) },
            "goPast" to Native { cx, a, pos -> Past.run(cx, a[0], a[1], a[2], pos) },
            "race" to Native { cx, a, pos -> Operations.race(cx, a[0], pos) },
            "timeLimit" to Native { cx, a, pos -> Operations.timeLimit(cx, a[0], a[1], pos) },
            "RuntimeStack.run" to Native { cx, a, pos -> Regions.runtime(cx, Code.body(a[1], pos)) },
            "DeterministicRuntime.run" to Native { cx, a, pos -> (a[0] as DeterministicV).let { Regions.deterministic(cx, it.seed, it.maxSteps, Code.body(a[1], pos), pos) } },
            "DeterministicRuntime.cluster" to Native { cx, a, pos ->
                val names = (a[1] as List<*>).map { string(it, pos) }
                (a[0] as DeterministicV).let { Regions.cluster(cx, it.seed, it.maxSteps, names, duration(a[3], pos).nanos, a[2], pos) }
            },
            "ask" to Native(Operations::ask),
            "boot" to Native(Operations::boot),
            "Boot.decide" to Native(Operations::decide),
        )
    }
}

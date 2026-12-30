package korvai

import java.time.Duration
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.function.BiFunction
import korvai.library.KorvaiFailure
import korvai.library.KorvaiPanic
import korvai.rt.Fn
import korvai.rt.Live
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.toPersistentList
import kotlinx.collections.immutable.toPersistentMap

/**
 * How a value of Korvai looks in Java, letter by letter as in [JavaCall]: `J` for a long, `D` for a double, `Z` for a boolean, `S` for a String,
 * `T` for a Duration, `Y` for Bytes, `U` for nothing, `O` for what can be null, `L` for a List, `M` for a Map, and `X`, a class and `,` for an object of it.
 * After the last three come the letters for what is in them, as after `O`.
 */
internal class Shape(private val plan: String) {
    private var at = 0

    private fun next() = plan[at++]
    private fun name() = plan.substring(at, plan.indexOf(',', at)).also { at += it.length + 1 }

    /** What makes a value of Korvai of one of Java. */
    fun fromJava(): (Any) -> Any? = when (val c = next()) {
        'J' -> { v -> v as Long }
        'D' -> { v -> oneZero(v as Double) }
        'Z' -> { v -> v as Boolean }
        'S' -> { v -> v as String }
        'T' -> { v -> DurationV((v as Duration).toNanos()) }
        'Y' -> { v -> BytesV((v as ByteArray).clone()) }
        'X' -> JavaCall.shown(name()).let { type -> { v -> JavaV(v, type) } }
        'L' -> item().let { item -> { v -> (v as List<*>).map(item).toPersistentList() } }
        'M' -> item().let { key -> item().let { value -> { v -> (v as Map<*, *>).entries.associate { key(it.key) to value(it.value) }.toPersistentMap() } } }
        else -> error("no shape '$c'")
    }

    /** The same for one that may be null. */
    fun item(): (Any?) -> Any? = if (plan[at] == 'O') {
        at++
        fromJava().let { some -> { v -> Embedded.natives.option(v?.let(some)) } }
    } else fromJava().let { it -> { v -> it(v ?: throw NullPointerException("null, where the declaration has no Option")) } }

    fun toJava(): (Any?) -> Any? = when (val c = next()) {
        'J', 'D', 'Z', 'S' -> { v -> v }
        'U' -> { _ -> null }
        'T' -> { v -> Duration.ofNanos((v as DurationV).nanos) }
        'Y' -> { v -> (v as BytesV).copy() }
        'X' -> { name(); { v -> (v as JavaV).value } }
        'O' -> toJava().let { some -> { v -> (v as DataV).let { if (it.size == 0) null else some(it[0]) } } }
        'L' -> toJava().let { item -> { v -> (v as PersistentList<*>).mapTo(ArrayList(v.size), item) } }
        'M' -> toJava().let { key -> toJava().let { value -> { v -> (v as PersistentMap<*, *>).entries.associateTo(LinkedHashMap()) { key(it.key) to value(it.value) } } } }
        else -> error("no shape '$c'")
    }
}

/** A program that `korvai build --library` has put into a jar, for the Java program around it. [korvai.library.Library] calls this. */
object Embedded {
    /**
     * Lists the functions that Java can call, one in each line, with tabs in between: the class of its module, its place in what `$exports` of that gives, its name
     * in Java, the file, line and column where it is, and the [Shape]s of its result and its parameters.
     */
    const val EXPORTS = "korvai/app/exports"

    internal lateinit var natives: Natives
        private set

    private class Export(private val name: String, private val fn: Fn, private val pos: Pos, shapes: List<String>) {
        private val result = Shape(shapes[0]).toJava()
        private val params = shapes.drop(1).map { Shape(it).item() }

        fun call(live: Live, args: Array<Any?>): Any? {
            val given = Array(params.size) { i ->
                try {
                    params[i](args[i])
                } catch (e: NullPointerException) {
                    throw NullPointerException("argument ${i + 1} of $name: ${e.message}")
                } catch (e: ArithmeticException) {
                    throw IllegalArgumentException("argument ${i + 1} of $name: the Duration is too long", e)
                } catch (e: ClassCastException) {
                    // As in a List<Long> that has been filled without its type.
                    throw IllegalArgumentException("argument ${i + 1} of $name has something of another type in it: ${e.message}", e)
                }
            }
            return result(translating { live.run(korvai.rt.Code.body(fn, given, pos)) })
        }
    }

    private fun resource(name: String) = Embedded::class.java.getResource("/$name")?.readText()

    /** Starts the program, and gives what calls its functions by name. Its libraries are found through [outside]. */
    @JvmStatic
    fun start(outside: ClassLoader): BiFunction<String, Array<Any?>, Any?> {
        val jdk = Runtime.version()
        check(!losesWakeUps(jdk)) { "Korvai needs JDK 25.0.3 or later, but this is $jdk, which can hang (JDK-8369227)" }
        val classes = resource(Standalone.MODULES)!!.lines().map { Class.forName(it) }
        // Also if it was built without one: a collection that the Java program passes in can compare with code of that, which may call this again.
        natives = nativesFor(classes, Host(), LibraryLoader(emptyList(), outside))
        Standalone.natives = natives
        val live = natives.open()
        try {
            translating { classes.forEach { invoke(it, "\$init", natives) } }
            val exports = exports()
            return BiFunction { name, args -> exports.getValue(name).call(live, args) }
        } catch (e: Throwable) {
            live.shutdown()
            throw e
        }
    }

    private fun exports(): Map<String, Export> {
        val fns = HashMap<String, Array<*>>()
        return resource(EXPORTS)!!.lines().associate { line ->
            val parts = line.split('\t')
            val (module, index, name) = parts
            val all = fns.getOrPut(module) { Class.forName(module).getMethod("\$exports").invoke(null) as Array<*> }
            name to Export(name, all[index.toInt()] as Fn, Pos(parts[3], parts[4].toInt(), parts[5].toInt()), parts.drop(6))
        }
    }

    /** What [block] gives, or the exception that says in Java why there is nothing. */
    private fun <A> translating(block: () -> A): A = try {
        if (Live.isWorker()) elsewhere(block) else block()
    } catch (e: Exit) {
        throw when (e) {
            is Failure -> KorvaiFailure(brief(e.error, limit = 10_000))
            is Panic -> KorvaiPanic(e.text() + e.trace.joinToString("") { "\n  $it" })
            is Unwind, is Killed -> CancellationException("the thread was interrupted")
        }
    }

    /** Java code that this library has called can call it too, and then maybe on a thread that must not wait for the program. */
    private fun <A> elsewhere(block: () -> A): A {
        val task = FutureTask(block)
        val thread = Thread.startVirtualThread(task)
        var interrupted = false
        try {
            while (true) try {
                return task.get()
            } catch (_: InterruptedException) {
                interrupted = true
                thread.interrupt()
            }
        } catch (e: ExecutionException) {
            throw e.cause!!
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}

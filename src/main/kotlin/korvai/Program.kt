package korvai

import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PrintStream
import java.lang.invoke.MethodHandles
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import korvai.rt.Native
import kotlin.system.exitProcess
import sun.misc.Signal

/** Holds the classes of one program, so that every run has its own `val`s and natives. */
internal class ProgramLoader(private val classes: Map<String, ByteArray>) : ClassLoader(Standalone::class.java.classLoader) {
    lateinit var natives: Natives

    override fun findClass(name: String): Class<*> {
        val bytes = classes[name] ?: throw ClassNotFoundException(name)
        return defineClass(name, bytes, 0, bytes.size)
    }
}

/** What `korvai build` makes: the classes of one program, next to this runtime, on the class path. */
object Standalone {
    /** Lists the classes of the modules in the order in which they have to be initialised. */
    const val MODULES = "korvai/app/modules"

    /** Holds the name of the file that the program was built from. */
    const val NAME = "korvai/app/name"

    /** Lists the jars of the libraries, one on each line, as paths from the folder of this one. */
    const val LIBRARIES = "korvai/app/libraries"

    /** Is there if the program reads its arguments. */
    const val ARGS = "korvai/app/args"
    internal lateinit var natives: Natives

    /** An executable has them in it. */
    private fun libraries(): LibraryLoader? {
        val paths = if (isNative) return null else Standalone::class.java.getResource("/$LIBRARIES")?.readText()?.lines() ?: return null
        val jar = File(Standalone::class.java.protectionDomain.codeSource.location.toURI())
        val jars = paths.map { File(jar.absoluteFile.parentFile, it) }
        jars.firstOrNull { !it.isFile }?.let { throw Panic("there is no $it, which ${jar.name} needs", null) }
        return LibraryLoader(jars)
    }

    @JvmStatic
    fun main(args: Array<String>) {
        // For containers, which have the jar but not the korvai command.
        val asksStatus = args.take(2) == listOf("cluster", "status")
        StandardOutput.install()
        fixOutput(always = asksStatus && "--json" in args)
        requireJdk()
        if (asksStatus) {
            var well = false
            exitCode { well = ClusterStatus.main(args.drop(2)) }
            end(if (well) 0 else 1)
        }
        fun resource(name: String) = Standalone::class.java.getResource("/$name")!!.readText()
        end(
            exitCode {
                val cluster = ClusterOptions()
                var i = 0
                while (i < args.size && cluster.take(args[i], args.getOrNull(i + 1))) i += 2
                if (args.getOrNull(i) == "--") i++
                val given = arguments(args.drop(i), Standalone::class.java.getResource("/$ARGS") != null)
                run(resource(MODULES).lines().map { Class.forName(it) }, Host(cluster = cluster.config(resource(NAME)), args = given))
            },
        )
    }

    private fun run(classes: List<Class<*>>, host: Host) {
        natives = nativesFor(classes, host, libraries())
        natives.running {
            classes.forEach { invoke(it, "\$init", natives) }
            invoke(classes.last(), "\$main", natives)
        }
    }
}

/**
 * Makes the output UTF-8, as sources are, if it would be ASCII otherwise: that is what the JVM takes when no locale is
 * set, as in many containers, and it would print a question mark for anything else. JSON is [always] UTF-8.
 */
internal fun fixOutput(always: Boolean = false) {
    fun fixed(s: PrintStream) = if (always || s.charset() == Charsets.US_ASCII) PrintStream(s, false, Charsets.UTF_8) else s
    System.setOut(fixed(System.out))
    System.setErr(fixed(System.err))
}

/**
 * In JDK 25 before 25.0.3, a virtual thread that parks after a timed park can miss its wake-up for good, and hang the
 * runtime: https://bugs.openjdk.org/browse/JDK-8369227. An executable has the version of the GraalVM that made it.
 */
internal fun losesWakeUps(jdk: Runtime.Version) = jdk.feature() == 25 && jdk.interim() == 0 && jdk.update() < 3

/** Ends the process if the JDK is one that Korvai can hang on. */
internal fun requireJdk() {
    val jdk = Runtime.version()
    if (!losesWakeUps(jdk)) return
    System.err.println("korvai: needs JDK 25.0.3 or later, but this is $jdk, which can hang (JDK-8369227)")
    exitProcess(2)
}

/** What a program gets of the [args] that it was started with. If it never [reads] them, they are a mistake that nobody would notice. */
internal fun arguments(args: List<String>, reads: Boolean, help: String = ""): List<String> =
    if (reads || args.isEmpty()) args else throw Panic("this program takes no arguments, but got ${args.joinToString(" ")}$help", null)

/** Runs [program] and prints why it failed, if it did. Gives the code for the process to end with. */
fun exitCode(program: () -> Unit): Int {
    val code = try {
        program()
        0
    } catch (_: Unwind) {
        // The process is asked to end, and gets the code of that.
        1
    } catch (e: Exit) {
        // What it has printed comes before why it ends.
        System.out.flush()
        val asked = ((e as? Failure)?.error as? DataV)?.takeIf { it.ctor.type == "prelude.Exit" }
        val message = if (asked != null) asked[0] as String else "korvai: ${Natives.describe(e)}"
        if (message != "") System.err.println(message)
        val asks = if (asked != null) asked[1] as Long else 1
        // `exit` has looked at it, but a program can make an `Exit` itself. A shell would see 256 as 0, so as if all went well.
        if (asks in 0..255) asks.toInt() else 1.also { System.err.println("korvai: an exit code is from 0 to 255, but this is $asks") }
    }
    return code
}

/** Whether why the program has ended is printed, if there is anything to say. */
internal val lastWords = CountDownLatch(1)

/**
 * Notices when somebody asks the process to end, until this is closed. The program can also end it by itself, such as when nobody reads
 * its output, and then has nothing to wait for. Whoever asks twice does not want to wait either.
 */
internal class EndSignals : AutoCloseable {
    private var at = 0L

    /** Set before the process begins to end. */
    @Volatile var isAsked = false
        private set

    private val before = listOf("HUP", "INT", "TERM").mapNotNull { name ->
        try {
            Signal(name).let { it to Signal.handle(it, ::come) }
        } catch (_: IllegalArgumentException) {
            null   // this system does not have it, or the JVM was told to leave it alone
        }
    }

    /** On a thread of its own. */
    private fun come(s: Signal) {
        val isFirst = synchronized(this) { !isAsked.also { if (!it) { at = System.nanoTime(); isAsked = true } } }
        if (isFirst) exitProcess(128 + s.number)
        // Some programs that start others pass on a Ctrl-C that the terminal has sent to all of them.
        if (System.nanoTime() - at > 500_000_000) Runtime.getRuntime().halt(128 + s.number)
    }

    override fun close() { if (!isAsked) before.forEach { (s, b) -> Signal.handle(s, b) } }
}

/** A program that only computes does not see that it is cancelled, and somebody at a terminal would think that it hangs. */
internal fun sayIfItTakesLong() {
    if (System.console()?.isTerminal == true) Thread.ofVirtual().start {
        Thread.sleep(1_000)
        System.err.println("korvai: waiting for the program to end; Ctrl-C ends it at once")
    }
}

/** Ends the process with [code], but not as if all went well if some of the output is lost. */
internal fun end(code: Int): Nothing {
    System.out.flush()
    lastWords.countDown()
    exitProcess(if (code == 0 && StandardOutput.failed) 1 else code)
}

/**
 * The standard output of the process, which says so when nobody gets it. A [PrintStream] keeps that to itself, so a program would go
 * on for ever after `| head` has seen enough, and one whose disk is full would seem to have done all that it should.
 */
internal object StandardOutput : OutputStream() {
    private val out = FileOutputStream(FileDescriptor.out)

    /** What was to be written is lost. */
    @Volatile var failed = false
        private set

    fun install() = System.setOut(PrintStream(this, false, System.out.charset()))

    override fun write(b: Int) = write(byteArrayOf(b.toByte()))
    override fun write(b: ByteArray, off: Int, len: Int) = try {
        out.write(b, off, len)
    } catch (e: IOException) {
        // As for any other program, which gets the signal SIGPIPE for it. No `finally` block runs, as with that.
        if (isPipe()) exitProcess(128 + 13)
        // A service should survive this. It may well get room again.
        if (!failed) System.err.println("korvai: cannot write the output: ${e.message}")
        failed = true
    }

    /** A pipe or a socket, which only fails if nobody reads it any more. The message of the error is in the language of the system. */
    private fun isPipe() = try {
        (Files.getAttribute(Path.of("/dev/stdout"), "unix:mode") as Int and 0xf000).let { it == 0x1000 || it == 0xc000 }
    } catch (_: Exception) {
        false
    }
}

/** [modules] starts with the prelude. */
internal fun nativesFor(modules: List<Class<*>>, host: Host, libraries: LibraryLoader? = null): Natives {
    val ctors = modules.map { m -> (m.getMethod("\$constructors").invoke(null) as Array<*>).map { it as Ctor } }
    return Natives(ctors.first(), ctors.flatten(), host, libraries)
}

/** Calls a method that every compiled module has: `$init` evaluates its `val`s, and `$main` runs its main function. */
internal fun invoke(module: Class<*>, method: String, natives: Natives) = try {
    module.getMethod(method, Natives::class.java).invoke(null, natives)
} catch (e: InvocationTargetException) {
    throw e.targetException
}

// ---- What compiled code links to ----

@Suppress("UNUSED_PARAMETER")
fun pos(lookup: MethodHandles.Lookup, name: String, type: Class<*>, file: String, line: Int, col: Int) = Pos(file, line, col)

private fun nativesOf(lookup: MethodHandles.Lookup) = (lookup.lookupClass().classLoader as? ProgramLoader)?.natives ?: Standalone.natives

/** The extern function that [name] stands for, with `-` for the dot that a constant's name cannot have. */
@Suppress("UNUSED_PARAMETER")
fun native(lookup: MethodHandles.Lookup, name: String, type: Class<*>): Native = nativesOf(lookup).extern(name.replace('-', '.'))

/** What calls the Java method that [call] describes. */
@Suppress("UNUSED_PARAMETER")
fun java(lookup: MethodHandles.Lookup, name: String, type: Class<*>, call: String): Native = nativesOf(lookup).java(JavaCall(call))

/** A top-level `val`, which is null until it is evaluated. */
fun defined(v: Any?, name: String, pos: Pos): Any = v ?: throw Panic("'$name' is used before it is defined", pos)
fun actorName(name: Any?, type: String): Any = ActorNameV(name as String, type)

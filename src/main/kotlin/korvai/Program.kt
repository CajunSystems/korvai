package korvai

import java.lang.invoke.MethodHandles
import java.lang.reflect.InvocationTargetException
import kotlin.system.exitProcess

/** A loaded program, ready to run. */
interface Program {
    fun runMain()
    fun runTest(t: TestDecl)
}

/** Holds the classes of one program, so that every run has its own `val`s and natives. */
private class ProgramLoader(private val classes: Map<String, ByteArray>) : ClassLoader(Program::class.java.classLoader) {
    lateinit var natives: Natives

    override fun findClass(name: String): Class<*> {
        val bytes = classes[name] ?: throw ClassNotFoundException(name)
        return defineClass(name, bytes, 0, bytes.size)
    }
}

/** A program compiled to JVM bytecode. */
class Compiled(private val main: Module, prelude: Module, host: Host) : Program {
    private val entry: Class<*>
    private val natives: Natives
    private val tests: Array<*>

    init {
        val modules = inOrder(main, prelude).map { it.compiled }
        val loader = ProgramLoader(modules.associate { it.className to it.bytes })
        val classes = modules.map { Class.forName(it.className, true, loader) }
        natives = nativesFor(classes, host)
        loader.natives = natives
        classes.forEach { invoke(it, "\$init", natives) }
        entry = classes.last()
        tests = entry.getMethod("\$tests").invoke(null) as Array<*>
    }

    override fun runMain() {
        if ("main" !in main.values) throw Panic("there is no 'main' function", null)
        invoke(entry, "\$main", natives)
    }

    override fun runTest(t: TestDecl) {
        natives.root(tests[main.tests.indexOf(t)] as Fn, t.pos)
    }
}

/** [main] and all that it imports, each after what it imports itself; the [prelude] is first and [main] last. */
fun inOrder(main: Module, prelude: Module): List<Module> {
    val modules = LinkedHashSet<Module>()
    fun add(m: Module) {
        if (m in modules) return
        m.imports.forEach { add(it.second) }
        modules += m
    }
    add(prelude)
    add(main)
    return modules.toList()
}

/** What `korvai build` makes: the classes of one program, next to this runtime, on the class path. */
object Standalone {
    /** Lists the classes of the modules in the order in which they have to be initialised. */
    const val MODULES = "korvai/app/modules"

    /** Holds the name of the file that the program was built from. */
    const val NAME = "korvai/app/name"
    internal lateinit var natives: Natives

    @JvmStatic
    fun main(args: Array<String>) {
        // For containers, which have the jar but not the korvai command.
        if (args.take(2) == listOf("cluster", "status")) {
            var well = false
            reportingExit { well = ClusterStatus.main(args.drop(2)) }
            exitProcess(if (well) 0 else 1)
        }
        fun resource(name: String) = Standalone::class.java.getResource("/$name")!!.readText()
        exitProcess(
            if (reportingExit {
                    val cluster = ClusterOptions()
                    for (i in args.indices step 2) if (!cluster.take(args[i], args.getOrNull(i + 1))) throw Panic("unknown option ${args[i]}", null)
                    run(resource(MODULES).lines().map { Class.forName(it) }, Host(cluster = cluster.config(resource(NAME))))
                }
            ) 0 else 1,
        )
    }

    private fun run(classes: List<Class<*>>, host: Host) {
        natives = nativesFor(classes, host)
        classes.forEach { invoke(it, "\$init", natives) }
        invoke(classes.last(), "\$main", natives)
    }
}

/** Runs [program] and prints why it failed, if it did. */
fun reportingExit(program: () -> Unit): Boolean {
    val ok = try {
        program()
        true
    } catch (e: Exit) {
        System.err.println("korvai: ${Natives.describe(e)}")
        false
    }
    System.out.flush()
    return ok
}

/** [modules] starts with the prelude. */
private fun nativesFor(modules: List<Class<*>>, host: Host): Natives {
    val ctors = modules.map { m -> (m.getMethod("\$constructors").invoke(null) as Array<*>).map { it as Ctor } }
    return Natives(ctors.first(), ctors.flatten(), modules.first().getField("op\$Fail\$fail").get(null) as Op, host)
}

/** Calls a method that every compiled module has: `$init` evaluates its `val`s, and `$main` runs its main function. */
private fun invoke(module: Class<*>, method: String, natives: Natives) = try {
    module.getMethod(method, Natives::class.java).invoke(null, natives)
} catch (e: InvocationTargetException) {
    throw e.targetException
}

// ---- What compiled code links to ----

@Suppress("UNUSED_PARAMETER")
fun pos(lookup: MethodHandles.Lookup, name: String, type: Class<*>, file: String, line: Int, col: Int) = Pos(file, line, col)

/** The extern function that [name] stands for, with `-` for the dot that a constant's name cannot have. */
@Suppress("UNUSED_PARAMETER")
fun native(lookup: MethodHandles.Lookup, name: String, type: Class<*>): Native =
    ((lookup.lookupClass().classLoader as? ProgramLoader)?.natives ?: Standalone.natives).extern(name.replace('-', '.'))

/** A top-level `val`, which is null until it is evaluated. */
fun defined(v: Any?, name: String, pos: Pos): Any = v ?: throw Panic("'$name' is used before it is defined", pos)
fun actorName(name: Any?, type: String): Any = ActorNameV(name as String, type)

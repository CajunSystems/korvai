package korvai

import korvai.rt.Fn

/** A loaded program, ready to run. */
interface Program {
    fun runMain()
    fun runTest(t: TestDecl)
}

/** A program compiled to JVM bytecode. */
class Compiled(private val main: Module, prelude: Module, host: Host) : Program {
    private val entry: Class<*>
    private val natives: Natives
    private val tests: Array<*>

    init {
        val modules = inOrder(main, prelude).map { it.compiled }
        val loader = ProgramLoader(modules.flatMap { it.classes.entries }.associate { it.toPair() })
        val classes = modules.map { Class.forName(it.className, true, loader) }
        natives = nativesFor(classes, host, main.libraries.loader)
        loader.natives = natives
        natives.running { classes.forEach { invoke(it, "\$init", natives) } }
        entry = classes.last()
        tests = entry.getMethod("\$tests").invoke(null) as Array<*>
    }

    override fun runMain() {
        if ("main" !in main.values) throw Panic("there is no 'main' function", null)
        natives.running { invoke(entry, "\$main", natives) }
    }

    override fun runTest(t: TestDecl) {
        natives.running { natives.root(tests[main.tests.indexOf(t)] as Fn, t.pos) }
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

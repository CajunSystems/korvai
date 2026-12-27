package weft

import java.io.File
import kotlin.system.exitProcess

class CompileErrors(val errors: List<WeftError>) : Exception(errors.joinToString("\n") { it.message!! })

object Weft {
    private fun load(file: String, source: String, parent: Module?): Module {
        val module = try {
            Module(Parser(Lexer(file, source).lex()).program(), parent)
        } catch (e: WeftError) {
            throw CompileErrors(listOf(e))
        }
        val errors = Resolver(module, Natives.NAMES).resolve()
        if (errors.isNotEmpty()) throw CompileErrors(errors)
        return module
    }

    val prelude: Module by lazy {
        val source = Weft::class.java.getResource("/weft/prelude.weft")!!.readText()
        load("prelude.weft", source, null)
    }

    /** Parses [source] and resolves its names, or throws [CompileErrors]. */
    fun load(file: String, source: String): Module = load(file, source, prelude)

    fun interpreter(module: Module, host: Host = Host()) = Interpreter(prelude, host).also { it.initVals(module) }
}

private const val USAGE = """usage: weft <command> <file>

  run <file>     run the file's main function
  test <file>    run the file's test blocks
  check <file>   parse the file and resolve its names (no type checking yet)"""

private fun printErrors(errors: List<WeftError>, source: String) {
    val lines = source.lines()
    for (e in errors) {
        System.err.println(e.message)
        val line = lines.getOrNull(e.pos.line - 1) ?: continue
        val n = e.pos.line.toString()
        val indent = line.take(e.pos.col - 1).map { if (it == '\t') '\t' else ' ' }.joinToString("")
        System.err.println(" $n | $line\n ${" ".repeat(n.length)} | $indent^")
    }
}

private fun runTests(module: Module): Boolean {
    val interp = Weft.interpreter(module)
    var failed = 0
    for (t in module.tests) try {
        interp.runTest(t)
        println("ok    ${t.name}")
    } catch (e: Exit) {
        failed++
        println("FAIL  ${t.name}\n      ${Natives.describe(e)}")
    }
    println("${module.tests.size - failed} passed, $failed failed")
    return failed == 0
}

fun main(args: Array<String>) {
    if (args.size != 2 || args[0] !in setOf("run", "test", "check")) {
        System.err.println(USAGE)
        exitProcess(2)
    }
    val file = File(args[1])
    if (!file.isFile) {
        System.err.println("weft: no such file: ${args[1]}")
        exitProcess(2)
    }
    val source = file.readText()
    val ok = try {
        val module = Weft.load(args[1], source)
        when (args[0]) {
            "run" -> true.also { Weft.interpreter(module).runMain(module) }
            "test" -> runTests(module)
            else -> true
        }
    } catch (e: CompileErrors) {
        printErrors(e.errors, source)
        false
    } catch (e: Exit) {
        System.err.println("weft: ${Natives.describe(e)}")
        false
    }
    System.out.flush()
    exitProcess(if (ok) 0 else 1)
}

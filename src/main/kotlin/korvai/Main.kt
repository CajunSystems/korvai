package korvai

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.system.exitProcess

/** Finds the source of a module from its path, or null if there is none. */
typealias Sources = (List<String>) -> Pair<String, String>?

class CompileErrors(val errors: List<KorvaiError>) : Exception(errors.joinToString("\n") { it.message!! })

object Korvai {
    /** Has checked the prelude, and nothing else. */
    private val base = Checker()

    /** One for a program. This process can load any number of them, so nothing that lives on may refer to it. */
    private fun checker(trace: Trace? = null): Checker {
        prelude // whose types it starts with
        return Checker(base, trace)
    }

    private fun load(checker: Checker, name: String, file: String, source: String, parent: Module?, deny: Set<String> = emptySet(), libraries: Libraries = Libraries.NONE, import: (Import) -> Module): Module {
        val module = try {
            val parser = Parser(Lexer(file, source).lex())
            val imports = parser.imports()
            val decls = parser.program()
            Module(name, decls, parent, imports.map { it to import(it) }, libraries)
        } catch (e: KorvaiError) {
            throw CompileErrors(listOf(e))
        }
        val errors = Resolver(module).resolve()
        if (errors.isNotEmpty()) throw CompileErrors(errors)
        val typeErrors = checker.check(module, deny).ifEmpty { if (parent == null) emptyList() else Constants.check(module, parent) }
        if (name.isEmpty()) checker.trace?.main = module
        // If a `var` gets to another fiber too, that is the better error.
        if (name.isEmpty() && typeErrors.all { it.mutation }) module.unsaid = typeErrors
        else if (typeErrors.isNotEmpty()) throw CompileErrors(typeErrors)
        return module
    }

    val prelude: Module by lazy {
        val source = Korvai::class.java.getResource("/korvai/prelude.krv")!!.readText()
        load(base, "prelude", Natives.PRELUDE, source, null) { throw KorvaiError(it.pos, "the prelude cannot import") }
    }

    /** Parses and checks [source] and what it imports, or throws [CompileErrors]. For [deny], see [Checker.check]. */
    fun load(file: String, source: String, deny: Set<String> = emptySet(), libraries: Libraries = Libraries.NONE, sources: Sources = { null }): Module =
        load(checker(), file, source, deny, libraries, sources)

    private fun load(checker: Checker, file: String, source: String, deny: Set<String>, libraries: Libraries, sources: Sources): Module =
        loadTyped(checker, file, source, deny, libraries, sources).also {
            val shared = sharing(checker, it).check()
            if (it.unsaid.isNotEmpty()) throw CompileErrors(shared.ifEmpty { it.unsaid })
            val errors = (shared + Lifetimes(inOrder(it, prelude)).check() + errors(checker, it))
                .sortedWith(compareBy({ e -> e.pos.file }, { e -> e.pos.line }, { e -> e.pos.col }))
            if (errors.isNotEmpty()) throw CompileErrors(errors)
        }

    /**
     * What is wrong with the errors that a `RuleError` can be, which are only known now that all modules are: a `match` without a
     * case for one, or a question for a type that nothing gives. Without a `main`, somebody else may give that.
     */
    private fun errors(checker: Checker, main: Module): List<KorvaiError> {
        val modules = inOrder(main, prelude)
        val given = LinkedHashMap<TypeDecl, String>()
        for (m in modules) m.given.forEach(given::putIfAbsent)
        // Every program can get these from JSON or from another node. They come last, so that a type of the program is missed first.
        val own = prelude.types.getValue("BuiltinError")
        given.remove(own)
        given[own] = "which Korvai gives itself"
        for (d in given.keys) d.ctors.forEach { it.tag.isError = true }
        // Those of a record are known, and for `Any` they are those of all of the program.
        val cover = Exhaustive({ p -> checker.errorsOf(p.of!!) ?: given.keys.toList() })
        val never = modules.flatMap { it.cases }.mapNotNull { p ->
            checker.errorsOf(p.of!!)?.takeIf { p.decl !in it && Exhaustive.Other !in it }?.let { KorvaiError(p.pos, "${TypePrinter().show(p.of!!)} never gives ${p.decl.name} as an error, so this case can never match", "take this case out") }
        }
        val missing = modules.flatMap { it.matches }.mapNotNull { (pos, patterns) ->
            cover.missing(patterns)?.let { w ->
                // Two modules can have a type of the same name, so it also has to be one that is not covered.
                val d = given.keys.firstOrNull { Regex("_: ${it.name}(?!\\w)").containsMatchIn(w) && Exhaustive({ _ -> listOf(it) }).missing(patterns) != null }
                val what = w.removePrefix("_: ")
                if (d == null && what == "_") return@let KorvaiError(pos, "match does not cover the errors of what a type parameter stands for", "end with _")
                KorvaiError(pos, "match does not cover $what" + if (d == null) "" else ", ${given[d]}", ("make ${d?.name} pub, and ".takeIf { d != null && !d.isPub && d.pos.file != pos.file } ?: "") + "add a case for ${if (what == w) w else "x: $what"}, or end with _")
            }
        }
        val asked = modules.flatMap { it.asked }.mapNotNull { a ->
            val known = checker.errorsOf(a.of)
            if (known != null && Exhaustive.Other !in known) KorvaiError(a.pos, "${TypePrinter().show(a.of)} never gives ${a.error.name} as an error, so ${a.method} never finds one", "ask for one of ${known.joinToString { (it as TypeDecl).name }}").takeIf { a.error !in known }
            else KorvaiError(a.pos, "nothing in the program gives ${a.error.name} as an error, so ${a.method} never finds one", "ask for the type that comes after `else`").takeIf { "main" in main.values && a.error !in given }
        }
        return missing + never + asked
    }

    private fun sharing(checker: Checker, main: Module) = Sharing(inOrder(main, prelude), checker::fields)

    /** Does not look at who shares a `var` yet, and leaves the errors in [Module.unsaid]. */
    private fun loadTyped(checker: Checker, file: String, source: String, deny: Set<String>, libraries: Libraries, sources: Sources): Module {
        val loaded = HashMap<List<String>, Module>()
        val loading = ArrayList<List<String>>()
        fun import(i: Import): Module {
            loaded[i.path]?.let { return it }
            val name = i.path.joinToString(".")
            // Its names are visible everywhere, so nobody imports it, and a second one would replace it.
            if (name == "prelude") throw KorvaiError(i.pos, "a module cannot be called prelude, which is Korvai's own", "rename the file")
            if (i.path in loading) throw KorvaiError(i.pos, "$name imports itself, directly or through other modules")
            val (path, text) = sources(i.path) ?: throw KorvaiError(i.pos, "there is no module $name (looked for ${i.path.joinToString("/")}.krv)")
            loading += i.path
            return load(checker, name, path, text, prelude, deny, libraries, ::import).also {
                loading -= i.path
                loaded[i.path] = it
            }
        }
        return load(checker, "", file, source, prelude, deny, libraries, ::import)
    }

    /** How the variables called [name] get to other fibers, which is an error. Throws [CompileErrors] if there are others. */
    fun whyVar(file: String, source: String, name: String, libraries: Libraries = Libraries.NONE, sources: Sources = { null }): List<String> {
        val checker = checker()
        val sharing = sharing(checker, loadTyped(checker, file, source, emptySet(), libraries, sources))
        sharing.check()
        return sharing.why(name) ?: throw Panic("the program has no var named $name", null)
    }

    /**
     * Where the program in [source] performs [effect], in `main` and the like or in the function [from]. This also works if
     * it has errors in its types, since those can be what the question is about. For more, see [Why].
     */
    fun why(file: String, source: String, effect: String, from: String? = null, libraries: Libraries = Libraries.NONE, sources: Sources = { null }): List<String> {
        val trace = Trace()
        var broken = false
        val main = try {
            load(checker(trace), file, source, emptySet(), libraries, sources)
        } catch (e: CompileErrors) {
            broken = true
            trace.main ?: throw e
        }
        val effects = inOrder(main, prelude).flatMap { it.effects.values }.filter { it.name == effect }.distinct()
        if (effects.isEmpty()) throw Panic("neither the program nor the prelude has an effect named $effect", null)
        return effects.flatMap { Why(trace, main, prelude, it).explain(from) } +
            if (broken) listOf("the program has errors, so this can be incomplete; korvai check shows them") else emptyList()
    }

    /** Gets [module] ready to run, with its top-level `val`s evaluated. Only a JVM can run bytecode that is new. */
    fun program(module: Module, host: Host = Host(), interpret: Boolean = isNative): Program =
        if (interpret) Interpreter(module, prelude, host) else Compiled(module, prelude, host)
}

private const val USAGE = """usage: korvai <command> <file>

  run <file> [args]       run the file's main function; what comes after the file is for the program
  run --node <n> <file>   the same, as node <n> of a cluster with the other nodes that run this file
  test <file>             run the file's test and property blocks
  test --seed <n> <file>  the same, but every forAllSeeds tries only seed n
  run --interpret <file>  the same for run and test, without compiling to bytecode
  build <file>            compile the file to a jar in the current folder, for java -jar
  build -o <out> <file>   the same, naming what to make
  build --native <file>   compile the file to an executable that needs no Java; needs GraalVM to build it
  build --library <file>  compile the file to a jar with classes that Java programs can call
  build --library --package <name> <file>  the same, naming the package of these classes
  check <file>            check names, types and effects
  check --json <file>     the same, printing the errors as JSON
  check --deny <Effect> <file>  the same, but the program must not have that effect; can be given several times
  why <Effect> <file>     show where the program performs an effect, call by call
  why --in <fun> <Effect> <file>  the same for one function of the file
  why <var> <file>        show how a var gets to another fiber, call by call
  fmt <file>...           put the files in the standard layout
  fmt --check <file>...   only list the files that are not in it
  agents                  put the guide for AI agents into AGENTS.md and CLAUDE.md of the current folder
  agents --check          only list those of the two that do not have the guide of this korvai
  agents --print          print the guide
  cluster status          show the nodes on this machine and those they are connected to; or, with --join or
                          --discover, those found that way
  cluster status --json   the same as JSON

to call Java libraries, with run, test, build, check and why:
  --class-path <jars>     the jars, separated like the class path of java; dir/* means all in a folder

for clusters, with run before the file, and with jars before the arguments, where -- ends them:
  --node <name>           what to call this node
  --join <host[:port]>    a node on another machine to find the cluster by; can be given several times
  --discover dns:<name[:port]>  find nodes at the addresses that a DNS name stands for, all at that port
  --listen <host[:port]>  where other machines can join; port 7410 if not given
  --cluster <name>        which cluster to be in, if not that of the file's name
Nodes on several machines need the same KORVAI_SECRET in the environment, or the same ~/.korvai/secret."""

private class Options(val command: String, val file: String, val json: Boolean, val deny: Set<String>, val why: String?, val from: String?, val seed: Long?, val interpret: Boolean, val out: String?, val native: Boolean, val library: Boolean, val pack: String?, val cluster: ClusterOptions, val libraries: Libraries, val args: List<String>)

private fun options(args: Array<String>): Options? {
    val command = args.firstOrNull()?.takeIf { it in setOf("run", "test", "build", "check", "why") } ?: return null
    var json = false
    val deny = LinkedHashSet<String>()
    var from: String? = null
    var interpret = isNative
    var out: String? = null
    var native = false
    var library = false
    var pack: String? = null
    var seed: Long? = null
    val cluster = ClusterOptions()
    val classPath = ArrayList<String>()
    val files = ArrayList<String>()
    var i = 1
    // What comes after the file belongs to the program that runs, also what looks like an option of this one.
    while (i < args.size && !(command == "run" && files.isNotEmpty())) {
        when {
            args[i] == "--json" && command == "check" -> json = true
            args[i] == "--deny" && command == "check" -> deny += args.getOrNull(++i)?.takeIf { !it.startsWith("-") } ?: return null
            args[i] == "--in" && command == "why" -> from = args.getOrNull(++i) ?: return null
            args[i] == "--interpret" && command in setOf("run", "test") -> interpret = true
            args[i] == "-o" && command == "build" -> out = args.getOrNull(++i) ?: return null
            args[i] == "--class-path" -> classPath += args.getOrNull(++i) ?: return null
            args[i] == "--native" && command == "build" -> native = true
            args[i] == "--library" && command == "build" -> library = true
            args[i] == "--package" && command == "build" -> pack = args.getOrNull(++i) ?: return null
            args[i] == "--seed" && command == "test" -> seed = args.getOrNull(++i)?.toLongOrNull() ?: return null
            command == "run" && cluster.take(args[i], args.getOrNull(i + 1)) -> i++
            args[i].startsWith("-") -> return null
            else -> files += args[i]
        }
        i++
    }
    if (library && native || pack != null && !library) return null
    val why = if (command == "why") files.removeFirstOrNull()?.ifEmpty { return null } else null
    if (from != null && why?.first()?.isUpperCase() == false) return null
    return files.singleOrNull()?.let { Options(command, it, json, deny, why, from, seed, interpret, out, native, library, pack, cluster, Libraries.of(classPath), args.drop(i)) }
}

private fun printErrors(errors: List<KorvaiError>) {
    for (e in errors) {
        System.err.println(e.message)
        val line = File(e.pos.file).takeIf { it.isFile }?.readLines()?.getOrNull(e.pos.line - 1) ?: continue
        val n = e.pos.line.toString()
        val indent = line.take(e.pos.col - 1).map { if (it == '\t') '\t' else ' ' }.joinToString("")
        System.err.println(" $n | $line\n ${" ".repeat(n.length)} | $indent^")
        e.fix?.let { System.err.println(" ${" ".repeat(n.length)} = fix: $it") }
    }
}

private fun printJson(errors: List<KorvaiError>) = println(
    errors.joinToString(",\n  ", "[", "]") { e ->
        "{\"file\": ${json(e.pos.file)}, \"line\": ${e.pos.line}, \"column\": ${e.pos.col}, " +
            "\"message\": ${json(e.msg)}, \"fix\": ${e.fix?.let(::json)}}"
    },
)

private fun runTests(module: Module, options: Options): Boolean {
    val program = Korvai.program(module, Host(seed = options.seed), options.interpret)
    var failed = 0
    for (t in module.tests) try {
        program.runTest(t)
        println("ok    ${t.name}")
    } catch (e: Exit) {
        failed++
        println("FAIL  ${t.name}\n      ${Natives.describe(e).replace("\n", "\n      ")}")
    }
    println("${module.tests.size - failed} passed, $failed failed")
    return failed == 0
}

/** Why a program cannot be built to [out], as far as that can be told before the long wait. */
internal fun unwritable(sources: List<File>, out: File): String? = when {
    // Such as the folder of the program's modules.
    out.isDirectory -> "it is a folder"
    out.exists() && sources.any { Files.isSameFile(it.toPath(), out.toPath()) } -> "it is one of the files that the program is made from"
    else -> null
}

private fun build(module: Module, options: Options, sources: List<File>): Boolean {
    if (!options.library && "main" !in module.values) {
        System.err.println("korvai: ${options.file} has no 'main' function to run")
        return false
    }
    val name = File(options.file).nameWithoutExtension
    val extension = if (!options.native) ".jar" else if (File.separatorChar == '\\') ".exe" else ""
    val out = File(options.out ?: (name + extension))
    unwritable(sources, out)?.let {
        System.err.println("korvai: cannot write $out: $it; name another file with -o")
        return false
    }
    return try {
        if (options.library) return library(module, options, name, out)
        val problem = if (options.native) buildNative(module, Korvai.prelude, out, name) else null.also { buildJar(module, Korvai.prelude, out, name) }
        if (problem == null) println("built $out" + if (options.native || options.libraries.jars.isEmpty()) "" else " and ${librariesFolder(out)}, which it needs next to it") else System.err.println("korvai: $problem")
        problem == null
    } catch (e: IOException) {
        System.err.println("korvai: cannot write $out: ${e.message}")
        false
    }
}

private fun library(module: Module, options: Options, name: String, out: File): Boolean {
    val api = try {
        JavaApi(module, Korvai.prelude, name, options.pack)
    } catch (e: NoLibrary) {
        System.err.println("korvai: ${e.message}")
        return false
    }
    for ((d, why) in api.missing) System.err.println("korvai: ${d.pos}: Java cannot call '${d.name}': $why")
    if (api.names.isEmpty()) {
        System.err.println("korvai: ${options.file} has no pub function that Java can call")
        return false
    }
    buildLibrary(module, Korvai.prelude, out, api)
    println("built $out" + if (options.libraries.jars.isEmpty()) "" else " and ${librariesFolder(out)}, which it needs next to it")
    for ((c, methods) in api.names) println("  $c: ${methods.joinToString(", ")}")
    return true
}

/** Lays out files, or with `--check` only lists those that would change. Gives the exit code. */
private fun fmt(args: List<String>): Int {
    val checking = "--check" in args
    val files = args.filter { it != "--check" }
    if (files.isEmpty() || files.any { it.startsWith("-") }) {
        System.err.println(USAGE)
        return 2
    }
    files.firstOrNull { !File(it).isFile }?.let {
        System.err.println("korvai: no such file: $it")
        return 2
    }
    var ok = true
    for (name in files) {
        val source: String
        val laid = try {
            source = readStrictly(File(name))
            Format.format(name, source)
        } catch (e: CharacterCodingException) {
            System.err.println("korvai: $name is not in UTF-8, and is left as it was")
            ok = false
            continue
        } catch (e: IOException) {
            System.err.println("korvai: cannot read $name: ${e.message}")
            ok = false
            continue
        } catch (e: KorvaiError) {
            printErrors(listOf(e))
            ok = false
            continue
        } catch (e: Panic) {
            System.err.println("korvai: ${e.msg}")
            ok = false
            continue
        }
        if (laid == source) continue
        if (checking) ok = false else try {
            replace(File(name), laid)
        } catch (e: IOException) {
            System.err.println("korvai: cannot write $name, which is left as it was: ${e.message ?: e}")
            ok = false
            continue
        }
        println(name)
    }
    return if (ok) 0 else 1
}

/** Decodes [f] as UTF-8. Anything else in it is an error, where `readText` would put other characters in its place. */
internal fun readStrictly(f: File): String = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(f.readBytes())).toString()

/** Gives [f] another content in one step: if anything goes wrong, it still has all of the old one. */
internal fun replace(f: File, text: String) {
    val target = f.toPath().toRealPath() // not a link to it
    if (!Files.isWritable(target)) throw IOException("it is read-only")
    val new = Files.createTempFile(target.parent, ".${target.fileName}", ".tmp")
    try {
        Files.writeString(new, text)
        try {
            Files.setPosixFilePermissions(new, Files.getPosixFilePermissions(target))
        } catch (_: UnsupportedOperationException) {
            // Not on this system.
        }
        try {
            Files.move(new, target, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(new, target, StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        Files.deleteIfExists(new)
    }
}

fun main(args: Array<String>) {
    StandardOutput.install()
    fixOutput(always = "--json" in args && args[0] != "run")
    requireJdk()
    if (args.take(2) == listOf("cluster", "status")) {
        var well = false
        exitCode { well = ClusterStatus.main(args.drop(2)) }
        end(if (well) 0 else 1)
    }
    if (args.firstOrNull() == "fmt") end(fmt(args.drop(1)))
    if (args.firstOrNull() == "agents") end(Agents.main(args.drop(1)) ?: 2.also { System.err.println(USAGE) })
    val options = try {
        options(args)
    } catch (e: Panic) {
        System.err.println("korvai: ${e.msg}")
        exitProcess(2)
    } ?: run {
        System.err.println(USAGE)
        exitProcess(2)
    }
    val file = File(options.file)
    if (!file.isFile) {
        System.err.println("korvai: no such file: ${options.file}")
        exitProcess(2)
    }
    val source = file.readText()
    val read = arrayListOf(file)
    val sources: Sources = { path ->
        // Module paths start from the folder of the file being run.
        val f = File(file.parentFile ?: File("."), path.joinToString("/") + ".krv")
        if (f.isFile) f.path to f.readText().also { read += f } else null
    }
    val ok = try {
        if (options.why != null) {
            try {
                // Only effects start with a capital letter.
                val lines = if (options.why.first().isUpperCase()) Korvai.why(options.file, source, options.why, options.from, options.libraries, sources)
                else Korvai.whyVar(options.file, source, options.why, options.libraries, sources)
                println(lines.joinToString("\n\n"))
            } catch (e: Panic) {
                System.err.println("korvai: ${e.msg}")
                exitProcess(2)
            }
            end(0)
        }
        val module = Korvai.load(options.file, source, options.deny, options.libraries, sources)
        when (options.command) {
            "run" -> end(exitCode {
                // Before it has done half of its work. In tests the calls may well be handled, so there each says it for itself.
                if (isNative) inOrder(module, Korvai.prelude).firstNotNullOfOrNull { m -> m.decls.firstNotNullOfOrNull { (it as? FunDecl)?.java?.call } }?.let {
                    throw Panic("${it.unloaded}; build the program with korvai build, or run it with a korvai that runs on a JVM", null)
                }
                val reads = inOrder(module, Korvai.prelude).any { it.readsArgs }
                val host = Host(cluster = options.cluster.config(file.nameWithoutExtension), args = arguments(options.args, reads, "; options of korvai itself come before the file"))
                Korvai.program(module, host, options.interpret).runMain()
            })
            // What is left to find is code that is too large for the JVM.
            "check" -> {
                val modules = inOrder(module, Korvai.prelude)
                modules.forEach { it.compiled }
                // Or a misspelt name would look like a promise that is kept.
                options.deny.firstOrNull { name -> modules.none { name in it.effects } }?.let {
                    System.err.println("korvai: cannot deny $it: neither the program nor the prelude has an effect of that name")
                    exitProcess(2)
                }
                if (options.json) printJson(emptyList())
                true
            }
            "build" -> build(module, options, read + options.libraries.jars)
            else -> {
                var passed = false
                exitCode { passed = runTests(module, options) } == 0 && passed
            }
        }
    } catch (e: CompileErrors) {
        if (options.json) printJson(e.errors) else printErrors(e.errors)
        false
    }
    end(if (ok) 0 else 1)
}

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

/**
 * The module that an import names: what it is called in the program, its file and the text of it, and who finds what it imports itself. It is [foreign]
 * if it belongs to a library.
 */
class Found(val name: String, val file: String, val text: String, val finder: Finder, val foreign: Boolean = false)

/** Finds modules for the files of one project, as each can have other libraries. */
abstract class Finder {
    /** Throws a [KorvaiError] if there is none. */
    abstract fun find(i: Import): Found
}

/** All modules are in one place, and called after their path there. */
private class Flat(private val sources: Sources) : Finder() {
    override fun find(i: Import): Found {
        val (file, text) = sources(i.path) ?: throw noModule(i)
        return Found(i.path.joinToString("."), file, text, this)
    }
}

internal fun noModule(i: Import, fix: String? = null) = KorvaiError(i.pos, "there is no module ${i.path.joinToString(".")} (looked for ${i.path.joinToString("/")}.krv)", fix)

class CompileErrors(val errors: List<KorvaiError>) : Exception(errors.joinToString("\n") { it.message!! })

object Korvai {
    /** Of the language and its library. The manifest of a project says which one it is written for. */
    const val VERSION = "0.6"
    /** Such as 0.5.0. None if it was built from source, which can be anything after a release. */
    val RELEASE: String? = Korvai::class.java.getResource("/korvai/release")!!.readText().trim().ifEmpty { null }
    const val CHANGES = "https://cajunsystems.github.io/korvai/versions/"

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
        load(file, source, deny, libraries, Flat(sources))

    fun load(file: String, source: String, deny: Set<String>, libraries: Libraries, finder: Finder): Module =
        load(checker(), file, source, deny, libraries, finder)

    private fun load(checker: Checker, file: String, source: String, deny: Set<String>, libraries: Libraries, finder: Finder): Module =
        loadTyped(checker, file, source, deny, libraries, finder).also {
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
    private fun loadTyped(checker: Checker, file: String, source: String, deny: Set<String>, libraries: Libraries, finder: Finder): Module {
        val loaded = HashMap<String, Pair<Module, String>>()
        val loading = ArrayList<String>()
        fun import(i: Import, finder: Finder): Module {
            val found = finder.find(i)
            val name = found.name
            loaded[name]?.let { (m, file) ->
                if (file != found.file) throw KorvaiError(i.pos, "$file and ${found.file} would both be the module $name", "rename one of the files, or its folder")
                return m
            }
            // Its names are visible everywhere, so nobody imports it, and a second one would replace it.
            if (name == "prelude") throw KorvaiError(i.pos, "a module cannot be called prelude, which is Korvai's own", "rename the file")
            if (name in loading) throw KorvaiError(i.pos, "$name imports itself, directly or through other modules")
            loading += name
            return load(checker, name, found.file, found.text, prelude, deny, libraries) { import(it, found.finder) }.also {
                it.foreign = found.foreign
                loading -= name
                loaded[name] = it to found.file
            }
        }
        return load(checker, "", file, source, prelude, deny, libraries) { import(it, finder) }
    }

    /** How the variables called [name] get to other fibers, which is an error. Throws [CompileErrors] if there are others. */
    fun whyVar(file: String, source: String, name: String, libraries: Libraries = Libraries.NONE, sources: Sources = { null }): List<String> =
        whyVar(file, source, name, libraries, Flat(sources))

    fun whyVar(file: String, source: String, name: String, libraries: Libraries, finder: Finder): List<String> {
        val checker = checker()
        val sharing = sharing(checker, loadTyped(checker, file, source, emptySet(), libraries, finder))
        sharing.check()
        return sharing.why(name) ?: throw Panic("the program has no var named $name", null)
    }

    /**
     * Where the program in [source] performs [effect], in `main` and the like or in the function [from]. This also works if
     * it has errors in its types, since those can be what the question is about. For more, see [Why].
     */
    fun why(file: String, source: String, effect: String, from: String? = null, libraries: Libraries = Libraries.NONE, sources: Sources = { null }): List<String> =
        why(file, source, effect, from, libraries, Flat(sources))

    fun why(file: String, source: String, effect: String, from: String?, libraries: Libraries, finder: Finder): List<String> {
        val trace = Trace()
        var broken = false
        val main = try {
            load(checker(trace), file, source, emptySet(), libraries, finder)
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
       korvai <command>         in a project, which is a folder with a korvai.toml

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
  check --warn <file>     the same, and list where the program drops any error unseen, or says / _ for no effects. Neither is an error
  why <Effect> <file>     show where the program performs an effect, call by call
  why --in <fun> <Effect> <file>  the same for one function of the file
  why <var> <file>        show how a var gets to another fiber, call by call
  show <name>             show what the library and the project have with that name, such as appendText, List.map,
                          an effect, a type, or a module of a library
  fmt <file>...           put the files in the standard layout
  fmt --check <file>...   only list the files that are not in it
in a project, without a file:
  run [-- args]           run src/main.krv
  test, check, fmt        do that for all files in src
  build                   compile src/main.krv to a jar in the folder of the project
  why <Effect>            ask about src/main.krv

  add <repository>        use a library from git, in its newest version: writes it into korvai.toml
  add --version <tag> <repository>  the same, in that version, which can also be a commit
  add <folder>            use a library that is in a folder
  add <group:artifact[:version]>...  use jars from Maven, in their newest versions or in these
  update [name]...        take the newest versions of these libraries and jars, or of all

  new <folder>            make a project, with a program and a test
  new --library <folder>  the same for a library, which others can add
  --version               print which korvai this is, and its JDK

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

private class Options(val command: String, val file: String?, val json: Boolean, val warn: Boolean, val deny: Set<String>, val why: String?, val from: String?, val seed: Long?, val interpret: Boolean, val out: String?, val native: Boolean, val library: Boolean, val pack: String?, val cluster: ClusterOptions, val classPath: List<File>, val args: List<String>)

/** Does what `korvai check` does for all files of the project in the current folder. Throws [CompileErrors]. */
internal fun checkProject() {
    Command(options(arrayOf("check"))!!).run()
}

private fun options(args: Array<String>): Options? {
    val command = args.firstOrNull()?.takeIf { it in setOf("run", "test", "build", "check", "why") } ?: return null
    var json = false
    var warn = false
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
    // What comes after the file belongs to the program that runs, also what looks like an option of this one. Without a file it comes after `--`.
    while (i < args.size && !(command == "run" && files.isNotEmpty())) {
        when {
            args[i] == "--" && command == "run" -> {
                i++
                break
            }
            args[i] == "--json" && command == "check" -> json = true
            args[i] == "--warn" && command == "check" -> warn = true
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
    // Without a name, the file would be taken for one.
    val why = if (command == "why") files.removeFirstOrNull()?.takeIf { w -> w.isNotEmpty() && w.all { it.isLetterOrDigit() || it == '_' } } ?: return null else null
    if (from != null && why?.first()?.isUpperCase() == false) return null
    return if (files.size > 1) null else files.firstOrNull().let { Options(command, it, json, warn, deny, why, from, seed, interpret, out, native, library, pack, cluster, Libraries.of(classPath).jars, args.drop(i)) }
}

internal fun printErrors(errors: List<KorvaiError>) {
    for (e in errors) {
        System.err.println(e.message)
        val line = File(e.pos.file).takeIf { it.isFile }?.readLines()?.getOrNull(e.pos.line - 1) ?: continue
        val n = e.pos.line.toString()
        val indent = line.take(e.pos.col - 1).map { if (it == '\t') '\t' else ' ' }.joinToString("")
        System.err.println(" $n | $line\n ${" ".repeat(n.length)} | $indent^")
        e.fix?.let { System.err.println(" ${" ".repeat(n.length)} = fix: $it") }
    }
}

/** With [severity] each says whether it is an error, as others can be there too. */
private fun printJson(errors: List<KorvaiError>, severity: Boolean) = println(
    errors.joinToString(",\n  ", "[", "]") { e ->
        "{\"file\": ${json(e.pos.file)}, \"line\": ${e.pos.line}, \"column\": ${e.pos.col}, " +
            "\"message\": ${json(e.msg)}, \"fix\": ${e.fix?.let(::json)}" + (if (severity) ", \"severity\": \"${if (e.isWarning) "warning" else "error"}\"" else "") + "}"
    },
)

/** Runs the tests of [modules], each with its file if there are several. */
private fun runTests(modules: List<Pair<String?, Module>>, options: Options): Boolean {
    var failed = 0
    for ((file, module) in modules) {
        val program = Korvai.program(module, Host(seed = options.seed), options.interpret)
        if (file != null) println(file)
        for (t in module.tests) try {
            program.runTest(t)
            println("ok    ${t.name}")
        } catch (e: Exit) {
            failed++
            println("FAIL  ${t.name}\n      ${Natives.describe(e).replace("\n", "\n      ")}")
        }
    }
    println("${modules.sumOf { it.second.tests.size } - failed} passed, $failed failed")
    return failed == 0
}

/** Why a program cannot be built to [out], as far as that can be told before the long wait. */
internal fun unwritable(sources: Collection<File>, out: File): String? = when {
    // Such as the folder of the program's modules.
    out.isDirectory -> "it is a folder"
    out.exists() && sources.any { Files.isSameFile(it.toPath(), out.toPath()) } -> "it is one of the files that the program is made from"
    else -> null
}

/** Compiles [module], which is called [name], in the [folder] if [options] do not say where. */
private fun build(module: Module, options: Options, file: String, name: String, folder: File?, sources: Collection<File>): Boolean {
    if (!options.library && "main" !in module.values) {
        System.err.println("korvai: $file has no 'main' function to run")
        return false
    }
    val extension = if (!options.native) ".jar" else if (File.separatorChar == '\\') ".exe" else ""
    val out = File(options.out ?: folder?.let { shown(File(it, name + extension)) } ?: (name + extension))
    unwritable(sources, out)?.let {
        System.err.println("korvai: cannot write $out: $it; name another file with -o")
        return false
    }
    return try {
        if (options.library) return library(module, options, file, name, out)
        val problem = if (options.native) buildNative(module, Korvai.prelude, out, name) else null.also { buildJar(module, Korvai.prelude, out, name) }
        if (problem == null) println("built $out" + if (options.native || module.libraries.jars.isEmpty()) "" else " and ${librariesFolder(out)}, which it needs next to it") else System.err.println("korvai: $problem")
        problem == null
    } catch (e: IOException) {
        System.err.println("korvai: cannot write $out: ${e.message}")
        false
    }
}

private fun library(module: Module, options: Options, file: String, name: String, out: File): Boolean {
    val api = try {
        JavaApi(module, Korvai.prelude, name, options.pack)
    } catch (e: NoLibrary) {
        System.err.println("korvai: ${e.message}")
        return false
    }
    for ((d, why) in api.missing) System.err.println("korvai: ${d.pos}: Java cannot call '${d.name}': $why")
    if (api.names.isEmpty()) {
        System.err.println("korvai: $file has no pub function that Java can call")
        return false
    }
    buildLibrary(module, Korvai.prelude, out, api)
    println("built $out" + if (module.libraries.jars.isEmpty()) "" else " and ${librariesFolder(out)}, which it needs next to it")
    for ((c, methods) in api.names) println("  $c: ${methods.joinToString(", ")}")
    return true
}

/** Lays out files, or with `--check` only lists those that would change. Gives the exit code. */
private fun fmt(args: List<String>): Int {
    val checking = "--check" in args
    val files = args.filter { it != "--check" }.ifEmpty {
        try {
            Project.above(File(""))?.files()?.map(::shown)?.ifEmpty { return 0 } ?: emptyList()
        } catch (e: CompileErrors) {
            printErrors(e.errors)
            return 1
        }
    }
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

/** Prints what the prelude, the project in the current folder and its libraries have with a name. Gives the exit code. */
private fun show(args: List<String>): Int {
    val name = args.singleOrNull()?.takeIf { !it.startsWith("-") && it.isNotEmpty() } ?: return 2.also { System.err.println(USAGE) }
    return try {
        val text = Show.show(name, File("")) { System.err.println("korvai: the library $it is not here yet, so nothing of it is shown; korvai check gets it") }
        if (text != null) println(text) else System.err.println("korvai: nothing public is called $name, neither in Korvai's library nor in a project in this folder")
        if (text != null) 0 else 2
    } catch (e: CompileErrors) {
        printErrors(e.errors)
        1
    }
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
    if (args.contentEquals(arrayOf("--version"))) {
        println("korvai ${Korvai.RELEASE ?: "${Korvai.VERSION}, built from source"}, ${if (isNative) "native, with" else "on"} JDK ${Runtime.version()}")
        end(0)
    }
    if (args.firstOrNull() == "new") end(NewProject.main(args.drop(1)) ?: 2.also { System.err.println(USAGE) })
    if (args.firstOrNull() == "fmt") end(fmt(args.drop(1)))
    if (args.firstOrNull() == "show") end(show(args.drop(1)))
    if (args.firstOrNull() in setOf("add", "update")) end(Dependencies.main(args[0], args.drop(1)) ?: 2.also { System.err.println(USAGE) })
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
    var command: Command? = null
    val ok = try {
        command = Command(options)
        command.run()
    } catch (e: CompileErrors) {
        if (options.json) printJson(e.errors, options.warn) else printErrors(e.errors)
        command?.older?.let { System.err.println("korvai: $it") }
        false
    }
    end(if (ok) 0 else 1)
}

private fun wrong(why: String): Nothing {
    System.err.println("korvai: $why")
    exitProcess(2)
}

/** What [options] ask for, for a file or for the project in the current folder. */
private class Command(private val options: Options) {
    private val project: Project?
    private val file: File
    private val libraries: Libraries

    /** All that a program is made from, which nothing may be written over. */
    private val read = LinkedHashSet<File>()

    /** Each file once, as several programs of a project can import it. */
    private val texts = HashMap<File, String>()

    /** What the manifest rules out. */
    private val deny: Map<String, Pos>

    init {
        val named = options.file?.let(::File)
        if (named != null && !named.isFile) wrong("no such file: $named")
        project = Project.above(named?.absoluteFile?.normalize()?.parentFile ?: File(""))
        if (named == null && project == null) wrong("name a file, as there is no ${Manifest.NAME} in this folder or one above it")
        file = named ?: File(shown(project!!.main))
        libraries = (project?.jars.orEmpty() + options.classPath).distinctBy { it.canonicalFile }.let { if (it.isEmpty()) Libraries.NONE else Libraries(it) }
        deny = project?.takeIf { it.isOurs(file) }?.manifest?.deny.orEmpty()
        project?.manifests?.let { read += it }
    }

    private fun text(f: File): String {
        read += f
        return texts.getOrPut(f) { f.readText() }
    }

    private fun finder(f: File): Finder = project?.finder(f, ::text) ?: object : Finder() {
        override fun find(i: Import): Found {
            // Module paths start from the folder of the file being run.
            val at = File(f.parentFile ?: File("."), i.path.joinToString("/") + ".krv")
            return if (at.isFile) Found(i.path.joinToString("."), at.path, text(at), this) else throw noModule(i)
        }
    }

    private fun load(f: File): Module = Korvai.load(f.path, text(f), denied(f), libraries, finder(f)).also { m ->
        // A misspelt name would look like a promise that is kept. It is none if it is in another file than those of this program.
        if (isForOthers(f)) (deny - inOrder(m, Korvai.prelude).flatMap { it.effects.keys }.toSet()).filter { it.key !in elsewhere }
            .map { KorvaiError(it.value, "cannot deny ${it.key}: neither the project nor the prelude has an effect of that name") }.let { if (it.isNotEmpty()) throw CompileErrors(it) }
    }

    /** The effects of all files of the project and its libraries. */
    private val elsewhere by lazy { project!!.allFiles().flatMap { f -> parsed(f).filterIsInstance<EffectDecl>().map { it.name } }.toSet() }

    private fun parsed(f: File): List<Decl> = try {
        Parser(Lexer(f.path, text(f)).lex()).run { imports(); program() }
    } catch (e: KorvaiError) {
        emptyList()
    }

    private fun denied(f: File) = if (isForOthers(f)) options.deny + deny.keys else if (options.file != null) options.deny else emptySet()

    /** If not, it is a part of a program, which may do what is denied as long as the program handles it. */
    private fun isForOthers(f: File) = project == null || options.command == "build" || !project.main.isFile || isProgram(f)

    private fun isProgram(f: File) = parsed(f).any { it is FunDecl && it.name == "main" }

    /** The file that the command is about, of which a project can have none. */
    private fun main(): File = file.takeIf { it.isFile } ?: wrong("the project ${project!!.name} has no ${shown(file)}; name a file")

    /** Who a program is for other nodes, and what its jar is called: the same with and without naming the file. */
    private val name get() = project?.takeIf { it.isMain(file) }?.name ?: file.nameWithoutExtension

    fun run(): Boolean = try {
        work()
    } catch (e: CompileErrors) {
        older = project?.older()
        throw e
    }

    /** See [Project.older]. */
    var older: String? = null
        private set

    private fun work(): Boolean = when {
        options.why != null -> why(options.why)
        options.command == "run" -> start(load(main()))
        options.command == "build" -> load(main()).let {
            if (project != null) inOrder(it, Korvai.prelude).forEach { m -> m.place = project::place }
            build(it, options, file.path, name, project?.takeIf { options.file == null }?.manifest?.dir, read + it.libraries.jars)
        }
        options.command == "check" -> check(if (options.file != null) listOf(file) else files())
        else -> test()
    }

    private fun files(): List<File> = project!!.files().map { File(shown(it)) }.ifEmpty { wrong("the project ${project.name} has no Korvai files in ${shown(project.manifest.src)}") }

    private fun why(what: String): Boolean {
        val f = main()
        try {
            // Only effects start with a capital letter.
            val lines = if (what.first().isUpperCase()) Korvai.why(f.path, text(f), what, options.from, libraries, finder(f))
            else Korvai.whyVar(f.path, text(f), what, libraries, finder(f))
            println(lines.joinToString("\n\n"))
        } catch (e: Panic) {
            wrong(e.msg)
        }
        return true
    }

    private fun start(module: Module): Boolean = end(exitCode {
        // Before it has done half of its work. In tests the calls may well be handled, so there each says it for itself.
        if (isNative) inOrder(module, Korvai.prelude).firstNotNullOfOrNull { m -> m.decls.firstNotNullOfOrNull { (it as? FunDecl)?.java?.call } }?.let {
            throw Panic("${it.unloaded}; build the program with korvai build, or run it with a korvai that runs on a JVM", null)
        }
        val reads = inOrder(module, Korvai.prelude).any { it.readsArgs }
        val help = if (options.file == null) "" else "; options of korvai itself come before the file"
        Korvai.program(module, Host(cluster = options.cluster.config(name), args = arguments(options.args, reads, help)), options.interpret).runMain()
    })

    /** Loads [files], the program first, as what it imports is checked with it. */
    private fun check(files: List<File>): Boolean {
        val main = files.firstOrNull { project?.isMain(it) == true }
        val modules = LinkedHashSet<Module>()
        val seen = HashSet<String>()
        every(listOfNotNull(main) + (files - setOfNotNull(main))) { f ->
            if (f.path in seen && !isForOthers(f)) return@every
            val all = inOrder(load(f), Korvai.prelude)
            // What is left to find is code that is too large for the JVM.
            all.forEach { it.compiled }
            modules += all
            if (files.size > 1) all.forEach { m -> m.decls.firstOrNull()?.let { seen += it.pos.file } }
        }
        // The same as for the manifest.
        options.deny.firstOrNull { name -> modules.none { name in it.effects } }?.let { wrong("cannot deny $it: neither the program nor the prelude has an effect of that name") }
        // What is wrong in a library is not for those who use it to change.
        val unseen = if (options.warn) modules.filter { !it.foreign && it !== Korvai.prelude }.flatMap(Unseen::find).distinctBy { it.pos }.sortedBy { it.pos.file } else emptyList()
        if (options.json) printJson(unseen, options.warn) else printErrors(unseen)
        return true
    }

    /** Does [work] for each of [files], and throws the errors of all of them together. */
    private fun every(files: List<File>, work: (File) -> Unit) {
        val errors = LinkedHashMap<Pair<Pos, String>, KorvaiError>()
        for (f in files) try {
            work(f)
        } catch (e: CompileErrors) {
            e.errors.forEach { errors.putIfAbsent(it.pos to it.msg, it) }
        }
        if (errors.isNotEmpty()) throw CompileErrors(errors.values.toList())
    }

    private fun test(): Boolean {
        val modules = ArrayList<Pair<String?, Module>>()
        if (options.file != null) modules += null to load(file)
        else every(files()) { f ->
            val m = load(f)
            if (m.tests.isNotEmpty()) modules += f.path to m
        }
        var passed = false
        return exitCode { passed = runTests(modules, options) } == 0 && passed
    }
}

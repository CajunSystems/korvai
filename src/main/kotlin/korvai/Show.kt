package korvai

import java.io.File

/**
 * What `korvai show` prints: public declarations as they are written, without what they do, and with their comments. It only reads
 * files, so it also works in a project that does not compile, and it never gets a library that is not there yet.
 */
internal object Show {
    /** A module that a program can import, or the prelude if [path] is null. */
    private class Source(val path: String?, file: String, text: String) {
        private val lexer = Lexer(file, text)
        private val tokens = lexer.lex()
        private val lines = text.split("\n")
        private val decls = Parser(tokens).run { imports(); program() }

        /** Where each declaration begins, with its `pub` and `extern`. What is made for the rules of a type is no declaration of its own. */
        private val all = decls.filter { (it as? FunDecl)?.ruled == null }.map { it to start(it) }
        private val starts = all.map { (_, at) -> tokens[at].pos }.toSet()

        /** The public ones. Methods can be called without it. */
        val shown = all.filter { (d, _) -> d !is TestDecl && (d.isPub || path == null && (d as? FunDecl)?.receiver != null) }

        private fun start(d: Decl): Int {
            var at = tokens.indexOfFirst { it.pos == d.pos }
            while (at > 0 && (tokens[at - 1].isWord("pub") || tokens[at - 1].isWord("extern"))) at--
            return at
        }

        /** What is written about the whole file: the comment at its top, if an empty line comes after it. */
        val about = lexer.comments.firstOrNull()?.takeIf { it.pos.line < tokens[0].pos.line }?.let { first ->
            val own = lexer.comments.withIndex().takeWhile { (i, c) -> c.pos.line == first.pos.line + i }.map { it.value }
            own.takeIf { it.last().pos.line + 1 < tokens[0].pos.line }?.map { it.text }
        }.orEmpty()

        /** The declaration that begins with token number [at]: its comment above it, and its text up to where what it does begins. */
        fun text(d: Decl, at: Int): String {
            val from = (at..at + 2).first { !tokens[it].isWord("pub") && !tokens[it].isWord("extern") }
            val end = end(d, from)
            val last = tokens[end]
            val lastLine = last.pos.line + last.text.count { it == '\n' }
            val to = last.pos.col - 1 + last.text.length
            val first = tokens[from].pos
            val code = (first.line..lastLine).joinToString("\n") { n ->
                lines[n - 1].let { if (n == lastLine) it.take(to) else it }.let { if (n == first.line) it.drop(first.col - 1) else it }.trimEnd()
            }
            return (above(tokens[at].pos.line) + (code + beside(lastLine))).joinToString("\n")
        }

        /** The comment in the lines right above line [line]. A heading is not about one declaration. */
        private fun above(line: Int): List<String> {
            val own = lexer.comments.associateBy { it.pos.line }
            return generateSequence(line - 1) { it - 1 }.map { n -> own[n]?.takeIf { lines[n - 1].trimStart().startsWith("//") && !it.text.startsWith("// ----") } }
                .takeWhile { it != null }.map { it!!.text }.toList().asReversed()
        }

        /** The comment at the end of line [line], unless it is about what a function does in the lines below. */
        private fun beside(line: Int): String {
            val c = lexer.comments.firstOrNull { it.pos.line == line } ?: return ""
            val next = tokens.first { it.pos.line > line || it.type == T.EOF }
            return if (next.type == T.EOF || next.pos in starts || next.text == "}") "   ${c.text}" else ""
        }

        /** The number of the last token to show. */
        private fun end(d: Decl, from: Int): Int {
            var depth = 0
            var at = from
            while (true) {
                val t = tokens[at]
                // One in the braces of a Java class can be the last there.
                if (depth == 0 && at > from && (t.type == T.EOF || t.pos in starts || t.isWord("}") || (d is FunDecl || d is ValDecl && d.type != null) && t.isWord("="))) return at - 1
                if (t.type == T.SYMBOL) {
                    if (t.text in "([{") depth++
                    if (t.text in ")]}") depth--
                }
                at++
            }
        }

        private fun Token.isWord(s: String) = (type == T.KEYWORD || type == T.SYMBOL) && text == s
    }

    /** The text for [name], or null if nothing public has it. Throws [CompileErrors] if that may be because a file cannot be read. [missing] is told of each library that is not there. */
    fun show(name: String, folder: File, missing: (String) -> Unit): String? {
        val prelude = Source(null, Natives.PRELUDE, Korvai::class.java.getResource("/korvai/prelude.krv")!!.readText())
        val broken = ArrayList<KorvaiError>()
        val modules = modules(folder, missing, broken)
        val found = listOfNotNull(declarations(prelude, name).ifEmpty { null }) +
            (modules.filter { it.path == name }.map { whole(it) }) +
            modules.mapNotNull { m -> declarations(m, name).ifEmpty { null }?.let { listOf(import(m, name)) + it } } +
            modules.mapNotNull { m -> name.takeIf { it.startsWith("${m.path}.") }?.let { declarations(m, it.removePrefix("${m.path}.")) }?.ifEmpty { null } }
        val all = found.map(::together).ifEmpty { others(modules, name) }
        // It could be in one of these.
        if (all.isEmpty() && broken.isNotEmpty()) throw CompileErrors(broken)
        return all.joinToString("\n\n").ifEmpty { null }
    }

    private fun import(m: Source, name: String): String {
        val what = m.shown.map { it.first }.first { named(it, name) }
        return "import ${m.path}.{${what.name}}"
    }

    /** One that has a comment stands apart from the others. */
    private fun together(all: List<String>) = all.reduce { a, b -> a + (if (b.startsWith("//")) "\n\n" else "\n") + b }

    private fun whole(m: Source): List<String> {
        val all = m.shown.map { (d, at) -> m.text(d, at) }.ifEmpty { listOf("// Nothing in ${m.path} is pub.") }
        return if (m.about.isEmpty()) all else listOf(m.about.joinToString("\n") + "\n\n" + all[0]) + all.drop(1)
    }

    private fun declarations(m: Source, name: String) = m.shown.filter { (d, _) -> named(d, name) }.map { (d, at) -> m.text(d, at) }

    /** Whether someone who asks for [name] means [d]: also for the type of a constructor or method, and for the effect of an operation. */
    private fun named(d: Decl, name: String) = d.name == name || when (d) {
        is FunDecl -> d.fullName == name || d.receiver == name
        is TypeDecl -> d.ctors.any { it.name == name }
        is EffectDecl -> d.ops.any { it.name == name || "${d.name}.${it.name}" == name }
        else -> false
    }

    /** For a library or folder that has modules, but is none itself. */
    private fun others(modules: List<Source>, name: String) =
        modules.filter { it.path!!.startsWith("$name.") }.ifEmpty { null }?.let { all -> listOf("// $name has these modules:\n" + all.joinToString("\n") { "korvai show ${it.path}" }) }.orEmpty()

    /** Those of the project that [folder] is in, and of its libraries, as the program imports them. Files with errors in their syntax are [broken]. */
    private fun modules(folder: File, missing: (String) -> Unit, broken: MutableList<KorvaiError>): List<Source> {
        val root = Manifest.above(folder) ?: return emptyList()
        fun of(m: Manifest, library: String?) = m.files().mapNotNull { f ->
            val path = f.relativeTo(m.src).invariantSeparatorsPath.removeSuffix(".krv").replace('/', '.')
            try {
                Source(if (library == null || path == library) path else "$library.$path", shown(f), f.readText())
            } catch (e: KorvaiError) {
                null.also { broken += e }
            }
        }
        return of(root, null) + root.libraries.flatMap { (name, d) ->
            if (File(d.file, Manifest.NAME).isFile) of(Manifest.read(d.file), name) else emptyList<Source>().also { missing(name) }
        }
    }
}

package korvai

import java.io.File
import java.io.IOException

/** `korvai add` and `korvai update`, which write into a `korvai.toml` that people have written. All but the line that it is about stays as it is. */
internal object Dependencies {
    private class Refused(msg: String) : Exception(msg)

    /** Gives the exit code, or null if [args] cannot be understood. */
    fun main(command: String, args: List<String>, folder: File = File("")): Int? {
        var version: String? = null
        val names = ArrayList<String>()
        var i = 0
        while (i < args.size) {
            if (args[i] == "--version" && command == "add" && version == null) version = args.getOrNull(++i) ?: return null
            else if (args[i].startsWith("-")) return null
            else names += args[i]
            i++
        }
        if (command == "add" && names.size != 1) return null
        return try {
            val m = Manifest.above(folder) ?: throw Refused("there is no ${Manifest.NAME} in this folder or one above it; make one with [project] and a name")
            if (command == "add") add(m, names[0], version) else update(m, names)
        } catch (e: Refused) {
            System.err.println("korvai: ${e.message}")
            1
        } catch (e: CompileErrors) {
            printErrors(e.errors)
            1
        }
    }

    private fun add(m: Manifest, where: String, version: String?): Int {
        val name: String
        val entry: String
        val what: String
        if (File(where).isDirectory) {
            if (version != null) throw Refused("$where is a folder, which has no versions; for a git repository on this machine write file://${File(where).absoluteFile.normalize().invariantSeparatorsPath}")
            val dir = File(where).absoluteFile.normalize()
            if (!File(dir, Manifest.NAME).isFile) throw Refused("$where is not a project, as it has no ${Manifest.NAME}")
            name = Manifest.read(dir).name
            val path = (dir.relativeToOrNull(m.dir) ?: dir).invariantSeparatorsPath.ifEmpty { "." }
            entry = "folder = ${quoted(path)}"
            what = "$name from $path"
        } else {
            GitSource.wrong(where)?.let { (msg, fix) -> throw Refused(if (":" in where) "$msg; $fix" else "there is no folder $where, and it is not the address of a git repository") }
            if (version != null && !GitSource.isCommit(version) && !GitSource.isTag(version)) throw Refused("'$version' is neither a tag nor the whole name of a commit")
            val (git, library) = get(where, where) { GitSource.at(where, version) }
            name = library.name
            entry = entry(git)
            what = "$name ${git.short}"
        }
        if (name == m.name) throw Refused("the library is called $name, as is this project itself")
        write(m, ManifestText(m).put(name, entry))
        println("added $what")
        val project = Project.of(Manifest.read(m.dir))
        for ((module, effects) in project.effects(name).orEmpty()) println("  $module: ${show(effects)}")
        return 0
    }

    private fun update(m: Manifest, names: List<String>): Int {
        names.firstOrNull { it !in m.libraries }?.let { throw Refused("${shown(m.file)} has no library called $it") }
        names.firstOrNull { m.libraries.getValue(it).git == null }?.let { throw Refused("$it is in a folder, so it is as new as that is") }
        val text = ManifestText(m)
        val new = LinkedHashMap<String, Pair<GitSource, GitSource>>()
        for ((name, d) in m.libraries) {
            val old = d.git?.takeIf { names.isEmpty() || name in names } ?: continue
            val (git, library) = get(name, old.url) { newest(name, old) }
            if (library.name != name) throw Refused("$name is called ${library.name} in ${git.shown}; take it out of ${shown(m.file)}, and run korvai add ${git.url}")
            if (git.commit != old.commit) new[name] = old to git
            else if (old.version == null) println("$name stays at ${old.short}, as no version is written there; for the newest: korvai add ${old.url}")
            else println("$name ${old.short} is the newest")
        }
        if (new.isEmpty()) return 0
        // If it cannot be read, there is nothing to compare with, and that may be why there is an update.
        val before = try {
            val project = Project.of(m)
            new.keys.associateWith { project.effects(it) }
        } catch (_: CompileErrors) {
            null
        }
        write(m, new.entries.fold(text) { t, (name, git) -> t.also { it.put(name, entry(git.second)) } }.text)
        val after = try {
            val project = Project.of(Manifest.read(m.dir))
            new.keys.associateWith { project.effects(it).orEmpty() }
        } catch (e: CompileErrors) {
            if (before == null) throw e
            // While what the errors are about is still there to be shown.
            printErrors(e.errors)
            write(m, text.original)
            throw Refused("${shown(m.file)} stays as it was, as that does not work with ${new.entries.joinToString { (name, git) -> "$name ${git.second.short}" }}")
        }
        for ((name, git) in new) {
            val (old, now) = git
            val (from, to) = listOf(old, now).map { s -> s.version?.let(GitSource::numbers) }
            // Before 1.0 the second number says it.
            val breaks = from != null && to != null && (from[0] != to[0] || to[0] == 0 && from[1] != to[1])
            println("$name ${old.short} -> ${now.short}" + if (breaks) ", which may break programs" else "")
        }
        for ((name, now) in after) {
            val old = before?.get(name) ?: continue
            for (module in (old.keys + now.keys).sorted()) {
                val (a, b) = old[module] to now[module]
                if (b == null) println("  $module: is gone")
                else if (a == null) println("  $module: ${show(b)}, a new module")
                else if (a != b) println("  $module: ${show(a)} -> ${show(b)}")
            }
            if (old == now) println("  the effects of $name are the same")
        }
        return 0
    }

    /** What [find] finds, once it is here. */
    private fun get(name: String, url: String, find: () -> GitSource): Pair<GitSource, Manifest> = try {
        val git = find()
        git.fetch(if (name == url) "" else name)
        if (!File(git.folder, Manifest.NAME).isFile) throw Refused("$url is not a project, as it has no ${Manifest.NAME} in ${git.shown}")
        git to Manifest.read(git.folder)
    } catch (e: GitProblem) {
        throw Refused("cannot get $name from $url: ${e.message}".replace("get $url from $url", "get $url"))
    }

    /** What is newer than [old], or [old] itself. */
    private fun newest(name: String, old: GitSource): GitSource {
        val version = old.version ?: return old
        val there = GitSource.remote(old.url)
        // It follows what it was added as, also a tag such as `stable`.
        val numbers = GitSource.numbers(version) ?: return GitSource(old.url, there[version] ?: throw GitProblem("it has no $version any more"), version)
        val best = there.keys.filter { GitSource.numbers(it) != null }.maxWithOrNull(compareBy(GitSource.ORDER) { GitSource.numbers(it)!! })
        if (best != null && GitSource.ORDER.compare(GitSource.numbers(best), numbers) > 0) return GitSource(old.url, there.getValue(best), best)
        there[version]?.takeIf { it != old.commit }?.let { System.err.println("korvai: $version of $name is another commit by now, ${it.take(7)}; it stays at ${old.commit.take(7)}") }
        return old
    }

    private fun show(effects: List<String>) = if (effects.isEmpty()) "pure" else effects.joinToString()

    private fun entry(s: GitSource) = "git = ${quoted(s.url)}, " + (s.version?.let { "version = ${quoted(it)}, " } ?: "") + "commit = ${quoted(s.commit)}"

    private fun quoted(s: String): String {
        if (s.any { it.isISOControl() }) throw Refused("this path has a control character in it")
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }

    private fun write(m: Manifest, text: String) = try {
        replace(m.file, text)
    } catch (e: IOException) {
        throw Refused("cannot write ${shown(m.file)}: ${e.message}")
    }

    /** The text of the manifest [m], in which libraries can be put. */
    internal class ManifestText(private val m: Manifest) {
        val original = Manifest.text(m.dir)
        private var lines: String = original.removePrefix("\uFEFF").replace("\r\n", "\n")

        val text: String get() = (if (original.startsWith("\uFEFF")) "\uFEFF" else "") + if ("\r\n" in original) lines.replace("\n", "\r\n") else lines

        private fun start(p: Pos): Int = lines.split("\n").take(p.line - 1).sumOf { it.length + 1 } + p.col - 1
        private fun endOfLine(at: Int): Int = lines.indexOf('\n', at).let { if (it < 0) lines.length else it }
        private fun insert(at: Int, new: String) { lines = lines.substring(0, at) + new + lines.substring(at) }

        /** Makes [entry] what the library [name] is, and gives the new [text]. */
        fun put(name: String, entry: String): String {
            val before = Manifest.read(m.dir, lines)
            val root = Toml.read(shown(m.file), lines)
            val value = "$name = { $entry }"
            val libraries = root.entries["libraries"]?.second as TomlValue.Table?
            val old = libraries?.entries?.get(name)?.second
            when {
                old is TomlValue.Table && old.made == Made.BRACES -> lines = lines.substring(0, start(old.pos)) + "{ $entry }" + lines.substring(old.end)
                old is TomlValue.Table && old.made == Made.HEADER && old.entries.values.all { it.second.end >= 0 } -> {
                    // Its lines go, and what people wrote between them stays.
                    for ((at, v) in old.entries.values.reversed()) start(at).let { s -> lines = lines.removeRange(lines.lastIndexOf('\n', s) + 1, minOf(v.end.let { lines.indexOf('\n', it) + 1 }.takeIf { it > 0 } ?: lines.length, lines.length)) }
                    endOfLine(start(old.pos)).let { insert(it, "\n" + entry.replace(Regex("\", (?=\\w+ = )"), "\"\n") + if (it == lines.length) "\n" else "") }
                }
                old != null -> throw Refused("cannot change how $name is written in ${shown(m.file)}; write it as $name = { ... }")
                libraries == null || libraries.made == Made.ON_THE_WAY -> lines = lines.trimEnd().let { if (it.isEmpty()) it else "$it\n\n" } + "[libraries]\n$value\n"
                libraries.made == Made.HEADER -> {
                    val last = libraries.entries.values.map { it.second }.filter { it.end >= 0 }.maxOfOrNull { it.end } ?: start(libraries.pos)
                    endOfLine(last).let { insert(it, "\n$value" + if (it == lines.length) "\n" else "") }
                }
                else -> throw Refused("cannot add to how the libraries are written in ${shown(m.file)}; write them below [libraries]")
            }
            // It was written by people, so better no change than a wrong one.
            val after = Manifest.read(m.dir, lines)
            val right = after.libraries.keys == before.libraries.keys + name && before.libraries.all { (n, d) -> n == name || after.libraries.getValue(n).let { it.file == d.file && it.git?.url == d.git?.url } } && after.jars.keys == before.jars.keys && after.deny.keys == before.deny.keys
            if (!right) throw Refused("cannot find out how to change ${shown(m.file)}; write this below [libraries]: $value")
            return text
        }
    }
}

package korvai

import java.io.File
import java.io.IOException
import java.nio.charset.CharacterCodingException

/** What the `korvai.toml` in [dir] says. Each name comes with where it is, for errors about it. */
internal class Manifest(val dir: File, val name: String, val named: Pos, val libraries: Map<String, Dependency>, val jars: Map<String, Dependency>, val deny: Map<String, Pos>, val korvai: String? = null) {
    val file get() = File(dir, NAME)
    val src get() = File(dir, "src")

    /** The Korvai files of the project itself, in order. */
    fun files(): List<File> = src.walkTopDown().onEnter { !it.name.startsWith(".") }.filter { it.isFile && it.extension == "krv" }.sortedBy { it.invariantSeparatorsPath }.toList()

    /** A folder with a library, or a jar, and where the manifest says so. If it comes from [git] or [maven], it may not be there yet. */
    class Dependency(val file: File, val pos: Pos, val git: GitSource? = null, val maven: MavenSource? = null) {
        val shown get() = git?.shown ?: maven?.shown ?: shown(file)

        fun same(other: Dependency) = if (git != null || other.git != null) git?.commit == other.git?.commit else file.canonicalFile == other.file.canonicalFile

        /** For jars, wherever they are from. */
        fun sameJar(other: Dependency) = hash().let { it != null && it == other.hash() } || same(other)
        private fun hash() = maven?.sha256 ?: if (file.isFile) MavenSource.hash(file) else null
    }

    companion object {
        const val NAME = "korvai.toml"
        private val NAMES = Regex("[\\p{L}_][\\p{L}\\p{Nd}_]*")

        /** Throws [CompileErrors] with all that is wrong, as far as that can be told without looking at other files. */
        fun read(dir: File): Manifest = read(dir, text(dir))

        fun text(dir: File): String {
            val file = shown(File(dir, NAME))
            return try {
                readStrictly(File(dir, NAME))
            } catch (e: CharacterCodingException) {
                throw CompileErrors(listOf(KorvaiError(Pos(file, 1, 1), "this file is not in UTF-8")))
            } catch (e: IOException) {
                throw CompileErrors(listOf(KorvaiError(Pos(file, 1, 1), "cannot read this file: ${e.message}")))
            }
        }

        fun read(dir: File, text: String): Manifest {
            val file = shown(File(dir, NAME))
            val root = try {
                Toml.read(file, text)
            } catch (e: KorvaiError) {
                throw CompileErrors(listOf(e))
            }
            return Reading(dir, root).read()
        }

        /** A name for a project that is like [name]. */
        fun suggestion(name: String): String {
            val n = name.split(Regex("[^\\p{L}\\p{Nd}]+")).filter { it.isNotEmpty() }.joinToString("_") { it.lowercase() }.trimStart { it.isDigit() || it == '_' }
            return if (n.isEmpty() || n == "prelude" || n in KEYWORDS) "my_project" else n
        }

        /** The one of the project that [folder] is in, or null. */
        fun above(folder: File): Manifest? = generateSequence(folder.absoluteFile.normalize()) { it.parentFile }.firstOrNull { File(it, NAME).isFile }?.let(::read)
    }

    private class Reading(val dir: File, val root: TomlValue.Table) {
        val errors = ArrayList<KorvaiError>()
        var korvai: String? = null

        fun error(pos: Pos, msg: String, fix: String? = null) { errors += KorvaiError(pos, msg, fix) }

        /** Takes the entries of [t] that [names] has, and reports all others. */
        fun known(t: TomlValue.Table, what: String, names: List<String>) {
            for ((name, e) in t.entries) if (name !in names) error(e.first, "$what has no '$name'", "it can have ${names.joinToString()}")
        }

        fun table(t: TomlValue.Table, name: String): TomlValue.Table? = t.entries[name]?.let { (at, v) ->
            v as? TomlValue.Table ?: null.also { error(at, "'$name' has to be a table, and not ${v.kind}", "write [$name]") }
        }

        fun text(t: TomlValue.Table, name: String): TomlValue.Text? = t.entries[name]?.let { (_, v) ->
            v as? TomlValue.Text ?: null.also { error(v.pos, "'$name' has to be a text, and not ${v.kind}") }
        }

        fun read(): Manifest {
            known(root, "a manifest", listOf("project", "libraries", "java", "build"))
            val project = table(root, "project")
            val name = project?.let { text(it, "name") }
            if (project == null) { if ("project" !in root.entries) error(root.pos, "this manifest has no [project]", "start it with [project] and name = \"${suggestion(dir.name)}\"") }
            else {
                known(project, "[project]", listOf("name", "korvai"))
                if ("name" !in project.entries) error(project.pos, "the project has no name", "add name = \"${suggestion(dir.name)}\" below [project]")
                korvai = text(project, "korvai")?.also(::version)?.text
            }
            name?.let { checkName(it.text, it.pos) }
            val libraries = dependencies("libraries", "folder", "in a folder", listOf("git", "version", "commit"), { n, at, v -> git(n, at, v)?.let { Dependency(it.folder, v.entries.getValue("git").second.pos, git = it) } }) { n, at ->
                checkName(n, at)
                if (n == name?.text) error(at, "a project cannot be a library of itself")
            }
            val jars = dependencies("java", "file", "a file", listOf("maven", "sha256"), ::maven) { _, _ -> }
            val seen = HashMap<Coordinates, String>()
            for ((n, d) in jars) d.maven?.let { m -> seen.putIfAbsent(m.coordinates.copy(version = null), n)?.let { error(d.pos, "'$n' and '$it' are the same jar", "take out one of the two") } }
            val build = table(root, "build")
            if (build != null) known(build, "[build]", listOf("deny"))
            val deny = LinkedHashMap<String, Pos>()
            build?.entries?.get("deny")?.let { (_, v) ->
                if (v !is TomlValue.Items) error(v.pos, "'deny' has to be a list, and not ${v.kind}", "write deny = [\"Java\"]")
                else for (e in v.items) if (e is TomlValue.Text) deny.putIfAbsent(e.text, e.pos) else error(e.pos, "this has to be the name of an effect in quotes, and not ${e.kind}")
            }
            if (errors.isNotEmpty()) throw CompileErrors(errors.sortedWith(compareBy({ it.pos.line }, { it.pos.col })))
            return Manifest(dir, name!!.text, name.pos, libraries, jars, deny, korvai)
        }

        /** As it starts imports, it has to be a name there. */
        fun checkName(name: String, pos: Pos) {
            val good = NAMES.matches(name) && !name[0].isUpperCase() && name !in KEYWORDS
            if (!good) error(pos, "'$name' cannot be the name of a project, as imports start with it", suggestion(name).takeIf { it != name }?.let { "call it $it" })
            else if (name == "prelude") error(pos, "a project cannot be called prelude, which is Korvai's own", "choose another name")
        }

        fun version(v: TomlValue.Text) {
            val wants = v.text.split(".").map { p -> p.takeIf { it.length in 1..6 && it.all { c -> c in '0'..'9' } }?.toInt() }
            if (wants.size !in 2..3 || null in wants) return error(v.pos, "'${v.text}' is not a version of Korvai", "write korvai = \"${Korvai.VERSION}\"")
            if (isNewer(wants.filterNotNull(), Korvai.RELEASE)) error(v.pos, "this project is written for Korvai ${v.text}, and this one is ${Korvai.RELEASE ?: Korvai.VERSION}", "update korvai")
        }

        /** The table [section], where each entry has a path as its [kind], or is from elsewhere and has [others], which [read] takes. */
        fun dependencies(section: String, kind: String, isOne: String, others: List<String>, read: (String, Pos, TomlValue.Table) -> Dependency?, check: (String, Pos) -> Unit): Map<String, Dependency> {
            val out = LinkedHashMap<String, Dependency>()
            for ((name, e) in table(root, section)?.entries.orEmpty()) {
                val (at, v) = e
                check(name, at)
                if (v !is TomlValue.Table) {
                    error(v.pos, "'$name' has to say where it is, and not only ${v.kind}", "write $name = { $kind = \"...\" }")
                    continue
                }
                known(v, "'$name'", listOf(kind) + others)
                if (kind !in v.entries && v.entries.keys.any { it in others }) {
                    read(name, at, v)?.let { out[name] = it }
                    continue
                }
                v.entries.entries.firstOrNull { it.key in others }?.let { error(it.value.first, "'$name' is $isOne, so it has no '${it.key}'", "take out one of the two") }
                if (kind !in v.entries) {
                    if (v.entries.isEmpty()) error(at, "'$name' does not say where it is", "write $name = { $kind = \"...\" }")
                    continue
                }
                val path = text(v, kind) ?: continue
                if (path.text.isBlank() || '\u0000' in path.text) error(path.pos, "this is no path")
                else {
                    val f = File(path.text).let { if (it.isAbsolute) it else File(dir, path.text) }.absoluteFile.normalize()
                    // What is around it is only there for whoever wrote it.
                    if (GitSource.isInHome(dir) && !(f.toPath().startsWith(dir.toPath()))) error(path.pos, "${path.text} is not in the repository of this library")
                    else out[name] = Dependency(f, path.pos)
                }
            }
            return out
        }

        fun git(name: String, at: Pos, v: TomlValue.Table): GitSource? {
            if ("git" !in v.entries) return null.also { error(at, "'$name' does not say which repository it is from", "add git = \"https://...\"") }
            val url = text(v, "git") ?: return null
            GitSource.wrong(url.text)?.let { (msg, fix) -> return null.also { error(url.pos, msg, fix) } }
            val version = text(v, "version")
            if ("version" in v.entries && version == null) return null
            if (version != null && !GitSource.isTag(version.text)) return null.also { error(version.pos, "'${version.text}' cannot be the name of a tag in git") }
            if ("commit" !in v.entries) return null.also { error(at, "'$name' does not say which commit it is", "take it out, and let korvai write it: korvai add ${url.text}${version?.let { " --version ${it.text}" } ?: ""}") }
            val commit = text(v, "commit") ?: return null
            if (!GitSource.isCommit(commit.text)) return null.also { error(commit.pos, "'${commit.text}' is not the whole name of a commit, which has 40 characters, or 64") }
            return GitSource(url.text, commit.text, version?.text)
        }

        fun maven(name: String, at: Pos, v: TomlValue.Table): Dependency? {
            if ("maven" !in v.entries) return null.also { error(at, "'$name' does not say which jar it is", "add maven = \"group:artifact:version\"") }
            val jar = text(v, "maven") ?: return null
            val c = Coordinates.read(jar.text)?.takeIf { it.version != null }
                ?: return null.also { error(jar.pos, "'${jar.text}' is not the name of a jar in Maven", "write it as group:artifact:version, such as org.postgresql:postgresql:42.7.4") }
            if ("sha256" !in v.entries) return null.also { error(at, "'$name' has no sha256, which says that it is always the same jar", "take it out, and let korvai write it: korvai add $c") }
            val hash = text(v, "sha256") ?: return null
            if (!MavenSource.isHash(hash.text)) return null.also { error(hash.pos, "this is not a sha256, which has 64 characters from 0 to 9 and a to f") }
            return MavenSource(c, hash.text).let { Dependency(it.file, jar.pos, maven = it) }
        }
    }
}

/** Whether a project for the version [wants] needs a newer Korvai than this [release]. One that was built from source has all of its 0.5. */
internal fun isNewer(wants: List<Int>, release: String?): Boolean {
    val has = (release ?: "${Korvai.VERSION}.${Int.MAX_VALUE}").split(".").map { it.toInt() }
    return ((0..2).map { (wants.getOrNull(it) ?: 0) compareTo has[it] }.firstOrNull { it != 0 } ?: 0) > 0
}

/** Whether a program for the version [from] may not work with [to]. Before 1.0 the second number says it. */
internal fun mayBreak(from: List<Int>, to: List<Int>) = from[0] != to[0] || to[0] == 0 && from.getOrNull(1) != to.getOrNull(1)

/** How to name [f] to the user: from the current folder if it is in there or near. */
internal fun shown(f: File): String {
    val here = File("").absoluteFile.toPath()
    val there = f.absoluteFile.normalize().toPath()
    if (here.root != there.root) return there.toString()
    val path = here.relativize(there)
    return if (path.count { it.toString() == ".." } > 3) there.toString() else path.toString().ifEmpty { "." }
}

/**
 * A project with all the libraries that it needs, which have been found and read. In all of it a name stands for one library, also if several others
 * need it, and so does the name of a jar.
 */
internal class Project private constructor(val manifest: Manifest, private val libraries: Map<String, Manifest>, private val chosen: Map<String, Manifest.Dependency>, val java: List<Manifest.Dependency>) {
    val jars = java.map { it.file }
    val name get() = manifest.name
    val main get() = File(manifest.src, "main.krv")

    /** All manifests that say what the program is made from. */
    val manifests get() = listOf(manifest.file) + libraries.values.map { it.file }

    fun files() = manifest.files()

    /** What to know if the project does not compile: which of it is for an older Korvai, after which something broke. */
    fun older(): String? {
        fun numbers(v: String) = v.split(".").map { it.toInt() }
        val old = (listOf(manifest) + libraries.values).filter { m -> m.korvai?.let { mayBreak(numbers(it), numbers(Korvai.VERSION)) } == true }
        if (old.isEmpty()) return null
        return old.joinToString(", and ") { "${if (it === manifest) "the project" else "the library"} ${it.name} is written for Korvai ${it.korvai}" } + "; this is ${Korvai.VERSION}, and ${Korvai.CHANGES} has what changed"
    }

    /** Those of its libraries too. */
    fun allFiles() = (listOf(manifest) + libraries.values).flatMap { it.files() }

    fun isOurs(f: File) = f.absoluteFile.normalize().toPath().startsWith(manifest.src.toPath())

    /** What to call [file] in a built program: the same on every machine, wherever the project and the libraries from git are there. */
    fun place(file: String): String {
        val f = File(file).absoluteFile.normalize()
        for ((name, d) in chosen) if (d.git != null && f.toPath().startsWith(d.file.toPath())) return "$name-${d.git.commit.take(7)}/${f.relativeTo(d.file).invariantSeparatorsPath}"
        return if (file == Natives.PRELUDE) file else (f.relativeToOrNull(manifest.dir) ?: f).invariantSeparatorsPath
    }

    /** For each module of the library [name] what its public functions have in their rows, or null if there is no such library. Throws [CompileErrors]. */
    fun effects(name: String): Map<String, List<String>>? {
        val m = libraries[name] ?: return null
        val jars = if (jars.isEmpty()) Libraries.NONE else Libraries(jars)
        return m.files().associate { f ->
            val path = f.relativeTo(m.src).invariantSeparatorsPath.removeSuffix(".krv").replace('/', '.')
            val module = Korvai.load(shown(f), f.readText(), emptySet(), jars, Inside(m, m.src, false, name) { it.readText() })
            (if (path == name) name else "$name.$path") to module.decls.filterIsInstance<FunDecl>().filter { it.isPub && it.ruled == null }.flatMap { effects(it.row) + effects(it.result) }.distinct().sorted()
        }
    }

    private fun effects(row: Row?) = row?.effects.orEmpty().map { it.name }

    /** Also what a function does that is given back. */
    private fun effects(t: TypeExpr?): List<String> = when (t) {
        is FunType -> effects(t.row) + effects(t.result)
        is NamedType -> t.args.flatMap(::effects)
        is TupleType -> t.items.flatMap(::effects)
        else -> emptyList()
    }

    fun isMain(f: File) = f.absoluteFile.normalize() == main

    /** For what [f] imports. In `src` paths start there. Other files, such as examples, see what is next to them, and the project as others see it. */
    fun finder(f: File, read: (File) -> String): Finder =
        if (isOurs(f)) Inside(manifest, manifest.src, false, null, read) else Inside(manifest, f.absoluteFile.normalize().parentFile, true, null, read)

    /** Finds modules for files of the project [of], whose paths start at [root]. If others see them, they have its name as the [prefix]. */
    private inner class Inside(val of: Manifest, val root: File, val outside: Boolean, val prefix: String?, val read: (File) -> String) : Finder() {
        override fun find(i: Import): Found {
            val first = i.path[0]
            val path = i.path.joinToString(".")
            val own = File(root, i.path.joinToString("/") + ".krv")
            val library = if (outside && first == of.name) of else libraries[first]?.takeIf { first in of.libraries }
            if (library != null) {
                if (own.isFile) throw KorvaiError(i.pos, "$path could be ${shown(own)} or from the library $first", "rename the file, or its folder")
                // What is called like the library is what it starts with.
                val f = File(library.src, (if (i.path.size == 1) first else i.path.drop(1).joinToString("/")) + ".krv")
                if (!f.isFile) throw KorvaiError(i.pos, "the library $first has no module $path (looked for ${shown(f)})", modules(library)?.let { "it has $it" })
                return module(library, listOf(first) + i.path.drop(1), f)
            }
            if (!own.isFile) throw when (first) {
                of.name -> noModule(i, "in the project itself, leave out '$first.'")
                in libraries -> noModule(i, "if the library $first is meant, add it to ${shown(of.file)}, as only another library names it")
                else -> noModule(i)
            }
            return if (prefix != null) module(of, listOf(prefix) + i.path, own) else Found(path, shown(own), read(own), this)
        }

        private fun module(of: Manifest, path: List<String>, f: File): Found {
            val name = if (path.size == 2 && path[1] == of.name) of.name else path.joinToString(".")
            return Found(name, shown(f), read(f), Inside(of, of.src, false, of.name, read), foreign = of !== manifest)
        }

        private fun modules(library: Manifest): String? = library.src.walkTopDown().filter { it.isFile && it.extension == "krv" }.map { it.relativeTo(library.src).invariantSeparatorsPath.removeSuffix(".krv").replace('/', '.') }
            .map { if (it == library.name) it else "${library.name}.$it" }.sorted().take(6).toList().ifEmpty { null }?.joinToString()
    }

    companion object {
        /** The project that [folder] is in, or null. Throws [CompileErrors]. */
        fun above(folder: File): Project? = Manifest.above(folder)?.let(::of)

        /** Gets what is missing. */
        fun of(root: Manifest): Project {
            val errors = ArrayList<KorvaiError>()
            val libraries = LinkedHashMap<String, Manifest>()
            val chosen = HashMap<String, Pair<Manifest, Manifest.Dependency>>()
            val jars = LinkedHashMap<String, Pair<Manifest, Manifest.Dependency>>()
            // What the project itself names comes first, and so it wins.
            val queue = ArrayDeque(listOf(root))
            while (queue.isNotEmpty()) {
                val m = queue.removeFirst()
                for ((name, d) in m.libraries) {
                    if (name == root.name) {
                        if (m !== root) errors += KorvaiError(d.pos, "the library $name has the name of the project itself", "rename the project in ${shown(root.file)}")
                        continue
                    }
                    val old = chosen[name]
                    if (old != null) {
                        if (old.first !== root && !old.second.same(d)) errors += two("libraries", name, old, m to d, root)
                        continue
                    }
                    chosen[name] = m to d
                    library(name, d, errors)?.let {
                        libraries[name] = it
                        queue += it
                    }
                }
                for ((name, d) in m.jars) {
                    // Others may have another name for the same one.
                    val old = jars[name] ?: d.maven?.let { j -> jars.values.firstOrNull { (_, o) -> o.maven?.coordinates?.isSame(j.coordinates) == true } }
                    if (old == null) {
                        jars[name] = m to d
                        jar(name, d, errors)
                    } else if (old.first !== root && !old.second.sameJar(d)) errors += two("jars", name, old, m to d, root)
                }
            }
            if (errors.isNotEmpty()) throw CompileErrors(errors)
            return Project(root, libraries, chosen.mapValues { it.value.second }, jars.values.map { it.second })
        }

        private fun two(what: String, name: String, a: Pair<Manifest, Manifest.Dependency>, b: Pair<Manifest, Manifest.Dependency>, root: Manifest) = KorvaiError(
            b.second.pos, "two $what called $name: ${a.first.name} needs ${a.second.shown}, and ${b.first.name} needs ${b.second.shown}", "say in ${shown(root.file)} which one to use" + (newer(a.second.git, b.second.git) ?: newer(a.second.maven, b.second.maven) ?: ""),
        )

        /** How to choose the newer one. */
        private fun newer(a: GitSource?, b: GitSource?): String? {
            val best = listOfNotNull(b, a).filter { it.version != null && it.version != GitSource.HEAD }.maxWithOrNull(compareBy(GitSource.ORDER) { GitSource.numbers(it.version!!) ?: listOf(-1, 0, 0) }) ?: return null
            return ", such as with korvai add ${best.url} --version ${best.version}"
        }

        private fun newer(a: MavenSource?, b: MavenSource?): String? {
            if (a == null || b == null || !a.coordinates.isSame(b.coordinates)) return null
            val best = listOf(b, a).maxWithOrNull(compareBy(MavenRepository.ORDER) { MavenRepository.numbers(it.coordinates.version!!)?.first.orEmpty() })
            return ", such as with korvai add ${best!!.coordinates}"
        }

        private fun jar(name: String, d: Manifest.Dependency, errors: MutableList<KorvaiError>) {
            try {
                d.maven?.fetch()
                Libraries.wrong(d.file)?.let { errors += KorvaiError(d.pos, it.replace(d.file.path, shown(d.file))) }
            } catch (e: MavenProblem) {
                errors += KorvaiError(d.pos, "cannot get the jar $name, ${d.maven!!.coordinates}: ${e.message}")
            }
        }

        private fun library(name: String, d: Manifest.Dependency, errors: MutableList<KorvaiError>): Manifest? {
            val file = File(d.file, Manifest.NAME)
            try {
                d.git?.fetch(name)
            } catch (e: GitProblem) {
                errors += KorvaiError(d.pos, "cannot get $name from ${d.git!!.url}: ${e.message}")
                return null
            }
            if (!d.file.isDirectory) errors += KorvaiError(d.pos, "there is no folder ${shown(d.file)}")
            else if (!file.isFile) errors += KorvaiError(d.pos, "${d.git?.url ?: shown(d.file)} is not a project, as it has no ${Manifest.NAME}", if (d.git != null) null else "add one with [project] and name = \"$name\"")
            else try {
                val m = Manifest.read(d.file)
                if (m.name == name) return m
                errors += KorvaiError(d.pos, "the project in ${d.git?.url ?: shown(d.file)} is called ${m.name}, and not $name", "call it ${m.name} here too")
            } catch (e: CompileErrors) {
                errors += e.errors
            }
            return null
        }
    }
}

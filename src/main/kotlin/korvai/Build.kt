package korvai

import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.TreeMap
import java.util.jar.Attributes
import java.util.jar.JarFile
import java.util.jar.JarInputStream
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipEntry

/** Where a native `korvai`, which has no class path, keeps a jar of the classes that a program needs to run. */
private const val RUNTIME = "/korvai/runtime.jar"

/**
 * What native-image has to be told besides. It would otherwise settle for how long to remember the addresses of hosts
 * while it builds, and a node that looks for others sets that when it starts.
 */
private const val NATIVE_ARGS = "--initialize-at-run-time=sun.net.InetAddressCachePolicy"

/** Tells GraalVM's native-image what [Standalone] looks up by name, as it leaves out whatever seems to be unused. */
private fun metadata(modules: List<CompiledModule>, java: List<JavaCall>): String {
    val natives = Natives::class.java.name
    val methods = """{"name": "${'$'}constructors", "parameterTypes": []}, """ +
        listOf("\$init", "\$main").joinToString { """{"name": "$it", "parameterTypes": ["$natives"]}""" }
    val types = modules.map { m ->
        """    {"type": "${m.className}", "methods": [$methods]}"""
    }
    val members = java.flatMap { c -> c.holders.map { it to c } }.groupBy({ it.first }, { it.second })
    val others = java.flatMap { it.classes }.distinct() - members.keys
    return """{
  "reflection": [
${(types + members.map { (holder, calls) -> member(holder, calls) } + others.map { """    {"type": "$it"}""" }).joinToString(",\n")}
  ],
  "resources": [{"glob": "${Standalone.MODULES}"}, {"glob": "${Standalone.NAME}"}, {"glob": "${Standalone.ARGS}"}]
}
"""
}

/** The same for the class [holder], of which [calls] use members. */
private fun member(holder: String, calls: List<JavaCall>): String {
    val (fields, methods) = calls.partition { it.kind == JavaKind.FIELD }
    fun list(items: List<String>) = items.distinct().joinToString(", ", "[", "]")
    val names = list(methods.map { c -> """{"name": "${c.member}", "parameterTypes": ${c.parameterTypes.joinToString(", ", "[", "]") { "\"$it\"" }}}""" })
    return """    {"type": "$holder", "methods": $names, "fields": ${list(fields.map { """{"name": "${it.member}"}""" })}}"""
}

/** The `native-image` command of a GraalVM, or null if there is none to be found. */
private fun nativeImage(): File? {
    val homes = listOf("GRAALVM_HOME", "JAVA_HOME").mapNotNull(System::getenv).map { "$it/bin" }
    val name = if (File.separatorChar == '\\') "native-image.cmd" else "native-image"
    return (homes + System.getenv("PATH").orEmpty().split(File.pathSeparator)).filter { it.isNotEmpty() }.map { File(it, name) }.firstOrNull { it.canExecute() }
}

/** Makes the executable [out] of [main], and returns what went wrong, if anything did. */
fun buildNative(main: Module, prelude: Module, out: File, name: String): String? {
    val command = nativeImage() ?: return "a native executable needs GraalVM for JDK 25.0.3 or later: set GRAALVM_HOME to where it is, or put its native-image on the PATH"
    val dir = Files.createTempDirectory("korvai").toFile()
    try {
        val jar = File(dir, "$name.jar")
        buildJar(main, prelude, jar, name)
        println("building ${out.path} with $command, which takes a minute or so")
        val log = File(dir, "log")
        val process = ProcessBuilder(command.path, "--no-fallback", "-jar", jar.path, "-o", File(dir, "app").path).redirectErrorStream(true).redirectOutput(log).start()
        if (process.waitFor() != 0) return "native-image failed:\n${log.readText().trimEnd()}"
        val made = File(dir, "app").takeIf { it.isFile } ?: File(dir, "app.exe")
        Files.move(made.toPath(), out.absoluteFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return null
    } finally {
        dir.deleteRecursively()
    }
}

/** Where the program in [jar] looks for its libraries. */
internal fun librariesFolder(jar: File) = File(jar.parentFile, jar.name.removeSuffix(".jar") + "-libs")

/** Puts copies of [jars] into [dir], as they are, and returns their names there. */
private fun copy(jars: List<File>, dir: File): List<String> {
    if (jars.isEmpty()) return emptyList()
    dir.mkdirs()
    val names = ArrayList<String>()
    // On macOS and Windows, names that differ only in case are the same file.
    val taken = HashSet<String>()
    for (jar in jars) names += generateSequence(1) { it + 1 }.map { if (it == 1) jar.name else "${jar.name.removeSuffix(".jar")}-$it.jar" }.first { taken.add(it.lowercase()) }
    // Some may be in the folder already, under a name that another one gets. So nothing is written before all is read.
    val contents = jars.map { it.readBytes() }
    for ((name, bytes) in names.zip(contents)) File(dir, name).let { if (!it.isFile || !it.readBytes().contentEquals(bytes)) it.writeBytes(bytes) }
    return names
}

/** Takes the files that a program needs to run, by their paths: this runtime and its libraries. */
private fun runtime(): TreeMap<String, ByteArray> {
    val entries = TreeMap<String, ByteArray>()
    val embedded = Korvai::class.java.getResourceAsStream(RUNTIME)
    if (embedded != null) JarInputStream(embedded).use { jar ->
        for (e in generateSequence { jar.nextJarEntry }) if (!e.isDirectory) entries[e.name] = jar.readBytes()
    } else for (path in System.getProperty("java.class.path").split(File.pathSeparator).map(::File)) when {
        path.isDirectory -> path.walk().filter { it.isFile }.forEach { entries.putIfAbsent(it.relativeTo(path).invariantSeparatorsPath, it.readBytes()) }
        path.isFile -> JarFile(path).use { jar ->
            for (e in jar.entries()) if (!e.isDirectory) entries.putIfAbsent(e.name, jar.getInputStream(e).readBytes())
        }
    }
    // These describe the jars that the classes came from, or are for the compiler.
    entries.keys.removeAll { n ->
        n == JarFile.MANIFEST_NAME || n.endsWith("module-info.class") || n.startsWith("META-INF/maven/") ||
            n.endsWith(".kotlin_module") || n.endsWith(".kotlin_builtins") || n == "korvai/prelude.krv" || n == "korvai/agents.md"
    }
    return entries
}

/** Writes a jar with these files. The same ones make the same jar. */
private fun writeJar(out: File, manifest: Manifest, entries: Map<String, ByteArray>) = JarOutputStream(out.outputStream().buffered()).use { jar ->
    fun put(name: String, write: () -> Unit) {
        jar.putNextEntry(ZipEntry(name).also { it.time = 0 })
        write()
        jar.closeEntry()
    }
    put(JarFile.MANIFEST_NAME) { manifest.write(jar) }
    for ((name, bytes) in entries) put(name) { jar.write(bytes) }
}

/** For native-image, and for a Java program that calls Korvai. */
private fun Manifest.classPath(libraries: List<String>) {
    mainAttributes[Attributes.Name.CLASS_PATH] = libraries.joinToString(" ") { URI(null, null, it, null).rawPath }
}

/**
 * Writes [main] to [out] as a jar that `java -jar` runs, with the runtime in it. The same program makes the same jar. Its
 * libraries go to the [librariesFolder].
 */
fun buildJar(main: Module, prelude: Module, out: File, name: String) {
    val entries = runtime()
    val sources = inOrder(main, prelude)
    val modules = sources.map { it.compiled }
    val program = modules.map { it.className.replace('.', '/') }
    for (m in modules) for ((name, bytes) in m.classes) entries[name.replace('.', '/') + ".class"] = bytes
    // On the JVM the libraries have a class loader of their own, but native-image takes one version of each class.
    val whole = LIBRARIES.filter(main.libraries::have)
    shrink(entries, program + Standalone::class.java.name.replace('.', '/'), whole)
    val dir = librariesFolder(out)
    val libraries = copy(main.libraries.jars, dir).map { "${dir.name}/$it" }
    if (libraries.isNotEmpty()) entries[Standalone.LIBRARIES] = libraries.joinToString("\n").toByteArray()
    entries[Standalone.MODULES] = modules.joinToString("\n") { it.className }.toByteArray()
    entries[Standalone.NAME] = name.toByteArray()
    if (sources.any { it.readsArgs }) entries[Standalone.ARGS] = ByteArray(0)
    entries["META-INF/native-image/korvai/app/reachability-metadata.json"] = metadata(modules, sources.flatMap { m -> m.decls.mapNotNull { (it as? FunDecl)?.java?.call } }).toByteArray()
    entries["META-INF/native-image/korvai/app/native-image.properties"] = "Args = $NATIVE_ARGS\n".toByteArray()

    val manifest = Manifest()
    manifest.mainAttributes.apply {
        this[Attributes.Name.MANIFEST_VERSION] = "1.0"
        this[Attributes.Name.MAIN_CLASS] = Standalone::class.java.name
        if (libraries.isNotEmpty()) {
            manifest.classPath(libraries)
            this[Attributes.Name("Enable-Native-Access")] = "ALL-UNNAMED"
        }
    }
    writeJar(out, manifest, entries)
}

/** Writes [main] to [out] as a jar whose classes Java programs can call, see [JavaApi]. Its libraries go to the [librariesFolder]. */
internal fun buildLibrary(main: Module, prelude: Module, out: File, api: JavaApi) {
    val entries = runtime()
    val (shared, inside) = entries.entries.partition { it.key.startsWith("korvai/library/") }.let { (a, b) -> a.associate { it.toPair() } to b.associate { it.toPair() }.toMutableMap() }
    val modules = inOrder(main, prelude).map { it.compiled }
    for (m in modules) for ((name, bytes) in m.classes) inside[name.replace('.', '/') + ".class"] = bytes
    shrink(inside, modules.map { it.className.replace('.', '/') } + Embedded::class.java.name.replace('.', '/'))
    inside[Standalone.MODULES] = modules.joinToString("\n") { it.className }.toByteArray()
    inside[Embedded.EXPORTS] = api.exports().toByteArray()
    val dir = librariesFolder(out)
    val libraries = copy(main.libraries.jars, dir).map { "${dir.name}/$it" }
    val manifest = Manifest()
    manifest.mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
    if (libraries.isNotEmpty()) manifest.classPath(libraries)
    writeJar(out, manifest, TreeMap(shared + api.files() + inside.mapKeys { api.folder + it.key }))
}

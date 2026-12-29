package korvai

import java.io.File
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

/** Whether this is a native executable, which cannot load classes that were compiled after it was built. */
val isNative = System.getProperty("org.graalvm.nativeimage.imagecode") != null

/** Tells GraalVM's native-image what [Standalone] looks up by name, as it leaves out whatever seems to be unused. */
private fun metadata(modules: List<CompiledModule>, java: List<JavaCall>): String {
    val natives = Natives::class.java.name
    val methods = """{"name": "${'$'}constructors", "parameterTypes": []}, """ +
        listOf("\$init", "\$main").joinToString { """{"name": "$it", "parameterTypes": ["$natives"]}""" }
    val types = modules.mapIndexed { i, m ->
        // The runtime needs the prelude's Fail for its own errors.
        val fields = if (i == 0) """, "fields": [{"name": "op${'$'}Fail${'$'}fail"}]""" else ""
        """    {"type": "${m.className}", "methods": [$methods]$fields}"""
    }
    val members = java.flatMap { c -> c.holders.map { it to c } }.groupBy({ it.first }, { it.second })
    val others = java.flatMap { it.classes }.distinct() - members.keys
    return """{
  "reflection": [
${(types + members.map { (holder, calls) -> member(holder, calls) } + others.map { """    {"type": "$it"}""" }).joinToString(",\n")}
  ],
  "resources": [{"glob": "${Standalone.MODULES}"}, {"glob": "${Standalone.NAME}"}]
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

/** Writes [main] to [out] as a jar that `java -jar` runs, with the runtime in it. The same program makes the same jar. */
fun buildJar(main: Module, prelude: Module, out: File, name: String) {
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
            n.endsWith(".kotlin_module") || n.endsWith(".kotlin_builtins") || n == "korvai/prelude.krv"
    }

    val sources = inOrder(main, prelude)
    val modules = sources.map { it.compiled }
    val program = modules.map { it.className.replace('.', '/') }
    for (m in modules) for ((name, bytes) in m.classes) entries[name.replace('.', '/') + ".class"] = bytes
    shrink(entries, program + Standalone::class.java.name.replace('.', '/'))
    entries[Standalone.MODULES] = modules.joinToString("\n") { it.className }.toByteArray()
    entries[Standalone.NAME] = name.toByteArray()
    entries["META-INF/native-image/korvai/app/reachability-metadata.json"] = metadata(modules, sources.flatMap { m -> m.decls.mapNotNull { (it as? FunDecl)?.java?.call } }).toByteArray()
    entries["META-INF/native-image/korvai/app/native-image.properties"] = "Args = $NATIVE_ARGS\n".toByteArray()

    val manifest = Manifest()
    manifest.mainAttributes.apply {
        this[Attributes.Name.MANIFEST_VERSION] = "1.0"
        this[Attributes.Name.MAIN_CLASS] = Standalone::class.java.name
        this[Attributes.Name("Add-Exports")] = "java.base/jdk.internal.vm"
    }
    JarOutputStream(out.outputStream().buffered()).use { jar ->
        fun put(name: String, write: () -> Unit) {
            jar.putNextEntry(ZipEntry(name).also { it.time = 0 })
            write()
            jar.closeEntry()
        }
        put(JarFile.MANIFEST_NAME) { manifest.write(jar) }
        for ((name, bytes) in entries) put(name) { jar.write(bytes) }
    }
}

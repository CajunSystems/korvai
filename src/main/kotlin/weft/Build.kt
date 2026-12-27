package weft

import java.io.File
import java.util.TreeMap
import java.util.jar.Attributes
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipEntry

/** Writes [main] to [out] as a jar that `java -jar` runs, with the runtime in it. The same program makes the same jar. */
fun buildJar(main: Module, prelude: Module, out: File, name: String) {
    val entries = TreeMap<String, ByteArray>()
    for (path in System.getProperty("java.class.path").split(File.pathSeparator).map(::File)) when {
        path.isDirectory -> path.walk().filter { it.isFile }.forEach { entries.putIfAbsent(it.relativeTo(path).invariantSeparatorsPath, it.readBytes()) }
        path.isFile -> JarFile(path).use { jar ->
            for (e in jar.entries()) if (!e.isDirectory) entries.putIfAbsent(e.name, jar.getInputStream(e).readBytes())
        }
    }
    // These describe the jars that the classes came from.
    entries.keys.removeAll { it == JarFile.MANIFEST_NAME || it.endsWith("module-info.class") }

    val modules = inOrder(main, prelude).map { it.compiled }
    for (m in modules) entries[m.className.replace('.', '/') + ".class"] = m.bytes
    entries[Standalone.MODULES] = modules.joinToString("\n") { it.className }.toByteArray()
    entries[Standalone.NAME] = name.toByteArray()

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

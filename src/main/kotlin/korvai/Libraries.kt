package korvai

import java.io.File
import java.io.IOException
import java.lang.classfile.ClassFile
import java.lang.classfile.ClassFile.ACC_PUBLIC
import java.lang.classfile.ClassFile.ACC_STATIC
import java.lang.constant.ClassDesc
import java.lang.constant.MethodTypeDesc
import java.lang.invoke.MethodHandles
import java.net.URLClassLoader
import java.util.jar.JarFile

/** The [jars] whose classes a program can use, besides those of the JDK. */
class Libraries(val jars: List<File>) {
    internal val classes = JavaClasses(jars)
    internal val loader by lazy { if (jars.isEmpty()) null else LibraryLoader(jars) }

    /** Whether one of them has classes below the folder [path]. */
    fun have(path: String) = jars.any { f -> JarFile(f).use { jar -> jar.stream().anyMatch { it.name.startsWith(path) && it.name.endsWith(".class") } } }

    companion object {
        val NONE = Libraries(emptyList())

        /** Why [f] is no jar. */
        internal fun wrong(f: File): String? = if (f.isDirectory) "$f is a folder" else if (!f.exists()) "no such file: $f" else try {
            JarFile(f).close()
            null
        } catch (e: IOException) {
            "$f is not a jar: ${e.message}"
        }

        /** Reads class paths as the JVM takes them, where `lib/`+`*` means all jars in `lib`. */
        fun of(paths: List<String>): Libraries {
            val jars = paths.flatMap { it.split(File.pathSeparator) }.filter { it.isNotEmpty() }.flatMap { p ->
                if (File(p).name != "*") return@flatMap listOf(File(p))
                val dir = File(p).absoluteFile.parentFile
                dir.listFiles { f -> f.isFile && f.extension.lowercase() == "jar" }?.sorted() ?: throw Panic("--class-path: there is no folder $dir", null)
            }
            for (f in jars) {
                if (f.isDirectory) throw Panic("--class-path: $f is a folder; name jars, or all that are in it with $f${File.separator}*", null)
                wrong(f)?.let { throw Panic("--class-path: $it", null) }
            }
            return if (jars.isEmpty()) NONE else Libraries(jars.distinctBy { it.canonicalFile })
        }
    }
}

/**
 * Loads the classes of [jars], which see the JDK and each other but nothing of Korvai: a library may need another version
 * of Kotlin's own library than the one that is here.
 */
class LibraryLoader(
    jars: List<File>,
    /** Where a Java program has them already, if it is one that calls Korvai. */
    parent: ClassLoader = getPlatformClassLoader(),
) : URLClassLoader(jars.map { it.toURI().toURL() }.toTypedArray(), parent) {
    /**
     * Looks up methods as a class of the libraries would. Some methods of the JDK ask who calls them, such as
     * `DriverManager.getConnection`, which only offers the drivers that its caller can see.
     */
    internal val lookup: MethodHandles.Lookup by lazy {
        val type = MethodTypeDesc.of(ClassDesc.of(MethodHandles.Lookup::class.java.name))
        val bytes = ClassFile.of().build(ClassDesc.of(CALLER)) { c ->
            c.withFlags(ACC_PUBLIC)
            c.withMethodBody("lookup", type, ACC_PUBLIC or ACC_STATIC) { it.invokestatic(ClassDesc.of(MethodHandles::class.java.name), "lookup", type).areturn() }
        }
        defineClass(CALLER, bytes, 0, bytes.size).getMethod("lookup").invoke(null) as MethodHandles.Lookup
    }

    private companion object {
        const val CALLER = "korvai.Caller"
    }
}

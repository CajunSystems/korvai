package korvai

import java.io.File
import java.io.IOException
import java.lang.classfile.Attributes
import java.lang.classfile.ClassFile
import java.util.zip.ZipFile

/** Where the class files of the JDK come from. */
internal interface Jdk {
    /** The class file at [path], such as `java/net/URI.class`, whose package is [pack]. */
    fun read(pack: String, path: String): ByteArray?

    /** Whether every module can use [pack]. */
    fun isExported(pack: String): Boolean

    /** The JDK that this runs on. */
    object Running : Jdk {
        private val modules = ModuleLayer.boot().modules().flatMap { m -> m.packages.map { it to m } }.toMap()
        override fun read(pack: String, path: String) = modules[pack]?.getResourceAsStream(path)?.use { it.readBytes() }
        override fun isExported(pack: String) = modules[pack]?.isExported(pack) == true
    }

    /**
     * What the file `lib/ct.sym` of a JDK says about Java [RELEASE], as `javac --release` reads it: a zip file with the classes that programs can
     * use, without their code. The name of a folder says which releases it is for, with a digit or letter for each. So `OP/java.base/java/net/URI.sig`
     * is that class in 24 and 25. A newer JDK has the older releases too, so what a program can use does not depend on the JDK.
     */
    class Symbols(file: File) : Jdk {
        private val zip = ZipFile(file)
        private val entries = HashMap<String, String>()
        private val exported = HashSet<String>()

        /** Whether it knows Java [RELEASE]. */
        val isUsable get() = entries.isNotEmpty()

        init {
            try {
                read()
            } catch (e: Exception) {
                zip.close()
                // Whatever the parser or the zip file throws.
                throw IOException("it is damaged: $e", e)
            }
            if (!isUsable) zip.close()
        }

        private fun read() {
            for (e in zip.entries()) {
                val (releases, module, path) = e.name.split('/', limit = 3).takeIf { it.size == 3 } ?: continue
                // A program gets modules that are still being tried out only if it is started with an option.
                if (LETTER !in releases || !path.endsWith(".sig") || module.startsWith("jdk.incubator.")) continue
                if (path == "module-info.sig") export(e.name) else entries[path] = e.name
            }
        }

        private fun bytes(entry: String) = zip.getInputStream(zip.getEntry(entry)).use { it.readBytes() }

        private fun export(module: String) {
            val exports = ClassFile.of().parse(bytes(module)).findAttribute(Attributes.module()).orElseThrow().exports()
            for (e in exports) if (e.exportsTo().isEmpty()) exported += e.exportedPackage().asSymbol().name()
        }

        override fun read(pack: String, path: String) = entries[path.removeSuffix(".class") + ".sig"]?.let(::bytes)
        override fun isExported(pack: String) = pack in exported
    }

    companion object {
        private const val RELEASE = 25
        private val LETTER = Character.forDigit(RELEASE, 36).uppercaseChar()

        fun find(): Jdk = if (isNative) installed(System.getenv()) else Running

        /** That of a JDK on this computer, for an executable, which has no classes to look at. */
        fun installed(environment: Map<String, String>): Symbols {
            val homes = listOf("JAVA_HOME", "GRAALVM_HOME").mapNotNull(environment::get).filter { it.isNotEmpty() }.map(::File)
            val onPath = environment["PATH"].orEmpty().split(File.pathSeparator).filter { it.isNotEmpty() }
                .flatMap { listOf(File(it, "java"), File(it, "java.exe")) }.filter { it.canExecute() }
                // It can be a link to the one in the JDK.
                .mapNotNull { it.canonicalFile.parentFile?.parentFile }
            var problem = ""
            for (home in homes + onPath) {
                val file = File(home, "lib/ct.sym")
                if (!file.isFile) continue
                val why = try {
                    Symbols(file).let { if (it.isUsable) return it }
                    "$home is older"
                } catch (e: IOException) {
                    "cannot read $file: ${e.message}"
                }
                if (problem.isEmpty()) problem = " ($why)"
            }
            throw NoJdk("a native korvai looks up the classes of Java in a JDK $RELEASE or later, and there is none$problem", "set JAVA_HOME to where it is")
        }
    }
}

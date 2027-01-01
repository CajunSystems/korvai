package korvai

import java.io.File
import java.lang.classfile.Attributes
import java.lang.classfile.ClassModel
import java.lang.reflect.AccessFlag
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/** What a native `korvai` reads about the classes of the JDK is what a JVM says about them. */
class JdkSymbolsTest {
    private val home = System.getProperty("java.home")

    private fun installed(vararg environment: Pair<String, String>) = Jdk.installed(mapOf(*environment))

    /** All that a declaration can depend on. */
    private fun describe(classes: JavaClasses, name: String): Set<String> {
        val out = sortedSetOf<String>()
        val seen = HashSet<String>()
        fun members(c: ClassModel) {
            for (m in c.methods()) if (m.flags().has(AccessFlag.PUBLIC) && !m.flags().has(AccessFlag.SYNTHETIC)) out += listOf(
                m.methodName(), m.methodType(), m.flags().has(AccessFlag.STATIC), m.flags().has(AccessFlag.VARARGS),
                m.findAttribute(Attributes.signature()).map { it.signature().stringValue() }, m.findAttribute(Attributes.exceptions()).map { e -> e.exceptions().map { it.asInternalName() } },
            ).joinToString(" ")
            for (f in c.fields()) if (f.flags().has(AccessFlag.PUBLIC)) out += listOf(
                f.fieldName(), f.fieldType(), f.flags().has(AccessFlag.STATIC), f.findAttribute(Attributes.signature()).map { it.signature().stringValue() },
            ).joinToString(" ")
        }
        fun visit(n: String) {
            if (!seen.add(n)) return
            val c = classes.get(n)
            out += "$n: " + if (c == null) "not there" else "${c.supers} ${c.interfaces} ${c.isAbstract} ${c.isInterface}"
            if (c == null) return
            members(c.model)
            (c.supers + c.interfaces).forEach(::visit)
        }
        visit(name)
        return out
    }

    @Test
    fun `it knows the same classes with the same members`() {
        val symbols = installed("JAVA_HOME" to home)
        val here = JavaClasses(emptyList(), Jdk.Running)
        val there = JavaClasses(emptyList(), symbols)
        val root = FileSystems.getFileSystem(URI("jrt:/")).getPath("/modules")
        var compared = 0
        for (m in ModuleLayer.boot().modules()) for (pack in m.packages) {
            // Swing's way into other toolkits, which javac does not offer either.
            if (pack == "jdk.swing.interop") continue
            if (Runtime.version().feature() == 25) assertEquals(m.isExported(pack), symbols.isExported(pack), pack)
            if (!m.isExported(pack)) continue
            val names = Files.list(root.resolve(m.name).resolve(pack.replace('.', '/'))).use { fs -> fs.map { it.fileName.toString() }.filter { it.endsWith(".class") }.toList() }
            for (name in names.map { "$pack.${it.removeSuffix(".class")}" }) {
                val public = here.isPublic(here.get(name)!!)
                // It always knows Java 25. A newer JDK has more, and some of it is different.
                if (Runtime.version().feature() > 25) {
                    if (public && there.get(name)?.let(there::isPublic) == true) compared++
                    continue
                }
                assertEquals(public, there.get(name)?.let(there::isPublic) == true, name)
                if (!public) continue
                assertEquals(describe(here, name), describe(there, name), name)
                compared++
            }
        }
        assertTrue(compared > 4000, "only $compared")
        assertEquals(false, symbols.isExported("jdk.incubator.vector"))
    }

    @Test
    fun `it says which JDK it needs`(@TempDir dir: File) {
        fun problem(vararg environment: Pair<String, String>) = assertFailsWith<NoJdk> { installed(*environment) }.msg
        val none = "a native korvai looks up the classes of Java in a JDK 25 or later, and there is none"
        assertEquals(none, problem())
        assertEquals(none, problem("JAVA_HOME" to "", "PATH" to dir.path))
        val lib = File(dir, "lib").also { it.mkdir() }
        val file = File(lib, "ct.sym")
        file.writeText("not a zip file")
        assertContains(problem("JAVA_HOME" to dir.path), "$none (cannot read $file: ")
        ZipOutputStream(file.outputStream()).use { it.putNextEntry(ZipEntry("NO/java.base/java/lang/Object.sig")) }
        assertEquals("$none ($dir is older)", problem("JAVA_HOME" to dir.path))
        ZipOutputStream(file.outputStream()).use {
            it.putNextEntry(ZipEntry("P/java.base/module-info.sig"))
            it.write(ByteArray(40))
        }
        assertContains(problem("JAVA_HOME" to dir.path), "$none (cannot read $file: it is damaged: ")
        // Another one will do.
        assertTrue(installed("JAVA_HOME" to dir.path, "GRAALVM_HOME" to home).isUsable)
        assertTrue(installed("PATH" to "$dir${File.pathSeparator}$home/bin").isUsable)
    }
}

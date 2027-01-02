package korvai

import java.io.File
import java.lang.classfile.ClassFile
import java.lang.classfile.Opcode
import java.lang.classfile.instruction.FieldInstruction
import java.lang.classfile.instruction.InvokeDynamicInstruction
import java.lang.classfile.instruction.InvokeInstruction
import java.lang.classfile.instruction.NewObjectInstruction
import java.lang.classfile.instruction.TypeCheckInstruction
import java.lang.constant.DirectMethodHandleDesc
import java.net.URLClassLoader
import java.util.jar.JarFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/** What `korvai build` leaves out of a jar, and that nothing in it is missing then. */
class ShrinkTest {
    private val static = setOf(DirectMethodHandleDesc.Kind.STATIC, DirectMethodHandleDesc.Kind.INTERFACE_STATIC)

    private fun build(dir: File): File {
        val source = File("examples/cluster-work.krv")
        return File(dir, "app.jar").also { buildJar(Korvai.load(source.path, source.readText()), Korvai.prelude, it, "app") }
    }

    /**
     * Follows every instruction in the jar to what it refers to, with nothing but the jar and the JDK to load from. This
     * finds what is missing even where no test would run the code.
     */
    @Test
    fun `all that the classes in a jar refer to is there`(@TempDir dir: File) {
        val jar = build(dir)
        val missing = sortedSetOf<String>()
        URLClassLoader(arrayOf(jar.toURI().toURL()), ClassLoader.getPlatformClassLoader()).use { loader ->
            fun load(name: String): Class<*>? = try {
                Class.forName(name.replace('/', '.'), false, loader)
            } catch (_: ClassNotFoundException) {
                null
            }

            /** [c] and all that it inherits from. */
            fun family(c: Class<*>): Sequence<Class<*>> = sequenceOf(c) + (listOfNotNull(c.superclass) + c.interfaces).asSequence().flatMap(::family)

            /** Notes what is missing of the class [owner] or, if it is given, its static function [name] of [type]. */
            fun check(here: String, owner: String, name: String? = null, type: String = "") {
                if (owner.startsWith("[")) return
                val c = load(owner)
                if (c == null) missing += "$here needs $owner"
                else if (name != null && family(c).none { f -> f.declaredMethods.any { it.name == name && it.toType() == type } }) missing += "$here needs $owner.$name$type"
            }
            JarFile(jar).use { files ->
                for (e in files.entries()) if (e.name.endsWith(".class")) {
                    val model = ClassFile.of().parse(files.getInputStream(e).readBytes())
                    val here = model.thisClass().asInternalName()
                    // This also loads the types of its functions.
                    load(here)!!.declaredMethods
                    load(here)!!.declaredFields
                    for (m in model.methods()) m.code().ifPresent { code ->
                        for (i in code) when (i) {
                            is InvokeInstruction ->
                                check(here, i.owner().asInternalName(), i.name().stringValue().takeIf { i.opcode() == Opcode.INVOKESTATIC }, i.type().stringValue())
                            is InvokeDynamicInstruction -> for (h in i.bootstrapArgs()) if (h is DirectMethodHandleDesc && !h.owner().isArray)
                                check(here, h.owner().descriptorString().removeSurrounding("L", ";"), h.methodName().takeIf { h.kind() in static }, h.lookupDescriptor())
                            is FieldInstruction -> check(here, i.owner().asInternalName())
                            is NewObjectInstruction -> check(here, i.className().asInternalName())
                            is TypeCheckInstruction -> check(here, i.type().asInternalName())
                            else -> Unit
                        }
                    }
                }
            }
        }
        assertEquals("", missing.joinToString("\n"))
    }

    private fun java.lang.reflect.Method.toType() = parameterTypes.joinToString("", "(", ")") { it.descriptorString() } + returnType.descriptorString()

    @Test
    fun `a jar has no compiler in it`(@TempDir dir: File) {
        val jar = build(dir)
        val names = JarFile(jar).use { j -> j.entries().asSequence().map { it.name }.toSet() }
        for (c in listOf("Main", "Korvai", "Checker", "Parser", "Interpreter", "Emit", "Format")) assertTrue("korvai/$c.class" !in names, c)
        assertTrue("korvai/MainKt.class" !in names && "korvai/prelude.krv" !in names)
        // It would be 3 MB with all in it. If this fails, something in the runtime has begun to use much more. The prelude is always there
        // as a whole: files in memory have added 40 kB. Asking the rules of records has added 10 kB, HTTP 17 kB, patterns 18 kB, dates 27 kB,
        // and errors with types and what goes past a handler a few more. Arguments and the environment have added 4 kB, and what
        // `Option`, `exit` and `par` can do 7 kB, as each function that can pause has a class of its own for that. Since a recursion and all
        // that calls a function value can pause, 14 kB more. The HTTP server has added 50 kB,
        // storms in simulated clusters 6 kB, JSON in generic functions 5 kB, a clean end of programs about as much, and
        // metrics with the events for Flight Recorder 15 kB. Syncing files and the disk whose power can go have added 66 kB.
        // That handlers take turns with each other has added 4 kB.
        assertTrue(jar.length() < 1_950_000, "${jar.length()} bytes")
    }
}

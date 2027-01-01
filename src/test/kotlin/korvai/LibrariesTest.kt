package korvai

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/** Programs that use jars which `--class-path` names. */
class LibrariesTest {
    private companion object {
        /** One for all tests, as `DriverManager` looks for drivers only once in a JVM. */
        val H2 by lazy { Libraries(listOf(File(System.getProperty("korvai.h2")))) }
    }

    @TempDir
    lateinit var dir: File

    /** Compiles [sources], which are Java, to a jar that also has the files [others]. */
    private fun jar(name: String, sources: Map<String, String>, others: Map<String, String> = emptyMap(), using: List<File> = emptyList()): File {
        val src = File(dir, "$name-src").also { it.mkdirs() }
        val out = File(dir, "$name-out").also { it.mkdirs() }
        val files = sources.map { (path, text) -> File(src, path).also { it.parentFile.mkdirs(); it.writeText(text) }.path }
        val options = listOf("-d", out.path, "-cp", using.joinToString(File.pathSeparator) { it.path })
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, *(options + files).toTypedArray()))
        val jar = File(dir, name).also { it.parentFile.mkdirs() }
        JarOutputStream(jar.outputStream()).use { j ->
            fun put(path: String, bytes: ByteArray) {
                j.putNextEntry(ZipEntry(path))
                j.write(bytes)
                j.closeEntry()
            }
            out.walk().filter { it.isFile }.forEach { put(it.relativeTo(out).invariantSeparatorsPath, it.readBytes()) }
            others.forEach { (path, text) -> put(path, text.toByteArray()) }
        }
        return jar
    }

    private fun shapes() = jar(
        "shapes.jar",
        mapOf(
            "shapes/Shape.java" to "package shapes; public interface Shape { double area(); default String about() { return getClass().getSimpleName() + \" \" + area(); } }",
            "shapes/Square.java" to "package shapes; public class Square implements Shape { final double a; public Square(double a) { this.a = a; } public double area() { return a * a; } " +
                "public static Shape bigger(Shape x, Shape y) { return x.area() > y.area() ? x : y; } public static class Unit extends Square { public Unit() { super(1); } } }",
            // As logging and database libraries find their parts.
            "shapes/Finder.java" to "package shapes; import java.util.*; public class Finder { public static List<String> all() { var out = new ArrayList<String>(); " +
                "for (var s : ServiceLoader.load(Shape.class)) out.add(s.about()); return out; } }",
        ),
        mapOf("META-INF/services/shapes.Shape" to "shapes.Square\$Unit\n"),
    )

    private val program = """
        extern type Shape = "shapes.Shape"
        extern type Square = "shapes.Square"
        extern "shapes.Square" {
          fun square(a: Double): Square / {Blocking} = "new"
          fun bigger(a: Square, b: Square): Shape / {Blocking}
        }
        extern "shapes.Shape" { fun about(s: Shape): String / {Blocking} }
        extern "shapes.Finder" { fun all(): List[String] / {Blocking} }
        extern type Class = "java.lang.Class"
        extern "java.lang.Class" {
          // Looks where the class that calls it is from.
          fun forName(name: String): Class / {Blocking, Fail[JavaError]}
          fun getSimpleName(c: Class): String / {Blocking}
        }
        fun main() = {
          println(bigger(square(2.0), square(3.0)).about())
          println(all().toString)
          println(recover({ forName("shapes.Square").getSimpleName() }) { e -> e.toString })
          // Nothing of Korvai is in the way of a library.
          println(recover({ forName("korvai.Natives").getSimpleName() }) { e -> "no " + e.message })
        }
    """.trimIndent()

    private val printed = "Square 9.0\n[\"Unit 1.0\"]\nSquare\nno korvai.Natives"

    private fun load(source: String, vararg jars: File) = Korvai.load("test.krv", source, libraries = Libraries(jars.toList()))

    private fun run(source: String, vararg jars: File): String {
        val out = ByteArrayOutputStream()
        program(load(source, *jars), Host(PrintStream(out))).runMain()
        return out.toString().trim()
    }

    /** Runs a jar from another folder than its own, and gives its exit code and what it prints. */
    private fun runJar(jar: File): Pair<Int, String> {
        val p = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, "-jar", jar.absolutePath).directory(File("/")).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().decodeToString().lines().filter { !it.startsWith("Picked up") }.joinToString("\n").trim()
        return p.waitFor() to out
    }

    private fun runWithH2(source: String): String {
        val out = ByteArrayOutputStream()
        program(Korvai.load("test.krv", source, libraries = H2), Host(PrintStream(out))).runMain()
        return out.toString().trim()
    }

    private fun errors(source: String, vararg jars: File) = assertFailsWith<CompileErrors> { load(source, *jars) }.errors

    @Test
    fun `a program calls a library`() = assertEquals(printed, run(program, shapes()))

    @Test
    fun `the stock example, with a database`() {
        val source = File("examples/stock.krv").readText()
        val served = runWithH2(source).lines()
        assertEquals(listOf("ann", "bob", "cem"), served.map { Regex("ann|bob|cem").find(it)!!.value })
        assertEquals(2, served.count { it.endsWith(" gets tea") })
        assertEquals(1, served.count { it.endsWith(", no tea left") })
        // The tests do without.
        val m = load(source)
        m.tests.forEach(program(m)::runTest)
        run(source).let { assertTrue(it.startsWith("no database: ") && "No suitable driver" in it, it) }
    }

    @Test
    fun `the stock example closes its connections`() {
        // This database is gone as soon as nobody is connected, and only then can the table be made again.
        val source = File("examples/stock.krv").readText().replace("fun main()", "fun shop()") + """
            extern "java.lang.Thread" { fun sleep(ms: Int): Unit / {Blocking, Fail[JavaError]} }
            fun table(c: Connection): Int / {Blocking, Fail[JavaError]} = c.prepare("create table t (n int)").run()
            fun main() = {
              val url = "jdbc:h2:mem:closes"
              println(recover({ connected(url) { c -> { table(c); fail(JavaError([], "failed")) } } }) { e -> e.message })
              println(recover({ timeout(2.seconds) { connected(url) { c -> { table(c); sleep(60_000); "slept" } } }.toString }) { e -> e.message })
              println(recover({ connected(url) { c -> table(c).toString } }) { e -> e.message })
            }
        """.trimIndent()
        assertEquals("failed\nNone\n0", runWithH2(source))
    }

    @Test
    fun `a built program finds its libraries next to it`() {
        val shapes = shapes()
        val other = jar("other/shapes.jar", mapOf("other/A.java" to "package other; public class A { public static int a() { return 1; } }"))
        val app = File(dir, "my app.jar")
        fun build(vararg jars: File) = buildJar(load(program, *jars), Korvai.prelude, app, "app")
        build(shapes, other)
        val libs = File(dir, "my app-libs")
        assertEquals(listOf("shapes-2.jar", "shapes.jar"), libs.list()!!.sorted())
        assertTrue(File(libs, "shapes.jar").readBytes().contentEquals(shapes.readBytes()), "it is copied as it is")
        assertEquals(0 to printed, runJar(app))
        assertEquals("my%20app-libs/shapes.jar my%20app-libs/shapes-2.jar", JarFile(app).use { it.manifest.mainAttributes.getValue("Class-Path") })

        // Again, from what is there now, with the names the other way round.
        val (a, b) = listOf("shapes.jar", "shapes-2.jar").map { File(libs, it).readBytes() }
        build(other, File(libs, "shapes.jar"))
        assertTrue(File(libs, "shapes.jar").readBytes().contentEquals(b))
        assertTrue(File(libs, "shapes-2.jar").readBytes().contentEquals(a))
        assertEquals(0 to printed, runJar(app))

        File(libs, "shapes.jar").delete()
        val (code, out) = runJar(app)
        assertEquals(1, code)
        assertContains(out, "shapes.jar, which my app.jar needs")
    }

    @Test
    fun `names of libraries that differ only in case do not meet in one file`() {
        fun lib(name: String, c: String) = jar(name, mapOf("$c/A.java" to "package $c; public class A { public static String a() { return \"$c\"; } }"))
        val source = "extern \"one.A\" { fun one(): String / {Blocking} = \"a\" }\nextern \"two.A\" { fun two(): String / {Blocking} = \"a\" }\nfun main() = println(one() + two())"
        val app = File(dir, "app.jar")
        buildJar(load(source, lib("x/Lib.jar", "one"), lib("y/lib.jar", "two")), Korvai.prelude, app, "app")
        assertEquals(listOf("Lib.jar", "lib-2.jar"), File(dir, "app-libs").list()!!.sorted())
        assertEquals(0 to "onetwo", runJar(app))
    }

    @Test
    fun `a library can bring its own version of Kotlin's`() {
        val old = jar("old.jar", mapOf("kotlin/KotlinVersion.java" to "package kotlin; public class KotlinVersion { public static String mine() { return \"0.1\"; } }"))
        val source = "extern \"kotlin.KotlinVersion\" { fun mine(): String / {Blocking} }\nfun main() = println(mine())"
        assertEquals("0.1", run(source, old))
        val app = File(dir, "app.jar")
        buildJar(load(source, old), Korvai.prelude, app, "app")
        assertEquals(0 to "0.1", runJar(app))
        // native-image puts all in one place, so then the program's own one has to be whole.
        fun classes(jar: File, path: String) = JarFile(jar).use { j -> j.stream().filter { it.name.startsWith(path) }.count() }
        val small = File(dir, "small.jar")
        buildJar(load(program, shapes()), Korvai.prelude, small, "small")
        assertTrue(classes(app, "kotlin/") > 2 * classes(small, "kotlin/"), "${classes(app, "kotlin/")} and ${classes(small, "kotlin/")}")
        assertEquals(classes(app, "kotlinx/"), classes(small, "kotlinx/"))
    }

    @Test
    fun `all of the JDK is there with libraries too`() = assertEquals(
        // The platform class loader gets this one from that for applications.
        "BLOCK",
        run(
            "extern type Kind = \"com.sun.source.tree.Tree.Kind\"\nextern \"com.sun.source.tree.Tree.Kind\" {\n  fun block(): Kind / {Blocking} = \"BLOCK\"\n  fun name(k: Kind): String / {Blocking}\n}\n" +
                "fun main() = println(block().name())",
            shapes(),
        ),
    )

    @Test
    fun `the thread that runs a program does not keep its libraries`() {
        val before = Thread.currentThread().contextClassLoader
        val shapes = shapes()
        assertEquals(printed, run(program, shapes))
        assertEquals(before, Thread.currentThread().contextClassLoader)
        // Nor does a program without libraries that runs next.
        val source = "extern type T = \"java.lang.Thread\"\nextern type L = \"java.lang.ClassLoader\"\n" +
            "extern \"java.lang.Thread\" {\n  fun current(): T / {Blocking} = \"currentThread\"\n  fun loader(t: T): L / {Blocking} = \"getContextClassLoader\"\n}\n" +
            "extern \"java.lang.ClassLoader\" { fun toString(l: L): String / {Blocking} }\nfun main() = println(current().loader().toString())"
        assertEquals(before.toString(), run(source))
    }

    @Test
    fun `a call puts back what libraries find in its thread, which can be that of a worker`() {
        val module = load("extern type T = \"java.lang.Object\"\nextern \"shapes.Square\" { fun square(a: Double): T / {Blocking} = \"new\" }\nfun main() = ()", shapes())
        val before = Thread.currentThread().contextClassLoader
        val call = (module.values.getValue("square") as FunDecl).java!!.call
        val pos = Pos("", 1, 1)
        call.callBlocking(call.given(arrayOf(1.0), module.libraries.loader, { it }, pos), { it }, pos)
        assertEquals(before, Thread.currentThread().contextClassLoader)
    }

    @Test
    fun `calls that may run code of a library do not hold up a fiber that others need`() {
        // Each looks whether it has the thread of a worker, whose name has its number. That may only be where nobody can need the fiber.
        val slow = jar(
            "slow.jar",
            mapOf(
                "slow/S.java" to "package slow; public class S implements Comparable<S> { static boolean ok = true; static void look() { ok &= Thread.currentThread().getName().equals(\"korvai-call\"); } " +
                    "public S() { look(); } public int compareTo(S s) { look(); return 0; } public boolean equals(Object o) { look(); return true; } public int hashCode() { look(); return 1; } " +
                    "public static java.util.ArrayList<Object> list() { return new java.util.ArrayList<>(java.util.List.of(new S(), new S())); } " +
                    "public static java.util.TreeMap<Object, Object> map() { return new java.util.TreeMap<>((a, b) -> { look(); return 0; }); } " +
                    "public static boolean ok() { look(); return ok; } }",
            ),
        )
        val source = """
            extern type S = "slow.S"
            extern type L = "java.util.ArrayList"
            extern type M = "java.util.TreeMap"
            extern type C = "java.util.Comparator"
            extern "slow.S" {
              fun s(): S / {Blocking} = "new"
              fun list(): L / {Blocking}
              fun map(): M / {Blocking}
              fun ok(): Boolean / {Blocking}
            }
            extern "java.util.ArrayList" {
              fun sort(l: L, c: Option[C]): () / {Java}
              fun contains(l: L, s: S): Boolean / {Java}
              fun size(l: L): Int / {Java}
            }
            extern "java.util.TreeMap" { fun containsKey(m: M, k: String): Boolean / {Java}
              fun put(m: M, k: String, v: String): Option[String] / {Java} }
            effect Up { up(): Int }
            fun main() = handle scope {
              spawn("other") { receive[()](); up(); () }
              val l = list()
              l.sort(None)
              println(l.contains(s()).toString)
              println(l.size().toString)
              val m = map()
              m.put("a", "b")
              println(m.containsKey("c").toString)
              println(ok().toString)
            } with Up { up() -> resume(1) }
        """.trimIndent()
        assertEquals("true\n2\ntrue\ntrue", run(source, slow))
    }

    @Test
    fun `what a collection may do with the objects of a library`() {
        fun quick(o: Any, member: String) = QuickJava.isQuickWithLibraries(member, arrayOf(JavaV(o, "x")))
        for (o in listOf(java.util.HashMap<String, String>(), java.util.LinkedHashMap<String, String>())) {
            assertTrue(quick(o, "get") && quick(o, "containsKey") && quick(o, "size"))
            // Many keys with the same hash go into a tree, which compares them.
            assertTrue(!quick(o, "put") && !quick(o, "putIfAbsent"))
        }
        assertTrue(quick(java.util.HashSet<String>(), "contains") && !quick(java.util.HashSet<String>(), "add"))
        assertTrue(quick(java.util.ArrayList<String>(), "add") && !quick(java.util.ArrayList<String>(), "sort"))
        assertTrue(!quick(java.util.TreeSet<String>(), "contains") && !quick(java.util.PriorityQueue<String>(), "poll"))
        assertTrue(quick(StringBuilder(), "append"))
    }

    @Test
    fun `what is not on the class path is an error`() {
        val source = "extern type T = \"shapes.Nope\""
        errors(source).single().let {
            assertEquals("the JDK has no class shapes.Nope", it.msg)
            assertEquals("if it is from a library, name its jar with --class-path", it.fix)
        }
        assertEquals("neither the JDK nor the class path has a class shapes.Nope", errors(source, shapes()).single().msg)
        assertEquals(null, errors("extern type T = \"java.util.Nope\"").single().fix)
        assertEquals("the class hidden.H is not public", errors("extern type T = \"hidden.H\"", jar("h.jar", mapOf("hidden/H.java" to "package hidden; class H { }"))).single().msg)
    }

    @Test
    fun `a library that lacks another one is a panic where it is called`() {
        val shapes = shapes()
        val more = jar(
            "more.jar",
            mapOf(
                "more/M.java" to "package more; public class M { public static String name() { return new shapes.Square(2).about(); } " +
                    "public static shapes.Shape shape() { return null; } public static int fine() { return 1; } }",
            ),
            using = listOf(shapes),
        )
        val source = "extern type O = \"java.lang.Object\"\nextern \"more.M\" { fun name(): String / {Blocking}\n fun fine(): Int / {Blocking} }\nfun main() = { println(fine().toString); println(name()) }"
        assertEquals("1\nSquare 4.0", run(source, more, shapes))
        assertContains(assertFailsWith<Panic> { run(source, more) }.msg, "java.lang.NoClassDefFoundError: shapes/Square")
        val typed = "extern type S = \"java.lang.Object\"\nextern \"more.M\" { fun shape(): Option[S] / {Blocking} }\nfun main() = println(shape().toString)"
        assertEquals("None", run(typed, more, shapes))
        assertEquals("'shape' cannot call more.M.shape, as there is no class shapes.Shape", assertFailsWith<Panic> { run(typed, more) }.msg)
    }

    @Test
    fun `class paths are read as Java does`() {
        val a = shapes()
        val b = jar("other/b.jar", mapOf("b/B.java" to "package b; public class B { }"))
        fun names(vararg paths: String) = Libraries.of(paths.toList()).jars.map { it.name }
        assertEquals(emptyList(), names())
        assertEquals(listOf("shapes.jar", "b.jar"), names("$a${File.pathSeparator}${b.parent}${File.separator}*"))
        assertEquals(listOf("b.jar", "shapes.jar"), names("$b", "$a", "$b"))
        fun problem(path: String) = assertFailsWith<Panic> { names(path) }.msg
        assertContains(problem("${b.parent}"), "is a folder; name jars, or all that are in it with")
        assertContains(problem("$dir/no.jar"), "no such file")
        assertContains(problem("$dir/no/*"), "there is no folder")
        assertContains(problem(File(dir, "text.jar").also { it.writeText("hello") }.path), "is not a jar")
    }
}

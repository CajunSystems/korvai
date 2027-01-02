package korvai

import java.io.File
import java.nio.file.Files
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The part of TOML that a manifest can have. */
class TomlTest {
    private fun show(v: TomlValue): String = when (v) {
        is TomlValue.Text -> "'${v.text}'"
        is TomlValue.Bool -> "${v.on}"
        is TomlValue.Items -> v.items.joinToString(", ", "[", "]", transform = ::show)
        is TomlValue.Table -> v.entries.entries.joinToString(", ", "{", "}") { "${it.key}: ${show(it.value.second)}" }
    }

    private fun read(text: String) = show(Toml.read("a.toml", text))
    private fun error(text: String) = assertFailsWith<KorvaiError> { Toml.read("a.toml", text) }.run { "${pos.line}:${pos.col} $msg" + (fix?.let { " = $it" } ?: "") }

    @Test
    fun `tables, lists and texts`() {
        assertEquals("{}", read(""))
        assertEquals("{}", read("# only this"))
        assertEquals("{a: 'b', c: {d: true, e: false}}", read("a = \"b\" # x\r\n\r\n[ c ]\r\nd=true\n  e\t= false"))
        assertEquals("{a: ['x', ['y'], []]}", read("a = [ # first\n  \"x\", [\"y\"],\n\n  [], # last\n]"))
        assertEquals("{a: {b: {c: 'x', d: 'y'}}}", read("a = { b.c = \"x\", b.d = 'y' }"))
        assertEquals("{a: {b: {c: 'x'}, d: 'y'}}", read("[a.b]\nc = \"x\"\n[a]\nd = \"y\""))
        assertEquals("{a b: {1-_Z: {}}}", read("\"a b\" = { '1-_Z' = {} }"))
        assertEquals("{a: '\t\"\\\u00e9\uD83D\uDE00#', b: '\\n'}", read("a = \"\\t\\\"\\\\\\u00e9\\U0001F600#\"\nb = '\\n'"))
        assertEquals("{a: 'x'}", read("\uFEFFa = 'x'"))
    }

    @Test
    fun `where a value is`() {
        val t = Toml.read("a.toml", "[a]\n b = { c = 'x' }")
        val (name, b) = (t.entries.getValue("a").second as TomlValue.Table).entries.getValue("b")
        assertEquals("a.toml:2:2 a.toml:2:6", "$name ${b.pos}")
        assertEquals("a.toml:2:12", "${(b as TomlValue.Table).entries.getValue("c").second.pos}")
    }

    @Test
    fun `what is wrong, and where`() {
        assertEquals("1:5 '0.5' is not a text, a list, a table, true or false = put it in quotes: \"0.5\"", error("a = 0.5"))
        assertEquals("2:5 expected a value, but found the end of the line", error("\na = \nb = 'x'"))
        assertEquals("1:2 expected '=' after 'a', but found the end of the file", error("a"))
        assertEquals("1:9 expected the end of the line after the value of 'a', but found 'b'", error("a = 'x' b = 'y'"))
        assertEquals("1:5 this text has no end = add a \"", error("a = \"x\nb = \"y\""))
        assertEquals("2:1 'a' is here twice, first at line 1 = take one of them out", error("a = 'x'\na = 'y'"))
        assertEquals("3:1 [a] is here twice = put all of it in one place", error("[a]\n[b]\n[a]"))
        assertEquals("2:2 'a' is complete already, at line 1 = put all of it in one place", error("a = {}\n[a.b]"))
        assertEquals("3:1 'b' is complete already, at line 1 = put all of it in one place", error("[a.b]\n[a]\nb.c = 'x'"))
        assertEquals("2:2 'a' has a value already, at line 1, so nothing can be in it", error("a = 'x'\n[a.b]"))
        assertEquals("1:1 a manifest has no lists of tables = use one [ ]", error("[[a]]"))
        assertEquals("1:5 a manifest has no texts over several lines = use one \"", error("a = \"\"\"x\"\"\""))
        assertEquals("1:6 there is no '\\q' in a text = write \\\\ for a backslash, or put the text in ' '", error("a = \"\\q\""))
        assertEquals("1:6 this is no character: \\ud800", error("a = \"\\ud800\""))
        assertEquals("1:13 there is no value after this ',' = take the ',' out", error("a = { b='', }"))
        assertEquals("1:11 what starts with '{' has to end on the same line = write it as a table of its own, such as [libraries.name]", error("a = { b=''\n}"))
        for (open in listOf("a = [", "a = ['x'", "a = {", "a = { b", "[a", "[", "a = '", "a = \"\\", "a = \"\\u00")) error(open)
    }
}

/** Projects with a `korvai.toml`: what is found where, and the commands that need no file. */
class ProjectTest {
    private val dir = Files.createTempDirectory("korvai-project").toFile()

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private fun file(path: String, text: String) = File(dir, path).also { it.parentFile.mkdirs(); it.writeText(text) }

    private fun project(name: String, more: String = "", vararg files: Pair<String, String>) {
        file("$name/korvai.toml", "[project]\nname = \"$name\"\n$more")
        for ((path, text) in files) file("$name/$path", text)
    }

    private fun above(name: String) = Project.above(File(dir, name))!!
    private fun clean(s: String) = s.replace(shown(dir) + File.separator, "").replace(dir.path + File.separator, "")
    private fun problems(run: () -> Unit) = assertFailsWith<CompileErrors> { run() }.errors.map { clean("${it.pos}: ${it.msg}" + (it.fix?.let { f -> " = $f" } ?: "")) }
    private fun wrong(name: String) = problems { above(name) }.joinToString("\n")

    private fun load(path: String): Module {
        val f = File(dir, path)
        return Korvai.load(f.path, f.readText(), emptySet(), Libraries.NONE, Project.above(f.parentFile)!!.finder(f) { it.readText() })
    }

    private fun names(m: Module) = inOrder(m, Korvai.prelude).map { it.name + if (it.foreign) "*" else "" }.drop(1)
    private fun wrongIn(path: String) = problems { load(path) }.joinToString("\n")
    private val one = "pub fun one(): Int = 1\n"

    @Test
    fun `all that is wrong in a manifest is said at once`() {
        file("a-b/korvai.toml", "name = 'x'\n[project]\nkorvai = '9.0'\n[libraries]\nX = 'y'\nz = { folder = '../z', git = 'x' }\n[java]\nq = {}\n[build]\ndeny = 'Java'\n")
        assertEquals(
            """
            a-b/korvai.toml:1:1: a manifest has no 'name' = it can have project, libraries, java, build
            a-b/korvai.toml:2:1: the project has no name = add name = "a_b" below [project]
            a-b/korvai.toml:3:10: this project is written for Korvai 9.0, and this one is ${Korvai.VERSION} = update korvai
            a-b/korvai.toml:5:1: 'X' cannot be the name of a project, as imports start with it = call it x
            a-b/korvai.toml:5:5: 'X' has to say where it is, and not only a text = write X = { folder = "..." }
            a-b/korvai.toml:6:24: 'z' is in a folder, so it has no 'git' = take out one of the two
            a-b/korvai.toml:8:1: 'q' does not say where it is = write q = { file = "..." }
            a-b/korvai.toml:10:8: 'deny' has to be a list, and not a text = write deny = ["Java"]
            """.trimIndent(),
            wrong("a-b"),
        )
        file("empty/korvai.toml", "")
        assertEquals("empty/korvai.toml:1:1: this manifest has no [project] = start it with [project] and name = \"empty\"", wrong("empty"))
        file("latin/korvai.toml", "").writeBytes(byteArrayOf(0xE9.toByte()))
        assertEquals("latin/korvai.toml:1:1: this file is not in UTF-8", wrong("latin"))
        // This korvai is built from source. NewProjectTest has what a release takes.
        for ((version, good) in listOf("0.5" to true, "0.4" to true, "0.5.0" to true, "0.5.1" to true, "0.6" to true, "0.7" to false, "1.0" to false, "5" to false, "0.x" to false, "-1.0" to false)) {
            file("v/korvai.toml", "[project]\nname = 'v'\nkorvai = '$version'")
            if (good) above("v") else wrong("v")
        }
        for (name in listOf("with", "prelude", "a.b", "", "1a", "Ab")) {
            file("n/korvai.toml", "[project]\nname = '$name'")
            assertContains(wrong("n"), "a project", message = name)
        }
    }

    @Test
    fun `a manifest is looked for in all folders above`() {
        assertNull(Project.above(dir))
        project("a", "", "src/x/y/z.krv" to one)
        assertEquals("a", above("a/src/x/y").name)
        assertEquals(listOf("z.krv"), above("a").files().map { it.name })
        // The nearest one counts.
        file("a/src/x/korvai.toml", "[project]\nname = 'inner'")
        assertEquals("inner", above("a/src/x/y").name)
    }

    @Test
    fun `modules of libraries have the name of theirs in front`() {
        project("text", "", "src/trim.krv" to one)
        project("csv", "[libraries]\ntext = { folder = '../text' }", "src/csv.krv" to "import write.{two}\npub fun one(): Int = two()", "src/write.krv" to "import text.trim.{one}\npub fun two(): Int = one() + one()", "src/deep/er.krv" to one)
        project("app", "[libraries]\ncsv = { folder = '../csv' }", "src/main.krv" to "import csv.{one}\nimport csv.write.{two}\nimport write.{three}\nimport csv.deep.er.{one}\nfun main() = ()".replace("import csv.deep.er.{one}\n", ""), "src/write.krv" to "import csv.deep.er.{one}\npub fun three(): Int = one()")
        assertEquals("[text.trim*, csv.write*, csv*, csv.deep.er*, write, ]", names(load("app/src/main.krv")).toString())
        // As the library itself sees them.
        assertEquals("[text.trim*, write, ]", names(load("csv/src/csv.krv")).toString())
        // The module that is called like the library is one module, whichever way it is named.
        file("app/src/both.krv", "import csv.{one}\nimport csv.csv.{one}")
        assertEquals("[text.trim*, csv.write*, csv*, ]", names(load("app/src/both.krv")).toString())
    }

    @Test
    fun `files outside of src see what is next to them, and the project by its name`() {
        project("app", "", "src/app.krv" to "import part.{one}\npub fun two(): Int = one() + 1", "src/part.krv" to one, "examples/x.krv" to "import app.{two}\nimport app.part.{one}\nimport help.{h}", "examples/help.krv" to "pub fun h(): Int = 1")
        assertEquals("[app.part, app, help, ]", names(load("app/examples/x.krv")).toString())
        file("app/src/y.krv", "import app.part.{one}")
        assertEquals("app/src/y.krv:1:1: there is no module app.part (looked for app/part.krv) = in the project itself, leave out 'app.'", wrongIn("app/src/y.krv"))
        file("app/examples/app/part.krv", one)
        assertEquals("app/examples/x.krv:2:1: app.part could be app/examples/app/part.krv or from the library app = rename the file, or its folder", wrongIn("app/examples/x.krv"))
    }

    @Test
    fun `imports that lead nowhere`() {
        project("text", "", "src/trim.krv" to one)
        project("csv", "[libraries]\ntext = { folder = '../text' }", "src/write.krv" to one)
        project("app", "[libraries]\ncsv = { folder = '../csv' }", "src/a.krv" to "import csv.read.{one}", "src/b.krv" to "import csv.{one}", "src/c.krv" to "import text.trim.{one}", "src/d.krv" to "import no.{one}")
        assertEquals("app/src/a.krv:1:1: the library csv has no module csv.read (looked for csv/src/read.krv) = it has csv.write", wrongIn("app/src/a.krv"))
        assertEquals("app/src/b.krv:1:1: the library csv has no module csv (looked for csv/src/csv.krv) = it has csv.write", wrongIn("app/src/b.krv"))
        assertEquals("app/src/c.krv:1:1: there is no module text.trim (looked for text/trim.krv) = if the library text is meant, add it to app/korvai.toml, as only another library names it", wrongIn("app/src/c.krv"))
        assertEquals("app/src/d.krv:1:1: there is no module no (looked for no.krv)", wrongIn("app/src/d.krv"))
    }

    @Test
    fun `own files with the name of a library`() {
        project("text", "", "src/trim.krv" to one)
        project("csv", "[libraries]\ntext = { folder = '../text' }", "src/csv.krv" to "import text.trim.{one}\npub fun two(): Int = one()")
        project("app", "[libraries]\ncsv = { folder = '../csv' }", "src/csv.krv" to one, "src/a.krv" to "import csv.{one}", "src/text/trim.krv" to one, "src/b.krv" to "import text.trim.{one}\nimport mid.{two}", "src/mid.krv" to "pub fun two(): Int = 2")
        assertEquals("app/src/a.krv:1:1: csv could be app/src/csv.krv or from the library csv = rename the file, or its folder", wrongIn("app/src/a.krv"))
        // A library that only another one names does not get in the way, until both are in one program.
        assertEquals("[text.trim, mid, ]", names(load("app/src/b.krv")).toString())
        File(dir, "app/src/csv.krv").delete()
        file("app/src/mid.krv", "import csv.{two}")
        assertEquals("csv/src/csv.krv:1:1: app/src/text/trim.krv and text/src/trim.krv would both be the module text.trim = rename one of the files, or its folder", wrongIn("app/src/b.krv"))
    }

    @Test
    fun `a name is one library in all of a program`() {
        for (v in listOf("old", "new")) file("$v/korvai.toml", "[project]\nname = 'text'").also { file("$v/src/text.krv", "pub fun which(): String = \"$v\"") }
        project("csv", "[libraries]\ntext = { folder = '../old' }", "src/csv.krv" to "import text.{which}\npub fun w(): String = which()")
        project("mail", "[libraries]\ntext = { folder = '../new' }", "src/mail.krv" to "")
        project("app", "[libraries]\ncsv = { folder = '../csv' }\nmail = { folder = '../mail' }")
        assertEquals("mail/korvai.toml:4:19: two libraries called text: csv needs old, and mail needs new = say in app/korvai.toml which one to use", wrong("app"))
        // What the project itself says wins, also over those that come before.
        project("app", "[libraries]\ncsv = { folder = '../csv' }\nmail = { folder = '../mail' }\ntext = { folder = '../new' }", "src/a.krv" to "import csv.{w}")
        val lib = inOrder(load("app/src/a.krv"), Korvai.prelude).first { it.name == "text" }
        assertContains((lib.decls[0] as FunDecl).pos.file, "new")
        // The same folder is no conflict, however it is written.
        project("mail", "[libraries]\ntext = { folder = '../mail/../old/.' }")
        project("app", "[libraries]\ncsv = { folder = '../csv' }\nmail = { folder = '../mail' }")
        above("app")
    }

    @Test
    fun `libraries that are not there, or are others`() {
        project("other")
        file("plain/x.krv", "")
        file("broken/korvai.toml", "[project")
        project("app", "[libraries]\nno = { folder = '../no' }\nplain = { folder = '../plain' }\nmine = { folder = '../other' }\nbroken = { folder = '../broken' }")
        assertEquals(
            """
            app/korvai.toml:4:17: there is no folder no
            app/korvai.toml:5:20: plain is not a project, as it has no korvai.toml = add one with [project] and name = "plain"
            app/korvai.toml:6:19: the project in other is called other, and not mine = call it other here too
            broken/korvai.toml:1:9: expected ']' after the name of a table, but found the end of the file
            """.trimIndent(),
            wrong("app"),
        )
        project("self", "[libraries]\nself = { folder = '.' }")
        assertEquals("self/korvai.toml:4:1: a project cannot be a library of itself", wrong("self"))
        // Two that need each other are fine, as long as their modules do not.
        project("x", "[libraries]\ny = { folder = '../y' }", "src/x.krv" to "import y.{a}\npub fun b(): Int = a()", "src/c.krv" to "pub fun c(): Int = 1")
        project("y", "[libraries]\nx = { folder = '../x' }", "src/y.krv" to "import x.c.{c}\npub fun a(): Int = c()")
        assertContains(wrong("x"), "the library x has the name of the project itself")
        project("z", "[libraries]\nx = { folder = '../x' }", "src/z.krv" to "import x.{b}")
        assertEquals("[x.c*, y*, x*, ]", names(load("z/src/z.krv")).toString())
        file("x/src/c.krv", "import y.{a}\npub fun c(): Int = a()")
        assertContains(wrongIn("z/src/z.krv"), "imports itself")
    }

    @Test
    fun `jars of libraries come along, and a name is one jar`() {
        fun jar(path: String, entry: String) = File(dir, path).also { f -> f.parentFile.mkdirs(); JarOutputStream(f.outputStream()).use { it.putNextEntry(ZipEntry(entry).also { e -> e.time = 0 }); it.closeEntry() } }
        jar("csv/lib/a.jar", "a")
        jar("app/lib/same.jar", "a")
        jar("app/lib/b.jar", "b")
        project("csv", "[java]\na = { file = 'lib/a.jar' }")
        project("mail", "[java]\na = { file = '../app/lib/same.jar' }")
        project("app", "[libraries]\ncsv = { folder = '../csv' }\nmail = { folder = '../mail' }\n[java]\nb = { file = 'lib/b.jar' }")
        // The same jar in two places is one.
        assertEquals(listOf("b.jar", "a.jar"), above("app").jars.map { it.name })
        project("mail", "[java]\na = { file = '../app/lib/b.jar' }")
        assertEquals("mail/korvai.toml:4:14: two jars called a: csv needs csv/lib/a.jar, and mail needs app/lib/b.jar = say in app/korvai.toml which one to use", wrong("app"))
        project("app", "[libraries]\ncsv = { folder = '../csv' }\nmail = { folder = '../mail' }\n[java]\na = { file = 'lib/same.jar' }")
        assertEquals(listOf("same.jar"), above("app").jars.map { it.name })
        project("app", "[java]\na = { file = 'no.jar' }\nb = { file = 'korvai.toml' }\nc = { file = 'src' }", "src/a.krv" to "")
        val all = wrong("app").lines()
        assertEquals(listOf("app/korvai.toml:4:14: no such file: app/no.jar", "app/korvai.toml:6:14: app/src is a folder"), listOf(all[0], all[2]))
        assertContains(all[1], "app/korvai.toml:5:14: app/korvai.toml is not a jar")
    }

    // ---- The commands ----

    /** What `korvai` with [args] prints in the folder [at], and its exit code. */
    private fun korvai(at: String, vararg args: String): String {
        val java = System.getProperty("java.home") + "/bin/java"
        val engine = if (INTERPRET && args[0] in setOf("run", "test")) listOf("--interpret") else emptyList()
        val p = ProcessBuilder(listOf(java, "-cp", System.getProperty("java.class.path"), "korvai.MainKt", args[0]) + engine + args.drop(1)).directory(File(dir, at)).redirectErrorStream(true).start()
        p.outputStream.close()
        return p.inputStream.readBytes().decodeToString().lines().filter { !it.startsWith("Picked up") }.joinToString("\n").trim() + " " + p.waitFor()
    }

    private fun orders(more: String = "") = project(
        "orders", more,
        "src/main.krv" to "import report.totals.{total}\n\nfun main() = println(\"\${total([1, 2])} \${args()}\")\n",
        "src/report/totals.krv" to "pub fun total(xs: List[Int]): Int = xs.fold(0) { a, b -> a + b }\n\ntest \"sum\" {\n  assert(total([1, 2]) == 3)\n}\n",
        "src/other.krv" to "test \"wrong\" {\n  assert(1 == 2)\n}\n",
    )

    @Test
    fun `commands need no file in a project`() {
        if (isNative) return // the test needs a JVM for them
        orders()
        assertEquals("3 [] 0", korvai("orders", "run"))
        assertEquals("3 [\"a\", \"--\", \"--json\"] 0", korvai("orders/src/report", "run", "--", "a", "--", "--json"))
        assertEquals("3 [\"a\"] 0", korvai("orders", "run", "src/main.krv", "a"))
        val tests = korvai("orders/src", "test")
        assertContains(tests, "other.krv\nFAIL  wrong")
        assertContains(tests, "report${File.separator}totals.krv\nok    sum\n1 passed, 1 failed 1")
        assertEquals("ok    sum\n1 passed, 0 failed 0", korvai("orders", "test", "src/report/totals.krv"))
        assertEquals("0", korvai("orders", "check").trim())
        assertEquals("[] 0", korvai("orders", "check", "--json"))
        assertEquals("0", korvai("orders", "fmt", "--check").trim())
        assertContains(korvai("orders", "why", "Console"), "'main' performs Console")
        assertEquals("built ../orders.jar 0", korvai("orders/src", "build"))
        assertEquals("built x.jar 0", korvai("orders/src", "build", "-o", "x.jar"))
        assertContains(korvai("orders", "build", "-o", "korvai.toml"), "one of the files that the program is made from")
        assertContains(korvai(".", "run"), "korvai: name a file, as there is no korvai.toml in this folder or one above it 2")
        for (wrong in listOf(listOf("why"), listOf("why", "src/main.krv"))) assertContains(korvai("orders", *wrong.toTypedArray()), "usage: korvai")
    }

    @Test
    fun `check finds what is wrong in every file, once`() {
        if (isNative) return
        orders("[build]\ndeny = ['Nope']")
        for (command in listOf("check", "run", "test", "build")) assertContains(korvai("orders", command), "korvai.toml:4:9: error: cannot deny Nope: neither the project nor the prelude has an effect of that name", message = command)
        // It is known if only another file has it.
        file("orders/src/log.krv", "pub effect Nope { nope(): Unit }")
        for (command in listOf("check", "run")) assertContains(korvai("orders", command), if (command == "run") "3 [] 0" else "0", message = command)
        File(dir, "orders/src/log.krv").delete()
        orders()
        file("orders/src/report/totals.krv", "pub fun total(xs: List[Int]): Int = nothing\n")
        file("orders/src/other.krv", "import report.totals.{total}\nval a = 1\n")
        file("orders/src/third.krv", "val b: Int = \"\"\n")
        val out = korvai("orders", "check")
        assertEquals(listOf("src/report/totals.krv", "src/third.krv"), Regex("(?m)^(\\S+?):\\d+:\\d+: error").findAll(out).map { it.groupValues[1].replace('\\', '/') }.toList(), out)
        assertContains(korvai("orders", "check", "--json"), "\"message\": \"unknown name 'nothing'\"")
        file("orders/korvai.toml", "[project]\nname = 'orders'\nnmae = 'x'")
        assertContains(korvai("orders", "run"), "korvai.toml:3:1: error: [project] has no 'nmae'")
        assertContains(korvai("orders", "check", "--json"), "\"file\": \"korvai.toml\", \"line\": 3, \"column\": 1")
    }

    @Test
    fun `what a manifest denies goes for programs, or for all files if there is none`() {
        if (isNative) return
        val denied = "which is denied"
        project("app", "[build]\ndeny = ['Clock']", "src/main.krv" to "import part.{later}\nfun main() = println(\"a\")", "src/part.krv" to "pub fun later(): Unit / {Clock} = Clock.sleep(1.second)", "src/alone.krv" to "pub fun more(): Unit / {Clock} = Clock.sleep(1.second)")
        assertEquals("0", korvai("app", "check").trim())
        file("app/src/second.krv", "import part.{later}\nfun main() = later()")
        assertContains(korvai("app", "check"), denied)
        assertContains(korvai("app", "run", "src/second.krv"), denied)
        assertEquals("a 0", korvai("app", "run"))
        for (f in listOf("main", "second", "alone")) File(dir, "app/src/$f.krv").delete()
        assertContains(korvai("app", "check"), denied)
        // Also in a file that another one imports.
        file("app/src/a.krv", "import part.{later}")
        assertContains(korvai("app", "check"), denied)
        assertContains(korvai("app", "run"), "the project app has no src/main.krv; name a file 2")
    }

    @Test
    fun `a library brings its jar, and is not for Java itself`() {
        if (isNative) return
        val source = file("j/tea/Tea.java", "package tea; public class Tea { public static long cups() { return 7; } }")
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null, source.path))
        File(dir, "leaf/lib").mkdirs()
        JarOutputStream(File(dir, "leaf/lib/tea.jar").outputStream()).use { it.putNextEntry(ZipEntry("tea/Tea.class")); it.write(File(dir, "j/tea/Tea.class").readBytes()); it.closeEntry() }
        project("leaf", "[java]\ntea = { file = 'lib/tea.jar' }", "src/leaf.krv" to "extern \"tea.Tea\" {\n  fun cups(): Int / {Blocking}\n}\npub fun poured(): Int / {Blocking} = cups()")
        project("app", "[libraries]\nleaf = { folder = '../leaf' }", "src/main.krv" to "import leaf.{poured}\npub fun all(): Int / {Blocking} = poured()\nfun main() = println(all().toString)")
        assertEquals("7 0", korvai("app", "run"))
        assertEquals("built app.jar and app-libs, which it needs next to it 0", korvai("app", "build"))
        val p = ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-jar", File(dir, "app/app.jar").path).redirectErrorStream(true).start()
        assertContains(p.inputStream.readBytes().decodeToString(), "7")
        assertEquals("built app.jar and app-libs, which it needs next to it\n  app.App: all 0", korvai("app", "build", "--library"))
    }
}

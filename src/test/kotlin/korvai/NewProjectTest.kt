package korvai

import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `korvai new` and `--version`, what a newer Korvai says about an older project, and the project in `examples/teashop`. */
class NewProjectTest {
    private val dir = Files.createTempDirectory("korvai-new").toFile()

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private fun java(at: String, vararg args: String) = ProcessBuilder(System.getProperty("java.home") + "/bin/java", *args).directory(File(dir, at)).redirectErrorStream(true).apply {
        // Nothing that is not in the home is found, so no test needs the network.
        environment() += mapOf("KORVAI_HOME" to File(dir, "home").path, "KORVAI_MAVEN" to File(dir, "nothing").toURI().toString())
    }.start().also { it.outputStream.close() }

    private fun korvai(at: String, vararg args: String): String {
        val engine = if (INTERPRET && args[0] in setOf("run", "test")) listOf("--interpret") else emptyList()
        val p = java(at, "-cp", System.getProperty("java.class.path"), "korvai.MainKt", args[0], *engine.toTypedArray(), *args.drop(1).toTypedArray())
        return p.inputStream.readBytes().decodeToString().lines().filter { !it.startsWith("Picked up") }.joinToString("\n").trim() + " " + p.waitFor()
    }

    private fun file(path: String, text: String) = File(dir, path).also { it.parentFile.mkdirs(); it.writeText(text) }

    @Test
    fun `a new project works`() {
        if (isNative) return // the test needs a JVM for the commands
        assertEquals("made My-Shop with korvai.toml and src/main.krv\nto try it: cd My-Shop, and then korvai run or korvai test 0", korvai(".", "new", "My-Shop"))
        assertEquals("[project]\nname = \"my_shop\"\nkorvai = \"${Korvai.VERSION}\"\n", File(dir, "My-Shop/korvai.toml").readText())
        assertEquals("hello, korvai 0", korvai("My-Shop", "run"))
        assertEquals("src/main.krv\nok    greets by name\n1 passed, 0 failed 0", korvai("My-Shop", "test"))
        assertEquals("0", korvai("My-Shop", "fmt", "--check").trim())
        // The names of what is built are those that git is to leave out.
        assertEquals("built my_shop.jar 0", korvai("My-Shop", "build"))
        assertEquals(listOf("/*.jar", "/*-libs/", "/my_shop"), File(dir, "My-Shop/.gitignore").readLines())
    }

    @Test
    fun `a new library can be added to a new project`() {
        if (isNative) return // the test needs a JVM for the commands
        assertTrue(korvai(".", "new", "--library", "deep/er/units").endsWith(" 0"))
        assertEquals("src/units.krv\nok    greets by name\n1 passed, 0 failed 0", korvai("deep/er/units", "test"))
        assertEquals("0", korvai("deep/er/units", "fmt", "--check").trim())
        korvai(".", "new", "app")
        assertEquals("added units from ../deep/er/units\n  units: pure 0", korvai("app", "add", "../deep/er/units"))
        file("app/src/main.krv", "import units.{greeting}\nfun main() = println(greeting(\"ann\"))")
        assertEquals("hello, ann 0", korvai("app", "run"))
    }

    @Test
    fun `a library in a folder called main is no program`() {
        if (isNative) return // the test needs a JVM for the commands
        korvai(".", "new", "--library", "main")
        assertEquals(listOf("my_library.krv"), File(dir, "main/src").list()!!.toList())
        korvai(".", "new", "app")
        assertEquals("added my_library from ../main\n  my_library: pure 0", korvai("app", "add", "../main"))
        // A program can have that name.
        korvai(".", "new", "b/main")
        assertEquals("hello, korvai 0", korvai("b/main", "run"))
    }

    @Test
    fun `new leaves alone what is there`() {
        if (isNative) return // the test needs a JVM for the commands
        file("app/notes.txt", "mine")
        file("plain", "mine")
        assertEquals("korvai: app is there already, and not empty 1", korvai(".", "new", "app"))
        assertEquals("korvai: plain is there already, and not empty 1", korvai(".", "new", "plain"))
        assertEquals(listOf("notes.txt"), File(dir, "app").list()!!.toList())
        assertContains(korvai(".", "new", "plain/app"), Regex("^korvai: cannot make plain/app: .* 1$"))
        // An empty one is as good as none, and so is the one that the user is in.
        File(dir, "empty").mkdirs()
        assertTrue(korvai("empty", "new", ".").startsWith("made . with"))
        assertContains(File(dir, "empty/korvai.toml").readText(), "name = \"empty\"")
        for (wrong in listOf(listOf(), listOf("a", "b"), listOf("--lib", "a"), listOf("--library"), listOf(""))) {
            val said = korvai(".", "new", *wrong.toTypedArray())
            assertTrue(said.startsWith("usage: ") && said.endsWith(" 2"), "$wrong: $said")
        }
        assertFalse(File(dir, "a").exists())
    }

    @Test
    fun `a name for every folder`() {
        for ((folder, name) in mapOf("shop" to "shop", "My-Shop 2" to "my_shop_2", "2024-tea" to "tea", "match" to "my_project", "prelude" to "my_project", "---" to "my_project", "café" to "café")) {
            assertEquals(name, Manifest.suggestion(folder))
            file("n/korvai.toml", "[project]\nname = \"$name\"")
            assertEquals(name, Project.above(File(dir, "n"))!!.name)
        }
    }

    @Test
    fun `says its version`() {
        if (isNative) return // the test needs a JVM for the commands
        assertEquals("korvai ${Korvai.VERSION}, built from source, on JDK ${Runtime.version()} 0", korvai(".", "--version"))
    }

    @Test
    fun `a project can need a newer one`() {
        fun newer(wants: String, release: String?) = isNewer(wants.split(".").map { it.toInt() }, release)
        for ((wants, release) in listOf("0.5" to "0.5.0", "0.5.0" to "0.5.0", "0.5.1" to "0.5.2", "0.5.9" to "0.6.0", "0.5.9" to "1.0.0", "${Korvai.VERSION}.7" to null)) assertFalse(newer(wants, release), "$wants on $release")
        for ((wants, release) in listOf("0.5.1" to "0.5.0", "0.5.10" to "0.5.9", "0.6" to "0.5.9", "1.0" to "0.9.9", "99.0" to null)) assertTrue(newer(wants, release), "$wants on $release")
    }

    @Test
    fun `what may break`() {
        fun breaks(from: String, to: String) = mayBreak(from.split(".").map { it.toInt() }, to.split(".").map { it.toInt() })
        for ((from, to) in listOf("0.5" to "0.6", "0.5.3" to "0.6", "0.5" to "1.0", "1.2" to "2.0", "1" to "2.0")) assertTrue(breaks(from, to), "$from to $to")
        for ((from, to) in listOf("0.5" to "0.5", "0.5" to "0.5.1", "0.5.1" to "0.5", "1.0" to "1.9", "1" to "1.9", "2.0" to "2.0")) assertFalse(breaks(from, to), "$from to $to")
    }

    @Test
    fun `a newer korvai says what a project was written for, but only if it does not compile`() {
        if (isNative) return // the test needs a JVM for the commands
        fun projects(app: String, lib: String) {
            file("app/korvai.toml", "[project]\nname = 'app'\n$app\n[libraries]\nlib = { folder = '../lib' }")
            file("lib/korvai.toml", "[project]\nname = 'lib'\n$lib")
            file("lib/src/lib.krv", "pub fun one(): Int = 1")
        }
        val (old, now) = "korvai = '0.1'" to "korvai = '${Korvai.VERSION}'"
        val ends = "; this is ${Korvai.VERSION}, and ${Korvai.CHANGES} has what changed"
        projects(old, old)
        file("app/src/main.krv", "import lib.{one}\nfun main() = println(one().toString)")
        assertEquals("1 0", korvai("app", "run"))
        file("app/src/main.krv", "import lib.{one}\nfun main() = println(one())")
        for (command in listOf("run", "test", "check", "build")) assertContains(korvai("app", command), "\nkorvai: the project app is written for Korvai 0.1, and the library lib is written for Korvai 0.1$ends 1")
        projects(now, old)
        assertContains(korvai("app", "check"), "\nkorvai: the library lib is written for Korvai 0.1$ends 1")
        // Also one that only a library needs.
        file("old/korvai.toml", "[project]\nname = 'old'\n$old")
        file("old/src/old.krv", "pub fun two(): Int = 2")
        projects(now, "$now\n[libraries]\nold = { folder = '../old' }")
        file("lib/src/lib.krv", "import old.{two}\npub fun one(): Int = two()")
        assertContains(korvai("app", "check"), "\nkorvai: the library old is written for Korvai 0.1$ends 1")
        // Nobody knows about one that says nothing.
        for (app in listOf(now, "")) {
            projects(app, now)
            assertFalse("is written for" in korvai("app", "check"))
        }
    }

    private fun teashop() {
        File("examples/teashop").copyRecursively(File(dir, "teashop"))
        // As if it had been downloaded before.
        val jar = File(System.getProperty("korvai.h2"))
        jar.copyTo(File(dir, "home/jars/${MavenSource.hash(jar)}/${jar.name}"))
    }

    @Test
    fun `the tests of the tea shop pass`() {
        if (isNative) return // the test needs a JVM for the commands
        teashop()
        assertContains(korvai("teashop/money", "test"), "2 passed, 0 failed 0")
        assertContains(korvai("teashop/shop", "test"), "3 passed, 0 failed 0")
        for (project in listOf("money", "shop")) assertEquals("0", korvai("teashop/$project", "fmt", "--check").trim())
    }

    @Test
    fun `the tea shop is built and sells tea`() {
        if (isNative || INTERPRET) return // a jar is always compiled
        teashop()
        val port = ServerSocket(0).use { it.localPort }
        File(dir, "teashop/shop/src/main.krv").run { writeText(readText().replace("serve(8080)", "serve($port)")) }
        assertEquals("built shop.jar and shop-libs, which it needs next to it 0", korvai("teashop/shop", "build"))
        val shop = java("teashop/shop", "-jar", "shop.jar")
        try {
            val out = shop.inputStream.bufferedReader()
            generateSequence { out.readLine() }.first { it == "listening on http://127.0.0.1:$port" }
            val client = HttpClient.newHttpClient()
            fun ask(path: String, body: String? = null) = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
                .run { if (body == null) GET() else POST(HttpRequest.BodyPublishers.ofString(body)) }.build()
                .let { client.sendAsync(it, HttpResponse.BodyHandlers.ofString()) }.thenApply { "${it.statusCode()} ${it.body()}" }
            val order = "{\"id\":1,\"item\":\"tea\",\"count\":2,\"price\":700}"
            assertEquals("201 $order", ask("/orders", "{\"item\": \"tea\", \"count\": 2}").get())
            assertEquals("200 $order", ask("/orders/1").get())
            assertEquals("409 there is not enough cake left", ask("/orders", "{\"item\": \"cake\", \"count\": 3}").get())
            // Three are left, and ten want one each.
            val all = List(10) { ask("/orders", "{\"item\": \"tea\", \"count\": 1}") }.map { it.get().take(3) }
            assertEquals(mapOf("201" to 3, "409" to 7), all.groupingBy { it }.eachCount())
        } finally {
            shop.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
        }
    }
}

package korvai

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Jars from Maven, and the commands that write them into a manifest. The repository is a folder on this disk, or a server in this process. */
class MavenTest {
    private val dir = Files.createTempDirectory("korvai-maven").toFile()
    private val repository = MavenRepositories(File(dir, "repo").toURI().toString())

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private fun file(path: String, text: String) = File(dir, path).also { it.parentFile.mkdirs(); it.writeText(text) }

    /** What KORVAI_MAVEN is for the commands. */
    private var maven = File(dir, "repo").toURI().toString()

    private fun korvai(at: String, vararg args: String): String {
        val engine = if (INTERPRET && args[0] == "run") listOf("--interpret") else emptyList()
        val p = ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-cp", System.getProperty("java.class.path"), "korvai.MainKt", args[0], *engine.toTypedArray(), *args.drop(1).toTypedArray()).directory(File(dir, at)).redirectErrorStream(true).apply {
            environment() += mapOf("KORVAI_HOME" to File(dir, "home").path, "KORVAI_MAVEN" to maven)
        }.start()
        p.outputStream.close()
        return p.inputStream.readBytes().decodeToString().lines().filter { !it.startsWith("Picked up") && !it.startsWith("korvai: getting") }.joinToString("\n").trim() + " " + p.waitFor()
    }

    /** Puts a jar into the repository, and the versions that it has. */
    private fun publish(name: String, pom: String = "", content: String = name, jar: Boolean = true, to: String = "repo") {
        val (group, artifact, version) = name.split(":")
        val folder = "$to/${group.replace('.', '/')}/$artifact"
        file("$folder/$version/$artifact-$version.pom", "<?xml version=\"1.0\"?>\n<project xmlns=\"http://maven.apache.org/POM/4.0.0\">$pom</project>")
        if (jar) jar("$folder/$version/$artifact-$version.jar", content)
        file("$folder/maven-metadata.xml", "<metadata><versioning><versions>" + File(dir, folder).listFiles()!!.filter { it.isDirectory }.sortedBy { it.name }.joinToString("") { "<version>${it.name}</version>" } + "</versions></versioning></metadata>")
    }

    private fun jar(path: String, content: String) = File(dir, path).let { f ->
        f.parentFile.mkdirs()
        JarOutputStream(f.outputStream()).use { it.putNextEntry(ZipEntry("a.txt").also { e -> e.time = 0 }); it.write(content.toByteArray()); it.closeEntry() }
    }

    private fun versions(of: String, vararg versions: String) = file("repo/a/$of/maven-metadata.xml", "<metadata><versioning><versions>" + versions.joinToString("") { "<version>$it</version>" } + "</versions></versioning></metadata>")
    private fun need(name: String, more: String = ""): String = name.split(":").let { "<dependency><groupId>${it[0]}</groupId><artifactId>${it[1]}</artifactId>" + (it.getOrNull(2)?.let { v -> "<version>$v</version>" } ?: "") + more + "</dependency>" }
    private fun needs(vararg all: String) = "<dependencies>${all.joinToString("")}</dependencies>"
    private fun hash(path: String) = MavenSource.hash(File(dir, path))

    private fun app(more: String = "", at: String = "app") {
        file("$at/korvai.toml", "[project]\nname = '$at'\n$more")
        file("$at/src/main.krv", "fun main() = println(\"runs\")")
    }

    private val manifest get() = File(dir, "app/korvai.toml").readText()

    @Test
    fun `a jar is added, used and updated`() {
        if (isNative) return // the test needs a JVM for the commands
        app("# mine\n")
        publish("org.x:db:1.2.0")
        publish("org.x:db:1.10.0-beta")
        assertEquals("added db 1.2.0 0", korvai("app", "add", "org.x:db"))
        val one = hash("repo/org/x/db/1.2.0/db-1.2.0.jar")
        assertEquals("[project]\nname = 'app'\n# mine\n\n[java]\ndb = { maven = \"org.x:db:1.2.0\", sha256 = \"$one\" }\n", manifest)
        assertEquals("runs 0", korvai("app", "run"))
        assertEquals("db 1.2.0 is the newest 0", korvai("app", "update"))
        publish("org.x:db:1.9.0")
        publish("org.x:db:1.10.0", needs(need("org.x:log:2.0")))
        assertEquals("db 1.2.0 -> 1.10.0\nit says that it needs more, which is not here; to add that:\n  korvai add org.x:log:2.0 0", korvai("app/src", "update", "db"))
        assertContains(manifest, "db = { maven = \"org.x:db:1.10.0\", sha256 = \"${hash("repo/org/x/db/1.10.0/db-1.10.0.jar")}\" }")
        publish("org.x:db:2.0.0")
        assertEquals("db 1.10.0 -> 2.0.0, which may break programs 0", korvai("app", "update"))
        // Back again, in the other way to write it.
        assertEquals("added db 1.2.0 0", korvai("app", "add", "org.x:db", "--version", "1.2.0"))
        assertEquals(1, Regex("db = ").findAll(manifest).count())
        // What is here needs no repository any more, and another home gets the same again.
        File(dir, "repo").renameTo(File(dir, "away"))
        assertEquals("built app.jar and app-libs, which it needs next to it 0", korvai("app", "build"))
        assertEquals(one, hash("app/app-libs/db-1.2.0.jar"))
        assertContains(korvai("app", "update"), "korvai: cannot get a newer db, org.x:db:1.2.0: there is no org.x:db 1")
        File(dir, "home").deleteRecursively()
        assertContains(korvai("app", "run"), "error: cannot get the jar db, org.x:db:1.2.0: there is no org.x:db")
        File(dir, "away").renameTo(File(dir, "repo"))
        assertEquals("runs 0", korvai("app", "run"))
    }

    @Test
    fun `a jar that is another one by now is not taken`() {
        if (isNative) return
        app()
        publish("org.x:db:1.0")
        korvai("app", "add", "org.x:db")
        publish("org.x:db:1.0", content = "evil")
        assertEquals("runs 0", korvai("app", "run"), "it is here already")
        File(dir, "home").deleteRecursively()
        val out = korvai("app", "run")
        assertContains(out, "korvai.toml:5:16: error: cannot get the jar db, org.x:db:1.0: it is another jar there than the one that is written here: its sha256 is ${hash("repo/org/x/db/1.0/db-1.0.jar")}")
        assertTrue(out.endsWith(" 1"), out)
        assertEquals(emptyList(), File(dir, "home/jars").list()!!.toList())
    }

    @Test
    fun `a jar that broke on this disk is had again`() {
        if (isNative) return
        app()
        publish("org.x:db:1.0")
        korvai("app", "add", "org.x:db")
        val here = File(dir, "home/jars").walk().single { it.isFile }
        for (broken in listOf("", "PK")) {
            here.writeText(broken)
            assertEquals("runs 0", korvai("app", "run"))
            assertEquals(hash("repo/org/x/db/1.0/db-1.0.jar"), MavenSource.hash(here))
        }
    }

    @Test
    fun `an update that breaks a program is taken back`() {
        if (isNative) return
        fun tea(version: String, methods: String) {
            publish("org.x:tea:$version")
            val source = file("j$version/tea/Tea.java", "package tea; public class Tea { $methods }")
            assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null, source.path))
            JarOutputStream(File(dir, "repo/org/x/tea/$version/tea-$version.jar").outputStream()).use { it.putNextEntry(ZipEntry("tea/Tea.class")); it.write(File(dir, "j$version/tea/Tea.class").readBytes()); it.closeEntry() }
        }
        tea("1.0", "public static long cups() { return 7; }")
        app()
        korvai("app", "add", "org.x:tea")
        file("app/src/main.krv", "extern \"tea.Tea\" {\n  fun cups(): Int / {Blocking}\n}\nfun main() = println(cups().toString)")
        assertEquals("7 0", korvai("app", "run"))
        val before = manifest
        tea("1.1", "public static long pots() { return 1; }")
        val out = korvai("app", "update")
        assertContains(out, "src/main.krv:2:")
        assertContains(out, "korvai: korvai.toml stays as it was, as that does not work with tea 1.1; to take it anyway, and change your files for it:\n  korvai add org.x:tea:1.1 1")
        assertEquals(before, manifest)
        assertEquals("7 0", korvai("app", "run"))
        tea("1.2", "public static long cups() { return 8; }")
        assertEquals("tea 1.0 -> 1.2 0", korvai("app", "update"))
        assertEquals("8 0", korvai("app", "run"))
    }

    @Test
    fun `several are added at once, and it says what they need`() {
        if (isNative) return
        app()
        publish("org.x:pool:1.0", needs(need("org.x:log:2.0"), need("org.x:json:1.0"), need("org.x:text:3")))
        publish("org.x:db:1.0", needs(need("org.x:json:1.1"), need("org.x:test:1", "<scope>test</scope>")))
        publish("org.x:log:1.9")
        assertEquals("added pool 1.0\nadded log 1.9\nadded db 1.0\npool is made for log 2.0, and 1.9 is here\nthey say that they need more, which is not here; to add that:\n  korvai add org.x:json:1.1 org.x:text:3 0", korvai("app", "add", "org.x:pool", "org.x:log", "org.x:db"))
        // Nothing of that is an error.
        assertEquals("runs 0", korvai("app", "run"))
        File(dir, "repo/org/x/pool/1.0/pool-1.0.pom").writeText("<!DOCTYPE x SYSTEM 'file:///etc/hosts'><project/>")
        val odd = korvai("app", "add", "org.x:pool")
        assertContains(odd, "added pool 1.0\n")
        assertContains(odd, "korvai: cannot find out what pool needs: ")
        assertTrue(odd.endsWith(" 0"), odd)
    }

    @Test
    fun `a name that somebody chose stays`() {
        if (isNative) return
        publish("org.x:db:1.0")
        publish("org.x:db:1.1")
        publish("org.y:db:5.0")
        publish("org.x:a.b:1.0")
        jar("repo/org/x/db/1.1/db-1.1-linux.jar", "linux")
        app("[java]\nmine = { maven = 'org.x:db:1.0', sha256 = '${hash("repo/org/x/db/1.0/db-1.0.jar")}' } # mine\n")
        assertEquals("added mine 1.1 0", korvai("app", "add", "org.x:db"))
        assertContains(manifest, "\nmine = { maven = \"org.x:db:1.1\", sha256 = \"${hash("repo/org/x/db/1.1/db-1.1.jar")}\" } # mine\n")
        assertEquals("added db-linux 1.1\nadded db 5.0\nadded a.b 1.0 0", korvai("app", "add", "org.x:db:1.1:linux", "org.y:db", "org.x:a.b"))
        assertContains(manifest, "\"a.b\" = { maven")
        assertEquals("a.b 1.0 is the newest 0", korvai("app", "update", "a.b"))
        assertEquals("runs 0", korvai("app", "run"))
    }

    @Test
    fun `libraries bring their jars, and two versions of one are an error`() {
        if (isNative) return
        publish("org.x:db:1.9")
        publish("org.x:db:1.10")
        fun entry(name: String, v: String) = "[java]\n$name = { maven = 'org.x:db:$v', sha256 = '${hash("repo/org/x/db/$v/db-$v.jar")}' }"
        app(entry("db", "1.9"), at = "one")
        // It has another name for it there.
        app(entry("driver", "1.10"), at = "two")
        app("[libraries]\none = { folder = '../one' }\ntwo = { folder = '../two' }\n")
        val both = korvai("app", "run")
        assertContains(both, "error: two jars called driver: one needs org.x:db:1.9, and two needs org.x:db:1.10")
        assertContains(both, "fix: say in korvai.toml which one to use, such as with korvai add org.x:db:1.10")
        assertContains(korvai("app", "add", "org.x:db:1.9"), "added db 1.9 0")
        assertEquals("built app.jar and app-libs, which it needs next to it 0", korvai("app", "build"))
        assertEquals(listOf("db-1.9.jar"), File(dir, "app/app-libs").list()!!.toList())
        // The same one is no problem, also as a file.
        File(dir, "repo/org/x/db/1.9/db-1.9.jar").copyTo(File(dir, "two/x.jar"))
        app("[java]\ndb = { file = 'x.jar' }", at = "two")
        app("[libraries]\none = { folder = '../one' }\ntwo = { folder = '../two' }\n")
        assertEquals("runs 0", korvai("app", "run"))
    }

    @Test
    fun `what cannot be added`() {
        if (isNative) return
        publish("org.x:db:1.0")
        publish("org.x:bom:1.0", jar = false)
        publish("org.x:odd:1.0", jar = false)
        file("repo/org/x/odd/1.0/odd-1.0.jar", "<html>")
        File(dir, "repo/org/x/db/1.0/db-1.0.jar").copyTo(File(dir, "app/x.jar"))
        app("[java]\ndb = { file = 'x.jar' }\n")
        val before = manifest
        assertContains(korvai("app", "add", "org.x:nope"), "korvai: cannot get org.x:nope: there is no org.x:nope 1")
        assertContains(korvai("app", "add", "org.x:db:3"), "it has no version 3; the newest is 1.0 1")
        assertContains(korvai("app", "add", "org.x:bom"), "version 1.0 has no jar 1")
        assertContains(korvai("app", "add", "org.x:odd"), "what is there is no jar 1")
        assertContains(korvai("app", "add", "org.x:db"), "korvai.toml has another jar called db already, x.jar; give that one another name, or take it out 1")
        assertContains(korvai("app", "add", "org.x:db:1.0", "--version", "1.0"), "org.x:db:1.0 has a version already 1")
        assertContains(korvai("app", "add", "org.x:db", "--version", "../1"), "'../1' cannot be a version 1")
        assertContains(korvai("app", "add", "org.x:../db"), "or for a jar from Maven as group:artifact 1")
        assertContains(korvai("app", "update", "db"), "db is a file, so nobody knows what is newer 1")
        assertContains(korvai("app", "update", "x"), "has no library and no jar called x 1")
        assertContains(korvai("app", "add", "org.x:db", "--version", "1.0", "org.x:bom"), "usage: korvai")
        assertEquals(before, manifest)
        assertFalse(File(dir, "home/jars").list()!!.any { it.startsWith(".new") })
    }

    @Test
    fun `what is wrong with a jar in a manifest`() {
        val h = "0123456789abcdef".repeat(4)
        fun errors(java: String): String {
            file("m/korvai.toml", "[project]\nname = 'm'\n[java]\n$java")
            return assertFailsWith<CompileErrors> { Manifest.read(File(dir, "m")) }.errors.joinToString("\n") { "${it.pos.line}:${it.pos.col} ${it.msg}" + (it.fix?.let { f -> " = $f" } ?: "") }
        }
        assertEquals("4:1 'a' has no sha256, which says that it is always the same jar = take it out, and let korvai write it: korvai add x.y:z:1", errors("a = { maven = 'x.y:z:1' }"))
        assertEquals("4:35 this is not a sha256, which has 64 characters from 0 to 9 and a to f", errors("a = { maven = 'x.y:z:1', sha256 = 'abc' }"))
        assertEquals("4:1 'a' does not say which jar it is = add maven = \"group:artifact:version\"", errors("a = { sha256 = '$h' }"))
        assertEquals("4:19 'a' is a file, so it has no 'maven' = take out one of the two", errors("a = { file = 'x', maven = 'x.y:z:1', sha256 = '$h' }"))
        assertEquals("5:15 'b' and 'a' are the same jar = take out one of the two", errors("a = { maven = 'x.y:z:1', sha256 = '$h' }\nb = { maven = 'x.y:z:2', sha256 = '$h' }"))
        for (bad in listOf("x.y:z", "x", "", "x/y:z:1", "x:..:1", "x:y:../1", "x:y:1:../z", "x:y:1:z:q", ":y:1", "-x:y:1", "x y:z:1")) assertContains(errors("a = { maven = '$bad', sha256 = '$h' }"), "is not the name of a jar in Maven", message = bad)
    }

    // ---- Several repositories ----

    @Test
    fun `jars from several repositories`() {
        if (isNative) return
        maven += "  " + File(dir, "other").toURI() + "\n"
        app()
        publish("org.x:db:1.0", needs(need("org.y:log:1.0")))
        // One of the same name, which somebody else put there.
        publish("org.x:db:9.0", content = "evil", to = "other")
        publish("org.x:top:1", "<properties><v>1.0</v></properties>", jar = false)
        publish("org.y:log:1.0", "<parent><groupId>org.x</groupId><artifactId>top</artifactId><version>1</version></parent>" + needs(need("org.x:db:\${v}")), to = "other")
        assertEquals("added db 1.0\nadded log 1.0 0", korvai("app", "add", "org.x:db", "org.y:log"))
        assertEquals("db 1.0 is the newest\nlog 1.0 is the newest 0", korvai("app", "update"))
        publish("org.y:log:1.1", to = "other")
        assertEquals("log 1.0 -> 1.1 0", korvai("app", "update", "log"))
        File(dir, "home").deleteRecursively()
        assertEquals("runs 0", korvai("app", "run"))
        assertContains(korvai("app", "add", "org.x:nope"), "korvai: cannot get org.x:nope: there is no org.x:nope 1")
        assertContains(korvai("app", "add", "org.y:log:3"), "it has no version 3; the newest is 1.1 1")
        // A version that only the other one has can be asked for, and stays with that one.
        publish("org.x:db:9.1", content = "evil", to = "other")
        assertEquals("added db 9.0 0", korvai("app", "add", "org.x:db:9.0"))
        assertEquals("db 9.0 -> 9.1 0", korvai("app", "update", "db"))
    }

    @Test
    fun `with a hash, any repository that has that jar will do`() {
        if (isNative) return
        app()
        publish("org.x:db:1.0")
        korvai("app", "add", "org.x:db")
        publish("org.x:db:1.0", content = "another", to = "other")
        val (good, other) = listOf("repo", "other").map { File(dir, it).toURI().toString() }
        for (all in listOf("$other $good", "http://127.0.0.1:1/ $good", "$good nonsense")) {
            File(dir, "home").deleteRecursively()
            maven = all
            assertEquals("runs 0", korvai("app", "run"), all)
        }
        File(dir, "home").deleteRecursively()
        maven = "$other ${File(dir, "nothing").toURI()}"
        assertContains(korvai("app", "run"), "it is another jar there than the one that is written here")
        maven = "http://127.0.0.1:1/ ${File(dir, "nothing").toURI()}"
        assertContains(korvai("app", "run"), "cannot get it from http://127.0.0.1:1")
        // To add one, a later repository does not stand in for one that does not answer.
        maven = "http://127.0.0.1:1/ $good"
        assertContains(korvai("app", "add", "org.x:db"), "korvai: cannot get org.x:db: cannot get it from http://127.0.0.1:1")
    }

    // ---- What a repository says ----

    private fun newest(of: String) = repository.newest(Coordinates.read("a:$of")!!)

    @Test
    fun `the newest version`() {
        versions("plain", "1.9", "1.10", "1.10.1-rc1", "2.0-SNAPSHOT", "20040616")
        assertEquals("1.10", newest("plain"))
        assertEquals("1.10", newest("plain:1.10"))
        assertEquals("1.10", newest("plain:1.10.0").removeSuffix(".0"))
        assertEquals("3", newest("plain:3"))
        assertEquals("nightly", newest("plain:nightly"))
        // It stays with its kind, also if that is a test version.
        versions("kinds", "23.0", "33.1-android", "33.0-jre", "33.2-android", "33.2-jre", "34-jre-rc1")
        assertEquals("33.2-jre", newest("kinds"))
        assertEquals("33.2-jre", newest("kinds:23.0"))
        assertEquals("33.2-android", newest("kinds:33.0-android"))
        versions("early", "0.1-alpha", "0.2-alpha")
        assertEquals("0.2-alpha", newest("early"))
        versions("dates", "20231013", "20240303")
        assertEquals("20240303", newest("dates"))
        assertEquals("there is no a:nothing", assertFailsWith<MavenProblem> { newest("nothing") }.message)
    }

    @Test
    fun `what a jar needs`() {
        fun managed(vararg all: String) = "<dependencyManagement>${needs(*all)}</dependencyManagement>"
        fun parent(name: String) = name.split(":").let { "<parent><groupId>${it[0]}</groupId><artifactId>${it[1]}</artifactId><version>${it[2]}</version></parent>" }
        publish("a:top:1", "<properties><v>1</v><w>\${v}.5</w><round>\${round}</round></properties>" + managed(need("x:managed:\${w}"), need("x:tested:1", "<scope>test</scope>")) + needs(need("x:all:1")), jar = false)
        publish("a:middle:2", parent("a:top:1") + "<properties><v>2</v></properties>", jar = false)
        publish(
            "a:b:3",
            parent("a:middle:2") + needs(
                need("x:managed"), need("x:tested"), need("x:unknown"), need("x:round:\${round}"), need("\${project.groupId}:own:\${project.version}"), need("x:old:\${project.parent.version}"),
                need("x:linux:1", "<classifier>linux</classifier>"), need("x:runs:1", "<scope>runtime</scope>"), need("x:no:1", "<optional>true</optional>"), need("x:given:1", "<scope>provided</scope>"), need("x:pom:1", "<type>pom</type>"),
                need("x:..:1"),
            ),
        )
        assertEquals("x:managed:2.5, x:unknown, x:round, a:own:3, x:old:2, x:linux:1:linux, x:runs:1, x:all:1", repository.needs(Coordinates.read("a:b:3")!!).joinToString())
        assertEquals(emptyList(), repository.needs(Coordinates.read("a:nothing:3")!!))
        // One that is its own parent.
        publish("a:self:1", parent("a:self:1") + needs(need("x:y:1")))
        assertEquals("x:y:1", repository.needs(Coordinates.read("a:self:1")!!).joinToString())
    }

    /** Answers each request with the next of [answers], and gives what was asked for. */
    private fun served(vararg answers: String, test: (String) -> Unit): List<String> {
        val asked = CopyOnWriteArrayList<String>()
        ServerSocket(0, 10, InetAddress.getLoopbackAddress()).use { server ->
            thread(isDaemon = true) {
                for (a in answers) try {
                    server.accept().use { s ->
                        val lines = generateSequence(s.getInputStream().bufferedReader()::readLine).takeWhile { it.isNotEmpty() }.toList()
                        asked += lines[0]
                        s.getOutputStream().write("HTTP/1.1 $a".toByteArray())
                    }
                } catch (_: java.io.IOException) {
                    return@thread
                }
            }
            test("http://127.0.0.1:${server.localPort}/maven/")
        }
        return asked
    }

    @Test
    fun `hosts that need no proxy`() {
        fun isDirect(direct: String) = MavenRepository.isDirect("repo.x.org", direct)
        for (d in listOf("*", "a, *", "x.org", ".x.org", "*.x.org", "repo.x.org", "a,repo.x.org ")) assertTrue(isDirect(d), d)
        for (d in listOf("", ",", "po.x.org", "y.org", "a.repo.x.org", ".")) assertFalse(isDirect(d), d)
    }

    private fun answer(status: String, body: String = "") = "$status\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"

    @Test
    fun `a repository that is busy is asked again`() {
        val c = Coordinates.read("org.x:db")!!
        val asked = served(answer("429 Too Many"), answer("200 OK", "<metadata><versioning><versions><version>1.0</version></versions></versioning></metadata>")) { assertEquals("1.0", MavenRepository(it).newest(c)) }
        assertEquals(List(2) { "GET /maven/org/x/db/maven-metadata.xml HTTP/1.1" }, asked)
        fun problem(vararg answers: String): String {
            var said = ""
            served(*answers) { at -> said = assertFailsWith<MavenProblem> { MavenRepository(at).newest(c) }.message!!.replace(at.trimEnd('/'), "@") }
            return said
        }
        assertEquals("there is no org.x:db", problem(answer("404 Not Found")))
        assertEquals("@ answers with status 403", problem(answer("403 Forbidden")))
        for (odd in listOf("<metadata>", "", "<html><br></html>", "<!DOCTYPE x SYSTEM 'file:///etc/hosts'><metadata/>", "<metadata>&x;</metadata>"))
            assertEquals("@/org/x/db/maven-metadata.xml is not in the form that it should have", problem(answer("200 OK", odd)), odd)
        assertContains(problem("200 OK\r\nContent-Length: 100\r\n\r\n<meta"), "cannot get it from @: ")
        for (bad in listOf("ftp://x/y", "x", "https://", "a b")) assertContains(assertFailsWith<MavenProblem> { MavenRepository(bad).newest(c) }.message!!, "is not the address of a repository", message = bad)
    }
}

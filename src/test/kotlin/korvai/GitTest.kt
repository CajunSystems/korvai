package korvai

import java.io.File
import java.nio.file.Files
import java.util.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Libraries from git, and the commands that write them into a manifest. All repositories are on this disk. */
class GitTest {
    private val dir = Files.createTempDirectory("korvai-git").toFile()

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private fun file(path: String, text: String) = File(dir, path).also { it.parentFile.mkdirs(); it.writeText(text) }

    private fun execute(at: File, vararg command: String): String {
        val p = ProcessBuilder(*command).directory(at).redirectErrorStream(true).apply {
            // A roundabout way to say where the home is, as somebody could have.
            environment() += mapOf("KORVAI_HOME" to File(dir, "./x/../home").path, "GIT_CONFIG_GLOBAL" to File(dir, "none").path, "GIT_CONFIG_SYSTEM" to File(dir, "none").path) +
                listOf("AUTHOR", "COMMITTER").flatMap { listOf("GIT_${it}_NAME" to "a", "GIT_${it}_EMAIL" to "a@example.com") }
        }.start()
        p.outputStream.close()
        return p.inputStream.readBytes().decodeToString().lines().filter { !it.startsWith("Picked up") }.joinToString("\n").trim() + " " + p.waitFor()
    }

    private fun git(repository: String, vararg args: String) = execute(File(dir, repository), "git", *args).also { assertTrue(it.endsWith(" 0"), it) }.removeSuffix(" 0")
    private fun url(repository: String) = "file://" + File(dir, repository).invariantSeparatorsPath

    private fun korvai(at: String, vararg args: String): String {
        val engine = if (INTERPRET && args[0] == "run") listOf("--interpret") else emptyList()
        return execute(File(dir, at), System.getProperty("java.home") + "/bin/java", "-cp", System.getProperty("java.class.path"), "korvai.MainKt", args[0], *engine.toTypedArray(), *args.drop(1).toTypedArray()).replace(url("") + "/", "@").replace(dir.path + File.separator, "")
    }

    /** Commits [files] to the library [name] and gives the commit. */
    private fun commit(name: String, tag: String?, vararg files: Pair<String, String>, more: String = "", format: String = "sha1"): String {
        if (!File(dir, "$name/.git").exists()) {
            File(dir, name).mkdirs()
            git(name, "init", "-q", "--object-format=$format", ".")
        }
        file("$name/korvai.toml", "[project]\nname = '$name'\n$more")
        for ((path, text) in files) file("$name/$path", text)
        git(name, "add", "-A")
        git(name, "commit", "-q", "--allow-empty", "-m", "x")
        if (tag != null) git(name, "tag", tag)
        return git(name, "rev-parse", "HEAD")
    }

    private fun app(more: String = "", main: String = "fun main() = ()") {
        file("app/korvai.toml", "[project]\nname = 'app'\n$more")
        file("app/src/main.krv", main)
    }

    private val manifest get() = File(dir, "app/korvai.toml").readText()
    private fun what(n: Int) = "pub fun what(): Int = $n"
    private val asks = "import csv.{what}\nfun main() = println(what().toString)"

    @Test
    fun `a library from git is added, used and updated`() {
        if (isNative) return // the test needs a JVM for the commands
        val old = commit("csv", "v1.2.0", "src/csv.krv" to what(1), "src/same.krv" to "", "src/old.krv" to "")
        app(main = asks)
        assertEquals("korvai: getting v1.2.0 from @csv\nadded csv v1.2.0\n  csv: pure\n  csv.old: pure\n  csv.same: pure 0", korvai("app", "add", url("csv")))
        assertEquals("[project]\nname = 'app'\n\n[libraries]\ncsv = { git = \"${url("csv")}\", version = \"v1.2.0\", commit = \"$old\" }\n", manifest)
        assertEquals("1 0", korvai("app", "run"))
        assertEquals("csv v1.2.0 is the newest 0", korvai("app", "update"))

        // 10 comes after 9, and what has more than numbers in it is not for everybody.
        File(dir, "csv/src/old.krv").delete()
        commit("csv", "v1.9.0")
        val new = commit("csv", "v1.10.0", "src/csv.krv" to "pub fun what(): Int / {Clock} = { Clock.sleep(1.millis); 2 }", "src/new.krv" to "pub fun f(): ((Int) -> Unit / {Console}) = { n -> println(\"\") }")
        commit("csv", "v2.0.0-beta", "src/csv.krv" to what(3))
        assertEquals("1 0", korvai("app", "run"), "it is pinned")
        assertEquals("korvai: getting csv v1.10.0 from @csv\ncsv v1.2.0 -> v1.10.0\n  csv: pure -> Clock\n  csv.new: Console, a new module\n  csv.old: is gone 0", korvai("app/src", "update", "csv"))
        assertContains(manifest, "version = \"v1.10.0\", commit = \"$new\" }\n")
        assertEquals("2 0", korvai("app", "run"))

        commit("csv", "v2.0.0")
        assertContains(korvai("app", "update"), "csv v1.10.0 -> v2.0.0, which may break programs")
        // Any version, or any commit.
        assertContains(korvai("app", "add", "--version", "v1.2.0", url("csv")), "added csv v1.2.0")
        assertContains(korvai("app", "add", url("csv"), "--version", new), "added csv ${new.take(7)}")
        assertEquals("2 0", korvai("app", "run"))
        assertEquals(1, Regex("csv = ").findAll(manifest).count())
        korvai("app", "add", url("csv"), "--version", "v1.10.0")
        // What is here needs no repository any more.
        File(dir, "csv").renameTo(File(dir, "away"))
        assertEquals("2 0", korvai("app", "run"))
        assertContains(korvai("app", "update"), "korvai: cannot get csv from @csv: ")
    }

    @Test
    fun `a tag that moves changes nothing`() {
        if (isNative) return
        commit("csv", "v1.0.0", "src/csv.krv" to what(1))
        app(main = asks)
        korvai("app", "add", url("csv"))
        val before = manifest
        val moved = commit("csv", null, "src/csv.krv" to what(2))
        git("csv", "tag", "-f", "v1.0.0")
        File(dir, "home").deleteRecursively()
        assertContains(korvai("app", "run"), "\n1 0")
        assertContains(korvai("app", "update"), "korvai: v1.0.0 of csv is another commit by now, ${moved.take(7)}; it stays at ")
        assertEquals(before, manifest)
    }

    @Test
    fun `without versions it follows the newest commit, and another tag follows that`() {
        if (isNative) return
        // The other kind of repository, with longer names of commits.
        val one = commit("csv", "stable", "src/csv.krv" to what(1), format = "sha256")
        app(main = asks)
        korvai("app", "add", url("csv"))
        assertContains(manifest, "csv\", version = \"HEAD\", commit = \"$one\" }")
        assertEquals(64, one.length)
        val two = commit("csv", null, "src/csv.krv" to what(2))
        assertContains(korvai("app", "update"), "csv ${one.take(7)} -> ${two.take(7)}\n  the effects of csv are the same 0")
        assertEquals("2 0", korvai("app", "run"))
        korvai("app", "add", url("csv"), "--version", "stable")
        assertContains(manifest, one)
        assertContains(korvai("app", "update"), "csv stable is the newest")
        git("csv", "tag", "-f", "stable")
        assertContains(korvai("app", "update"), "csv stable -> stable")
        assertContains(manifest, two)
    }

    @Test
    fun `an update leaves a commit alone that somebody asked for`() {
        if (isNative) return
        val one = commit("csv", "v1.0.0", "src/csv.krv" to what(1))
        commit("csv", "v1.1.0", "src/csv.krv" to what(2))
        app(main = asks)
        assertContains(korvai("app", "add", url("csv"), "--version", one), "added csv ${one.take(7)}\n")
        assertContains(manifest, "csv\", commit = \"$one\" }")
        val before = manifest
        File(dir, "csv").renameTo(File(dir, "away"))
        assertEquals("csv stays at ${one.take(7)}, as no version is written there; for the newest: korvai add @csv 0", korvai("app", "update"))
        assertEquals(before, manifest)
    }

    @Test
    fun `an update that breaks a program is taken back`() {
        if (isNative) return
        val t1 = commit("text", "v1.0.0", "src/text.krv" to what(1))
        val t2 = commit("text", "v1.1.0", "src/text.krv" to what(2))
        fun needs(c: String, v: String) = "[libraries]\ntext = { git = '${url("text")}', version = '$v', commit = '$c' }"
        commit("csv", "v1.0.0", "src/csv.krv" to what(1), more = needs(t1, "v1.0.0"))
        commit("mail", "v1.0.0", "src/mail.krv" to "", more = needs(t1, "v1.0.0"))
        app("# mine\r\n", main = asks)
        korvai("app", "add", url("csv"))
        korvai("app", "add", url("mail"))
        val before = manifest
        commit("csv", "v1.1.0", more = needs(t2, "v1.1.0"))
        val conflict = korvai("app", "update")
        assertContains(conflict, "error: two libraries called text")
        assertContains(conflict, "korvai: korvai.toml stays as it was, as that does not work with csv v1.1.0; to take it anyway, and change your files for it:\n  korvai add @csv --version v1.1.0 1")
        assertEquals(before, manifest)
        // One that does not compile.
        commit("csv", "v1.2.0", "src/csv.krv" to "nonsense", more = needs(t1, "v1.0.0"))
        assertContains(korvai("app", "update"), "stays as it was, as that does not work with csv v1.2.0; to take it anyway")
        assertEquals(before, manifest)
        assertEquals("1 0", korvai("app", "run"))
        // If nothing worked before, an update may be what helps.
        commit("csv", "v1.3.0", "src/csv.krv" to what(3))
        korvai("app", "add", url("csv"), "--version", "v1.2.0")
        assertContains(korvai("app", "update"), "csv v1.2.0 -> v1.3.0")
        assertEquals("3 0", korvai("app", "run"))
        // One that is right, but not for this program.
        val works = manifest
        commit("csv", "v1.4.0", "src/csv.krv" to "pub fun what(n: Int): Int = n")
        val out = korvai("app", "update")
        assertContains(out, "error: ")
        assertContains(out, "src/main.krv:2:")
        assertContains(out, "korvai.toml stays as it was")
        assertEquals(works, manifest)
        korvai("app", "add", url("csv"), "--version", "v1.4.0")
        file("app/src/main.krv", "import csv.{what}\nfun main() = println(what(4).toString)")
        assertEquals("4 0", korvai("app", "run"))
        // Nor one that does what the project rules out.
        file("app/korvai.toml", manifest + "[build]\ndeny = ['Http']\n")
        commit("csv", "v1.5.0", "src/csv.krv" to "pub fun what(n: Int): Int / {Http, Fail[HttpError]} = httpGet(\"http://x.y\").status + n")
        assertContains(korvai("app", "update"), "stays as it was, as that does not work with csv v1.5.0")
    }

    @Test
    fun `libraries of libraries come along, and two versions of one are an error`() {
        if (isNative) return
        val t1 = commit("text", "v1.0.0", "src/text.krv" to what(1))
        val t2 = commit("text", "v1.1.0", "src/text.krv" to what(2))
        fun needs(c: String, v: String) = "[libraries]\ntext = { git = '${url("text")}', version = '$v', commit = '$c' }"
        commit("csv", "v1.0.0", "src/csv.krv" to "import text.{what}\npub fun csv(): Int = what()", more = needs(t1, "v1.0.0"))
        commit("mail", "v1.0.0", "src/mail.krv" to "", more = needs(t2, "v1.1.0"))
        app(main = "import csv.{csv}\nfun main() = println(csv().toString)")
        korvai("app", "add", url("csv"))
        assertEquals("1 0", korvai("app", "run"))
        val both = korvai("app", "add", url("mail"))
        assertContains(both, "added mail v1.0.0")
        assertContains(both, "error: two libraries called text: csv needs v1.0.0, commit ${t1.take(7)}, and mail needs v1.1.0, commit ${t2.take(7)}")
        assertContains(both, "fix: say in korvai.toml which one to use, such as with korvai add @text --version v1.1.0")
        // That is possible although the project does not work as it is.
        assertEquals("korvai: getting v1.1.0 from @text\nadded text v1.1.0\n  text: pure 0", korvai("app", "add", url("text"), "--version", "v1.1.0"))
        assertEquals("2 0", korvai("app", "run"))
    }

    @Test
    fun `the same project is the same jar everywhere`() {
        if (isNative) return
        commit("csv", "v1.0.0", "src/csv.krv" to "pub fun what(): Int = 1 / [].size", "src/more.krv" to what(1))
        app(main = asks)
        korvai("app", "add", url("csv"))
        assertEquals("built app.jar 0", korvai("app", "build"))
        val jar = File(dir, "app/app.jar").readBytes()
        File(dir, "app").copyRecursively(File(dir, "other/place/app"))
        File(dir, "home").renameTo(File(dir, "home2"))
        assertContains(korvai("other/place/app/src", "build"), "built ../app.jar 0")
        assertTrue(jar.contentEquals(File(dir, "other/place/app/app.jar").readBytes()))
        val out = execute(dir, System.getProperty("java.home") + "/bin/java", "-jar", "app/app.jar")
        assertContains(out, Regex("at csv-[0-9a-f]{7}/src/csv.krv:1:"))
    }

    @Test
    fun `what cannot be added`() {
        if (isNative) return
        app()
        val before = manifest
        commit("csv", "v1.0.0", "src/csv.krv" to what(1))
        commit("app2", "v1.0.0")
        file("app2/korvai.toml", "[project]\nname = 'app'")
        git("app2", "commit", "-qam", "x")
        file("plain/x", "")
        git("plain", "init", "-q", ".")
        assertContains(korvai("app", "add", url("plain")), "korvai: cannot get @plain: it has no commits 1")
        git("plain", "add", "-A")
        git("plain", "commit", "-qm", "x")
        assertContains(korvai("app", "add", url("plain")), "korvai: @plain is not a project, as it has no korvai.toml in commit ")
        assertContains(korvai("app", "add", url("app2"), "--version", git("app2", "rev-parse", "HEAD")), "the library is called app, as is this project itself")
        assertContains(korvai("app", "add", url("csv"), "--version", "v3"), "it has no version v3, but v1.0.0 1")
        assertContains(korvai("app", "add", url("csv"), "--version", "a".repeat(40)), "it has no commit aaaa")
        assertContains(korvai("app", "add", url("csv"), "--version", "--upload-pack=x"), "is neither a tag nor")
        assertContains(korvai("app", "add", url("nothing")), "korvai: cannot get @nothing: ")
        assertContains(korvai("app", "add", "nothing"), "korvai: there is no folder nothing, and it is not the address of a git repository 1")
        for (bad in listOf("ext::sh -c x", "http://a/b", "git://a/b", "https://me:secret@a/b")) assertTrue(korvai("app", "add", bad).endsWith(" 1"), bad)
        assertContains(korvai("app", "add"), "usage: korvai")
        assertContains(korvai("app", "update", "csv"), "korvai: korvai.toml has no library and no jar called csv 1")
        assertContains(korvai("plain", "add", url("csv")), "there is no korvai.toml in this folder")
        assertEquals(before, manifest)
        assertEquals("added csv from ../csv\n  csv: pure 0", korvai("app/src", "add", "../../csv"))
        assertContains(manifest, "csv = { folder = \"../csv\" }")
        assertContains(korvai("app", "update", "csv"), "csv is in a folder")
        assertEquals("0", korvai("app", "update").trim())
        assertFalse(File(dir, "home/libraries").list()!!.any { it.startsWith(".new") })
    }

    @Test
    fun `nothing of a library runs, and it sees nothing around it`() {
        if (isNative) return
        file("secret.krv", what(7))
        commit("csv", "v1.0.0", "src/csv.krv" to what(1), more = "[libraries]\nother = { folder = '../../..' }\n[java]\nx = { file = '/etc/hosts' }")
        app()
        assertContains(korvai("app", "add", url("csv")), "../../.. is not in the repository of this library")
        commit("link", "v1.0.0")
        Files.createSymbolicLink(File(dir, "link/src").toPath(), dir.toPath())
        commit("link", "v1.1.0")
        assertEquals("korvai: getting v1.1.0 from @link\nadded link v1.1.0 0", korvai("app", "add", url("link")))
        // Hooks that somebody has for all repositories are not for these.
        file("hooks/post-checkout", "#!/bin/sh\ntouch ${dir.path}/ran").setExecutable(true)
        for (hook in listOf("reference-transaction", "post-index-change")) File(dir, "hooks/post-checkout").copyTo(File(dir, "hooks/$hook")).setExecutable(true)
        // And a library can say that its files go through a filter.
        commit("more", "v1.0.0", ".gitattributes" to "* filter=x\n")
        file("none", "[core]\n\thooksPath = ${dir.path}/hooks\n[filter \"x\"]\n\tsmudge = touch ${dir.path}/ran && cat\n\tprocess = touch ${dir.path}/ran\n")
        File(dir, "ran").delete()
        assertContains(korvai("app", "add", url("more")), "added more")
        assertFalse(File(dir, "ran").exists())
    }

    // ---- What is written in a manifest ----

    private val c = "0123456789".repeat(4)
    private fun errors(libraries: String): String {
        file("m/korvai.toml", "[project]\nname = 'm'\n[libraries]\n$libraries")
        return assertFailsWith<CompileErrors> { Manifest.read(File(dir, "m")) }.errors.joinToString("\n") { "${it.pos.line}:${it.pos.col} ${it.msg}" + (it.fix?.let { f -> " = $f" } ?: "") }
    }

    @Test
    fun `what is wrong with a library from git in a manifest`() {
        assertEquals("4:1 'a' does not say which commit it is = take it out, and let korvai write it: korvai add https://x.y/z --version v1", errors("a = { git = 'https://x.y/z', version = 'v1' }"))
        assertEquals("4:39 'v1' is not the whole name of a commit, which has 40 characters, or 64", errors("a = { git = 'https://x.y/z', commit = 'v1' }"))
        assertEquals("4:1 'a' does not say which repository it is from = add git = \"https://...\"", errors("a = { commit = '$c' }"))
        assertEquals("4:22 'a' is in a folder, so it has no 'git' = take out one of the two", errors("a = { folder = '..', git = 'https://x.y/z', commit = '$c' }"))
        assertContains(errors("a = { git = 'https://me:secret@x.y/z', commit = '$c' }"), "has no name or password in it")
        for (bad in listOf("http://x.y/z", "ext::sh -c x", "-x", "../x", "https://x y", "", "git@-x:y", "-o@x:y")) assertContains(errors("a = { git = '$bad', commit = '$c' }"), "is not the address of a git repository", message = bad)
        for (good in listOf("https://x.y/z.git", "ssh://git@x.y/z", "git@github.com:ann/csv.git", "file:///x/y")) {
            file("m/korvai.toml", "[project]\nname = 'm'\n[libraries]\na = { git = '$good', commit = '$c' }")
            assertEquals(good, Manifest.read(File(dir, "m")).libraries.getValue("a").git!!.url)
        }
    }

    private val entry = "git = \"https://x.y/z\", version = \"v2\", commit = \"$c\""

    private fun put(text: String, name: String = "a"): String {
        file("m/korvai.toml", text)
        return Dependencies.ManifestText(Manifest.read(File(dir, "m"))).put("libraries", name, entry)
    }

    @Test
    fun `a library is put where people would`() {
        val p = "[project]\nname = 'm'\n"
        assertEquals("$p\n[libraries]\na = { $entry }\n", put(p))
        assertEquals("$p\n[libraries]\na = { $entry }\n", put(p.trimEnd()))
        assertEquals("[libraries] # mine\na = { $entry }\n\n$p", put("[libraries] # mine\n\n$p"))
        assertEquals("$p[libraries]\nb = { folder = 'x' } # b\na = { $entry }\n\n# about java\n[java]\n", put("$p[libraries]\nb = { folder = 'x' } # b\n\n# about java\n[java]\n"))
        assertEquals("$p[libraries]\n a  =  { $entry } # a", put("$p[libraries]\n a  =  { folder = 'x' } # a"))
        assertEquals("$p[libraries.a]\ngit = \"https://x.y/z\"\nversion = \"v2\"\ncommit = \"$c\"\n# why\n\n[java]", put("$p[libraries.a]\nfolder = 'x'\n# why\n\n[java]"))
        assertEquals("$p\n[libraries]\na = { $entry }\n".replace("\n", "\r\n"), put(p.replace("\n", "\r\n")))
        assertEquals("\uFEFF$p\n[libraries]\na = { $entry }\n", put("\uFEFF$p"))
    }

    @Test
    fun `whatever a manifest looks like, only the line of the library changes`() {
        for (seed in 0L until 3000) {
            val r = Random(seed)
            fun <A> one(vararg xs: A) = xs[r.nextInt(xs.size)]
            fun noise() = List(r.nextInt(3)) { one("", "  ", "# [libraries]", "# a = { }", "\t# x") }
            val names = listOf("a", "b", "c").filter { r.nextBoolean() }
            val parts = mutableListOf(listOf("[project]", "name = 'm'" + one("", " # c = '}'")), listOf("[build]", "deny = [" + one("", "'Java', # ]\n") + "]"), listOf("[java]", "j = { file = 'a}#' }"))
            if (names.isNotEmpty() || r.nextBoolean()) {
                val (own, rest) = names.partition { r.nextInt(3) == 0 }
                own.forEach { parts += listOf("[ libraries.$it ]", one("folder = '$it'", "git = 'https://q/$it'\n# between\ncommit = '$c'")) }
                if (rest.isNotEmpty() || own.isEmpty()) parts += listOf("[libraries]") + rest.map { one("$it = { folder = '#$it' } # {", "$it={git=\"https://q/$it\",commit='$c'}", "'$it' = { folder = \"\\\"$it\" }") + "" }
            }
            parts.shuffle(r)
            val end = one("\n", "\r\n")
            val text = (parts.flatMap { noise() + it.flatMap { l -> noise() + l } } + noise()).joinToString("\n").replace("\n", end) + one("", end)
            val name = one("a", "b", "c", "d")
            val new = put(text, name)
            val (before, after) = listOf(text, new).map { t -> t.lines().filter { it.isNotBlank() } }
            // Each line is there still, in the same order, but for those that say what the library was.
            val lost = ArrayList(before)
            val added = ArrayList<String>()
            var i = 0
            for (l in after) if (i < before.size && before.subList(i, before.size).contains(l) && l !in added) { i = before.subList(i, before.size).indexOf(l) + i + 1; lost.remove(l) } else added += l
            assertTrue(lost.all { it.contains(name) || it == "commit = '$c'" }, "$seed\n$text\n----\n$new\n---- $lost")
            assertTrue(added.size <= 4 && added.any { "x.y/z" in it }, "$seed\n$text\n----\n$new\n---- $added")
            file("m/korvai.toml", new)
            val m = Manifest.read(File(dir, "m"))
            assertEquals((names + name).toSet(), m.libraries.keys, "$seed")
            assertEquals("v2", m.libraries.getValue(name).git!!.version)
        }
    }
}

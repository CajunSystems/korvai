package korvai

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The effects `Files` and `Sync`, on the disk, in memory and on the disk of `forAllPowerCuts`. */
class FilesTest : KorvaiTest() {
    private val dir = Files.createTempDirectory("korvai-files")

    @AfterTest
    fun delete() {
        dir.toFile().deleteRecursively()
    }

    private val base get() = dir.toFile().invariantSeparatorsPath
    private fun file(name: String) = File(dir.toFile(), name)

    /** What [body] gives, a String, for the same files on the disk, in memory and where the power can go. `at("a")` is the path of one. */
    private fun both(expected: String, body: String, decls: String = "") {
        val all = """
            $decls
            fun at(path: String): String = "$base/" + path
            fun told[A](body: () -> A / {Files, Sync, Fail[FileError]}): String / {Files, Sync} =
              recover({ body().toString }) { e -> e.path.replace("$base/", "") + ": " + (match e.problem { OtherProblem(_) -> "Other"; p -> p.toString }) }
            fun work(): String / {Files, Sync, Fiber, Clock} = { $body }
        """
        assertEquals(expected, run("$all\nfun main() = println(withFilesInMemory(emptyMap()) { recover({ createFolder(at(\"\")); work() }) { e -> e.toString } })"), "in memory")
        assertEquals(expected, run("$all\nfun main() = forAllPowerCuts { disk -> println(disk.afterCut { recover({ createFolder(at(\"\")); work() }) { e -> e.toString } }) }"), "where the power can go")
        assertEquals(expected, run("$all\nfun main() = println(work())"), "on the disk")
    }

    @Test
    fun `files are written, read, listed, moved and deleted`() = both(
        "() one two() Some(FileInfo(7, false)) Some(FileInfo(0, true)) None [\"a.txt\", \"b\", \"c.bin\"] Bytes(00 ff) () [\"a.txt\", \"b\"] Bytes(00 ff) () None () [\"b\"]",
        """
        [
          told { writeText(at("a.txt"), "zero, a longer text"); writeText(at("a.txt"), "one") },
          told { appendText(at("a.txt"), " two"); readText(at("a.txt")) } + told { createFolder(at("b/x/y")); createFolder(at("b")) },
          told { fileInfo(at("a.txt")) }, told { fileInfo(at("b")) }, told { fileInfo(at("a.txt/c")) },
          told { writeBytes(at("c.bin"), [0, 255].toBytes); listFolder(at("")) }, told { readBytes(at("c.bin")) },
          told { moveFile(at("c.bin"), at("b/d.bin")) }, told { listFolder(at("")) }, told { readBytes(at("b/x/../d.bin")) },
          told { deleteFile(at("b/d.bin")) }, told { fileInfo(at("b/d.bin")) }, told { deleteFile(at("a.txt")) }, told { listFolder(at("")) },
        ].join(" ")
        """,
    )

    @Test
    fun `what goes wrong is a failure where the function is called`() = both(
        """
        no: Missing
        no/a: Missing
        no: Missing
        no: Missing
        d: WrongKind
        d: WrongKind
        f: WrongKind
        f/x: WrongKind
        f: WrongKind
        d: NotEmpty
        no: Missing
        d: WrongKind
        no/f: Missing
        f: WrongKind
        d/d: Other
        f: NotText
        """.trimIndent(),
        """
        told { createFolder(at("d/e")); writeBytes(at("f"), [255].toBytes) }
        [
          told { readText(at("no")) }, told { writeText(at("no/a"), "") }, told { listFolder(at("no")) }, told { deleteFile(at("no")) },
          told { readText(at("d")) }, told { writeText(at("d"), "") }, told { listFolder(at("f")) }, told { readText(at("f/x")) }, told { createFolder(at("f")) },
          told { deleteFile(at("d")) }, told { moveFile(at("no"), at("d")) }, told { moveFile(at("f"), at("d")) }, told { moveFile(at("f"), at("no/f")) },
          told { moveFile(at("d"), at("f")) }, told { moveFile(at("d"), at("d/d")) }, told { readText(at("f")) },
        ].join("\n")
        """,
    )

    @Test
    fun `files and folders are synced`() = both(
        "() () () () () new () no: Missing d/no: Missing f/x: WrongKind [\"d\", \"f\"]",
        """
        [
          told { writeText(at("f"), "x"); syncFile(at("f")) }, told { syncFile(at("")) }, told { createFolder(at("d/e")); syncFile(at("d/e")) }, told { syncFile(at("d/")) },
          told { replaceText(at("f"), "old"); replaceText(at("f"), "new") }, told { readText(at("f")) }, told { replaceText(at("d/g"), "") },
          told { syncFile(at("no")) }, told { syncFile(at("d/no")) }, told { syncFile(at("f/x")) }, told { listFolder(at("")) },
        ].join(" ")
        """,
    )

    @Test
    fun `a name without a folder is in the one that the program runs in`() {
        // The tests run in the folder of Korvai, where no file should be left.
        val name = "korvai-sync-test"
        try {
            assertEquals("x", main("println(recover({ replaceText(\"$name\", \"x\"); syncFile(\"./$name\"); syncFile(\".\"); syncFile(\"..\"); syncFile(\"/\"); readText(\"$name\") }) { e -> e.toString })"))
        } finally {
            File(name).delete()
        }
    }

    @Test
    fun `a pipe cannot be synced, and holds up nobody`() {
        if (File.separatorChar != '/') return
        assertEquals(0, ProcessBuilder("mkfifo", file("pipe").path).start().waitFor())
        assertEquals("it is no file on a disk", main("println(recover({ syncFile(\"$base/pipe\"); \"\" }) { e -> match e.problem { OtherProblem(m) -> m; p -> p.toString } })"))
    }

    @Test
    fun `an error has a text for people`() {
        assertEquals(
            "a/b: it is not there, or its folder is not\nd: no access\nd: it is not text in UTF-8\nd: a folder is where a file is needed, or the other way round\nd: the folder is not empty\nd: the disk is full",
            main("""
                println(withFilesInMemory(emptyMap()) { recover({ appendText("a/b", ""); "" }) { e -> e.message } })
                [NoAccess, NotText, WrongKind, NotEmpty, OtherProblem("the disk is full")].forEach { p -> println(FileError("d", p).message) }
            """),
        )
        assertEquals("no: it is not there, or its folder is not", run("fun main() = println(recover({ readText(\"$base/no\") }) { e -> e.message })").removePrefix("$base/"))
    }

    @Test
    fun `a test asks for files, and nothing hides that a program uses them`() {
        val error = assertFailsWith<CompileErrors> { Korvai.load("test.krv", "test \"a\" { recover({ writeText(\"a\", \"\") }) { e -> () } }") }.errors.single()
        assertEquals("recover performs Files, but a test allows only", error.msg.substringBefore(" {"))
        assertEquals("put it in withFilesInMemory(emptyMap()) { ... }, or in withFilesOnDisk { ... } if it is about real files", error.fix)
        val name = "$base/real"
        val m = Korvai.load("test.krv", "test \"a\" { recover({ withFilesInMemory(emptyMap()) { withFilesOnDisk { writeText(\"$name\", \"x\") } } }) { e -> assert(false) } }")
        program(m).runTest(m.tests.single())
        assertEquals("x", file("real").readText())
        val main = "fun main() = recover({ %s }) { e -> println(\"no\") }"
        fun denied(effect: String, body: String) = assertFailsWith<CompileErrors> { Korvai.load("test.krv", main.format(body), setOf(effect)) }.message!!
        assertContains(denied("Files", "println(readText(\"a\"))"), "which is denied")
        assertContains(denied("Blocking", "withFilesOnDisk { println(readText(\"a\")) }"), "which is denied")
        Korvai.load("test.krv", main.format("withFilesInMemory(emptyMap()) { println(readText(\"a\")) }"), setOf("Files", "Blocking"))
    }

    @Test
    fun `a deterministic run needs a handler, inside or around it`() {
        assertContains(panic("Runtime.deterministic(1).run { recover({ readText(\"a\") }) { e -> \"\" } }"), "a deterministic run cannot use the disk; handle Files, as withFilesInMemory does")
        val work = "par([1, 2, 3]) { n -> appendText(\"log\", n.toString) }; readText(\"log\").size.toString"
        for (body in listOf("Runtime.deterministic(1).run { withFilesInMemory(emptyMap()) { $work } }", "withFilesInMemory(emptyMap()) { Runtime.deterministic(1).run { $work } }"))
            assertEquals("3", main("println(recover({ $body }) { e -> e.toString })"))
    }

    @Test
    fun `a file that nobody writes to can be cancelled, and holds up nobody`() {
        // A pipe. Windows has none in a folder.
        if (File.separatorChar != '/') return
        val pipes = List(40) { file("pipe$it").path }
        fun make() = assertEquals(0, ProcessBuilder(listOf("mkfifo") + pipes).start().waitFor())
        for (operation in listOf("readText(p); ()", "writeText(p, \"x\")")) assertEquals(
            "None 40 done".also { make() },
            main(
                """
                val r = timeout(200.millis) { par([${pipes.joinToString { "\"$it\"" }}]) { p -> try { recover({ $operation }) { e -> println(e.toString) } } finally { recover({ writeText(p + ".end", "x"); deleteFile(p) }) { e -> println(e.toString) } } } }
                println("${'$'}{r} ${'$'}{listFolder("$base").filter { f -> f.contains(".end") }.size} done")
                """.let { "recover({ $it }) { e -> println(e.toString) }" },
            ),
        )
        make()
        // With somebody at the other end it is a file like any other.
        val writer = kotlin.concurrent.thread { file("pipe0").writeText("from outside") }
        assertEquals("from outside", main("println(recover({ readText(\"${pipes[0]}\") }) { e -> e.toString })"))
        writer.join()
    }

    @Test
    fun `files in a finally block`() {
        // With the disk around the run too, as a deterministic one cannot have it inside.
        val decls = "fun await(path: String): Unit / {Files, Clock} = recover({ readText(path); () }) { _: FileError -> { Clock.sleep(1.millis); await(path) } }"
        for (runtime in listOf("Runtime.live", "Runtime.deterministic(1)")) for (n in listOf("1", "2")) {
            val name = "$base/${runtime.length}-$n"
            // It ends once that fiber is in there: one that is cancelled before it has begun has nothing to clean up.
            assertEquals("a b", main("""
                withFilesOnDisk { $runtime.run {
                  race([
                    { par([1, 2, 3]) { i -> try { if i == $n { recover({ writeText("$name-in", "") }) { e -> println(e.toString) } }; Clock.sleep(1.minute) } finally { if i == $n { recover({ writeText("$name", "a"); Clock.sleep(2.millis); appendText("$name", " b") }) { e -> println(e.toString) } } } }; () },
                    { await("$name-in") },
                  ])
                  println(recover({ readText("$name") }) { e -> e.toString })
                } }
            """, decls))
        }
    }

    @Test
    fun `what may not be read or written`() {
        val secret = file("secret").apply { writeText("x"); setReadable(false, false); setWritable(false, false) }
        // Root may do all.
        if (secret.canRead()) return
        for (body in listOf("readText(\"$base/secret\")", "writeText(\"$base/secret\", \"y\"); \"\""))
            assertContains(main("println(recover({ $body }) { e -> e.toString })"), "NoAccess")
    }

    @Test
    fun `files in memory are there with their folders`() {
        val files = "emptyMap().put(\"/a/b.txt\", \"x\".toBytes).put(\"c\", \"\".toBytes)"
        assertEquals("[\"a\", \"c\"] x x", main("withFilesInMemory($files) { println(recover({ \"${'$'}{listFolder(\"\")} ${'$'}{readText(\"a/b.txt\")} ${'$'}{readText(\"../a/b.txt\")}\" }) { e -> e.toString }) }"))
        assertContains(panic("withFilesInMemory($files.put(\"c/d\", \"\".toBytes)) { () }"), "there cannot be a file 'c/d' together with the others")
        assertContains(panic("withFilesInMemory(emptyMap().put(\"a/b\", \"\".toBytes).put(\"a\", \"\".toBytes)) { () }"), "there cannot be a file 'a' together with the others")
    }

    @Test
    fun `a path that cannot be one is a failure too`() =
        assertContains(main("println(recover({ readText(\"a${'\u0000'}b\") }) { e -> e.toString })"), "OtherProblem(")

    @Test
    fun `the files in memory do what those on a disk do`() {
        // Each run is a few random operations on a few paths, so that they meet all the time.
        val random = """
            type Op = Write(p: String, s: String) | Append(p: String, s: String) | Read(p: String) | Names(p: String) | Info(p: String) | Make(p: String) | Delete(p: String) | Move(p: String, q: String) | Sync(p: String)
            fun next(seed: Int): Int = (seed * 1103515245 + 12345) % 2147483648
            fun ops(seed: Int, n: Int): List[Op] = if n == 0 { [] } else {
              val a = next(seed)
              val b = next(a)
              val c = next(b)
              ops(c, n - 1).prepend(op(a / 65536 % 15, path(b), path(c), n))
            }
            val paths: List[String] = ["a", "b", "a/b", "a/a", "b/a", "a/b/c", "b/a/a", "a/../b", "a/./a", "b/../a/b", "a/b/../a", "a//b/", "/a/b/a"]
            fun path(n: Int): String = match paths.get(n / 65536 % paths.size) { Some(p) -> p; None -> "a" }
            fun op(kind: Int, p: String, q: String, n: Int): Op = match kind {
              0 -> Write(p, n.toString)
              1 -> Append(p, n.toString)
              2 -> Read(p)
              3 -> Names(p)
              4 -> Info(p)
              5 -> Delete(p)
              6 -> Delete(q)
              7 -> Make(p)
              8 -> Make(q)
              9 -> Sync(p)
              10 -> Write(q, n.toString)
              11 -> Write(q, p)
              _ -> Move(p, q)
            }
            fun perform(root: String, o: Op): String / {Files, Sync} = {
              val result = match o {
                Write(p, s) -> told { writeText(root + p, s) }
                Append(p, s) -> told { appendText(root + p, s) }
                Read(p) -> told { readText(root + p) }
                Names(p) -> told { listFolder(root + p) }
                Info(p) -> told { fileInfo(root + p) }
                Make(p) -> told { createFolder(root + p) }
                Delete(p) -> told { deleteFile(root + p) }
                Move(p, q) -> told { moveFile(root + p, root + q) }
                Sync(p) -> told { syncFile(root + p) }
              }
              "${'$'}{o} ${'$'}{result}"
            }
            fun performAll(root: String, all: List[Op]): List[String] / {Files, Sync} = {
              told { createFolder(root) }
              all.map { o -> perform(root, o) }
            }
            fun told[A](body: () -> A / {Files, Sync, Fail[FileError]}): String / {Files, Sync} =
              recover({ body().toString }) { e -> e.path + ": " + (match e.problem { OtherProblem(_) -> "Other"; p -> p.toString }) }
            fun both(seed: Int): Option[String] / {Files, Sync, Blocking} = {
              val root = "$base/${'$'}{seed}/"
              val all = ops(seed, 25)
              val disk = performAll(root, all)
              val memory = withFilesInMemory(emptyMap()) { performAll(root, all) }
              var third = []
              forAllPowerCuts { power -> { third = power.afterCut { performAll(root, all) }; () } }
              assert(third == memory, "seed ${'$'}{seed}: where the power can go ${'$'}{third}, but in memory ${'$'}{memory}")
              val differ = disk.zip(memory).find { p -> match p { (d, m) -> d != m } }
              match differ {
                Some((d, m)) -> Some("seed ${'$'}{seed}: on the disk ${'$'}{d}, but in memory ${'$'}{m}, after ${'$'}{disk.join("; ")}")
                None -> None
              }
            }
            fun search(seed: Int, end: Int): String / {Files, Sync, Blocking} = if seed == end { "the same" } else {
              match both(seed) { Some(problem) -> problem; None -> search(seed + 1, end) }
            }
            fun main() = println(search(1, 1000))
        """
        assertEquals("the same", run(random))
    }

    @Test
    fun `a file larger than the memory is an error like any other`() {
        if (isNative) return // It would need an executable with a limit of its own.
        val dir = Files.createTempDirectory("korvai").toFile()
        try {
            val big = File(dir, "big")
            java.io.RandomAccessFile(big, "rw").use { it.setLength(1L shl 30) } // It takes no room on the disk.
            val source = File(dir, "a.krv").also { it.writeText("fun main() = { println(recover({ readBytes(\"${big.path}\").size.toString }) { e -> e.message }); println(\"goes on\") }") }
            val p = ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-Xmx200m", "-cp", System.getProperty("java.class.path"), "korvai.MainKt", "run", source.path).redirectError(File(dir, "err")).start()
            assertEquals("${big.path}: it does not fit into the memory\ngoes on", p.inputStream.readBytes().decodeToString().trim())
        } finally {
            dir.deleteRecursively()
        }
    }
}

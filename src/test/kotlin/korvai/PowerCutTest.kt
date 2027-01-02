package korvai

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The effect `Sync` and `forAllPowerCuts`. That the disk of the latter does what others do is in [FilesTest]. */
class PowerCutTest : KorvaiTest() {
    private val decls = """
        effect Bank { pay(): Unit }
        fun textOr(path: String): String / {Files} = recover({ readText(path) }) { _ -> "" }
        fun done(r: FileResult[Unit]): Unit / {Fail[FileError]} = match r { FileOk(_) -> (); FileFailed(e) -> fail(e) }
        // Without the folder of the file.
        fun only(path: String): Unit / {Sync, Fail[FileError]} = done(fileSync(path))
        // Pays only if the log does not say yet that it does.
        fun order(write: () -> Unit / {Files, Sync, Fail[FileError]}): Unit / {Files, Sync, Bank, Fail[FileError]} =
          if !textOr("log").contains("paying") { write(); pay() }
        fun neverTwice(write: () -> Unit / {Files, Sync, Fail[FileError]}): Unit = forAllPowerCuts { disk ->
          var paid = 0
          handle {
            disk.untilCut { order(write) }
            disk.afterCut { order(write) }
          } with Bank { pay() -> { paid = paid + 1; resume(()) } }
          assert(paid <= 1, "paid ${'$'}{paid} times")
        }
    """

    /** What `forAllPowerCuts` says about [body], without the place. Empty if all is well. */
    private fun problem(body: String) = try {
        run("$decls\nfun main() = { $body }")
        ""
    } catch (e: Panic) {
        e.text().substringBefore(" (at ").substringBefore("\n")
    }

    @Test
    fun `what is not synced can be lost`() {
        val atEnd = "the power went at the end, and what was not synced is lost: paid 2 times"
        assertEquals(atEnd, problem("neverTwice { appendText(\"log\", \"paying\") }"))
        assertEquals(atEnd, problem("neverTwice { appendText(\"log\", \"paying\"); only(\"log\") }"), "its name is not there")
        assertEquals(atEnd, problem("neverTwice { appendText(\"log\", \"paying\"); only(\".\") }"), "only its name is there")
        for (path in listOf("log", "./log", "/log", "a/../log")) assertEquals("", problem("neverTwice { createFolder(\"a\"); appendText(\"$path\", \"paying\"); syncFile(\"$path\") }"), path)
        assertEquals("", problem("neverTwice { replaceText(\"log\", \"paying\") }"))
    }

    @Test
    fun `a file is replaced all at once, or not at all`() {
        fun replacing(how: String) = problem("""
            forAllPowerCuts(files = emptyMap().put("d/config", "old".toBytes)) { disk ->
              disk.untilCut { $how }
              val now = disk.afterCut { readText("d/config") }
              assert(now == "old" || now == "new text", now)
            }
        """)
        assertEquals("", replacing("replaceText(\"d/config\", \"new text\")"))
        // A part of it is left, and nothing of what was there before.
        assertEquals("the power went after writing d/config (step 1), and of what was written and not synced nothing is left: ", replacing("writeText(\"d/config\", \"new text\")"))
        // A move takes a file with it whose contents are not there yet.
        assertEquals("the power went after moving n to d/config (step 2), and names are left, but not what was written to the files and not synced: ", replacing("writeText(\"n\", \"new text\"); moveFile(\"n\", \"d/config\")"))
    }

    @Test
    fun `of two files one can be lost`() = assertEquals(
        "the power went after writing done (step 2), and only what was written to data is lost: assertion failed",
        problem("""
            forAllPowerCuts { disk ->
              disk.untilCut { writeText("data", "1234"); writeText("done", "yes") }
              disk.afterCut { assert(textOr("done") != "yes" || textOr("data") != "" || fileInfo("data") == None) }
            }
        """),
    )

    /** What is there after each of the cuts, for a [program] that begins with [files]. */
    private fun left(program: String, show: String, files: String = "emptyMap()") = main("""
        var all = []
        forAllPowerCuts(files = $files) { disk ->
          disk.untilCut { $program }
          val now = disk.afterCut { $show }
          all = all.append(now)
        }
        all.distinct.sort.forEach { s -> println("[${'$'}{s}]") }
    """, decls)

    @Test
    fun `all that can be left is tried`() {
        val text = "recover({ readBytes(\"a\").toList.map { b -> b.toString }.join }) { e -> e.problem.toString }"
        // Nothing, all, without the name, a part, and with zeros in the middle.
        assertEquals(setOf("[12345678]", "[12000078]", "[123456]", "[1234]", "[12]", "[]", "[Missing]"), left("writeBytes(\"a\", [1, 2, 3, 4, 5, 6, 7, 8].toBytes)", text).lines().toSet())
        // What was there before cannot be lost by appending, but by writing.
        val old = "emptyMap().put(\"a\", [9, 9].toBytes)"
        assertEquals(setOf("[99]", "[991]", "[9912]", "[99123]", "[991234]", "[991004]"), left("done(fileWrite(\"a\", [1, 2, 3, 4].toBytes, true))", text, old).lines().toSet())
        assertEquals(setOf("[99]", "[]", "[0]", "[1]"), left("writeBytes(\"a\", [1].toBytes)", text, old).lines().toSet())
        // What was synced is there, whatever comes later.
        assertEquals(setOf("[7]", "[78]", "[70]"), left("done(fileWrite(\"a\", [7].toBytes, true)); syncFile(\"a\"); done(fileWrite(\"a\", [8].toBytes, true))", text, "emptyMap().put(\"a\", [].toBytes)").lines().toSet() - setOf("[]", "[0]"))
    }

    @Test
    fun `each name can be lost, with what is in the folder`() {
        val names = "listFolder(\"\").map { n -> \"${'$'}{n}${'$'}{recover({ listFolder(n).toString }) { _ -> \"\" }}\" }.join(\" \")"
        assertEquals(setOf("[]", "[a[\"b\"]]", "[a[]]"), left("createFolder(\"a/b\")", names).lines().toSet())
        assertEquals(setOf("[]", "[a[]]", "[a[\"b\"]]"), left("createFolder(\"a/b\"); only(\"a\")", names).lines().toSet())
        // Both of these, either, and none.
        assertEquals(setOf("[]", "[a]", "[b]", "[a b]"), left("writeText(\"a\", \"\"); writeText(\"b\", \"\")", names).lines().toSet())
        // A file that is moved is at one of the two places, and never at both or at none.
        val two = "emptyMap().put(\"a/f\", \"\".toBytes).put(\"b/g\", \"\".toBytes)"
        assertEquals(setOf("[a[\"f\"] b[\"g\"]]", "[a[] b[\"f\", \"g\"]]"), left("moveFile(\"a/f\", \"b/f\")", names, two).lines().toSet())
        // And a folder with all that is in it. That `n` is in there is synced already.
        assertEquals(setOf("[a[\"f\"] b[\"g\"]]", "[a[\"f\", \"n\"] b[\"g\"]]", "[b[\"g\"] c[\"f\", \"n\"]]"), left("writeText(\"a/n\", \"\"); only(\"a\"); moveFile(\"a\", \"c\")", names, two).lines().toSet())
        assertEquals(setOf("[a[\"f\"] b[\"g\"]]", "[a[] b[\"g\"]]"), left("deleteFile(\"a/f\")", names, two).lines().toSet())
        // A new file with the name of one that is gone.
        assertEquals(setOf("[a]", "[]"), left("deleteFile(\"a\"); writeText(\"a\", \"new\"); syncFile(\"a\")", names, "emptyMap().put(\"a\", \"old\".toBytes)").lines().toSet())
    }

    /** Random operations in which files and folders move and meet, and then all is synced. So all has to be there, whatever is lost of the rest. */
    @Test
    fun `what was synced is there after each cut`() = assertEquals("the same", run("""
        $decls
        fun next(seed: Int): Int = (seed * 1103515245 + 12345) % 2147483648
        val paths: List[String] = ["a", "b", "a/b", "a/a", "b/a", "a/b/c"]
        fun path(n: Int): String = paths.get(n / 65536 % paths.size).orElse { "a" }
        fun some(seed: Int, n: Int): Unit / {Files, Sync} = if n > 0 {
          val a = next(seed)
          val b = next(a)
          val c = next(b)
          recover({ match a / 65536 % 8 {
            0 -> writeText(path(b), n.toString)
            1 -> appendText(path(b), n.toString)
            2 -> deleteFile(path(b))
            3 -> createFolder(path(b))
            4 -> only(path(b))
            5 -> only(".")
            _ -> moveFile(path(b), path(c))
          } }) { _: FileError -> () }
          some(c, n - 1)
        }
        // Each path with what is there.
        fun all(path: String): List[String] / {Files, Fail[FileError]} = match fileInfo(path) {
          Some(FileInfo(_, true)) -> listFolder(path).flatMap({ n -> all("${'$'}{path}/${'$'}{n}") }).prepend(path)
          _ -> ["${'$'}{path} ${'$'}{readText(path)}"]
        }
        fun syncAll(path: String): Unit / {Files, Sync, Fail[FileError]} = {
          only(path)
          if fileInfo(path) == Some(FileInfo(0, true)) && recover({ listFolder(path); true }) { _ -> false } { listFolder(path).forEach { n -> syncAll("${'$'}{path}/${'$'}{n}") } }
        }
        fun search(seed: Int, end: Int): String = if seed == end { "the same" } else {
          forAllPowerCuts { disk ->
            val before = disk.untilCut { some(seed, 12); syncAll("."); val seen = all("."); recover({ writeText("z", "more") }) { _: FileError -> () }; seen }
            val after = disk.afterCut { all(".") }
            match before { Some(seen) -> assert(after.filter { s -> !s.startsWith("./z") } == seen, "seed ${'$'}{seed}: ${'$'}{after}, and not ${'$'}{seen}"); None -> () }
            // And that is all that is written to this disk, so each time it is a new one.
            assert(after.size < 20)
          }
          search(seed + 1, end)
        }
        fun main() = println(search(1, 25))
    """))

    @Test
    fun `the body ends at the cut, and a finally block once it uses the disk`() = assertEquals(
        """
        before 1: start, out, None
        after 1: start, out, None
        before 2: start, one, out, None
        after 2: start, one, out, None
        before 3: start, one, two, out, None
        after 3: start, one, two, out, None
        before 4: start, one, two, out, clean, Some(7)
        """.trimIndent(),
        main("""
            forAllPowerCuts { disk ->
              var said = []
              val r = disk.untilCut {
                try { said = said.append("start"); writeText("a", "1"); said = said.append("one"); writeText("a", "1"); said = said.append("two"); 7 }
                finally { said = said.append("out"); writeText("a", ""); said = said.append("clean") }
              }
              if disk.way == 0 { println("${'$'}{if disk.after { "after" } else { "before" }} ${'$'}{disk.step}: ${'$'}{said.append(r.toString).join(", ")}") }
            }
        """),
    )

    @Test
    fun `once the power is off, only afterCut runs`() = assertEquals(
        "before 1: None None 0 0\nafter 1: None None 1 1\nbefore 2: Some(()) None 1 1\nafter 2: Some(()) None 2 2\nbefore 3: Some(()) Some(()) 2 2",
        main("""
            forAllPowerCuts { disk ->
              val a = disk.untilCut { appendText("a", "1"); () }
              val b = disk.untilCut { appendText("a", "2"); () }
              if disk.way == 1 || disk.step == 1 && !disk.after {
                val first = disk.afterCut { match fileInfo("a") { Some(f) -> f.size; None -> 0 } }
                // The power does not go again, so nothing is lost here.
                disk.afterCut { writeText("b", "x"); appendText("b", "y") }
                assert(disk.afterCut { readText("b") } == "xy")
                assert(disk.untilCut { readText("b") } == Some("xy"))
                println("${'$'}{if disk.after { "after" } else { "before" }} ${'$'}{disk.step}: ${'$'}{a} ${'$'}{b} ${'$'}{first} ${'$'}{disk.afterCut { match fileInfo("a") { Some(f) -> f.size; None -> 0 } }}")
              } else { disk.afterCut { () } }
            }
        """),
    )

    @Test
    fun `an operation that fails is no step, and a failure of the body is one of the property`() {
        assertEquals("uncaught failure: FileError(\"no/a\", Missing)", problem("forAllPowerCuts { disk -> disk.untilCut { writeText(\"no/a\", \"\") } }"))
        assertEquals("1", main("var steps = 0; forAllPowerCuts { disk -> { steps = disk.step; disk.untilCut { recover({ writeText(\"no/a\", \"\") }) { _: FileError -> () }; recover({ syncFile(\"no\") }) { _: FileError -> () } } } }; println(steps.toString)"))
        assertEquals("uncaught failure: \"so\"", problem("forAllPowerCuts { _ -> fail(\"so\") }"))
        // An error goes no further, though there is somebody who would take it.
        assertEquals("uncaught failure: \"so\"", problem("recover({ forAllPowerCuts { _ -> fail(\"so\") } }) { _: String -> () }"))
    }

    @Test
    fun `a program that goes on for ever`() {
        assertEquals("forAllPowerCuts gives up, as the body still changes the disk after 20 steps; if it ends at all, set maxSteps", problem("forAllPowerCuts(maxSteps = 20) { disk -> disk.untilCut { loop { appendText(\"a\", \"x\") } } }"))
        assertEquals("", problem("forAllPowerCuts(maxSteps = 4) { disk -> disk.untilCut { appendText(\"a\", \"x\"); appendText(\"a\", \"x\"); appendText(\"a\", \"x\") } }"))
    }

    @Test
    fun `several fibers, a deterministic run, and other handlers`() {
        val work = "par([1, 2, 3]) { n -> replaceText(\"f${'$'}{n}\", \"${'$'}{n}\") }; Clock.sleep(1.hour)"
        val check = "val all = disk.afterCut { listFolder(\"\").filter { n -> !n.endsWith(\".new\") }.map { n -> \"f\" + readText(n) == n } }; assert(all.all { ok -> ok })"
        assertEquals("", problem("forAllPowerCuts { disk -> disk.untilCut { Runtime.deterministic(1).run { $work } }; $check }"), "a run inside")
        assertEquals("", problem("forAllPowerCuts { disk -> Runtime.deterministic(1).run { disk.untilCut { $work }; $check } }"), "a run around")
        assertEquals("", problem("forAllSeeds(3) { seed -> forAllPowerCuts { disk -> Runtime.deterministic(seed).run { disk.untilCut { $work }; $check } } }"), "with several seeds")
        assertContains(
            assertFailsWith<Panic> { run("fun main() = forAllSeeds(3) { _ -> forAllPowerCuts { disk -> disk.untilCut { writeText(\"a\", Gen.int(5, 9).toString) }; assert(disk.afterCut { listFolder(\"\") }.size == 1) } }") }.msg,
            "the power went before writing a (step 1)",
        )
        // Both are their own, one inside the other.
        assertEquals("", problem("forAllPowerCuts { a -> a.untilCut { writeText(\"a\", \"\"); forAllPowerCuts { b -> { b.untilCut { writeText(\"b\", \"\") }; assert(!b.afterCut { listFolder(\"\") }.contains(\"a\")) } }; assert(listFolder(\"\") == [\"a\"]) } }"))
    }

    @Test
    fun `a test has to ask for it, and nothing else can cut the power`() {
        fun error(source: String) = assertFailsWith<CompileErrors> { Korvai.load("test.krv", source) }.errors.first()
        val sync = error("test \"a\" { recover({ syncFile(\"a\") }) { _: FileError -> () } }")
        assertEquals("recover performs Sync, but a test allows only", sync.msg.substringBefore(" {"))
        assertEquals("put it in withFilesInMemory(emptyMap()) { ... }, or in withFilesOnDisk { ... } if it is about real files", sync.fix)
        val cut = "PowerCut(1, false, 0).afterCut { () }"
        assertContains(error("fun main() = $cut").msg, "performs SimulatedDisk, which has no default handler")
        for (source in listOf("fun main() = $cut", "test \"a\" { $cut }")) assertContains(error(source).fix!!, "cut the power in the body of forAllPowerCuts")
        assertContains(panic("Runtime.deterministic(1).run { recover({ syncFile(\"a\") }) { _: FileError -> () } }"), "a deterministic run cannot use the disk; handle Files, as withFilesInMemory does")
    }

    @Test
    fun `programs that know nothing of Sync go on working`() = assertEquals("x y 3", run("""
        // A handler of their own, a function that passes on what it is given, and names that are new in the prelude.
        fun wrapped[A, e](body: () -> A / {Files | e}): A / e = withFilesInMemory(emptyMap()) { body() }
        fun real[A, e](body: () -> A / {Files | e}): A / {Blocking | e} = withFilesOnDisk(body)
        effect Sync { fileSync(n: Int): Int }
        type Power = Off
        record Place(x: Int)
        fun syncFile(n: Int): Int / {Sync} = fileSync(n)
        fun left(n: Int): Int = n
        fun own[A](body: () -> A / {Files}): A = handle body() with Files {
          fileRead(_) -> resume(FileOk("y".toBytes))
          fileWrite(_, _, _) -> resume(FileOk(()))
          fileList(_) -> resume(FileOk([]))
          fileStat(_) -> resume(FileOk(None))
          folderCreate(_) -> resume(FileOk(()))
          fileDelete(_) -> resume(FileOk(()))
          fileMove(_, _) -> resume(FileOk(()))
        }
        fun main() = {
          val a = wrapped { recover({ writeText("a", "x"); readText("a") }) { e: FileError -> e.message } }
          val b = own { recover({ readText("a") }) { e: FileError -> e.message } }
          val c = handle syncFile(left(Place(2).x)) with Sync { fileSync(n) -> resume(n + 1) }
          println("${'$'}{a} ${'$'}{b} ${'$'}{c}")
        }
    """))
}

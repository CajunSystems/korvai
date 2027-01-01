package korvai

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `korvai agents`, which writes into files that people have written. */
class AgentsTest {
    private fun inFolder(test: (File) -> Unit) {
        val dir = Files.createTempDirectory("korvai-agents").toFile()
        try {
            test(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private val File.agents get() = File(this, "AGENTS.md")
    private val File.claude get() = File(this, "CLAUDE.md")
    private val section get() = "${Agents.BEGIN}\n\n${Agents.guide}\n${Agents.END}\n"
    private val include get() = "${Agents.BEGIN}\n\n@AGENTS.md\n\n${Agents.END}\n"

    /** Runs it, and says what it would do after that, which has to be nothing. */
    private fun run(dir: File) {
        assertEquals(0, Agents.main(emptyList(), dir))
        assertEquals(emptyList(), Agents.changes(dir))
        assertEquals(0, Agents.main(listOf("--check"), dir))
    }

    private fun refused(dir: File): String {
        val before = dir.listFiles()!!.filter { it.isFile }.associate { it.name to it.readBytes().toList() }
        val why = assertFailsWith<Agents.Left> { Agents.changes(dir) }.message!!
        assertEquals(1, Agents.main(emptyList(), dir))
        assertEquals(before, dir.listFiles()!!.filter { it.isFile }.associate { it.name to it.readBytes().toList() })
        return why
    }

    @Test
    fun `the guide has nothing in it that only the site needs`() {
        assertTrue(Agents.guide.startsWith("# Korvai for AI agents\n"))
        for (left in listOf("{{", "```korvai ", "```output", "```console ")) assertFalse(left in Agents.guide, left)
        assertContains(Agents.guide, "https://cajunsystems.github.io/korvai/library.md")
        // Codex reads no more than this of all such files together.
        assertTrue(section.toByteArray().size < 30_000, "${section.toByteArray().size}")
    }

    @Test
    fun `an empty folder gets both files, and --check makes none`() = inFolder { dir ->
        assertEquals(1, Agents.main(listOf("--check"), dir))
        assertEquals(0, dir.list()!!.size)
        run(dir)
        assertEquals(section, dir.agents.readText())
        assertEquals(include, dir.claude.readText())
    }

    @Test
    fun `what others wrote stays, before and after`() = inFolder { dir ->
        dir.agents.writeText("# Ours\n\nBe kind.")
        dir.claude.writeText("# Claude\n")
        run(dir)
        assertEquals("# Ours\n\nBe kind.\n\n$section", dir.agents.readText())
        assertEquals("# Claude\n\n$include", dir.claude.readText())

        // The guide of another korvai, whose first comment had other words too.
        dir.agents.writeText("a\n<!-- korvai agents: begin. Old. -->\nold\nrules\n${Agents.END}\n\n\nb  ")
        run(dir)
        assertEquals("a\n$section\n\nb  ", dir.agents.readText())
    }

    @Test
    fun `line ends stay those of Windows`() = inFolder { dir ->
        dir.agents.writeText("a\r\nb\r\n")
        run(dir)
        assertEquals("a\r\nb\r\n\r\n" + section.replace("\n", "\r\n"), dir.agents.readText())
    }

    @Test
    fun `a file that includes the guide, or is it, stays as it is`() {
        inFolder { dir ->
            dir.claude.writeText("# Claude\n@AGENTS.md\nmore")
            run(dir)
            assertEquals("# Claude\n@AGENTS.md\nmore", dir.claude.readText())
        }
        inFolder { dir ->
            dir.agents.writeText("ours\n")
            Files.createSymbolicLink(dir.claude.toPath(), File("AGENTS.md").toPath())
            run(dir)
            assertTrue(Files.isSymbolicLink(dir.claude.toPath()))
            assertEquals("ours\n\n$section", dir.claude.readText())
        }
        inFolder { dir ->
            dir.claude.writeText("ours\n")
            Files.createSymbolicLink(dir.agents.toPath(), File("CLAUDE.md").toPath())
            run(dir)
            assertTrue(Files.isSymbolicLink(dir.agents.toPath()))
            assertEquals("ours\n\n$section", dir.claude.readText())
        }
        // Here the link is there before the file that it is for.
        inFolder { dir ->
            Files.createSymbolicLink(dir.claude.toPath(), File("AGENTS.md").toPath())
            run(dir)
            assertEquals(section, dir.claude.readText())
        }
    }

    @Test
    fun `neither file is changed if one is not clear`() {
        for (text in listOf(Agents.BEGIN, Agents.END, "${Agents.END}\n${Agents.BEGIN}", "$section$section")) inFolder { dir ->
            dir.agents.writeText(text)
            assertContains(refused(dir), "AGENTS.md: it does not have one line")
        }
        inFolder { dir ->
            dir.claude.writeText(Agents.BEGIN)
            assertContains(refused(dir), "CLAUDE.md: it does not have one line")
        }
        inFolder { dir ->
            dir.agents.writeText("ours\n\n${Agents.guide}")
            assertContains(refused(dir), "a copy of the guide already")
        }
        inFolder { dir ->
            dir.agents.writeBytes("caf\u00e9".toByteArray(Charsets.ISO_8859_1))
            assertEquals("AGENTS.md is not in UTF-8", refused(dir))
        }
        inFolder { dir ->
            dir.agents.mkdir()
            assertContains(refused(dir), "cannot read AGENTS.md")
        }
    }

    @Test
    fun `a link to nowhere is not followed`() {
        for (name in listOf("AGENTS.md", "CLAUDE.md")) inFolder { dir ->
            Files.createSymbolicLink(File(dir, name).toPath(), File("gone.md").toPath())
            assertEquals("$name: it is a link to a file that is not there", refused(dir))
            assertEquals(listOf(name), dir.list()!!.toList())
        }
    }

    @Test
    fun `other options are not known`() {
        for (args in listOf(listOf("x"), listOf("--json"), listOf("--check", "--print"))) assertEquals(null, Agents.main(args))
    }
}

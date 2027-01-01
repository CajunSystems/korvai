package korvai

import java.io.File
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/**
 * `korvai agents`: puts the guide for AI agents into a project, where they look for it. It is the guide of this Korvai, and not the newest one.
 * Codex, opencode, pi and others read `AGENTS.md`. Claude Code reads `CLAUDE.md`, which can include another file.
 *
 * Only what is between [BEGIN] and [END] belongs to Korvai. All else in these files is somebody else's, and stays as it is.
 */
internal object Agents {
    const val BEGIN = "<!-- korvai agents: begin. This part is written by the command `korvai agents`. Write your own rules outside of it. -->"
    const val END = "<!-- korvai agents: end -->"
    private const val SITE = "https://cajunsystems.github.io/korvai"
    private const val INCLUDE = "@AGENTS.md"

    /** Why a file is left as it is. */
    class Left(why: String) : Exception(why)

    /** The page of the site, as Markdown without what only the site needs. */
    val guide: String by lazy {
        Agents::class.java.getResource("/korvai/agents.md")!!.readText().trimEnd()
            .replace("{{site}}", SITE)
            .replace(Regex("^```korvai .*$", RegexOption.MULTILINE), "```korvai")
            .replace(Regex("^```output.*$", RegexOption.MULTILINE), "```text")
            .replace(Regex("^```console .*$", RegexOption.MULTILINE), "```console") + "\n"
    }

    /** [text] with [part] as what Korvai has in it: in place of what it had before, or else at the end. */
    fun put(part: String, text: String): String {
        val lines = text.lines()
        val from = lines.indices.filter { lines[it].startsWith(BEGIN.substringBefore(". ")) }
        val to = lines.indices.filter { lines[it].trim() == END }
        val newline = if ("\r\n" in text) "\r\n" else "\n"
        // With empty lines, as Markdown takes a comment and what is right below it for one thing.
        val own = listOf(BEGIN, "") + part.trimEnd().lines() + listOf("", END)
        return when {
            from.isEmpty() && to.isEmpty() -> {
                if (lines.any { it.trim() == guide.lineSequence().first() }) throw Left("it has a copy of the guide already, which was not written by this command; take that out first")
                val before = text.trimEnd()
                (if (before.isEmpty()) "" else before + newline + newline) + own.joinToString(newline) + newline
            }
            from.size == 1 && to.size == 1 && from[0] < to[0] -> (lines.take(from[0]) + own + lines.drop(to[0] + 1)).joinToString(newline)
            else -> throw Left("it does not have one line that begins with '${BEGIN.substringBefore(". ")}' and one '$END' after it, so it is not clear what to replace")
        }
    }

    /** What the files in [folder] should have, for those that do not have it. Changes nothing. */
    fun changes(folder: File): List<Pair<File, String>> {
        val agents = File(folder, "AGENTS.md")
        val claude = File(folder, "CLAUDE.md")
        return listOfNotNull(
            change(agents) { put(guide, it) },
            // One can be a link to the other.
            if (claude.exists() && agents.exists() && Files.isSameFile(claude.toPath(), agents.toPath()) || linksTo(claude, agents)) null
            else change(claude) { if (it.lineSequence().any { l -> l.trim() == INCLUDE }) it else put(INCLUDE, it) },
        )
    }

    /** Also if [to] is not there yet. */
    private fun linksTo(link: File, to: File) =
        Files.isSymbolicLink(link.toPath()) && link.toPath().resolveSibling(Files.readSymbolicLink(link.toPath())).normalize() == to.toPath().normalize()

    private fun change(f: File, new: (String) -> String): Pair<File, String>? {
        try {
            if (Files.isSymbolicLink(f.toPath()) && !f.exists()) throw Left("it is a link to a file that is not there")
            val old = if (Files.exists(f.toPath())) readStrictly(f) else ""
            return new(old).takeIf { it != old }?.let { f to it }
        } catch (e: CharacterCodingException) {
            throw Left("${f.name} is not in UTF-8")
        } catch (e: IOException) {
            throw Left("cannot read ${f.name}: ${e.message ?: e}")
        } catch (e: Left) {
            throw Left("${f.name}: ${e.message}")
        }
    }

    /** Gives the exit code, or null if [args] make no sense. */
    fun main(args: List<String>, folder: File = File(".")): Int? {
        if (args.size > 1 || args.any { it != "--check" && it != "--print" }) return null
        if (args == listOf("--print")) {
            print(guide)
            return 0
        }
        val changes = try {
            changes(folder)
        } catch (e: Left) {
            System.err.println("korvai: nothing is changed, as ${e.message}")
            return 1
        }
        for ((f, text) in changes) {
            if (args.isEmpty()) try {
                if (f.exists()) replace(f, text) else Files.writeString(f.toPath(), text, StandardOpenOption.CREATE_NEW)
            } catch (e: IOException) {
                System.err.println("korvai: cannot write ${f.name}, which is left as it was: ${e.message ?: e}")
                return 1
            }
            println(f.name)
        }
        return if (args.isEmpty() || changes.isEmpty()) 0 else 1
    }
}

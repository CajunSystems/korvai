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

    /** A line of a file: from where to where it goes, and what is in it without its end. */
    private class Line(val from: Int, val to: Int, val text: String)

    /** All of [text] is in one of them, whatever its line ends are. */
    private fun linesOf(text: String): List<Line> {
        var at = 0
        return text.split("\n").map { l -> Line(at, minOf(at + l.length + 1, text.length), l.removeSuffix("\r")).also { at = it.to } }
    }

    /** [text] with [part] as what Korvai has in it: in place of what it had before, or else at the end. Each character outside of that stays. */
    fun put(part: String, text: String): String {
        val lines = linesOf(text)
        val from = lines.filter { it.text.startsWith(BEGIN.substringBefore(". ")) }
        val to = lines.filter { it.text.trim() == END }
        // With empty lines, as Markdown takes a comment and what is right below it for one thing.
        val own = listOf(BEGIN, "") + part.trimEnd().lines() + listOf("", END)
        /** With the line end that is used right there. */
        fun section(near: Line) = (if (text.startsWith("\r\n", near.from + near.text.length)) "\r\n" else "\n").let { end -> own.joinToString("") { it + end } }
        return when {
            from.isEmpty() && to.isEmpty() -> {
                if (lines.any { it.text.trim() == guide.lineSequence().first() }) throw Left("it has a copy of the guide already, which was not written by this command; take that out first")
                val section = section(lines.first())
                val newline = section.takeLastWhile { it == '\r' || it == '\n' }
                val gap = when {
                    text.isEmpty() || lines.size > 1 && lines.takeLast(2).all { it.text.isBlank() } -> ""
                    lines.last().text.isEmpty() -> newline
                    else -> newline + newline
                }
                text + gap + section
            }
            from.size == 1 && to.size == 1 && from[0].from < to[0].from -> {
                val section = section(from[0])
                // The last line may have no end.
                val own = if (text.endsWith("\n") || to[0].to < text.length) section else section.trimEnd()
                text.substring(0, from[0].from) + own + text.substring(to[0].to)
            }
            else -> throw Left("it does not have one line that begins with '${BEGIN.substringBefore(". ")}' and one '$END' after it, so it is not clear what to replace")
        }
    }

    /** Claude Code includes no file for a line in a block of code. */
    private fun includes(text: String): Boolean {
        var fence: String? = null
        for (line in linesOf(text)) {
            val l = line.text.trim()
            val open = fence
            if (open == null) {
                if (l == INCLUDE) return true
                fence = Regex("^(`{3,}|~{3,})").find(l)?.value
            } else if (l.startsWith(open) && l.all { it == open[0] }) fence = null
        }
        return false
    }

    /** What the files in [folder] should have, for those that do not have it. Changes nothing. */
    fun changes(folder: File): List<Pair<File, String>> {
        val agents = File(folder, "AGENTS.md")
        val claude = File(folder, "CLAUDE.md")
        return listOfNotNull(
            change(agents) { put(guide, it) },
            // One can be a link to the other.
            if (claude.exists() && agents.exists() && Files.isSameFile(claude.toPath(), agents.toPath()) || linksTo(claude, agents)) null
            else change(claude) { if (includes(it)) it else put(INCLUDE, it) },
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

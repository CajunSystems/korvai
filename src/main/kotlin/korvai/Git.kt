package korvai

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * A library in a git repository, as it was at one [commit]. The [version] is what had it when it was added: a tag, or [HEAD] in a repository without
 * versions. Only people and `korvai update` read it. Without one, the commit is all that anybody wanted.
 */
internal class GitSource(val url: String, val commit: String, val version: String?) {
    /** What errors call it. */
    val shown get() = (version?.takeIf { it != HEAD }?.let { "$it, " } ?: "") + "commit ${commit.take(7)}"

    /** The same in one word. */
    val short get() = version?.takeIf { it != HEAD } ?: commit.take(7)

    /** Where it is, if it is there. All of a commit is in its name, so this never changes, and projects can share it. */
    val folder get() = File(HOME, commit)

    /** Gets it, unless it is there already. Nothing in it is run. Throws [GitProblem]. */
    fun fetch(name: String = "") {
        if (folder.isDirectory) return
        System.err.println("korvai: getting ${"$name $short".trim()} from $url")
        try {
            HOME.mkdirs()
            val new = Files.createTempDirectory(HOME.toPath(), ".new-").toFile()
            try {
                checkOut(new)
                File(new, ".git").let { d -> d.walk().forEach { it.setWritable(true) }; d.deleteRecursively() }
                try {
                    Files.move(new.toPath(), folder.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } catch (e: IOException) {
                    // Another korvai was faster, and has the same.
                    if (!folder.isDirectory) throw e
                }
            } finally {
                new.deleteRecursively()
            }
        } catch (e: IOException) {
            throw GitProblem("cannot write to $HOME: ${e.message}")
        }
    }

    private fun checkOut(dir: File) {
        val at = arrayOf("-C", dir.path)
        // Without a template there are no hooks.
        git("init", "-q", "--template=", "--object-format=" + if (commit.length == 64) "sha256" else "sha1", dir.path)
        try {
            git(*at, "fetch", "-q", "--depth=1", "--no-tags", "--", url, commit)
        } catch (_: GitProblem) {
            // Some servers only give what has a name.
            git(*at, "fetch", "-q", "--no-tags", "--", url, "+refs/heads/*:refs/all/heads/*", "+refs/tags/*:refs/all/tags/*")
            if (!finds(*at, "cat-file", "-e", commit)) throw GitProblem("it has no commit $commit")
        }
        if (git(*at, "cat-file", "-t", commit).trim() != "commit") throw GitProblem("$commit is not a commit")
        // The same files everywhere, and no links, which could lead out of it. What somebody has set for all repositories is not for this one:
        // the files of the library could choose a filter from it, which git would run.
        git(*at, "-c", "core.symlinks=false", "-c", "core.autocrlf=false", "checkout", "-q", "--detach", commit, alone = true)
    }

    companion object {
        /** What a repository starts with, and the [version] that follows it. */
        const val HEAD = "HEAD"
        private val HOME = File(System.getenv("KORVAI_HOME") ?: (System.getProperty("user.home") + "/.korvai"), "libraries").absoluteFile.normalize()
        private val URL = Regex("(https|ssh|file)://[^\\s\\p{Cntrl}\"\\\\]+|[\\w.][\\w.-]*@[\\w.][\\w.-]*:[^\\s\\p{Cntrl}\"\\\\]+")
        private val COMMIT = Regex("[0-9a-f]{40}|[0-9a-f]{64}")
        private val TAG = Regex("[^-\\s\\p{Cntrl}~^:?*\\[\\\\\"][^\\s\\p{Cntrl}~^:?*\\[\\\\\"]*")
        private val VERSION = Regex("v?(\\d{1,9})\\.(\\d{1,9})(?:\\.(\\d{1,9}))?")

        fun isCommit(text: String) = COMMIT.matches(text)
        fun isTag(text: String) = TAG.matches(text)
        fun isInHome(f: File) = f.toPath().startsWith(HOME.toPath())

        /** What is wrong with [url], and how to do better. */
        fun wrong(url: String): Pair<String, String>? = when {
            !URL.matches(url) -> "'$url' is not the address of a git repository that can be used here" to "write it as https://..., ssh://..., file://... or git@host:path"
            url.startsWith("https://") && '@' in url.substring(8).substringBefore('/') -> "an address here has no name or password in it, as others read this file" to "take it out; git has its own ways to keep these, such as a credential helper"
            else -> null
        }

        /** The numbers of a version such as `v1.2.0`, or null if [tag] is none, such as `v2-beta`. */
        fun numbers(tag: String): List<Int>? = VERSION.matchEntire(tag)?.run { groupValues.drop(1).map { it.ifEmpty { "0" }.toInt() } }

        val ORDER: Comparator<List<Int>> = compareBy({ it[0] }, { it[1] }, { it[2] })

        /** The commits that the tags of [url] have now, and the one that it starts with, which is called `HEAD`. */
        fun remote(url: String): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for (line in git("ls-remote", "-q", "--", url, HEAD, "refs/tags/*").lines()) {
                val (commit, ref) = line.split('\t').takeIf { it.size == 2 } ?: continue
                // A tag with a text of its own comes twice, the second time as the commit that it is for.
                out[ref.removePrefix("refs/tags/").removeSuffix("^{}")] = commit
            }
            return out
        }

        /** The source for the tag or commit [wanted], or else for the newest version, or without any for the newest commit. */
        fun at(url: String, wanted: String?): GitSource {
            if (wanted != null && isCommit(wanted)) return GitSource(url, wanted, null)
            val there = remote(url)
            val tag = wanted ?: there.keys.filter { numbers(it) != null }.maxWithOrNull(compareBy(ORDER) { numbers(it)!! })
            val commit = there[tag ?: HEAD] ?: throw GitProblem(if (tag == null) "it has no commits" else "it has no version $tag" + there.keys.filter { numbers(it) != null }.sortedWith(compareBy(ORDER) { numbers(it)!! }).takeLast(5).ifEmpty { null }?.let { ", but ${it.joinToString()}" }.orEmpty())
            return GitSource(url, commit, tag ?: HEAD)
        }

        private fun finds(vararg args: String) = try {
            git(*args)
            true
        } catch (_: GitProblem) {
            false
        }

        /**
         * Runs git and gives what it prints. It never asks for anything, as a tool may be waiting, but knows what somebody has set for all
         * repositories, such as where the passwords are, unless it is [alone]. Hooks never run.
         */
        private fun git(vararg args: String, alone: Boolean = false): String {
            val log = Files.createTempFile("korvai-git", ".txt").toFile()
            try {
                val builder = ProcessBuilder(listOf("git", "-c", "core.hooksPath=${log.path}.none") + args).redirectError(log)
                builder.environment().apply {
                    // A hook of git that runs korvai has these, for another repository.
                    for (v in listOf("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_OBJECT_DIRECTORY", "GIT_ALTERNATE_OBJECT_DIRECTORIES", "GIT_COMMON_DIR", "GIT_NAMESPACE", "GIT_PREFIX", "GIT_TEMPLATE_DIR")) remove(v)
                    if (alone) {
                        this["GIT_CONFIG_NOSYSTEM"] = "1"
                        // Before 2.32 git only knows where the home is.
                        for (v in listOf("GIT_CONFIG_GLOBAL", "HOME", "XDG_CONFIG_HOME")) this[v] = "${log.path}.none"
                        for (v in listOf("GIT_CONFIG_COUNT", "GIT_CONFIG_PARAMETERS")) remove(v)
                    }
                    this["GIT_TERMINAL_PROMPT"] = "0"
                    this["GIT_ALLOW_PROTOCOL"] = "https:ssh:file"
                    this["LC_ALL"] = "C"
                    if ("GIT_SSH" !in this) putIfAbsent("GIT_SSH_COMMAND", "ssh -oBatchMode=yes")
                }
                val p = try {
                    builder.start()
                } catch (_: IOException) {
                    throw GitProblem("git is not installed, or not on the PATH")
                }
                p.outputStream.close()
                val out = p.inputStream.readBytes().decodeToString()
                if (p.waitFor() != 0) throw GitProblem(log.readText().lines().firstOrNull { it.startsWith("fatal: ") || it.startsWith("error: ") }?.substringAfter(": ") ?: log.readText().trim().lines().last())
                return out
            } finally {
                log.delete()
            }
        }
    }
}

/** Why something could not be had from a git repository. */
internal class GitProblem(msg: String) : Exception(msg)

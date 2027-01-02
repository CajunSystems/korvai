package korvai

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.URI
import java.net.URISyntaxException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.MissingResourceException
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.xml.sax.SAXException

/** A jar in a Maven repository: the [version] of [group]:[artifact], and which of its jars if it is not the usual one. */
internal data class Coordinates(val group: String, val artifact: String, val version: String?, val classifier: String?) {
    /** What the manifest calls it, unless somebody chose another name. */
    val name get() = artifact + classifier?.let { "-$it" }.orEmpty()
    val folder get() = "${group.replace('.', '/')}/$artifact"
    val jar get() = "$artifact-$version${classifier?.let { "-$it" }.orEmpty()}.jar"

    fun isSame(o: Coordinates) = group == o.group && artifact == o.artifact && classifier == o.classifier

    override fun toString() = listOfNotNull(group, artifact, version, classifier).joinToString(":")

    companion object {
        private val FORM = Regex("([\\w.-]+):([\\w.-]+)(?::([\\w.+-]+)(?::([\\w.-]+))?)?")

        fun read(text: String): Coordinates? = FORM.matchEntire(text)?.groupValues?.takeIf { v -> v.drop(1).none { it.startsWith(".") || it.startsWith("-") || ".." in it } }
            ?.let { (_, g, a, v, c) -> Coordinates(g, a, v.ifEmpty { null }, c.ifEmpty { null }) }
    }
}

/** A jar that a manifest names by its [coordinates], and pins by its hash. */
internal class MavenSource(val coordinates: Coordinates, val sha256: String) {
    val shown get() = "$coordinates"

    /** Where it is, if it is there. What is in it is what the name of its folder says, so projects can share it. */
    val file get() = File(File(Home.folder("jars"), sha256), coordinates.jar)

    /** Gets it, unless it is there already, and still the same. Throws [MavenProblem]. */
    fun fetch() {
        if (file.isFile && hash(file) == sha256) return
        val now = MavenRepositories.DEFAULT.get(coordinates, sha256).sha256
        if (now != sha256) throw MavenProblem("it is another jar there than the one that is written here: its sha256 is $now")
    }

    companion object {
        private val HASH = Regex("[0-9a-f]{64}")

        fun isHash(text: String) = HASH.matches(text)

        fun hash(f: File): String = f.inputStream().use { copy(it, OutputStream.nullOutputStream()) }

        /** Gives the hash of all that it copies. */
        fun copy(from: InputStream, to: OutputStream): String {
            val hash = MessageDigest.getInstance("SHA-256")
            from.copyTo(DigestOutputStream(to, hash))
            return HexFormat.of().formatHex(hash.digest())
        }
    }
}

/** Those at [addresses], with spaces between them. The newest version is the one that the first of them has, so nobody gets in by putting a newer one into another. */
internal class MavenRepositories(addresses: String) {
    private val all = addresses.split(Regex("\\s+")).filter { it.isNotEmpty() }.map(::MavenRepository)

    /** Gets the jar of [c] as it is now, and keeps it. If [wanted] says that it has to be another one, it keeps nothing. */
    fun get(c: Coordinates, wanted: String? = null): MavenSource {
        var other: MavenSource? = null
        var problem: MavenProblem? = null
        for (r in all) try {
            val m = r.get(c, wanted) ?: continue
            if (wanted == null || m.sha256 == wanted) return m
            if (other == null) other = m
        } catch (e: MavenProblem) {
            // With a hash it does not matter which one has it. Without, a later one could have something else.
            if (wanted == null) throw e
            if (problem == null) problem = e
        }
        return other ?: throw problem ?: MavenProblem(missing(c))
    }

    private fun missing(c: Coordinates): String {
        val versions = all.flatMap { it.versions(c) }
        return if (versions.isEmpty()) "there is no ${c.group}:${c.artifact}"
        else if (c.version in versions) "version ${c.version} has no ${if (c.classifier == null) "jar" else "jar ${c.classifier}"}"
        else "it has no version ${c.version}; the newest is ${newest(c.copy(version = null))}"
    }

    /** The newest version of [c] for everybody. If it has one already, this is about the repository that has that one. */
    fun newest(c: Coordinates): String {
        val there = all.asSequence().filter { it.versions(c).isNotEmpty() }
        val one = there.firstOrNull { c.version == null || c.version in it.versions(c) } ?: there.firstOrNull()
        return one?.newest(c) ?: throw MavenProblem("there is no ${c.group}:${c.artifact}")
    }

    // ---- What a jar needs ----

    /**
     * What the jar of [c] needs when it runs, as its description says. That is only for people, who decide themselves. What cannot be told from
     * that file and those that it builds on, such as some versions, is left out.
     */
    fun needs(c: Coordinates): List<Coordinates> {
        val poms = ArrayList<Element>()
        var at: Coordinates? = c
        while (at != null && poms.size < 10) {
            val pom = all.firstNotNullOfOrNull { it.document("${at.folder}/${at.version}/${at.artifact}-${at.version}.pom") } ?: break
            poms += pom
            at = pom.child("parent")?.let { Coordinates.read("${it.text("groupId")}:${it.text("artifactId")}:${it.text("version")}") }?.takeIf { it.version != null }
        }
        val values = HashMap<String, String>()
        for (p in poms.reversed()) for (e in p.child("properties")?.children().orEmpty()) values[e.tagName] = e.textContent.trim()
        for (prefix in listOf("project.", "pom.", "")) {
            values["${prefix}version"] = c.version!!
            values["${prefix}groupId"] = c.group
        }
        poms.firstOrNull()?.child("parent")?.let { values["project.parent.version"] = it.text("version") }
        fun filled(text: String): String {
            var t = text
            // One can have others in it, and those can go round in circles.
            repeat(5) { t = VALUE.replace(t) { m -> values[m.groupValues[1]] ?: m.value }.take(1000) }
            return t
        }
        fun key(d: Element) = filled(d.text("groupId")) + ":" + filled(d.text("artifactId")) + ":" + filled(d.text("classifier"))
        val managed = poms.reversed().flatMap { it.child("dependencyManagement")?.child("dependencies")?.children("dependency").orEmpty() }.associateBy(::key)
        return poms.flatMap { it.child("dependencies")?.children("dependency").orEmpty() }.distinctBy(::key).mapNotNull { d ->
            fun of(name: String) = filled(d.text(name).ifEmpty { managed[key(d)]?.text(name).orEmpty() })
            if (of("scope") !in listOf("", "compile", "runtime") || of("optional") == "true" || of("type") !in listOf("", "jar")) return@mapNotNull null
            val (group, artifact, classifier) = key(d).split(":").takeIf { it.size == 3 } ?: return@mapNotNull null
            Coordinates.read("$group:$artifact:${of("version")}" + if (classifier.isEmpty()) "" else ":$classifier") ?: Coordinates.read("$group:$artifact")
        }
    }

    companion object {
        /** A hash says which jar it is, so for a project it does not matter where that is from. It is for a machine to say. */
        val DEFAULT by lazy { MavenRepositories(System.getenv("KORVAI_MAVEN")?.ifBlank { null } ?: "https://repo1.maven.org/maven2") }

        private val VALUE = Regex("\\$\\{([^}]*)}")
    }
}

private fun Element.children(name: String? = null): List<Element> = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }.filter { name == null || it.tagName == name }
private fun Element.child(name: String): Element? = children(name).firstOrNull()
private fun Element.text(name: String): String = child(name)?.textContent?.trim().orEmpty()

/** What is at [address], in the way that Maven Central has it. */
internal class MavenRepository(address: String) {
    private val address = address.trimEnd('/')

    /** Gets the jar of [c] as it is now, and keeps it, unless [wanted] says that it has to be another one. Null if it is not there. */
    fun get(c: Coordinates, wanted: String? = null): MavenSource? {
        System.err.println("korvai: getting ${c.name} ${c.version} from $address")
        try {
            val home = Home.folder("jars").also { it.mkdirs() }
            val new = Files.createTempFile(home.toPath(), ".new-", ".jar")
            try {
                val hash = open("${c.folder}/${c.version}/${c.jar}") { from -> Files.newOutputStream(new).use { MavenSource.copy(from, it) } } ?: return null
                val m = MavenSource(c, hash)
                if (wanted == null || wanted == hash) {
                    if (Libraries.wrong(new.toFile()) != null) throw MavenProblem("what is there is no jar")
                    m.file.parentFile.mkdirs()
                    Files.move(new, m.file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                }
                return m
            } finally {
                Files.deleteIfExists(new)
            }
        } catch (e: IOException) {
            throw MavenProblem("cannot write to ${Home.folder("jars")}: ${e.message}")
        }
    }

    // ---- Versions ----

    private val versions = HashMap<String, List<String>>()

    fun versions(c: Coordinates): List<String> = versions.getOrPut(c.folder) {
        document("${c.folder}/maven-metadata.xml")?.child("versioning")?.child("versions")?.children("version")?.map { it.textContent.trim() }.orEmpty()
    }

    /** The newest version of [c] for everybody. If it has one already, what is after the numbers stays, such as in `33.4.0-android`. */
    fun newest(c: Coordinates): String {
        val all = versions(c).filter { Coordinates.read("a:a:$it") != null }
        if (all.isEmpty()) throw MavenProblem("there is no ${c.group}:${c.artifact}")
        val old = c.version?.let(::numbers)
        if (c.version != null && old == null) return c.version
        val ends = if (old == null || old.second in FINAL) FINAL else listOf(old.second)
        val good = all.mapNotNull { v -> numbers(v)?.takeIf { it.second in ends }?.let { v to it } }
        // Some began with dates, such as 20040616, which is not newer than 2.18.
        val best = good.filter { it.second.first[0] < 1_000_000 }.ifEmpty { good }.maxWithOrNull(compareBy<Pair<String, Pair<List<Int>, String>>, List<Int>>(ORDER) { it.second.first }.thenBy { -ends.indexOf(it.second.second) })
        if (old == null) return best?.first ?: all.last()
        return if (best == null || ORDER.compare(best.second.first, old.first) <= 0) c.version!! else best.first
    }

    /** The file at [path] as XML, or null if there is none. */
    fun document(path: String): Element? = open(path) { from ->
        try {
            // It is from somebody else, and cannot say what other files to read.
            val factory = DocumentBuilderFactory.newInstance().apply { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            factory.newDocumentBuilder().apply { setErrorHandler(null) }.parse(from.readNBytes(LONGEST).inputStream()).documentElement
        } catch (_: SAXException) {
            throw MavenProblem("$address/$path is not in the form that it should have")
        } catch (_: MissingResourceException) {
            // In an executable the parser does not have the texts of its errors, and fails with this when it looks for one.
            throw MavenProblem("$address/$path is not in the form that it should have")
        }
    }

    // ---- How to get there ----

    private val client by lazy {
        val b = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).followRedirects(HttpClient.Redirect.NORMAL)
        // As git does it. Java itself only looks at its own properties.
        fun env(name: String) = (System.getenv(name) ?: System.getenv(name.lowercase()))?.ifEmpty { null }
        val host = URI(address).host.orEmpty()
        val proxy = env("HTTPS_PROXY")?.takeIf { address.startsWith("https:") && !isDirect(host, env("NO_PROXY").orEmpty()) && System.getProperty("https.proxyHost") == null }
        if (proxy != null) {
            val p = try { URI(if ("://" in proxy) proxy else "http://$proxy") } catch (_: URISyntaxException) { null }
            b.proxy(ProxySelector.of(InetSocketAddress(p?.host ?: throw MavenProblem("HTTPS_PROXY is not the address of a proxy"), if (p.port < 0) 80 else p.port)))
        }
        b.build()
    }

    /** Gives [read] the file at [path], or returns null if there is none. */
    private fun <A : Any> open(path: String, read: (InputStream) -> A): A? {
        val uri = try { URI("$address/$path").takeIf { it.scheme == "file" || it.scheme in listOf("https", "http") && it.host != null } } catch (_: URISyntaxException) { null }
            ?: throw MavenProblem("$address is not the address of a repository; write it as https://...")
        try {
            if (uri.scheme == "file") return File(uri.path).takeIf { it.isFile }?.inputStream()?.use(read)
            val request = HttpRequest.newBuilder(uri).header("User-Agent", "korvai").timeout(Duration.ofMinutes(1)).build()
            var r = client.send(request, BodyHandlers.ofInputStream())
            // Maven Central says so if it has too much to do, or if many others have the same address as this machine.
            for (pause in PAUSES) {
                if (r.statusCode() !in listOf(429, 502, 503, 504)) break
                r.body().close()
                Thread.sleep(pause)
                r = client.send(request, BodyHandlers.ofInputStream())
            }
            return r.body().use { body ->
                when (r.statusCode()) {
                    200 -> read(body)
                    404 -> null
                    429 -> throw MavenProblem("$address has had too many requests from here; try again in some minutes")
                    else -> throw MavenProblem("$address answers with status ${r.statusCode()}")
                }
            }
        } catch (e: IOException) {
            throw MavenProblem("cannot get it from $address: ${generateSequence<Throwable>(e) { it.cause }.firstNotNullOfOrNull { it.message } ?: e}")
        }
    }

    companion object {
        private val VERSION = Regex("(\\d{1,9}(?:\\.\\d{1,9})*)(.*)")

        /** Whether [host] is among those of `NO_PROXY`, where `x.org` also stands for all below it, and `*` for all that there are. */
        fun isDirect(host: String, direct: String) = direct.split(",").map { it.trim() }.any { it == "*" || it.removePrefix("*").removePrefix(".").let { d -> d.isNotEmpty() && (host == d || host.endsWith(".$d")) } }

        /** What is after the numbers of versions that are for everybody, unlike `-beta` and `-SNAPSHOT`. */
        private val FINAL = listOf("", ".Final", ".RELEASE", ".GA", "-jre")

        /** In milliseconds. */
        private val PAUSES = listOf(500L, 2000L, 5000L)

        /** Of a description, in bytes. */
        private const val LONGEST = 20_000_000

        /** The numbers of [version], and what is after them. */
        fun numbers(version: String): Pair<List<Int>, String>? = VERSION.matchEntire(version)?.run { groupValues[1].split('.').map { it.toInt() } to groupValues[2] }

        /** `1.2` and `1.2.0` are the same. */
        val ORDER = Comparator<List<Int>> { a, b -> (0 until maxOf(a.size, b.size)).map { (a.getOrNull(it) ?: 0) compareTo (b.getOrNull(it) ?: 0) }.firstOrNull { it != 0 } ?: 0 }
    }
}

/** Why a jar could not be had. */
internal class MavenProblem(msg: String) : Exception(msg)

/** Where what all projects share is kept. */
internal object Home {
    private val dir = File(System.getenv("KORVAI_HOME") ?: (System.getProperty("user.home") + "/.korvai")).absoluteFile.normalize()

    fun folder(name: String) = File(dir, name)
}

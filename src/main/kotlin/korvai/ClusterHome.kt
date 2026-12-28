package korvai

import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom

/**
 * A folder that the nodes on one machine share: the secret that lets a node into a cluster, and a file for every node
 * that runs, which is how they find each other. Only the user it belongs to can read it.
 */
class ClusterHome(private val dir: Path, givenSecret: String?) {
    private val posix = "posix" in dir.fileSystem.supportedFileAttributeViews()
    val secretFile: Path = dir.resolve("secret")

    val secret: ByteArray by lazy {
        val text = givenSecret ?: guarded { readSecret() }
        if (text.length < MIN_SECRET) throw Panic("the cluster secret has to be at least $MIN_SECRET characters long; try: openssl rand -hex 32", null)
        text.toByteArray()
    }

    private fun private(mode: String): Array<FileAttribute<*>> =
        if (posix) arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(mode))) else emptyArray()

    private fun <A> guarded(block: () -> A): A = try {
        block()
    } catch (e: IOException) {
        throw Panic("cannot use $dir for the cluster: $e", null)
    }

    /** Made on first use. */
    private fun readSecret(): String {
        Files.createDirectories(dir, *private("rwx------"))
        try {
            val made = ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
            Files.newByteChannel(secretFile, setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), *private("rw-------"))
                .use { it.write(java.nio.ByteBuffer.wrap(made.toByteArray())) }
            return made
        } catch (_: FileAlreadyExistsException) {
            if (posix && Files.getPosixFilePermissions(secretFile).any { it in OTHERS })
                throw Panic("other users can read the cluster secret; run: chmod 600 $secretFile", null)
            // Another node may be writing it right now.
            repeat(100) {
                Files.readString(secretFile).trim().let { if (it.length >= MIN_SECRET) return it }
                Thread.sleep(10)
            }
            return Files.readString(secretFile).trim()
        }
    }

    private fun folder(cluster: String) = dir.resolve("clusters").resolve(cluster)

    /** Two nodes may ask for one name, so the name alone does not do. */
    private fun fileName(id: NodeId) = "${id.name}@${java.lang.Long.toHexString(id.uid)}"

    /** Records that [id] runs at [at], and returns where the other nodes on this machine do. */
    fun announce(cluster: String, id: NodeId, at: Address): List<Address> = guarded {
        val f = Files.createDirectories(folder(cluster), *private("rwx------"))
        val temp = f.resolve(".${fileName(id)}")
        Files.writeString(temp, "${at.port} ${at.host}")
        Files.move(temp, f.resolve(fileName(id)), StandardCopyOption.ATOMIC_MOVE)
        list(f).mapNotNull(::read).distinct() - at
    }

    /** Where nodes were started on this machine, in all clusters or [only] one. */
    fun nodes(only: String?): List<Address> {
        val all = dir.resolve("clusters")
        if (!Files.isDirectory(all)) return emptyList()
        return guarded { list(all).filter { only == null || it.fileName.toString() == only }.flatMap(::list).mapNotNull(::read).distinct() }
    }

    private fun list(folder: Path) = Files.newDirectoryStream(folder).use { it.toList() }.filter { !it.fileName.toString().startsWith(".") }

    private fun read(file: Path): Address? = try {
        val (port, host) = Files.readString(file).split(' ', limit = 2) + ""
        port.toIntOrNull()?.takeIf { it in 1..0xffff && host.isNotEmpty() }?.let { Address(host, it) }
    } catch (_: IOException) {
        null // the node has just left
    }

    /** Removes the file of [id]. */
    fun withdraw(cluster: String, id: NodeId) = remove(folder(cluster).resolve(fileName(id)))

    /** Removes the files of nodes that were at [at] and are no longer. */
    fun forget(cluster: String, at: Address) = try {
        list(folder(cluster)).filter { read(it) == at }.forEach(::remove)
    } catch (_: IOException) {
        // The next node to start will try again.
    }

    private fun remove(file: Path) {
        try {
            Files.deleteIfExists(file)
        } catch (_: IOException) {
            // The next node to start will try again.
        }
    }

    companion object {
        private const val MIN_SECRET = 32
        private val OTHERS = setOf(PosixFilePermission.GROUP_READ, PosixFilePermission.OTHERS_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE)

        /** `~/.korvai`, or what the environment says. */
        fun ofUser() = ClusterHome(
            Path.of(System.getenv("KORVAI_HOME") ?: (System.getProperty("user.home") + "/.korvai")), System.getenv("KORVAI_SECRET")?.trim()?.ifEmpty { null },
        )
    }
}

/** The options of `korvai run` and of built jars that make the program a node of a cluster. */
class ClusterOptions {
    private var node: String? = null
    private var cluster: String? = null
    private var listen: String? = null
    private val join = ArrayList<String>()
    private var discover: Discovery? = null

    /** Whether [name] is one of these options, and if so takes its [value]. */
    fun take(name: String, value: String?): Boolean {
        if (name !in NAMES) return false
        if (value == null) throw Panic("$name needs a value", null)
        when (name) {
            "--node" -> node = value
            "--cluster" -> cluster = value
            "--listen" -> listen = value
            "--join" -> {
                lookUpAgain()
                join += value
            }
            "--discover" -> {
                lookUpAgain()
                val m = Regex("dns:([^:]+)(?::(\\d{1,5}))?").matchEntire(value) ?: throw Panic("--discover takes dns:<name> or dns:<name>:<port>, not '$value'", null)
                val port = m.groupValues[2].ifEmpty { "$DEFAULT_PORT" }.toInt()
                if (port !in 1..0xffff) throw Panic("'$value' has an impossible port", null)
                discover = Discovery(m.groupValues[1], port)
            }
        }
        return true
    }

    private fun lookUpAgain() {
        // Java would remember for longer than a node may live. It reads this before the first lookup only.
        java.security.Security.setProperty("networkaddress.cache.ttl", "1")
        java.security.Security.setProperty("networkaddress.cache.negative.ttl", "1")
    }

    /** A host that cannot be found yet may be one that is still starting, and that is another machine. */
    private fun isElsewhere(host: String) = try {
        !java.net.InetAddress.getByName(host).isLoopbackAddress
    } catch (_: java.net.UnknownHostException) {
        true
    }

    /** Null if the program is not to run in a cluster. Its nodes are those of the same [program] unless told otherwise. */
    fun config(program: String, home: ClusterHome = ClusterHome.ofUser()): ClusterConfig? {
        val name = node ?: if (cluster == null && listen == null && join.isEmpty() && discover == null) return null else throw Panic("a cluster needs a name for this node: --node <name>", null)
        val members = join.map { address(it, DEFAULT_PORT) }
        // Members on other machines have to be able to call back.
        val everywhere = members.any { isElsewhere(it.host) }
        return ClusterConfig(
            checked(name, "node"), checked(cluster ?: program.map { if (it.isLetterOrDigit() || it in "_.-") it else '_' }.joinToString("").trimStart('.').ifEmpty { "korvai" }, "cluster"),
            listen?.let { address(it, discover?.port ?: DEFAULT_PORT) }
                // Nodes that are found by name alone are all expected at the same port.
                ?: discover?.let { Address("0.0.0.0", it.port) }
                ?: Address(if (everywhere) "0.0.0.0" else "127.0.0.1", 0),
            members, home, discover,
        )
    }

    /** The addresses of the nodes to ask, or null if no option says where they are, and the cluster to ask about. */
    fun places(): Pair<List<Address>?, String?> {
        val at = (join.map { address(it, DEFAULT_PORT) } + discover?.find().orEmpty()).distinct()
        return at.takeIf { join.isNotEmpty() || discover != null } to cluster
    }

    private fun checked(name: String, what: String) =
        name.takeIf { NAME.matches(it) } ?: throw Panic("'$name' cannot name a $what: use up to 64 letters, digits, '-', '_' and '.'", null)

    companion object {
        private val NAMES = setOf("--node", "--cluster", "--listen", "--join", "--discover")
        private val NAME = Regex("[\\p{L}\\p{Nd}_-][\\p{L}\\p{Nd}_.-]{0,63}")
        const val DEFAULT_PORT = 7410

        /** Reads `host`, `host:port` or `[v6 address]:port`. */
        fun address(s: String, defaultPort: Int): Address {
            val m = Regex("(?:\\[([^\\]]+)]|([^:]+))(?::(\\d{1,5}))?").matchEntire(s) ?: throw Panic("'$s' is not an address: use host:port", null)
            val port = m.groupValues[3].ifEmpty { "$defaultPort" }.toInt()
            if (port > 0xffff) throw Panic("'$s' has an impossible port", null)
            return Address(m.groupValues[1].ifEmpty { m.groupValues[2] }, port)
        }
    }
}

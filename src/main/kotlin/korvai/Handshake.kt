package korvai

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.nio.file.Path
import java.security.MessageDigest

/**
 * The connection is of no use. [report] says whether somebody should look into it. If this node's name is taken,
 * [nameTaken] is set, and [holder] too if it was the node with that name which said so.
 */
internal class Refused(
    message: String, val peer: NodeId? = null, val report: Boolean = false, val nameTaken: Boolean = false, val holder: Hello? = null,
) : RuntimeException(message)

internal fun otherSecret(file: Path) = Refused("it has a different cluster secret (see KORVAI_SECRET or $file)", report = true)

/** What the caller wants: to be a member of the cluster, or only to ask how it is doing. */
internal enum class Purpose { MEMBER, STATUS }

/** What each side says first. For [Purpose.STATUS] the rest means nothing. */
internal class Hello(val purpose: Purpose, val cluster: String, val id: NodeId, val settled: Boolean, val host: String, val port: Int) {
    fun toByteArray() = Output().run {
        fixed(PROTOCOL)
        byte(purpose.ordinal)
        string(cluster)
        string(id.name)
        fixed(id.uid)
        bool(settled)
        string(host)
        count(port)
        toByteArray()
    }

    companion object {
        private const val PROTOCOL = 0x4b4f5256_00000006 // "KORV", version 6

        fun read(bytes: ByteArray) = Input(bytes).run {
            if (fixed() != PROTOCOL) throw Refused("it runs an incompatible version of Korvai", report = true)
            val purpose = Purpose.entries.getOrNull(byte()) ?: throw Undecodable("an unknown purpose")
            Hello(purpose, string(), NodeId(string(), fixed()), bool(), string(), long().toInt()).also { if (it.port !in 0..0xffff) throw Undecodable("bad port") }
        }
    }
}

/** An encrypted connection whose two ends have shown each other that they know the secret. */
internal class Channel(tls: Tls, plain: Socket, client: Boolean, mine: Hello, secretFile: Path) {
    val socket = tls.wrap(plain, client)
    val input = DataInputStream(BufferedInputStream(socket.inputStream))
    val output = DataOutputStream(BufferedOutputStream(socket.outputStream))
    val theirs: Hello

    init {
        val hello = mine.toByteArray()
        write(hello)
        write(tls.proof(socket, client, hello))
        val answer = read()
        if (!MessageDigest.isEqual(read(), tls.proof(socket, !client, answer)))
            throw otherSecret(secretFile)
        theirs = Hello.read(answer)
    }

    fun write(b: ByteArray) {
        output.writeInt(b.size)
        output.write(b)
        output.flush()
    }

    fun read(max: Int = MAX_HELLO): ByteArray {
        val n = input.readInt()
        if (n !in 0..max) throw Refused("it does not speak like a node")
        return ByteArray(n).also(input::readFully)
    }

    private companion object {
        const val MAX_HELLO = 1_024
    }
}

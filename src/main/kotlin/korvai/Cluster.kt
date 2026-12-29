package korvai

import java.net.InetAddress
import java.net.UnknownHostException
import korvai.rt.Recipient

/** A name for actors that means the same on every node. [type] identifies the message type by its structure. */
data class ActorNameV(val name: String, val type: String)

/** [uid] tells a node from an earlier one that had the same name. */
data class NodeId(val name: String, val uid: Long) : Comparable<NodeId> {
    override fun compareTo(other: NodeId) = compareValuesBy(this, other, { it.name }, { it.uid })
}

/**
 * An actor on another node, or one on this node that has ended. [name] is only for people. If senders have
 * to wait for room there, a node may have [window] messages to it on the way or waiting; otherwise that is 0.
 */
class RemoteRef @JvmOverloads constructor(val node: NodeId, val id: Long, val name: String, val window: Long = 0) : Recipient {
    override val shown get() = "Ref(${node.name}/$name)"
    override val typeName get() = "Ref"
    override fun equals(other: Any?) = other is RemoteRef && node == other.node && id == other.id
    override fun hashCode() = 31 * node.hashCode() + id.hashCode()
}

/** A [body] that other nodes can start by its [name]. [type] identifies the types of its argument and messages, and [mailbox] is for the runtime. */
class EntryV @JvmOverloads constructor(val name: String, val type: String, val body: Any?, val mailbox: Any?, val pos: Pos? = null)

/** Why an actor was not started on another node, by the name of the constructor of `SpawnError`. */
enum class SpawnProblem(val ctor: String) { UNREACHABLE("Unreachable"), NO_ENTRY("NoEntry") }

data class Address(val host: String, val port: Int) {
    override fun toString() = if (':' in host) "[$host]:$port" else "$host:$port"
}

/** What a node was started with. */
class ClusterConfig(
    val node: String,
    /** Nodes only talk to those of the same cluster. */
    val cluster: String,
    /** Where to take connections; port 0 is any free one. */
    val listen: Address,
    /** Members to look for besides those on this machine. */
    val join: List<Address>,
    val home: ClusterHome,
    val discover: Discovery? = null,
)

/** Finds members by a [name] that stands for the addresses of all of them, as that of a headless service in Kubernetes. */
class Discovery(val name: String, val port: Int, private val resolve: (String) -> List<String> = ::lookUp) {
    /** None if there is no such name, which is so until the first node is up. */
    fun find(): List<Address> = resolve(name).map { Address(it, port) }

    private companion object {
        fun lookUp(name: String) = try {
            InetAddress.getAllByName(name).map { it.hostAddress }
        } catch (_: UnknownHostException) {
            emptyList()
        }
    }
}

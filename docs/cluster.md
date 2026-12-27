# Clustering as easy as on the BEAM

**Built: simulated clusters** (`Runtime.deterministic(seed).cluster(...)`, see `examples/leader.weft`) with names, groups,
remote `send` and `watch`, partitions and crashes. **Not built: real nodes**, so the commands below do not work yet.

The draft spec puts cluster membership out of scope for v1. This brings
membership, naming and remote spawn in, and leaves sharding and persistence out.

## What it should feel like

```bash
weft run app.weft --node a
```

```bash
weft run app.weft --node b
```

Two terminals on one machine, no configuration: the nodes find each other and form a cluster. Across machines
one flag changes, `--join a@10.0.0.5` or `--discover dns:weft.default.svc` for Kubernetes. The program does not
change, because `Runtime.cluster` handles the same `Actor` effect as `Runtime.live`.

| On the BEAM | In Weft |
| --- | --- |
| `iex --sname a --cookie c` | `--node a`, with a secret created on first use for local clusters |
| `Node.connect`, then a full mesh | `--join` one node; the rest are learned from it |
| `send(pid, msg)` works across nodes | `send(ref, msg)` works across nodes |
| `Process.monitor`, `:nodedown` | `watch`, with reason `NodeLost` |
| `:global.register_name` | `register(name, lost)` / `lookup(name)` |
| `:pg` process groups | `joinGroup(name)` / `members(name)` |
| `Node.spawn(node, fun)` | `spawnOn(node, ...)`, top-level functions only |
| `:observer`, remote shell | `weft cluster status` to start with |

## The API is an effect

```
effect Cluster {
  node(): Node
  nodes(): List[Node]
  lookup[M](name: ActorName[M]): Option[Ref[M]]
  members[M](group: ActorName[M]): List[Ref[M]]
  register[M](name: ActorName[M], lost: (Ref[M]) -> M): Boolean / {Actor[M]}
  joinGroup[M](group: ActorName[M]): Unit / {Actor[M]}
}

val counter: ActorName[CounterMsg] = actorName("counter")
```

An actor registers itself, not another one, because `lost` has to be a message of its own type: it is what the actor
receives if another claim to the name wins. `spawnOn(node, entry, args)` is still to be designed.

A function that can reach other machines says so in its row, and `--deny Cluster` will work once `--deny` exists.

## Where Weft can do better than the BEAM

- **Typed names.** `lookup(counter)` is a `Ref[CounterMsg]`, not an untyped pid. Nodes compare a fingerprint of the
  message type when a name is resolved, so a rolling deploy with an incompatible protocol fails with a clear error (now a panic)
  rather than a match failure in some actor.
- **Simulated clusters in tests.** `Runtime.deterministic(seed).cluster(["a", "b"])` runs every node in one process on
  the seeded scheduler, with random delays, and can partition links and crash nodes. A split brain becomes a seed to replay. This is the
  strongest reason to build clustering here at all.
- **Safer by default.** A BEAM cookie gives full remote code execution. Here a node can only be asked to start
  functions its own program declares as entries, and links between machines use TLS.

## Rules that must be explicit

- **Delivery** is at most once, in order between two actors while the connection lasts. A reconnect may lose messages.
- **`NodeLost` is a suspicion.** The node may be alive behind a partition, and its actors may still be running.
- **Names are eventually consistent.** After a partition two nodes may hold the same name; on healing one registration
  wins and the other actor gets a message. A guaranteed singleton needs consensus, which is out of scope.
- **Closures do not travel.** `spawnOn` takes a named entry and sendable arguments, because nodes may run different
  builds.
- **Supervision stays on one node.** A supervisor watches remote actors but does not restart them.

- **The older claim to a name wins**, then the node whose name sorts first. Real nodes have clocks that disagree, so
  there "older" will be approximate, but every node still picks the same winner.
- **Every node remembers losing claims too.** Otherwise a node that saw both sides of a partial partition would think
  the name free once the winner stopped, while the loser still held it.

## What the simulation leaves out

- Messages are passed as values, not encoded, so codecs are still untested.
- Failures are only those the program asks for: links do not break at random.
- A crashed node does not restart.
- All nodes share one clock.
- Handlers installed outside the cluster, and the variables the body captures, are shared by all nodes.

## Order of work

1. ~~Protocol fingerprints and the simulated cluster.~~ Done.
2. **Codecs** for sendable types, then the real transport: TCP, `--node`/`--join`, local discovery, TLS.
3. **Last:** `spawnOn`, DNS discovery and `weft cluster status`.

This does not depend on the bytecode compiler, so it can come before phase 4. `ClusterNode` holds the membership, naming
and watching logic and reaches other nodes only through `Transport`, so real nodes can reuse it.

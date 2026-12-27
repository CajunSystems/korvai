# Clustering as easy as on the BEAM

Proposal; nothing here is built. The draft spec puts cluster membership out of scope for v1. This brings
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
| `:global.register_name` | `register(name, ref)` / `lookup(name)` |
| `:pg` process groups | `joinGroup(name)` / `members(name)` |
| `Node.spawn(node, fun)` | `spawnOn(node, ...)`, top-level functions only |
| `:observer`, remote shell | `weft cluster status` to start with |

## The API is an effect

```
effect Cluster {
  nodes(): List[Node]
  register[M](name: ActorName[M], ref: Ref[M]): Unit / {Fail[NameTaken]}
  lookup[M](name: ActorName[M]): Option[Ref[M]]
  joinGroup[M](name: ActorName[M], ref: Ref[M]): Unit
  members[M](name: ActorName[M]): List[Ref[M]]
  spawnOn[M](node: Node, entry: Entry[M]): Ref[M] / {Fail[NodeLost]}
}

val Counter = ActorName[CounterMsg]("counter")
```

A function that can reach other machines says so in its row, and `--deny Cluster` works.

## Where Weft can do better than the BEAM

- **Typed names.** `lookup(Counter)` is a `Ref[CounterMsg]`, not an untyped pid. Nodes compare a fingerprint of the
  message type when a name is resolved, so a rolling deploy with an incompatible protocol fails with a clear error
  rather than a match failure in some actor.
- **Simulated clusters in tests.** `Runtime.deterministic(seed).cluster(nodes = 3)` runs every node in one process on
  the seeded scheduler and can drop, delay and partition links. A split brain becomes a seed to replay. This is the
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

## Order of work

1. **After phase 2:** derive codecs for sendable types, and protocol fingerprints. Both need the checker.
2. **With phase 3:** the simulated cluster, so membership and naming are developed against replayable partitions.
3. **Then the real transport:** TCP, `--node`/`--join`, local discovery, `watch` with `NodeLost`, names and groups.
4. **Last:** `spawnOn`, DNS discovery and `weft cluster status`.

This does not depend on the bytecode compiler, so it can come before phase 4. Phase 1 is compatible with it: programs
only use a `Ref` through `send` and `watch`, so a remote one can be a second kind of `Ref`.

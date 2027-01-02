# Clustering as easy as on the BEAM

A node is one running copy of a program, with a name. A cluster is several nodes that know each other, on one machine or on many. An actor
on one node can then send messages to an actor on another in the same way as to its own. The BEAM is the virtual machine of Erlang and Elixir, where this
has long been easy, and the model for what follows.

**Built:** real nodes (`korvai run --node a`, see `examples/cluster-chat.krv`) and simulated ones
(`Runtime.deterministic(seed).cluster(...)`, see `examples/leader.krv`), with names, groups, `send`, `ask` and
`watch` between nodes, `spawnOn` to start actors on others, discovery by DNS, and `korvai cluster status`.

The draft spec puts cluster membership out of scope for v1. This brings
membership, naming and remote spawn in, and leaves sharding and persistence out.

## Running nodes

```bash
korvai run --node a app.krv
```

```bash
korvai run --node b app.krv
```

Two terminals on one machine, no configuration: the nodes find each other and form a cluster. A jar made with
`korvai build` takes the same options. The program does not change; its `main` may perform `Cluster`, and stops with an
error that says so if it is started without `--node`.

Across machines, one node has to be reachable at a known address, and all need the same secret:

```bash
KORVAI_SECRET=... korvai run --node a --listen 0.0.0.0 app.krv
```

```bash
KORVAI_SECRET=... korvai run --node b --join 10.0.0.5 app.krv
```

| Option | Meaning |
| --- | --- |
| `--node <name>` | What this node is called. A second node of that name is refused. |
| `--join <host[:port]>` | A member to find the cluster by; the rest are learned from it. Can be given several times. It is called again and again, so the order in which nodes start does not matter, and its name need not resolve yet. |
| `--discover dns:<name[:port]>` | Find members at all the addresses that a DNS name stands for, on port 7410 if none is given. The node then listens on that port too, on all its addresses, unless `--listen` says otherwise. |
| `--listen <host[:port]>` | Where to take connections, on port 7410 if none is given. Without this option it is a free port, on this machine only unless a `--join` names another machine. |
| `--cluster <name>` | Which cluster to be in. By default it is the name of the program's file, so different programs do not mix. |

`KORVAI_SECRET` has to be at least 32 characters, such as from `openssl rand -hex 32`. Without it the secret is
`~/.korvai/secret`, made on first use and readable only by its owner. `KORVAI_HOME` replaces `~/.korvai`.

| On the BEAM | In Korvai |
| --- | --- |
| `iex --sname a --cookie c` | `--node a`, with a secret made on first use |
| `Node.connect`, then a full mesh | `--join` one node; the rest are learned from it |
| `send(pid, msg)` works across nodes | `send(ref, msg)` works across nodes |
| `Process.monitor`, `:nodedown` | `watch`, with reason `NodeLost` |
| `:global.register_name` | `register(name, lost)` / `lookup(name)` |
| `:pg` process groups | `joinGroup(name)` / `members(name)` |
| `Node.spawn(node, fun)` | `spawnOn(node, entry, arg)`, for what the program declares as an entry |
| `:observer`, remote shell | `korvai cluster status` |

### In Kubernetes

A headless service (`clusterIP: None`) has a DNS name that stands for the addresses of all its pods, and `--discover` looks there. With `publishNotReadyAddresses: true` pods that are still
starting find each other. This is all of it, for a jar made with `korvai build` in an image called `app:1`:

```yaml
apiVersion: v1
kind: Service
metadata: {name: app}
spec:
  clusterIP: None
  publishNotReadyAddresses: true
  selector: {app: app}
---
apiVersion: apps/v1
kind: Deployment
metadata: {name: app}
spec:
  replicas: 3
  selector: {matchLabels: {app: app}}
  template:
    metadata: {labels: {app: app}}
    spec:
      containers:
        - name: app
          image: app:1
          command: [java, -jar, app.jar, --node, $(POD_NAME), --discover, "dns:app.default.svc.cluster.local"]
          env:
            - name: POD_NAME
              valueFrom: {fieldRef: {fieldPath: metadata.name}}
            - name: KORVAI_SECRET
              valueFrom: {secretKeyRef: {name: app-cluster, key: secret}}
          # A rolling deploy waits for a new pod to listen before it ends an old one.
          readinessProbe:
            tcpSocket: {port: 7410}
            periodSeconds: 1
```

```dockerfile
FROM eclipse-temurin:25-jre
COPY app.jar app.jar
```

All pods need the same secret:

```bash
kubectl create secret generic app-cluster --from-literal=secret=$(openssl rand -hex 32)
```

An executable made with `korvai build --native` takes the same options, with its own name in place of `java -jar app.jar`. Arguments of the program come after them.

The name is looked up every five seconds, and every second while a node is alone. Pods that start together may each be alone for a moment, so two actors can register one name before they
meet; see [the rules below](#rules-that-must-be-explicit).

Each change to Korvai is tried with just this description in a real cluster, [`kubernetes/test.py`](https://github.com/CajunSystems/korvai/blob/main/kubernetes/test.py):

| What happens to a pod | What the others do |
| --- | --- |
| It is deleted | It can tell them what it has to, and they notice at once |
| Its process is killed | They notice at once, as its connections end |
| It is cut off from the network, or its machine stands still | They give it up after 5 to 6 seconds, and it is back soon after that ends |
| A rolling deploy replaces it | The cluster stays one, and what the old pod led moves to another one |
| In a `StatefulSet`, a new one comes with its name | They take it as a new node: an old `Ref` does not reach it |

A pod that is asked to end runs its `finally` blocks, which can still send messages to the others, and then says goodbye. [`waitForStop()`](https://github.com/CajunSystems/korvai/blob/main/docs/semantics.md#when-the-program-is-asked-to-end) lets it finish its work before that. All of it takes less than the 30 seconds after which Kubernetes kills a pod.

### Looking at a cluster

```bash
korvai cluster status
```

```
cluster cluster-chat: 3 nodes
  NODE   ADDRESS        UP      ACTORS  WAITING  FAILURES  RESTARTS  CONNECTED TO
  pod-1  10.9.0.1:7410  2m 5s   2       0        0         0         pod-2, pod-3
  pod-2  10.9.0.2:7410  2m 2s   2       14       0         0         pod-1, pod-3
  pod-3  10.9.0.3:7410  2m 2s   2       0        1         1         pod-1, pod-2
fullest mailboxes
  pod-2: chat 14
groups
  room: pod-1, pod-2, pod-3
```

It asks the nodes on this machine, then those they are connected to, and does not join. `--join` and `--discover` say where
to ask instead, and `--cluster` picks one cluster. It needs the same secret as the nodes. Where there is only a jar, use
`java -jar app.jar cluster status`, for example through `kubectl exec`.

`WAITING` is how many messages are in the mailboxes of the node, and the next two count since its start: see [Metrics](https://github.com/CajunSystems/korvai/blob/main/docs/metrics.md). They are
`?` for a node that runs Korvai 0.5. A `korvai` of 0.5 can also ask a newer node, and does not show them.

The exit code is 0 if all is well, and 1 if no node was found, one does not answer, two are not connected, or a name is held
twice. A node that the others have given up is not shown, since nobody remembers it: compare the number of nodes with what
you expect.

`--json` prints the same for programs, such as a health check, on one line:

```json
{
  "ok": true,
  "unreachable": [],
  "clusters": [{
    "name": "cluster-chat",
    "nodes": [{"name": "pod-1", "address": "10.9.0.1:7410", "upMillis": 125310, "actors": 2, "waiting": 0, "failures": 0, "restarts": 0, "fullest": [], "connectedTo": ["pod-2"]}, ...],
    "names": [],
    "groups": [{"name": "room", "node": "pod-1", "actors": 1}, ...],
    "problems": [],
    "notes": []
  }]
}
```

- `ok` says the same as the exit code.
- `unreachable` has the `address` of each node that was asked and did not answer, and the `problem`.
- `names` has the `name`, `actor` and `node` of each name that is held.
- `fullest` has the `actor` and how many messages are `waiting` for it, for up to ten.
- `address`, `upMillis`, `actors`, the four after that and `connectedTo` are `null` if they are not known, for a node that only others speak of.

## The API is an effect

```korvai part
effect Cluster {
  node(): Node
  nodes(): List[Node]
  lookup[M](name: ActorName[M]): Lookup[M]              // Found(ref), NotFound or OtherType(node)
  members[M](group: ActorName[M]): List[Ref[M]]
  register[M](name: ActorName[M], lost: (Ref[M]) -> M): Boolean / {Actor[M]}
  joinGroup[M](group: ActorName[M]): Unit / {Actor[M]}
  spawnOn[A, M](node: Node, entry: Entry[A, M], arg: A): Ref[M] / {Fail[SpawnError]}
}

val counter: ActorName[CounterMsg] = actorName("counter")
```

An actor registers itself, not another one, because `lost` has to be a message of its own type: it is what the actor
receives if another claim to the name wins.

A function that can reach other machines says so in its row, and `korvai check --deny Cluster` rejects a program that has one.

## Starting actors on other nodes

```korvai part
val worker: Entry[Job, WorkerMsg] = entry { job -> work(job) }

val w = spawnOn(Node("b"), worker, Job(1, 100))   // a Ref[WorkerMsg]
send(w, Pause)
```

- **An entry is the value of a top-level val.** Every node with the same program has it, so only its name and the argument
  travel. It can use the effects that `main` has handlers for, but not handlers of the spawner, which are on another node.
  Several arguments go into a record or a tuple.
- **`spawnOn` waits for the other node's answer**, so what it gives is an actor that has started.
  It fails with `Unreachable` if the node is not there or is lost while waiting, in which case the actor may have started, and
  with `NoEntry` if the node runs a version of the program without the entry or with other types for it.
- **The actor belongs to its node.** It outlives its spawner, and is stopped when `main` returns over there. To know how it
  ends, `watch` it; a failure that nobody watches is printed by the node it was on.
- In a simulated cluster entries use the handlers around the call of `cluster`, so a test can handle `Console`, for example.

`examples/cluster-work.krv` shares work between nodes, and repeats what a lost node had been given.

## Where Korvai can do better than the BEAM

- **Typed names.** `lookup(counter)` finds a `Ref[CounterMsg]`, not an untyped pid. Nodes compare a fingerprint of the
  message type when a name is resolved, so during a rolling deploy with an incompatible protocol the program gets
  `OtherType(node)`, and can wait or go without, where on the BEAM some actor would fail to match a message.
  `register` gives `false` for such a name, as for any that is taken.
- **Simulated clusters in tests.** `Runtime.deterministic(seed).cluster(["a", "b"])` runs every node in one process on
  the seeded scheduler, with random delays, and can partition links, freeze nodes, crash them and start them again. A split brain becomes a seed to replay. This is the
  strongest reason to build clustering here at all.
- **Safer by default.** A BEAM cookie gives full remote code execution. Here nodes only exchange messages, names and
  watches, and requests to start what the program declares as an entry. All links use TLS 1.3.

## Rules that must be explicit

- **Delivery** is at most once, in order between two actors while the connection lasts. A reconnect may lose messages.
  One message can have up to 16 MB, also in a simulated cluster. `send` of a larger one is a panic: send it in parts, or send where to
  find it.
- **A slow actor holds up its senders only.** If its mailbox is `Bounded(n)`, `send` waits on every node. For
  that, a node may have `n` messages to the actor under way, at most 256, and hears when they get into the mailbox. So the actor's node
  can hold that many more for each other node. The drop policies apply where the actor is, and nobody is told.
- **A slow connection holds up its senders too.** With more than 1 MB queued for a node, `send` waits until
  half of it is gone. TCP finds out how fast the network is. An *unbounded* mailbox is
  not protected by either: if its actor is slower than the network, it grows as it would on one node.
- **What nodes say among themselves does not wait**: names, groups, watches and the messages of `finally` blocks. If 64 MB of
  it are queued, the connection is given up.
- **`NodeLost` is a suspicion.** The node may be alive behind a partition, a network that is cut between the two, and its actors may still be running.
- **Names are eventually consistent.** After a partition two nodes may hold the same name; on healing one registration
  wins and the other actor gets a message. A guaranteed singleton needs consensus, which is out of scope.
- **Closures do not travel.** `spawnOn` takes an entry and a sendable argument, because nodes may run different
  builds.
- **Supervision stays on one node.** A supervisor watches remote actors but does not restart them.

- **The older claim to a name wins**, then the node whose name sorts first. Real nodes have clocks that disagree, so
  there "older" will be approximate, but every node still picks the same winner. A node whose clock is behind can take a name from one that has held it for longer.
- **Every node remembers losing claims too.** Otherwise a node that saw both sides of a partial partition would think
  the name free once the winner stopped, while the loser still held it.

## How real nodes work

- **One connection for every two nodes.** Both may call each other at once; the node whose name sorts first decides
  which connection stays. A node tells each member about the others, which is how the mesh becomes complete.
- **The secret is proven, not sent.** Each node makes up a certificate when it starts, and nobody checks it. Instead,
  both sides show a keyed hash of what they say about themselves, bound to that TLS session, so someone in the middle
  cannot pass a proof on. Whoever has the secret can send any message to any actor, so guard it like a password.
- **Finding nodes on one machine.** Each writes its address to a file in `~/.korvai/clusters/<cluster>/`. If a node was
  killed, whoever comes next and finds nobody there removes the file.
- **Losing nodes.** A node says goodbye when it exits, and its process ending breaks the connection, so others know at
  once. If the machine or the network fails, a node is lost after five seconds without a sign of life.
- **Different builds.** Values name their constructors and carry a fingerprint of the type. A message that uses a type
  that is declared differently or missing on the other side is dropped there, with a line on standard error.
- **Refs outlive nodes safely.** A `Ref` holds the id that its node got when it started, so it never reaches an actor of
  a later node with the same name.

## Storms

From 0.6 on. With `partition`, `heal` and `crash` a test has the faults that somebody thought of. In a storm the run makes them up from its seed:

```korvai part
property "one leader once the storm is over" {
  forAllSeeds(300) { seed -> {
    val views = Runtime.deterministic(seed).cluster(["a", "b", "c"], storm = 60.seconds) { me -> {
      spawn("candidate") { candidate() }
      Clock.sleep(100.seconds)
      whoLeads()
    } }
    val agreed = views.filter { v -> Some(v) == views.first && v != Some(None) }
    assert(agreed.size == 3, "no agreement: ${views}")
  } }
}
```

For that long, links break and heal, nodes crash and start again or stand still for a while, and the clocks of the nodes are up to a minute ahead or behind. Then every link is whole and every node runs.
So such a test says what has to be true once things have settled, and gives them some time for it: the others take a new node only after up to 6 seconds.

A failure is made as simple as it gets, so its report has only the faults that it takes. Here somebody looks up the leader once and keeps its address:

```text
seed 1 failed: no answer: [Some(None), Some(Some(Node("b"))), Some(Some(Node("b")))]
what went wrong in the cluster:
   9s  a-b breaks
  27s  a crashes
  54s  a starts again
```

Three more operations of `Network` are for a case of your own: `restart(Node("a"))`, `freeze(Node("a"), 10.seconds)` and `shiftClock(Node("b"), 2.minutes)`. So is `stop(Node("a"))`, which no storm does by itself: it asks the node to end, as Kubernetes does with a pod that it replaces. The rules are the same in a storm:

- **A node that starts again is a new one with the old name.** Its body runs from the top, and nothing that it had in memory is left. Its clock stays as wrong as it was. What `cluster` gives for it is the result of its last run.
- **An old `Ref` never reaches it.** Whoever watched the old one gets `NodeLost`.
- **Its name is free once the others have given up the old one**, and a link that is cut stays so until it is healed.
- **A node that is stopped ends in [the same steps](https://github.com/CajunSystems/korvai/blob/main/docs/semantics.md#when-the-program-is-asked-to-end) as a real one,** and `stop` does not wait for that. The others hear of it at once, and after all that it has sent. If it did not return in time, `cluster` gives `None` for it. A `restart` after `stop` waits until the old node is gone, so the two of them play through a rolling deploy.
- **A node that freezes goes on as if nothing had been.** Real ones do that when their virtual machine is paused, or in a long garbage collection. Nothing on it runs meanwhile, and then all that was due is due at once.
- **After 5 to 6 seconds the others give a frozen node up, and it does not know.** When it goes on it may still believe that it leads, next to the one that has taken over. First it gets what was sent before it was given up, then it learns that the connection is gone. What it sends until then is lost. Names settle as after a [partition](#rules-that-must-be-explicit): the older claim wins.
- **A clock that is wrong changes what `now` gives and how old a claim to a name is.** `sleep`, time limits and supervisors do not go by it.
- **No node is done before the storm is**, as it may have to start again.

## What the simulation leaves out

- Nodes run the same code for names, watching and encoding as real ones, but not the connections and the handshake.
- A link is there or not. It does not get slow.
- A node stands still as a whole, or not at all.
- After a crash the others need 5 to 6 seconds to notice, as if the whole machine had failed. In a [storm](#storms) some notice at once, as they do if only the program has ended.
- Handlers installed outside the cluster, and the variables the body captures, are shared by all nodes.

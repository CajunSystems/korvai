# Durable workflows and the libraries around them: a design

**A proposal. Nothing here is built.** The question was whether something like Diagrid Catalyst (durable workflows, pub/sub,
state and service calls as one platform) can be made with Korvai, and where the language should end. "Tried" marks what a
throwaway prototype of about 300 lines showed on the deterministic runtime while this was written.

## In short

- **Korvai gets only what a library cannot do**, or what makes a guarantee checkable. That is one new feature, typed codecs,
  and three that the [roadmap](roadmap.md) has already.
- **Everything named after a product feature is a library**: workflows, topics, state. The platform is a program that uses them.
- **A workflow has the row `{Flow, Fail[StepFailed]}` and nothing else.** So the checker rejects a clock, a random number or a Java call in one,
  which are what breaks replay in other systems.
- **Steps run at least once.** Each has a key that stays the same when it is repeated.
- **The database decides who runs a workflow**, not the cluster. Consensus and durable mailboxes stay out of Korvai.
- `korvai-flow` can start today, in memory. It is durable once Java interop and the manifest exist (v0.5).

## Layers

```
programs     your workflows and services
platform     korvai-server     HTTP API, dashboard, tenants
libraries    korvai-flow   korvai-state   korvai-outbox   korvai-topics
adapters     korvai-postgres   korvai-http
language     effects, actors, clusters, deterministic runs
```

1. **Dependencies point down only.**
2. **Libraries declare effects, adapters handle them, and `main` puts them together.** `korvai-flow` declares `Journal`, and
   `korvai-postgres` has a handler for it.
3. **Only adapters have `Java` in their rows.** `korvai check --deny Java` on a program that uses only the libraries shows it.
4. **Every effect that an adapter handles comes with a handler in memory and one set of tests that both pass.** Otherwise a
   deterministic run says nothing about the real thing.

## What Korvai itself needs

| Feature | Why it is not a library | Where |
| --- | --- | --- |
| `codec[A]()` | See below | New |
| Java interop and `Bytes` | There is no way to a file, a socket or a database | v0.5, [`java.md`](java.md) |
| The manifest | An import finds only files next to the program | v0.5 |
| Metrics | A library cannot see mailboxes or restarts | v0.6 |

**Codecs.** A journal keeps the results of many types in one place. Tried: a journal of `Any` is rejected, since an `Any` cannot become
an `A` again. What works today is a codec written by hand for each type:

```korvai
pub record Codec[A](write: (A) -> String, read: (String) -> A)
```

`codec[A]()` would write that. The parts exist: `Codec.kt` turns values into bytes for other nodes, and `actorName[M]` is
given the structure of `M` when it is compiled. What is new is a format that outlives a version of the program:

- **Data that a changed type can no longer read** has to be a failure and not a panic. `read` then has `Fail[CodecError]`.
- **It has to say what may change.** To start with: a field with a default may be added, and so may a constructor. Everything else needs a new version.
- **Refs, functions and Java objects have no codec.** That is an error when it is checked, as for messages.

## `korvai-flow`

### What it looks like

```korvai
val charge: Step[String, Int] = Step("charge", text, number)      // who pays, and the number of the payment
val refund: Step[Int, Int] = Step("refund", number, number)
val ship: Step[String, String] = Step("ship", text, text)
val approved: Signal[String] = Signal("approved", text)

fun order(who: String): String / {Flow, Fail[StepFailed]} = undoing {
  val payment = call(charge, who)
  onFailure { call(refund, payment); () }
  sleepFor(1440.minutes)
  val by = await(approved)
  "${call(ship, who)}, approved by ${by}"
}
```

`text` and `number` are codecs. A workflow only names its steps. What they do is bound where the worker starts, with the effects of the real world:

```korvai
val steps = [
  bind(charge) { key, who -> doCharge(key, who) },
  bind(refund) { key, payment -> doRefund(key, payment) },
  bind(ship) { key, who -> if who == "nowhere" { fail(Reject("no address")) } else { doShip(key, who) } }
]
```

**Why not `step("charge") { doCharge(who) }`, with the function in place?** Then its effects are in the row of the workflow, and a clock called next to the
step looks the same as one called in it. With names the row stays closed. Names and requests can also go
to another node, and functions cannot.

Code that uses an effect of its own, such as `Shipping`, can run in a workflow too: a handler turns each operation into a `call`.
Tried: the checker accepts it.

### Operations

| | Gives |
| --- | --- |
| `call(step, request)` | The result. Fails with `StepFailed` if the step rejected the request |
| `attempt(step, request)` | `Did(result)` or `Refused(message)`, and does not fail |
| `sleepFor(d)` | Goes on after that time, even if no worker ran in between |
| `await(signal)` | The next value sent to this workflow under that name. The first `await` gets the first one, and so on |
| `undoing { ... onFailure { ... } }` | If the body fails, runs what `onFailure` was given, last one first, and fails with the same error |

`call` is a function around `attempt`, and has to be. Tried: if the clause of the handler fails, that is a failure of the whole
`handle`, and a `recover` in the workflow does not see it.

### How it runs

A worker claims an instance, runs its function from the start, and answers each operation from the journal as long as there is something at
that position. After that it does the work, writes the result, and goes on.

- **A position is a number**: 0 for the first operation, then 1. The key of a step is `<instance>/<position>`, such as `order-17/0`.
- **The journal says which step was at each position.** If the program asks for another one, the instance stops
  with `Mismatch(position)` for a person to look at. It does not guess.
- **A workflow that waits is parked**: the worker does not resume it and forgets it. It takes no memory until its time or its signal has come.
- **A step ends in one of three ways.** A result and `Reject(message)` are written down. `Retry(message)` is not: the worker waits and tries again.

### The journal

```korvai
pub type Event =
  | Done(step: String, result: String)
  | Rejected(step: String, message: String)
  | Asleep(until: Duration)
  | Got(signal: String, value: String)
pub type Wake = Now | At(time: Duration) | On(signal: String, count: Int)
pub record Claim(id: String, token: Int, input: String, past: Map[Int, Event])

pub effect Journal {
  claim(lease: Duration): Option[Claim]
  append(c: Claim, at: Int, e: Event): Boolean
  inbox(id: String, signal: String): List[String]
  park(c: Claim, wake: Wake): Unit
  finish(c: Claim, result: String): Unit
}
```

A handler for it has to keep these rules, and the shared tests check them:

1. **Each claim has a higher token** than the last one of that instance.
2. **`append`, `park` and `finish` do nothing if the token is not the newest.** `append` then gives `false`, and the worker drops the instance.
3. **An event is never replaced.**
4. **Whether a parked instance is ready is decided in the store**, from its `Wake` and its inbox. A signal that arrives just before `park` is then not missed.
5. **Leases go by the clock of the store**, not by those of the workers.

With Postgres that is a table of instances, one of events with the key `(instance, position)`, and one of signals. `claim` is an `UPDATE` that raises the
token, on a row found with `FOR UPDATE SKIP LOCKED`. This part was not tried.

## What is guaranteed

| | |
| --- | --- |
| **A step** | Runs at least once. Its recorded result never changes |
| **A step that crashes before its result is written** | Runs again with the same key. What it calls has to ignore a key that it has seen |
| **Two workers** | Can run the same step at the same time if a lease ran out. Only one result is recorded |
| **Signals** | Kept in the order in which the store got them. A sender that repeats one after an error can leave two, unless it gives them an id |
| **A timer** | Never early by the clock of the store. How late depends on how often workers look |
| **Undoing** | Goes on after a crash, as it consists of steps. If an undo is rejected, the instance fails and a person has to look |

**Exactly once is not promised**, because no library can: a payment service may have taken the money when the answer is lost.

## What the prototype found

Two customers, two workers of which one is cancelled at a random time and replaced, steps of up to 8 seconds under a lease of 5, a step
that is busy now and then, a day of sleep, and an approval. 5,000 seeds pass, in 12 seconds.

| Broken on purpose | |
| --- | --- |
| The key contains the token of the claim | Found at seed 4: a customer was charged twice |
| `append` ignores the token | Found at seed 2, but **only after "an event is never replaced" was checked**. The results alone looked right |

It also found three things that the design now takes in:

- **`finally` runs when a workflow is parked**, since a handler that does not resume cancels the body. A refund in one would be made because somebody has
  not approved yet. So undoing has an operation of its own, and after parking the handler ignores operations: they are neither run nor written.
- **It also runs when a worker is cancelled in the middle of a step.** The first version then ran the refund in it for real and
  wrote it into the journal at the wrong position. The cure: until a step has been answered, the instance counts as over. The seeds pass with that.
- **A `var` from outside can be changed in a workflow**, and is then changed again by each replay. Its row does not show that. This is
  a hole in "the checker rejects it", see the open questions.

## The other libraries

| Library | Has | Does not have |
| --- | --- | --- |
| **korvai-state** | `State` by key, with a version check on writing, and leases | Queries, an ORM |
| **korvai-outbox** | Writes state and the messages about it in one transaction, and sends them until they are confirmed | Exactly once |
| **korvai-topics** | Durable topics, subscriptions with a position, and a place for messages that keep failing | Partitions, throughput like Kafka's |
| **korvai-postgres** | Handlers for the effects of the libraries above, and the schema | Anything that knows what a workflow is |
| **korvai-http** | A client, and a server that gives requests to fibers | Routing by annotations, templates |
| **korvai-server** | A program: HTTP API to start, signal and inspect workflows, a dashboard, tenants | Anything that a library needs |

- **Actors stay in memory.** What has to survive goes into a workflow or into `State`. An actor can own a piece of state while it runs, with a lease.
- **Clusters are not needed.** Workers that share a database need not know each other. A cluster can make things quicker: a
  message to a group can wake workers, instead of having them look every second. If it is lost, they look a little later.
- **A server needs a small adapter in Java**, because [`java.md`](java.md) leaves out callbacks.
- **Other languages** come in through the HTTP API of the server, not through a protocol of `korvai-flow`.

## Changing a workflow that is running

An instance keeps the version it was started with, and a worker says which versions it has. It does not claim others.
Old code stays in the program until its last instance has ended. That is simple and takes some discipline, and workflows
that run for a year make it unpleasant. A way to change one in place can come once somebody needs it.

## Not in the first version

- **Steps in parallel.** Positions have to stay the same whichever step ends first. `callAll(step, requests)` is the likely start: it gives out the positions before it runs anything.
- **Renewing leases** during a long step. Until then the lease has to be longer than the longest step, or work is repeated.
- **Workflows that start others**, and **histories without end**: a workflow that runs for ever has to be able to start over with a new input.

## Open questions

| | Leaning towards |
| --- | --- |
| Can the checker reject a captured `var`? `Sharing.kt` finds those that get to another fiber, which is close | A rule in the guide first, and a test helper that replays a workflow after every event and compares |
| Is `StepFailed` with a text enough, or should a step have an error type? | A text. An error that the program acts on belongs in the result |
| JSON or bytes in the journal? | JSON: people will read it when something is stuck |
| One repository or many? | Folders here until the manifest exists, then one each |

## In which steps

Each is a PR of its own, and useful without the next:

1. **`korvai-flow` in memory**, with codecs by hand, the shared tests for `Journal`, and the order above as an example
2. **`codec[A]()`** in Korvai, shaped by what step 1 needed
3. Java interop and the manifest, as planned for v0.5
4. **`korvai-postgres`** with `Journal`, tested by killing real processes. From here on workflows are durable
5. `callAll`, renewing leases, `korvai-state`
6. `korvai-http`, `korvai-outbox`, `korvai-topics`
7. `korvai-server`

**Stop after step 1 if** writing workflows without `Clock` and `Random` turns out to be a nuisance, or if the tests need too much knowledge of how replay works. Those two are what
this has over existing systems.

## What this changes in the roadmap

| Item | Change |
| --- | --- |
| New: `codec[A]()` | After v0.4, before `korvai-postgres` |
| v0.5, Java interop | JDBC is its first real user, and shows whether the design is enough |
| v0.5, the manifest | Has to work for several packages in one repository |
| "Not planned": consensus, durable mailboxes, sharding | Stays. This is how "stronger guarantees come from outside" can look |

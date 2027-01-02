# Roadmap

What comes next, in this order. Revised on 2 January 2027. Sizes are S, M, L and XL. Only the next item is settled: after each one comes a look at this list.

**Direction:** a JVM language for concurrent and fault-tolerant programs, not a general replacement for Java or Kotlin.
When two items compete, the one that makes a guarantee clearer or easier to test goes first.

| | Goal | Done when |
| --- | --- | --- |
| Done | [The first release](#done-the-first-release) | Korvai can be installed without building it |
| **Next** | [Clusters in production](#next-clusters-in-production) | The guarantees in [`cluster.md`](cluster.md) hold in a real Kubernetes cluster and in a harsher simulation |
| Beside them | [Finding what nobody thought of](#finding-what-nobody-thought-of) | Random tests reach actors, supervision and the scheduler's own threads |
| Later | [Rules that the compiler proves](#rules-that-the-compiler-proves) | What a program has checked already need not be checked again |

## What is there

[`done.md`](done.md) has each finished item and the reasons for it.

| | |
| --- | --- |
| **The language** | Effects in types, [`Mutation`](mutation.md) among them, [handlers](handlers.md) with several `with` parts, [several errors in one row](failures.md), patterns for lists, `copy`, and [rules on records](rules.md) with [errors of their own](invalid.md) |
| **Concurrency** | Scopes, fibers, `race`, `timeout`, `par` with a limit, actors and supervision, on [a scheduler of our own](architecture.md). Long computations hold up nobody |
| **Tests** | Deterministic runs by a seed, generated inputs, shrinking, `replay`, and simulated clusters with faults |
| **The world around it** | [Files](files.md), [JSON](json.md), [an HTTP client and server](http.md), [dates](formats.md), arguments and environment variables. Each with a handler for tests |
| **The JVM** | [Java from Korvai, and Korvai from Java](java.md), small jars, [native executables](compiler.md#native-executables) |
| **Projects** | [`korvai.toml`](projects.md): libraries from git and jars from Maven, the same on every machine, and [what can break with a new version](versions.md) |
| **Tools** | `check` with a `fix` for errors, `why`, `fmt`, `--deny`, and `agents`, which puts the guide for AI agents into a project |

## Done: the first release

| | Item | Size | Notes |
| --- | --- | --- | --- |
| 1 | What the [nightly run](done.md#random-programs-every-night) has found | S | Done. A `timeout` forgot one further out if a `finally` block failed |
| 2 | A release on GitHub for each tag such as `v0.5.0` | M | Done. A workflow runs all tests, builds an archive for every system with a JDK and native executables for Linux and macOS, and tries each on a fresh machine. The notes are from [`versions.md`](versions.md#changes). See [how to make one](releasing.md) |
| 3 | An easy way to install it | S | Done. One command, which gets the right file. "Get started" begins with it |
| 4 | [Release 0.5.0](https://github.com/CajunSystems/korvai/releases/tag/v0.5.0) | S | Done |

## Next: clusters in production

| | Item | Size | Notes |
| --- | --- | --- | --- |
| 1 | Simulate clocks that disagree, links that break by themselves, and crashed nodes that come back | L | Done. [Storms](cluster.md#storms). They found no mistake in clusters, but a supervisor went by the clock: if that was set back an hour, a child with a `Backoff` stayed down for as long |
| 2 | Simulate a node that stops for a while and goes on without knowing that it was given up | M | Done. `freeze(node, time)`, and in [storms](cluster.md#storms) by itself. Compared with real processes that were stopped and went on |
| 3 | Test in a real Kubernetes cluster, in CI | M | Done. [`kubernetes/test.py`](../kubernetes/test.py) runs the pods that [the page describes](cluster.md#in-kubernetes), and deletes, kills, cuts off, stops and replaces them. It found no mistake |
| 4 | `finally` blocks run when the program is asked to end, and `waitForStop()` to finish its work first | M | Done. [In four steps](semantics.md#when-the-program-is-asked-to-end), each with a limit. `stop(node)` does the same in a simulated cluster |
| 5 | Metrics: mailbox depth, restarts, fibers, failures, and what the program counts itself | M | Done. [One list](metrics.md) with all of it, for Prometheus and in `cluster status`, and events for JDK Flight Recorder. Later: how long something takes, and labels |

## Finding what nobody thought of

[`semantics.md`](semantics.md) says what is right, deterministic runs make a failure repeatable, and `ContinuationsTest` compares random programs with a
[model](handlers.md#how-it-is-tested) of the rules. That found bugs which every other suite had missed, and it [runs with new seeds every night](done.md#random-programs-every-night). These steps make it find more:

| | Item | Size | Notes |
| --- | --- | --- | --- |
| 1 | A wider model: `race`, fibers that run at once, actors and supervision | L | It has handlers, `resume`, errors, `timeout`, `finally` and one fiber at a time. With several at once there is more than one right result, so it has to say which ones are |
| 2 | Real threads: a tool such as OpenJDK's `jcstress`, and long runs under load | M | A deterministic run does one thing at a time, so it cannot see a race inside the scheduler. For mailboxes, waking, and a body that moves to another fiber |

More faults in clusters are the first item above. A new rule goes into `semantics.md` first, then into the model, and then into the runtime.

## Names for rows

M. A name for effects that belong together, as long rows are written again and again:

```text
pub row Workflow = {Journal, Events, Fail[JournalError]}
pub row Agents = {Model, Events, Fiber, Fail[AgentError]}

// A row made of rows
pub row AgentWorkflow = {Workflow, Agents, Approval}

// Used with more effects, and with an open tail
pub fun runAll[A, e](body: () -> A / {AgentWorkflow | e}): A / {AgentWorkflow, Files | e} = ...
```

A name means just what is in it, so a function may say either. Rows are only ever added: what is there twice counts once, and two `Fail`s become one with the errors of both. There is no way
to take something away from a row. The details get a design first.

## Rules that the compiler proves

XL. Refinement types: rules on parameters and results, which the compiler proves where it can, in [four steps](rules.md#later-rules-that-the-compiler-proves) that are each useful alone. What it cannot prove is checked at run
time, as rules are now. No solver, and no dependent types in general.

## Small, at any time

- **Numbers in a row:** there is no `range`, so a program that wants the numbers from 1 to 10 has to write a function for it.
- **New JDKs.** Try each early build.

## When a program needs it

Each of these has a way around it, and the first real use will say what it should look like.

| Item | Until then |
| --- | --- |
| TLS, WebSockets and HTTP/2 [for the server](http.md#later) | A proxy in front of it |
| Streams for large files and bodies, multipart forms, cookies | Whole bodies, up to a limit |
| Messages over 16 MB between nodes, in pieces | `send` panics, also in a simulated cluster. How much may be queued for a slow connection has to change with it |
| `Channel`: several workers on one queue, and a way to say that nothing more will come | `par`, or an actor with a bounded mailbox |
| [Java that calls a Korvai function](java.md#not-in-the-first-version), for servlets and the like | A small adapter in Java |
| A program in Java that keeps actors of Korvai [alive between calls](java.md#korvai-from-java) | Each call is a run of its own |
| [`read` and `write` for a type](formats.md#not-in-this-round) | `where` with a helper |

## Not planned

- **A REPL or a language server** before projects have a manifest. `korvai check --json` serves agents and simple editor support.
- **A full stack in a deterministic run ending only its fiber.** By then the next fiber is running, see [`compiler.md`](compiler.md).
  Documented, and open to a good idea.
- **Consensus, durable mailboxes and sharding.** Korvai says what it guarantees; stronger guarantees come from outside.
- **Separate outer handlers and captured variables for simulated nodes.** They are the test's way to look into all nodes at once.

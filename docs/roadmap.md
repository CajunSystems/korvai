# Roadmap

What comes next, in this order. Revised on 2 January 2027. Sizes are S, M, L and XL. Only the next item is settled: after each one comes a look at this list.

**Direction:** a JVM language for concurrent and fault-tolerant programs, not a general replacement for Java or Kotlin.
When two items compete, the one that makes a guarantee clearer or easier to test goes first.

| | Goal | Done when |
| --- | --- | --- |
| Now | Release 0.6.0 | [What is in it](versions.md#060) can be installed |
| **Next** | [Names for rows](#names-for-rows) | A program writes a long row once |
| Beside them | 0.6.1, from building a workflow engine with Korvai: files that survive a power cut, `korvai show` to look up a name, and a warning for errors that are swallowed | That engine pays once, whenever the power goes |
| Beside them | [Finding what nobody thought of](#finding-what-nobody-thought-of) | Random tests reach actors, supervision and the scheduler's own threads |
| Later | [Rules that the compiler proves](#rules-that-the-compiler-proves) | What a program has checked already need not be checked again |

## What is there

[`done.md`](done.md) has each finished item and the reasons for it.

| | |
| --- | --- |
| **The language** | Effects in types, [`Mutation`](mutation.md) among them, [handlers](handlers.md) with several `with` parts, [several errors in one row](failures.md), patterns for lists, `copy`, and [rules on records](rules.md) with [errors of their own](invalid.md) |
| **Concurrency** | Scopes, fibers, `race`, `timeout`, `par` with a limit, actors and supervision, on [a scheduler of our own](architecture.md). Long computations hold up nobody |
| **Tests** | Deterministic runs by a seed, generated inputs, shrinking, `replay`, and simulated clusters with faults and [storms](cluster.md#storms) |
| **The world around it** | [Files](files.md), [JSON](json.md), [an HTTP client and server](http.md), [dates](formats.md), arguments and environment variables. Each with a handler for tests |
| **The JVM** | [Java from Korvai, and Korvai from Java](java.md), small jars, [native executables](compiler.md#native-executables) |
| **In production** | Clusters, also [in Kubernetes](cluster.md#in-kubernetes), [a clean end](semantics.md#when-the-program-is-asked-to-end), and [metrics](metrics.md) |
| **Projects** | [`korvai.toml`](projects.md): libraries from git and jars from Maven, the same on every machine, and [what can break with a new version](versions.md) |
| **Tools** | `check` with a `fix` for errors, `why`, `fmt`, `--deny`, and `agents`, which puts the guide for AI agents into a project |

## Finding what nobody thought of

[`semantics.md`](semantics.md) says what is right, deterministic runs make a failure repeatable, and `ContinuationsTest` compares random programs with a
[model](handlers.md#how-it-is-tested) of the rules. That found bugs which every other suite had missed, and it [runs with new seeds every night](done.md#random-programs-every-night). These steps make it find more:

| | Item | Size | Notes |
| --- | --- | --- | --- |
| 1 | A wider model: `race`, fibers that run at once, actors and supervision | L | It has handlers, `resume`, errors, `timeout`, `finally` and one fiber at a time. With several at once there is more than one right result, so it has to say which ones are |
| 2 | Real threads: a tool such as OpenJDK's `jcstress`, and long runs under load | M | A deterministic run does one thing at a time, so it cannot see a race inside the scheduler. For mailboxes, waking, and a body that moves to another fiber |

A new rule goes into `semantics.md` first, then into the model, and then into the runtime.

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
- **HTTP only in programs that use it.** [`korvai build`](compiler.md#what-is-in-a-jar) leaves out classes that nothing refers to, but `Natives` refers to every built-in function, and the prelude is compiled whole. So a program that
  prints one line has the client and the server in its jar: 53 KB of 1.8 MB in 0.6.0, and the module `java.net.http` of the JDK. The compiler knows what a program uses, so nobody has to write anything for it. First measure what it saves in a
  native executable, as that decides if it is worth it. JSON stays, as `[A: Json]` is part of the language. Clusters are 102 KB and could follow, but any program can be started as a node.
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
| [A JSON Schema for a type](json-schema.md), for the description of an API or the tools of a language model | One that is written by hand, next to the type |

## Not planned

- **A REPL or a language server** before projects have a manifest. `korvai check --json` serves agents and simple editor support.
- **A full stack in a deterministic run ending only its fiber.** By then the next fiber is running, see [`compiler.md`](compiler.md).
  Documented, and open to a good idea.
- **Consensus, durable mailboxes and sharding.** Korvai says what it guarantees; stronger guarantees come from outside.
- **Separate outer handlers and captured variables for simulated nodes.** They are the test's way to look into all nodes at once.

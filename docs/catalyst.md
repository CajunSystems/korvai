# Catalyst in Korvai: a design

**A proposal. Nothing here is built.** [Catalyst](https://github.com/CajunSystems/catalyst) is a durable execution runtime for AI work, in
Java: it records each model call, tool call and side effect, so that a task survives a crash and can be replayed, branched and inspected.
This says what a Catalyst in Korvai would look like, what Korvai itself has to add, and which libraries go around it. "Tried" marks what two
throwaway prototypes showed. It was compared with Catalyst at `f89d4aa`.

## In short

- **Catalyst's one rule becomes a type.** "Between boundaries, task code must be deterministic" is a sentence in its guide. Here a task has the
  row `{Task}`, and a clock, a random number or an HTTP call in it does not compile.
- **Recording, replaying and branching are handlers** for that one effect. The task does not change.
- **Korvai needs one new feature**, `codec[A]()`. The rest is on the [roadmap](roadmap.md) already: Java interop and the manifest.
- **Everything else is a library**, along the lines of Catalyst's own modules. Its storage, Gumbo, is reused and not rewritten.
- The engine can start today with a log in memory. It is durable from v0.5 on.

## Why do it in Korvai at all?

Catalyst exists and works. A port is worth it only where the language takes away something that is hard there:

| In Catalyst | In Korvai |
| --- | --- |
| The rule is up to the author. A clock that is read directly is recorded nowhere, and a replay "raises nothing and silently recomputes different values" | An error from `korvai check` |
| `catalyst-agent` rewrites bytecode to catch clocks, random numbers and UUIDs | Not needed |
| The engine stops a task by throwing. Code that catches exceptions has to let eight kinds of them through, as `Agent.isEngineSignal` does | The handler does not resume. Tried: a task inside `recover` cannot catch that |
| "Zero external calls" on replay is shown by tests | `replay` has an empty row, so it cannot make one |
| Races between leases, cancelling and shutdown are found in review and checked with mutations. One "can't be reached without a hook, so this one has no test" | `forAllSeeds` tries thousands of schedules, with crashes |
| Tasks have to be named classes, since the name of a lambda changes with each build | Tasks and tools are given names |

**What Java keeps:** its libraries, an author's existing code, and Catalyst's head start. Someone with a Java program should use Catalyst.

## Layers

| | Libraries | Like Catalyst's |
| --- | --- | --- |
| Programs | Your tasks and agents | |
| On top | `catalyst-agents`, `catalyst-eval`, `catalyst-timeline` | The modules of the same names |
| Runtime | `catalyst-worker`: keys, claims, leases, retries, waking, recovery, shutdown | `catalyst-runtime` |
| Engine | `catalyst-core`: `Task`, events, `run`, `replay`, `branch`, `diff`, a log in memory | `catalyst-core`, `catalyst-events` |
| Adapters | `catalyst-gumbo`, `catalyst-models`, `catalyst-mcp`, `catalyst-otel`, `catalyst-tools` | The same, with `catalyst-langchain4j` for models |
| Korvai | Effects, fibers, actors, deterministic runs | |

1. **Dependencies point down only.** The engine knows nothing about leases, and nobody below the agents knows what an agent is.
2. **Libraries declare effects, adapters handle them, and `main` puts them together.** The engine declares `Log` and `Model`.
3. **Only adapters have `Java` in their rows.** `korvai check --deny Java` on a program without adapters shows it.
4. **Each adapter passes the same tests as the version in memory.** Otherwise a deterministic run says nothing about the real thing.

**Not carried over:** `catalyst-agent`, for which there is no need, and `ctx.memory()` and `ctx.var()`. Ordinary values do that job, since a replay
computes them again.

## What Korvai itself needs

| Feature | Why it is not a library | Where |
| --- | --- | --- |
| `codec[A]()` | A library cannot look at the structure of a type | New |
| Java interop and `Bytes` | There is no way to a file, a socket or Gumbo | v0.5, [`java.md`](java.md) |
| The manifest | An import finds only files next to the program | v0.5 |

`codec[A]()` gives what now has to be written by hand for each type, and one thing more:

```korvai
pub record Codec[A](write: (A) -> String, read: (String) -> A)
```

- **A JSON schema**, which a model needs to call a tool. Catalyst makes it from the Java type.
- **Reading old data that no longer fits is a failure, not a panic.** To start with, a field with a default and a new constructor are allowed changes. The
  rest needs an upcaster, as in Catalyst.
- **The parts exist:** `Codec.kt` writes values for other nodes, and `actorName[M]` gets the structure of `M` when it is compiled.

Tried: a journal of `Any` instead is rejected, since an `Any` cannot become an `A` again.

## The engine

### What it looks like

```korvai
val lookup: Tool[String, String] = Tool("lookup", text, text)
val page: Tool[String, String] = Tool("page", text, text)

fun triage(): String / {Task} =
  recover({ agent([lookup, page], [System("You triage tickets."), User("ticket 1042")], 8) }) { e -> "gave up: " + e }
```

`text` is a codec. The effect behind it:

```korvai
pub effect Task {
  complete(messages: List[Message]): Completion
  attempt[I, O](tool: Tool[I, O], input: I): Answer[O]
}
```

Later also `now`, `sleepFor`, `await(signal)` and `child(task, input)`. `attempt` gives `Did(value)` or `Refused(error)`, and `call` is a function around it that fails.
It cannot be the operation itself. Tried: a failure in the clause of a handler is one of the whole `handle`, and a `recover` in the task does not see it.

**A task names its tools, and the program binds them**, where it starts, with whatever effects they need:

```korvai
val tools = [
  bind(lookup) { id -> findTicket(id) },
  bind(page) { team -> pageTeam(team) }
]
```

**Why not `effect("stamp") { Clock.now() }`, as in Catalyst?** Then `Clock` would be in the row of the task, and reading it next to the call looks the same as
reading it inside. This is what the guarantee costs: a small side effect needs a name and a binding.

### Three handlers

| | Its type says | |
| --- | --- | --- |
| `run` | `End[A] / {Model, Log \| e}` | Answers from the log as far as it goes, then for real |
| `replay` | `End[A]`, and no row | Answers from the log only. Anything else is `Diverged(position)` |
| `branch` | As `run`, with a new log | `run` on the first events of a recording, with another `Model` or other tools |

```korvai
pub type End[A] = Completed(result: A) | InDoubt(at: Int) | Diverged(at: Int) | LostLog(at: Int)
```

Later also `Waiting`, for a timer, a signal or a child.

### Calls in doubt

A request is written before the call and its result after it, as in Catalyst. If a crash leaves a request without a result, nobody knows whether the
model was asked and billed. `InDoubtPolicy` decides: `FailIt`, which is the default, `RetryIt` or `AskSomebody`. A retry completes the old request, so the log looks as if there had been no crash.

### An agent is a function

It asks the model, attempts the tools that the model wants, adds the results and calls itself. It takes about a dozen lines, needs nothing from the engine but `Task`, and is
durable because everything it does is recorded.

## The log

```korvai
pub effect Log { append(at: Int, e: Event): Boolean }
```

`append` gives `false` if the log is not exactly `at` long. That alone keeps out a worker that has lost its lease, and Gumbo has it: `append(id, event, expectedSeq)`.
Reading, claims by idempotency key, leases, snapshots and the index of open executions are further operations, for `catalyst-worker`.

**The same events as Catalyst, in the same JSON.** Then its HTML timeline, OpenTelemetry export and logs of real runs may be of use here from the first day.
The payloads differ: Catalyst's name a Java class such as `java.lang.String`. So the goal is to *read* each other's logs, not to resume each other's tasks. Not tried yet.

**Gumbo is reached through Java interop.** `GumboEventLog` takes no callbacks, which the first version of interop leaves out, and neither does a LangChain4j model that does not stream.

## The worker

This is where most of Catalyst's code and most of its races are: `CatalystRuntime` has 2,374 lines. An execution is claimed with a lease, run, and
let go when it waits. The second prototype did that for a workflow with a payment, a day of sleep, an approval and a refund. Two workers shared it, one was cancelled at a random time and
replaced, and steps took longer than leases. 5,000 seeds pass, in 12 seconds. What it found:

- **`finally` runs when a task is put aside or its worker is cancelled**, since a handler that does not resume cancels the body. The first
  version then ran a refund for a payment that had never been recorded, and wrote it at the wrong position. The cure: from the moment an operation starts until it is
  answered the execution counts as over, and operations of an execution that is over are ignored.
- **A weak test missed a broken log.** With `append` letting anybody write, all results were still right. The bug showed, at seed 2, once the
  test checked that an event is never replaced.
- **Undoing has to be an operation**, `onFailure { ... }`, and not a `finally`, for the first reason.
- **A cancelled worker is a mild crash.** Killing a process has to be tested for real too, as Catalyst's demos do.

A cluster is not needed: workers that share a log need not know each other. It can wake them sooner, and a lost message then only costs time.

## What the first prototype showed

About 210 lines: the engine, the agent and a fake model. The agent looks up a ticket, pages two teams, of which one does not exist, and answers.

| Catalyst's milestone | Tried |
| --- | --- |
| **M0**, resume without a duplicate call | Crashed at each of its 12 log writes, just before and just after. In half of the 24 cases it goes on and repeats nothing. In the other half a call is in doubt: `FailIt` says so, and `RetryIt` repeats that one call and ends with the same log |
| **M1**, strict replay | The same result. Other code gives `Diverged(0)` |
| **M2**, branch | With another model from the fifth event on: one model call instead of three, and no page |

## What is not solved

- **A `var` from outside can be changed in a task**, and each replay changes it again. The row does not show it. `Sharing.kt` finds a `var` that gets to another fiber, which is close, so
  the checker might learn this. Until then `replay` is the test for it, as in Catalyst, where it matters for the result.
- **Changing the code of a running task** gives `Diverged`, as in Catalyst. To start with, an execution keeps the version it began with, and old code stays until those have ended.
- **Exactly once** is not possible for the world outside. Tools get a key that stays the same when they are repeated.
- **Streaming.** The function that gets the tokens has effects of its own, so it cannot be in the task. It is probably bound outside, like a tool.

## In which steps

Each is a PR of its own, and useful without the next:

1. **`catalyst-core` in memory**: `complete`, `attempt`, `run`, `replay`, `branch`, in-doubt calls, codecs by hand. With the agent as an example
2. `now`, `sleepFor`, `await` and **`catalyst-worker`** in memory, with properties for leases, cancelling and shutdown
3. **`codec[A]()`** in Korvai, shaped by the first two
4. Java interop and the manifest, as planned for v0.5
5. **`catalyst-gumbo` and `catalyst-models`.** From here on it is durable and calls real models
6. Children, supervised groups, `catalyst-eval`, `catalyst-timeline`
7. `catalyst-mcp`, `catalyst-otel`, several nodes on FoundationDB

**Stop after step 2 if** naming every side effect turns out to be a nuisance, or if the properties find nothing that Catalyst's tests do not. Even then
they are of use: **a race that a seed finds can be looked for in the Java version.**

## Open questions

| | Leaning towards |
| --- | --- |
| Does this replace the Java Catalyst or stand next to it? | Next to it, with the same events |
| Its name, as two things called Catalyst are confusing | Undecided |
| One repository or many? | Folders here until the manifest exists, then one of its own |
| Prompts in the log, or hashes as in Catalyst? | Prompts, for step 1. Large payloads go to a blob store with `catalyst-gumbo` |

## What this changes in the roadmap

| Item | Change |
| --- | --- |
| New: `codec[A]()` | After v0.4 |
| v0.5, Java interop | Gumbo is its first real user, and shows whether the design is enough |
| v0.5, the manifest | Has to work for several packages in one repository |
| "Not planned": consensus, durable mailboxes, sharding | Stays. The log decides who may write |

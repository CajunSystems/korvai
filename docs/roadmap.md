# Roadmap

Written 28 Dec 2026 from two outside reviews, after checking their claims against the code. Sizes are S, M and L.
Nothing after v0.2 is a promise: each version ends with a look at this list.

**Direction:** a JVM language for concurrent and fault-tolerant programs, not a general replacement for Java or Kotlin.
When two items compete, the one that makes a guarantee clearer or easier to test goes first.

| Version | Goal | Done when |
| --- | --- | --- |
| v0.2 | Trust the core | Every rule about failure and cancellation is written down and has a test, and the booking example passes |
| v0.3 | Pleasant every day | A command line tool that parses text can be written without helper functions, and `korvai fmt` leaves the examples alone |
| v0.4 | Complete concurrency | Nothing in the spec's concurrency chapter is missing without a reason |
| v0.5 | Part of the JVM | A program uses an ordinary Java library, and a Java program calls Korvai |
| v0.6 | Clusters in production | The guarantees in [`cluster.md`](cluster.md) hold in a real Kubernetes cluster and in a harsher simulation |

## v0.2: Trust the core

**Done.** Changes that break programs came here, while there are few of them.

| | Item | Size | Why |
| --- | --- | --- | --- |
| 1 | [`docs/semantics.md`](semantics.md): handlers, fibers, cancellation, actor failure and restart | M | The rules exist, but are spread over the code, the tests and three documents. Includes the limits: a loop without effects cannot be cancelled, and a `finally` block can hold up its scope for as long as it likes |
| 2 | Report a crash in the `finally` block of something that is ending anyway | S | It was lost without a word |
| 3 | `ask` fails at once with `AskError = TimedOut \| Gone(reason)` when the actor has ended. **Breaking** | M | It waited for the whole timeout. After a restart it still does, since the request may be in the queue |
| 4 | `lookup` gives `Found(ref)`, `NotFound` or `OtherType(node)`. **Breaking** | S | A name with another message type was a panic, which a program cannot handle during a rolling deploy. A result and not a `Fail`, so that it combines with `ask` in one row |
| 5 | Optional backoff for restarts, which does not block the supervisor | M | A few bad messages used up `maxRestarts` in no time |
| 6 | Replay a saved schedule as a permanent test | M | A seed stops meaning the same schedule once the program changes. If the schedule no longer fits, say so |
| 7 | Run the tests without the JDK's `Continuation` in CI | S | It is internal to the JDK. All tests pass without it today, but nothing kept it so |
| 8 | `examples/booking.krv`: seats, payments, cancellation and crashes | M | Tests the items above together. No seat is sold twice, and no reservation leaks |

## v0.3: Pleasant every day

**Done.**

| | Item | Size | Notes |
| --- | --- | --- | --- |
| 1 | More `String` methods: `split`, `trim`, `contains`, `startsWith`, `endsWith`, `substring`, `replace`, `toInt`, `toDouble` | S | The last two give an `Option`. Positions outside a string mean its ends, as for `drop` |
| 2 | Interpolation: `"n = ${n}"` | M | Calls `toString`; nothing else is converted. **Breaking**: `"${"` was plain text, which is `"\${"` now |
| 3 | A `fix` for a trailing lambda in the head of `if` or `match` | S | It was "expected a line break or ';' before '->'", with no `fix`. Allowing it would make `{` ambiguous |
| 4 | `korvai check --deny <Effect>` | S | The rows hold the answer, but for entries, which run on other nodes. Allowed if the program handles the effect itself |
| 5 | `korvai why` | M | Says where an effect comes from, call by call. Errors name only the nearest function. `korvai why <var>` shows how a `var` gets to another fiber |
| 6 | `korvai fmt` | L | Works on tokens, so it keeps the line breaks of the author. Checks that the tokens stay the same before it writes a file |
| 7 | A guide to layering errors with `mapFail` | S | One `Fail` per row stays: it is a decision with reasons, see [`spec-review.md`](spec-review.md). Look again if the booking example hurts |
| 8 | `korvai cluster status --json` | S | What the text says, with `null` for what is not known |
| 9 | Smaller jars | M | 1.2 MB, from 2.9. A jar has only the classes that its program can get to, so the compiler is left out without a library of its own |

The design of Java interop (v0.5) was written during this version, because it could change the others: [`java.md`](java.md).

## v0.4: Complete concurrency

**Done**, with 5 put off.

| | Item | Size | Notes |
| --- | --- | --- | --- |
| 1 | `race` and `timeout` | M | The loser is cancelled and its `finally` blocks run before the result is given. `timeout` gives an `Option`, since a row holds one `Fail`, and runs its body in the same fiber, which can then use `var`s and `receive`. A Java call that ignores interrupts will hold that up |
| 2 | Generated inputs for `property` | L | Shrinks inputs together with schedules, as both are decisions in the same list. `Gen` is an effect that `forAllSeeds` handles |
| 3 | Reject actors that outlive a handler they use | L | Rejected unless a `scope` inside the handler ends them first. That hardly touched the programs there are. A function out of a data structure is not followed, so there it is still a panic |
| 4 | Tell calls apart in `Sharing.kt` | L | By the types of what is called. Of 29 good programs that were written for it, 22 were rejected, and now 3. It also closed a hole: a function that a helper got out of a handler lost its `var` |
| 5 | Decide on `Channel` | S | Put off until a real program needs it. `fork`, `join` and `par` give results back, and an actor with a bounded mailbox makes the faster side wait. What a channel would add is several workers on one queue, and a way to say that nothing more will come |

## v0.5: Part of the JVM

**In progress.** Of 1, a program can call the JDK and libraries; [`java.md`](java.md#in-which-steps) has the steps.

| | Item | Size | Notes |
| --- | --- | --- | --- |
| 1 | Call Java through a `Java` effect | L | In the row, so `--deny Java` works. Not allowed in deterministic runs: programs put it behind an effect of their own, which tests handle. Exceptions and `null` become explicit. See [`java.md`](java.md) |
| 2 | Call Korvai from Java | M | Only `pub` functions whose effects have default handlers |
| 3 | A manifest: dependencies pinned by hash, and build options | L | Starts with folders and git, no registry. Names jars too |
| 4 | A version policy for the language and the JDK | S | |

## v0.6: Clusters in production

| | Item | Size | Notes |
| --- | --- | --- | --- |
| 1 | Simulate clocks that disagree, links that break by themselves, and crashed nodes that come back | L | The first tests "the older claim wins"; the last tests that an old `Ref` never reaches a new node |
| 2 | Test in a real Kubernetes cluster, in CI | M | DNS discovery, restarted pods and rolling deploys |
| 3 | Metrics: mailbox depth, restarts, fibers, failures | M | Together with JDK Flight Recorder, before any tool of our own |

## At any time

- **Actor round trips.** 100,000 `ask`s take about half a second on a container with 4 cores. Most of what is left is threads that wait
  for each other: with a single carrier thread it was much less. Then come the handler that each `ask` sets up and the checks for room on the stack.
- **The JDK's `Continuation`.** Try each early build of a new JDK.

## Perhaps later

- **Show a captured `var` in the type. Breaking, L.** A function value can change a `var` that it has captured, and
  [no row says so](semantics.md#what-a-row-leaves-out). A built-in effect, say `Local`, would: `counter` would have to return
  `(Int) -> Int / {Local}`. A function whose `var` does not get out would stay pure, so most loops and handlers that use one should not
  change. What breaks is code that returns or stores such a function, or passes it where a type has no row. The gain is that "no row"
  holds for function values too, and that a signature says what may not go to `fork` or `spawn`, which now takes the whole program to
  find out (`Sharing.kt`). To settle first: how the checker knows that a `var` does not get out, what it says when one does, and how many
  of the programs there are would change. Look again when a real program is hurt by the gap, or before anything relies on "no row", such
  as reusing results. If it is done, then before the language promises to stay compatible.

## Not planned

- **A REPL or a language server** before v0.5. `korvai check --json` serves agents and simple editor support.
- **A full stack in a deterministic run ending only its fiber.** By then the next fiber is running, see [`compiler.md`](compiler.md).
  Documented, and open to a good idea.
- **Consensus, durable mailboxes and sharding.** Korvai says what it guarantees; stronger guarantees come from outside.
- **Separate outer handlers and captured variables for simulated nodes.** They are the test's way to look into all nodes at once.

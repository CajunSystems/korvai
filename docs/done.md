# What is done

The finished items of the [roadmap](roadmap.md), in the order in which they came, with the reasons for them. Sizes are S, M and L. What each part of Korvai does now is in the
document that an item links to: this page is not kept up to date with it.

| Version | Goal | Done when |
| --- | --- | --- |
| v0.2 | Trust the core | Every rule about failure and cancellation is written down and has a test, and the booking example passes |
| v0.3 | Pleasant every day | A command line tool that parses text can be written without helper functions, and `korvai fmt` leaves the examples alone |
| v0.4 | Complete concurrency | Nothing in the spec's concurrency chapter is missing without a reason |
| Runtime | Pausing decided when compiling | Fibers, actors and handlers need no threads, no JDK-internal API and no global lock, and the [targets](runtime-rewrite.md#3-goals-non-goals-targets) are met |
| Mutation | A row that tells the whole truth | A function value that changes a captured `var` says so in its type, and "no row" means pure for function values too |
| v0.5 | Part of the JVM | A program uses an ordinary Java library, and a Java program calls Korvai |
| Everyday data | What a first real program had to write itself | That program needs no helpers of its own for lists, durations, records and files, and its tests still touch no disk |
| 0.5.0 | The first release | Korvai can be installed without building it |
| 0.6.0 | Clusters in production | The guarantees in [`cluster.md`](cluster.md) hold in a real Kubernetes cluster and in a harsher simulation |
| 0.6.1 | What a workflow engine needed | A test cuts the power at each step, and a program that waits for the disk never pays twice |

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
| 3 | A `fix` for a trailing lambda in the head of `if` or `match` | S | It was "expected a line break or ';' before '->'", with no `fix`. Allowing it would make `{` ambiguous. Since then it is allowed where the program cannot be read in another way, and `korvai fmt` adds the parentheses |
| 4 | `korvai check --deny <Effect>` | S | The rows hold the answer, but for entries, which run on other nodes. Allowed if the program handles the effect itself |
| 5 | `korvai why` | M | Says where an effect comes from, call by call. Errors name only the nearest function. `korvai why <var>` shows how a `var` gets to another fiber |
| 6 | `korvai fmt` | L | Works on tokens, so it keeps the line breaks of the author. Checks that the tokens stay the same before it writes a file |
| 7 | A guide to layering errors with `mapFail` | S | One `Fail` per row stays, see [`spec-review.md`](spec-review.md). Since then it can have [several types](failures.md) |
| 8 | `korvai cluster status --json` | S | What the text says, with `null` for what is not known |
| 9 | Smaller jars | M | 1.2 MB, from 2.9. A jar has only the classes that its program can get to, so the compiler is left out without a library of its own |

The design of Java interop (v0.5) was written during this version, because it could change the others: [`java.md`](java.md).

## v0.4: Complete concurrency

**Done**, with 5 put off.

| | Item | Size | Notes |
| --- | --- | --- | --- |
| 1 | `race` and `timeout` | M | The loser is cancelled and its `finally` blocks run before the result is given. `timeout` gives an `Option`, as with an error a `recover` around it could not tell its limit from one further in, and runs its body in the same fiber, which can then use `var`s and `receive`. A Java call that ignores interrupts will hold that up |
| 2 | Generated inputs for `property` | L | Shrinks inputs together with schedules, as both are decisions in the same list. `Gen` is an effect that `forAllSeeds` handles |
| 3 | Reject actors that outlive a handler they use | L | Rejected unless a `scope` inside the handler ends them first. That hardly touched the programs there are. A function out of a data structure is not followed, so there it is still a panic |
| 4 | Tell calls apart in `Sharing.kt` | L | By the types of what is called. Of 29 good programs that were written for it, 22 were rejected, and now 3. It also closed a hole: a function that a helper got out of a handler lost its `var` |
| 5 | Decide on `Channel` | S | Put off until a real program needs it. `fork`, `join` and `par` give results back, and an actor with a bounded mailbox makes the faster side wait. What a channel would add is several workers on one queue, and a way to say that nothing more will come |

## The runtime rewrite

**Done.** On the machine that the [targets](runtime-rewrite.md#3-goals-non-goals-targets) are for, [all times are within them](runtime-rewrite.md#22-on-the-machine-of-the-targets).
[`runtime-rewrite.md`](runtime-rewrite.md) has the design, what each step must pass, and when to stop.

Before, a fiber was a virtual thread, handlers that pause needed the JDK's internal continuations, and all state was behind one lock.
Now functions that can pause, which their rows tell, are compiled so that they save their locals and return. A scheduler of
our own, which grows out of [`spindle`](../experiments/spindle/README.md), resumes them. It runs deterministic runs too.

| | Step | Size | State |
| --- | --- | --- | --- |
| 0 | A spike: what the compiler would generate, written by hand, to check the numbers first | S | [Done](runtime-rewrite.md#12-what-step-0-found). The numbers are within their [limits](runtime-rewrite.md#13-what-step-1-did) |
| 1 | The core of the runtime, `korvai.rt`: tasks, mailboxes, timers, scopes, cancelling, supervision, a deterministic mode | L | [Done](runtime-rewrite.md#13-what-step-1-did) |
| 2 | The compiler: which functions can pause, and code that pauses and resumes them | L | [Done](runtime-rewrite.md#14-what-step-2-did). Beside the old one until step 9 |
| 3 | Handlers as plain objects in the context, and `resume` as a chain of frames | L | [Done](runtime-rewrite.md#15-what-step-3-did). No slower anywhere, and about 8 times faster where a clause goes on after `resume` |
| 4 | Fibers, actors, `ask`, `race`, `timeout` and supervision on the new runtime | L | [Done](runtime-rewrite.md#16-what-step-4-did). With `Runtime.deterministic`, which their tests need |
| 5 | `forAllSeeds`, shrinking and `replay` on it | M | [Done](runtime-rewrite.md#17-what-step-5-did). Faults need simulated clusters, so they come with step 8 |
| 6 | The interpreter | M to L | [Done](runtime-rewrite.md#18-what-step-6-did). It can pause anywhere, so every test still runs on two engines |
| 7 | `Java` for calls that do not block and `Blocking` for those that may. **Breaking** | M | [Done](runtime-rewrite.md#19-what-step-7-did). `Java` only for what is known not to block. With an entry point for Java |
| 8 | Sockets and clusters without a thread each, simulated ones and faults too | M | [Done](runtime-rewrite.md#20-what-step-8-did). An `ask` between two nodes takes about a third of the time |
| 9 | Remove the old runtime, and measure | M | [Written](runtime-rewrite.md#21-what-step-9-did). Programs run on the new one, native executables too |

## Mutation in the row

**Done.** Breaking, L. A function value could change a `var` that it had captured, and no row said so. Now a built-in effect does, `Mutation`: the
[`counter`](semantics.md#what-a-row-leaves-out) returns `((Int) -> Int / {Mutation})`. [`mutation.md`](mutation.md) has the design.

- **What stays pure:** a function whose `var` does not get out, so most loops and handlers that use one did not change.
- **What breaks:** code that returns or stores such a function, or passes it where a type has no row.
- **What it gives:** "no row" holds for function values too, so something can rely on it, such as reusing results. And a signature
  without it says that a function may go to `fork` or `spawn`. With it, [`Sharing.kt` still has to look](mutation.md#what-it-does-not-do).
- **Not in the middle of the rewrite,** as both change what the checker says about functions, and one could hide a mistake in the other. The
  new effect never pauses, so it does not change which functions can.

| | Step | Size | State |
| --- | --- | --- | --- |
| 1 | Settle how the checker knows that a `var` does not get out, what it says when one does, and what it is called | M | [Done](mutation.md) |
| 2 | Count how many of the examples, tests and prelude functions would change. If it is most of them, think again | S | [Done](mutation.md#what-breaks): no example, 8 of 482 tests |
| 3 | The effect in the checker, with a `fix` for rows that lack it, and `korvai why` | L | Done |
| 4 | See what `Sharing.kt` no longer has to do | M | [Nothing](mutation.md#what-it-does-not-do) |

## v0.5: Part of the JVM

**Done.** [`java.md`](java.md#in-which-steps) has the steps.

| | Item | Size | Notes |
| --- | --- | --- | --- |
| 1 | Call Java through the effects `Java` and `Blocking` | L | Done. In the row, so `--deny Java` works. Not allowed in deterministic runs: programs put it behind an effect of their own, which tests handle. Exceptions and `null` become explicit. See [`java.md`](java.md) |
| 2 | Call Korvai from Java | M | Done: `korvai build --library`. Only `pub` functions whose effects have default handlers, see [java.md](java.md#korvai-from-java) |
| 3 | A manifest: what a project is called, what it needs, and how it is built | L | Done, in [four steps](projects.md#steps). Libraries from git are pinned by their commit and jars by their hash, so there is no lock file. `korvai add` and `update` show what a library can do |
| 4 | [A version policy](versions.md) for the language and the JDK | S | Done. A project says which Korvai it is for, and a newer one says what changed if it does not compile. All tests run on the newest JDK every night |

## Everyday data

**Done.** Every program met these gaps, so they came before the manifest. They come from the
first program for a real use case, which reads CSV and writes a report. It also shows that v0.3 did not quite
reach its goal: a tool that parses text still needed helper functions.

| | Item | Size | Notes |
| --- | --- | --- | --- |
| 1 | More `List` methods: `concat`, `prepend`, `distinct`, `sort`, `sortBy`, `get`, `take`, `last`, `contains`, `any`, `all`, `zip`, `flatMap`, `groupBy`, `join` | M | Done. What has an order is `Int`, `Double`, `String`, `Duration` and tuples of these; sorting anything else is an error when checking. **Breaking** for a program that calls a function of its own with one of these names as a method |
| 2 | Numbers from a `Duration`: `toMillis`, `toSeconds` and `toMinutes`, and `*` and `/` by an `Int` | S | Done. The program asked `java.time.Duration`, which a deterministic run cannot |
| 3 | List patterns: `[]`, `[a, b]`, `[first, ..rest]` | M | Done. For `match` on lists, such as the fields of a line of CSV. The check that a `match` is complete knows about lengths. A rest, and what `drop` gives, shares the items of the list, as recursion would take quadratic time otherwise |
| 4 | A copy of a record with some fields changed | M | Done: `seat.copy(taken = true, price = 40)`. It replaces helpers such as `withSeat`, which have to list every field and change whenever one is added. **Breaking** for a program that calls a function `copy` of its own as a method of a record |
| 5 | Say clearly that functions work as methods | S | Done, in the guide for agents and the tour. To look at: two types in a file cannot both have a function of the same name |
| 6 | `Bytes`, and an effect for files with a default handler | L | Done, see [`files.md`](files.md). A second handler keeps the files in memory, so that tests and deterministic runs touch no disk |
| 7 | JSON | M | Done, see [`json.md`](json.md). `text.parseJson[Order]` and `order.toJson.toText`: the checker passes the type along, so no program maps fields by hand |
| 8 | Rules on records | L | Done, see [`rules.md`](rules.md). `pub value Email(text: String) where text.contains("@")`: whoever has one has a good one, as making it, `copy` and JSON check the rule. Before 9, so that what comes from a server has them |
| 9 | An effect for HTTP requests | L | Done, see [`http.md`](http.md). `httpGet(url).json[Order]()`, over the client of the JDK. Tests answer themselves with `withHttpAnswers`. And [a server](http.md#a-server) on our own sockets: `serve(8080) { request -> ... }`. |
| 10 | Arguments and environment variables | S | Done: `args()` and `env(name)`, with the effect `Env`. One effect, as both are what the program was started with. Tests say it with `withEnv`, and a deterministic run needs that too. **Breaking:** options of `korvai run` come before the file, as what comes after it is for the program |
| 11 | `orElse`, `map` and `flatMap` for `Option` | S | Done. `orElse` takes a block, so one function is for a default, for one that takes work, and for `fail`. **Breaking** for a program that calls a function of its own with one of these names as a method of an `Option` |
| 12 | `exit(message, code)` | S | Done. It is `fail(Exit(message, code))`, and `main` is the one that need not handle it. So `finally` blocks, fibers and `recover` need nothing new, and a function that can end the program says so in its type |
| 13 | At most so many at a time: `par(xs, f, atMost = 20)` | S | Done. With 20,000 orders to ask a server about, `par` had 12,000 connections open. The number is where the calls are, as it depends on what is called. A limit that several parts of a program share, as for one database, can be an actor or a handler of its own until a program shows what it needs |
| 14 | Functions that take a tuple apart: `xs.zip(ys).map { (x, y) -> ... }` | S | Done. Any pattern can be in the tuple, and it has to cover all that can come |

Before 7 to 9, the runtime got simpler inside, as the bugs that `CancellationTest` and `EndingHandlersTest` found had two causes. Nothing changed for programs:

- **One loop for waiting**, `Fiber.goOn`. A run inside a function whose type does not say that it waits had a second one, which forgot what the first does. Now it is
  the same, and only blocks its thread where others leave it.
- **Only a `Region` knows what is cancelled.** Deterministic runs kept a note of their own.

Checks for rules, such as `text.isEmail` and `text.matches("[A-Z]{2}-[0-9]{4}")`, are there, and so are `Date`, `Time` and `Instant`, and [errors of your own](rules.md#what-it-fails-with) after `else`. A `match` on them [covers all that a record can have](rules.md#a-match-for-the-errors-of-a-record). `read` and `write` for a type wait until a program needs
them, see [`formats.md`](formats.md#not-in-this-round).

### Mixed workloads

A server that answers small requests, reads files and computes [was measured](runtime.md#long-computations). Small requests waited for half a second if there
were as many computations as processors.

| | Item | Size | Notes |
| --- | --- | --- | --- |
| 1 | Long computations hold up nobody | M | Done. If all workers compute for about 3 ms, others take their place. It was to be `compute { ... }`, but then a program has to know what takes long, and a forgotten one stops all others |

## Errors, handlers and the scheduler

**Done.**

| | Item | Size | Notes |
| --- | --- | --- | --- |
| 1 | `BadStatus(response)` instead of `BadStatus(status)` | S | So that a program can read the JSON error of a server. And `NoConnection` now means that no server got the request, so it is [safe to try again](http.md#trying-again) |
| 2 | Several errors in one row: `Fail[ConfigError \| StoreError]` | L | So that a function that calls two layers does not have to wrap one, see [`failures.md`](failures.md). `recover` has a case for each type that it takes, and the others go on. That works, also with `mapFail`, `child`, `race`, `fork` and one's own generic functions. [Layering errors](https://cajunsystems.github.io/korvai/errors/) shows it in a program with layers |
| 3 | `Invalid[Signup]`: an `Invalid` that says what was not valid | L | So that the broken JSON of our own file and that of a customer are two types, and a `match` has to cover the errors of one record. See [`invalid.md`](invalid.md) |
| 4 | A handler takes only what is meant for it. **Breaking** | L | What a callback does goes to its caller, unless its type names the effect, for errors and all others. So a library cannot take an error or a log line by accident, see [`handlers.md`](handlers.md) |
| 5 | Several `with` parts on one `handle`, for errors too, and `main` refuses an error that nobody handles unless its type names it. **Breaking** | L | One way to handle everything, see [`handlers.md`](handlers.md#several-parts). `recover` stays, as the short way for errors. A callback can name one of its errors, and the others go to the caller. [Layering errors](https://cajunsystems.github.io/korvai/errors/#handle-errors-and-effects-together) shows when to use which |
| 6 | [`architecture.md`](architecture.md): how the scheduler of the runtime works | M | For whoever wants to change it or to know why it is so: what a worker runs next, how a fiber pauses and is woken, timers, sockets, `Blocking`, who helps when all workers compute, and the rules that keep it correct |

## Random programs, every night

**Done.** The first step of [finding what nobody thought of](roadmap.md#finding-what-nobody-thought-of). Each check runs the same seeds, so it sees when an old bug comes back but finds no new one. Every night the
[random tests](handlers.md#how-it-is-tested) go on with others for four minutes each, in all four variants, and what fails becomes an issue. A seed that fails becomes a test of its own.

## The first release

**Done.**

| | Item | Size | Notes |
| --- | --- | --- | --- |
| 1 | What the [nightly run](#random-programs-every-night) has found | S | Done. A `timeout` forgot one further out if a `finally` block failed |
| 2 | A release on GitHub for each tag such as `v0.5.0` | M | Done. A workflow runs all tests, builds an archive for every system with a JDK and native executables for Linux and macOS, and tries each on a fresh machine. The notes are from [`versions.md`](versions.md#changes). See [how to make one](releasing.md) |
| 3 | An easy way to install it | S | Done. One command, which gets the right file. "Get started" begins with it |
| 4 | [Release 0.5.0](https://github.com/CajunSystems/korvai/releases/tag/v0.5.0) | S | Done |

## Clusters in production

**Done.**

| | Item | Size | Notes |
| --- | --- | --- | --- |
| 1 | Simulate clocks that disagree, links that break by themselves, and crashed nodes that come back | L | Done. [Storms](cluster.md#storms). They found no mistake in clusters, but a supervisor went by the clock: if that was set back an hour, a child with a `Backoff` stayed down for as long |
| 2 | Simulate a node that stops for a while and goes on without knowing that it was given up | M | Done. `freeze(node, time)`, and in [storms](cluster.md#storms) by itself. Compared with real processes that were stopped and went on |
| 3 | Test in a real Kubernetes cluster, in CI | M | Done. [`kubernetes/test.py`](../kubernetes/test.py) runs the pods that [the page describes](cluster.md#in-kubernetes), and deletes, kills, cuts off, stops and replaces them. It found no mistake |
| 4 | `finally` blocks run when the program is asked to end, and `waitForStop()` to finish its work first | M | Done. [In four steps](semantics.md#when-the-program-is-asked-to-end), each with a limit. `stop(node)` does the same in a simulated cluster |
| 5 | Metrics: mailbox depth, restarts, fibers, failures, and what the program counts itself | M | Done. [One list](metrics.md) with all of it, for Prometheus and in `cluster status`, and events for JDK Flight Recorder. Later: how long something takes, and labels |

## What a workflow engine needed

**Done,** for 0.6.1. Whoever built one with Korvai missed these.

| | Item | Size | Notes |
| --- | --- | --- | --- |
| 1 | Files that survive a power cut, and a test for that | M | Done. [`syncFile`, `replaceText` and `forAllPowerCuts`](files.md#power-cuts). `Sync` is an effect of its own, so that no handler of `Files` breaks |
| 2 | `korvai show` to look up a name | S | Done. It reads only the source, so it works in a project that does not compile |
| 3 | A warning for errors that are dropped unseen | S | Done. `korvai check --warn` lists them. Most are right, so it is not on by itself and never fails |
| 4 | Jars from several repositories, and a `fix` for types in the parentheses of a function's parameters | S | Done |

What the [nightly run](#random-programs-every-night) and a closer look at handlers found is in this release too:

| | Item | Size | Notes |
| --- | --- | --- | --- |
| 1 | What is cancelled during a cleanup is not why a body has ended | M | Done. Four mistakes in `timeout`, `finally` and handlers, and some in the model that the random programs are compared with |
| 2 | Handlers around each other that change the same `var` [take turns](semantics.md) | M | Done. A change could be lost. A program that waits for itself by that can hang now, so the [version rules](versions.md#what-this-is-about) say when a fix may do so |

## Shorter rows

The [design](rows.md) has all steps.

| | Item | Size | Notes |
| --- | --- | --- | --- |
| 1 | `/ _` for the row of a private function | S | Done. The compiler did infer rows, but only together with the result type. All rows that the examples write in private functions can be `/ _`, and a test keeps it so. For a trial the compiler ignored every row that a private function writes, in our library and in all tests: that found functions which call each other with other types, and random programs of that kind are a test now |

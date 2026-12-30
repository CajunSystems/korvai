<h1 align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/logo/korvai-logo-dark.svg">
    <img src="assets/logo/korvai-logo.svg" alt="Korvai" width="320">
  </picture>
</h1>

A statically typed, effect-native language for the JVM, in which concurrency, actors and supervision are
ordinary effects with swappable handlers.

Korvai (கோர்வை) is how the silk weavers of Kanchipuram interlock a sari's border with its body: woven apart, joined so that
they hold as one cloth.

**[Website and docs](https://cajunsystems.github.io/korvai/)** · [Get started](https://cajunsystems.github.io/korvai/start/) · [Language tour](https://cajunsystems.github.io/korvai/tour/) · [For AI agents](https://cajunsystems.github.io/korvai/agents/)

## A program

Three customers want tea, there are two cups left, and the clerk stumbles before the first is served. This is most of
[`examples/shop.krv`](examples/shop.krv):

<!-- examples/shop.krv -->
```koka
fun main() = {
  val outcomes = stocked(2) { bank { shop(["ann", "bob", "cem"]) } }
  println("sold ${sold(outcomes)} cups to ${outcomes.size} customers")
}

fun shop(customers: List[String]): List[Outcome]
    / {Shelf, Payments, Actors, Fiber, Supervision, Clock,
      Fail[AskError]} =
  scope {
    val owner = spawn("owner") {
      supervise(OneForOne(3, 10.seconds), [
        child(clerkKey, { clerk() })
      ])
    }
    val c = findChild(owner, clerkKey, 1.second)
    send(c, Stumble)
    par(customers) { who -> ask(c, { r -> Buy(who, r) }, 2.seconds) }
  }

fun clerk(): Unit
    / {Actor[ClerkMsg], Actors, Shelf, Payments, Fail[String]} =
  match receive() {
    Buy(who, r) -> { send(r, sell(who)); clerk() }
    Stumble     -> fail("the clerk stumbled")
  }

fun sell(who: String): Outcome / {Shelf, Payments} =
  if cups() == 0 { SoldOut }
  else if charge(who, 350) { takeCup(); Bought }
  else { Declined }

effect Payments {
  charge(who: String, cents: Int): Boolean
}

fun bank[A, e](body: () -> A / {Payments | e}): A / {Clock | e} =
  handle body() with Payments {
    charge(who, cents) -> {
      Clock.sleep(20.millis)
      resume(who != "broke")
    }
  }
```

```console
$ korvai run examples/shop.krv
sold 2 cups to 3 customers
```

**What a function does is in its type.** `sell` performs `Shelf` and `Payments`, so it cannot print, wait or start anything. Leave one
out and the program does not compile:

```
error: Payments.charge performs Payments, but 'sell' allows only {Shelf}
  = fix: add Payments to the row of 'sell', or handle it here
```

**You choose what an effect means.** `bank` handles `Payments`. A test handles it in another way, without mocks and without passing anything along.

**Actors and supervision are effects too.** The clerk serves one customer after the other. When it fails, its supervisor starts it again on
the same mailbox, and no customer notices.

**Races become seeds.** Let customers take the cups themselves, as in [`examples/self-service.krv`](examples/self-service.krv), and `korvai test` finds
a schedule in which a cup is sold that is not there. The same seed always gives the same run.

The [website](https://cajunsystems.github.io/korvai/) takes the program apart line by line.

## Try it

You need JDK 25.0.3 or later, as earlier ones can [lose the wake-up of a virtual thread](https://bugs.openjdk.org/browse/JDK-8369227). There are no releases yet, so you build it:

```bash
./gradlew installDist
```

```bash
build/install/korvai/bin/korvai run examples/shop.krv
```

| Command | What it does |
| --- | --- |
| `korvai run <file>` | Runs `main` |
| `korvai test <file>` | Runs the `test` and `property` blocks. `--seed <n>` replays one seed |
| `korvai check <file>` | Only checks. `--json` prints errors and their fixes for tools, and `--deny Cluster` rejects a program with that effect |
| `korvai why Cluster <file>` | Shows the calls that lead to an effect |
| `korvai build <file>` | Makes a jar for `java -jar`, or an executable with `--native` |
| `korvai fmt <file>` | Puts a file in the standard layout |

**Status: phases 1 to 5 of the draft spec.** The language, both engines, native executables, clusters and deterministic tests work.
Programs can call the JDK and Java libraries ([guide](https://cajunsystems.github.io/korvai/calling-java/)), but Java cannot call Korvai yet. [`docs/roadmap.md`](docs/roadmap.md) says what comes next.

## Fast without `async`

The first Korvai ran each fiber on a virtual thread. A message took over 500 ns, and we wanted to know whether that was Java or the
scheduler. So we wrote [`spindle`](experiments/spindle/README.md), [Tokio](https://tokio.rs)'s scheduler in some 500 lines of Java. A message took about 10 ns.

Such a scheduler needs functions that are cut into steps wherever they can wait. In Korvai the types already say where that is,
so the compiler does it, and nobody writes `async` or `await`. On an Apple M4 Pro with 14 cores, in nanoseconds:

| | a message | an `ask` | an actor |
| --- | --- | --- | --- |
| **Korvai** | **32** | **130** | **304** |
| Korvai on virtual threads | 511 | 6,496 | 8,651 |
| Tokio | 53 | 115 | 710 |
| Plain virtual threads | 1,696 | 3,235 | 1,487 |

These are small benchmarks on one machine, and Korvai's numbers are provisional. [`docs/runtime.md`](docs/runtime.md) has all of them, what comes from Tokio, and what is different.

## Native executables

With GraalVM for JDK 25.0.3 or later in `GRAALVM_HOME`, `--native` makes an executable that needs no Java and starts in milliseconds:

```bash
build/install/korvai/bin/korvai build --native examples/cluster-work.krv
```

```bash
./cluster-work --node w1
```

`./gradlew nativeKorvai` does the same for `korvai` itself, in `build/native/korvai`. [`docs/compiler.md`](docs/compiler.md) says
when a jar is the better choice.

## Clusters

Run these in two terminals and type. The nodes find each other, and more can join:

```bash
build/install/korvai/bin/korvai run --node ann examples/cluster-chat.krv
```

```bash
build/install/korvai/bin/korvai run --node bob examples/cluster-chat.krv
```

`send`, `ask` and `watch` work between nodes as they do within one, and `spawnOn` starts an actor on another node:
`examples/cluster-work.krv` shares work that way. See [`docs/cluster.md`](docs/cluster.md) for several
machines or Kubernetes, and for what is guaranteed. `korvai cluster status` shows who is connected and who holds which name.

## Actors that cannot keep up

A mailbox is unbounded unless `spawn`, `entry` or `child` says otherwise:

```koka
val store = spawn("store", mailbox = Bounded(1000)) { serve() }
```

`send` then waits for room, on whichever node the sender is. `Bounded(1000, DropNewest)` and `Bounded(1000, DropOldest)` lose
messages instead. `sendWithin(ref, msg, 1.second)` fails with `Timeout` rather than wait longer, and `ask` counts the
wait as part of its time. Two actors that send to each other's full mailboxes wait forever, which a
deterministic run reports as a deadlock.

## Finding concurrency bugs

`forAllSeeds` tries many seeds and reports the first that fails, with a simplified schedule. Time is virtual, so a 30 minute timeout takes none.

```
FAIL  never sells a cup that is not there
      seed 0 failed: -1 cups left (at examples/self-service.krv:28:7)
      simplest schedule found, with 0 forced choice(s): ...
```

`replay("...") { seed -> ... }`, which the failure prints, keeps the schedule as a test. `Runtime.deterministic(seed).cluster(["a", "b", "c"]) { me -> ... }`
runs several nodes at once, and `partition`, `heal` and `crash` break them: see `examples/leader.krv`.

## What is where

| Path | What it is |
| --- | --- |
| `examples/` | The shop above, the spec's counter, chat room and state handler, a planted race and a planted bug (their properties fail on purpose), a leader election, a ticket office that survives crashes, a chat between nodes, and work shared between nodes |
| `src/main/resources/korvai/prelude.krv` | The standard library, including supervision, written in Korvai |
| [`site/`](site/README.md) | The website, with a guide for AI agents in [`site/content/agents.md`](site/content/agents.md) |
| `src/main/kotlin/korvai/` | Lexer, parser, name resolver, checker, compiler, interpreter and runtime |
| [`docs/spec-review.md`](docs/spec-review.md) | Problems found in the draft spec, and what the interpreter does about each |
| [`docs/compiler.md`](docs/compiler.md) | How programs become bytecode, how handlers suspend, and the limits |
| [`docs/java.md`](docs/java.md) | Calling Java: how it is declared, what is checked, and what is not built yet |
| [`docs/semantics.md`](docs/semantics.md) | What is guaranteed when things fail, are cancelled or are restarted |
| [`docs/cluster.md`](docs/cluster.md) | Clustering as easy as on the BEAM: how to run nodes, how to look at them, and what is guaranteed |
| [`docs/roadmap.md`](docs/roadmap.md) | What comes next, and what does not |
| [`docs/runtime.md`](docs/runtime.md) | How fibers and actors run, what comes from Tokio, and measurements |
| [`docs/runtime-rewrite.md`](docs/runtime-rewrite.md) | The design of the runtime, and what each step of building it found |
| [`experiments/spindle/`](experiments/spindle/README.md) | The experiment that the runtime grew out of |

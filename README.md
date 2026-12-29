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

**Status: phases 1 to 5 of the draft spec.** Programs are type- and effect-checked, then compiled to JVM bytecode
or to a native executable.
Programs can run as a cluster of nodes, on one machine or several. Concurrent programs, simulated clusters included, can
be tested on a deterministic runtime.

```koka
fun query(id: Int): Int / {Fail[String]} = if id < 0 { fail("bad id") } else { id }

fun load(id: Int): Int / {Clock} = query(id)
// error: query performs Fail[String], but 'load' allows only {Clock}
```

```bash
./gradlew installDist
```

```bash
build/install/korvai/bin/korvai run examples/counter.krv
```

`korvai test <file>` runs a file's `test` and `property` blocks. `korvai check <file>` only checks, and with `--json` prints the errors
for tools. `--deny Cluster` makes it reject a program that has that effect, and `korvai why Cluster <file>` shows the calls that lead to one. `korvai fmt <file>` puts a file in the standard layout. `korvai build <file>` makes a jar that runs with `java -jar`. `import geo.shapes.{Shape, area}` takes `pub` names from `geo/shapes.krv`, next to the file being run.
Needs JDK 25.0.3 or later: earlier ones can [lose the wake-up of a virtual thread](https://bugs.openjdk.org/browse/JDK-8369227).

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

A deterministic run depends only on its seed. `forAllSeeds` tries many and reports the first that fails, with a
simplified schedule. Time is virtual, so a 30 minute timeout takes none.

```koka
property "no lost increments" {
  forAllSeeds(10_000) { seed -> Runtime.deterministic(seed).run { concurrentIncrements() } }
}
```

```
FAIL  no lost increments
      seed 0 failed: an increment was lost (at examples/race.krv:21:3)
      simplest schedule found, with 1 forced choice(s): ...
```

`korvai test --seed <n> <file>` replays one seed, and `replay("...") { seed -> ... }`, which the failure prints, keeps the schedule as a test. `Runtime.deterministic(seed).cluster(["a", "b", "c"]) { me -> ... }`
runs several nodes at once, and `partition`, `heal` and `crash` break them: see `examples/leader.krv`.

| Path | What it is |
| --- | --- |
| `examples/` | The spec's counter, chat room and state handler, a planted race and a planted bug (their properties fail on purpose), a leader election, a ticket office that survives crashes, a chat between nodes, and work shared between nodes |
| `src/main/resources/korvai/prelude.krv` | The standard library, including supervision, written in Korvai |
| [`site/`](site/README.md) | The website, with a guide for AI agents in [`site/content/agents.md`](site/content/agents.md) |
| `src/main/kotlin/korvai/` | Lexer, parser, name resolver, checker, compiler, interpreter and runtime |
| [`docs/spec-review.md`](docs/spec-review.md) | Problems found in the draft spec, and what the interpreter does about each |
| [`docs/compiler.md`](docs/compiler.md) | How programs become bytecode, how handlers suspend, and the limits |
| [`docs/java.md`](docs/java.md) | Calling Java: how it is declared, what is checked, and what is not built yet |
| [`docs/semantics.md`](docs/semantics.md) | What is guaranteed when things fail, are cancelled or are restarted |
| [`docs/cluster.md`](docs/cluster.md) | Clustering as easy as on the BEAM: how to run nodes, how to look at them, and what is guaranteed |
| [`docs/roadmap.md`](docs/roadmap.md) | What comes next, and what does not |
| [`docs/runtime-rewrite.md`](docs/runtime-rewrite.md) | The design of the next runtime, which is being built, and its steps |
| [`experiments/spindle/`](experiments/spindle/README.md) | The scheduler that it starts from |

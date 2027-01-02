# Testing concurrency

When several things run at once, their steps mix in an order that is new each time. Often most orders are harmless, and only a few show the bug. A normal test sees whichever comes up, so it can pass for months.

Korvai can run a test so that a number decides the order:

- **A schedule** is that order: who goes on at each point where there is a choice.
- **A seed** is the number it is made from. The same program with the same seed gives the same schedule, every time and on every machine.
- **A deterministic run** is a run with a seed. `Runtime.deterministic(seed).run { ... }` starts one. Its clock is made up too, so nothing really waits.

So you try many seeds to find a bug, and one seed to see it again.

## Plant a race and find it

A race is a bug that shows only in some orders. Here `cell` is an actor that holds a number, and `add` asks for the number, then sends back a larger one. Two fibers, which are light threads, do that at once. If both ask before either has written, one of the two additions is lost:

```korvai part race.krv
{{examples/race.krv 3-28}}
```

`forAllSeeds` runs the body for seeds 0, 1, 2 and so on, and stops at the first that fails:

```console
$ korvai test examples/race.krv
FAIL  no lost increments
      seed 0 failed: an increment was lost (at examples/race.krv:21:3)
      simplest schedule found, with 1 forced choice(s):
        main     spawn 19:11, fork, fork, join
        cell     receive 8:9
        fiber 1  ask 14:11
        fiber 2  ask 14:11
...
1 passed, 1 failed
```

Read the schedule from the top: each line is a fiber and what it did before another took over. Both fibers have asked for the value before either has written it. A forced choice is a point where the order had to differ from the plain one for the test to fail. Here one is enough.

## Replay a seed

```console
$ korvai test --seed 0 examples/race.krv
FAIL  no lost increments
      seed 0 failed: an increment was lost (at examples/race.krv:21:3)
...
```

Fix the bug, run the same seed, then all of them again. A seed means another schedule once the program does something else, so to keep testing this one, copy the line that the failure ends with into a test: `replay("...") { seed -> ... }`, with the same body. If the program has changed too much for the schedule to fit, a note says so. Many passing seeds are strong evidence, not a proof.

## Make up the inputs

Inside `forAllSeeds`, `Gen` makes up values. When a run fails, the inputs are made simpler together with the schedule, as long as it still fails in the same place:

```korvai part largest.krv
{{examples/largest.krv 3-11}}
```

```console
$ korvai test examples/largest.krv
FAIL  the largest number is in the list
      seed 3 failed: found 0 (at examples/largest.krv:9:5)
      simplest inputs found:
        7:18  [-1]
      to keep it as a test: replay("3:0=1/2,1=101/201") { seed -> ... }
0 passed, 1 failed
```

One negative number is all it takes: `largest` begins with 0. The seed is only needed for `Runtime.deterministic(seed)`.

- `Gen.int(from, to)`: a number, with both ends included. Small numbers and the ends come up more often. The simplest is the one nearest to 0.
- `Gen.bool()`, `Gen.oneOf([a, b, c])`: a value of a few. The first is the simplest, and `false`.
- `Gen.string(max)`: a string of at most `max` characters, some of them awkward, such as quotes and emoji.
- `Gen.list(max) { ... }`: a list of at most `max` items, each made by the function.

For a type of your own, write a function with `Gen` in its row:

```korvai
type Order = Order(item: String, count: Int)

fun order(): Order / {Gen} = Order(Gen.oneOf(["tea", "coffee"]), Gen.int(1, 10))
```

`replay` and `--seed` repeat the inputs too.

## Skip the waiting

In a deterministic run the clock is only a number. It jumps to the next timer once every fiber waits. A test of a thirty minute timeout takes no time:

```korvai test
test "a long timeout takes no time" {
  val waited = Runtime.deterministic(seed = 42).run {
    val start = Clock.now()
    receiveWithin(30.minutes)
    Clock.now() - start
  }
  assert(waited == 1800.seconds)
}
```

```output
ok    a long timeout takes no time
1 passed, 0 failed
```

Only waiting takes time there. However long a computation is, the clock of the run stands still, so measure speed without it.

If every fiber waits and there is no timer, the run fails and names what each of them waits for. That is a deadlock.

## Cut the power

What a program writes to a file is not on the disk at once. If the power goes, the last seconds can be lost, or a part of them. `forAllPowerCuts` tries that: it runs its body again and again, and cuts the power before and after each change to the disk. `untilCut` is the program until then, and `afterCut` is the next start, with what is left of the files:

```korvai test fails pay.krv
effect Bank { pay(): Unit }

fun order(): Unit / {Files, Bank, Fail[FileError]} =
  if fileInfo("log") == None {
    appendText("log", "paying\n")
    pay()
  }

property "never pays twice" {
  forAllPowerCuts { disk ->
    var paid = 0
    handle {
      disk.untilCut { order() }
      disk.afterCut { order() }
    } with Bank { pay() -> { paid = paid + 1; resume(()) } }
    assert(paid <= 1, "paid ${paid} times")
  }
}
```

```output
FAIL  never pays twice
      the power went at the end, and what was not synced is lost: paid 2 times (at pay.krv:16:5)
0 passed, 1 failed
```

The program wrote down that it pays, and paid. But the log was not on the disk yet, so after the cut it did not know, and paid again. Waiting for the disk before it pays helps:

```korvai test
effect Bank { pay(): Unit }

fun order(): Unit / {Files, Sync, Bank, Fail[FileError]} =
  if fileInfo("log") == None {
    appendText("log", "paying\n")
    syncFile("log")
    pay()
  }

property "never pays twice" {
  forAllPowerCuts { disk ->
    var paid = 0
    handle {
      disk.untilCut { order() }
      disk.afterCut { order() }
    } with Bank { pay() -> { paid = paid + 1; resume(()) } }
    assert(paid <= 1, "paid ${paid} times")
  }
}
```

```output
ok    never pays twice
1 passed, 0 failed
```

- **Say what must never happen.** That it pays exactly once is more than a program can promise: if the power goes between the two lines, nobody knows whether it has paid.
- **`replaceText(path, text)`** is for a file that is there already, as a write can be cut off half way.
- **`files = emptyMap().put("config", "a".toBytes)`** are on the disk at the start.
- **The body has to do the same each time.** Put what depends on time or several fibers into a deterministic run.

[Power cuts](https://github.com/CajunSystems/korvai/blob/main/docs/files.md#power-cuts) has all that can be lost, and what this leaves out.

## Break a cluster

`Runtime.deterministic(seed).cluster(names)` runs the body once for each node, connected by a network with random delays. A node is one running copy of the program, and here all of them are in one process. `partition` cuts the link between two nodes, `heal` joins it again, and `crash` ends a node:

```korvai part
{{examples/leader.krv 32-53}}
```

```console
$ korvai test examples/leader.krv
ok    every node agrees on the leader after a partition
1 passed, 0 failed
```

From 0.6 on, `stop(node)` asks a node to end, as a deploy does, and `restart(node)` starts it again. `cluster(names, storm = 60.seconds)` makes up the faults: for that long links break, nodes crash, start again or freeze for a while, and clocks disagree. If the test fails, the report has only the faults that it takes. See [Storms](cluster.md#storms).

[What the simulation leaves out](cluster.md#what-the-simulation-leaves-out) lists the differences from real nodes.

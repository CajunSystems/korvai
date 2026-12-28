# Testing concurrency

A deterministic run depends only on its seed. The same seed gives the same schedule every time, and time is virtual, so nothing really waits.

## Plant a race and find it

`add` reads a cell and then writes it, so another fiber can get in between:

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
        fiber 1  sendWithin
        fiber 2  sendWithin
...
1 passed, 1 failed
```

Read the schedule from the top: each line is a fiber and what it did before another took over. Both fibers have asked for the value before either has written it.

## Replay a seed

```console
$ korvai test --seed 0 examples/race.krv
FAIL  no lost increments
      seed 0 failed: an increment was lost (at examples/race.krv:21:3)
...
```

Fix the bug, run the same seed, then all of them again. A seed means another schedule once the program does something else, so to keep testing this one, copy the line that the failure ends with into a test: `replay("...") { seed -> ... }`, with the same body. If the program has changed too much for the schedule to fit, a note says so. Many passing seeds are strong evidence, not a proof.

## Skip the waiting

The clock jumps to the next timer once every fiber waits. A test of a thirty minute timeout takes no time:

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

If every fiber waits and there is no timer, the run fails and names what each of them waits for. That is a deadlock.

## Break a cluster

`Runtime.deterministic(seed).cluster(names)` runs the body once for each node, connected by a network with random delays. `partition`, `heal` and `crash` break it:

```korvai part
{{examples/leader.krv 32-53}}
```

```console
$ korvai test examples/leader.krv
ok    every node agrees on the leader after a partition
1 passed, 0 failed
```

[What the simulation leaves out](cluster.md#what-the-simulation-leaves-out) lists the differences from real nodes.

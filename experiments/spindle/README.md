# spindle

**This is the prototype, kept for its measurements.** The library made from it is [Spindle](https://cajunsystems.github.io/spindle/), in [a repository of its own](https://github.com/CajunSystems/spindle). Use that one.

A Tokio-style task scheduler for the JVM, in about 500 lines of Java with no dependencies. It was written in the
`actor-perf` benchmark suite to answer one question: is the JVM's actor overhead due to Java, or to the
virtual-thread scheduler? (It's the scheduler.) It is the starting point for the Korvai runtime rewrite described in
[`docs/runtime-rewrite.md`](../../docs/runtime-rewrite.md).

It's a prototype: correct under the stress test below, but with no I/O and no blocking-call pool.

**Since then it has grown a spike**, step 0 of that document: tasks that run code as Korvai's compiler would generate it, with timers, `ask`,
cancelling and handlers. The document says [what came out](../../docs/runtime-rewrite.md#12-what-step-0-found). The rest of this page, apart from
the tables of files and scenarios, is about spindle as it was before.

## Build and run

JDK 21 or later. `Fiber` uses `jdk.internal.vm.Continuation`, so both compiling and running need
`--add-exports java.base/jdk.internal.vm=ALL-UNNAMED`. The scripts pass it.

**With only a JDK:**

```bash
./build.sh
```

```bash
./build.sh stress 14 60
```

```bash
MODE=default ./build.sh bench
```

```bash
MODE=single ./build.sh fiberBench
```

```bash
MODE=default ./build.sh spike
```

`DEPTH=10` puts the `receive` of the ponger 10 calls further in, and `EMIT=50000` measures operations on a handler instead.

**With Gradle** (no wrapper is included; use any recent Gradle):

```bash
gradle stress --args="14 60"
```

```bash
MODE=default gradle bench
```

`stress` takes workers, seconds and an optional seed, and turns on the double-poll assertion (`-ea:spindle...`).

**Benchmark settings** come from environment variables, the same ones the `actor-perf` suite uses:

| Variable | Values | Default |
|---|---|---|
| `MODE` | `single` (one worker) or `default`/`multi` (one per core) | `default` |
| `BENCH` | `ping_pong`, `fan_in`, `spawn`, `ask`, `pairs` (comma-separated), or `all` | `all` |
| `SCALE` | size multiplier | `1.0` |
| `WARMUP` | unmeasured runs | `3` |
| `ITERS` | measured runs | `5` |

Output is CSV: `framework,mode,bench,messages,median_ms,min_ms,max_ms,msgs_per_sec,cpu_ms`.

## Files

| File | What it is |
|---|---|
| `spindle/Task.java` | A unit of work: `poll()` returns READY, PENDING or YIELD. Holds the state word and `wake()`. |
| `spindle/Spindle.java` | The runtime: workers, the global injector queue, the rules for waking idle workers. |
| `spindle/Worker.java` | One platform thread: where it looks for work, the LIFO slot, stealing, parking. |
| `spindle/LocalQueue.java` | A worker's run queue: a 256-slot ring, the owner pushes and pops, others steal half. |
| `spindle/Mailbox.java` | Unbounded MPSC queue (Vyukov): one atomic swap per send. |
| `spindle/Actor.java` | An actor as a task: drains its mailbox, up to 128 messages per poll. |
| `spindle/Oneshot.java` | A one-value channel polled like a future: what `ask` replies through. |
| `spindle/Fiber.java` | A direct-style actor: its body calls `receive()` and runs as a JDK continuation. |
| `bench/SpindleBench.java` | The five benchmark scenarios with `Actor`s, the ask loop as a hand-written state machine. |
| `bench/SpindleFiberBench.java` | The same scenarios with `Fiber`s. |
| `spindle/Coro.java` | A fiber with a mailbox that runs compiled code: starts it, and resumes its frames. `send` and `receive`. |
| `spindle/Ctx.java`, `Frame.java`, `Wait.java` | What compiled code gets passed, what a paused function leaves behind, and what a paused task waits for. |
| `spindle/Handler.java` | A handler whose clauses do not end in `resume`. |
| `spindle/Timers.java`, `Sleep.java`, `Ask.java` | A timer wheel per worker, and the two that use it. |
| `bench/Compiled.java` | What the compiler would make of `context/bench.krv` and a few more functions, written by hand. |
| `bench/SpikeBench.java` | The five scenarios with that code. |
| `bench/SpindleStress.java` | Randomized stress test. |
| `bench/Harness.java` | Shared by the benches: environment variables, sizes, timing, CSV. From `actor-perf`. |
| `results/` | Benchmark results from `actor-perf` (see below), and `tokio_bench.rs.txt`, the Tokio baseline those were compared against. |
| `context/` | Notes the design document cites: profiles of Korvai's costs (`korvai-single.md`, `rerun-20261229.md`), two earlier briefs (`probe-fix-brief.md`, `spindle-port-brief.md`), why Cajun's `ask` slowed down (`cajun-ask.md`), and the Korvai benchmark program (`bench.krv`). |

## How it works

**Workers.** `new Spindle(n)` starts `n` daemon platform threads. Each repeats: find a task, poll it, repeat; park
when there is nothing.

**Where a worker looks for work, in order** (`Worker.next`, `Worker.steal`):

1. Every 61st time, the global injector first, so it can't be starved.
2. The LIFO slot.
3. Its own `LocalQueue`.
4. The injector.
5. Other workers' queues, starting at a random one, taking half of what's there.

**The LIFO slot** (`Worker.scheduleLocal`). A task woken by code running on worker W goes into W's LIFO slot. The task
already there moves to W's queue. So when A sends to B, B runs next on the same core while the message is still in
cache. That makes request/reply cheap and keeps a conversation on one core. Other workers can't steal from the
slot. After 3 LIFO polls in a row, the task goes to the back of the queue instead, so two chatty tasks can't starve
the rest.

**Local queue** (`LocalQueue`). A ring of 256. Only the owner pushes. The owner pops and thieves steal, both from the
head with a CAS on a 64-bit counter that never wraps, so a thief that read a stale slot always fails its CAS (no ABA).
When the ring is full, the owner moves the older half to the injector.

**Waking idle workers** (`Spindle.notifyParked`, Tokio's rules):

- A worker is woken only if no other worker is already searching for work. That searcher will find the new work.
- At most half the workers search at once.
- A woken worker starts as a searcher. When the last searcher finds work, it wakes another, so new work keeps
  spreading.
- Pushing to the LIFO slot doesn't wake anyone; moving a task into the queue does.

**Parking without losing a wake-up** (`Worker.park`). A worker stops searching, adds itself to the idle list, then
looks at every queue once more before it parks. A producer pushes its task and then reads the searcher and idle
counts. Both sides write and then read sequentially consistent (volatile) variables, so one of them always sees
the other.

**Budget.** An actor handles at most 128 messages per poll, then returns YIELD and goes to the back of the queue
(Tokio's coop budget).

## Invariants: what keeps it correct

1. **A task is in at most one queue, and polled by one thread at a time.** The state word enforces it:

   | From | Event | To |
   |---|---|---|
   | IDLE | `wake()` (CAS) | SCHEDULED, and the task is pushed to a queue. Only this transition schedules. |
   | SCHEDULED | a worker takes it | RUNNING |
   | RUNNING | `wake()` (CAS) | NOTIFIED. The wake-up isn't lost: the task is polled again. |
   | RUNNING | `poll()` returns PENDING (CAS) | IDLE |
   | NOTIFIED | `poll()` returns PENDING | SCHEDULED, and the task goes back into a queue |
   | RUNNING | `poll()` returns YIELD | SCHEDULED, back of the queue |
   | RUNNING | `poll()` returns READY | DONE; later wakes are ignored |

   `-ea:spindle...` turns on an assertion in `Task.run` that fails if two threads poll one task at once.

2. **A sent message is never stranded in the mailbox of an idle actor.** The sender links the node (a volatile
   write), then reads the state in `wake()`. The actor sets RUNNING (a volatile write), then reads the mailbox. Both
   must be sequentially consistent, not release/acquire: it is a store-then-load on both sides. That's why
   `Mailbox.Node.next` is `volatile`.

3. **Owner-only operations** (`LocalQueue.push`, `pop`, the LIFO slot) run only on the worker's own thread.
   `Spindle.schedule` finds that worker from `Thread.currentThread()`. **The exception is fibers:** see below.

4. **`Oneshot`**: `complete` writes the value and then reads the waiter. `poll` writes the waiter and then reads the
   value. One side always sees the other. A spurious extra wake-up is harmless.

## Fibers and the JIT hazard

`Fiber` runs a direct-style body as a `jdk.internal.vm.Continuation`. `receive()` yields the continuation when the
mailbox is empty, and the task returns PENDING. It is a virtual thread with spindle's scheduler.

**A fiber can yield on one worker and resume on another. C2 assumes `Thread.currentThread()` doesn't change within
a compiled method.** That holds for virtual threads, whose `currentThread()` is the virtual thread itself, but not
for raw continuations on platform threads. Once `tell()` was inlined into a fiber's loop, it reused the worker it
read before the yield. It pushed into that worker's owner-only queue from another thread, and tasks were
duplicated (`IllegalStateException: Mounted!!!!`). `-XX:CompileCommand=dontinline,spindle.Spindle::schedule` made it
go away, which confirmed the cause.

**The fix:** `Task.carrier` holds the worker that is polling the task, set before every poll. Inside a fiber, send
with `Fiber.send()` and reply with `Fiber.complete()`. They pass `carrier`, read from the heap after the last yield,
instead of calling `currentThread()`. **Never call `tell()` or `Oneshot.complete()` from inside a fiber.** The same
applies to anything thread-keyed: `ThreadLocal`, `ReentrantLock` ownership, `synchronized`, `Thread.interrupted`.

## Tests

`bench/SpindleStress.java <workers> <seconds> [seed]` runs random scenarios of random size. Each targets a
race-prone path and checks exact delivery:

| Scenario | What it targets | What it checks |
|---|---|---|
| `mesh` | Messages hop between random actors until their TTL runs out: LIFO slot, stealing, queue overflow, wakes while running | the exact delivery count, with no extra deliveries afterwards |
| `fanIn` | Producers that are actors (sending in chunks, so they yield) and plain outside threads, all sending to one sink | per-producer FIFO order, and every message exactly once |
| `askStorm` | Up to 64 concurrent askers on one counter | the replies sum to 1 + 2 + … + n |
| `idleWakeups` | An outside thread sends, waits, and sleeps so the workers park | no lost wake-ups (a hang fails it) |
| `spawnTree` | Wide, deep trees of spawned actors: overflow into the injector | the leaf count |
| `pingPongs` | Compiled pairs that pause some calls in | both ends finish |
| `askTimers` | Asks with timers: answered, never answered, the actor ends, or answer and timer race | each ends in exactly one way, never too early, and the replies sum up |
| `cancels` | Cancelling tasks that wait inside a `try`, whose `finally` waits as well | each cleanup runs once, to its end |
| `deep` | Recursion up to 200,000 deep that pauses at the bottom | the result |
| `handlers` | Clauses that go on after `resume` or do not resume, over a body that waits, and is cancelled | the result, and that the body's cleanup runs once and first |

A scenario still unfinished after 30 s fails as a hang. Results:

- **60 s each** at 1, 2, 3, 4, 14 and 64 workers, and at 14 workers with only the C1 compiler: 14,293 scenarios
  passed.
- **After the fiber fix, with assertions:** 3,180 more passed.

The stress test covers `Actor`, not `Fiber`. The fiber benchmarks ran clean with assertions in both modes.

## Benchmark results

The virtual threads here are those of JDK 21. JDK 25 closes much of the gap: see [Spindle's measurements](https://github.com/CajunSystems/spindle#speed).

All runs on an Apple M4 Pro (14 cores), JDK 21.0.8. Korvai ran on JDK 25 GA past its version check, so its numbers
are provisional. Raw data is in `results/`: the Tokio column is from `results-20261229-133132-combined.csv`, the rest from `results-20261229-135817.csv`. Nanoseconds per message (or per actor, per request), with cores kept
busy in brackets:

| | tokio | jdk (virtual threads) | Korvai | spindle_fiber | spindle |
|---|---|---|---|---|---|
| ping_pong, one thread | 23 | 185 (1.0) | 607 (1.0) | 123 (1.0) | 13 (1.0) |
| ping_pong, all cores | 40 | 1533 (3.3) | 657 (4.9) | 122 (1.0) | 10 (1.0) |
| ask, all cores | 86 | 2945 (3.4) | 6529 (5.6) | 246 (1.0) | 27 (1.6) |
| spawn, all cores | 671 | 1259 (9.2) | 7551 (7.6) | 213 (12.9) | 286 (13.0) |
| pairs, all cores | 19 | 45 (11.9) | 149 (12.7) | 31 (12.8) | 4 (12.1) |

**Why spindle beats this Tokio baseline:** the baseline isn't a lighter design, it's a different one. In
`tokio_bench`, a channel and a task are separate objects, and each message pays for a semaphore permit, a ready bit,
an `AtomicWaker` wake and task refcounts: about 6–8 atomic operations. A spindle actor *is* its task, so a message
costs one atomic swap and at most one CAS. Turning off Tokio's I/O driver didn't change its numbers.

**A continuation switch costs about 110 ns.** That's why spindle_fiber is about 10× slower than spindle's
hand-written state machines.

## Known gaps

- No I/O reactor, no pool for blocking calls.
- A task that runs for long holds up the one in the LIFO slot and the timers of its worker, even if others are idle.
- A handler that blocks the thread stalls its whole worker.
- No supervision, no bounded mailboxes.
- Default-mode `spawn` keeps 13 cores busy for about 3 µs of CPU per actor: woken workers search, find nothing, and
  park, again and again (Tokio's rule "the last searcher wakes another" with short bursts). Worth tuning.
- Noisy rows (most spindle rows vary 1.1–1.5× between fastest and slowest sample): single-mode `spawn` (up to 4×) and
  `fan_in` (3×), default-mode `pairs` (2×).

# Brief: run Korvai's live runtime on spindle fibers

This brief is for a coding agent working in CajunSystems/korvai at `main` `acda89a`. The measurements come from
`~/actor-perf`, on an Apple M4 Pro (14 cores). Korvai ran on JDK 25 GA with `KORVAI_ALLOW_OLD_JDK=1`, and the rest
ran on JDK 21.0.8. Korvai asks for 25.0.3+, so treat its absolute numbers as provisional.

## Goal

Replace the JDK's virtual-thread scheduler under Korvai's **live** runtime with spindle, a Tokio-style scheduler.
Each Korvai fiber and actor becomes a JDK continuation that spindle schedules. Korvai programs, the compiler and
the deterministic simulation stay as they are.

The aim is multi-core cost. Today Korvai gets its multi-core latency by spinning across cores: ping_pong keeps
4.9 cores busy, and `ask` keeps 5.6 cores busy and takes 6.5 µs. Spindle keeps the two sides of a conversation
on one core instead.

**Not the goal:**

- **Single-carrier speed.** The estimate below is 3–10% there. For that, land `probe-fix-brief.md` first.
- **Tokio-class numbers** (10–30 ns per message). They need the compiler to turn actor code into state
  machines, which is out of scope here.

## What spindle is

`~/actor-perf/cajun-bench/src/main/java/spindle/` is about 500 lines of Java with no dependencies. Copy it into
Korvai as a package. It has:

- **Workers:** one platform thread per core.
- **Run queues:** each worker has a 256-slot ring that other workers steal half of when idle, plus a global
  queue for tasks submitted from outside.
- **LIFO slot:** the task a worker just woke runs next on the same core, at most 3 times in a row.
- **Idle workers:** Tokio's rules. At most half the workers search for work, and a sleeping worker is woken
  only when nobody is already searching.
- **Budget:** a task gives up its worker after 128 messages.
- **Tasks:** a task returns READY, PENDING or YIELD. Its state word (IDLE, SCHEDULED, RUNNING, NOTIFIED, DONE)
  stops a wake-up from being lost or double-scheduled.
- **`Fiber`:** a task that runs a `jdk.internal.vm.Continuation`. `receive()` and `await()` yield the
  continuation when there's nothing to take.

**Testing:**

- **Stress test:** `bench/SpindleStress.java` passed 14,293 random scenarios at 1–64 workers and with C1 only.
  It checks for lost, duplicated and reordered messages and for hangs.
- **Assertion:** `-ea:spindle...` turns on a check in `Task.run` that fails if two threads poll one task at once.

**Not in spindle yet:** an I/O reactor, timers, and a pool for blocking calls. Step 5 adds timers.

## Measured

Nanoseconds per operation, with the cores kept busy in brackets. Source: `~/actor-perf/results/results-20261229-135817.csv`.

| | jdk baseline | korvai (`acda89a`) | spindle_fiber |
|---|---|---|---|
| ping_pong, single | 185 (1.0) | 607 (1.0) | 123 (1.0) |
| ping_pong, default | 1533 (3.3) | 657 (4.9) | 122 (1.0) |
| ask, single | 338 (1.0) | 2740 (1.0) | 256 (1.0) |
| ask, default | 2945 (3.4) | 6529 (5.6) | 246 (1.0) |
| spawn, default | 1259 (9.2) | 7551 (7.6) | 213 (12.9) |

`spindle_fiber` (`bench/SpindleFiberBench.java`) writes actors the way Korvai does: direct-style bodies that
call `receive()`. A continuation switch costs about 110 ns whatever the mode.

## Expected result (an estimate, not a measured port)

On one carrier, Korvai's cost splits into a virtual-thread switch (the jdk baseline) and Korvai's own work. The
estimate keeps Korvai's own work and swaps the switch for spindle_fiber's:

| | Korvai today | Korvai on spindle (estimate) |
|---|---|---|
| ping_pong, single | 607 ns | ~545 ns |
| ask, single | 2.74 µs | ~2.66 µs |
| ping_pong, default | 657 ns, 4.9 cores | ~545 ns, ~1 core |
| ask, default | 6.53 µs, 5.6 cores | ~2.7 µs, ~1 core |
| spawn, default | 7.55 µs | ~3.0 µs |

`probe-fix-brief.md` (plain-load stack check, plus waiting for a time instead of a fixed count) takes about
another 210 ns off ping_pong. The two changes are independent.

**Stop condition:** if `ask` in default mode isn't at or below 4 µs after step 4, stop and report, before
steps 5–7.

## The hazard that shapes the design

A fiber can yield on one worker and resume on another. **C2 assumes `Thread.currentThread()` doesn't change
within a compiled method.** That's true for virtual threads, whose `currentThread()` is the virtual thread itself,
but false for raw continuations on platform threads. `Coroutine.java` already says this: "It has to stay on one
thread, because compiled code may remember which thread it is on."

Spindle hit it: once `tell()` was inlined into a fiber's loop, sends after a migration pushed into the previous
worker's owner-only queue, and tasks were duplicated (`IllegalStateException: Mounted!!!!`).
`-XX:CompileCommand=dontinline,spindle.Spindle::schedule` made it go away. The fix passes the worker explicitly:
`Task.carrier` is set before each poll and read from the heap after each yield (`Fiber.send`, `Fiber.complete`).

For Korvai, this means three rules inside a fiber:

1. **No `ThreadLocal`.** `Worker.current` and `Simulation.local` are thread-locals. Take the worker from `Ctx.worker`,
   which Korvai already passes to effect operations, or from the running fiber.
2. **Never yield while holding a lock owned by a thread.** That covers `runtimeLock` (a `ReentrantLock`) and
   `synchronized`. A second fiber on the same worker would pass `isHeldByCurrentThread` and walk into the critical
   section. Korvai's comment says the lock is "never held while Korvai code runs". Make it an assertion.
3. **Treat thread-keyed JDK APIs across a yield as unsafe.** That includes `ReentrantLock`, `Thread.interrupted`,
   `LockSupport.park` and `ThreadLocal`. Use them only in code that can't span a yield, or replace them.

## Steps

Put everything behind `KORVAI_SCHEDULER=spindle`, off by default. The simulation (`Simulation.kt`) and native
images keep today's path: GraalVM native images don't have `jdk.internal.vm.Continuation`, and `Coroutine.AVAILABLE`
already handles its absence.

1. **Bring spindle in.** Copy the package, including `Fiber`, `SpindleStress` and the `Task.run` assertion. Create
   worker threads with the stack size Korvai runs with (`-Xss16m`, through the `Thread` constructor's `stackSize`):
   fibers run on the worker's own stack, so `StackRoom.ensure` stays valid.

2. **Launch fibers.** In live mode, `launch`, `launchPart` and `ActorCell.start` (`Simulation.kt:335–350`,
   `Runtime.kt`) start a `Fiber` on spindle instead of `Thread.startVirtualThread`.

3. **Remove the thread-locals from fiber code.** There are 12 uses of `Worker.current`: `Effects.kt:200`;
   `Natives.kt:159, 175, 228, 299`; `Runtime.kt:32, 122, 617`; `Simulation.kt:160, 336, 342, 348`. Make each one
   read the running fiber's `Worker` (a field on the fiber, set before every resume), or `ctx.worker`. Keep the
   `ThreadLocal` path for simulation and native.

4. **Waiting.** `CancelToken.await` and `awaitLive` (`Runtime.kt:122–185`) park with `LockSupport.park` today. In
   fiber mode:
   - Register on the `WaitQueue`, release `runtimeLock`, then yield the fiber.
   - `signal()` wakes the fiber with the explicit worker, like `Fiber.send`.
   - `ActorCell.put` (`Runtime.kt:522`) and `wake` (`:531`) wake the receiver the same way. Keep the busy flag's
     "say so, then look once more" ordering.
   - Drop `pollAgain`'s `Thread.yield()` loop (`Runtime.kt:615`, `YIELDS`). The LIFO slot does its job without
     spinning. With one worker, yield the fiber once instead (return YIELD).
   - Measure here against the stop condition.

5. **Timers.** `receive` with a timeout and `ask(.., 5.seconds)` use `parkNanos` with a deadline today.
   - Add a hashed timer wheel per worker, checked when a worker parks and every 61 ticks. A worker with a
     deadline parks with a timeout.
   - Cancelling a timer must remove it at once. Cajun's `ask` slowed down because cancelled timeouts piled up
     (`~/actor-perf/results/profile/cajun-ask.md`).
   - Every `ask` arms and cancels one, so make that cheap: no allocation beyond the entry, no lock.

6. **Yields and blocking calls.**
   - Replace `Thread.yield()` in `Effects.kt:452` (the `RESUMES_ON_STACK` trampoline) and `Natives.kt:435`
     (`Fiber.yield`) with a fiber yield. Freezing the continuation moves frames to the heap, as a virtual thread's
     yield does, so the trampoline keeps working. Test it with the deep-resume cases.
   - Blocking Java calls (`foreign`, `Runtime.kt`; `{Java}` externs) would stall a whole worker. Run them on a
     blocking pool and wait on a `Oneshot`. Plain virtual threads are fine for that pool. Which calls count as
     blocking is a decision for the maintainers (see below).
   - Leave `LiveCluster` and `ClusterHome` threads (their `Thread.sleep`s) on their own threads, outside spindle.

7. **Handlers.** A handler's `Coroutine` is a continuation nested inside the fiber's, with its own scope. Its
   `suspend()` yields only the inner scope. When a body inside a handler has to wait for a message, it must yield
   spindle's scope, which suspends both. Check that `Coroutine.run()` from a fiber that later migrates resumes
   correctly. Rule 1 above applies to the handler's frames too.

## Verification

- Korvai's suite with `KORVAI_SCHEDULER=spindle`: all 29 `ActorTest` cases and the rest. 26 tests can't write to
  the temp folder in the sandbox; check those on a normal machine.
- `SpindleStress` at 1, 2, 14 and 64 workers, with `-ea:spindle...`.
- Push the JIT hazard: run the suite and `bench.krv` at 64 workers (heavy migration) with `-XX:-TieredCompilation`
  (straight to C2) and with `-Xcomp`.
- Assert `!runtimeLock.isHeldByCurrentThread` before every fiber yield.
- Run the suite in `~/actor-perf`:

  ```bash
  KORVAI_DIR=<checkout> ONLY=jdk,korvai,spindle_fiber ./run.sh
  ```

  Compare default-mode `ask` and `spawn` and the cores kept busy against the table above. Also run
  `MODES=single`; there it should not be slower.

## Decisions for the maintainers

- **Blocking Java calls:** offload every `{Java}` call (safe, but adds a hand-off to cheap calls), or only
  those marked blocking (fast, but a mistake stalls a worker). Tokio chose to mark them (`spawn_blocking`).
- **A pluggable virtual-thread scheduler:** check whether the target JDK offers one. This work didn't check. If it does, spindle's scheduling rules on real virtual threads would avoid the hazard above
  entirely (`currentThread()` stays the virtual thread) and keep blocking calls safe. It would be the better route.
- **Default on or off,** once it passes.

## Files in `~/actor-perf`

- `cajun-bench/src/main/java/spindle/`: the runtime (`Task`, `Worker`, `LocalQueue`, `Spindle`, `Mailbox`,
  `Actor`, `Oneshot`, `Fiber`)
- `cajun-bench/src/main/java/bench/SpindleFiberBench.java`, `SpindleBench.java`, `SpindleStress.java`
- `README.md`: the "spindle" sections
- `results/results-20261229-135817.csv`: the table above
- `results/profile/korvai/rerun-20261229.md`, `korvai-single.md`, `probe-fix-brief.md`: Korvai's own costs

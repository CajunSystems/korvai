# Brief: make Korvai's stack check use plain loads, without the all-cores regression

This brief is for a coding agent working in CajunSystems/korvai at `main` `acda89a` (after PR #40, #41 and #42).
The measurements come from `~/actor-perf`, an Apple M4 Pro (14 cores) on JDK 25 GA. Korvai asks for 25.0.3+,
so treat absolute numbers as provisional. The differences between variants were measured on the same JDK and
machine.

The work is two changes that must land together:

1. `StackRoom.ensure` uses plain loads instead of volatile loads. This is a big single-carrier win.
2. On the JVM, `pollAgain` waits for a *time*, not a fixed number of yields, when there is more than one
   carrier. Without this, change 1 doubles all-cores ping_pong latency and nearly triples its CPU.

## 1. The stack check: plain loads

### Problem

`src/main/java/korvai/StackRoom.java`: `ensure(frames)` recurses `frames` times. Each frame keeps 125 `long`
locals alive across the recursive call, so the JIT can't shrink the frame and the stack gets reserved. Every
local is initialised from `private static volatile long zero`. That is 125 volatile loads per frame and about
13 frames per check. On ARM each volatile load is a load-acquire (`ldar`), which orders against everything
after it.

JFR on one carrier, before PR #40: `ensure` and its callees took 66% of ping_pong samples, 78% of ask and 49%
of spawn. After PR #40 and the group fix, they still took 59% of ping_pong and 71% of ask.

### Fix

Read each local from its own element of a `static final long[]` of zeros:

```java
/**
 * Zeros as well. Each local reads its own element with a plain load: no compiler can prove two elements equal, nor
 * load one again after the call, which might have written it, so each stays a value of its own across the call, as a
 * volatile read would, without the ordering that a volatile read costs on every load.
 */
private static final long[] Z = new long[125];

static long ensure(int frames) {
    if (frames == 0) return zero;
    long
        v0 = Z[0], v1 = Z[1], v2 = Z[2], /* ... */ v124 = Z[124];
    long below = ensure(frames - 1);
    // unchanged: if (below == 0) return 0; return v0 + v1 + ... + v124;
}
```

Keep `zero` for the `frames == 0` return. The array is `final`, but its elements aren't constants. A call
could write any element, so the JIT has to keep each value in the frame across the recursive call. Only the
cost of ordering goes away.

The full patch is `stackroom-plain-loads.patch` next to this file. It applies cleanly to `acda89a`
(`patch -p1`).

### Effect on one carrier (`-Djdk.virtualThreadScheduler.parallelism=1`)

These are measured in one session, side by side.

| scenario | `main` acda89a | + plain loads | change |
|---|---|---|---|
| ping_pong (per message) | ~600 ns | 401 ns | −33% |
| ask (per request) | 2.76 µs | 1.73 µs | −37% |
| pairs (per message) | ~645 ns | 432 ns | −33% |
| spawn (per actor) | 3.2 µs | 1.94 µs | −39% |
| fan_in | 20 ns | 20 ns | no change |

The plain JDK baseline (virtual threads with a `LinkedBlockingQueue`) is 194 ns, 361 ns, 191 ns and 288 ns.
With the fix, Korvai's cost over it drops from 3.2× / 7.8× / 3.5× / 10.9× to 2.1× / 4.8× / 2.3× / 6.7×.

## 2. Why it can't land alone: the wait on many carriers

### Problem

`Mailbox.pollAgain` (`Runtime.kt`, around line 615) makes `YIELDS = 4` calls to `Thread.yield()` and polls the
queue after each, before the actor parks. PR #41 added a time budget, `PATIENCE = 10_000` ns, but only
`if (isNative)`. On a JVM it is still exactly 4 yields.

A count of yields stands in for a length of time, and that length depends on how fast everything else on the
path is. The plain-load fix makes each yield round cheaper. Then the 4 yields end before the reply arrives,
and the actor parks more often. Each park and unpark hands the virtual thread between carriers, which is the
expensive part on the JVM.

These are default-mode ping_pong runs, with one carrier per core. Parks are `jdk.ThreadPark` events per
message.

| variant | wall (CPU) per message | parks per message |
|---|---|---|
| `main` before PR #40 | 521–628 (1.5–2.2 µs) ns | 0.07 |
| `main` acda89a | 602–770 (2.8–4.0 µs) ns | 0.28 |
| acda89a + plain loads | **1,390 (10.6 µs) ns** | **0.59** |
| PR #40 + plain loads, `YIELDS = 8` | 1,281–1,483 (10–11 µs) ns | 0.60 |

`YIELDS` 8 → 4 didn't change the outcome. The count was never the variable that mattered. Even without the
plain-load fix, acda89a already parks four times as often as old `main` and uses about 1.3–2.7× the CPU per
ping_pong message, because PR #40 already made the path faster.

### Suggested fix (not yet tested)

Choose the wait from the number of carriers:

- **One carrier** (`jdk.virtualThreadScheduler.parallelism == 1`): keep a small fixed number of yields.
  Nothing else can deliver the reply while this thread holds the carrier, so yielding is the only way to
  let it run, and a time budget would only add delay.
- **More than one carrier**: use PR #41's `PATIENCE` loop on the JVM too. Yield and poll until about
  10 µs have passed, then park. 10 µs is the value PR #41 chose for native; check it on the JVM, as 3 µs was
  too short for `ask` on 4 cores there. Read `System.nanoTime()` once per few yields, not on every one.

Read the carrier count once, at startup. Take it from the `jdk.virtualThreadScheduler.parallelism` system
property if set, else `Runtime.getRuntime().availableProcessors()`, which is the JDK's default. Keep the
existing `if (Worker.current.sim != null) return null` early exit for simulations.

## How to verify

1. Korvai's own tests. The stack-room test is "the stack check reserves as much as 256 small calls", and it
   passed with the plain-load patch. Run `ActorTest` (29 cases) too. In a sandbox that blocks the system
   temp folder, about 26 tests in `LiveClusterTest`, `CompilerTest`, `ShrinkTest`, `FormatTest`,
   `ClusterProcessTest` and `JavaTest` fail on `main` as well. They aren't caused by these changes.
2. Benchmark it with `~/actor-perf`, both modes, and compare against `main` run in the same session, since
   machine state shifts results by 25–35% between sessions:

   ```bash
   KORVAI_DIR=vendor/<checkout> KORVAI_ALLOW_OLD_JDK=1 ONLY=korvai,jdk MODES="default single" ./run.sh
   ```

   (`KORVAI_ALLOW_OLD_JDK=1` is needed only on JDKs older than 25.0.3, and only with the local override in
   `requireJdk`.)
3. Success means:
   - single-mode ping_pong, ask and pairs about 33–37% below `main`, and spawn about 39% below
   - default-mode ping_pong no slower than `main`'s 600–770 ns, with CPU per message and parks per message
     at or below `main`'s (about 3–4 µs and 0.28)
4. To count parks, add
   `-XX:FlightRecorderOptions=repository=<writable dir> -XX:StartFlightRecording=filename=x.jfr,settings=park.jfc`
   to `KORVAI_OPTS`. `park.jfc` enables only `jdk.ThreadPark` with a 0 ms threshold. Then read the count from
   `jfr summary x.jfr` and divide by 8 M, which is 3 warm-up plus 5 measured runs of 1 M messages.

## Caveats

- Everything was measured on ARM (M4 Pro). Volatile loads cost less on x86, so the single-carrier gain from
  change 1 should be smaller there. Measure it.
- Measured on JDK 25 GA, not 25.0.3 or later.
- Five samples per row. Default-mode ping_pong for acda89a varied 602–770 ns across three runs.

## Background in this folder

- `korvai-single.md`: the original profile and findings
- `rerun-20261229.md`: the rerun on acda89a, with variant tables and park counts
- `stackroom-plain-loads.patch`: change 1
- `../park.jfc`: JFR settings for counting parks

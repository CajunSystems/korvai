# Korvai on one carrier: profile and fixes

Run on an Apple M4 Pro (14 cores), JDK 25 GA with `KORVAI_ALLOW_OLD_JDK=1`. Korvai asks for 25.0.3 or later,
so treat the absolute numbers as provisional. The differences between variants were measured on the same JDK.

`single` = `-Djdk.virtualThreadScheduler.parallelism=1 -Djdk.virtualThreadScheduler.maxPoolSize=1`.
`default` = the JDK's own scheduler, one carrier per core.

## Variants

| variant | what it is |
|---|---|
| `main` | Korvai `main` at the time of the run |
| `pr40` | [CajunSystems/korvai#40](https://github.com/CajunSystems/korvai/pull/40): cheaper stack check, `YIELDS` 4 → 8 |
| `groupfix` | `pr40` + `group-actors-set.patch`: `Group.actors` becomes a `LinkedHashSet` |
| `probe` | `groupfix` + `stackroom-plain-loads.patch`: the stack probe uses plain loads instead of volatile reads |

## Results

Wall time per operation, with CPU time per operation in brackets. ping_pong, fan_in and pairs are per message;
spawn and ask are per actor or per request.

**single**

| scenario | main | pr40 | groupfix | probe | plain JDK baseline |
|---|---|---|---|---|---|
| ping_pong | 1184 ns | 865 ns | 856 ns | **551 ns** | 264 ns |
| fan_in | 31 ns | 29 ns | 27 ns | 29 ns | 33 ns |
| spawn | 11.33 µs | 9.27 µs | 4.24 µs | **2.53 µs** | 0.38 µs |
| ask | 5.59 µs | 3.95 µs | 3.98 µs | **2.41 µs** | 0.47 µs |
| pairs | 1229 ns | 900 ns | 918 ns | **582 ns** | 264 ns |

Compared with the plain-JDK baseline, `probe` costs 2.1× in ping_pong, 6.6× in spawn, 5.1× in ask and 2.2× in
pairs. `main` costs 4.5×, 30×, 12× and 4.6×.

**default (all cores)**

| scenario | main | pr40 | groupfix | probe |
|---|---|---|---|---|
| ping_pong | 682 (1843) ns | 754 (3303) ns | 758 (3497) ns | 1450 (11097) ns |
| fan_in | 193 (1686) ns | 182 (1598) ns | 175 (1505) ns | 182 (1579) ns |
| spawn | 9.70 (67.8) µs | 8.08 (68.0) µs | 8.23 (67.8) µs | 6.99 (59.9) µs |
| ask | 7.59 (40.0) µs | 7.23 (43.7) µs | 7.24 (42.3) µs | 6.44 (44.5) µs |
| pairs | 155 (1993) ns | 199 (2562) ns | 193 (2312) ns | 191 (2542) ns |

Raw rows are in `pr40-compare.csv`.

## Findings

### 1. The stack check is most of the single-carrier cost

`StackRoom.ensure` reserves stack before running actor code: it keeps 125 locals alive across a recursive
call, so the JIT can't shrink the frame. On `main`, JFR attributes 66% of ping_pong samples, 78% of ask and 49%
of spawn to `ensure` and its callees (`single-*.jfr`).

PR #40 makes it cheaper, but with the PR plus the group fix, `ensure` still takes 59% of ping_pong samples and
71% of ask (`pr40fix-single-*.jfr`). Every local is a `volatile` read of `zero`, so each of 13 frames does 125
volatile loads. On ARM each of those is a load-acquire.

`stackroom-plain-loads.patch` reads each local from its own element of a `static final long[125]` of zeros.
The JIT still can't prove two elements equal, or skip reloading them after the call, so each local stays in
the frame. Only the ordering cost goes away. On one carrier this takes about another 35–40% off ping_pong,
ask and pairs, on top of PR #40.

The test "the stack check reserves as much as 256 small calls" passes with this patch. It is worth
confirming on JDK 25.0.3 and on x86, where volatile loads are cheaper, so the gain should be smaller there.

### 2. `spawn` is quadratic on one carrier: `Group.actors` is an `ArrayList`

When an actor ends, `ActorCell.ended` removes it from its group with `ArrayList.remove(Object)`, which is
O(n). In the spawn scenario the group holds up to 100k live actors. On `main`, 41% of spawn samples are in
that removal alone. `group-actors-set.patch` switches to a `LinkedHashSet` and keeps "most recent actor" via
`getLast()`. That cuts spawn from 9.27 to 4.24 µs (2.2×). Any program that keeps many actors alive in one
group pays this cost, on any number of carriers.

### 3. PR #40: a win on one carrier, a regression on all cores

On one carrier, PR #40 takes 27–30% off ping_pong, ask and pairs, and 18% off spawn. Yielding gives the
other actor a chance to run, and with one carrier that's the only way it can.

On all cores it costs more: pairs is 28% slower (155 → 199 ns), ping_pong 10% slower, and CPU per
ping_pong message goes from 1.8 to 3.3 µs. Doubling `YIELDS` to 8 makes each idle actor spin longer on a
core of its own before parking.

### 4. `YIELDS` is a count, so its real length depends on the speed of everything else

With the faster stack probe, ping_pong on all cores got *slower*: 754 → 1450 ns, and 11 µs of CPU per
message. A `jdk.ThreadPark` count explains it:

| variant | parks per message (default, ping_pong) |
|---|---|
| groupfix | 0.31 |
| probe | 0.65 |

Each `Thread.yield()` round now finishes sooner, so the 8 yields run out before the reply arrives and the
actor parks twice as often. Every park and unpark is a handoff between carriers, the cost the fairness
runs found to dominate on the JVM. A fixed number of yields stands in for a length of time, and that length
changes whenever the surrounding code gets faster or slower.

**Suggested direction (not tested):** pick the wait in each mode on purpose.
- With one carrier (`parallelism == 1`), yield: nothing else can deliver the reply while this thread holds the carrier.
- With several carriers, spin for a bounded *time* (for example by checking `System.nanoTime()` every few
  yields) instead of a bounded count, or adapt the count to how often the last few waits succeeded.

That would keep PR #40's single-carrier gain without its multi-core cost, and keep the stack-probe fix from
backfiring.

## Tests

Korvai's own suite on `probe` (which includes PR #40 and both patches): 331 tests, 26 failures, 1 skipped.
`main` has the same 26 failures in this sandbox. All of them are `LiveClusterTest`, `CompilerTest`,
`ShrinkTest`, `FormatTest`, `ClusterProcessTest` and `JavaTest` cases that write to the system temp folder,
which the sandbox doesn't allow. The other 305 tests pass, including all 29 `ActorTest` cases.

## Files

- `group-actors-set.patch`, `stackroom-plain-loads.patch`: apply on top of PR #40
- `pr40-compare.csv`: all variant runs
- `single-{ping_pong,spawn,ask}.jfr`: `main`, one carrier
- `pr40fix-single-{ping_pong,ask}.jfr`: `groupfix`, one carrier
- `../park.jfc`: JFR settings for counting parks

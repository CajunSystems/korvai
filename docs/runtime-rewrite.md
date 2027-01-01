# Korvai on spindle: design and plan for a runtime rewrite

**For:** a coding agent working in CajunSystems/korvai, starting from `main` at `acda89a`.
**With it:** [`experiments/spindle/`](../experiments/spindle/), the scheduler prototype this design builds on (see its `README.md`). Its `context/` folder has
the profiling notes and the Korvai benchmark program this document cites, so you don't need the `actor-perf` repository.
**Status:** all steps are written, and sections 12 to 21 say what each did and where it differs from the plan. Sections 1 to 3 describe Korvai before it.
Korvai is early, so **breaking changes are allowed**,
to the language, the runtime and the generated code. Where a choice belongs to the maintainers, it says so (section 10).

**How the scheduler is now** is in [`architecture.md`](architecture.md), which also has the rules of section 7 as they are today.

## 0. How to use this document

- Read sections 1–3 for context, 4 for the design, 7 for the rules that keep it correct. Section 6 is the plan.
- Work through section 6 one step at a time. Each step has a deliverable, acceptance criteria and, where it
  matters, a stop condition. **If a stop condition triggers, stop and report.** Don't push past it.
- Step 0 is a spike that checks the numbers before any compiler work. Do it first.
- The numbers here come from the `actor-perf` suite on an Apple M4 Pro (14 cores). Korvai ran on JDK 25 GA past its
  "needs 25.0.3+" check (`KORVAI_ALLOW_OLD_JDK=1`), so its absolute numbers are provisional. Comparisons between
  variants were made on the same machine and JDK.

## 1. Summary

Today a Korvai fiber or actor is a virtual thread. Effect handlers that can pause run on JDK-internal
continuations, and all runtime state sits behind one global lock. Measured, that costs 600 ns per ping-pong message
on one core and 6.5 µs per `ask` on many cores, with up to 5.6 cores kept busy. Most of that is Korvai's own
machinery, not the work.

The rewrite makes **pausing a compile-time property**. Korvai's inferred effect rows already say which functions can
pause ("fibers switch only at effect operations", `docs/semantics.md`). Those functions compile to code that, when
something really pauses, saves its locals in a small heap object and returns. The chain of those objects is the
continuation. Korvai's own work-stealing scheduler, which grows out of spindle, resumes it.

Handlers become plain objects passed down in the context; a one-shot `resume` is just a frame chain. The same
scheduler runs live (one worker per core) and deterministic simulation (one worker, seeded choices, virtual
clock).

**What goes away:** virtual threads for fibers, `jdk.internal.vm.Continuation`, the global lock, the stack probe
(`StackRoom`), the `Thread.yield()` spin, and the separate simulation runtime.

The prototype shows the ceiling. Spindle with hand-written state machines does a ping-pong message in 10–13 ns and
an `ask` in 18–27 ns on the same JDK and machine where virtual threads take 185–1,533 ns and 338–2,945 ns.

## 2. Where Korvai is today

### Compiler (`src/main/kotlin/korvai/`)

| Stage | File | What matters here |
|---|---|---|
| Parse, resolve | `Parser.kt`, `Resolver.kt` | — |
| Type and effect inference | `Checker.kt` | Infers each function's **row**. Rows can be open: `Row(effects, tail)` in `Ast.kt`, so functions can be polymorphic in their effects. |
| `var` isolation | `Sharing.kt` | Proves no two fibers or actors can use the same `var`, so user code needs no locks. |
| Handler lifetimes | `Lifetimes.kt` | Rejects fibers or actors that could outlive a handler they use. |
| Lowering | `Lower.kt` | IR. A self tail call becomes a loop. Tail calls through a function value, or in a cycle of functions, return a `TailCall` that the caller runs (`findBounces`). |
| Code generation | `Emit.kt` | ClassFile API. A static method per function. `Int`/`Double`/`Boolean` are `long`/`double`/`boolean` in locals, parameters and fields of that type. Every function has a `ctx` local. **Every effect operation becomes `Effects.perform(op, args[], ctx, pos)`**, which looks up the handler at run time. |
| Interpreter | `Interpreter.kt` | A second engine on the same runtime. `./gradlew check` runs every test on both, and a seed gives the same schedule on either. |

### Runtime

| Piece | Where | Today |
|---|---|---|
| Fibers and actors | `Simulation.kt:335–350` (`launch`), `Runtime.kt` (`ActorCell.start`) | `Thread.startVirtualThread` |
| Shared state | `Runtime.kt:46` | `runtimeLock`, one `ReentrantLock` that "guards all fiber and actor state" |
| Waiting | `Runtime.kt:122–185` (`CancelToken.await`, `awaitLive`) | Under the lock; parks with `LockSupport.park`/`parkNanos` |
| Mailbox | `ActorCell` | A `ConcurrentLinkedQueue` when unbounded, an `ArrayDeque` under the lock when bounded. A send wakes the receiver under the global lock when it waits. |
| Receive | `ActorCell.pollAgain` (`Runtime.kt:615`) | 4 `Thread.yield()` calls before parking, a fixed count, so its real length varies |
| Handlers | `Effects.kt` (`Handler`), `Coroutine.java` | A clause that always ends in `resume` is a direct call, but allocates a `Ctx` copy every time (`Handler.direct`). Otherwise the body is a JDK `Continuation`, and if `resume` escapes the clause, a virtual thread. `docs/compiler.md`, "Handlers". |
| Stack safety | `StackRoom.java` | Before locking, reserves stack by recursing through frames of 125 volatile-initialised longs, because a stack overflow inside a JDK lock breaks it for good |
| Simulation | `Simulation.kt` | Its own scheduler over threads ("strands") with a virtual clock |
| Context | `Effects.kt` (`Worker.current`), `Simulation.kt` (`Simulation.local`) | `ThreadLocal`s, 12 uses of `Worker.current` |

### Measured cost

Nanoseconds per message, per request or per actor. Cores kept busy in brackets.

| | jdk (virtual threads) | Korvai `acda89a` | spindle_fiber (JDK continuations) | spindle (state machines) |
|---|---|---|---|---|
| ping_pong, one thread | 185 (1.0) | 607 (1.0) | 123 (1.0) | 13 (1.0) |
| ping_pong, all cores | 1533 (3.3) | 657 (4.9) | 122 (1.0) | 10 (1.0) |
| ask, one thread | 338 (1.0) | 2740 (1.0) | 256 (1.0) | 18 (1.0) |
| ask, all cores | 2945 (3.4) | 6529 (5.6) | 246 (1.0) | 27 (1.6) |
| spawn, all cores | 1259 (9.2) | 7551 (7.6) | 213 (12.9) | 286 (13.0) |
| pairs, all cores | 45 (11.9) | 149 (12.7) | 31 (12.8) | 4 (12.1) |

Source: `experiments/spindle/results/results-20261229-135817.csv`.

**What the profiles say** (`experiments/spindle/context/`):

- On one thread, `StackRoom.ensure` and its callees took 59–78% of JFR samples in ping_pong and ask.
- Of Korvai's 607 ns per one-thread ping-pong message, about 420 ns is Korvai's own work. The rest is the
  virtual-thread switch.
- On all cores, Korvai's latency comes from spinning (`Thread.yield()`) instead of parking, which is why it keeps
  about 5 cores busy.
- A JDK continuation switch costs about 110 ns, whatever the mode. That's why the design avoids continuations
  altogether.

## 3. Goals, non-goals, targets

**Goals:**

1. Message passing and `ask` close to spindle's hand-written numbers, on one core and on many.
2. A conversation between two actors keeps one core busy, not five.
3. One scheduler for live and deterministic runs, so a schedule means the same thing in both.
4. GraalVM native images work exactly like the JVM, with no `jdk.internal` APIs.
5. Every guarantee in `docs/semantics.md` still holds.

**Non-goals:**

- Multi-shot continuations. `resume` stays one-shot; calling it twice is already a panic.
- Changing what Korvai programs mean, except the breaking changes listed in section 5.

**Targets for the finished rewrite** (this machine, all cores, `actor-perf` scenarios):

| | Today | Target |
|---|---|---|
| ping_pong | 607–657 ns | ≤ 60 ns, ~1 core busy |
| ask (with its 5 s timeout armed) | 2.7–6.5 µs | ≤ 150 ns, ~1 core busy |
| spawn (+ one message and reply) | 3.1–7.6 µs | ≤ 500 ns |
| fan_in | 20–146 ns | ≤ 80 ns |
| pairs | 149 ns | ≤ 20 ns |

## 4. Design

### 4.1 Overview

```
 Korvai source
   │  Checker infers rows ──► pausability analysis (4.2)
   ▼
 Lower (IR, operands of pausing calls spilled to locals) ──► Emit
   │
   ▼
 generated classes:   f(Ctx, args)          fast path, a plain static method
                      f$resume(Ctx, F$f, v)  re-entry after a pause
                      F$f                    frame: live locals + resume label
   │
   ▼
 runtime (spindle grown up):
   Scheduler ── workers, LIFO slot, local queues, stealing, injector, idle rules
   Task ─────── state word + frame chain (+ mailbox for an actor)
   Ctx ──────── task, worker, cancellation, depth, evidence (handlers)
   Timers ───── per-worker hashed wheel (virtual clock in simulation)
   Blocking ─── pool for `Blocking` calls
   Driver ───── I/O selector, polled by a parked worker
```

### 4.2 Pausability analysis

A function **can pause** if a call in it can, transitively, reach a pausing operation. Decide it from rows:

| Effect operation | Pauses? |
|---|---|
| `receive`, `ask`, `join`, `sleep`, `timeout`, `race`, `scope` (waits for children) | yes |
| sending to a bounded mailbox with `OnFull.Block` | yes |
| `Blocking` calls (new, section 4.7), I/O operations | yes |
| `send` to an unbounded or drop-on-full mailbox, `spawn`, `fork`, `self` | yes: see section 13 |
| an operation of a user-defined effect | yes, unless every handler that can handle it ends each clause in `resume` (usually unknown statically: treat as yes) |
| `Fail` | no |
| `Java` (non-blocking) | yes: see section 19 |

**Rules:**

- A function whose row contains a pausing effect is pausable. A closed row with only non-pausing effects isn't.
- A function with an **open row** (a row variable) is pausable, unless it's specialized (below).
- A lambda is pausable if its type's row is.
- A pausable function can call anything. A non-pausable one can't call a pausable one; the checker already ensures
  that through rows.

**Optional specialization:** for a row-polymorphic function, also emit a non-pausable copy, and call it where the
instantiated row is non-pausing (e.g. `map` with a pure lambda). Measure before doing this. The fast path of
pausable code is cheap (section 4.3), so it may not be worth it.

### 4.3 Code generation for pausable functions

The approach is **lazy frame capture** (also called yield bubbling), as in Koka's evidence-passing compilation:
the fast path allocates nothing, and frames are saved only when something really pauses.

**Calling convention.**

- Pausable functions keep their JVM signatures (`static long f(Ctx cx, long a, Object b)`); primitive results stay
  primitive.
- Pausing is signalled by a flag: `cx.unwinding` is true while the call stack is being unwound for a pause.
- After **every call that can pause**, the caller checks the flag: one field load and branch. That's the only cost on
  the fast path.

**Pausing.** When a pausing operation can't complete (mailbox empty, reply not there, timer not fired):

1. It sets `cx.unwinding = true` and stores in `cx.top` a frame for itself (often nothing: `receive` needs no
   locals).
2. It returns a dummy value (`0`, `null`).
3. Each caller sees `cx.unwinding`. It allocates its frame object `F$f` (a generated class per function), stores
   its live locals and the label of this call site, links the frame below the one in `cx.top`, makes it the new
   `cx.top`, and returns a dummy value.
4. At the task's base, the scheduler sees `cx.unwinding` and returns PENDING. The task's frame chain is `cx.top`.

**Resuming.**

- `F$f` has `resume(Ctx cx, Object value)`, which calls `f$resume`. That's a second copy of `f`'s body with a
  `tableswitch` on the label at entry. It restores the locals and jumps to just after the call site, where `value`
  is the call's result.
- The task resumes its chain **iteratively**, not recursively: resume the top frame; when it returns normally, its
  result is the value for the next frame down; and so on. The JVM stack therefore stays shallow however deep the
  chain is. That's also how deep recursion can trampoline (4.8).
- If a resumed frame pauses again, it reuses its frame object (updating the label), and the frames above it are
  rebuilt by the same unwinding.

**Bytecode requirements.**

- **The operand stack must be empty at every pausing call site,** because resuming jumps there. `Lower` has to spill
  operands to locals around pausing calls (A-normal form for those calls only). For `g(1 + h(x))` where `h` pauses:
  evaluate `h(x)` into a temporary first.
- **Jumping into a `try` region is legal in bytecode,** because exception table entries are just ranges of code. The
  resume copy must have the same exception table layout as the fast-path copy.
- **Stack maps:** the ClassFile API generates them. Every local the resume path restores must have the same verifier
  type on every path into the label.
- **Unboxed locals** (`long`, `double`, `boolean`) go into typed fields of `F$f`.

**Exceptions and `finally` across pauses.**

- `resume(Ctx, Object value)` has a twin, `resumeThrow(Ctx, Throwable t)`, which jumps to the label and throws `t`
  there, so the function's own `catch`/`finally` handlers run.
- When a resumed frame's code throws out of it, the scheduler calls `resumeThrow` on the next frame down.
- Cancellation (`Unwind`), panics and `Fail` all propagate this way. `finally` blocks run in order, and masked
  regions keep their meaning (4.6).

**Tail calls.** A self tail call is already a loop; keep it. A `TailCall` bounce works as now, with the bounce loop
treated as a call site that can pause.

**Lambdas.** A pausable lambda implements an interface whose method takes `Ctx`, and gets an `F$` frame class
for its body, like a function.

**Diagnostics.** Each frame holds the source `Pos` of its label. A panic's report shows the JVM stack plus the
frame chain, so a paused-and-resumed function still has a readable trace.

**Example.** `fun pongLoop(p) = match receive() { Ping -> { send(p, Pong); pongLoop(p) } … }` compiles to roughly:

```java
static void pongLoop(Ctx cx, Ref p) {                 // fast path
    for (;;) {                                         // self tail call = loop
        Object m = Actors.receive(cx);                 // pausing operation
        if (cx.unwinding) { cx.push(new F$pongLoop(0, p)); return; }
        if (m instanceof Ping) Actors.send(cx, p, Pong.I);
        else ...
    }
}
static void pongLoop$resume(Ctx cx, F$pongLoop fr, Object value) {
    Ref p = fr.p;
    Object m = value;                                  // label 0: receive's result
    for (;;) {
        if (m instanceof Ping) Actors.send(cx, p, Pong.I);
        else ...
        m = Actors.receive(cx);
        if (cx.unwinding) { fr.label = 0; cx.push(fr); return; }
    }
}
```

### 4.4 Effect handlers

**Evidence passing.**

- `Ctx` carries the **evidence**: the installed handlers, as an immutable vector.
- `perform` finds the handler for its effect. Where the row is closed, the compiler knows the index. Otherwise it's a
  short scan of the vector, cached per call site.
- This replaces the run-time walk of `Effects.perform`.

**Three kinds of clause:**

1. **Always ends in `resume(x)`** (tail-resumptive): a direct call, as now, **without allocating a `Ctx`**. Split
   `Ctx` into a per-task part (task, worker, cancellation, depth) and a lexical part (evidence, `masked`), and pass
   the handler's lexical part with the caller's task part.
2. **Anything else:** `perform` unwinds as in 4.3, but up to the `handle` frame of that handler, not to the
   scheduler. The `handle` frame then holds the captured chain as a `Resumption` object, runs the clause, and
   `resume(x)` re-enters the chain with `x`. If the clause goes on after `resume`, the clause is itself pausable code,
   so it takes no stack.
3. **`resume` escapes the clause or is called from another fiber:** a `Resumption` is just an object. Calling it
   from another fiber hands the chain to the fiber that owns it, as a message, and wakes it. No virtual thread is
   needed.

**`serial` handlers** (clauses that touch a `var`, so they must take turns; `HandlerDef.serial`): operations performed
from other fibers become requests queued to the task that installed the handler. That task serves them at its pause
points, which is today's `Handler.pending()`/`serve()` behaviour without threads.

**Deleted:** `Coroutine.java`, `--add-exports java.base/jdk.internal.vm`, the "every 64th resume yields" trick
(`Effects.kt:452`), and the fallback of one thread per handled computation.

### 4.5 The runtime

Start from spindle (`experiments/spindle/`): `Task`, `Worker`, `LocalQueue`, `Mailbox`, `Spindle`. Keep its invariants
(spindle README, "Invariants") and its stress test.

**Tasks.**

- A fiber is a `Task` whose poll resumes its frame chain (or starts its body) until it finishes, pauses (PENDING) or
  runs out of budget (YIELD).
- An actor is a fiber with a fused mailbox. A `Ref` points straight at the actor's task.
- Keep spindle's state word (IDLE, SCHEDULED, RUNNING, NOTIFIED, DONE) and its rules.

**`Ctx`, the per-task part:**

| Field | What it holds |
|---|---|
| `task` | the running task |
| `worker` | **written by the scheduler before every poll; the only way code learns which worker it runs on** (rule 7.1) |
| `unwinding`, `top` | pausing (4.3) |
| cancellation | the current scope's token and the `masked` flag |
| `depth` | the call-depth counter (4.8) |
| `budget` | messages or operations left before yielding |

**Mailboxes.**

- **Unbounded:** spindle's Vyukov MPSC queue, one atomic swap per send.
- **Bounded:** a counter plus the same queue.
  - `Block`: a sender that finds it full pauses on a lock-free queue of waiting senders, and the receiver wakes one
    per message taken.
  - `DropNewest` and `DropOldest` never pause.
- **System messages** (`Down`, `ChildDown`, `Restarted`, …) go into the same mailbox, as `ActorCell.Event` does today.

**No global lock.** Everything that `runtimeLock` guards gets a single owner:

| Today, under `runtimeLock` | In the rewrite |
|---|---|
| `CancelToken` tree, cancel and signal | Per-scope token: an atomic flag plus a parent link. Cancelling sets the flags down the tree and wakes each waiting task. |
| `Group.live`, `changed` | Atomic counter. The child that takes it to zero wakes the parent task. |
| `Group.actors` | Owned by the group's task. Additions and removals are system messages to it, or a lock-free set. |
| `ActorCell` watchers, `closing`, `running`, `halting` | Owned by the actor's task; changed by system messages to it |
| `ActorCell.waiting` (blocked senders to a bounded mailbox) | The lock-free waiters queue above |
| `Handler` events and requests | Requests queued to the owning task (4.4) |
| `WaitQueue` | Gone. A waiting task registers itself where it waits (its mailbox, a `Oneshot`, a timer), as spindle does. |

**If a short lock is unavoidable,** it must never be held across a pause (rule 7.2), and only runtime code may take
it.

**Timers.**

- A hashed timer wheel per worker: 1 ms ticks, 512 slots, plus a sorted overflow for long deadlines.
- Each timer is an entry that unlinks itself on cancel, in constant time. Every `ask` arms one and nearly always
  cancels it. Cajun's `ask` degraded because its cancelled timeouts stayed in `ScheduledThreadPoolExecutor`'s
  heap until they came due (`removeOnCancel` is off by default; `context/cajun-ask.md`).
- A worker with timers parks until its next deadline.
- `receive` with a timeout, `sleep`, `timeout` and `ask`'s timeout all use the wheel.

**Blocking pool.**

- `Blocking` calls (4.7) run on a pool. Virtual threads are fine here: these calls block by definition.
- The calling task pauses on a `Oneshot` until the call is done.
- Cancelling interrupts the pool thread and abandons the result, as `foreign` does today.

**I/O driver.** When a worker would park and no other worker is driving, it waits in an NIO `Selector` with a
timeout (the next timer deadline) instead of `LockSupport.park`. Waking it means `Selector.wakeup()`. This is Tokio's
design: only one worker holds the driver. io_uring through FFM can come later, behind the same interface.
`LiveCluster` sockets move onto it.

**Idle policy.** Keep Tokio's rules from spindle. One known problem to fix: in bursty spawn storms, the "last searcher
wakes another" rule wakes workers that find nothing (13 cores busy for about 3 µs of CPU per spawned actor). Try
waking another only when the queue it took from still has work.

### 4.6 Cancellation and `finally`

Semantics are unchanged (`docs/semantics.md`, "Fibers" and "The limits of cancelling"):

- Cancellation is noticed at the next effect operation, or at once if the task is paused in one.
- A paused task that is cancelled is woken, and its chain is resumed with `resumeThrow(Unwind)` at the pause point.
- `finally` blocks run masked: inside one, pausing operations don't throw `Unwind`. Keep the "masked" part of `Ctx`.
- A loop with no effects still can't be cancelled; that limit is documented.

### 4.7 Java

**Split the `Java` effect** (breaking change, section 5):

- **`Java`**: calls that don't block, run inline on the worker.
- **`Blocking`**: calls that may block, run on the blocking pool while the task pauses.

The checker enforces it; `korvai check --deny Blocking` lists where blocking happens. A row always says which one it is, and
only known classes can have `Java` (section 19).

**Java calling Korvai** (roadmap v0.5): an entry point starts a task and waits for it on a `CompletableFuture`. It
must be called from a thread that isn't a worker. That check is outside fibers, so `Thread.currentThread()` is fine
there.

**Korvai lambdas passed to Java** must be non-pausable (a row check), or run as a separate task that the Java side
waits for.

### 4.8 Stack depth

`StackRoom` goes away. Instead:

- The compiler increments `cx.depth` before each **non-tail Korvai call** and decrements it after (two field
  updates).
- In **pausable code**, when `cx.depth` passes a limit, the function pauses itself with a YIELD. The scheduler
  resumes the chain iteratively from the bottom of the stack. Deep recursion becomes a heap chain instead of an
  overflow, which replaces the `Thread.yield()` trick for handlers.
- In **non-pausable code** past the limit: a clean panic, "stack overflow".
- Choose the limit so that `limit × largest frame` fits the worker's stack. Workers are created with an explicit
  `stackSize`; size it like today's `-Xss16m`.
- No JDK lock is used on the hot path any more, so the "an overflow inside a lock breaks it" hazard is gone.
  Runtime operations are short and are entered only from effect operations, which check the depth first.

### 4.9 Deterministic runs

The same runtime with one worker:

- **`next()` is a seeded choice** among the runnable tasks. Log each choice; `replay` (roadmap v0.2 item 6) re-plays
  the log.
- **Virtual clock:** when nothing is runnable, advance it to the next timer deadline.
- **Pause points are effect operations** in both engines, so the same seed gives the same schedule. Keep that
  guarantee: it's tested today.
- Calls of Java and `readLine` are still refused in a deterministic run.
- `Simulation.kt`'s strands and their threads go away. Its fault injection (lost nodes, `Killed`) is reimplemented
  on top of the runtime.

### 4.10 The interpreter

**Decided: the pausable one** (section 18). The tree-walking interpreter has to pause at the same points. There were two options:

- **Pausable interpreter.** Make it an explicit-stack machine (CEK style), whose state is the frame chain. Most work,
  keeps two engines.
- **Narrower interpreter.** Interpret only code that can't pause, and compile the rest. Less work, but drops "every
  test on both engines".

## 5. Breaking changes

| Change | Why |
|---|---|
| `Java` splits into `Java` and `Blocking` | Blocking on a worker stalls every task on it |
| Externs of Java code may need annotating (`Java` or `Blocking`) | Same |
| `Fiber.yield` yields to the scheduler (the task goes to the back of its worker's queue), instead of `Thread.yield()` | The thread doesn't belong to the fiber any more |
| Deeper recursion before "stack overflow" in pausable code; a fixed limit in code that can't pause | Section 4.8 |
| Generated classes and the runtime API change completely; jars from before don't run | Section 4.3 |
| Korvai lambdas handed to Java must be non-pausable | Section 4.7 |
| `--add-exports java.base/jdk.internal.vm` is no longer needed | Section 4.4 |

## 6. Plan

Commit at the end of each step, with its tests passing.

### Step 0: spike (1–2 days). Do this first.

**Deliverable:** a Java file (no compiler changes) with the code that section 4.3 would generate for these scenarios
from `context/bench.krv`, on a copy of spindle extended just enough to run them:

1. `ping_pong` and `pairs`: actors in direct style, compiled as in 4.3 (fast path plus resume copy plus frame class)
2. `ask` with a 5 s timeout armed and cancelled per request: a minimal timer wheel
3. one `try/finally` around a `receive`, and one cancellation delivered while paused (`resumeThrow`)
4. a user effect with a clause that doesn't end in `resume`, performed in a loop: the unwind to the handler, and
   `Resumption`
5. the cancellation check at each effect operation and the depth counter

Use `bench/Harness.java` so the CSV matches.

**Acceptance:**

- All cores: ping_pong ≤ 60 ns, ask ≤ 150 ns, ~1 core busy for both.
- One thread: no slower than that.
- The stress test, extended with these scenarios, passes at 1, 14 and 64 workers with `-ea:spindle...`.

**Stop condition:** if ping_pong is above 100 ns or ask above 300 ns, stop and report where the time goes (JFR, as
in `context/korvai-single.md`). Don't start step 2.

### Step 1: runtime core

**Deliverable:** a `korvai.rt` package (Java or Kotlin) with:

- tasks and frame-chain resumption (iterative, with `resumeThrow`)
- `Ctx` split into its per-task and lexical parts
- scheduler, mailboxes (unbounded and bounded with all three `OnFull`s), timers, the blocking pool
- scopes and groups with atomic counts
- cancellation and masking
- actors with system messages, supervision, watch and stop
- `ask` returning `AskError`
- the deterministic mode with a choice log

Hand-written frames stand in for compiled code.

**Acceptance:**

- Unit tests for each guarantee in `docs/semantics.md` that the runtime alone can test, written against hand-written
  frames.
- The stress test at 1, 2, 14 and 64 workers with assertions on.
- Determinism: the same seed gives the same choice log in 100 consecutive runs.

### Step 2: compiler, pausable functions

**Deliverable:**

- Pausability analysis in `Checker` or `Lower`.
- Operand spilling around pausing calls in `Lower`.
- Fast path, resume copy and frame classes in `Emit`.
- Pausable lambdas; `TailCall` across pauses; `try`/`catch`/`finally` across pauses; the depth counter.
- `Effects.perform` replaced by direct calls into `korvai.rt` for built-in operations.

**Acceptance:**

- All compiler tests that don't involve handlers pass.
- New tests: a pause 1,000 calls deep; `long`/`double` locals survive a pause; an exception thrown after a resume is
  caught by a `catch` that was entered before the pause; a `finally` runs on cancellation while paused; 1M self tail
  calls with a `receive` in the loop.

### Step 3: handlers

**Deliverable:** evidence passing, the three clause kinds, `Resumption`, requests to `serial` handlers. Delete
`Coroutine.java`.

**Acceptance:**

- All handler tests pass.
- The table in `docs/compiler.md` ("Two engines": 200,000 operations on a state handler; 50,000 operations whose
  clause goes on after `resume`) is no slower than today. Expect it to be much faster.

### Step 4: concurrency semantics

**Deliverable:** `fork`, `join`, `par`, `scope`, `race`, `timeout`, `spawn`, supervision and restarts with backoff,
`ask` and bounded mailboxes, and `Runtime.deterministic(seed).run`, which most of their tests use, all on the new
runtime. (`lookup` belongs to clusters, so it comes with step 8.)

**Acceptance:** every test for `docs/semantics.md` passes, including `ActorTest` (29 cases), and `examples/booking.krv`
passes.

### Step 5: deterministic runs

**Deliverable:** `forAllSeeds`, shrinking and `replay`, all on `Runtime.deterministic`, which step 4 has brought. (Fault
injection breaks simulated clusters, so it comes with them, in step 8.)

**Acceptance:**

- Property tests pass.
- A saved schedule replays.
- Seeds give the same results run after run, on both engines (or on the compiled engine only, if step 6 narrows
  the interpreter).

### Step 6: interpreter

Do what the maintainers decide (section 10).

**Acceptance:** `./gradlew check` passes for whatever the interpreter still covers.

### Step 7: Java

**Deliverable:** the `Java`/`Blocking` split in the checker, `JavaBinder` and `Natives`; the blocking pool;
`foreign` reimplemented on it; entry points for Java calling Korvai.

**Acceptance:** the `docs/java.md` examples work, and a blocking call never runs on a worker. Test it with a sleep
inside `Blocking` while other actors keep running on one worker.

### Step 8: I/O and cluster

**Deliverable:** the selector driver; `LiveCluster` and `ClusterHome` on it, with no `Thread.sleep` loops on workers.
Also simulated clusters (`DeterministicRuntime.cluster`) on `Sim`, with the faults that step 5 left out: lost nodes and a broken network.

**Acceptance:** the cluster tests pass. Some of them write to the system temp folder, so run them on a normal
machine.

### Step 9: remove the old runtime, and measure

**Delete:** `runtimeLock`, `CancelToken.awaitLive`, `WaitQueue`, `StackRoom`, `pollAgain`, the strand machinery in
`Simulation.kt`, `Worker.current`, and `Thread.startVirtualThread` for fibers.

**Measure:** run the `actor-perf` suite. Whoever handed this off has it; ask them to run it:

```bash
KORVAI_DIR=<checkout> ONLY=tokio,jdk,korvai ./run.sh
```

**Acceptance:** the targets in section 3, in `default` and `single` mode.

## 7. Rules that keep it correct

These come from bugs found while building spindle. Assert them where possible.

1. **No `Thread.currentThread()`, `ThreadLocal`, or thread-keyed JDK API in code a task runs.**
   - A task can pause on one worker and resume on another, and C2 assumes `currentThread()` is fixed within a
     compiled method.
   - Spindle hit this: an inlined `tell()` used the previous worker after a migration and duplicated tasks. Korvai's
     own `Coroutine.java` notes the same ("compiled code may remember which thread it is on").
   - The worker comes only from `cx.worker`, which the scheduler writes before each poll and code reads from the
     heap after each pause.
   - This rules out `ThreadLocal`, `ReentrantLock` ownership, `synchronized` around a pause, `Thread.interrupted`
     and `LockSupport.park` in task code.
   - With state machines, a migration happens only at the scheduler boundary, but keep the rule: it's what makes
     that true.
2. **Never pause while holding a lock.** Runtime locks, if any, are held for a few instructions and never around a
   call that can pause. Assert it.
3. **Owner-only operations stay on the owner.** `LocalQueue.push` and `pop` and the LIFO slot are used only by the
   worker's own thread, which the scheduler passes in.
4. **Sequentially consistent where both sides store and then load.**
   - A sender writes the mailbox link, then reads the task state.
   - The task writes RUNNING, then reads the mailbox.
   - Both must be `volatile` (or `VarHandle` volatile mode), not release/acquire. The same goes for `Oneshot`,
     parking (the idle list against the queues) and the bounded-mailbox waiters.
5. **Only the IDLE → SCHEDULED transition schedules a task.** Every other wake is a no-op or sets NOTIFIED. Keep the
   `-ea` double-poll assertion in `Task.run`.
6. **Budget.** A task returns YIELD after its budget (128 messages or operations), so one busy actor can't hog a
   worker.
7. **The fast path allocates nothing.** Frames are allocated only when a pause really happens. Check it with JFR
   allocation profiling on ping_pong.

## 8. Testing

- **Stress:** spindle's `SpindleStress`, extended with compiled-Korvai scenarios as they become possible. Run it at
  1, 2, 14 and 64 workers (64 forces migrations), with `-ea`.
- **Hunting the JIT hazard:** run the stress test and the Korvai suite with `-XX:-TieredCompilation` (straight to C2)
  and with `-Xcomp`, at 64 workers.
- **Semantics:** the existing tests, on the new runtime, at every step from step 4 on.
- **Determinism:** run the same seed 100 times and compare the choice logs.
- **Performance:** after steps 0, 4 and 9. For step 0, use `bench/Harness.java`. For steps 4 and 9, ask
  for an `actor-perf` run. Look at cores kept busy as well as time.

## 9. Risks

| Risk | Mitigation |
|---|---|
| Code generation for pausing (spilling operands, `try` regions, stack maps) is the hardest part | Step 0 hand-writes it first, and step 2's tests target exactly those cases |
| The resume copy doubles the bytecode of pausable functions | Only pausable functions get one. If size matters, share one method with an entry `tableswitch` and accept the cost on the fast path. |
| Evidence lookup in open rows is slower than a fixed index | Cache per call site. Measure. |
| The interpreter can't keep up | Section 10 decides its scope |
| A missed rule in section 7 causes rare corruption | The `-ea` assertions, the stress test at 64 workers, `-Xcomp` runs |
| Panics show less of the stack | Frames carry `Pos`; print the chain |
| Java code blocks a worker through a call wrongly marked `Java` | Default externs to `Blocking` unless known safe (section 10) |

## 10. Decisions for the maintainers

1. **Default for Java externs:** `Blocking` (safe; a cheap call pays a hand-off) or `Java` (fast; a mistake stalls a
   worker). Or a list of known-safe classes (`java.lang.Math`, `String`, collections) that default to `Java`.
   **Decided in step 7:** a list, and only what is on it can be `Java`. All else has to say `Blocking`.
2. **Interpreter scope:** fully pausable, or only for code that can't pause (4.10). **Decided in step 6:** fully pausable.
3. **Specializing row-polymorphic functions** (4.2): only if step 2's measurements show the fast-path check matters.
4. **Bounded mailboxes by default?** Today the default is unbounded. Cheap pausing makes `Block` affordable.

## 11. References

- `experiments/spindle/README.md`: the scheduler, its invariants and the JIT hazard, with the stress test.
- `experiments/spindle/context/`:
  - `korvai-single.md`, `rerun-20261229.md`: profiles of Korvai's costs
  - `probe-fix-brief.md`: the stack-check fix for today's runtime, independent of this rewrite
  - `spindle-port-brief.md`: the smaller alternative this design replaces, moving today's Korvai onto spindle fibers
  - `cajun-ask.md`: why Cajun's `ask` slowed down over time
  - `bench.krv`: the Korvai benchmark program
- Ningning Xie and Daan Leijen, "Generalized Evidence Passing for Effect Handlers", ICFP 2021: compiling effect
  handlers with evidence vectors and yield bubbling, the approach of 4.3 and 4.4.
- Carl Lerche, "Making the Tokio scheduler 10x faster" (tokio.rs blog, 2019): the LIFO slot, the run queue, the
  searching-worker rules.
- Kotlin's coroutine code generation (state machine with a label per pausing call), for comparison. Its continuation
  is allocated eagerly; 4.3 allocates lazily.
- Dmitry Vyukov's intrusive MPSC node-based queue: the mailbox.

## 12. What step 0 found

The code is in [`experiments/spindle/`](../experiments/spindle/): `bench/Compiled.java` is what the compiler would generate, and
`Coro`, `Ctx`, `Frame`, `Handler`, `Ask`, `Timers` and `Sleep` are the runtime that it needs.

### Numbers

On a development container: 4 cores of a Xeon at 2.1 GHz, JDK 25.0.5. Nanoseconds per message, request or actor, the median of 5 runs
(3 for Korvai, 2 to 3 for the hand-written code), with cores kept busy in brackets. The limits of step 0 are for an Apple M4 Pro, on
which spindle's hand-written state machines take 10 to 27 ns where they take 42 to 110 ns here.

| | Korvai `acda89a` | spindle, written by hand | The spike | Limit on the M4 Pro |
|---|---|---|---|---|
| ping_pong, all cores | 1,577 (3.7) | 42 (1.0) | 41 to 46 (1.1) | 60 |
| ping_pong, one thread | 807 | 43 | 42 to 47 | 60 |
| ask, all cores | 6,004 (3.3) | 110 (1.0) | 196 (1.0) | 150 |
| ask, one thread | 3,348 | 111 | 174 to 193 | 150 |
| pairs, all cores | 333 | 23 to 42 | 32 to 76 | |
| spawn, all cores | 6,580 | 461 | 472 to 492 | |
| fan_in, all cores | 314 | 206 | 218 to 230 | |

- **ping_pong passes** even on this slower machine, and costs what a state machine written by hand does.
- **ask is not settled.** It is over the limit here and under the 300 ns at which to stop. Of its 190 ns, 27 are for reading the clock once.
  The code by hand has no timer and does not hear when the actor ends; the spike does both. On the M4 Pro
  [it passes](#13-what-step-1-did).
- **Each frame between a function and its `receive` costs about 9 ns per pause**: with 10 more calls in between, a ping_pong message
  takes 89 ns.
- **An operation whose clause goes on after `resume`** takes about 95 ns, in a chain of 50,000. Today it is 1,640 ns by the table in `compiler.md`.
- In allocation profiles of `ask` and `ping_pong`, frames do not show at all.
- **The stress test passes** with assertions: 60 s each at 1, 14 and 64 workers, and at 64 workers with only C2 and with `-Xcomp`. That
  makes 12,113 scenarios.

```bash
MODE=default BENCH=ping_pong,ask ./build.sh spike
```

### What has to change in the design

1. **A worker that computes for long holds up others.** This was not so with virtual threads, and has to be solved in step 1. An actor that
   sends a message and then computes for a second delays the receiver by that second, though other workers are idle: the
   receiver is in the LIFO slot, from which nobody can steal. The timers of that worker are late as well: a `sleep(20 ms)` took 1,000 ms.
   Loops that only `send` are the same, as `send` does not pause. Stealing from the slot is not enough, as nobody is woken for it, and
   waking somebody for each message would cost what the slot saves. Proposed: a monitor thread, as in Go, that hands on the slot,
   the queue and the due timers of any worker that has been in one poll for longer than a millisecond or so.
2. **The chain of frames needs both ends** (4.3). Callers push after their callees, so `cx.top` would be the outermost frame, but
   resuming starts with the innermost. With both ends, putting a chain back that has paused again takes the same time however long it is.
3. **Resuming has to look for handlers** (4.4). After a pause, a `handle` is a frame on the heap and no longer on the JVM's stack. An
   operation then unwinds to the loop that resumes frames, which has to stop at that handler's frame. The stress test found this.
4. **The wheel of 512 slots does not fit `ask`** (4.5). A timeout of 5 s would always be in the sorted overflow. The spike has Tokio's wheel of 6 levels
   with 64 slots each, where everything takes constant time.
5. **Timers get cancelled by other workers** (4.5), as tasks move. The wheel belongs to its worker, so others put the timer in a list that the
   worker empties before it looks at the wheel.
6. **`ask` has to hear when the actor ends** (4.5), or it could not say `Gone`. Messages to the actor for that would be two per `ask`. The spike keeps a
   lock-free list of askers at the actor, which costs one CAS per `ask`; the actor drops old ones now and then.
7. **A pause because of a deep stack need not go through the scheduler** (4.8). The task goes on at once from an empty stack. So it is not
   a step in a deterministic run, and both engines may do it at different depths.
8. **`finally` has to be compiled as a `catch`**, since a function also returns when it pauses. A tail call needs no frame.

Spindle had one mistake, which only shows on x86: `LocalQueue.push` published a task with a release store, although rule 7.4 needs a volatile
one, so an idle worker could miss work that it might have stolen.

### What it leaves open

- Which `masked` a clause has that goes on after `resume`, if the operation came from a `finally`. The spike restores that of the `handle`.
- Operations in the `finally` blocks of a body that its handler has given up. The spike has them only if they do not unwind.
- `serial` handlers, `resume` from another fiber, bounded mailboxes and supervision, which are for steps 1 and 3.

## 13. What step 1 did

The runtime is in [`src/main/java/korvai/rt/`](../src/main/java/korvai/rt/). `Ctx`, `Fiber`, `Region`, `Group` and
`Actor` are the classes to read first.

### How it was checked

- **Tests for the guarantees** in `semantics.md` that do not need handlers or the compiler, in
  [`RuntimeTest.kt`](../src/test/kotlin/korvai/rt/RuntimeTest.kt). Most run with 60 schedules and also live, on 1 to 4 workers. `Direct.kt` lets Kotlin's `suspend`
  functions stand in for compiled code, and `Generated.java` is written out as the compiler will do it.
- **Random programs** on 1, 2, 14 and 64 workers with assertions, and with `-Xcomp` and `-XX:-TieredCompilation`: `./gradlew stress`, with
  `-Pseconds=60 -Pworkers=2,64` to choose. A short run is part of the tests.
- **The same seed makes the same choices** in 100 runs, and the list of choices alone replays a run.
- **Numbers** from `./gradlew runtimeBench`, on the machine of section 12, in nanoseconds:

| | The spike | `korvai.rt` |
|---|---|---|
| ping_pong, all cores | 41 to 46 | 39 to 48 |
| ping_pong, one thread | 42 to 47 | 38 to 42 |
| ask, all cores | 196 | 155 to 183 |
| ask, one thread | 174 to 193 | 152 to 194 |

On the M4 Pro (14 cores, JDK 25), which the limits are for, at commit `910d52e`. The range is that of the medians of three runs:

| | 14 workers | 1 worker | Limit |
|---|---|---|---|
| ping_pong | 18 to 21 | 18 to 19 | 60 |
| ask | 59 to 61 | 58 to 62 | 150 |
| spawn | 143 to 154 | 56 to 58 | |

The limit for spawn, 500 ns, includes a message and a reply, which `runtimeBench` leaves out. How many cores were busy was not measured
there. `runtimeBench` prints it since then: 1.0 for ping_pong and `ask` on the machine of section 12.

### What differs from the design

1. **Every built-in effect operation can pause**, also `send`, `fork`, `spawn` and `self` (4.2). In a deterministic run each is a point where others may
   go first. If `send` were not, two messages of one sender could never have one of another sender between them, and such mistakes
   would not be found. It also makes a loop that only sends give way to others. So a function that performs any of them is pausable.
2. **`Monitor`** solves the worker that computes for long (section 12). Every millisecond, unless all workers are idle, it looks for one that is
   still in the same poll, hands on what is in its slot and fires its timers. Without it, a message and a timer were 300 ms late behind an actor that
   computed for 300 ms.
3. **Bounded mailboxes have a lock**, for a few instructions (4.5). To drop the oldest message, a sender has to take out what in a lock-free queue only the
   receiver may take. All others have none.
4. **Cancelling goes down the tree at once** (4.5). A flag that each fiber looks up through its parents would miss nested fibers under a
   `finally` block, which is cut off from its parent.
5. **An actor changes itself.** Others leave a request (stop, start again) and wake it. Its group has a lock-free set of actors rather than messages about them.
6. **A runtime inside another** is a fiber of its own that its caller waits for, instead of code in the same fiber.
7. **`releaseChild` closes the actor when its body has ended**, and does not cut a running one off from its mailbox.

### What later steps have to know

- **Step 2:** `ask` returns an `AskError`, which the compiled code turns into a `fail`. `Forked.fork` does not know about handlers for `Fail` between it and its scope
  yet. Panics of the runtime have no position.
- **Step 3:** evidence belongs in `Env`.
- **Step 5:** `Sim` has the choices, but not yet the list of events for a report, nor lost nodes. A stack that is too deep cannot end a run any more.
- **Step 8:** `Ref` is the interface for an actor on another node. Nobody but watchers and askers hears of an actor's end yet, which the cluster needs for names.
- **Native executables have not been tried.** The runtime looks up its fields by name (`Handles.java`), which GraalVM may have to be told of.

## 14. What step 2 did

The compiler has a second target, `Platform.FIBERS`, beside the old one, which `korvai` still uses for everything. So programs keep working until
step 9 removes the old one. [`Pause.kt`](../src/main/kotlin/korvai/Pause.kt) finds out what can pause, gets operands off the stack and says which variables a frame
needs. [`Emit.kt`](../src/main/kotlin/korvai/Emit.kt) makes the two copies of a function and the class of its frames, and
[`Fibers.kt`](../src/main/kotlin/korvai/Fibers.kt) runs the program. `Code`, `Lists` and `Operations` in `korvai.rt` are what compiled code calls.

### How it was checked

- **The existing tests** run on the new runtime: `./gradlew fibersTest`. One that needs something of a later step is skipped and says what: handlers, deterministic
  runs, clusters or Java.
- **With a pause at every operation**, and a stack that is full after three calls: `./gradlew pausesTest`. Otherwise a program pauses only where it
  has to wait, and most code that goes on after a pause would never run. `./gradlew stress` found nothing in the runtime with
  `-Dkorvai.rt.pauses=true` either, only a random program that could lose a message by itself.
- **[`PauseTest.kt`](../src/test/kotlin/korvai/PauseTest.kt)** has the cases of section 6, and runs on every engine.
- **Numbers** from `./gradlew runtimeBench` on the machine of section 12, one run, in nanoseconds:

| | By hand (`Generated.java`) | Compiled | Compiled, old runtime |
|---|---|---|---|
| ping_pong | 49 | 53 | 1,573 |
| ask | 208 | 183 | 11,147 |

On the M4 Pro (14 cores, JDK 25) at commit `2f2e472`, the range of the medians of three runs. The machine was slower that day than for section 13: the code
of step 1, measured again, took 27 for ping_pong and 87 for `ask`.

| | By hand, 14 workers | By hand, 1 worker | Compiled | Compiled, old runtime | Limit |
|---|---|---|---|---|---|
| ping_pong | 27 | 27 to 29 | 31 to 32 | 621 to 697 | 60 |
| ask | 87 to 93 | 87 to 90 | 105 to 110 | 12,585 to 12,678 | 150 |
| spawn | 186 to 193 | 79 to 82 | | | 500, with a message and a reply |

### What differs from the design

1. **A function pauses if its row lets it and something in it can** (4.2). The second part keeps the checks out of functions with a row variable that only compute.
   A function whose row has no effect that pauses can call `map`, whose own row could: it does not pause then, except that the stack may be too deep.
   The caller goes on with that in place (`Ctx.finish`). So there is no need for specialized copies.
2. **No exception tables in compiled code** (4.3). The bodies of `try` and `finally` are functions, as before, and `Regions.tryFinally` calls them.
3. **Tail calls after a pause** are made by the loop that resumes the frames. A function that pauses in its last call leaves no frame at all.
4. **Only calls that can pause count for the depth** (4.8), and only functions with such calls check it. Other recursion ends in a `StackOverflowError`, which is the
   same panic as today. A recursion that waits can go as deep as the heap lets it, up to a million frames.
5. **`ask` is a function of the runtime**, not the one in the prelude, which makes a mailbox for the answer.
6. **A list with more than 16 items that may pause** is made in parts. The code that saves all items before each pause would be too large otherwise.
   For the same reason, a function with very many variables and pauses hits the JVM's limit of 64 KB sooner.

### What later steps have to know

- **Step 3:** `Fail` was an exception that a `handle` caught, so its clause ran after the `finally` blocks of the body and not before them. Section 15 has what
  replaced that.
- **Step 5 to 8:** `Fibers.functions` and `Fibers.effects` list what there is. The compiler refuses all else with `NotYet`.
- **Diagnostics:** a panic of the runtime has the position of the call that paused, but not yet the chain of frames (4.3).
- A frame is used again after it has been resumed, so nothing may resume it twice.

## 15. What step 3 did

Handlers work on the new runtime, those of programs for built-in effects too. `Env` has the list of handlers around the code that runs (`Node`), and a performed
operation looks for the first one for its effect there. [`Handler.java`](../src/main/java/korvai/rt/Handler.java) is both an installed handler and the frame of its
`handle`.

| Clause | What performing the operation does |
|---|---|
| Ends in `resume` in every case | Calls the clause, on the stack |
| Any other | Takes the frames up to the `handle` out of the chain, as a `Resumption`, and runs the clause in place of the `handle`. `resume` puts them back |
| `Fail` | Throws to the `handle`. Frames that have to clean up are kept, and run after the clause |
| Of a handler whose clauses take turns, performed in another fiber | Asks the fiber that the body belongs to (`Request`), and waits for the answer |

`Coroutine.java` is still there. The old runtime needs it, and `korvai` uses that until step 9.

### Numbers

Milliseconds for a warm run on the machine of section 12, the median of 9 after 16 to warm up. The old runtime used the JDK's continuations.

| | Old | New |
|---|---|---|
| 200,000 operations on a state handler | 2.9 | 2.9 |
| 200,000 operations whose clause is `resume(n + 1)` | 3.2 | 2.0 |
| 50,000 operations whose clause goes on after `resume` | 53 | 6.4 |
| 200,000 operations whose clause resumes in one branch only | 119 | 15 |
| 200,000 operations whose clause calls a function value | 169 | 6.8 |
| 100,000 times `recover`, half of which fail | 140 | 14 |

A state handler took 6.5 at first, because a task whose turn is over woke another worker, which then took it away from its caches. Now it just goes on if
nothing else waits for that worker. ping_pong, `ask` and spawn take as long as before.

### How it was checked

- **The existing tests** for handlers run on the new runtime, and none is skipped.
- **Random programs** full of handlers print the same on both runtimes:
  [`RandomHandlersTest.kt`](../src/test/kotlin/korvai/RandomHandlersTest.kt). About 2,000 larger ones did too, before this was a test. That found most of the mistakes
  that now have a test of their own.
- **Twenty fibers at once** with clauses of each kind, for races, also with a pause at every operation.

### What sections 12 to 14 had left open

- **An operation in a `finally` block** whose clause goes on after `resume`: the clause cannot be cancelled while the block runs. After the `handle` that is
  as it was before.
- **A body that its handler has given up** can still perform operations in its `finally` blocks, also with that handler. Such a clause can resume, but what it
  gives does not count, and neither does the `return` clause.
- **Clauses that take turns** run in the fiber that the body belongs to, even while that one waits for something else.
- **`resume` called in another fiber** moves the body there, with the handlers in it. From then on that fiber answers for them. Such a body cannot `receive`, like
  any forked fiber.
- **A `fail`** runs the clause first and then the `finally` blocks. Without a handler it ends the fiber.
- **A `fork` under a handler for `Fail` inside its scope** is a panic if that fiber fails, as before.

### What differs from the design

1. **Clauses do not run on the stack of the operation** unless they are called directly. The body leaves the stack first, so clauses that go on after
   `resume` can be nested as deep as the heap lets them. Up to a million frames, that is: more are a panic, `stack overflow`.
2. **Three things differ from the old runtime** on purpose. A fiber that was started by a `finally` block of a body that was given up can perform operations; it
   was cut off before. Code of such a body does not go on after a `handle` or `timeout` in it. And if a runtime inside another fails, its `finally` blocks run
   before the handlers for `Fail` around it get to know.

### What later steps have to know

- **Step 4:** most of it is there, since steps 1 to 3 needed it. `fibersTest` says what is still skipped.
- **Step 5:** `LiveWorker` lets a task go on if nobody waits. `Sim` must not, as each operation is a choice there.
- **Step 9:** compiled code finds handlers through `korvai.rt.Handler` only, so `Coroutine.java` can go with the old runtime.

## 16. What step 4 did

Fibers, actors, supervision and bounded mailboxes already worked, as steps 1 to 3 needed them. What was missing was `Runtime.deterministic(seed).run`: about 65 of
the 96 tests that were still skipped use it. So that has moved here from step 5.

A deterministic run ([`Sim.java`](../src/main/java/korvai/rt/Sim.java)) has no thread. It is an object on the heap, and the fiber that calls it runs its tasks one
after the other. After 128 of them it lets others have the worker, if they want it.

| | What happens |
|---|---|
| A handler around the run gets an operation from inside | The run stands still until it has the answer, so how long that takes changes nothing. Clauses that only compute are called directly |
| The fiber that has the run is cancelled | The run is cancelled between two of its tasks, and its `finally` blocks run |
| Every fiber in it waits | Its clock jumps to the next timer. Without one, it is a deadlock, and a panic |

### Mistakes from before that this found

`examples/booking.krv` hung, and its test had been skipped so far. The last of these came up in a new random test.

- **A handler's request was forgotten** if a fiber was asked for two of its handlers at once, one inside the other. Whoever had asked waited for ever.
- **A wake got lost** if a body moved on to a third fiber while something in it waited. What it waited for woke the first one, which passed that on to the
  second only. Now each fiber that has had a body wakes the one that has it.
- **`Runtime.live.run` in a function without effects** was an internal error. Such a runtime handles all that waits inside it, so the function's type does not say
  that it pauses. The compiler now knows what comes to such a call (`runs` in [`Pause.kt`](../src/main/kotlin/korvai/Pause.kt)). If a function value hides it, the call
  keeps its stack and blocks its thread, and another worker takes over meanwhile. In a deterministic run the other tasks run on top of it.

### How it was checked

- **The existing tests**: none for this step is skipped any more. `fibersTest` skips only what needs `forAllSeeds` or `replay` (step 5), Java (step 7) and clusters
  (step 8).
- **The examples** `booking.krv` and `race.krv` with a plain loop over the seeds instead of `forAllSeeds`: 2,000 evenings of `booking.krv` hold what it promises, and
  `race.krv` finds its planted race. The programs in [`semantics.md`](semantics.md) print what they should.
- **Random programs** in which several fibers share handlers that are inside each other, with 40 schedules each and live. They know how often each handler has to be
  used. About 2,400 of them were right, with 2, 4 and 14 workers and with a pause at every operation. 961 ran on the old runtime too.

### Numbers

Milliseconds for a warm run on the machine of section 12, the median of 5.

| | Old | New |
|---|---|---|
| 2,000 deterministic runs of an evening in `booking.krv` | 1,502 | 86 |

Handlers, ping_pong, `ask` and spawn take as long as after step 3.

### What differs from the old runtime

1. **The same seed gives another schedule**, but still the same one each time.
2. **Cancelling reaches a run.** Before, a `timeout` around one waited for its end.
3. **A sleep in a handler around a run** takes real time, and not that of the run.
4. **To `resume` the body of a handler from inside a deterministic run** is a panic that says so. It was reported as a deadlock.
5. **Runs do not need a stack of their own**, so a hundred in actors with a deep recursion each no longer crash some of them.

### What later steps have to know

- **Step 5:** `Sim` takes a `Decisions`, as `forAllSeeds` needs it. The program's `Random` has a generator of its own, so another schedule does not change what it
  draws. The list of events for a report and lost nodes are still missing. The two examples can use `forAllSeeds` again in `ExamplesTest`.
- **Step 7:** what blocks a thread can use `LiveWorker.await` and `Live.blocks`, which start another worker if too few are left.

## 17. What step 5 did

`forAllSeeds`, `replay` and the effect `Gen` work on the new runtime, with shrinking and the same reports as before.

- **One search for both runtimes.** What to run next, how to make a failure simpler and what the report says is in
  [`Exploration.kt`](../src/main/kotlin/korvai/Exploration.kt), as an iterator that gives one attempt after the other. So the new runtime can pause in the middle of a
  search, and the old one uses the same code.
- **Inputs come through the handlers around the code.** An attempt puts an entry for `Gen` there
  ([`Properties.java`](../src/main/java/korvai/rt/Properties.java)). Fibers, actors and runtimes inside find it like any handler, and a failure goes no further than that.
- **Faults are not here.** The effect for them breaks simulated clusters, and those are part of step 8.

### How it was checked

- **The existing tests** for properties, inputs, shrinking and replays pass on the new runtime, and so do the properties of `booking.krv` and `race.krv` as they are.
  What `fibersTest` still skips is Java (step 7) and clusters (step 8).
- **One failure on every engine:** a test finds the same simplest schedule on the old runtime, compiled and interpreted, and on the new one with and without a
  pause at every operation. Only the old runtime without the JDK's continuations finds another one, as before: it has more to decide there.
- **250 random programs with random saved schedules** gave the same report, step by step, on one worker, on four, and with a pause at every operation.

### Numbers

Milliseconds on the machine of section 12, the third run in one process.

| | Old | New |
|---|---|---|
| The property of `booking.krv`, 2,000 seeds | 2,471 | 107 |
| The property of `race.krv`, which fails and is made simple | 25 | 5 |

### What differs from the old runtime

1. **Cancelling ends a search.** Before, a `timeout` around `forAllSeeds` waited until all seeds had been tried.
2. **`ask` is called `ask`** in the report about a schedule, and not `sendWithin`.
3. **The body of a handler inside a deterministic run cannot be resumed outside of it**, as when a clause gives its `resume` to an operation that is handled around
   the run. That is a panic. The old runtime could do it. (The panic came with step 4, but it spoke of the opposite case.)

On both runtimes, a report now says if the five seconds to look for a simpler failure were not enough.

A thread that `Runtime.live.run` blocks inside a pure function now ends with the program. It stayed until the process ended.

### What later steps have to know

- **Step 8:** a node that is lost has to drop its fibers without running their `finally` blocks, which `Sim` cannot do yet. `Exploration.Event` has room for the
  node only in the name of the fiber, as before.
- **Step 9:** `Exploration.kt` stays, and `Simulation.kt` goes.

## 18. What step 6 did

[`FiberInterpreter.kt`](../src/main/kotlin/korvai/FiberInterpreter.kt) runs programs on the new runtime without compiling them, and can pause anywhere. Programs use the old
interpreter until step 9, like everything else.

- **A call keeps what it still has to do in an object** (`Run`), and not on the stack. That object is also the frame that the runtime resumes, so
  there is nothing to save when something pauses.
- **It never asks what can pause.** The compiler tells that from types. Here any call may, so the two engines check each other in this too.
- **It walks the syntax tree**, as the old one does, and shares only variables and patterns with it. It uses the first half of the compiler (`Lower.kt`) for one thing: to say
  before a program runs that it needs something of a later step.

### A mistake from step 3 that this found

A clause that takes turns, and that the fiber with the body calls itself, is a plain call inside the body. While it waited for something, that fiber could start
a clause of a handler *inside* that body, for another fiber. This put the body aside, and with it the clause that was not done. Then

- the other clause could use the outer handler as well, so two of its clauses ran at once and a change to a `var` got lost,
- or the first one ended in another fiber, and whoever waited for a turn waited forever, or a failure in the clause went to the wrong place.

Now a handler inside waits until such a clause is done. That is what the old runtime does, and what the new one did already if another fiber had performed the
operation. So a clause that takes turns cannot wait for a fiber that needs a handler in its body: that is a deadlock, as on the old runtime. Only without the
JDK's continuations, where each body has a thread of its own, did the old one get through that.

A failure also went to the wrong place if clauses do not take turns. They still do not wait for each other, but the failure now goes to its own `handle`.

### How it was checked

- **The existing tests** run on it: `./gradlew fibersInterpreterTest`, and `pausesInterpreterTest` with a pause at every operation and a stack that is full after three
  calls. They skip what `fibersTest` skips: Java (step 7) and clusters (step 8). Both are part of `check` and of CI.
- **500 random programs with random saved schedules** gave the same report, step by step, compiled, interpreted, and interpreted with a pause at every operation. A
  smaller test of this kind stays.
- **9,500 random programs in which fibers share handlers**, 42 runs of each, on both engines with and without those pauses. These found the mistake above. The programs now
  also have clauses that wait between reading and writing a `var`, and clauses that use another handler while the body goes on in another fiber.

### Numbers

Milliseconds on the machine of section 12, the median of the last 9 of 25 runs in one process.

| | Old interpreter | New | Compiled, new runtime |
|---|---|---|---|
| `fib(24)`, only calls | 16 | 30 | 1.4 |
| 200,000 operations of a state handler | 40 | 63 | 2.8 |
| A clause that goes on after `resume` | 202 | 99 | 18 |
| `println` | 216 | 128 | 8 |
| Failures that are caught | 245 | 122 | 17 |

So it is up to 2 times slower where nothing pauses, and about 2 times faster where handlers do. That is what a native `korvai run` will be like after step 9. The mistake's
fix changes nothing that can be measured in compiled code.

### What differs from the old interpreter

1. **Recursion goes as deep as in compiled code**, and long expressions need no stack.
2. **A `finally` block, `ask` and a deterministic schedule** are those of the new runtime, as sections 15 to 17 say.

### What later steps have to know

- **Steps 7 and 8:** a new operation needs an entry in `FiberInterpreter.OPERATIONS`, and a test fails without it. Calls of Java have to be added in `function`.
- **Step 9:** `Interpreter.kt` goes, but `Env` and `match` in it stay. The check with `Lower` goes too.
- **Native executables have not been tried** with the new runtime, as in section 13. The interpreter itself looks up nothing by name.

## 19. What step 7 did

Programs on the new runtime can call Java, compiled and interpreted. Programs still use the old runtime until step 9, but the checker already has the new rules, so
declarations have to change now.

- **Two effects.** `Java` is for calls that never wait, and `Blocking` for all others. Both are there by default in `main` and tests, entries can have them, and nothing can
  handle them.
- **Only what is known can have `Java`** (decision 1 in section 10). [`QuickJava.kt`](../src/main/kotlin/korvai/QuickJava.kt) has the classes, less their few methods that do
  wait. For anything else `korvai check` says that it needs `Blocking`. If in doubt a class is not on the list: that costs microseconds, and a mistake would cost a worker.
- **The list is about classes, but a call gets objects.** One of a class that extends `Random` may do anything, and so may the `hashCode` of an object that is put in a
  `HashSet`: that of a `java.net.URL` asks the network. So a call with `Java` looks at the classes of what it is given, and runs like `Blocking` if one is unknown.
- **A blocking call has a virtual thread**, as section 4.5 says, while its fiber waits. In a native executable it is a platform thread, see `Blocking`. Cancelling interrupts it and waits for its end.
- **Java can start programs:** `Live.start` gives a `CompletableFuture`. Cancelling that cancels the program, and it is done only when the program's `finally` blocks are. A
  worker cannot call it, and what the caller wants done afterwards does not run on one either.

### How it was checked

- **The tests for Java run on the new runtime**, compiled, interpreted, and with a pause at every operation: all of them except the one that needs a cluster.
- **The example at the top of [`java.md`](java.md) is a test** now, with a server on the same machine.
- **One worker:** an actor answers 200 messages there while another one waits in a blocking call. And four times as many fibers as there are processors wait in calls while
  another goes on.
- **The list:** a test looks up every class on it, and others try what waits in these classes.

### Numbers

On the machine of section 12, the last of 9 runs in one process, for each call.

| | Old runtime | New, compiled | New, interpreted |
|---|---|---|---|
| `Math.max`, `Java` | 0.03 µs | 0.05 µs | 0.3 µs |
| `StringBuilder.append` or `setLength`, `Java` | 0.7 µs | 0.15 µs | 0.2 µs |
| `Long.parseLong` declared as `Blocking`, one fiber that does nothing else | 0.8 µs | **42 µs** | 45 µs |
| The same in 32 fibers | 1.0 µs | 1.1 µs | not measured |
| `Files.readString` of the README, one fiber | 11 µs | **59 µs** | not measured |

The two slow ones put threads to sleep and wake them for each call. As soon as there is more to do, few of them sleep.

### What differs from the design

1. **Functions with `Java` in their row can pause.** Such a call can turn out to block, and a loop of them has to let others go first.
2. **There is no pool with a size.** Each call gets a new virtual thread, and the JDK decides how many of them run at once.
3. **Functions still cannot be passed to Java**, so the rule about lambdas in 4.7 has nothing to check yet. Callbacks are for later ([`java.md`](java.md#not-in-the-first-version)).

### What later steps have to know

- **Step 8:** the one Java test that is skipped sends an object to another node. (It runs now.)
- **Step 9:** `isInstant` in `JavaCall` and `foreign` in `Runtime.kt` go. A program that reads many small files one after another gets slower then, as the last row shows.
  **Decided:** measure that in real programs first. If it matters, let a worker that has nothing to do after a blocking call look for work for up to 20 µs before it
  sleeps, but not on a single processor. In a test of the hand-off alone that took 3 µs instead of 23. Threads that are used again and look for work too took 0.2 µs, but
  then an interrupt that comes late could reach the next call.
- **v0.5, `korvai build --library`:** its methods can call `Live.start`, and need a way to keep a `Live` between calls.
- **v0.5, libraries on the class path** (done): none of their classes is on the list, so all their calls are `Blocking`, also cheap ones. If a program has
  libraries, what sorts or compares the contents of a collection runs like `Blocking` too, as an object of a library can wait in `compareTo`. A call that blocks
  sets the context class loader of its thread, and puts back what was there, as it can be the thread of a worker.

## 20. What step 8 did

The new runtime has clusters, simulated and live. With that it does everything the old one does, and no test is skipped any more for something that it lacks. Programs still
use the old runtime until step 9.

- **The driver** ([`Driver.java`](../src/main/java/korvai/rt/Driver.java)) is what section 4.5 describes: a worker without work waits in a `Selector` instead of parking, if
  no other worker does. Busy workers look there at every 61st task, and so does `Monitor` every millisecond while anything runs. A program without a cluster has no driver.
- **Connections are tasks** ([`Connection.java`](../src/main/java/korvai/rt/Connection.java)). TLS, the handshake, heartbeats and frames are one state machine that never waits,
  where the old runtime has two threads per connection and one per call. Only looking up a name and deleting the files of dead nodes run on virtual threads.
- **[`ClusterNode.java`](../src/main/java/korvai/rt/ClusterNode.java) is one node**, simulated or live: names, groups, watching, `spawnOn` and flow control. It has a lock of
  its own. Fibers that wait for it pause.
- **Simulated clusters run on `Sim`**, with `partition`, `heal` and `crash`. A node that crashes loses its fibers where they are, and none of their `finally` blocks runs.
- **The protocol is the same**, so nodes on the old and the new runtime can be in one cluster.
- **A node has two main actors**, one in the other. What other nodes start belongs to the outer one, so it ends after the program and before the node leaves.

### How it was checked

- **All tests for clusters run on the new runtime**, compiled, interpreted, and with a pause at every operation. Those with processes of their own do too.
- **Random failures:** three nodes do random things, `partition`, `heal` and `crash` among them, and nobody may wait for longer than its time limit. 4,000 seeds passed on both
  engines and on the old runtime, and 200 are a test now.
- **A cluster with one node on each runtime**, both ways round.
- **A node whose processors all compute without an effect** for longer than the 5 seconds after which a silent node is given up.
- **The live tests again and again** for a minute while three of the four processors were busy.

### Numbers

Two nodes in one process, on a machine with 4 processors, the last of 3 rounds.

| | Old runtime | New |
|---|---|---|
| One `ask` after another | 166 µs each | 53 µs each |
| 100 fibers with 500 `ask`s each | 2,734 ms | 202 ms |
| 500,000 small messages to one actor | 1,465 ms | 398 ms |
| 200 messages of 1 MB, the whole program | 2.2 s | 2.1 s |
| Two nodes that do nothing | 9 ms of processor time a second | 6 ms |

Sending and asking within one node costs what it did before this step.

### What differs from the design and from the old runtime

1. **`Monitor` runs the connections if every worker is stuck** in code without effects. The old runtime has threads for them. Without this such a node was given up after
   5 seconds.
2. **A cluster that is cancelled cleans up:** the `finally` blocks on its nodes run, which they do not on the old runtime.
3. **An `ask` watches the actor on the other node only after 2 ms** without an answer, as most answers come sooner. In a simulation it does so at once.

### What step 9 has to know

- **These go with the old runtime:** `LiveCluster.kt` but for `Address`, `ClusterConfig` and `Discovery`, and `ClusterNode` and the network in `Cluster.kt`. `Channel` in
  `Handshake.kt` stays, as `korvai cluster status` uses it. `Codec.kt` knows a node only as a `Directory`.
- **`Recipient` can go** and `RemoteRef` be a `Ref`. It is there so that jars for the old runtime do not get the new one too.
- **`NodeMain` in the tests** stands in for `korvai run --node`.
- **Native executables have still not been tried**, now with sockets and TLS too.

## 21. What step 9 did

Programs run on `korvai.rt`, compiled, interpreted, as jars and as native executables. The old runtime is gone: `Runtime.kt`, `Effects.kt`, `Simulation.kt`, `LiveCluster.kt`,
`StackRoom` and `Coroutine`, with the old interpreter. That is some 3,500 lines of code and tests less. Nothing uses `jdk.internal` any more, so `--add-exports` is gone too.

- **Virtual threads are left for what may block:** `Blocking` calls, `readLine`, looking up a host's name, the files of dead nodes, and telling Java that a program it has
  started is over. Fibers have none.
- **`ask` is a function of the runtime**, for all engines. Its messages and answers are checked as before: a function in either is an error.
- **`Recipient` stays**, as what an actor here and one on another node have in common.
- **CI** has four jobs instead of five: each engine once as it is, and once with a pause at every operation.

### A lone blocking call

Section 19 left one thing open: such a call took 40 µs, as it wakes two threads. A program that counts the words of 1,006 files took 0.59 s and not 0.43 s, so it did matter.

- **To look for work before sleeping, the idea there, did not help.** A lone call took 8 µs then, but the program was as slow as before: as soon as a read, or what comes between
  two, takes longer than the 20 µs, both threads sleep again.
- **Instead, the worker makes the call itself** if its queues and timers are empty, no other worker is in such a call, and no other fiber could need a handler that the fiber
  is in. Another worker takes its place, which is started for the first such call and then stays, [asleep](#22-on-the-machine-of-the-targets). All other calls get a virtual thread as before.
- **What it costs:** one more thread. Programs that compute took as long with it as without. Cancelling interrupts the call under a lock, so that no later call sees the interrupt.

| | Old runtime | Before this | Now |
|---|---|---|---|
| `Long.parseLong` as `Blocking`, one fiber | 0.9 µs | 41 µs | 0.6 to 0.9 µs |
| `Files.readString` of a tiny file | 4.5 µs | 49 µs | 3.6 to 4 µs |
| Counting the words of 1,006 files | 0.43 to 0.46 s | 0.59 s | 0.45 to 0.47 s |

It still takes 40 µs with a timer on that worker, as inside `timeout`, or in a handler (but not `Fail`) of a fiber that has started others.

### What native executables found

They ran at the first try, but a cluster test failed now and then. A connection told the other node that it is alive only once it had nothing left to read. **A node that was sent more than
it could take for 5 seconds was given up**, on a JVM too. It is in step 8, and showed here because TLS is slower in an executable. Now there is a test for it.

### Numbers

A cloud machine with 4 processors, not the one that the targets are for, and other programs than `actor-perf` runs. `runtimeBench` measures the runtime by itself, and does not say how
`fan_in` and `pairs` do.

| Nanoseconds | 4 workers | 1 worker | Compiled | Target |
|---|---|---|---|---|
| ping_pong, a message | 55 to 76 | 55 to 62 | 60 to 82 | 60 |
| ask | 218 to 226 | 197 to 209 | 242 to 256 | 150 |
| spawn, with a message and its reply | 451 to 491 | 276 to 301 | | 500 |

**`ask` misses its target here**, as did the code before this step on the same day (216 ns). On the machine of section 3 it [meets it](#22-on-the-machine-of-the-targets).
ping_pong and `ask` keep one processor busy.

A whole program as a jar and as an executable, in nanoseconds. A round is a message and its reply.

| | Old jar | New jar | Old native | New native |
|---|---|---|---|---|
| Ping-pong, a round | 2,959 to 3,207 | 138 to 218 | 3,292 | 163 to 184 |
| `ask` | 5,614 to 6,471 | 226 to 272 | 7,741 | 294 to 584 |
| `spawn` with an `ask` | 16,512 to 17,577 | 336 to 549 | 22,229 | 494 to 791 |
| Four fibers that send to one actor, a message | 314 to 361 | 139 to 189 | 440 | 167 to 199 |
| Four pairs at once, a round | 782 to 866 | 63 to 75 | 714 | 112 to 199 |

A jar has grown from 1.39 to 1.46 MB. To start and print a line takes 0.18 s, as before.

### How it was checked

- **All tests, on both engines, and again with a pause at every operation.** 325 of them in a native executable, with clusters over sockets and TLS.
- **217 random programs with handlers** have to print what they printed on the old runtime, which was written to a file before it went.
- **Faults put in on purpose** in what is new for blocking calls: each makes a test fail.

## 22. On the machine of the targets

The whole `actor-perf` suite on the M4 Pro (14 cores), at commit `9cfaa45`, in nanoseconds with cores kept busy in brackets. Korvai ran on JDK 25 GA past its version check, so its
numbers are provisional. The machine was 30 to 40% slower that day than in earlier runs, so compare only within the table.

| Default mode | ping_pong | fan_in | spawn | ask | pairs |
|---|---|---|---|---|---|
| Target | 60 (~1) | 80 | 500 | 150 (~1) | 20 |
| **Korvai** | 32 (1.0) | 80 | 304 | 130 (1.9) | 9 |
| Korvai `acda89a` | 511 (2.8) | 154 | 8,651 | 6,496 (5.3) | 121 |
| spindle, written by hand | 12 (1.0) | 92 | 326 | 28 (1.0) | 8 |
| Tokio | 53 (1.7) | 276 | 710 | 115 (1.7) | 22 |
| actix | 67 (1.0) | 427 | 417 | 244 (1.0) | 23 |
| kameo | 356 (1.6) | 373 | 2,149 | 376 (1.6) | 71 |
| Virtual threads by hand | 1,696 (3.3) | 83 | 1,487 | 3,235 (3.4) | 61 |
| Cajun | 1,935 (3.0) | 307 | 9,000 | 5,318 (4.4) | 107 |

**All times are within the targets**, `fan_in` only just. `ask` kept 1.9 cores busy and not about one, but only 1.0 after the fix below.

### One blocking call made two workers of one

[Found with these runs](https://github.com/CajunSystems/korvai/issues/55): on one thread, `fan_in` took 64 ns, and 17 without the calls that read the processor time before and after each
run. The worker that takes over for a blocking call stayed, and from then on both worked. So a program on one processor had two workers that took turns on it.

- **No more than as many as there should be are woken now**, however many there are. Those whose threads are blocked do not count.
- **If there are too many, one gives its tasks to the others and sleeps.** That is so after a blocking call, or if one wakes up for its timer or a socket. Each looks after it
  has slept, and before every 61st task.
- **A fiber that is alone on its worker has to look too**, whenever its turn is over. It just goes on then, and its worker takes no other task. That was missing at first: with
  such a fiber on every worker nobody looked, and in most tries one too many worked until one of them ended.
- **It sleeps and does not end**, as the next lone call needs it again. Such a call takes as long as before.
- **Whoever is about to block looks for work once more**, as nobody was woken for what came just before that.

The benchmark program on the cloud machine with one worker, two runs each:

| Nanoseconds (cores busy) | Before | Now |
|---|---|---|
| fan_in | 248 to 251 (1.9) | 79 to 86 (1.0) |
| spawn | 699 to 700 (2.0) | 319 to 350 (1.0) |
| pairs | 110 to 122 (2.1) | 67 (1.2) |
| ping_pong | 50 to 53 (1.0) | 56 to 60 (1.0) |
| ask | 226 to 236 (1.1) | 245 to 253 (1.1) |

With all four it made no difference beyond the noise, which is some 15%.

And on the M4 Pro, at commit `db6783c`. Tokio, spindle and the virtual threads by hand were within 5% of the run before:

| Nanoseconds (cores busy) | ping_pong | fan_in | spawn | ask | pairs |
|---|---|---|---|---|---|
| One processor, before | 34 | 64 (2.0) | 281 (2.0) | 125 | 31 (2.1) |
| One processor, now | 34 | 22 (1.0) | 138 (1.1) | 125 | 44 (1.1) |
| Default mode, before | 32 (1.0) | 80 | 304 | 130 (1.9) | 9 |
| Default mode, now | 35 (1.0) | 78 | 300 | 129 (1.0) | 8 |

- **On one processor `pairs` is slower**, since two workers did run it side by side before. Tokio takes 51 ns there.
- **`ping_pong` and `ask` do not pay for the fix**, as it had seemed on the cloud machine.

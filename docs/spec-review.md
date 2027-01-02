# Review of the draft spec

The core idea holds up: the counter and chat examples run on handlers, and supervision could be written in
Korvai itself. The problems below are mostly places where the types in the spec cannot be checked as written.
They had to be settled before phase 2, because the checker turns each one into a rule.

"Now" says what the phase 1 interpreter did. "Proposed" was the recommendation at the time.

## Decisions (27 Dec 2026)

- **One instance of each effect per row.** Combine errors with a sum type, using `mapFail` to wrap them. Chosen over a
  row entry per error type because it can be loosened later without breaking most programs. That has happened: one `Fail` can now have
  [several types](https://cajunsystems.github.io/korvai/errors/), `Fail[A | B]`, without a second entry. Joining a
  cancelled task is a panic all the same, as it is a mistake of the program and no error that every `join` should have in its row.
  `joinOption` returns `None`.
- **The other proposals below are adopted**, with these shapes:
  - `Actor[M]` is `receive`, `receiveWithin`, `self` and `watch`; `Actors` is `send` and `spawn`. `watch` belongs with
    `M` because it delivers to the caller's own mailbox: `watch(ref) { event -> message }`.
  - A supervised child has a typed key: `childKey[M](name)`, `child(key, start)` and `findChild(sup, key, within)`.
    Keys compare by identity, so no cast is needed. `narrow` is gone.
  - A failure and a bug are different: `Failed(error)` and `Crashed(message)`. `decide` sees only the first, with its
    own type. A crash always restarts.
- **Modules:** one file is one module, private unless `pub`, explicit imports. `pub` functions write their types and row.
- **A function that writes its result type also states its row**, and no row means pure. Leaving out the result type of
  a private function infers both.

### Found while building the checker

- **A row variable can hide a second `Fail`.** `fun a[e](g: () -> Int / e): Int / e = recover({ g() + fail(1) }) { ... }`
  looks fine, but `recover` would also catch a `Fail[String]` from `g`. The checker works out that `a`'s `e` may only
  contain `Fail[Int]` and enforces it at each call. The limit is not visible in `a`'s signature. If the types agree, the
  inner handler does catch `g`'s failure.
- **`scope { fork { ... } }` is rejected**, because its result is the `Task`. End the scope with `()`, or join.
- **Being inside a `scope` is not tracked.** `fork` without one is still a panic, since the row only says `Fiber`.
- **Actors that outlive a handler** (point 6) are rejected, unless they are started by a function that comes out of a data structure.
- **Methods need a type that is already known**, so `fun f(x) = x.size()` needs an annotation on `x`.
- **Local functions are not generic**; only top-level ones are.

### Found while building the deterministic runtime

- **Switching happens only at effect operations** (and when something blocks). Fibers share no other state, since a
  `var` cannot reach another fiber, so nothing is missed.
- **Seeds sample, they do not prove.** 10,000 passing seeds are strong evidence, not all interleavings.
- **The schedule is simplified, the seed is not.** `--seed` replays the original run and simplifies it again.
- **A deadlock is a panic** that names the waiting fibers. So is a run of more than a million steps, unless `maxSteps` allows more.
- **Handlers from outside the run** keep working, but `readLine` on the real terminal is refused.
- **No trailing lambda in an `if` or `match` head** is easy to trip over. So now the first `{` opens the body, and only if that cannot be parsed it is tried as a lambda.

## Settled before the type checker

### 1. A row with two `Fail`s is ambiguous

Rows are sets keyed by effect, but `{Fail[NetError], Fail[Timeout]}` holds two instances of one effect. After
erasure, a handler for `Fail[NetError]` cannot tell that a `Timeout` is not its own. The same happens with
`recover(body)` when `body`'s own row variable `e` also contains `Fail`: `recover` catches errors it was never
meant to see. "Duplicates do not matter" rules out Koka's fix, which relies on duplicates.

- **Now:** the innermost `Fail` handler catches every failure.
- **Proposed:** one instance of each effect per row; combine errors with a sum type. It keeps inference
  principal and errors readable. The cost is wrapping errors when composing functions. The alternative, a row
  entry per error type, is nicer to use but needs type tags at run time.

### 2. `Actor[M]` mixes two effects

`receive` and `self` depend on `M`; `send`, `spawn` and `watch` do not. That is why the spec needs `Actor[_]`
for `ask` and `broadcast`, and a wildcard inside a row has no unification rule. It also lets a forked fiber
call `receive()`, giving a single-consumer mailbox two consumers.

- **Now:** one effect; `receive` in a forked fiber is a panic.
- **Proposed:** `Actor[M] { receive, receiveWithin, self }` and `Actors { send, spawn, watch }`. `fork` then
  refuses a body whose row contains `Actor[M]`.

### 3. `watch` delivers messages the actor's type does not mention

`watch` puts `Down(ref, reason)` in a mailbox of type `M`. Nothing checks that `M` has such a constructor, and
`Restarted(ref)` would crash the spec's own chat room, whose `RoomMsg` has no case for it.

- **Now:** as the spec says, matching constructors by name.
- **Proposed:** `watch(ref, { event -> RoomMsg })`: the watcher says how to turn the event into its own
  message. This also removes the need to name a `Ref` whose type is unknown.

### 4. Variance, `Any` and `narrow`

- `Ref` is contravariant, so `Ref[SessionMsg]` is **not** a `Ref[Any]`; it is the other way round. Every
  `Ref[Any]` parameter in the spec (`watch`, `Down`) should be `Ref[Nothing]`.
- `narrow` is described as restricting a protocol, which is safe, but the counter example uses it to turn an
  untyped lookup result into a `Ref[CounterMsg]`, which is an unchecked cast.
- Subtyping (`Any`, contravariance, row subsumption) and Hindley-Milner inference do not combine cheaply.

**Proposed:** no subtyping. `Nothing` is a fresh type variable, subsumption comes from open rows, and children
are looked up by a typed key (`ChildKey[M]`) that returns a `Ref[M]`. `ref.contramap(f)` covers adapting.

### 5. `fork`, `spawn` and `ChildSpec` lose their effects

`fork[A](body: () -> A / {Fiber | e}): Task[A]` mentions `e` but never says who performs it, so forking would
launder effects: a function could do `Net` in a fiber without `Net` in its row. That breaks the "effects are
permissions" promise.

**Proposed:** operations may have rows, `fork[A, e](body: () -> A / e): Task[A] / e`. `spawn` likewise, with the
body's `Fail` removed, since it becomes a `Down`. `ChildSpec` needs `e` as a parameter.

### 6. What a handler means once its body forks

The spec does not say what happens when a fiber performs an operation whose handler belongs to its parent. The
"tail-resumptive fast path" makes it visible: as a direct call, the clause runs in the performing fiber, so two
fibers race on `runState`'s `var s`. Without it, clauses run one at a time, and one that blocks stalls every
other fiber. The chat example lost messages this way during development.

- **Now, and proposed:** a tail-resumptive clause runs in the performing fiber, unless a clause of that handler
  assigns a captured `var`, or calls a function that may; then all of them run one at a time.
- **Settled:** no function that uses a `var` from outside itself can reach the body of a `fork` or `spawn`. The checker
  follows functions through the whole program for this; see [`compiler.md`](compiler.md).
- **Settled:** a fiber or actor may not use a handler installed inside its scope, which it could outlive. Of the 160 or so places
  in the tests, examples and docs that start an actor, this rejected three, and one more that starts a fiber. A `scope` fixes each.

### 7. Cancellation is not a `Fail`

If cancellation arrives as `Fail[Cancelled]`, any generic `recover` swallows it and the task carries on.

- **Now, and proposed:** cancellation only runs `finally` blocks and cannot be caught. `Fail[Cancelled]` is what
  `join` raises for a task that was cancelled, a case the spec leaves out.

### 8. Supervision needs primitives the spec does not have

Restarting under the same `Ref` means running a new body on an old mailbox, which `spawn` cannot do. So
strategies are "ordinary code" only if something like `restartChild` is public.

- **Now:** a small `Supervision` effect (start, halt, restart, release, incarnation); `supervise` is Korvai code in
  the prelude. Incarnation numbers stop a stale crash report from restarting a child twice.
- `Resume` is dropped: a failed child's continuation is gone, so there is nothing to resume.
- A child that returns normally is not restarted. The spec does not say.

## Smaller corrections

| Spec | Problem | Now |
| --- | --- | --- |
| `Console.println(ask(...))` in the counter | Passes an `Int` to `println(s: String)` | `.toString()` |
| `main(): Unit / {Console, Java}` | `app()` can also fail with `Timeout` | Row corrected in the example |
| Actors at the end of `main` | "The scope waits for all" would never return, since actors loop forever | Tasks are joined; actors are stopped, last started first |
| `scope` around `fork { fail(e) }` | Which comes first, the outer handler or cancelling siblings? | Siblings stop, then the scope re-raises |
| "Lexical scope" for handlers | The rule described is dynamic scope | Dynamic, as described |
| `{ ... }` | Both a block and a function of no arguments | Block after `=` or `->` and as a statement; function elsewhere |
| `match f() { ... }` | `{` could be a trailing lambda | It opens the body. Only if that cannot be parsed, it is a trailing lambda; `korvai fmt` adds parentheses |
| Line breaks | Not mentioned | End a statement, except inside `( )` and `[ ]` |
| `xs.map(f)` vs `fun map(xs, f)` | Method calls are never defined | `x.f(a)` is a field, a built-in method, or `f(x, a)` |
| "Tail calls between actor functions" | Phase 4 only turns *self* calls into loops | All tail calls are safe, mutual ones and those of function values included |
| `Int` | No width | 64-bit, wrapping |
| Pure annotation on Java calls | A way around `--deny Java` | Not built; `--deny` should report these annotations |
| Pinning by `synchronized` | Listed as a risk, but fixed in JDK 24 | Only native frames still pin |

## Missing from the spec

- **Modules and visibility.** "Public functions must annotate" had no way to say public, and there were no imports.
  Both are now implemented.
- **`finally` and `use` syntax.** `try { } finally { }` is implemented; `use` is not.
- **`Net`** is used throughout but is not in the table of built-in effects.
- **Equality, ordering and `toString` on generic types.** `Map` keys need the first. Without type classes these have
  to be built in.
- **Partial handlers.** Now a handler must cover every operation of its effect.

## Found while building phase 4

- **Continuations cannot change threads.** The spec captures every handler that is not tail-resumptive with the JDK's
  `Continuation`. That only works if `resume` is called by the thread that ran the body. When `resume` escapes its clause
  (stored, passed on, or called inside a function), the handled computation gets a virtual thread instead.
- **"Tail-resumptive means a direct call" is not enough when the body forks.** Two fibers can perform at once, so a clause
  that assigns a captured `var` could run twice at the same time. Such clauses take turns.
- **The stack.** Suspending a virtual thread takes stack for each of its frames, so it can fail with half of the stack
  free. The JDK's locks do not recover from that, so the runtime is built around it. See [`compiler.md`](compiler.md).

## Found while building bounded mailboxes

- **`onFull = Fail` has no type.** `send` would have to declare a failure that depends on how its target was spawned, which
  a `Ref` does not say. So the sender chooses: `sendWithin(ref, msg, 0.seconds)` fails with `Timeout` if there is no room.
- **`DropOldest` is added**, as in Cajun. `Block` is the default, also as in Cajun.
- **What the runtime sends has no limit.** Otherwise a full mailbox could lose a `Down`, or a supervisor the news of a failure.
- **`finally` blocks do not wait for room.** Whoever has to make room may itself be waiting for the block to end. The message still gets its turn.
- **A sender whose own mailbox is full** panics when it sends to itself, since nobody else can make room.

## Not implemented yet

`Channel`, the `Java` effect, `use`, a real `Net` and
`Ref.contramap`.

# What is guaranteed

What a program can count on when things fail, are cancelled or happen at once. The programs on this page run whenever Korvai
is tested, on the deterministic runtime, where the clock is made up, so the times they print are exact. For what holds between nodes, see
[Clusters](cluster.md).

This page is for looking things up. The [language tour](https://cajunsystems.github.io/korvai/tour/) explains effects, fibers, actors and supervisors first.

## Three ways to end

| | Comes from | Who sees it |
| --- | --- | --- |
| **A failure** | `fail(error)` | The nearest handler of `Fail`, such as `recover`, that takes errors of this type. A `recover` with cases for other types is passed, as if it were not there. Without one it ends the fiber or actor. It is in the row, and `main` has to handle it or [name it in its type](https://cajunsystems.github.io/korvai/errors/#what-nobody-handles) |
| **A panic** | A bug: division by zero, a failed `assert`, a full stack | No handler. It ends the actor, or the program if there is none. Supervisors and watchers see `Crashed(message)` |
| **Cancellation** | `cancel`, a failing sibling, an actor's owner, a handler that does not resume | Nobody. Only `finally` blocks run |

- **The first problem counts.** If a `finally` block crashes while something else is ending its fiber, the first reason stays, and
  the crash is printed on standard error. So is a crash while an actor is being stopped, or in a body that its handler has given up.
- **The case runs first, then the `finally` blocks** that the error has left, from the inside to the outside. That is so however many
  `recover`s it has passed. A fiber that fails ends first, with its `finally` blocks, and then its scope fails.
- **A `fail` in a `finally` block** goes to the handlers around it like any other. If one of them is what is ending the
  block's body already, its clause runs again, and what it gives then is dropped.

## What a row leaves out

No row means that a function performs no effects. A top-level `val` never has one, so nobody can see when it is evaluated, and it can use those further down.
Those that need each other's value are an error where the `val`s themselves show it. If they only do so in a function or a lambda, which may run later or never, it is a panic when it happens. A panic is not an effect, since it is a bug, so no row tells of it.

A `var` that a function uses only inside itself is nobody else's business, so no row tells of that either. A function value that uses a `var` from
outside is another matter: it can remember something from one call to the next, so the same argument can give another result. Its row has the
effect `Mutation`, also if it only reads the `var`:

```korvai run
fun counter(): ((Int) -> Int / {Mutation}) = {
  var n = 0
  { x -> { n = n + x; n } }
}

fun main() = {
  val add = counter()
  println("${add(1)} ${add(1)}")
}
```

```output
1 2
```

`counter` itself is pure, as each call makes a new `var`. The parentheses are needed, since a row after a result type belongs to the function
that is declared. Nothing handles `Mutation`, and `main`, tests and entries may have it. [`mutation.md`](https://github.com/CajunSystems/korvai/blob/main/docs/mutation.md) has the details.

Such a function cannot reach another fiber or actor: see [who can use a `var`](compiler.md#who-can-use-a-var).

## Handlers

- **Which handler:** the innermost one around the place where the operation is *performed*, at that time. But a handler does not
  get what a function does that was passed in, unless the type of that function names the effect: `f: () -> A / {Log | e}`. With
  `f: () -> A / e` it goes past, to whoever passed `f`. [`handlers.md`](https://github.com/CajunSystems/korvai/blob/main/docs/handlers.md) has the details. Fibers and actors
  also use the handlers around the place where they were started, except that a failure ends them and goes no further.
- **At the same time:** clauses of one handler can run at once for different fibers, unless one of them changes a `var` or calls a
  function that may. Then all of them take turns, so handler state needs no lock.
- **Several handlers that change the same `var`** take turns too, if they are around each other, such as the parts of one `handle`. Handlers
  between them wait as well. What a clause starts is part of its turn, so it can use them in a fiber of its own.
  The exception is a handler whose clause calls `resume` in another fiber: from then on it takes no turns with those around it. Keep what they
  share in an actor.
- **A turn ends** with `resume` or the end of the clause. A clause that waits for a fiber of the body, which needs a clause that has to wait for
  this turn, never ends. In a deterministic run that is a `deadlock`. Both of these have to be there: a `var` that the handlers share, and a clause
  that waits for the body. Here `finish` waits for the fiber, and the fiber waits in `take()` for the end of `finish`:

```korvai
effect Order { finish(t: Task[Unit]): Unit }
effect Stock { take(): Unit }

fun main() = Runtime.deterministic(1).run {
  var changes = 0
  handle { scope { val t = fork { Clock.sleep(5.millis); take() }; finish(t) } }
  with Order { finish(t) -> { changes = changes + 1; join(t); resume(()) } }
  with Stock { take() -> { changes = changes + 1; resume(()) } }
  println(changes.toString)
}
```

  So give each handler a `var` of its own, and put them together at the end. Then they share nothing, and neither waits for the other:

```korvai run
effect Order { finish(t: Task[Unit]): Unit }
effect Stock { take(): Unit }

fun main() = Runtime.deterministic(1).run {
  var orders = 0
  var taken = 0
  handle { scope { val t = fork { Clock.sleep(5.millis); take() }; finish(t) } }
  with Order { finish(t) -> { orders = orders + 1; join(t); resume(()) } }
  with Stock { take() -> { taken = taken + 1; resume(()) } }
  println((orders + taken).toString)
}
```

```output
2
```

  If they have to share it, let the body wait for the fiber, and not the clause:

```korvai run
effect Order { finish(): Unit }
effect Stock { take(): Unit }

fun main() = Runtime.deterministic(1).run {
  var changes = 0
  handle { scope { val t = fork { Clock.sleep(5.millis); take() }; join(t); finish() } }
  with Order { finish() -> { changes = changes + 1; resume(()) } }
  with Stock { take() -> { changes = changes + 1; resume(()) } }
  println(changes.toString)
}
```

```output
2
```

- **Blocking:** a clause that waits holds up the fiber that performed the operation. It also holds up others that use the
  handler if its clauses take turns.
- **Cancelling:** a clause whose last step is `resume` is cancelled with the fiber that performed the operation. Where clauses take turns it
  runs to its end first. A clause that does more after `resume`, or never calls it, is cancelled with the `handle`, so a `timeout` in the
  body does not cut it off.
- **Failing:** a failure in a clause is one of the whole `handle` expression, whichever fiber performed the operation.
- **Several `with` parts** are handlers around each other: the first is the innermost. What a clause or a case of one performs or fails with goes to those below it.
- **An error of a callback** goes to a handler of the function that it was passed to only if the type of the callback names it: with `f: () -> A / {Fail[StoreError] | e}`, all
  but a `StoreError` goes to the caller. That is so for a fiber that `f` forks, too.
- **`resume`** works once. A second call is a panic.
- **What is around `resume` is around the rest of the body.** A `timeout` there cuts off the body, and if the clause calls it in a fiber, the
  body is cancelled with that fiber.
- **Giving up:** a clause that ends without `resume` ends the `handle`. First the `finally` blocks in the body run. Their operations still get
  their answers, also from this handler and in fibers.
- **After the end:** a fiber or actor may not outlive a handler that it uses. It ends with the `scope`, actor or runtime that it was
  started in, so that has to be inside the handler. `Fail` does not count, since a failure goes no further than the actor:

```korvai error
effect Log { log(line: String): Unit }

fun silent[A, e](body: () -> A / {Log | e}): A / e = handle body() with Log { log(_) -> resume(()) }

fun logger(): Unit / {Actor[String], Log} = { log(receive()); logger() }

fun main() = {
  silent { scope { send(spawn("logger") { logger() }, "in time") } }
  silent { send(spawn("logger") { logger() }, "too late?") }
}
```

```output
demo.krv:9:17: error: this actor can outlive the handler for Log, which it uses
 9 |   silent { send(spawn("logger") { logger() }, "too late?") }
   |                 ^
   = fix: put it in scope { ... } inside the handler, so that it ends first
```

  The check follows functions by their names, through calls and parameters, but not one that comes out of a `var`, a data structure, a call
  or an `if`. If such a function starts an actor that outlives its handler, that is still a crash: `the handler for Log has already returned`.

## Fibers

- **A scope ends when all of its fibers have.** None is left behind, whether the scope succeeds, fails or is cancelled.
- **One failure cancels the rest.** The scope then fails with the first one. If two fibers fail at the same time, the other failure is lost.
- **A failure goes to the scope, not to where the `fork` stands.** A `recover` between the two could not catch it, so the checker rejects
  a `fork` there that can fail with an error that the `recover` takes. One with cases for other types is passed, and so is a function that names other errors in the type of its callback. Where it cannot see that, as when another function does the forking, the failure is a panic. Put a
  `scope` inside the `recover`, or `recover` inside the `fork`.
- **Cancelling is cooperative.** A fiber notices at its next effect operation, or at once if it is waiting in one. `recover`
  does not catch it. A call of Java is interrupted, and what it returns or throws then does not count.

### `race` and `timeout`

- **`race` goes to the first to end**, whether with a result or a failure. If that is not what you want, `recover` in the functions
  themselves.
- **Both wait.** The others are cancelled, and have run their `finally` blocks when `race` returns. So has the body of a `timeout`
  when it gives `None`.
- **`timeout` hides no failure.** `None` means that the body was cut off, and nothing else. If the body fails or panics in time, so
  does `timeout`, even if `finally` blocks go on until after the limit. In the same way, what a clause gives up with in time still counts then,
  whichever fiber has performed the operation. A failure in a `scope` inside the body is that scope's own
  until it has ended, so if the time is up while it still cleans up, that gives `None`. If a `finally` block crashes because of being
  cut off, that is printed.
- **A function that lost a `race` cannot fail it.** If it panics after that, the panic is printed, as it is a bug. The same goes for
  a fiber that panics when its `scope` has already failed.
- **A result is not thrown away.** If the time is up just as the body ends, `timeout` gives `Some(result)`: it may be a message that
  was received. A body that has more to do after `receive` can still lose the message when it is cancelled there.
- **A `timeout` is a scope, and so is each function of a `race`.** It ends when the fibers forked in it have, and then stops the actors
  spawned in it.
- **The body of a `timeout` stays in its fiber**, so it can use a `var` and `receive`. The functions of a `race` get fibers of their
  own and cannot.
- **The limit goes by the `Clock` around the `timeout`**, so tests need not wait for it. If that is a handler whose `sleep` changes a
  `var`, it does one `sleep` at a time, so the limit holds up the body's own.

```korvai run
fun fetch(name: String, d: Duration): String / {Clock, Console} =
  try {
    Clock.sleep(d)
    name
  } finally {
    Clock.sleep(1.second)
    println("${name} is closed")
  }

fun main() = Runtime.deterministic(1).run {
  val start = Clock.now()
  println(race([{ fetch("near", 1.second) }, { fetch("far", 1.minute) }]))
  println(timeout(2.seconds) { fetch("late", 1.minute) }.toString)
  println("${Clock.now() - start}")
}
```

```output
near is closed
far is closed
near
late is closed
None
6s
```

- **What is over stays over.** If a body is cut off, a `handle` or `recover` in there that ends with a value while it cleans up does not bring
  it back: the `timeout` still gives `None`. So it is if the body waited for a fiber when the time ran out, and a clause for the `finally`
  block of that fiber gives up later.
- **The first problem counts, unless the next one ends more.** An error that is on its way out stays the reason if a `finally` block fails
  as well, itself or in a clause that it calls. The second one is printed. But if only a part was cut off, as by a `timeout`, and an error
  that nothing in the fiber handles comes out of its `finally` block, then that error counts, as it ends the fiber.
- **A limit that runs out during the cleanup is not the reason for it.** The reason is what was over when the block began. So if an error of the block
  has a `recover` inside that limit, its case runs to the end and its result counts.
- **The end of a `timeout` and a `join` are places to notice** that something further out is over, as an operation is.
- **At the same moment** nothing says which of two limits is first.
- **A `finally` block can `joinOption` a task that has failed**, which gives `None`. `join` is a panic there, as for one that was cancelled.

### The limits of cancelling

Cancelling has two limits. A computation without effects goes on to its end, and its scope waits for it. So does a call of Java that
ignores interrupts, and then `race` and `timeout` wait too. And a `finally` block is
not interrupted, however long it takes:

```korvai run
fun count(n: Int, acc: Int): Int = if n == 0 { acc } else { count(n - 1, acc + 1) }

fun main() = Runtime.deterministic(1).run {
  scope {
    val busy = fork { count(1_000_000, 0) }
    cancel(busy)
    // Its result if it was too late to cancel it, or else None.
    println("busy: ${joinOption(busy)}")
  }
  val start = Clock.now()
  scope {
    val slow = fork { try { Clock.sleep(1.minute) } finally { Clock.sleep(5.seconds) } }
    Clock.sleep(1.second)
    cancel(slow)
  }
  println("the scope took ${Clock.now() - start}")
}
```

```output
busy: Some(1000000)
the scope took 6s
```

Call `yield()` now and then in a long computation that should be possible to cancel, and put a limit on what a `finally` block waits for.

## When the program is asked to end

Kubernetes, Docker and `kill` do that with the signal `SIGTERM`, and Ctrl-C with `SIGINT`. A terminal that is closed does it with `SIGHUP`:

| | What happens | For at most |
| --- | --- | --- |
| 1 | `serve` answers what it was asked, `waitForStop()` returns, and the program can end by itself. Without either, this is left out | 10 seconds, or 2 more than a longer `stopTime` of the server |
| 2 | What still runs is cancelled, just as a fiber is: `main` first, then its actors. Their `finally` blocks run | 10 seconds |
| 3 | A node of a cluster says goodbye. Until then it is a member, so a `finally` block can still send messages | 2 seconds |
| 4 | The process ends, whatever still runs, with the code for the signal: 143, or 130 for Ctrl-C and 129 for a closed terminal | |

- **Kubernetes waits for 30 seconds** before it kills a pod, which is enough. Docker alone waits for 10, and `docker stop --timeout 30` for longer.
- **Asked once more, it ends at once,** without the rest. That is for a second Ctrl-C, when something hangs.
- **A computation that never pauses** does not see that it is cancelled, as [above](#the-limits-of-cancelling), so that takes all of the 10 seconds.
- **A process that is killed,** with `kill -9` or because it has no memory left, runs none of this. What has to survive that must be written down before.

`waitForStop()` has the effect `Shutdown`. An actor ends with what is in its mailbox when `main` does, so `main` asks it for its last answer first:

```korvai check
type Msg = Save(text: String) | Finish(reply: Ref[Unit])

fun store(): Unit / {Actor[Msg], Actors, Files, Fail[FileError]} = match receive() {
  Save(text) -> { appendText("notes.txt", text); store() }
  Finish(reply) -> send(reply, ())
}

fun main() = {
  val notes = spawn("notes") { store() }
  send(notes, Save("hello"))
  waitForStop()
  // It has done all that came before this once it answers.
  recover({ ask(notes, { r -> Finish(r) }, 5.seconds) }) { e: AskError -> println("not all is saved: ${e}") }
}
```

A test says when the end comes, with a handler: `handle { main() } with Shutdown { waitForStop() -> { Clock.sleep(1.minute); resume(()) } }`. Or it stops a [node of a simulated cluster](cluster.md#storms).

## Actors

- **One message at a time**, and those from one sender in the order in which it sent them.
- **An actor belongs to whoever spawned it:** it is stopped when the actor, scope or `main` around the `spawn` ends, the last one
  started first. Its `finally` blocks run.
- **After it has ended**, messages to it are dropped without a word. `watch` tells how it ended, even if that was before.
- **A failure that nobody watches** is printed on standard error.

### When a supervised actor fails

| | What happens to it |
| --- | --- |
| Its `Ref` | Stays the same. Whoever has it need not do anything |
| The message it was working on | Lost. It is not given to the new run, since it may be what broke the old one |
| Messages in its mailbox | Kept, in order. More can be sent in the meantime |
| Its state | Lost: the new run starts from the function in the `ChildSpec`. What has to survive belongs behind an effect, as in [`booking.krv`](../examples/booking.krv) |
| Actors it had spawned | Stopped before the new run starts |
| Those who `watch` it | Get `Restarted`, and `Down` only once it is not restarted any more |

- `decide` chooses for failures. A crash always restarts, and an actor that returns is not restarted.
- After more than `maxRestarts` within the given time the supervisor stops its children and fails with `SupervisorGaveUp`.
- `supervise(..., backoff = Backoff(first, max))` waits before a restart, twice as long each time. The supervisor goes on
  looking after the others. It measures this, and the time for `maxRestarts`, without the clock that `now` shows, which somebody can set.
- Mailboxes have no limit unless they get one, so a child that keeps failing can fall behind. Use `Bounded`.

### What `ask` can say

| | Meaning |
| --- | --- |
| A result | The actor answered |
| `Gone(reason)` | It ended without an answer, or its node was lost. This comes at once. The request may have been handled |
| `TimedOut` | No answer in time. The request may be handled still |

An actor that is restarted is not gone, so an `ask` that it failed on ends with `TimedOut`, and one still in its mailbox gets
its answer:

```korvai run
type Msg = Square(n: Int, replyTo: Ref[Int]) | Bad(replyTo: Ref[Int])

fun squares(): Unit / {Actor[Msg], Actors, Fail[String]} = match receive() {
  Square(n, r) -> { send(r, n * n); squares() }
  Bad(_) -> fail("bad")
}

val key: ChildKey[Msg] = childKey("squares")

fun try3(s: Ref[Msg]): Unit / {Actors, Fiber, Console} = {
  val asks = [{ r -> Bad(r) }, { r -> Square(3, r) }]
  println(par(asks) { mk -> recover({ ask(s, mk, 2.seconds).toString }) { e -> e.toString } }.toString)
}

fun main() =
  handle Runtime.deterministic(1).run {
    val sup = spawn("sup") {
      supervise(OneForOne(3, 10.seconds), [child(key, { squares() })], backoff = Backoff(1.second, 1.minute))
    }
    try3(findChild(sup, key, 1.second))
    try3(spawn("alone") { squares() })
  }
  with e: AskError -> println("no child: ${e}")
```

```output
["TimedOut", "9"]
["Gone(Failed(\"bad\"))", "Gone(Failed(\"bad\"))"]
```

So neither error says that nothing was done. Make requests safe to repeat, or undo them, as `book` in
[`booking.krv`](../examples/booking.krv) does.

## Deterministic runs

In a deterministic run, a number called the seed decides the order in which fibers and actors take turns. [Testing concurrency](https://cajunsystems.github.io/korvai/testing/)
shows what that is good for.

- **A run depends only on the program and its seed.** The same seed on the same version of Korvai gives the same run on every machine
  and both engines.
- **Fibers switch only at effect operations.** That is enough, because they share nothing else.
- **`forAllSeeds` is a sample, not a proof.** It says that none of those inputs and schedules failed.
- **What it reports is simple, not always the simplest.** It looks for five seconds, for a failure in the same place of the program or with
  the same constructor of an error that has one. The message may then speak of other values. If five seconds were not enough, the report
  says so, and a faster machine may report a simpler one.
- **A seed does not survive changes to the program.** `replay` keeps a schedule and its inputs for as long as the program comes to the same
  decisions, and a note says when it does not any more.
- **Not covered:** handlers around the run that reach the outside world. `readLine`, files on the disk and calls of Java in the run itself are refused.
- **Two kinds of failure end the whole run** where on the live runtime only a fiber or actor would end: a stack that is too full to
  suspend a fiber, and a run of over a million steps. `Runtime.deterministic(seed, maxSteps = 50_000_000)` allows more. A step is an
  effect operation. The limit has no part in the schedule, so a run that ends within both of two limits is the same with either.

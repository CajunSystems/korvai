# A handler takes only what is meant for it

Item 4 of [Errors, handlers and the scheduler](done.md#errors-handlers-and-the-scheduler). The [tour](../site/content/tour.md#whose-is-it) shows how to use it. Errors are an effect, so one rule for all handlers covers both.

## The problem

```korvai
effect Log { log(line: String): Unit }

// A library that keeps its own log lines to itself
fun quiet[A, e](f: () -> A / e): A / e =
  handle { log("starting"); f() } with Log { log(_) -> resume(()) }

fun main() =
  handle { quiet({ log("from the caller") }) } with Log { log(s) -> { println(s); resume(()) } }
```

This printed nothing. `quiet` took the caller's line too, and nothing said so: not its type, not the compiler. With errors it was the same. A library that
handled a `StoreError` of its own also took the caller's `StoreError`, so an error did get lost.

It depended on something that nobody can see. If the library stopped using `Log` inside, or started to, programs that call it changed what they do.

## The rule

> **A handler takes what its own code performs, and what the type of a callback names. All else that a callback does goes to its caller.**

| The callback's type | Who gets its `log` |
| --- | --- |
| `f: () -> A / {Log \| e}` | The library, as it says that it handles `Log` for `f` |
| `f: () -> A / e` | The caller, as the library knows nothing about it |

Nothing new has to be written. `recover` is a handler for `Fail`, so it does the same.

**A handler that gets nothing is an error,** as a program that relied on the old rule would change without a word:

```
quiet.krv:3:43: error: this handler gets nothing: the Log of a function that is passed in goes to the caller
   = fix: write {Log | e} in the type of that function to handle it here
```

That is only so if there is a callback in it. `handle { 1 } with Log { ... }` is useless as well, but it always was, and does no harm.

**An error of before is gone,** as what it was about cannot happen any more: `the function passed to cached performs Fail[Mine], but cached runs it where Fail is Fail[String]`.
It is still there for errors that differ only in their brackets, such as `Box[Int]` and `Box[String]`. An error knows that it is a `Box`, and not of what.

**A callback can name some of its errors:** with `f: () -> A / {Fail[StoreError] | e}`, the function's handlers get a `StoreError` of `f`. What else `f` fails with is in `e`, and goes to the caller.
So a `retry` for one error does not have to know the others. If a type parameter stands for the errors, as in `{Fail[E] | e}`, that is all of them.

## Cases

| Case | Who gets it |
| --- | --- |
| **The library passes `f` on:** `handle run(f) with Log` | The caller |
| **A list of callbacks:** `handle fs.forEach { f -> log("own"); f() } with Log` | `"own"` the library, the rest the caller |
| **Through a helper:** `silent { log("own"); f() }`, where `silent` names `Log` | `"own"` is taken by `silent`, the rest goes to the caller |
| **Two handlers for `Log` inside of each other** | What `f` does goes past both |
| **In a clause of the handler:** `log(_) -> { f(); resume(()) }` | The caller. A clause was never inside of its handler |
| **`fork { f() }` in a `scope`, with a `recover` around it** | The caller. The error remembers whom it goes past on its way from the fiber to its scope |
| **A callback that names `Log`, passed on to another function that names `Log` too** | That function. Both say that they handle it, and it is the inner one |
| **Through a helper that performs `Log` itself:** `helper(f)`, where `helper` has `{Log \| e}` | The caller. The row of the call has one `Log` for both, so it is `f` that is marked |
| **A callback in a value:** `helper(fs)` with a list of functions, for such a helper | **The library.** The compiler does not look into the list. `helper(fs.map { f -> { f() } })` marks each |
| **`finally` blocks** | They run as ever: first the case, then the blocks. A handler that is passed is skipped, and does not run to fail again |
| **`resume` runs the rest of the body inside of other handlers** | The caller's handlers are looked up when they are needed, so they are those that are there then |
| **A function that is returned,** `(() -> Unit / {Log \| e})` that calls `f` | Whoever handles its `Log` gets both. Its row has one `Log`, for its own lines and those of `f`, and its type says so |

`scope`, `timeout`, `race` and deterministic runs are no handlers but places where fibers live. What a callback forks belongs to the innermost scope.

## How it works

- **The checker** knows where an `e` is performed inside of a handler, and marks the call: "for `Log`, go past this handler".
- **The runtime** has an entry in the list of handlers that says for some effects where to go on looking. Only a marked call makes one (`Past`).
- **The cost** is about 40 ns for each marked call, and 10 to 20 ns in a long loop. There is none for anything else: a handler around one's own code has no
  such call, nor has `map` or any other function without a handler of its own.

| 1 to 3 million calls, compiled | before | now |
| --- | --- | --- |
| operations, no callback | 17 ms | 17 ms |
| `recover`, no callback | 171 ms | 135 ms |
| a handler around each callback | 85 ms | 134 ms |
| many callbacks in one handler | 56 ms | 148 ms |
| many callbacks that perform | 30 ms | 57 ms |

The callbacks of the last three do next to nothing, so this is the worst case.

## How it is tested

- **`OwnHandlersTest`** writes random programs twice: with one effect for all handlers, and with one of its own for each, where nothing can go to the wrong one.
  Both have to do the same, also with the functions in another order.
- **`PassingErrorsTest`** has a model of where each error goes, and compares random programs with it.
- **`ContinuationsTest`** has a model of what ends and what goes on, for clauses that resume, do so late, in a fiber or not at all, with errors, limits
  and `finally` blocks in between.
- **`CancellationTest` and `EndingHandlersTest`** wait, end and clean up past a handler too.

These and the other random tests have the same programs in each check. Every night they go on with new ones. To do that by hand, for a minute each, or to run the one program of a seed that failed:

```bash
./gradlew test -Pfirst=5000 -Pseconds=60
```

```bash
./gradlew test -Pfirst=700160 -Pseconds=0 --tests '*ContinuationsTest*'
```

A handful of the 701 tests that there were depended on the old rule, all of them about just that. No example and nothing in the prelude did.

## Other ways

- **Refuse such programs.** The smallest change. But then a library cannot use an effect inside without telling, and `quiet` could not be called by anyone who logs.
- **Say it by hand,** as with `mask` in Koka. Whoever forgets it has the old bug.
- **Handlers as values that are passed along.** Clear about who handles what, but every function in between has to pass them. Rows are there so that it need not.

The idea is known as *tunneling*, and Zhang and Myers have [shown](https://www.researchgate.net/publication/330150445_Abstraction-safe_effect_handlers_via_tunneling) for a small language that no effect is handled by accident then.

## Several parts

One `handle` has a `with` for each thing that it takes, errors and effects alike:

```korvai
fun reply(body: String): Answer / {Console} =
  handle {
    val order = body.parseJson[Order]
    log("got an order")
    save(order)
    Answer(200, "saved")
  }
  with x: Invalid[Order] -> { log("bad order"); Answer(400, "check your order") }
  with x: StoreError     -> Answer(503, "try again later")
  with Log { log(line) -> { println(line); resume(()) } }
```

- **`with x: A -> ...`** takes the errors of type `A`. It is short for `with Fail[A] { fail(x) -> ... }`, and looks like a case of `recover`. Both let all other errors pass.
- **Each `with` is around all that is above it.** So it is short for one `handle` inside of another. `log` in the first case above goes to the `Log` below it.
- **Parts that change the same `var` take turns,** as the operations of one part do. So they can share their state, whichever order they are in:

```korvai run
effect Deposit { deposit(n: Int): Unit }
effect Withdraw { withdraw(n: Int): Boolean }

fun main() = {
  var balance = 0
  handle { par([1, 2, 3, 4, 5]) { _ -> { deposit(10); withdraw(4) } }; () }
  with Deposit { deposit(n) -> { balance = balance + n; resume(()) } }
  with Withdraw { withdraw(n) -> if n > balance { resume(false) } else { balance = balance - n; resume(true) } }
  println(balance.toString)
}
```

```output
30
```

- **All parts give the same type,** here `Answer`. Only an effect's `return` clause can change it for the parts below.
- **What no part takes stays in the row,** up to `main`.
- **A part for an error that nothing above it fails with** does not compile, such as one after `with _ -> ...`.
- **`recover` stays** for errors alone. Its cases are side by side, so an error out of one of them goes to the caller. Out of a `with`, it goes to the parts below.
- **`main` refuses an error that nobody handles, unless its type names it.** Before, such a program compiled, and ended with `uncaught failure: Full(5)`. Tests keep their
  rule: a failure in a `test` fails that test.
- **A part whose answer is a `handle` itself** needs braces around that, or the next parts belong to the inner one. The same goes for an `if` in an `if` in other languages.

There is no word between the parts, such as `or with`. Each part begins with `with`, and what a line is about is seen from what comes after it: a name and a type, or an effect.

**In the compiler** the parts are nested in the parser: an error part is a `recover` with one case, and an effect part is a `handle`. Nothing after the parser knows of several parts, so both engines, cancelling and `resume`
are as they were. The one new thing at run time is that an error can go past a handler by its type. That costs about 30 ns for each call of a callback that names some of its errors, and nothing anywhere else.

**What it found.** The random programs of `PassingErrorsTest` have such functions now, and showed two mistakes in the rule above, both fixed:

- In a function with a callback, one of its *own* errors that an inner `recover` had no case for also went past its outer `recover`, to the caller.
- If a callback forked a fiber that failed with an error of a type that the function handles too, the program crashed, though that error goes to the caller.

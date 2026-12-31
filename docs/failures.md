# Several errors in one row

The sets, the cases of `recover` and errors that pass one are built, and work with all other functions that get an error: steps 1 to 3 of the [list below](#steps). Before that, a row had one `Fail` with one type of error, and a function that called two layers had to
[wrap one](https://cajunsystems.github.io/korvai/errors/).

## What it looks like

```korvai
type ConfigError = Missing(key: String) | NotANumber(key: String)
type StoreError = Full(size: Int)

fun number(key: String): Int / {Fail[ConfigError]} = ...
fun save(item: Int, size: Int): Unit / {Fail[StoreError]} = ...

// It calls both, and says so. Nothing is wrapped
fun start(): Unit / {Fail[ConfigError | StoreError]} = save(7, number("size"))

// It handles one, and the other one goes on
fun startOr(size: Int): Unit / {Fail[StoreError]} =
  recover({ start() }) {
    x: ConfigError -> save(7, size)
  }

// It handles both, so there is no Fail left
fun show(): String =
  recover({ start(); "saved" }) {
    x: ConfigError -> match x { Missing(key) -> "set ${key}"; NotANumber(key) -> "${key} is no number" }
    x: StoreError  -> "there is no room"
  }
```

There are three things to learn, and the second is the pattern that a `match` on a [`RuleError`](rules.md#one-match-for-all-errors) has already:

1. **`Fail[A | B]`** is one `Fail` that can be an `A` or a `B`. The order does not matter.
2. **`x: A -> ...`** in the function for `recover` takes the errors of type `A`. There can be several such cases.
3. **What no case takes goes on** to whoever is outside, and is in the row there.

A private function without a written row gets the set by itself. A program that compiles today should mean the same, as a set of one type is what there is now.

## One `Fail` with a set, and not several `Fail`s

Several entries, `{Fail[A], Fail[B]}`, were turned down in the [review of the draft](spec-review.md#1-a-row-with-two-fails-is-ambiguous), for good reasons: a handler has to know which one it is for, and in a function
such as `retry[E]`, `E` could be either. With a set there is one `Fail`, as now. For `retry`, `E` is all of the set. Only a handler that names types looks at the error, and an error of a named type
knows what it is while the program runs.

This is no subtyping. A set is only ever inside `Fail[...]`, and no value has such a type:

- `fail(x)` adds the type of `x` to the set, as calling `println` adds `Console` to the row. Inference by inclusion is what rows have already
- In a case, `x` is a `ConfigError` and nothing else
- `val e: ConfigError | StoreError` does not exist, and neither does a list of them. Who wants to keep errors of several types makes a `type`

## The rules

- **A case names a type, and all of that type.** To take only `Missing`, look into it and `fail(x)` again for the others.
- **Each type has one case.** A case for a type that the body cannot give does not compile, as nothing would ever get there.
- **`_ -> ...` as the last case takes all that is left.** It has no name for the error, as there is no type for it.
- **`{ e -> ... }`, without a type, works if there is just one type,** which is every program of today. If there are two, the compiler asks for cases. It does not choose.
- **Other functions that get an error**, such as `mapFail`, `child` and one's own `retry[E]`, take all of the set. A function with cases that is given to one of them has to cover all: only `recover` lets errors pass.
- **In a set are types with a name:** those of the program and of Korvai, `String` and `Int`. A tuple, a function or a type parameter can only be the one type of a `Fail`, as now.
- **Each name is there once.** `Fail[Bad[Int] | Bad[String]]` does not compile, as the error knows that it is a `Bad`, and not of what.
- **`pub` functions write their set.** A new type of error is a change of their signature, and the compiler shows everyone who calls them.

## Rules and ordinary failures

They stay apart, now in the row too. `Invalid` is one type in the set, and a `RuleError` is still only inside of it:

```korvai
type SignupError = Taken | CardDeclined

fun signup(body: String): Account / {Db, Http, Fail[Invalid | SignupError | HttpError]} = {
  val s = body.parseJson[Signup]
  if isTaken(s.email) { fail(Taken) }
  charge(s.card)
  create(s)
}

fun answer(body: String): Answer / {Db, Http} =
  recover({ Done(signup(body)) }) {
    x: Invalid     -> Form(x.problems.map({ p -> (p.at, text(p)) }))
    x: SignupError -> match x { Taken -> Form([("email", "is in use")]); CardDeclined -> Sorry("the card was declined") }
    x: HttpError   -> Sorry("please try again later")
  }
```

Two things are not solved by this:

- **Which record an `Invalid` is about.** The JSON of the user and the JSON of a server both give an `Invalid`. An `Invalid[Signup]` beside an `Invalid[Receipt]` would be one name twice, which the rules above do not
  allow. `Invalid` could be an exception, as only Korvai makes one and knows for what. But a function that makes an `Email` and a `Stay` by hand would then have `Fail[Invalid[Email] | Invalid[Stay]]`, and its row
  would change with each record that it makes. So this stays open, and [`p.error.in[Signup]`](rules.md#next-one-match-for-the-errors-of-a-record) stays the smaller way to a complete `match`. `HttpResponse.json` puts
  the `Invalid` into an `HttpError` already, which keeps those two apart.
- **Layers.** `Fail[ConfigError | StoreError]` tells the callers of a library how it works inside. One type for the library, and `mapFail`, stays the better choice there. The set is for code in between, where a wrapper says nothing new.

## What people see

```
start.krv:9:37: error: save performs Fail[StoreError], but 'start' allows only {Fail[ConfigError]}
   = fix: write Fail[ConfigError | StoreError], or handle it here

show.krv:4:3: error: the body can fail with ConfigError and StoreError, so 'e' has no type
   = fix: write a case for each, such as x: ConfigError -> ...

show.krv:6:5: error: the body never fails with HttpError
   = fix: take this case out

child.krv:3:9: error: the cases do not cover StoreError, and only recover lets an error pass
   = fix: add a case for x: StoreError, or end with _
```

## Trying to break it

| Case | What has to happen |
| --- | --- |
| **An error passes a `recover` that is not for it** | The handler is skipped, and not run to fail again. That is a difference one can see: a handler runs before the `finally` blocks inside of it. If it failed again, those blocks would run before the outer handler, and not after |
| **A callback fails with a type that the generic function also handles:** `fun f[e](g: () -> Int / e): Int / e = recover({ g() + fail(Full(1)) }) { x: StoreError -> 0 }` | Another type passes, which is an error today. A `StoreError` of `g` is caught by `f`, as today, and `f`'s row cannot say so. No worse than now, and still a weak point |
| **A callback fails with the same type for something else:** `f` has a case for `Bad[Int]`, and `g` fails with a `Bad[String]` | The error only knows that it is a `Bad`, so the case would get a `String` as an `Int`. Refused where `f` is called, also through other generic functions |
| **`resume` in a clause** | By its row it can fail with all that is allowed around the `handle`, and not just with what the body fails with. So `recover({ resume(1) }) { e -> ... }` can be refused though only one type gets there. Safe, and coarser than it has to be, and it stays: a case with a type, `x: A -> ...`, always works there, and more would change how each `handle` is checked |
| **The same with `_` or `{ e -> ... }`** | The handler would get errors that `f` knows nothing about. Refused where `f` is called, as today |
| **`fork` inside a `recover`** | A failure goes to the scope. Refused if a case is for a type that the fiber fails with, or if there is a `_`. Other types would pass anyway, so they are fine |
| **Two fibers fail with different types** | The first one is the failure of the scope. Both are in the set |
| **`race`** | The functions share a row, so the set has the errors of all |
| **An actor with several errors** | `decide` gets all of the set, so it needs all cases. Otherwise a new error would restart an actor by accident, or not |
| **`fail` with a value whose type is not known yet** | It waits until the end of the function. If it is still unknown then and the set has one type, it is that one, as today. With several the compiler asks. It never decides earlier, as that would depend on the order of the lines |
| **Two types with the same name** from two modules | Two types, as they have different ids. Messages name the module if both are there |
| **A set in a recursive function** | Grows until nothing is new. It ends, as there are only so many types, and each name is there once |
| **Another node** | What a watcher there gets as `Failed(error)` stays as it is. The set is not part of any message |
| **A panic, and cancelling** | No handler sees them, also not one with `_` |

## What changes in the compiler

- **Types:** the argument of `Fail` is a set, which is a row whose labels are types. `unifyRows` and `include` do this for effects today, with open and closed ends.
- **`include`:** two `Fail`s are put together, where they have to be the same today. `Limit` and `Shadowed`, which stop a handler from getting the errors of others, stay for handlers without cases.
- **`recover`:** its row is the set of the body without the types of the cases. A signature cannot say "without", so the checker has to know `recover`, as it knows `copy` and `parseJson`. That is the price of the design.
- **The parser:** several cases in a function, `{ x: A -> ...` and then `x: B -> ... }`. Neither this nor the `|` in `Fail` means anything today.
- **The runtime:** a handler for `Fail` has a list of types, or none if it is for all. Looking for the handler of a failure asks that list. The rest stays, and a handler without a list costs what it costs now.

## Steps

| Step | | Size |
| --- | --- | --- |
| 1 | A trial of the set in the checker alone, with the tests that exist and random programs. **If inference turns out to depend on the order of the lines, stop here.** Done: it does not | M |
| 2 | `Fail[A \| B]`, cases in `recover`, and handlers with a list, in both engines. Done | L |
| 3 | `mapFail`, `child`, `race`, `fork` and one's own generic functions, with all of the table above as tests. Done | M |
| 4 | The page about layers, the tour and the guide for agents: when a set, and when a type of one's own | S |
| 5 | Decide about `Invalid[Signup]` or `in[Signup]`, with real programs | |

## Other ways

- **Several `Fail`s, one for each type.** Reads the same, but a generic function has to be told while the program runs which one is meant. Each such function would get a hidden argument.
- **Sets as types of values,** as in OCaml or TypeScript. More general: a list could have errors of several types. Then a set would be in messages and in fields, and `List[A]` would have to fit where a `List[A | B]` is wanted. That is subtyping.
- **All as it is, with less to write:** wrapping by itself where a type has just one case for the error, as Rust does with `From`. The smallest change. But each function in between still needs a type of its own, and it says that things can go wrong that cannot.

# Rules on records

Item 8 of [Everyday data](roadmap.md#everyday-data). `value` and `where` are there. For helpers and dates see [`formats.md`](formats.md).

## What a program looks like

```korvai
pub type EmailError = NotAnEmail | Blocked(domain: String)
pub type StayError = Backwards | TooLong(nights: Int)

pub value Email(text: String)
  where text.isEmail else NotAnEmail
  where !text.endsWith("@spam.com") else Blocked("spam.com")

pub record Stay(from: Int, to: Int)
  where from < to else Backwards
  where to - from <= 30 else TooLong(to - from)

record Signup(email: Email, stay: Stay)

fun signup(body: String): Signup / {Fail[Invalid[Signup]]} = body.parseJson[Signup]
```

For `{"email": "ann", "stay": {"from": 5, "to": 2}}` this fails with both problems:

```
email: NotAnEmail
stay: Backwards
```

Whoever has a `Signup` has a good one. No function that takes one checks it again.

## Rules

- **`where condition else error`** comes after the fields and can use them. There can be several, and all that are broken are reported.
- **An error is a value of a type of the program,** and can use the fields: a `type`, `record` or `value` without type parameters and without functions in it. A text is none: nobody
  could tell whose it is, and a program that reacts to one would have to compare texts.
- **`else` can be left out.** The error is then the rule itself, `Broken("from < to")`, and for people `does not meet from < to`.
- **All rules of one record or value give the same type,** and if one has an `else`, all have. Records inside have their own.
- **A rule is pure.** It cannot print, wait, fail or ask a server, and the checker says so if it tries. "This address is not taken yet" is
  no rule, as it can be true now and false in a second.
- **All rules are asked, whatever the others say.** In JSON, a record is only asked if all that is inside it is good.
- **Making values by hand stops at the first one that is not valid.** `Signup(Email(a), Stay(b, c))` is three calls, and an error of the first ends all that comes after it, as everywhere. The same goes for
  `inputs.map(Email)`. It has all broken rules of that one value, and nothing about the others. `parseJson` and `to` go through all of the JSON and have the problems of every value in it, 20 at most.
- **A rule that panics is broken.** The fields often come from outside, and no request may end a server. So one rule can count on another:

  ```korvai
  record Ratio(n: Int)
    where n != 0 else Zero
    where 10 / n > 2 else Small
  ```

  For `n = 0` the second rule divides by zero. As the first one says what is wrong, the only error is `Zero`. If no other rule is broken, it is `Broken("10 / n > 2: division by zero")`, so that
  nobody takes the record for good. That also goes for a rule that needs more stack than there is.
- **Ready-made rules are ordinary functions:** `where text.size <= 80`, `where text.isEmail`, or one of your own.
- **`where` and `value` are no new keywords.** A field can still have those names.

## Where it is checked

| | |
| --- | --- |
| `Email(input)` | Performs `Fail[Invalid[Email]]`, so the caller has to handle it |
| `Email("a@b.c")` | All arguments are constants, so the compiler checks it. No `Fail`, and a bad one does not compile |
| `stay.copy(to = 9)` | Performs `Fail[Invalid[Stay]]` |
| `inputs.map(Email)` | The same, as `map` performs what its function performs |
| `parseJson`, `to` | Every record in it, with its place |
| A message from another node | Not again: the rules are part of what both nodes compare about a type. One with other rules is refused, as if it had other fields |
| `match`, reading a field, `toJson` | Never. The value is good already |

A record without a rule stays as it is, and costs nothing more.

## `value`: a name for one thing

`record Email(text: String)` is `{"text": "a@b.c"}` in JSON, but every API has `"a@b.c"`. `value` says that it is just that one field. It has
exactly one, and is a record in every other way.

It is useful without a rule: `value UserId(id: Int)` and `value OrderId(id: Int)` are both `7` in JSON, and cannot be mixed up in the program.

## What it fails with

```korvai
record Problem[T](at: String, error: RuleError[T])
record Invalid[T](problems: List[Problem[T]])
```

**An `Invalid[T]` is what stopped a `T` from being made.** `Email(input)` fails with an `Invalid[Email]`, and `body.parseJson[Signup]` with an `Invalid[Signup]`, also if it is the email in it that is wrong. It has a list
with all problems, each with its place. So a function that reads the JSON of a customer and a file of ours has both in its row, `Fail[Invalid[Order] | Invalid[Prices]]`, and whoever handles them can tell whose
mistake it was. `Invalid[Any]` is one of whatever record. See [`invalid.md`](invalid.md) for all of its rules.

### `RuleError`: a type that every rule can extend

An ordinary `type` is closed: all its constructors stand in one place. `RuleError` is open. Nobody lists what is in it, as each `else` adds the type of its error:

```korvai
type EmailError = NotAnEmail | Blocked(domain: String)
type StayError = Backwards | TooLong(nights: Int)

value Email(text: String) where text.isEmail else NotAnEmail         // EmailError is a RuleError now
record Stay(from: Int, to: Int) where from < to else Backwards       // and so is StayError
record Order(id: Int) where id > 0                                   // no else: this gives a BuiltinError
```

So in this program a `RuleError[Any]` is an `EmailError`, a `StayError` or a `BuiltinError`, and a `RuleError[Email]` is an `EmailError` or a `BuiltinError`. There is nothing to declare, and no common type to keep up to date.

- **Each type stays a type of its own.** An `EmailError` has its own constructors, and a `match` on one is complete with those two. `NotAnEmail` is an `EmailError` in the program, and becomes a
  `RuleError` only when the rule is broken. There is no subtyping: a `List[EmailError]` is no `List[RuleError[Email]]`.
- **Open for modules, closed for the program.** Any module can add a type, without a change to the others. When all of them are loaded, the compiler knows the whole set, so it can say
  [which one a `match` forgot](#a-match-for-the-errors-of-a-record).
- **Only rules add to it.** The program cannot make a `RuleError` by itself, so `Problem("email", NotAnEmail)` does not compile. What goes wrong elsewhere is an ordinary failure with its own type,
  such as `Fail[HttpError]` or `Fail[Taken]`, and never gets in here.
- **What can be in it:** any type with constructors, without type parameters and without functions in it.

### `BuiltinError`: what Korvai says itself

Some errors have no type of the program, as no `else` gave them. They are all of one type, an ordinary closed one, which is part of `RuleError` in every program:

```korvai
type BuiltinError =
  | Broken(rule: String)
  | MissingField
  | Expected(what: String, found: String)
  | Unreadable(reason: String)
```

| | When | `message` |
| --- | --- | --- |
| `Broken("id > 0")` | A rule without `else` is broken, or one that panics, and then with the reason | `does not meet id > 0` |
| `MissingField` | JSON has no such field, and it is no `Option` | `this is missing` |
| `Expected("Int", "\"x\"")` | JSON has something else there, or the program makes a `Date(y, m, d)` or a `Time(h, m)` that does not exist | `expected Int, found "x"`, `expected a day that exists, found 2026-2-30` |
| `Unreadable(...)` | The text is no JSON at all, or the bytes are no text. Also an error from another node whose type is not here | What is wrong with it, or the text of that error |

They have good texts already, so most programs need one case for all: `x: BuiltinError -> p.message`. To treat one differently, look into it:

```korvai
x: BuiltinError -> match x { MissingField -> "please fill this in"; _ -> p.message }
```

A rule with an `else` gives a `Broken` only if it [panics](#rules) and no other rule says what is wrong. Whoever wants no text of Korvai for a rule gives it an `else`, and a condition that cannot panic.

### Taking errors out by their type

```korvai
recover({ register(signup(body)) }) { e ->
  e.errors[EmailError].forEach { x -> match x {
    NotAnEmail -> askAgain()
    Blocked(domain) -> report(domain)
  } }
}
```

| | |
| --- | --- |
| `e.errors[EmailError]` | All errors of this type, in the order of the problems, as a `List[EmailError]` |
| `problem.error.to[EmailError]` | The one of a single problem, as an `Option`. `problem.at` has its place |
| `e.message`, `problem.message` | For people. An error of the program is printed as it is: `stay: Backwards`. For texts of your own, write [a `match`](#a-match-for-the-errors-of-a-record) |

- **The type has to be known at the call,** as for `parseJson`.
- **Asking for a type that the record never gives does not compile.** `e.errors[Email]` instead of `e.errors[EmailError]` would otherwise be an empty list for ever. For an `Invalid[Any]` that is a type that nothing in
  the program gives, if it has a `main`.
- **A `match` on an `EmailError` is complete,** as every `match`. As all rules of `Email` give one, it covers all that its rules can find, and a new case shows every place that has to
  handle it.
- **Taking out one type says nothing about the others.** Whoever only asks for `EmailError` does not see a `StayError`. Pass on what is left, or say `e.message`, which has all of them.
- **Between nodes** an error goes along in its `Problem`. Where the other node does not have its type, has another version of it, or has nothing that gives it as an error, its text arrives, as
  an `Unreadable(text)`. A `RuleError` by itself cannot be sent.

### A match for the errors of a record

The compiler knows which errors a record can have: those of its own rules, those of its fields, of their fields and so on, and `BuiltinError`. A `match` has to cover them, and nothing else:

```korvai
// Complete for a Signup, no _
fun text(p: Problem[Signup]): String = match p.error {
  x: EmailError   -> match x { NotAnEmail -> "this is no email address"; Blocked(d) -> "we take no addresses of ${d}" }
  x: StayError    -> match x { Backwards -> "this ends before it starts"; TooLong(n) -> "${n} nights are too many" }
  x: BuiltinError -> p.message
}
```

After somebody adds a field `phone: Phone` to `Signup`, this does not compile, and a `match` for an `Invoice` needs no change:

```
signup.krv:21:46: error: match does not cover PhoneError, which Phone gives (signup.krv:9)
   = fix: add a case for x: PhoneError, or end with _
```

- **Nobody declares the set.** The row stays `Fail[Invalid[Signup]]`, whatever fields and rules a `Signup` gets.
- **A case for a type that is not in the set does not compile,** as nothing would ever get there.
- **A case with an `if` does not count,** as everywhere. Such a case can also be inside of others: `Problem("email", x: EmailError) -> ...`.
- **An error type of a `pub` record or value is `pub` too.** Otherwise a `match` elsewhere could not name it.
- **It is only about rules.** Nothing else can put an error into an `Invalid`. Other failures keep their own type in the row, such as `Fail[HttpError]`, and are never part of this. So Korvai's other types cannot be errors in an `Invalid`.
- **Two types with the same name** from two modules cannot be imported into one file, so they cannot be in one `match`. One of them needs another name.

### One match for the whole program

A `Problem[Any]` is one of whatever record, and a `match` on it covers every type after an `else` in the program:

```korvai
fun text(p: Problem[Any]): String = match p.error { ... }          // a case for each type of the program

fun formText(p: Problem[Signup]): String = match p.error {
  x: EmailError -> "Please check your address"
  _             -> text(p.any)                                     // the rest goes on to the function above
}
```

- **Useful for texts that are the same everywhere.** Ten forms with an `Email` then need one text for it, and a new type shows the one place that has none.
- **`.any` makes one** of a `Problem[Signup]`, and of an `Invalid[Signup]`. There is no way back.
- **A case for a type that nothing gives is allowed here.** A test or a second program can load less of the same code.
- **A module that others use** should end such a `match` with `_`. It is checked again in each program, with the types of that, and may miss some.

### Why the row does not say which errors

`Fail[Invalid[EmailError | StayError]]` would change in every function that calls one of them, with each new field. `Fail[Invalid[Signup]]` says the same to the compiler and stays as it is.

### What a new rule changes for others

For whoever uses a `pub` record or value of a library, a new rule is not always the same kind of change:

| The new rule | What does not compile any more |
| --- | --- |
| **The first one of its type** | Calls of the constructor and of `copy`, where nothing handles or names the `Fail[Invalid[T]]` that they have now. Rows with `parseJson` had it already and stay |
| **Its error has a type that the record did not give before,** also through a new field | Each `match` on an error of the record, or of one that contains it, without `_` |
| **Its error is a new constructor of a type that was there** | Each `match` on that type without `_` |
| **Its error was there already,** or it has no `else`, as the other rules | Nothing in rows and cases |

- **Constants that break the rule do not compile** in any of these cases. That is a mistake found, and not one made.
- **While it runs, less is valid,** whatever compiles: JSON that was good before may not be read any more, and nodes with other rules [refuse each other's messages](#where-it-is-checked) of this type.
- **Who wants to be told of a new error leaves out the `_`,** and who wants to go on compiling writes one.
- **A library that wants to stay free to change its rules** keeps the `Invalid` inside, and fails with [one type of its own](https://cajunsystems.github.io/korvai/errors/#one-type-for-a-library), which `mapFail` makes of it.

## How it works

- **The parser** makes two functions of the rules, which no program can name. One takes the fields and gives the errors of what is broken. The other calls it and then makes
  the record, or fails. So the rest of the compiler and the runtime see ordinary functions.
- **The checker** lets the program call the second one, and so adds `Fail[Invalid[Email]]` to the constructor unless all arguments are constants: literals, and
  lists and records of them.
- **Constants** are run by the interpreter, which is in the compiler already, with a limit on steps. A rule that does not end is an error
  when compiling.
- **JSON** gets the first functions along with the description of the type. Problems are in the order of the text, and there are 20 at most.
- **Nodes** compare the text of the rules, without spaces and comments. A function that a rule calls is not part of that: when `isShort` changes and `where isShort(text)` does not,
  they do not notice.

## Not there yet

- An `Option` as the field of a `value` has no JSON: whether `null` is the value or none would be anybody's guess
- Rules that the compiler proves for values that are no constants, see [below](#later-rules-that-the-compiler-proves)
- Changing the value, such as `trim`. A function can do that and then call `Email(...)`. For JSON see [`formats.md`](formats.md#not-in-this-round)
- Rules on types with several constructors
- Making random good values in `forAllSeeds`

## Later: rules that the compiler proves

A plan, and nothing is decided. Today only constants are good without a check at run time. Refinement types would let the compiler see that other values are good too:

```korvai
fun average(total: Int, count: Int): Int where count > 0 = total / count

fun report(total: Int, count: Int): String =
  if count > 0 { average(total, count).toString } else { "none" }
```

In `report` nothing can fail, so nothing is in its row. Without the `if`, `average` would have a `Fail` in its row, as `Email(input)` does. In this order, each useful alone:

1. **Rules on parameters.** `where` after the types, checked at the call as for a record, and by the compiler for constants. No proofs yet.
2. **What the program has asked already.** After `if n > 0`, a `match` or a rule of the value's own type, the compiler knows it, and a call that needs just that has no `Fail`.
3. **Arithmetic.** From `n > 0` follows `n + 1 > 0`: sums, differences and comparisons of `Int`, multiplied by constants only, and the `size` of texts and lists. It has to know
   that an `Int` can overflow.
4. **Rules on results,** such as `fun clamp(n: Int): Int where result >= 0`, for callers to build on. Proven, or else checked when the function returns.

What holds for all of them:

- **What cannot be proven is checked at run time.** The proof only takes the `Fail` out of the row, and nobody has to write one. So a program that checks today does not
  stop to do so because it became more complicated.
- **The compiler always says the same, and quickly.** Steps 2 and 3 have a method that ends. A general solver, as others use, can take long, give up, and change its mind with
  the next version, and then a row would change with it. It would also have to be in the native `korvai`.
- **`korvai check` says what is missing:** "needs count > 0, and nothing before this says so".

Not planned: types that depend on values in general, such as `Vector[n]`, proofs that people write, rules about all items of a list, and proofs that a program ends. They make a
language for proofs, and most of what programs get wrong at their edges is in the four steps.

To settle then: a row that depends on a proof is new, as an edit in one function can put a `Fail` into its row. Perhaps whoever wants no check has to say so at the call, and
gets an error if the proof fails.

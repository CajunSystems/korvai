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

fun signup(body: String): Signup / {Fail[Invalid]} = body.parseJson[Signup]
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
- **All rules are asked, whatever the others say.** One that counts on another has to say so itself: `where n != 0 && 10 / n > 2`. In JSON, a record is only
  asked if all that is inside it is good.
- **Ready-made rules are ordinary functions:** `where text.size <= 80`, `where text.isEmail`, or one of your own.
- **`where` and `value` are no new keywords.** A field can still have those names.

## Where it is checked

| | |
| --- | --- |
| `Email(input)` | Performs `Fail[Invalid]`, so the caller has to handle it |
| `Email("a@b.c")` | All arguments are constants, so the compiler checks it. No `Fail`, and a bad one does not compile |
| `stay.copy(to = 9)` | Performs `Fail[Invalid]` |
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
record Problem(at: String, error: AnyError)
record Invalid(problems: List[Problem])

type RuleError =                               // what Korvai gives itself
  | Broken(rule: String)                       // a rule without else
  | MissingField | Expected(what: String, found: String) | Unreadable(reason: String)
  | NoSuchDay | NoSuchTime
  | Described(text: String)
```

`parseJson` fails with it too. A function that reads JSON and makes an `Email` has one type of failure, and one list with all problems, each with its place. An `AnyError` is an error of
any type, and is only taken out by its type:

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
| `e.message`, `problem.message` | For people. An error of the program is printed as it is: `stay: Backwards` |
| `e.describe { x: EmailError -> ... }` | The same `Invalid`, with a text of the program for each of these errors, which `message` then has. The others stay as they are. One with a text is no longer an `EmailError`, so do this last |
| `fail(Invalid([Problem("email", Taken.toError)]))` | An error that no rule finds, in the same list |

- **The type has to be known at the call,** as for `parseJson`.
- **Asking for a type that nothing gives does not compile,** if the program has a `main`. `e.errors[Email]` instead of `e.errors[EmailError]` would otherwise be an empty list for ever.
- **A `match` on an `EmailError` is complete,** as every `match`. As all rules of `Email` give one, it covers all that its rules can find, and a new case shows every place that has to
  handle it.
- **Taking out one type says nothing about the others.** Whoever only asks for `EmailError` does not see a `StayError`. Pass on what is left, or say `e.message`, which has all of them.
- **Between nodes** an error goes along in its `Problem`. Where the other node does not have its type, has another version of it, or has nothing that gives it as an error, its text arrives, as
  a `Described(text)`. An `AnyError` by itself cannot be sent.

### One match for all errors

An `AnyError` can be of any type that something in the program gives as an error. The compiler knows them all, so a `match` has to cover them:

```korvai
// Once for the whole program: complete, no _
fun text(p: Problem): String = match p.error {
  x: EmailError -> match x { NotAnEmail -> "this is no email address"; Blocked(d) -> "we take no addresses of ${d}" }
  x: StayError  -> match x { Backwards -> "this ends before it starts"; TooLong(n) -> "${n} nights are too many" }
  x: RuleError  -> p.message
}

// Where one type matters: the rest goes on to the function above
fun formText(p: Problem): String = match p.error {
  x: EmailError -> "Please check your address"
  _             -> text(p)
}
```

After somebody adds a `Phone` with a `PhoneError`, `text` does not compile, and `formText` needs no change:

```
errors.krv:2:32: error: match does not cover PhoneError, which Phone gives (signup.krv:9)
   = fix: add a case for x: PhoneError, or end with _
```

- **Nobody declares the set.** It is every type after an `else`, every type of an `x.toError`, and `RuleError`. The row stays `Fail[Invalid]`.
- **A case with an `if` does not count,** as everywhere. Such a case can also be inside of others: `Problem("email", x: EmailError) -> ...`.
- **A case for a type that nothing gives is allowed.** A test or a second program can load less of the same code. `e.errors[Type]` is an error there, as it can only be a mistake.
- **An error type of a `pub` record or value is `pub` too.** Otherwise the one `match` could not name it.
- **It is only about rules.** Other failures keep their own type in the row, such as `Fail[HttpError]`, and are never part of this. So Korvai's other types cannot be errors in an `Invalid`.
- **It is complete in one place and not everywhere.** The set belongs to the program and not to the value. A `match` for a signup would have to cover the errors of an invoice too, so it ends
  with `_ -> text(p)`, and nothing points there when a `Signup` can break in a new way.
- **Two types with the same name** from two modules cannot be imported into one file, so they cannot be in one `match`. One of them needs another name.
- **A module that others use** should end such a `match` with `_`. It is checked again in each program, with the types of that, and may miss some.

Later, with types that the compiler derives, there could be a `match p.error.in[Signup]`, which is complete for just the errors of a `Signup`. The cases would look the same.

### Why the row does not say which errors

`Fail[Invalid[EmailError]]` works for a single type. A record with an `Email` and a `Stay` has errors of two types, and `parseJson` has some of its own. The compiler could work out the
set for each record, and then a `match` would have to cover all of it. But it would also be in the row of every function that calls one of them, and change there with each new field.
One `match` for the whole program finds a forgotten type as well, and leaves the rows alone.

## How it works

- **The parser** makes two functions of the rules, which no program can name. One takes the fields and gives the errors of what is broken. The other calls it and then makes
  the record, or fails. So the rest of the compiler and the runtime see ordinary functions.
- **The checker** lets the program call the second one, and so adds `Fail[Invalid]` to the constructor unless all arguments are constants: literals, and
  lists and records of them.
- **Constants** are run by the interpreter, which is in the compiler already, with a limit on steps. A rule that divides by zero there, or does not end, is an error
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

In `report` nothing can fail, so nothing is in its row. Without the `if`, `average` would perform `Fail[Invalid]`, as `Email(input)` does. In this order, each useful alone:

1. **Rules on parameters.** `where` after the types, checked at the call as for a record, and by the compiler for constants. No proofs yet.
2. **What the program has asked already.** After `if n > 0`, a `match` or a rule of the value's own type, the compiler knows it, and a call that needs just that has no `Fail`.
3. **Arithmetic.** From `n > 0` follows `n + 1 > 0`: sums, differences and comparisons of `Int`, multiplied by constants only, and the `size` of texts and lists. It has to know
   that an `Int` can overflow.
4. **Rules on results,** such as `fun clamp(n: Int): Int where result >= 0`, for callers to build on. Proven, or else checked when the function returns.

What holds for all of them:

- **What cannot be proven is checked at run time.** The proof only takes `Fail[Invalid]` out of the row, and nobody has to write one. So a program that checks today does not
  stop to do so because it became more complicated.
- **The compiler always says the same, and quickly.** Steps 2 and 3 have a method that ends. A general solver, as others use, can take long, give up, and change its mind with
  the next version, and then a row would change with it. It would also have to be in the native `korvai`.
- **`korvai check` says what is missing:** "needs count > 0, and nothing before this says so".

Not planned: types that depend on values in general, such as `Vector[n]`, proofs that people write, rules about all items of a list, and proofs that a program ends. They make a
language for proofs, and most of what programs get wrong at their edges is in the four steps.

To settle then: a row that depends on a proof is new, as an edit in one function can put `Fail[Invalid]` into its row. Perhaps whoever wants no check has to say so at the call, and
gets an error if the proof fails.

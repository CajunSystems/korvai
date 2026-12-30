# Rules on records

Item 8 of [Everyday data](roadmap.md#everyday-data). `value` and `where` are there. For helpers and dates see [`formats.md`](formats.md).

## What a program looks like

```korvai
pub value Email(text: String) where text.contains("@") else "not an email address"

pub record Stay(from: Int, to: Int)
  where from < to else "ends before it starts"
  where to - from <= 30 else "is longer than 30 nights"

record Signup(email: Email, stay: Stay)

fun signup(body: String): Signup / {Fail[Invalid]} = body.parseJson[Signup]
```

For `{"email": "ann", "stay": {"from": 5, "to": 2}}` this fails with both problems:

```
email: not an email address
stay: ends before it starts
```

Whoever has a `Signup` has a good one. No function that takes one checks it again.

## Rules

- **`where condition else message`** comes after the fields and can use them. There can be several, and all that are broken are reported.
- **The message can be left out.** It is then the rule itself: `does not meet from < to`. It can use the fields too: `else "${to} is before ${from}"`.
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

`Invalid(problems)`, as `parseJson` does. A function that reads JSON and makes an `Email` has one type of failure, and one list with all problems.

## How it works

- **The parser** makes two functions of the rules, which no program can name. One takes the fields and gives the messages of what is broken. The other calls it and then makes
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
- Errors of your own instead of a text, see [the next part](#next-errors-of-your-own)
- Making random good values in `forAllSeeds`

## Next: errors of your own

A design. **Nothing of it is built yet.**

A text is good for people, but a program that has to react to a broken rule would have to compare texts. So `else` can also give a value of a type of the program:

```korvai
type EmailError = NotAnEmail(text: String) | Blocked(domain: String)

value Email(text: String)
  where text.isEmail else NotAnEmail(text)
  where !text.endsWith("@spam.com") else Blocked("spam.com")

recover({ register(body.parseJson[Signup]) }) { e ->
  e.errors[EmailError].forEach { x -> match x {
    NotAnEmail(text) -> suggest(text)
    Blocked(domain) -> report(domain)
  } }
}
```

### What there is

| | |
| --- | --- |
| `else "a text"` | As now, and right for most rules |
| `else NotAnEmail(text)` | Any `type`, `record` or `value` of the program without type parameters. Not an `Int`, a list or a tuple: nobody could tell whose it is |
| `e.errors[EmailError]` | All errors of this type, in the order of the problems, as a `List[EmailError]` |
| `problem.error[EmailError]` | The one of a single problem, as an `Option`. `problem.at` has its place |
| `e.describe { x: EmailError -> ... }` | The same `Invalid`, with texts of the program for these errors. The others keep theirs |

### Rules

- **All rules of one record or value give the same type.** Either all give texts, or all give an `EmailError`, and then none can leave out its `else`. So a type has one kind of error, and
  one that mixes them does not compile: `this gives a StayError, but the rule above gives an EmailError`. Records inside have their own.
- **The row still says `Fail[Invalid]`,** whatever is inside. So an `Email`, a `Stay` and a `Date` go into one record, and `parseJson` puts what is missing into the same list.
- **Without `describe`, the message is the value as it is printed:** `email: NotAnEmail("ann")`. That is fit for a log. For people:

```korvai
e.describe { x: EmailError -> match x {
  NotAnEmail(text) -> "${text} is not an email address"
  Blocked(domain) -> "we take no addresses of ${domain}"
} }.message
```

- **The type has to be known at the call,** as for `parseJson`.
- **Asking for a type that no rule gives does not compile.** `e.errors[Email]` instead of `e.errors[EmailError]` would otherwise be an empty list for ever.
- **A `match` on an `EmailError` has to be complete,** as every `match`. As all rules of `Email` give one, it covers all that can be wrong with an `Email`, and a new case in the type
  shows every place that has to handle it.
- **Across types nothing is complete.** The compiler does not say that somebody forgot to ask for `StayError`, as the row has only `Invalid`. Its problems are still in `e.problems` and in
  `e.message`, so they are not lost, and what `parseJson` finds itself is only there.
- **The value after `else` is as pure as the rule,** and only made if the rule is broken.
- **Constants stay errors when compiling:** `this Email is not valid: NotAnEmail("ann")`.

### Why not `Invalid[EmailError]`

It says more, but only for a single type. A record with an `Email` and a `Stay` has errors of two types, and Korvai has no type for "one or the other". Each `Date` in it would add
a third, and `parseJson` has problems of its own. So all rules of a program would end up with one large error type.

### How it works

- **`Problem` gets a third field,** `error: Option[AnyError] = None`. `AnyError` is an `extern` type like `AnyRef`: programs can only ask it for a type. **Breaking** for a pattern
  `Problem(at, message)`, which needs a third part. Making one with two still works.
- **The functions that the parser makes** give a problem for each broken rule and not a text.
- **At run time** a value knows its type already, with its module, so `errors` compares that. Two types of the same name in different modules are different.
- **Between nodes** the error goes along. Where the other node does not have its type, only the text arrives.

### Steps

1. `else` with a value, `errors` and `error`, with the message as it is printed.
2. `describe`.
3. The check that some rule gives the type that is asked for.

Tests: errors of several types in one record, at several places and in lists; rules of one type that give different ones; types of the same name in two modules; `copy`; constants; between nodes with and without
the type; and all of it in the compiler and the interpreter.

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

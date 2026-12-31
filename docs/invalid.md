# `Invalid[T]`: what was not valid

A design. A [trial](#steps) in the checker worked, and nothing else is built. It would come instead of `p.error.in[Signup]`, and it settles step 5 of [`failures.md`](failures.md#steps).

## The problem

There is one type `Invalid` for all that rules and JSON find. So a function that reads two things cannot tell whose fault it is:

```korvai
fun reply(body: String): Answer / {Files, Http} =
  recover({
    val p = body.parseJson[Parcel]                        // the customer's mistake
    val r = readText("rates.json").parseJson[Rates]       // ours
    ship(p, r)
  }) {
    x: Invalid -> Answer(400, ...)                        // tells the customer that rates.json is broken
    ...
  }
```

This compiles today and is wrong. It is only right if somebody handles the `Invalid` of the rates before it gets here, and the compiler does not ask for that.

The second problem has the same reason. As an `Invalid` does not say what it is about, a `match` on its errors has to cover the rules of the [whole program](rules.md#one-match-for-all-errors).
One for a form also has to cover the errors of an invoice, or end with `_`.

## What it looks like

An `Invalid` says what was to be made:

```korvai
recover({ ... }) {
  x: Invalid[Parcel] -> Answer(400, x.problems.map({ p -> "${p.at}: ${text(p)}" }))
  x: Invalid[Rates]  -> Answer(500, ["our price list is broken"])       // without this case, reply does not compile
}

// Complete for a Parcel: its own rules, and those of all its fields
fun text(p: Problem[Parcel]): String = match p.error {
  x: ZipError     -> zipText(x)
  x: RouteError   -> "it is there already"
  x: WeightError  -> "that is too heavy"
  x: BuiltinError -> p.message
}
```

There is one new thing to learn: **`Invalid[T]` is what stopped a `T` from being made.** `Problem[T]` is one item of it.

| | Fails with |
| --- | --- |
| `Email(text)` | `Invalid[Email]` |
| `Date(y, m, d)` | `Invalid[Date]` |
| `body.parseJson[Signup]` | `Invalid[Signup]`, also if it is the email in it that is wrong |
| `body.parseJson[List[Order]]` | `Invalid[List[Order]]` |

## The rules

```korvai
record Invalid[T](problems: List[Problem[T]])
record Problem[T](at: String, error: RuleError[T])
```

- **The row names the record, and not its errors.** A new field in `Signup`, or a new rule, changes no row: it stays `Fail[Invalid[Signup]]`. That was the reason against putting
  [the errors into the row](rules.md#why-the-row-does-not-say-which-errors), and it does not hold for this.
- **What can be in it** is worked out by the compiler: the errors of `T`'s own rules, those of its fields, of their fields and so on, those of type arguments such as in `List[Order]`, and `BuiltinError`. A record
  that contains itself is no problem, as each type counts once.
- **A `match` on `p.error` covers that set.** A new field `phone: Phone` in `Signup` shows every such `match` for a `Signup`, and none for an `Invoice`. A case for a type that is not in the set does not compile.
- **`x.errors[ZipError]` and `p.error.to[ZipError]`** stay, and are checked against the same set.
- **`RuleError[T]`** is hardly ever written. It is the type of `p.error`, no more.
- **In a set, each `Invalid` is there once for each `T`.** That is an exception to [each name once](failures.md#the-rules). It works, as an `Invalid` knows its `T` while the program runs, which a `Bad[Int]` does not.
- **Making one by hand,** such as in a test, needs a `T` that is known at the call, as `parseJson` does.

## `Any`: all of them

`Invalid[Any]` is an `Invalid` of whatever record. `Any` is a type that Korvai has already, for a value of which nothing is known.

```korvai
recover({ ... }) { x: Invalid[Any] -> log(x.message) }       // takes each Invalid that no case before it took

fun text(p: Problem[Any]): String = match p.error { ... }    // has to cover all of the program, as today
```

- **It is what `Invalid` means today.** So nothing that works now is lost: a `match` for the whole program is one on a `Problem[Any]`, and `p.any` makes one of a `Problem[Parcel]`.
- **A row can say it.** `Fail[Invalid[Any]]` allows every `Invalid`. This is for a `pub` function that makes ten things by hand and does not want to list them. Whoever calls it knows as much as today, and not more.
- **It goes one way.** Each `Invalid[T]` can be an `Invalid[Any]`, never the other way round. The compiler does that in the row and for a case. Everywhere else one writes `.any`, so there is still no subtyping of values.
- **Where a record is not known,** it is the type to use, as in `BadBody(invalid: Invalid[Any])` of `HttpProblem`. The JSON of a server stays inside an `HttpError`, as now.

## Trying to break it

| Case | What has to happen |
| --- | --- |
| **`parseJson` whose `T` is only known later:** `val r: Rates = text.parseJson` | The set waits until `T` is known, as `fail` with a value of unknown type does. If it never is, that is an error today already |
| **An `Email` and a `Stay` made by hand** | `Fail[Invalid[Email] \| Invalid[Stay]]`. `{ e -> e.message }` around both compiles today, and then needs `x: Invalid[Any] -> x.message`. The error says so |
| **A generic record with a rule:** `Page[Order]` and `Page[Item]` | `Page(x, n)` does not know what `x` is while the program runs. So type arguments of one's own records do not tell two apart, and both in one set are refused, as for `Bad[Int]`. For Korvai's `List`, `Map`, `Option` and tuples they do |
| **A generic function that makes a `Page[A]`** | `Fail[Invalid[Page[A]]]`. In it a `match` needs `_`, as nobody knows the rules of `A` |
| **A case for `Invalid[Email]`, where the row says `Invalid[Any]`** | Allowed, and takes just those. `Invalid[Any]` stays in the row |
| **`Invalid[Any]` before `Invalid[Email]`** | The second can never match, which is an error, as for `_` |
| **A callback fails with an `Invalid[Email]`, and the generic function handles that too** | As for every other error: [still a weak point](failures.md#trying-to-break-it), not worse |
| **A record that is a field of two others** | A bad `Zip` in a `Parcel` is in an `Invalid[Parcel]`, never in an `Invalid[Zip]`. So a case for `Invalid[Zip]` gets only those made alone |
| **Another node** | The name of `T` goes along. An error that is not in the set over there arrives as `Unreadable(text)`, as now |
| **Two records with the same name** from two modules | Two types, as they have different ids |
| **A program with a type `Any` of its own** | It hides that of Korvai, as everywhere, so `Invalid[Any]` is about that one. Whoever needs both renames it |
| **Printing** | `Invalid([Problem("to", NotAZip)])`, as now |

## What it costs

- **A line for each type in each `match`.** Ten forms with an `Email` have ten times `x: EmailError -> emailText(x)`. Whoever does not want that writes one `match` for `Problem[Any]`, and has today's program.
- **It changes programs.** Every written `Fail[Invalid]`, `x: Invalid` and `p: Problem` needs a type. The error says which one. In the tests, examples and guides of Korvai that is about 60 lines. With `Invalid[Any]` in all of them, the tests that are there mean the same as before.
- **A set can be a bit too big.** `Route(from, to)` with two good zips can only break its own rule, but a `match` on its errors asks for `ZipError` too.

## What changes in the compiler

- **The checker** lets a set have several `Invalid`, told apart by `T`. That is the risky part, since `T` can become known late.
- **`match`** asks for the set of `T` instead of that of the program. The code for the program stays, for `Any`.
- **The runtime** keeps the name of `T` in an `Invalid`, and a handler compares it. `parseJson` has a description of `T` at hand, and a constructor knows its own type.
- **The parser** changes nothing: types with arguments in a case are there already.

## Steps

| Step | | Size |
| --- | --- | --- |
| 1 | A trial in the checker alone: `Invalid[T]` in sets, with the random programs. **If the result depends on the order of the lines, stop here.** Done: it does not | M |
| 2 | The runtime, `match` for the set of a record, `Any`, and all of the table above as tests, in both engines | L |
| 3 | The guides, together with step 4 of [`failures.md`](failures.md#steps), so that they are written once | S |

## Other ways

- **`p.error.in[Signup]`,** the plan until now. Smaller, and helps with the `match` only: the wrong 400 above would still compile. It gives an `Option`, as nothing says that the problem is one of a `Signup`.
- **`T.Error`,** a type that the compiler derives, with `Problem[Parcel.Error]`. The same set, but with new syntax for a type that belongs to another one. `Problem[Parcel]` says it without.
- **The errors in the row:** `Fail[Invalid[ZipError | WeightError]]`. Changes each row with each field.
- **All as it is,** and a type written at each border. Right if nobody forgets, and nothing tells who did.

# Rules on records

Item 8 of [Everyday data](roadmap.md#everyday-data). `value` and `where` are there; [formats](#later-formats) are still a plan.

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
- **Ready-made rules are ordinary functions:** `where text.size <= 80`, `where age.isBetween(18, 120)`.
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
- Rules that the compiler proves for values that are no constants
- Changing the value, such as `trim`. A function can do that and then call `Email(...)`. For JSON see `read` below
- Rules on types with several constructors
- Making random good values in `forAllSeeds`

## Later: formats

`where` says yes or no. Three things need more than that, in this order:

1. **Ready-made checks,** as ordinary functions: `where text.isEmail`, `where text.matches("[A-Z]{2}-[0-9]{4}")`, URLs and UUIDs. Nothing of `where` changes for them.
2. **Dates are types and not checked text:** `Date`, `Time` and `Instant`, over `java.time`, in JSON as ISO 8601 has them. Whoever has a `Date` can compare it, and `where from < to` works.
3. **`read` and `write`,** for an API with a format of its own:

```korvai
pub value UsDate(date: Date)
  read text -> text.toDate("MM/dd/yyyy")
  write date.format("MM/dd/yyyy")

pub value Email(text: String)
  read text -> Some(text.trim.toLower)
  where text.isEmail else "not an email address"
```

The format belongs to the type, so every field of that type has it. `read` gives an `Option`, and `None` is a problem like any other. The type of what it is given says what the JSON has, such as an `Int` for
seconds since 1970. It is pure, as rules are.

To settle then: whether `Email("  A@B.C ")` in a program uses `read` too, and how to be sure that `read` understands what `write` gives.

[HTTP](http.md) comes before formats, and its `response.json[A]()` has the rules.

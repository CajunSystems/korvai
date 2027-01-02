# JSON

How item 7 of [Everyday data](done.md#everyday-data) works, and why it is as it is. [The tour](https://cajunsystems.github.io/korvai/tour/#json) shows how to use it.

## What a program looks like

```korvai
record Order(id: Int, item: String, note: Option[String])

fun load(text: String): List[Order] / {Fail[Invalid[List[Order]]]} = text.parseJson[List[Order]]
fun save(orders: List[Order]): String = orders.toJson.toText
```

No function says which field goes where. The type does.

## Functions

| | |
| --- | --- |
| `text.parseJson[A]` | Fails with an `Invalid[A]` if the text is not JSON, or not that of an `A` |
| `json.to[A]` | The same for a `Json` |
| `x.toJson` | The `Json` of any value that has one |
| `texts.toRecord[A]()` | A record from a `Map[String, String]` with one text for each field, see [below](#records-from-texts) |
| `json.toText` | On one line. A panic for `NaN` and `Infinity`, which JSON does not have |

The type can come from where the value goes, as in `val order: Order = text.parseJson`.

`Json` is for what has no fixed form. It is an ordinary type, and a field can have it:

```korvai
type Json = JsonNull | JsonBool(value: Boolean) | JsonInt(value: Int) | JsonDouble(value: Double)
          | JsonText(value: String) | JsonList(items: List[Json]) | JsonObject(fields: Map[String, Json])

record Event(type_: String, data: Json)

fun handled(e: Event): String / {Fail[Invalid[Order]]} = match e.type_ {
  "order" -> e.data.to[Order]().item
  other -> "unknown: ${other}"
}
```

## What it fails with

```korvai
record Problem[T](at: String, error: RuleError[T])
record Invalid[T](problems: List[Problem[T]])

type BuiltinError = Broken(rule: String) | MissingField | Expected(what: String, found: String) | Unreadable(reason: String) | ...
```

A form with three wrong fields gives all three, so nobody has to send it three times. After 20 it stops. `e.message` is a text with one line for each, and `e.errors[BuiltinError]` has them
as values, see [what a rule fails with](rules.md#what-it-fails-with). A text that is
no JSON has one problem, as what comes after it means little.

The name does not say JSON, as [rules on records](rules.md) fail with the same type. So `e.message` and a `match` on its errors work for both.

## Which types have JSON

| Korvai | JSON |
| --- | --- |
| `Int`, `Double`, `String`, `Boolean` | The same. A `Double` can be read from `2`, but an `Int` not from `2.0` |
| `List[A]`, `Map[String, A]` | An array, an object |
| A record | An object with the names of its fields. Others that are in there are left out |
| A `type` with constructors | `"Open"` for one without fields, and `{"type":"Done","at":1}` for one with them. See [`json-constructors.md`](json-constructors.md) |
| A `value` | Its one field: `value UserId(id: Int)` is `7`. See [rules](rules.md) |
| `Option[A]` | `null` is `None`, and so is a field that is missing. A field that is `None` is not written |
| `Json` | Whatever is there |

Anything else is an error when checking, with the field that has it: `Order has no JSON: it is or contains a Duration (in Order.eta)`.

- **A name that Korvai cannot have,** such as `user-id`, comes after an `as`: `id as "user-id": Int`. See [`json-constructors.md`](json-constructors.md#other-names-as), also for APIs that say in another way which constructor it is.
- **Durations** are numbers or strings in JSON, and only the program knows which. `Date`, `Time` and `Instant` are texts as in ISO 8601, see [`formats.md`](formats.md#dates).
- **A field called `type`** cannot be written in Korvai, as that is a keyword. `type_` stands for it, and so for every keyword.

## Records from texts

A line of CSV has a text for each field, and so do forms and what comes after the `?` in a URL. `toRecord` makes a record of them and reports all that is wrong, as `parseJson` does:

```korvai
record Order(sku: Sku, quantity: Int, day: Date, note: Option[String])

fun order(names: List[String], cells: List[String]): Order / {Fail[Invalid[Order]]} =
  names.zip(cells).fold(emptyMap(), { all, (name, cell) -> all.put(name, cell) }).toRecord[Order]()
```

```text
sku: BadSku
quantity: expected Int, found "two"
day: expected a date such as 2026-12-30, found "2026-13-01"
```

- **A text is what the field needs:** `"3"` is an `Int`, a `Double` or a `String`. What counts as a number is as for `toInt` and `toDouble`, and a `Boolean` is `true` or `false`. JSON is as strict
  as before, since `"3"` for a number is a mistake there.
- **An empty text is `None` for an `Option`,** as an empty cell is all that CSV has for "nothing". It stays `""` for a `String`.
- **Each field has to be one text:** a number, a text, a date, a type whose constructors have no fields, a `value` of one of these, or an `Option`. A list or another record is an error when checking.
- Spaces are not removed. `trim` does that, where they mean nothing.

**Why no `Order(Sku(a), Quantity(b))` that collects by itself?** An error ends what is going on everywhere else, and would not in this one place. `toRecord` also knows the name of the field.

## What is promised

- **Whole numbers are exact** from -2^63 to 2^63-1. Many parsers make a `Double` of each number, which silently changes an id above 2^53. Larger ones are a `JsonDouble`.
- **What is written is read again as the same value.** The one exception is `Some(JsonNull)`, which is read as `None`.
- **Only JSON is taken,** as RFC 8259 has it: no comments, no comma at the end, no `NaN`. A mark at the start that some editors leave is ignored. If a name comes twice, the last one counts.
- **No text crashes the program.** More than 1,000 levels are an error, as each would take some of the stack.
- **A problem says where:** `line 3, column 5` if the text is no JSON, and `orders[2].price` if something else was expected there: `expected Double, found "4.50"`. It shows up to
  50 characters of what it found, so think before writing it to a log if that may be a secret.

## How it works

At run time a value does not know its type, and an empty list does not say what it is a list of. But the checker does, at each call. So it passes a short description of the type
along, such as `lr0.;Order,Order,id:i,item:s,note:os`, and the runtime follows that. It makes no code for each type, needs no reflection, and is the same in the interpreter, the compiler and
a native binary.

**So the type has to be known at the call.** `fun show[A](x: A) = x.toJson` is an error, as nobody has said what `A` is there. `fun show[A: Json](x: A) = x.toJson` works: then whoever calls `show` has to know it, and passes the description
along. [`generic-json.md`](generic-json.md) has the rules for that.

## What breaks

A function of the program called `parseJson` that is called as a method of a `String`, or `toRecord` as one of a `Map`, now means the built-in one. A type or a function with one of the other names goes on working, as those of a
program come before built-in ones.

## Not in the first version

- A JSON Schema for a type. [`json-schema.md`](json-schema.md) has a design
- Text with line breaks, for people to read
- The default of a record's field for one that is missing: use an `Option`
- Reading a text piece by piece. All of it is in memory

# A JSON Schema for a type

A design. Nothing of it is built, and it [waits for a program that needs it](#steps). [`json.md`](json.md) has how JSON works, and [`generic-json.md`](generic-json.md) what `[A: Json]` is.

## The problem

Some programs have to tell others what JSON they take: the description of an API, the settings of an editor, or the tools that a language model can call. They do that with a [JSON Schema](https://json-schema.org). Korvai
cannot make one, so it stands next to the type, written by hand:

```korvai
record Add(a: Int, b: Int)

val addSchema = "{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"integer\"},\"b\":{\"type\":\"integer\"}},\"required\":[\"a\",\"b\"]}"
```

- **Both say the same, and nothing compares them.** When `Add` gets a field, the schema is wrong, and the first to notice is whoever sends JSON by it.
- **No library can help.** A program cannot ask a type for its fields, as there is no reflection. Only the compiler knows them.
- **The compiler has passed them on already.** For `parseJson` and `toJson` each call gets [a description of the type](json.md#how-it-works), and so does each function with `[A: Json]`. Only nobody can look at it.

## What it looks like

One function in the prelude:

```korvai
pub extern fun jsonSchema[A: Json](): Json
```

```korvai
value Sku(text: String) where text.size == 6
type Status = Open | Held | Done(at: Instant)
record Order(id: Int, sku: Sku, status: Status, note: Option[String])

fun main() = println(jsonSchema[Order]().toText)
```

```json
{
  "type": "object",
  "properties": {
    "id": {"type": "integer"},
    "sku": {"type": "string"},
    "status": {"anyOf": [
      {"type": "string", "enum": ["Open", "Held"]},
      {"type": "object", "properties": {"type": {"const": "Done"}, "at": {"type": "string", "format": "date-time"}}, "required": ["type", "at"]}
    ]},
    "note": {"type": "string"}
  },
  "required": ["id", "sku", "status"]
}
```

It is on one line in truth. A generic function can use it as well, which is what libraries need:

```korvai
record Negate(a: Int)
record Sum(total: Int)

record Tool(name: String, input: Json, call: (Json) -> Json / {Fail[String]})

fun tool[A: Json, B: Json](name: String, run: (A) -> B): Tool =
  Tool(name, jsonSchema[A](), { j: Json -> run(recover({ j.to[A]() }) { e -> fail(e.message) }).toJson })

val tools = [tool("add", { x: Add -> Sum(x.a + x.b) }), tool("negate", { x: Negate -> Sum(0 - x.a) })]
```

`Tool` has no type parameters, so tools for different types fit into one list. The schema and what reads the JSON come from the same `A`.

## The rules

- **No new constraint.** Each type that has JSON has a schema, and no other has one. So `[A: Schema]` would say what `[A: Json]` says, and `[A: Json + Schema]` would say it twice.
- **It is an ordinary pure function.** It performs nothing and cannot fail: a type without JSON is an error when checking, with the same text as for every function with `[A: Json]`.
- **It gives a `Json`,** so a program can add to it, take from it, or store it. There is no type `Schema`.
- **It describes what `toJson` writes.** Reading takes a little more, see [below](#what-is-promised).
- **It is for version 2020-12,** and uses only `type`, `properties`, `required`, `items`, `additionalProperties`, `enum`, `const`, `anyOf`, `not`, `format`, `pattern`, `$ref` and `$defs`. There is no `$schema` in it, as it is often a part of something larger.

## Which schema a type has

| Korvai | Schema |
| --- | --- |
| `Int` | `{"type":"integer"}` |
| `Double` | `{"type":"number"}` |
| `String`, `Boolean` | `{"type":"string"}`, `{"type":"boolean"}` |
| `Date` | `{"type":"string","format":"date"}` |
| `Instant` | `{"type":"string","format":"date-time"}` |
| `Time` | `{"type":"string","pattern":"^([01][0-9]\|2[0-3]):[0-5][0-9]:[0-5][0-9](\\.[0-9]{1,9})?$"}`. There is a format `time`, but it asks for an offset, which a `Time` does not have |
| `Json` | `{}`, which takes everything |
| `List[A]` | `{"type":"array","items":A}` |
| `Map[String, A]` | `{"type":"object","additionalProperties":A}` |
| A record | `object`, with `properties` in the order of its fields. All but those with an `Option` are `required` |
| A `value` | That of its one field |
| `Option[A]` as a field | That of `A`, and not `required`. A field that is `None` is not written |
| `Option[A]` anywhere else | `{"anyOf":[A,{"type":"null"}]}` |
| A `type` with constructors | See below |

Names are those of the JSON, so `id as "user-id"` is `user-id`, and `type_` is `type`.

**For a type with constructors** there is an `anyOf`. If only one thing would be in it, that stands there without the `anyOf`.

- **Those without fields** are together in one `{"type":"string","enum":["Open","Held"]}`, which comes first.
- **Each one with fields** is an object as a record is, with `"type":{"const":"Done"}` as the first field, which is `required`.
- **With `by "kind"`** each one is an object, also without fields, and the field is called `kind`.
- **For `Other(json: Json) as _`** there are two more, a text and an object, whose name is none of those that are known:

  ```json
  {"type": "string", "not": {"enum": ["started", "moved"]}},
  {"type": "object", "properties": {"kind": {"type": "string", "not": {"enum": ["started", "moved"]}}}, "required": ["kind"]}
  ```

  Without the `not`, a `{"kind":"moved"}` that lacks a field would be right as an `Other`. Reading says that [it is a mistake](json-constructors.md#what-is-not-known-yet-as-_).

### Types that come several times

**A record, `value` or `type` that is there once is written where it is. One that is there more often is in `$defs`,** and each place has a `$ref` to it. Otherwise the schema of a few records that have each other twice would be huge, and that of a `Tree` would never end:

```korvai
type Tree = Leaf | Node(left: Tree, right: Tree)
```

```json
{"anyOf": [
  {"type": "string", "enum": ["Leaf"]},
  {"type": "object", "properties": {"type": {"const": "Node"}, "left": {"$ref": "#"}, "right": {"$ref": "#"}}, "required": ["type", "left", "right"]}
]}
```

- **The outermost type always stands at the top,** and a `$ref` to it is `#`. So whoever needs an `object` there gets one for every record.
- **The name in `$defs` is that of the type,** without its module. If two have the same one, such as `Page[Order]` and `Page[Item]`, the next ones are `Page2` and `Page3`, in the order in which they come. A name that some type in there has itself is left out, so next to a `Page2` of the program they are `Page3` and `Page4`.
- **The types of the prelude** are like others, so a `Weekday` that is there twice is in `$defs`. `Date`, `Time`, `Instant`, `Json`, `List`, `Map` and `Option` are not.

## What is promised

1. **All that `toJson` writes for an `A` is right by `jsonSchema[A]()`.**
2. **All that is right by it can be read as an `A`,** but for what a schema cannot say:

| Right by the schema | But `parseJson` says |
| --- | --- |
| A `sku` with two letters | `sku: does not meet text.size == 6`. [Rules](rules.md) are code, and no schema has them |
| `2.0` for an `Int`, which is an `integer` in a JSON Schema | `expected Int, found 2.0` |
| A whole number above 2^63-1 | `expected Int, found ...` |
| `"2027-02-30"` for a `Date`, where whoever checks does not look at `format`. Many do not | `expected a date such as 2026-12-30, found "2027-02-30"` |
| More than 1,000 levels | `nested too deeply for JSON` |

**So a schema is for those who send JSON, and never takes the place of reading it.** `parseJson` still checks everything.

The other way round, `parseJson` takes some JSON that is not right by the schema: `null` for a field with an `Option`, `{"type":"Open"}` for `"Open"`, `"14:05"` for a `Time`. Each of these is a second way to say something, and whoever asks for
the schema should learn one.

**Not promised is the text of the schema.** A later version may write it in another way, such as with other names in `$defs`, as long as the same JSON is right by it. A program that compares it with a stored one, to notice when its API changes, has to expect that.

## For others that take less

Many take only a part of JSON Schema, and each another one. Some APIs of language models want `additionalProperties: false` in each object, or all fields in `required` and `null` for those that are missing.

**`jsonSchema` has one form and no options.** What an API needs more is a function from `Json` to `Json`, which belongs to the library for that API. All that it has to know is in there: a field that is not `required` is an `Option`, and `parseJson` takes a `null` for it.

Fields that a record does not have are right by the schema, as reading [leaves them out](json.md#which-types-have-json) too. So nobody hears about a name with a typo, unless such a function adds `additionalProperties: false`.

## Trying to break it

| Case | What happens |
| --- | --- |
| **`jsonSchema()` without a type** | An error: `jsonSchema needs a type that is known here for its A`, with the fix `write it, as in jsonSchema[Order](...)`. `A` is in no parameter and not in the result, so it always has to be written |
| **`jsonSchema[Duration]()`** | The error that there is for `[A: Json]`: `jsonSchema needs JSON for its A, but Duration has none: ...` |
| **`jsonSchema[A]()` in a function without `[A: Json]`** | An error that says to write it |
| **`val f = jsonSchema`** | Refused, as nothing says what `A` is |
| **A field that is an `A`, and `A` is an `Option[Int]`** | The field is not `required`. What is in the gap says so, as it does for reading |
| **`Pair[A, A]` in a generic function, for an `Order`** | One `Order` in `$defs`, as with `Pair[Order, Order]`. Each gap comes with a description of its own, so these have to be compared, see [below](#how-it-works) |
| **`Option[Option[Int]]`, or a `value` that is an `Option`** | Errors when checking, as [they have no JSON](json.md#which-types-have-json). So there is never more than one `null` to describe |
| **Two types `Order` of different modules** | `Order` and `Order2` |
| **A type whose name in `$defs` is that of a field** | Nothing gets mixed up, as they are in different objects |
| **A field called `$ref`,** with `as "$ref"` | It is a name in `properties`, where that means nothing |
| **`value Forest(trees: List[Forest])`** | `{"type":"array","items":{"$ref":"#"}}` |
| **`value Loop(next: Loop)`** | Compiles today, but there can be no value of it. `{"$ref":"#"}` would send whoever checks by it round in a circle, so it is `{"not":{}}`, by which nothing is right |
| **The same through several,** `value Wrap(l: Back)` and `value Back(w: Wrap)`, also inside of a record | The same: a `value` whose field leads back to it through nothing but other `value`s is `{"not":{}}`, wherever it stands |
| **`type Only = Only(next: Only)`** | There is no value of it either, but its schema is the usual one. Its `$ref` is inside of `properties`, so whoever checks goes one level deeper into the JSON each time, and comes to an end |
| **The schema as a part of something larger,** such as OpenAPI | `#` and `#/$defs/...` then mean the larger one. An `"$id"` next to it puts that right where it is known. See [what is not there yet](#not-in-the-first-version) |
| **A program with its own `jsonSchema`** | That one counts, as for all names of the prelude. So no program breaks |
| **A program with its own `toJson` for a type** | The schema is that of the built-in form, which is also what a record with that type in it has |

## How it works

What is needed is there when the function runs. `jsonSchema` gets a `Jsons.Description` as its hidden argument, as every function with `[A: Json]` does, and that has the names, the fields, which of them are an `Option`, and all constructors.

- **The checker** needs nothing new. The hidden argument and the two errors above are what `[A: Json]` does for a function of a program today, also for an `A` that is only between the brackets.
- **The parser** does not take a constraint on an `extern fun`. That of the prelude has to be allowed. One for Java stays an error, as [Java knows no such argument](java.md).
- **`Jsons` gets a `schema`** next to `read` and `json`, which goes through the same `Shape`. Both engines and a native executable share it.
- **`Jsons` needs the name of a type with constructors,** which a `OneOf` does not keep now. It is in the text already.

**First it counts how often each type comes up, then it writes.** What makes that hard is when two are the same. Without gaps each has a number, but with them the same `Order` can come from two descriptions. So two are the same if they have
the same type and constructors, and all in their fields is the same. For types that have themselves, two that are being compared already count as the same. This is the easiest thing to get wrong, so the tests compare a generic function with one where the type is known.

It makes a new schema at each call, and the same one each time. A program that needs it often has it in a top-level `val`.

## How it is tested

`JsonConstructorsTest` and `GenericJsonTest` make random types and values already. With a validator of others as a dependency of the tests only:

- What `toJson` writes for a random value is right by the schema.
- The JSON of a random value with one thing changed is either wrong by the schema, or read, or one of the cases [above](#what-is-promised).
- A generic function gives the same schema as a call with the type.
- All of it in both engines, and once in a native executable.

## Not in the first version

- **Descriptions.** People and language models do better with a word about each field, and a schema has `description` for it. Korvai has no place to write one that a program can see. Until then a program puts them into the `Json`. If one thing about this design needs the language, it is this, and it needs a design of its own.
- **Rules.** `where text.size == 6` could be a `minLength` and a `maxLength`, and `isEmail` a `format`. That only works for some forms of a rule, and nobody could tell from the program which ones. To put the text of each rule into a `description` is possible, but it is Korvai, and it would be seen by everybody who gets the schema.
- **One `$defs` for many types,** as OpenAPI has it. That takes a function for several types at once, or a program that moves them.
- **The other way round,** a type from a schema. That is a tool that writes a file, and no function.

## Other ways

- **`[A: Schema]`,** a constraint next to `Json`. It says nothing new, see [the rules](#the-rules). Constraints are for what some types have and others do not.
- **`[A: Json]` on a record,** so that a `Tool[A, B]` can make its schema later. Each value would have to carry the description along, and a list could only have tools for the same types. A function that makes the record does it without, as `tool` shows.
- **The fields of a type as values,** such as `fieldsOf[Order]()`. It can do more, as a program could make any format of it. But it is reflection, with a type for all that types can be, which then can never change. Somebody would have to need a second format first.
- **A method of a value,** `order.jsonSchema`. There often is no value, as in `tool`.
- **A command,** `korvai schema Order`. Good for a file that others get, but a program that answers with its schema needs it at run time. With the function, such a command is a program of one line.
- **A library that reads the source.** It would have to do again what the compiler does.

## Steps

**It waits for a program that needs it,** as [more constraints](generic-json.md#more-constraints) do. A schema that is written by hand next to its type counts as one.

| Step | | Size |
| --- | --- | --- |
| 1 | `[A: Json]` on an `extern fun` of the prelude, `jsonSchema` for all types in the table, and `$defs`. The tests with a validator | M |
| 2 | Gaps, and when two types are the same. The rest of [the table](#trying-to-break-it) as tests | S |
| 3 | The tour, the guide for agents and [`json.md`](json.md) | S |

Nothing breaks, so it can come in any version.

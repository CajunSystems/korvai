# JSON for types with several constructors

How it works, and why it is as it is. [The tour](https://cajunsystems.github.io/korvai/tour/#json-for-types-with-constructors) shows how to use it. [`json.md`](json.md) has how JSON works otherwise.

## The problem

```korvai
type Status = Open | Done(at: Instant)

val s = step("status") { check() }     // was an error: Status has no JSON
```

Korvai has such types for everything that can be one of several things, and none of them could be stored. Nor could a record that has one in a field. The way around it was a field of type `Json` and two functions by hand.

The reason was that APIs differ in how they say which one it is, so any choice would be wrong for most. That is true, but it only matters for the JSON of others. A
program that stores something for itself, or has both ends of a connection, needs some form and does not care which.

## What it looks like

Nothing to write, as with records:

| Korvai | JSON |
| --- | --- |
| `Open` | `"Open"` |
| `Done(now)` | `{"type":"Done","at":"2027-01-02T05:43:00Z"}` |

**A constructor without fields is its name. One with fields is an object, with its name as `type` and then its fields.**

## The rules

- **Each constructor has its form by itself,** whatever the others are. So `"Open"` stays `"Open"` when someone adds a `Done(at: Instant)` to a type that had only names. If the form were one for the whole type, that would break all that is stored.
- **Reading takes both forms:** `{"type":"Open"}` is `Open` too, and `"Done"` is a `Done` without any field. So one that gets its first field can still be read, if that is an `Option`. Writing has only the one form.
- **Fields are as in a record.** One that is `None` is not written, and others that are in there are left out. A constructor with fields is always written as an object, also if all of them are `None`.
- **`type` comes first** when writing. When reading it can be anywhere.
- **It depends on `type` or `record`, not on how many constructors there are.** `type Order = Order(item: String)` has a `type` in its JSON, so a second constructor changes nothing. A `record` has none, as now.
- **A constructor whose field is called `type_` has no JSON,** as [that field is `type`](json.md#which-types-have-json) as well. It is an error when checking, with the `fix` to give it another name for JSON. No other field can
  be in the way, as `type` is a keyword, unless it gets that name [with `as`](#other-names-as).
- **All else has to have JSON,** as in a record: `Msg has no JSON: it is or contains a Ref (in Total.replyTo)`.
- **Types of the prelude are like others.** `Weekday` is `"Monday"`. `Option` and `Json` stay as they are.

`[A: Json]` needs nothing new: `step` takes a `Status` as soon as it has JSON.

## What it fails with

For a `record Order(id: Int, status: Status)`:

| JSON of `status` | Problem |
| --- | --- |
| `"Opne"` | `status: expected Open or Done, found "Opne"` |
| `{"type":"Opne"}` | `status.type: expected Open or Done, found "Opne"` |
| `{"at":"2027-01-02T05:43:00Z"}` | `status.type: this is missing` |
| `{"type":"Done"}` or `"Done"` | `status.at: this is missing` |
| `7` | `status: expected Open or Done, found 7` |

These are `Expected` and `MissingField`, which are there already. With more than ten constructors the text has the first nine and how many more there are.

## What can change later

This is what matters most for what is stored, as it may be read by the next version of a program:

| Change | Is old JSON still read? |
| --- | --- |
| A new constructor | Yes. But an older program cannot read the new one, unless it has [`as _`](#what-is-not-known-yet-as-_) |
| The order of constructors or fields | Yes |
| A new field that is an `Option` | Yes, also if it is the first one |
| Any other new field | No: `this is missing` |
| A field or a constructor with another name | No, unless it keeps the old one with [`as`](#other-names-as) |
| A constructor is taken away | Only what does not have it |
| A `record` becomes a `type` | No: `type: this is missing` |

**So renaming a constructor without an `as` makes stored JSON unreadable,** and the compiler cannot know. The names of constructors are part of the data, as the names of fields are. For what is stored it can be good to write the `as` from the start, also where it looks
as if it says nothing, `Open as "Open"`: whoever renames it later sees that the name is used elsewhere.

## For the JSON of others

The form above is right for what a program reads back itself. Others have their own, so what differs most can be written down where the type is.

### Other names: `as`

```korvai
type Status = Open as "open" | InProgress as "in_progress" | Done(at as "finished-at": Instant) as "done"

record User(id as "user-id": Int, name: String, tags as "labels": List[String] = [])
```

| Korvai | JSON |
| --- | --- |
| `InProgress` | `"in_progress"` |
| `Done(now)` | `{"type":"done","finished-at":"2027-01-02T05:43:00Z"}` |

- **For a field it stands next to the name,** as `id: Int as "user-id"` would look like another type, or a conversion. For a constructor it comes after the fields, as `Done as "done"(at: Instant)` would look like a call.
  In any other place the error has the right one as its `fix`.
- **It is the only name then,** for reading and for writing. Problems have it too: `status: expected open, in_progress or done, found "Open"`.
- **The program never sees it.** `user.id`, `copy(id = 2)`, `match` and `"${status}"` use the name in Korvai. So a text in a URL needs a `match`.
- **Names such as `plus_one` need no `as`,** as a field can be called that.
- **`toRecord` uses it as well,** so a column of a table can be called `"Order no."`.
- **A constructor can be renamed without breaking what is stored:** `Cancelled as "Aborted"`. The same goes for a field.
- **It is a text without `${}`,** and not empty. Only fields and constructors have one, and no parameters of functions. Two fields or two constructors with the same name in JSON are an error when checking. So is an `as` for the field of a `value`, whose name is not in the JSON.
- **`as` is no new keyword.** A field can still be called that.

### Another name than `type`, or always an object: `by`

```korvai
type Event by "kind" = Started as "started" | Moved(x: Int, y: Int) as "moved"
```

| Korvai | JSON |
| --- | --- |
| `Started` | `{"kind":"started"}` |
| `Moved(1, 2)` | `{"kind":"moved","x":1,"y":2}` |

**With `by`, each constructor is an object, also one without fields.** Whoever names the field has an API where all have it. So `by "type"` is the way to get `{"type":"Open"}`, and **it is not the same as no `by`**: without it `Open` is a text again. For the JSON of others it is
the usual one to write. Reading still takes both forms, so `by "type"` can be added to
a type later.

A field with the same name in JSON as the one after `by` is an error when checking. With `by "kind"`, one called `type_` is fine.

### What is not known yet: `as _`

Others add constructors without asking, such as a new kind of event. Then `parseJson` fails for it, and for a whole list with one in it. One constructor can take these:

```korvai
type Event by "type" = Paid(id: String) as "invoice.paid" | Refunded(id: String) as "charge.refunded" | Other(json: Json) as _
```

- **It gets all of the JSON,** if the name in there is none of the others: `{"type":"invoice.sent", ...}`, or a text such as `"paused"`. Writing it gives that JSON again.
- **A known name with something wrong is still a problem.** `{"type":"invoice.paid"}` is `id: this is missing` and no `Other`, or mistakes would go unnoticed. So is JSON without any name.
- **There is one at most,** and it has one field, of type `Json`.
- **It is only written if it is read as the same again.** `Other(JsonText("invoice.paid"))` is a panic in `toJson`: `Other with the name "invoice.paid" would be read as Paid`. So is one without any name.
- **It needs no `by`:** `type Status = Open as "open" | Unknown(json: Json) as _` takes a new status.

### Any other form: a type for it

`{"Done":{...}}`, numbers for constructors, constructors without a name, or two APIs with a form each for the same thing: for these the program has a type that looks like the JSON, and a function each way.

```korvai
record ApiOrder(id: Int, state: Int)     // 0 is open, 1 is done

fun order(o: ApiOrder): Order / {Fail[BadState]} = ...
fun toApi(o: Order): ApiOrder = ...
```

The types of the program then stay free of what an API looks like, and the conversion is ordinary code that can fail with an error of its own. Where nothing is certain, a field of type `Json` and a `match` do it.

**Why not two functions that belong to the type,** which `toJson` and `parseJson` then use? [They have to agree](formats.md#not-in-this-round), and nothing would notice if they do not. What is promised for all of JSON, that
what is written is read again as the same value, would then hold only where nobody wrote any. With `as` and `by` it always holds, as both directions come from one word. It can still be added, if programs show that they need it.

### Nothing warns

Until now a program with `Status` in its JSON did not compile, and whoever wrote it had to think about the form. Now an API can get an `"Open"` that it does not know. The same is true for the names of fields today: whoever talks to an API has
to look at its JSON. The guide for agents has a line about it.

### Other formats

`as` and `by` do not say JSON, as the names are not only for that: `toRecord` has them for the columns of a table. A format that is made of the same parts, such as YAML or TOML, needs only what makes a `Json` of its text, and `json.to[Order]` does the rest. XML is
not made of these, as it has attributes, and texts with elements in them. A type has one name for all formats. If two of them need different ones, that is [a second type](#any-other-form-a-type-for-it).

## Trying to break it

| Case | What happens |
| --- | --- |
| **`Option[Status]`** | Works. No `Status` is `null`, so `None` is never mistaken for one |
| **A type that has itself,** `Tree = Leaf \| Node(left: Tree, right: Tree)` | Works, as records that have themselves do. More than 1,000 levels are an error when reading and a panic when writing, as now |
| **Type parameters,** `Result[A] = Good(value: A) \| Bad(why: String)` | Has JSON where `A` has, also in a generic function |
| **A field that is an `A`, which has a `type` of its own** | Nothing gets mixed up, as it is an object inside of its field |
| **Two types with a constructor of the same name** | Each is read by its own type |
| **A `value` with a `Status`** | Is as the `Status` in it |
| **A record with rules in a constructor** | Its rules are asked, with the place: `status.stay: Backwards` |
| **`type` comes twice** | The last one counts, as for every name |
| **`"type": null`, or a number there** | `status.type: expected Open or Done, found null` |
| **Keys of a `Map`** | Still have to be a `String` |
| **`toRecord`** | Works for a type whose constructors all have no fields: a cell of a table is then `Open`. With fields it is an error when checking |
| **A program with its own `toJson` for the type** | That one still counts where it is called. Inside a record the built-in form is used, which was an error before |
| **A field of type `Json`, filled by hand** | Goes on working |

## How it works

`JsonShape` describes a type by a text, in which each record has a number. A type with constructors is one more kind of these (`u`, or `U` with `by`): the name of the field that says which one it is, and for each constructor its name and a number, as each is like a record. Types that have themselves, gaps for `[A: Json]` and
what checks rules work through the same numbers, so they need nothing of their own. `Jsons` reads and writes by it. Both engines and a native binary share all of that.

Names can have any character, so those that mean something in that text are written in another way there (`SPECIAL`).

The parser checks all that is wrong with the names themselves. Only what is no problem without JSON waits until some is made: a field `type_`, or one of a type that has none.

No program breaks, as all of this was an error before. `JsonConstructorsTest` has the tables above, each error, and random types with names that are hard to read: what is written is read again as the same value.

## Other ways

- **`{"Done":{"at":...}}`,** as Rust does it if nothing else is said. It needs no name such as `type`, but few APIs have it, and it is harder to read for people and in other languages.
- **Always an object,** so `{"type":"Open"}`. One rule in place of two, but a type with only names is the most common one in JSON, and is a text there. Who wants it writes [`by "type"`](#another-name-than-type-or-always-an-object-by).
- **Names only if the whole type has no fields,** and objects otherwise. Adding a constructor with fields would then change how all others are written.
- **A tag nobody else has,** such as `"$type"`. It would never be in the way of a field. But `type` cannot be either, as it is a keyword, and it is what many APIs have.
- **It has to be asked for,** as in `type Status json = ...`. Then nobody uses it for an API by mistake. But records need no such word, and for the same mistake in the name of a field there is none.
- **Names in small letters,** `"in_progress"` for `InProgress`. Right for more APIs, but still a guess: others have `inProgress` or `IN_PROGRESS`. And a name in the JSON could no longer be found in the program.

- **`json Status { Open = "open", Done(at = "finished-at") = "done" }`,** in a place of its own. It could give a type several forms, and give one to types of others. But each name is there twice, and it has to be said which of them counts.
- **Showing the JSON,** `Done(at) = {"type": "done", "finished-at": at}`. It can do the most and explains itself, but it is long, and a small language of its own.
- **Annotations,** `@json("open") Open`. They say that it is for JSON, but they are a whole new thing in the language for this alone.

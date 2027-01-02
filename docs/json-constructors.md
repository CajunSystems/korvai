# JSON for types with several constructors

A design, not built yet. What is open is [at the end](#to-decide). [`json.md`](json.md) has how JSON works otherwise.

## The problem

```korvai
type Status = Open | Done(at: Instant)

val s = step("status") { check() }     // error: Status has no JSON
```

Korvai has such types for everything that can be one of several things, and none of them can be stored. A record that has one in a field cannot be either. The way around it is a field of type `Json` and two functions by hand.

The reason was that [APIs differ](json.md#which-types-have-json) in how they say which one it is, so any choice would be wrong for most. That is true, but it only matters for the JSON of others. A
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
- **A constructor whose field is called `type_` has no JSON,** as [that field is `type`](json.md#which-types-have-json) as well. It is an error when checking, with the `fix` to call it something else. No other field can
  be in the way, as `type` is a keyword.
- **All else has to have JSON,** as in a record: `Msg has no JSON: it is or contains a Ref (in Total.replyTo)`.
- **Types of the prelude are like others.** `Weekday` is `"Monday"`. `Option` and `Json` stay as they are.

`[A: Json]` needs nothing new: `step` takes a `Status` as soon as it has JSON.

## What it fails with

For a `record Order(id: Int, status: Status)`:

| JSON of `status` | Problem |
| --- | --- |
| `"Opne"` | `status: expected Open or Done, found "Opne"` |
| `{"type":"Opne"}` | `status.type: expected Open or Done, found "Opne"` |
| `{"at":"2027-01-02T05:43:00Z"}` | `status.type: missing` |
| `{"type":"Done"}` or `"Done"` | `status.at: missing` |
| `7` | `status: expected Open or Done, found 7` |

These are `Expected` and `MissingField`, which are there already. With many constructors the text has the first ten and how many more there are.

## What can change later

This is what matters most for what is stored, as it may be read by the next version of a program:

| Change | Is old JSON still read? |
| --- | --- |
| A new constructor | Yes. But an older program cannot read the new one, and says which it knows |
| The order of constructors or fields | Yes |
| A new field that is an `Option` | Yes, also if it is the first one |
| Any other new field | No: `missing` |
| A field or a constructor with another name | No |
| A constructor is taken away | Only what does not have it |
| A `record` becomes a `type` | No: `type: missing` |

The names of constructors become part of the data, as the names of fields are now. That belongs in the tour.

## For the JSON of others

The form above is right for an API that says `{"type":"Done", ...}`, which many do. It is wrong for one with `"open"` or `"in_progress"`, as names of constructors begin with a capital.

**Nothing warns about that.** Until now such a program did not compile, and whoever wrote it had to think about it. Now it gets an error when it reads, and the API gets an `"Open"` that it does not know. The same is true for
the names of fields today: whoever talks to an API has to look at its JSON.

What can follow is a name for JSON, and the syntax is free for it:

```korvai
type Status = Open as "open" | InProgress as "in_progress" | Done as "done"(at: Instant)
```

It would also allow to rename a constructor without breaking what is stored. It changes nothing for types without it, so it can wait for a program that needs it. Where the `as` goes if there are fields, whether fields can have one, and another
name than `type`, are questions for then. Forms such as `{"Done":{...}}`, or to tell constructors apart by their fields, stay with `Json` and a `match`.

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

`JsonShape` describes a type by a text, in which each record has a number. A type with constructors becomes one more kind of these: its name, and for each constructor the same as for a record. Types that have themselves, gaps for `[A: Json]` and
what checks rules work through the same numbers, so they need nothing of their own. `Jsons` reads and writes by it. Both engines and a native binary share all of that.

## Steps

| Step | | Size |
| --- | --- | --- |
| 1 | The checker and the runtime, with both tables above as tests. Random types with constructors: what is written is read again as the same value | M |
| 2 | `toRecord` for types without fields | S |
| 3 | The tour, the guide for agents, [`json.md`](json.md), and `Status` in the example of [`generic-json.md`](generic-json.md) | S |

No program breaks, as all of this is an error now.

## Other ways

- **`{"Done":{"at":...}}`,** as Rust does it if nothing else is said. It needs no name such as `type`, but few APIs have it, and it is harder to read for people and in other languages.
- **Always an object,** so `{"type":"Open"}`. One rule in place of two, but a type with only names is the most common one in JSON, and is a text there.
- **Names only if the whole type has no fields,** and objects otherwise. Adding a constructor with fields would then change how all others are written.
- **A tag nobody else has,** such as `"$type"`. It would never be in the way of a field. But `type` cannot be either, as it is a keyword, and it is what many APIs have.
- **It has to be asked for,** as in `type Status json = ...`. Then nobody uses it for an API by mistake. But records need no such word, and for the same mistake in the name of a field there is none.
- **Names in small letters,** `"in_progress"` for `InProgress`. Right for more APIs, but still a guess: others have `inProgress` or `IN_PROGRESS`. And a name in the JSON could no longer be found in the program.

## To decide

1. **The form:** a name, or an object with `type`. This is the one thing that cannot be changed once programs have stored something. Proposed as above.
2. **Without asking for it:** each type has it, as records do. The price is that [nothing warns](#for-the-json-of-others) if an API has another form. Proposed: yes.
3. **`as "open"`** now or later. Proposed: later, when a program needs it.

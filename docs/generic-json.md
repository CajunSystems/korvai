# JSON in generic functions

A design, and nothing of it is built. [`json.md`](json.md) has how JSON works now.

## The problem

The type that JSON is for [has to be known at the call](json.md#how-it-works). So a generic function cannot store or read its own `A`:

```korvai
effect Journal {
  look(key: String): Option[String]
  note(key: String, text: String): Unit
}

// Does `body` once, and after a restart gives what it gave then
fun step[A, e](key: String, body: () -> A / e): A / {Journal, Fail[Invalid[A]] | e} = match look(key) {
  Some(text) -> text.parseJson[A]                            // needs a type that is known here
  None -> { val x = body(); note(key, x.toJson.toText); x }  // the same
}
```

The way around it is two more parameters, and two functions at every call:

```korvai
step("order", { x: Order -> x.toJson }, { j -> j.to[Order]() }) { buy() }
```

- **It is the main gap that the first program of others found.** Whoever writes a library for storage, queues, caches or HTTP has it.
- **Korvai has it too.** `httpPostJson`, `httpPutJson` and `jsonResponse` take any value, which no function of a program can. They only do as the compiler knows
  their names (`JSON_OF_ANY`) and writes `.toJson` into each call.

## What it looks like

A type parameter can say that it has JSON:

```korvai
fun step[A: Json, e](key: String, body: () -> A / e): A / {Journal, Fail[Invalid[A]] | e} = match look(key) {
  Some(text) -> text.parseJson[A]
  None -> { val x = body(); note(key, x.toJson.toText); x }
}

val order = step("order") { buy() }     // nothing to pass
```

There is one new thing to learn: **`A: Json` means that whoever calls this has to know how an `A` looks in JSON.** Inside, `A` is then like a record: `toJson`, `to`, `parseJson` and
`json` work for it, for `List[A]`, and for records that have it, such as a `Page[A]`.

## The rules

- **Each call is checked as `toJson` is now.** `step("x") { 5.seconds }` is an error at that call: `step needs JSON for its A, but Duration has none`, with the same `fix`.
- **A generic function can pass it on,** if its own parameter has it too. If not, the error says to write `[A: Json]` there.
- **It is written, and never worked out.** Otherwise a `toJson` in the body of a function would break those that call it, and nothing in its type would say why. The error for a missing one has the `fix`.
- **Only functions have it.** A record does not need it, as `Box[A]` has JSON where `A` has. For operations of an effect see [below](#not-in-the-first-version).
- **`Json` is the only word that can be there,** and no type is looked up for it. A program with a type `Json` of its own loses nothing.
- **Adding it to a `pub` function breaks callers,** taking it away does not. So for a library it belongs in the list of what changed, as a new effect in a row does.

## Is this a type class?

No, and it should not become one by accident. There are no instances, nobody can declare how a type looks in JSON, and there is no search for who did. The compiler knows which types have JSON, as today.
This only lets a function say that it needs one of them.

Order is the next one that could be like this, as `xs.sort` has the same limit in a generic function. That needs a program that asks for it.

## Trying to break it

| Case | What happens |
| --- | --- |
| **`Option[A]` inside** | Refused, also as a field of a record. `A` can be an `Option[Int]`, and [JSON has one `null`](json.md#which-types-have-json), so `Some(None)` would be read as `None`. Saying nothing about it breaks the promise that what is written is read again. To allow it later breaks no program; to refuse it later would |
| **`A` itself is an `Option[Order]`** | Allowed. It is `null` or the order, as now |
| **A `value` whose field is an `A`** | Refused inside, for the same reason |
| **`toRecord[A]`** | Refused. It needs a record whose fields are single texts, which `A: Json` does not say |
| **`val f = step`** | A function value has one type, as now. Once that is known, the value takes the description along. If it never is, that is an error |
| **A function in the body, a fiber or an actor** | They can use it, as they can use a parameter. It never changes, so they can share it |
| **Another node** | Nothing new is sent. Functions cannot be messages, and an [entry](cluster.md) is a top-level `val` whose types are known |
| **`{ e -> ... }` around `text.parseJson[A]`** | Works, as it is the only error of the function itself |
| **`x: Invalid[A] -> ...` in the generic function** | [Refused, as now](invalid.md#trying-to-break-it). It could work, as the name of `A` is there, but not for an `A` without `Json`. Not in the first version |
| **The caller's `x: Invalid[Order] -> ...`** | Has to get what `parseJson[A]` failed with inside `step`. So the name of `A` goes along with the description. For `List[A]` it is made of that of `A` |
| **Rules on `Order`** | Checked when `step` reads one. What checks them goes along too |
| **Two records, each with rules, in one `Pair[A, B]`** | Each comes with its own checks. Now they are counted through for each call, so this is the easiest thing to get wrong |
| **A function that calls itself with a `List[A]`** | Each call makes a larger description. That is right, and must not stay in memory for ever: `Jsons.shapes` keeps all that it has seen |
| **The default of a parameter,** `text: String = x.toJson.toText` | Worked out at the call, so the description has to be there before the defaults |
| **A loop by a tail call** | Stays one, and the description is the same each time round |
| **`[e: Json]` for a row** | An error |
| **Java** | No change, as [Java cannot call](java.md) a function with type parameters |

## How it works

Now each call of `toJson` and the like has a hidden argument: a text such as `lr0.;Order,Order,id:i`, and a list of what checks the rules.
**The same goes to every function with an `[A: Json]`, as a hidden parameter after all others.** There is still no code for each type and no reflection.

- **The checker** knows at each call what `A` stands for (`Callee.vars`), and when that is settled. It has to ask `JsonShape` for these as well, and to remember which hidden arguments a call has.
- **`JsonShape`** gives a text with a gap where there is a type parameter that has `Json`. Without gaps it is a constant, as now, so what works today costs what it costs today.
- **At run time** the gaps are filled with the descriptions that the function got. The text numbers its records and checks, so two texts cannot just be put together. The description becomes a value: the shape,
  its checks and the name for `Invalid`. Only those without gaps are kept for ever.
- **Both engines** pass arguments for functions of the program. Now only built-in ones can have hidden ones: `callKnown` in `Lower` ignores them for all others, and the interpreter adds them only for methods.

The three special cases go: `httpPostJson[A: Json](url: String, value: A, ...)` is then an ordinary function of the prelude. A value of type `Json` still works, as `Json` has JSON.

## What it does not solve

**A type with several constructors still has no JSON,** so `step` cannot give a `Status = Open | Done(at: Int)`. The reason is that [APIs differ](json.md#which-types-have-json). But what a program writes for
itself to read again needs no certain form, only some form. That is a question of its own, and the one that comes next: it may have been part of why the first program wrote its conversions by hand.

## Not in the first version

- **Operations,** as in `effect Store { save[A: Json](key: String, x: A): Unit }`. The clause of a handler would get the description. Until then the operation takes a `Json` or a text, and a generic function
  around it has the `[A: Json]`, as `step` does. A test can then look at what was stored, too.
- **`Option[A]`, and a case for `Invalid[A]`,** see above.

## Steps

| Step | | Size |
| --- | --- | --- |
| 1 | The checker: `[A: Json]`, the errors with their `fix`, gaps in `JsonShape`. All of the table above that is refused, as tests | M |
| 2 | Hidden parameters in both engines, and descriptions as values. The rest of the table as tests. Random types: what a generic function writes and reads is the same as without it | L |
| 3 | `httpPostJson`, `httpPutJson` and `jsonResponse` without `JSON_OF_ANY`. No program may notice | S |
| 4 | The tour, the guide for agents and [`json.md`](json.md) | S |

Nothing breaks, so it can come in any version.

## Other ways

- **A value that is passed by hand:** `step("order", jsonOf[Order]) { buy() }`, with a type `JsonOf[A]` that has `read` and `write`. Much smaller, as it needs no hidden parameters and no syntax, and it can be a field of
  a record or go to an operation. But it is one more argument at every call, which the compiler knows already, and for a `List[A]` inside one has to build it: `json.list`. It can be added to this later, as it
  is the same value at run time.
- **Worked out from the body,** as the checker does for type parameters that are sent in messages (`sent`). No syntax, but a change in a body breaks callers without a word in the type.
- **Values that know their type at run time.** Every list and every record would carry it, for the few that become JSON. And reading needs the type before there is a value.
- **Code for each type,** as in Rust. Larger programs, and the interpreter would need it too.
- **Type classes.** They solve this and order, equality and more. They also bring instances, where these may be declared, and which one counts. Much to learn for one need.

## To decide

1. **The word.** `[A: Json]` is short, but in Kotlin it would mean "is a `Json`". `[A: HasJson]` cannot be misread. This text assumes `Json`, as the compiler can explain a mistake.
2. **Types with several constructors:** whether they get a form of their own right after this, for what a program reads back itself.

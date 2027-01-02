# JSON in generic functions

Built, in the [steps](#steps) below. [The tour](https://cajunsystems.github.io/korvai/tour/#json-in-generic-functions) shows how to use it. [`json.md`](json.md) has how JSON works otherwise.

## The problem

The type that JSON is for [has to be known at the call](json.md#how-it-works). So a generic function could not store or read its own `A`:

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

The way around it was two more parameters, and two functions at every call:

```korvai
step("order", { x: Order -> x.toJson }, { j -> j.to[Order]() }) { buy() }
```

- **It was the main gap that the first program of others found.** Whoever writes a library for storage, queues, caches or HTTP had it.
- **Korvai had it too.** `httpPostJson`, `httpPutJson` and `jsonResponse` take any value, which no function of a program could. They only did as the compiler knew
  their names (`JSON_OF_ANY`) and wrote `.toJson` into each call.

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
- **`Json` is the first of these constraints,** and so far the only one. Korvai has a list of them, and [more can follow](#more-constraints). One can have several: `[A: Json + Ordered]`.
- **They are names of their own kind,** and no type is looked up for one. They are no keywords either: they only mean something after the `:`, so a program with a type `Json` of its own loses nothing.
- **`Json` means both, reading and writing.** One check answers both, so each type that can be written can be read back, and there is no need for two names. Only some values cannot be written: a `NaN` or `Infinity` in a
  `Double` is a panic, as always.
- **It belongs to the type of the function,** as its effects do. Whoever reads `fun step[A: Json, e](...)` sees what it needs.
- **Only types have constraints,** and effects such as `e` have none. So `[e: ...]` stays free.
- **Adding it to a `pub` function breaks callers,** taking it away does not. So for a library it belongs in the list of what changed, as a new effect in a row does.

## Is this a type class?

It looks like one where it is used. `fun step[A: Json, e](...)` is what Haskell writes as `step :: Json a => ...`, a qualified type, and it works in the same way: whoever calls passes something that nobody sees. What is not there is the rest:

- **No instances.** The compiler knows which types have JSON by what they are made of, as today. Nobody declares it, so there is no question of where that may be, or which one counts.
- **It is written, and never worked out,** see above. Haskell finds it in the body.
- **Programs cannot add a constraint,** the compiler knows all that there are. With their own these would be interfaces, a much larger step that needs a design of its own. The syntax leaves room for it.

It is no upper bound, as in Kotlin: `A: Json` never says that an `A` is a `Json`.

## More constraints

Each waits for a program that needs it:

| | What it would be for |
| --- | --- |
| `Ordered` | `xs.sort` in a generic function, which is an error now |
| `Message` | To say that an `A` is sent to an actor. The checker works that out today, and no type shows it |

Both only need the checker, as far as is known, and nothing at run time.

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
| **A function that calls itself with a `List[A]`** | Each call makes a larger description. That is right, and it must not stay in memory for ever. Only the texts in the program do, see below |
| **The default of a parameter,** `text: String = x.toJson.toText` | Worked out at the call, so the description has to be there before the defaults |
| **A loop by a tail call** | Stays one, and the description is the same each time round |
| **`[e: Json]` for a row** | An error |
| **Two functions that call each other,** and only one says it | An error at the other one, if its types are worked out |
| **A `step` for a `List[B]` with one for a `B` in it,** in a generic function | Refused, as `Fail[Invalid[B]]` inside `Fail[Invalid[List[B]]]` is in every generic function. With types that are known it works |
| **Java** | No change, as [Java cannot call](java.md) a function with type parameters |

## How it works

Each call of `toJson` and the like has a hidden argument: a text such as `lr0.;Order,Order,id:i`, and a list of what checks the rules.
**The same goes to every function with an `[A: Json]`, as a hidden parameter after all others.** There is still no code for each type and no reflection.

- **The checker** knows at each call what `A` stands for (`Callee.vars`), and when that is settled. It has to ask `JsonShape` for these as well, and to remember which hidden arguments a call has.
- **`JsonShape`** gives a text with a gap where there is a type parameter that has `Json`. Without gaps it is a constant, as now, so what works today costs what it costs today.
- **At run time** a description is a value, `Jsons.Description`: the text, its checks, the name for `Invalid`, and what the function got for the gaps. Nothing is put together: who reads or writes and comes to a gap goes on with
  the description that is for it, and with its checks. So a `List[A]` costs one small object, however large the `A`, and what is made of a text is kept for ever only for texts that are in the program.
- **Both engines** add the hidden arguments (`Described`) after all others, give them to the defaults of parameters, and make a function that knows them where one is used as a value.

`httpPostJson[A: Json](url: String, value: A, ...)` and its like were special cases of the compiler before, and are ordinary functions of the prelude now. A value of type `Json` still works, as `Json` has JSON.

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
| 1 | The checker: `[A: Json]`, the errors with their `fix`, gaps in `JsonShape`. All of the table above that is refused, as tests. Done, see `GenericJsonTest` | M |
| 2 | Hidden parameters in both engines, and descriptions as values. The rest of the table as tests. Random types: what a generic function writes and reads is the same as without it. Done | L |
| 3 | `httpPostJson`, `httpPutJson` and `jsonResponse` without `JSON_OF_ANY`. No program may notice. Done | S |
| 4 | The tour, the guide for agents and [`json.md`](json.md). Done | S |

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

- **Types with several constructors:** whether they get a form of their own right after this, for what a program reads back itself.

# Shorter rows

A design, not built. Two changes that belong together: a private function can leave its row out, and a long row gets a name. Private functions then mostly need no row at all, so the names are
for public ones, where long rows are written again and again.

## Rows that are inferred

**What a private function leaves out is inferred, and `pub` tells the whole truth.**

| | Today | New |
| --- | --- | --- |
| `fun f(n: Int) = ...` | Result type and row are inferred | The same |
| `fun f(n: Int): Int = ...` | Has to be pure | **The row is inferred** |
| `fun f(n: Int): Int / {Console} = ...` | Checked against what is written | The same |
| `pub fun f(n: Int): Int = ...` | Has to be pure | The same |
| `pub fun f(n: Int): Int / {Console} = ...` | Checked against what is written | The same |

Today a result type makes a function stricter: this is an error, and compiles without `: Int`.

```text
fun twice(n: Int): Int = { println("twice"); n * 2 }

error: Console.println performs Console, but 'twice' must be pure
```

With the new rule:

```text
// Private: the row is inferred as {Journal, Model, Fail[JournalError]}
fun draft(order: Order): Text = { note("draft"); ask(order.text) }

// Public: the row is written, and checked
pub fun review(order: Order): Decision / {AgentWorkflow} = decide(draft(order))

// Public and pure: nothing more to write
pub fun total(order: Order): Int = ...
```

- **Nobody has to write `/ {}`.** It is still a row like others, as a type such as `ChildSpec[{}]` needs it, but the guide does not teach it. What has to stay pure is `pub`, or is called by a
  `pub` function without a row.
- **Function types stay as they are.** `(Int) -> Int` is a pure function, as there is no body to infer from. The same goes for the operations of an effect and for `extern` functions.
- **With `pub`, a private function may need a row.** The `fix` of that error has the whole row, to paste.
- **A generic function that calls itself with another type** needs its written type for that, also if its row is inferred. It compiles today, and has to go on doing so.

**What it costs:** a private function with a result type no longer promises to be pure. In our own `.krv` files about 75 are written like that. If one of them begins to print, the error comes at the
`pub` function or the test that uses it, and `korvai why` shows the way there. "No row means pure" becomes a rule for `pub` functions and function types, in the
[tour](https://cajunsystems.github.io/korvai/tour/), the [start](https://cajunsystems.github.io/korvai/start/) and the guide for agents.

## Names for rows

```text
pub row Workflow = {Journal, Events, Fail[JournalError]}
pub row Agents = {Model, Events, Fiber, Fail[AgentError]}

// A row made of rows
pub row AgentWorkflow = {Workflow, Agents, Approval}

pub fun review(order: Order): Decision / {AgentWorkflow} = ...

// With more effects, and with an open tail
pub fun runAll[A, e](body: () -> A / {AgentWorkflow | e}): A / {AgentWorkflow, Files | e} = ...
```

A name means just what is in it. `{AgentWorkflow}` is the same type as this, and a function may say either:

```text
{Journal, Events, Model, Fiber, Approval, Fail[AgentError | JournalError]}
```

### Rules

1. **Rows are only added.** `Events` is in `Workflow` and in `Agents`, and counts once. Two `Fail`s become one with the errors of both. There is no way to take something away.
2. **A name can be wherever a row is written:** functions, function types, operations of an effect, and `ChildSpec[{Workflow}]`. The braces stay, and `/ Workflow` is an error that says to
   write `/ {Workflow}`.
3. **It can have type parameters,** as in `row Worker[M] = {Actor[M], Actors, Clock}`, used as `{Worker[ClerkMsg], Shelf}`. They have no constraints: an effect has none either, and the function says
   what it needs.
4. **No open tail in the declaration.** `row X = {Journal | e}` is an error, so each function shows by itself whether its row is open.
5. **A handler is for an effect.** `with Workflow { ... }` is an error that lists the effects to handle.
6. **`pub` and `import` work as for effects.** `row` only means something before a name with a capital letter, so a variable can still be called `row`.

These are errors: a row that contains itself, one with the name of an effect, and the same effect written twice in one place, as today.

### What the compiler says

The fix names the row only if that is in the program itself, not in a library:

```text
error: Clock.sleep performs Clock, but 'review' allows only {AgentWorkflow}, which has no Clock
  = fix: add Clock to the row of 'review' or to AgentWorkflow, or handle it here

error: Worker[ClerkMsg] has Actor[ClerkMsg] and Worker[TillMsg] has Actor[TillMsg], but a row can have only one Actor
```

`korvai show AgentWorkflow` prints all of its effects, and where each comes from.

### What to know before using them

- **A public row is a promise.** With one more effect in it, whoever handles all of them has one more to handle. This goes into [`versions.md`](versions.md).
- **It can hide too much.** A name such as `Everything` says nothing to a reader. The guide says to name what belongs together.

Rows are gone once the types are checked, so the runtime, both engines and the jars stay as they are. Our own prelude has a use for one: the row of a supervisor is in it four times.

## Private effects in public rows

A `pub fun` can have a private effect in its row today. Another module can call it then, but neither name nor handle that effect. It becomes an error, for functions and for named rows: make the
effect `pub`, or handle it in the module. This one can break a program.

## Steps

| | | Size |
| --- | --- | --- |
| 1 | Private functions without a row are inferred, and the guides say so | S |
| 2 | `row`: the declaration, `pub` and `import`, type parameters, `fmt` | M |
| 3 | Messages that say what a name lacks, `show`, and the prelude's own row | S |
| 4 | The error for a private effect in a public row | S |

**Open:** the number of the release. Steps 1 to 3 should break nothing. Step 4 can, so by [our rules](versions.md) it cannot be in a 0.6.x.

# Shorter rows

**`/ _` is there. Names for rows are a design, not built.** Two changes that belong together: a private function can write `/ _` for its row, and a long row gets a name. Private functions then mostly need no list
of effects, so the names are for public ones, where long rows are written again and again.

## Rows that are inferred

**No row means pure, everywhere. `/ _` means that there are effects, and the compiler knows which.**

```text
// Pure, and checked
fun total(order: Order): Int = ...

// Has effects: here the row is {Journal, Model, Fail[JournalError]}
fun draft(order: Order): Text / _ = { note("draft"); ask(order.text) }

// Has just these, and that is checked
pub fun review(order: Order): Decision / {AgentWorkflow} = decide(draft(order))
```

| | Before | Now |
| --- | --- | --- |
| `fun f(n: Int): Int = ...` | Has to be pure | The same |
| `fun f(n: Int): Int / _ = ...` | An error | **The row is inferred** |
| `fun f(n: Int): Int / {Console} = ...` | Checked against what is written | The same |
| `fun f(n: Int) = ...` | Result type and row are inferred | The same. It says nothing about either, as with `main` |
| `pub fun` | Writes its result type and its row, and is pure without one | The same |

`_` already stands for what the compiler finds out in a type inside of a function, as in `val g: (Int) -> _`.

- **`pub` with `/ _` is an error,** and its `fix` has the whole row, to paste.
- **The `fix` for a missing effect offers it,** for private functions: `add Console to the row of 'f', write / _, or handle it here`.
- **`/ _` for a function that is pure compiles,** and `korvai check --warn` lists it. As an error it would be in the way whenever somebody takes out a `println` for a moment. So no row is always
  pure, and `/ _` nearly always means effects.
- **Only for functions with a body.** The type of a function, an operation of an effect and an `extern` function have nothing to infer it from.
- **A generic function that calls itself with another type** can do so with `/ _` too, as its types are written. So can several that call each other, as the two loops of our supervisor do. If the row
  would have no end, as with `Fail[Invalid[A]]` of a call with a list of `A`, the error says to write it.
- **The row of an actor also says what `receive()` gives,** in `Actor[Msg]`. With `/ _` that comes from a `match` on the message, or from `val m: Msg = receive()`.

**Not chosen:** to infer the row of a private function whenever it is left out. Then the same line would mean something else with `pub` before it, and about 75 functions in our own `.krv` files would
no longer promise to be pure.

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
| 1 | `/ _` for private functions, with the fixes and `--warn`, and in the guides. **Done** | S |
| 2 | `row`: the declaration, `pub` and `import`, type parameters, `fmt` | M |
| 3 | Messages that say what a name lacks, `show`, and the prelude's own row | S |
| 4 | The error for a private effect in a public row | S |

**Open:** the number of the release. Steps 1 to 3 should break nothing. Step 4 can, so by [our rules](versions.md) it cannot be in a 0.6.x.

# Mutation in the row

The design for the [roadmap item](roadmap.md#mutation-in-the-row) of that name. Steps 1 and 2 are done: a prototype in the checker, which is not
in this repository, ran every program there is. The rest is still to be written.

## The rule

**A function has `Mutation` in its row if it uses a `var` from outside of itself, and that `var` is not in view where the row is read.**

```korvai
fun sum(xs: List[Int]): Int = { var n = 0; xs.forEach { x -> n = n + x }; n }      // pure, as before
fun counter(): ((Int) -> Int / {Mutation}) = { var n = 0; { x -> { n = n + x; n } } }
```

- `Mutation` is a built-in effect without operations, like `Java`. Nothing can handle it, and `main`, tests and entries may have it.
- **Reading counts too.** `{ n }` gives something else after another function has changed `n`.
- `counter` itself is pure: each call makes a new `var`. What it returns is not.
- The parentheses are needed, as a row after a result type belongs to the function that is declared. That is so for every effect.
- Rows are inferred as ever, so `fun counter() = ...` needs no change.

## How the checker knows

Each `var` gets a label of its own, which is an effect that only the checker sees.

1. A use of `n` performs the label of `n`. In the block that declares `n` that is allowed, just as `handle` allows its effect in its body. So a
   function that uses its own `var` shows nothing.
2. A lambda that uses `n` has the label in its row, and so has whatever calls it: `xs.forEach { ... }` performs it through `e`. All that is
   how effects work already.
3. Where the block of `n` ends, its label turns into `Mutation` in the type of the block's result.
4. Where a row is written, `Mutation` allows any label. Without it, the label is an error.
5. If a function gets out by another way, such as a `var` further out, that is an error with a `fix`: write the type of that `var`, with `Mutation`.

`resume` has the row of the function around its handler, so labels get into that row without getting out. They are dropped at the end of the block.

## What breaks

Counted with the prototype. All that does not have to change still passes; the 8 tests have not been changed yet:

| | Programs | Have to change |
| --- | --- | --- |
| `examples/` | 9 | 0 |
| Code on the site | 50 | 1, the `counter` that shows today's gap |
| The prelude | 1 | 1 line: `entry` allows `Mutation` in its body |
| Tests | 482 | 8 |

The 8 put a function that uses a `var` into a type without a row: a record's field, an operation's parameter, or a `() -> Unit` parameter. Six of them
test how a `var` moves around. **That is far from most programs, so the plan stands.**

## What it costs

- **A function that makes a counter and uses it has `Mutation`,** though nobody outside can tell:

  ```korvai
  fun three(): Int / {Mutation} = { val add = counter(); add(1); add(2) }
  ```

  The type of `counter` does not say that its `var` is new. Saying so needs types that name a `var`, which is too much for this. The same body with
  the `var` in it is pure.
- **A record or parameter must say it.** `record Button(run: () -> Unit)` takes no function that counts. It needs `() -> Unit / {Mutation}`, or a
  row parameter, `record Button[e](run: () -> Unit / e)`.

## What it does not do

**`Sharing.kt` stays.** The roadmap hoped that a signature would say what may not go to `fork` or `spawn`. It says only half:

- No `Mutation` and no label: safe to pass on. This is new, and can be read off a signature.
- `Mutation`: not known. `fork { val add = counter(); add(1) }` is fine, as the `var` is the fiber's own, while a counter from outside is not.
  Rejecting both would forbid actors with such state, so the whole program is still looked at for these.

## Errors

One for each function and `var`, not for each use, at the first use:

```
field.krv:2:44: error: this function uses the var 'n' from outside, which is Mutation, but it must be pure here
   = fix: write the type that it is passed to with / {Mutation}
```

If the `var` also gets to another fiber, that error comes first, as its `fix` is another one. `korvai why Mutation` ends at the use of the `var`,
and `--deny Mutation` works as for any effect.

## Steps

| | Step | State |
| --- | --- | --- |
| 1 | How it works, what it is called | This document. `Mutation`, as `Mut` would look like Rust's, which marks a variable |
| 2 | Count what changes | [Done](#what-breaks) |
| 3 | The checker, the errors, `korvai why`, `--deny`, and the docs | |
| 4 | Let `Sharing.kt` skip what has no `Mutation`, if that makes it simpler or faster | |

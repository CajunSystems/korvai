# Mutation in the row

How the [roadmap item](roadmap.md#mutation-in-the-row) of that name works, and why it is as it is.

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
4. Where a row is written, `Mutation` allows any label. Without it, the label is an error. Data that has such functions may go to where the type
   has `Mutation` too: a `List[() -> Int]` whose functions use a `var` is a `List[() -> Int / {Mutation}]`.
5. If a function gets out by another way, that is an error with a `fix`: write the type, with `Mutation`. The ways are a `var` further out,
   what is given to `fail`, `resume` or another operation, and a function whose own type is being inferred together with this one.

`resume` has the row of the function around its handler, so labels get into that row without getting out. They are dropped at the end of the block.

## What breaks

| | Programs | Had to change |
| --- | --- | --- |
| `examples/` | 9 | 0 |
| Code on the site | 50 | 1, the `counter` that shows today's gap |
| The prelude | 1 | 1 line: `entry` allows `Mutation` in its body |
| Tests | 482 | 8 |

The 8 put a function that uses a `var` into a type without a row: a record's field, an operation's parameter, or a `() -> Unit` parameter. Six of them
test how a `var` moves around. That is far from most programs, so the plan stood.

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

It could skip functions whose type has no `Mutation`, but does not. It takes 1 to 4 ms for each of the examples, so there is little to gain. It also needs
to know more of these functions than that: which operations they perform, and whether they pass on what they are given. And inside the block of a
`var` the types do not say `Mutation` yet.

## Errors

One for each function and `var`, not for each use, at the first use:

```
field.krv:2:39: error: using the var 'n' from outside performs Mutation, but the function passed here must be pure
   = fix: write the type that it goes to with / {Mutation}
```

If the `var` also gets to another fiber and all is in one file, that error comes first, as its `fix` is another one. `korvai why Mutation` ends at the use of the `var`,
and `--deny Mutation` works as for any effect.

## Steps

| | Step | State |
| --- | --- | --- |
| 1 | How it works, what it is called | This document. `Mutation`, as `Mut` would look like Rust's, which marks a variable |
| 2 | Count what changes | [Done](#what-breaks) |
| 3 | The checker, the errors, `korvai why`, `--deny`, and the docs | Done |
| 4 | Let `Sharing.kt` skip what has no `Mutation`, if that makes it simpler or faster | [It does neither](#what-it-does-not-do), so it stays as it is |

`MutationTest` also makes functions at random, from others, `var`s and handlers. Each that the checker calls pure is called twice and has to give the
same both times.

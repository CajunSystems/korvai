---
name: scenarios
description: Check that the test suites cover a change to Korvai in every scenario, when a feature, effect, operation, prelude function or part of the runtime is added, changed or removed. Use before a pull request is opened, and when one is reviewed.
---

# Are all scenarios tested?

Bugs in Korvai's runtime have come from things that work alone and fail together: a clause that fails while other fibers wait for its handler, or a
run inside a handler that is cancelled. So a test of the new feature by itself is not enough. This finds what is missing. When you write the change,
add what is missing. When you review it, report it.

## 1. List what the change adds, changes and removes

From the diff against `main`, not from its description: effects and their operations, functions of the prelude, syntax, options of the command line,
ways to wait, ways to end something, and state that the runtime keeps. For each, note whether it can **wait**, whether it can **end** or cancel
something else, and whether it is likely in a **`finally` block**.

## 2. Look for each in the suites

| Suite | What it does | What a feature needs there |
| --- | --- | --- |
| `CancellationTest` | Every end of every wait with every cleanup, in deterministic runs and live | An entry in `waits` if it can wait, in `ends` if it can cut something off, in `cleanups` if it takes time. Often in more than one |
| `EndingHandlersTest` | Random programs whose handlers end while fibers need them, also around a run | A case in `part` if fibers can do it, in `clauses` if clauses can |
| `ContinuationsTest` | Random programs against a model of `docs/semantics.md`: `resume`, giving up, errors, limits and `finally` blocks | A new rule about what ends or goes on belongs into its `Model`, and what programs can do into `Programs` |
| `RandomHandlersTest` | Random programs whose result is known | The same, if it has a known result |
| `FilesTest` | Random operations on the disk and in memory give the same | Every operation of `Files`, and each way it can fail |
| `CheckerTest` | What does not compile, and the message | Each new error, and a program that is right and looks almost like it |
| `CodecTest` | What is sent between nodes | Each new type of value |
| `FormatTest` | `korvai fmt` | New syntax |
| `NativeTests.kt` | The list of classes that run in the native binary | Each new test class |

`everything that can wait is in here` in `CancellationTest` fails if the prelude has something that is in none of its maps. That only shows that a
name is there. Look yourself whether:

- a reason in `elsewhere` is true, and the test that it names cancels the thing and looks at its `finally` blocks. "Hard to test" is no reason
- a new way to wait that has no name of its own is there, such as a new option of something old, or a new kind of handler clause
- several fibers do it at once, and one of them ends the others
- it is tried with nothing, one and very many, twice, and inside itself
- what it does when it fails is tested, not only that it works
- a test gets to the case that it is about. A handler whose clause only computes is called directly, for example, and no other fiber ever has to ask for
  it. For that the clause has to change a `var` or wait

## 3. What was removed or renamed

Its cases go too, and so do its reasons in `elsewhere`. But a case that showed something else as well stays, with another way to get there. A test
that was changed so that it expects less, such as a longer limit or fewer seeds, needs a reason that says why the old one was wrong.

## 4. Do the tests see it?

Only when you may run code: break the new code in one place, such as leaving out a wake or a check, and run the suite. If it still passes, it does
not test that. Then put the code back. Run all four variants, as they differ in where fibers pause:

```bash
./gradlew --continue test --tests '*CancellationTest*' interpreterTest --tests '*CancellationTest*' pausesTest --tests '*CancellationTest*' pausesInterpreterTest --tests '*CancellationTest*'
```

After a change to the runtime, let the random programs run for longer, with seeds that nobody has tried:

```bash
./gradlew test -Pfirst=100000 -Pseconds=60 --tests '*EndingHandlersTest*'
```

What only a race between threads shows, random programs may come to once in half a million. Then set up that very moment in `RuntimeTest`, whose tests
see the inside of the runtime.

A new random test takes its seeds from `seeds(n)`, has `@Tag(RANDOM)`, and says `seed n` when it fails. Then the nightly run has it too.

A seed that fails is a bug until you know why it is not. Do not change the generator so that it avoids the case, unless the program is wrong by the
rules in [`docs/semantics.md`](../../../docs/semantics.md), and then say which.

## 5. Report

One line for each thing from step 1: where it is tested, or which scenario is missing and what could go wrong there. If something is not tested on
purpose, say so and why. Do not write that all is covered without that list.

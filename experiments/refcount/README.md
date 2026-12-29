# Could korvai do without a garbage collector?

An experiment, not part of the build. `src/main.rs` is written by hand in the way a compiler from korvai to native code could
translate `bench.krv` if it counted references: one uniform type for all values, functions that own their arguments, and cells
that are used again when nobody else has them (as in Koka's Perceus). `Bench.java` is the same with plain records, which tells
what the JVM costs from what korvai's own code costs.

```bash
./gradlew installDist && python3 experiments/refcount/compare.py
```

- `tree`: 200,000 inserts into a binary tree of which only the last version is kept
- `versions`: 20,000 inserts, keeping every version, so that nothing can be used again
- `lists`: builds, maps and filters a list of 100,000 numbers, 20 times
- `closures`: composes 100 functions and calls the result, 20,000 times

One run on a container with 4 cores, JDK 25.0.5. Others differed by up to 30%, and one, on a busier machine, by up to 100% for Rust:

| Median of the last 6 of 10 rounds, ms | tree | versions | lists | closures | CPU s | peak MB |
| --- | --- | --- | --- | --- | --- | --- |
| korvai, G1 | 126 | 7 | 37 | 28 | 3.0 | 552 |
| korvai, serial GC | 138 | 8 | 42 | 29 | 3.0 | 136 |
| korvai, G1, 64 MB heap | 134 | 8 | 46 | 24 | 3.2 | 121 |
| Java, G1 | 174 | 9 | 60 | 18 | 3.6 | 794 |
| Rust, counting only | 259 | 23 | 75 | 22 | 3.8 | 30 |
| Rust, reuse | 101 | 20 | 47 | 17 | 2.0 | 30 |
| Rust, reuse, atomic | 141 | 34 | 116 | 37 | 3.2 | 30 |
| Rust, reuse, glibc malloc | 204 | 95 | 405 | 71 | 8.3 | 34 |

Rust uses mimalloc, except in the last row.

Pauses of korvai with G1: 18, together 73 ms, the longest 8 ms. Counting has pauses too: freeing a tree of 1,000,000 at once takes 81 ms.

## Before each constructor had a class

The first version of this experiment found korvai 1.4 to 1.9 times slower than plain Java. All data was one class then, with a
reference to an array of boxed fields. This is what that measured:

| | tree | versions | lists | closures | CPU s | peak MB |
| --- | --- | --- | --- | --- | --- | --- |
| korvai, G1 | 302 | 15 | 73 | 26 | 6.0 | 1374 |
| korvai, serial GC | 506 | 20 | 124 | 26 | 7.3 | 447 |
| korvai, G1, 64 MB heap | 522 | 86 | 1617 | 51 | 43.5 | 126 |

Now it is faster than `Bench.java` where data holds numbers, as that boxes them, and a field that is an `Int` does not.

## What it does not show

- The Rust code is the best that such a compiler could do, not what a first version would.
- There are no handlers, actors or deep recursion in it, and no cycles, which counting cannot free.
- Freeing a long list or deep closure recurses. The program has a stack of 256 MB for that; a real runtime needs a loop.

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

The second of two runs on a container with 4 cores, JDK 25.0.5. The two differed by up to 10%, `lists` by up to 30%:

| Median of the last 6 of 10 rounds, ms | tree | versions | lists | closures | CPU s | peak MB |
| --- | --- | --- | --- | --- | --- | --- |
| korvai, G1 | 302 | 15 | 73 | 26 | 6.0 | 1374 |
| korvai, serial GC | 506 | 20 | 124 | 26 | 7.3 | 447 |
| korvai, G1, 64 MB heap | 522 | 86 | 1617 | 51 | 43.5 | 126 |
| Java, G1 | 169 | 8 | 53 | 16 | 3.2 | 624 |
| Rust, counting only | 227 | 22 | 71 | 21 | 3.6 | 30 |
| Rust, reuse | 106 | 21 | 54 | 22 | 2.1 | 30 |
| Rust, reuse, atomic | 159 | 36 | 124 | 38 | 3.5 | 30 |
| Rust, reuse, glibc malloc | 188 | 86 | 406 | 65 | 7.8 | 34 |

Rust uses mimalloc, except in the last row.

Pauses of korvai with G1: 21, together 341 ms, the longest 45 ms. Counting has pauses too: freeing a tree of 1,000,000 at once takes 76 ms.

## What it does not show

- The Rust code is the best that such a compiler could do, not what a first version would.
- There are no handlers, actors or deep recursion in it, and no cycles, which counting cannot free.
- Freeing a long list or deep closure recurses. The program has a stack of 256 MB for that; a real runtime needs a loop.

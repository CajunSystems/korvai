# Standard library

Everything here is visible in every file, without an import. These are the signatures; the source, much of it written in Weft, is [`prelude.weft`](https://github.com/CajunSystems/weft/blob/main/src/main/resources/weft/prelude.weft).

How to read them:

- `fun List.map[A, B, e](xs: List[A], ...)` is called as a method: `xs.map { x -> ... }`.
- `/ e` means that the function performs whatever the function it was given performs.
- `main`, `test` and `property` have handlers for the built-in effects. Only `main` has one for `Cluster`, and needs `--node` for it. `Network` exists only in a simulated cluster.

{{library}}

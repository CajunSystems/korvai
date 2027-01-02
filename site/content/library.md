# Standard library

Everything here is visible in every file, without an import. These are the signatures; the source, much of it written in Korvai, is [`prelude.krv`](https://github.com/CajunSystems/korvai/blob/main/src/main/resources/korvai/prelude.krv).

How to read them:

- `fun List.map[A, B, e](xs: List[A], ...)` is called as a method: `xs.map { x -> ... }`.
- `/ e` means that the function performs whatever the function it was given performs.
- `main`, `test` and `property` have handlers for the built-in effects. A test has none for `HttpServer`, `Files`, `Sync`, `Http`, `Env` and `Shutdown`, and says which files, servers and arguments it means: `withFilesInMemory` or `withFilesOnDisk`, `withHttpAnswers` or `withHttpOnNetwork`, and `withEnv`. Only `main` has one for `Cluster`, and needs `--node` for it. `Network` exists only in a simulated cluster, and `SimulatedDisk` only in `forAllPowerCuts`.

{{library}}

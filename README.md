# Weft

A statically typed, effect-native language for the JVM, in which concurrency, actors and supervision are
ordinary effects with swappable handlers.

**Status: phase 1 of the draft spec, a tree-walking interpreter.** Types and effect rows are parsed but not
checked yet, so type errors show up at run time.

```bash
./gradlew installDist
```

```bash
build/install/weft/bin/weft run examples/counter.weft
```

`weft test <file>` runs a file's `test` blocks and `weft check <file>` reports syntax and name errors.
Needs JDK 21 or later (the bytecode compiler in phase 4 will need 25).

| Path | What it is |
| --- | --- |
| `examples/` | The supervised counter, chat room and state handler from the spec |
| `src/main/resources/weft/prelude.weft` | The standard library, including supervision, written in Weft |
| `src/main/kotlin/weft/` | Lexer, parser, name resolver, interpreter and runtime |
| [`docs/spec-review.md`](docs/spec-review.md) | Problems found in the draft spec, and what the interpreter does about each |
| [`docs/cluster.md`](docs/cluster.md) | Proposal: clustering as easy as on the BEAM |

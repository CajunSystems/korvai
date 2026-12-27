# Weft

A statically typed, effect-native language for the JVM, in which concurrency, actors and supervision are
ordinary effects with swappable handlers.

**Status: phases 1 and 2 of the draft spec.** Programs are type- and effect-checked, then run by a tree-walking
interpreter. The deterministic test runtime (phase 3) and the bytecode compiler (phase 4) are still to come.

```
fun query(id: Int): Int / {Fail[String]} = if id < 0 { fail("bad id") } else { id }

fun load(id: Int): Int / {Clock} = query(id)
// error: query performs Fail[String], but 'load' allows only {Clock}
```

```bash
./gradlew installDist
```

```bash
build/install/weft/bin/weft run examples/counter.weft
```

`weft test <file>` runs a file's `test` blocks. `weft check <file>` only checks, and with `--json` prints the errors
for tools. `import geo.shapes.{Shape, area}` takes `pub` names from `geo/shapes.weft`, next to the file being run.
Needs JDK 21 or later (the bytecode compiler in phase 4 will need 25).

| Path | What it is |
| --- | --- |
| `examples/` | The supervised counter, chat room and state handler from the spec |
| `src/main/resources/weft/prelude.weft` | The standard library, including supervision, written in Weft |
| `src/main/kotlin/weft/` | Lexer, parser, name resolver, checker, interpreter and runtime |
| [`docs/spec-review.md`](docs/spec-review.md) | Problems found in the draft spec, and what the interpreter does about each |
| [`docs/cluster.md`](docs/cluster.md) | Proposal: clustering as easy as on the BEAM |

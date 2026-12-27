# The compiler

Every module becomes one class, written with the JDK's ClassFile API. `weft run` and `weft test` compile in memory;
`weft build` puts the same classes in a jar with the runtime. The compiler has no optimiser of its own. It aims for
code that the JIT handles well.

| Weft | JVM |
| --- | --- |
| Zero | There is one: a `Double` that the JVM makes `-0.0` becomes `0.0`, so `==`, `<=`, patterns and maps agree |
| Top-level function | A static method, called directly |
| `Int`, `Double`, `Boolean` | `long`, `double`, `boolean` in parameters, results and locals; boxed in data, collections and lambdas |
| Lambda | A static method that takes its captures, made into an object by `LambdaMetafactory` |
| `var` captured by a lambda | A `Cell`; other variables are plain locals |
| Tail call of itself | A loop |
| Tail call of a function value, or in a cycle of functions | Returns the call to its caller, which makes it. No stack, but an allocation |
| `match` | Tests in order |

## Handlers

| The clause | How it runs |
| --- | --- |
| Always ends in `resume(...)` | A direct call from where the operation was performed |
| The same, but assigns a captured `var` | One at a time: a direct call if it cannot block and its own thread performed it, otherwise on the handler's thread |
| Anything else | The body is a JDK `Continuation` that the operation suspends |
| ... and goes on after `resume` returns | The clause is a continuation too, so resuming takes no stack |
| ... and `resume` escapes the clause | The body gets a virtual thread, because a continuation cannot change threads |

`Continuation` is internal to the JDK and needs `--add-exports java.base/jdk.internal.vm=ALL-UNNAMED`. The `weft` script
and the jars pass it. Without it everything still works, with a virtual thread per handled computation: much slower, and
a clause that goes on after `resume` then uses stack for every operation.

## Two engines

`--interpret` runs the tree-walking interpreter instead. Both use the same runtime, so a seed gives the same schedule on
either. `./gradlew check` runs every test on both.

Milliseconds for a warm run on the development container, one sample each, so only the rough ratios mean anything:

| | Compiled | Interpreted |
| --- | --- | --- |
| `fib(27)` | 1 | 97 |
| Loop of 1M self tail calls | 1 | 221 |
| 20,000 inserts into a binary tree | 18 | 137 |
| 200,000 operations on a state handler | 4 | 33 |
| 50,000 operations whose clause goes on after `resume` | 82 | 113 |
| 50,000 actor round trips | 380 | 374 |

## Limits

- **Size.** The JVM takes 64 KB of code for a function and some 65,000 constants for a module. List literals and strings
  are split up as needed; for anything else that is too large there is an error, from `weft check` as well.
- **A full stack** is a panic that ends the actor or program, never the JVM. How deep a program can go depends on what
  the JIT has compiled. The `weft` script asks for 16 MB; a jar gets the JVM's default unless it is run with `-Xss16m`.
- **Blocking deep in a recursion** can overflow with about half of the stack free, because suspending a virtual thread
  takes stack for each of its frames.
- **In a deterministic run** that same failure ends the whole run, not only the fiber: by then the next one is running.
- A jar holds the whole compiler as well, about 2.7 MB in all.

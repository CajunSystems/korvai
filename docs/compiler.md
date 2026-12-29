# The compiler

Every module becomes a class, and so does each constructor of its types, written with the JDK's ClassFile API. `korvai run` and `korvai test` compile in memory;
`korvai build` puts the same classes in a jar with the runtime. The compiler has no optimiser of its own. It aims for
code that the JIT handles well.

| Korvai | JVM |
| --- | --- |
| Zero | There is one: a `Double` that the JVM makes `-0.0` becomes `0.0`, so `==`, `<=`, patterns and maps agree |
| Top-level function | A static method, called directly |
| `Int`, `Double`, `Boolean` | `long`, `double`, `boolean` in parameters, results, locals and fields of that type; boxed in tuples, collections, lambdas and fields of a type parameter |
| Constructor | A final class with a field for each parameter; one object if it has none. The interpreter has an array instead |
| Lambda | A static method that takes its captures, made into an object by `LambdaMetafactory` |
| `var` captured by a lambda | A `Cell`; other variables are plain locals |
| Tail call of itself | A loop |
| Tail call of a function value, or in a cycle of functions | Returns the call to its caller, which makes it. No stack, but an allocation |
| `match` | Tests in order, with `instanceof` for constructors |

## Handlers

| The clause | How it runs |
| --- | --- |
| Always ends in `resume(...)` | A direct call from where the operation was performed |
| The same, but assigns a captured `var`, or calls a function that may use one | One at a time: a direct call if it cannot block and its own thread performed it, otherwise on the handler's thread |
| Anything else | The body is a JDK `Continuation` that the operation suspends |
| ... and goes on after `resume` returns | The clause is a continuation too, so resuming takes no stack |
| ... and `resume` escapes the clause | The body gets a virtual thread, because a continuation cannot change threads |

`Continuation` is internal to the JDK and needs `--add-exports java.base/jdk.internal.vm=ALL-UNNAMED`. The `korvai` script
and the jars pass it. Without it everything still works, with a virtual thread per handled computation: much slower, and
a clause that goes on after `resume` then keeps its frames until the body is over. They would fill the stack, so every 64th
such `resume` yields: that moves the frames of a virtual thread to the heap, unless native code called it.

## Who can use a `var`

Fibers and actors never share a `var`, so using one needs no lock. The checker follows functions through the whole
program, as only they can carry a `var` elsewhere (`Sharing.kt`): through parameters, results, data, `val`s and handlers.
One that uses a `var` cannot reach the body of `fork` or `spawn`, by whatever way. The same knowledge decides which
clauses take turns, in the table above.

What a call gives is told by its types. In `map(f: (A) -> B): List[B]` a `B` can only come from what `f` returns, so a
lambda that counts in a `var` does no harm if the functions that it returns don't. Where the result is a function by its
declaration, it can hold those parameters that get there in the body.

It does not tell the parts of a value apart, so one function that uses a `var` counts for the whole tuple or record. And
inside a generic function, what a parameter returns counts as that parameter. So it rejects a few programs that would be fine.

## Who can use a handler

A fiber or actor belongs to the nearest group around its start: a `scope`, the body of an actor, or a runtime. It may not
use a handler inside that group, which could return first (`Lifetimes.kt`). What it uses is the row of its body, which the
checker has inferred, so this only has to know where things are started: for each function, what it starts for its caller's
group, and inside which handlers and groups it calls its parameters. A lambda counts for the place where it stands, or
where a name for it is used. A function out of a `var`, a data structure, a call or an `if` is not followed. The
runtime checks too, so that is a panic.

This looks at places and not at time. So it rejects a program that joins its fiber or stops its actor before the
handler returns, until a `scope` says so.

## Two engines

`--interpret` runs the tree-walking interpreter instead. Both use the same runtime, so a seed gives the same schedule on
either. `./gradlew check` runs every test on both.

The compiler can also make code for the runtime that is to replace this one, which only tests use so far:
see [what step 2 did](https://github.com/CajunSystems/korvai/blob/main/docs/runtime-rewrite.md#14-what-step-2-did),
[step 3](https://github.com/CajunSystems/korvai/blob/main/docs/runtime-rewrite.md#15-what-step-3-did) for handlers,
[step 6](https://github.com/CajunSystems/korvai/blob/main/docs/runtime-rewrite.md#18-what-step-6-did) for its interpreter, and
[step 8](https://github.com/CajunSystems/korvai/blob/main/docs/runtime-rewrite.md#20-what-step-8-did) for clusters.

Milliseconds for a warm run on the development container, one sample each, so only the rough ratios mean anything:

| | Compiled | Interpreted |
| --- | --- | --- |
| `fib(27)` | 1 | 97 |
| Loop of 1M self tail calls | 1 | 221 |
| 20,000 inserts into a binary tree | 18 | 137 |
| 200,000 operations on a state handler | 4 | 33 |
| 50,000 operations whose clause goes on after `resume` | 82 | 113 |
| 50,000 `ask`s to an actor | 265 | 510 |

## Calling Java

`JavaBinder` reads the class file of the JDK that a declaration names, and picks the method (see [Java interop](java.md)). Nothing of
that class runs. For libraries it reads the jars that `--class-path` names. What it finds becomes a `JavaCall`: the class, the method with its type, and a plan of a few letters for how each value is
converted. Compiled code keeps that as a constant of text and calls it like the functions of the prelude that Kotlin
implements, and so does the interpreter. The first call looks the method up as a method handle.

`QuickJava` has the list of what can have the effect `Java`, for `JavaBinder` and for the runtime `korvai.rt`, which gives all other calls a thread.

The jar tells `native-image` about these classes and methods, so they work in native executables too. An object of Java is a `JavaV`
at run time, so that nothing mistakes a `String` or `List` that a program treats as opaque for one of Korvai's.

## What is in a jar

The program, the runtime and what those use of Kotlin's libraries, about 1.2 MB in all. `korvai build` starts from the
program's classes and the one that runs them, and follows every instruction to the classes that it refers to
(`Shrink.kt`). What it does not get to stays out: the compiler, the interpreter and most of the libraries. Kotlin keeps
hundreds of static functions for arrays, lists and strings in a few large classes, so of the libraries' classes the
static functions that nothing calls go too. Java libraries stay out of this: they go next to the jar as they are, see
[Java interop](java.md#running-and-building).

Whatever the runtime looks up by name has to be found in the same way: as a class that a string constant names, or as
one of the classes that `buildJar` starts from. `ShrinkTest` checks that everything a jar refers to is in it.

## Native executables

`korvai build --native` gives the program's jar to GraalVM's `native-image`. The classes are the same, so everything
works the same: continuations, clusters with TLS, deterministic runs. The jar says itself what `native-image` has to
know, so `native-image -jar app.jar` works too. A build takes a minute or so, and an executable only runs on the system and
kind of processor that it was built on.

One measurement on the development container (4 cores, GraalVM Community 25.0.2), the second of two rounds in one process:

| | Native | Jar |
| --- | --- | --- |
| Start, print a line and end | 5 ms, 20 MB | 168 ms, 68 MB |
| `korvai check examples/counter.krv` | 9 ms, 25 MB | 318 ms, 78 MB |
| `fib(38)` | 190 ms | 120 ms |
| 2M operations on a state handler | 90 ms | 40 ms |
| 200,000 operations whose clause goes on after `resume` | 1,500 ms | 530 ms |
| 100,000 `ask`s to an actor | not measured since they became faster (3,000 ms before) | 600 ms (2,300 ms before) |

So: native for commands, small containers and nodes that come and go, a jar for work that keeps the processor busy.
Under load native needed no less memory than the jar did.

A native `korvai` cannot load the classes that it compiles, so its `run` and `test` use the interpreter. `check` and
`build` are the same, and a jar that it builds is the same to the byte. `./gradlew nativeTest` runs the tests inside
an executable.

## Limits

- **Size.** The JVM takes 64 KB of code for a function and some 65,000 constants for a module. List literals and strings
  are split up as needed; for anything else that is too large there is an error, from `korvai check` as well.
- **Captured variables** get to a lambda as parameters of a JVM method, which has room for 255. Beyond that they are in an array.
- **A full stack** is a panic that ends the actor or program, never the JVM. How deep a program can go depends on what
  the JIT has compiled. The `korvai` script asks for 16 MB; a jar gets the JVM's default unless it is run with `-Xss16m`.
- **Blocking deep in a recursion** can overflow with about half of the stack free, because suspending a virtual thread
  takes stack for each of its frames.
- **In a deterministic run** that same failure ends the whole run, not only the fiber: by then the next one is running.

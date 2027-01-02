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
| The same, but assigns a captured `var`, or calls a function that may use one | One at a time: a direct call from the fiber that the handler belongs to, and that fiber does it for all others |
| Anything else | The body saves its locals in frames on the heap, up to the handler. Those frames are what `resume` is |

A call that nobody has to wait for leaves nothing on the heap. How a function pauses:

- **Its row says whether it can,** or it is part of a recursion, or calls a function value. Then it gets a second method, which goes on after a pause, and a class for its frame: the locals that are still needed, and where it was.
- **Whoever has to wait returns.** Each caller sees that, saves its own frame and returns too, until the fiber has left the thread. The frames are resumed one by one, the innermost first.
- **More than 2,048 calls inside each other** move to the heap in the same way, whatever effects they have, so a recursion does not need a deep stack. A function that
  can come back to itself, also through others or through a function value, counts its calls for that. That costs a few nanoseconds at most for each.

No thread belongs to a fiber, an actor or a handler, and nothing of this is internal to the JDK.
[The design](https://github.com/CajunSystems/korvai/blob/main/docs/runtime-rewrite.md) says more.

## Who can use a `var`

Fibers and actors never share a `var`, so using one needs no lock. The checker follows functions through the whole
program, as only they can carry a `var` elsewhere (`Sharing.kt`): through parameters, results, data, `val`s and handlers.
One that uses a `var` cannot reach the body of `fork` or `spawn`, by whatever way. The same knowledge decides which
clauses take turns, in the table above, and which handlers take turns with each other: those that change the same `var`.
This is not seen where a function reaches a clause through the parameter of a lambda.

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

Milliseconds for a warm run on the development container, one sample each, so only the rough ratios mean anything:

| | Compiled | Interpreted |
| --- | --- | --- |
| `fib(27)` | 1 | 121 |
| Loop of 1M self tail calls | 0.4 | 193 |
| 20,000 inserts into a binary tree | 13 | 190 |
| 200,000 operations on a state handler | 3 | 54 |
| 50,000 operations whose clause goes on after `resume` | 5 | 26 |
| 50,000 `ask`s to an actor | 18 | 99 |

## Calling Java

`JavaBinder` reads the class file of the JDK that a declaration names, and picks the method (see [Java interop](java.md)). Nothing of
that class runs. For libraries it reads the jars that `--class-path` names. What it finds becomes a `JavaCall`: the class, the method with its type, and a plan of a few letters for how each value is
converted. Compiled code keeps that as a constant of text and calls it like the functions of the prelude that Kotlin
implements, and so does the interpreter. The first call looks the method up as a method handle.

`QuickJava` has the list of what can have the effect `Java`, for `JavaBinder` and for the runtime, which does not let all other calls hold up a fiber.

The jar tells `native-image` about these classes and methods, so they work in native executables too. An object of Java is a `JavaV`
at run time, so that nothing mistakes a `String` or `List` that a program treats as opaque for one of Korvai's.

## What is in a jar

The program, the runtime and what those use of Kotlin's libraries, about 1.5 MB in all. `korvai build` starts from the
program's classes and the one that runs them, and follows every instruction to the classes that it refers to
(`Shrink.kt`). What it does not get to stays out: the compiler, the interpreter and most of the libraries. Kotlin keeps
hundreds of static functions for arrays, lists and strings in a few large classes, so of the libraries' classes the
static functions that nothing calls go too. Java libraries stay out of this: they go next to the jar as they are, see
[Java interop](java.md#running-and-building).

Whatever the runtime looks up by name has to be found in the same way: as a class that a string constant names, or as
one of the classes that `buildJar` starts from. `ShrinkTest` checks that everything a jar refers to is in it.

## Native executables

`korvai build --native` gives the program's jar to GraalVM's `native-image`. The classes are the same, so everything
works the same: handlers, clusters with TLS, deterministic runs. The jar says itself what `native-image` has to
know, so `native-image -jar app.jar` works too. A build takes a minute or so, and an executable only runs on the system and
kind of processor that it was built on.

One measurement on the development container (4 cores, GraalVM Community 25.0.5), the second of two rounds in one process:

| | Native | Jar |
| --- | --- | --- |
| Start, print a line and end | 7 ms, 14 MB | 218 ms, 64 MB |
| `korvai check examples/counter.krv` | 17 ms, 22 MB | 562 ms, 99 MB |
| `fib(38)` | 193 ms | 146 ms |
| 2M operations on a state handler | 42 ms | 22 ms |
| 200,000 operations whose clause goes on after `resume` | 19 ms | 32 ms |
| 100,000 `ask`s to an actor | 29 ms | 26 ms |

So native is close to the jar for handlers and actors, and behind it for plain computing. It starts at once, which suits commands, small containers
and nodes that come and go.

A native `korvai` cannot load the classes that it compiles, so its `run` and `test` use the interpreter. `check` and
`build` are the same, and a jar that it builds is the same to the byte. For programs that call Java it needs a JDK to
look up the classes in, and it cannot run those calls: see [Java interop](java.md#running-and-building). `./gradlew nativeTest` runs the tests inside
an executable.

## Limits

- **Size.** The JVM takes 64 KB of code for a function and some 65,000 constants for a module. List literals and strings
  are split up as needed; for anything else that is too large there is an error, from `korvai check` as well.
- **Captured variables** get to a lambda as parameters of a JVM method, which has room for 255. Beyond that they are in an array.
- **A recursion can be about a million calls deep**, on every run. Beyond that it most likely has no end, and is a panic, `stack overflow`, that ends
  the actor or program, never the JVM. Calls that go through `map` and others of the runtime's functions count more than once.
- **Values can be nested as deeply.** `==`, `toString` and a map with such keys take no stack for it.

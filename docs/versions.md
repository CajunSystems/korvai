# Versions

What can break with a new Korvai, and what cannot. What is here holds from the first release on, which is 0.5.0.

| | It can | It cannot |
| --- | --- | --- |
| **0.5.0 to 0.5.1** | fix mistakes and add things | break a program |
| **0.5 to 0.6** | break programs, each time listed [below](#changes) | |
| **1.0 to 1.1** | fix mistakes and add things | break a program |
| **1 to 2** | break programs, each time listed below | |

## What this is about

A program that compiles and works still does so, with the same result. That goes for:

- the language, and everything in the [standard library](https://cajunsystems.github.io/korvai/library/)
- the commands, their options and exit codes, and the fields of `korvai check --json`
- `korvai.toml`
- the classes that `korvai build --library` makes, for the Java programs that call them

It does not go for:

- **Programs that were wrong.** If Korvai took one that breaks a rule of the language, a fix may reject it, also in 0.5.1. So may one for a security problem. Both are listed below.
- **Programs that only worked by a mistake that loses data.** If Korvai lost changes to a `var` without a word, a fix may make a program wait where it did not before, also in 0.5.1, and one that waits for itself then hangs. Such a fix is listed below, with what to write instead.
- **The texts of errors,** which are for people. A program should match an error by its type.
- **What a seed does.** The same seed may take another path in another version. Keep the case that failed as a test, and not only its seed.
- **The classes inside a jar** that is not for Java, the package `korvai.rt`, and how fast something is.
- **Nodes with different versions.** All nodes of a cluster need the same Korvai. Stop all of them to change it.

## When something breaks

- **The list below** has the old and the new way for each change. What still compiles but does something else comes first, as nothing else tells you.
- **The compiler** knows the old way where that is possible, and its `fix` is the new one.
- **Nothing is half gone.** Before 1.0 the old way goes when the new one comes, so there is one way to do a thing. After 1.0 the old one stays until the next first number, and says what to write in its place.

## What a project says

```toml
[project]
name = "orders"
korvai = "0.5"
```

This is the version that it is written for. `korvai new` writes it, and it is for libraries too.

- **An older Korvai** does not take the project, and says which one it needs.
- **A newer one** does. If there are errors then, and programs could break in between, it says so and where the list is:

```text
korvai: the library csv is written for Korvai 0.5; this is 0.6, and https://cajunsystems.github.io/korvai/versions/ has what changed
```

Once all is well with the new one, write its number there.

## The JDK

**JDK 25, from 25.0.3 on.** One before that [can hang](https://bugs.openjdk.org/browse/JDK-8369227), so programs do not start on it. This is for Korvai itself and for the jars that it builds.

- **The oldest one is always a long-term version.** It changes only in a release that may break programs.
- **Newer ones work too.** Every night all tests run on the newest. If one of them has a problem, that is a mistake in Korvai, and not yours.
- **A native executable** needs no JDK. To build one takes GraalVM for JDK 25.0.3 or later.

`korvai --version` prints both versions. One that was built from source says so, as it can be anything after the last release.

## Changes

### 0.6.2

**What is new:**

- **`/ _` for the row of a private function:** it has effects, and the compiler finds out which. No row still means pure, and a `pub` function still writes its row.

  ```korvai
  fun draft(order: String): String / _ = {
    println("a draft for ${order}")
    if order == "" { fail("no order") } else { "Dear customer, your ${order} is ready." }
  }

  // The same as draft(order: String): String / {Console, Fail[String]}
  fun main() = println(recover({ draft("tea") }) { e -> e })
  ```

- **The `fix` for a missing effect** offers it in private functions, and a `pub` function with `/ _` gets its whole row, to paste.
- **`korvai check --warn`** lists a function with `/ _` that is pure.

### 0.6.1

For programs that must not lose what they have written: files survive a power cut, and a test can cut the power at each step. And rare mistakes in `timeout`, `finally` and handlers are gone.

To update, run the line that [installed it](https://cajunsystems.github.io/korvai/start/) again. `korvai = "0.6"` in `korvai.toml` stays as it is. All nodes of a cluster need the same version, so stop them all to change it.

**What can stop working:** a program with two handlers around each other that change the same `var`, if a clause of the inner one waits for a fiber that needs the outer one. It hangs now. Before, it could lose changes to the `var`. It always hung with the two handlers the other way round. `Runtime.deterministic(1).run { ... }` around such a program says `deadlock`, and where. Wait for the fiber in the body, and not in the clause:

```korvai
effect Bank { take(): Int }
effect Audit { note(paid: Int): Int }

fun main() = {
  var steps = 0
  val paid = handle {
    handle {
      // Before: scope { note(fork { take() }) }, and the clause of note called join
      scope { note(join(fork { take() })) }
    } with Audit { note(paid) -> { steps = steps + 1; resume(paid) } }
  } with Bank { take() -> { steps = steps + 1; resume(7) } }
  println("${paid} ${steps}")
}
```

**What is new:**

- **[Jars from several repositories](https://cajunsystems.github.io/korvai/cli/#jars-from-maven):** `KORVAI_MAVEN` can have more than one address, such as those of Maven Central and JitPack.
- **[Files that survive a power cut](https://cajunsystems.github.io/korvai/tour/#files):** `syncFile(path)` waits until a file is on the disk, and its name too. `replaceText(path, text)` gives a file another content so that the old or the new one is there, whenever the power goes. Both have an effect of their own, `Sync`, so a handler of `Files` needs no change.
- **[Tests that cut the power](https://cajunsystems.github.io/korvai/testing/#cut-the-power):** `forAllPowerCuts { disk -> ... }` stops a program before and after each change that it makes to the disk, and starts it again with what can be left of the files.
- **[`korvai show`](https://cajunsystems.github.io/korvai/cli/#looking-up-a-name)** prints what has a name, such as `korvai show appendText` or a module of a library: the signature and its comment.
- **[`korvai check --warn`](https://cajunsystems.github.io/korvai/cli/#errors-that-nobody-sees)** lists where a program drops any error unseen, as `recover({ ... }) { _ -> None }` does. That is no error, and the exit code stays 0.

**What is fixed:**

- `{ (a: Int, b: Int) -> ... }` said that `Int is no type for an error`, and nothing of what to write. Now there is a `fix`: without the parentheses for two parameters, and without the types for a tuple.
- Several rare mistakes when a body is cut off and its cleanup takes time, which our [random programs](https://github.com/CajunSystems/korvai/blob/main/docs/semantics.md#race-and-timeout) found:
  - A `timeout` gave `None` if its time was up only while a part further in cleaned up, and a `recover` in between had a result.
  - A `timeout` gave a result and not `None` if it had cut off a clause, and the cleanup of the body ended another handler.
  - An error in a `finally` block counted instead of the first one, if the same handler had given up before and the block ran in another fiber.
  - The code after a `timeout` went on, although its body had ended for a reason further out.
- Two of one record with a rule and a type parameter, such as a `Page[Int]` and a `Page[String]`, cannot be in the same `Fail`. The error said to use `mapFail`, and now says what helps: a function with `Fail[Invalid[Any]]` in its row.
- Handlers around each other that change the same `var`, such as two parts of one `handle`, now take turns, as the clauses of one handler do. Before, a clause of the outer one could run in the middle of one of the inner one, and a change was lost.

### 0.6.0

For programs that run for long and on several machines: they end cleanly, say what they are doing, and a test can put a cluster through a storm. And JSON reaches types with constructors and generic functions.

To update, run the line that [installed it](https://cajunsystems.github.io/korvai/start/) again, and write `korvai = "0.6"` in `korvai.toml`. All nodes of a cluster need the same version, so stop them all to change it.

**What is new:**

- **[Storms](https://cajunsystems.github.io/korvai/cluster/#storms):** in a simulated cluster with `storm = 60.seconds`, links break, nodes crash, start again or freeze for a while, and clocks disagree, all by themselves. A failure says which of these it takes.
- **`restart`, `freeze` and `shiftClock`** do that to one node.
- **[A clean end](https://github.com/CajunSystems/korvai/blob/main/docs/semantics.md#when-the-program-is-asked-to-end):** a program that is asked to end, by Kubernetes or with Ctrl-C, runs its `finally` blocks. `waitForStop()` lets it finish its work before that, and `stop(node)` tries it in a simulated cluster.
- **[In Kubernetes](https://cajunsystems.github.io/korvai/cluster/#in-kubernetes):** the page has the whole description of the pods, and it is tested in a real cluster.
- **[Metrics](https://cajunsystems.github.io/korvai/tour/#metrics):** `count("shop.orders", 1)` counts what matters to you, and `metrics()` has that and how many actors, fibers and waiting messages there are, also as text for Prometheus. `korvai cluster status` shows which mailbox is filling up, and JDK Flight Recorder which actor failed.
- **[JSON in generic functions](https://cajunsystems.github.io/korvai/tour/#json-in-generic-functions):** `fun save[A: Json](key: String, x: A)` can use `x.toJson` and `parseJson[A]`, so a library for storage or HTTP needs no functions passed in for that. `httpPostJson`, `httpPutJson` and `jsonResponse` are such functions now, so a program can have its own like them.
- **[JSON for types with constructors](https://cajunsystems.github.io/korvai/tour/#json-for-types-with-constructors):** `Open` is `"Open"` and `Done(1)` is `{"type":"Done","at":1}`. If all constructors of a type have no fields, `toRecord` takes it too, such as from a cell of a table.
- **Other names in JSON and tables, with `as`:** `record User(id as "user-id": Int)` and `type Status = Open as "open" | Done(at: Int) as "done"`. So names of an API need no conversion by hand, and a field or constructor can be renamed without losing what is stored.
- **For the events of an API:** `type Event by "kind" = ...` says which field tells constructors apart, and `Other(json: Json) as _` takes those that are not known yet.
- **A function in braces in the head of `match` or `if`,** as in `match xs.find { x -> x > 1 } { ... }`, needs no parentheses around it. `korvai fmt` adds them.
- **An `import` of a name that the module does not have** is an error with a `fix`: for a constructor or an operation that is the type or effect to import, and otherwise a name that looks like it.

**What is fixed:**

- A supervisor went by the clock. When that was set back, a child with a `Backoff` stayed down for as much longer, and failures of long ago still counted.

**What breaks:**

- Ctrl-C and `SIGTERM` no longer end a program on the spot: it is cancelled, and has 10 seconds for its `finally` blocks. One that only computes, without `yield()`, takes that long. A second Ctrl-C ends it at once.
- `Network` has four more operations. A program with its own handler for it needs clauses for them, such as `stop(_) -> resume(())`, `restart(_) -> resume(())`, `freeze(_, _) -> resume(())` and `shiftClock(_, _) -> resume(())`. Simulated clusters need no change.
- `Supervision` has one more, `uptime`, for which the same holds: `uptime() -> resume(0.seconds)`.

### 0.5.0

The first release. Korvai is a language for concurrent and fault-tolerant programs on the JVM. What a function can do besides giving a result is in its type, and the caller decides what that means:

```korvai run
effect Stock { left(item: String): Int }

fun offer(item: String): String / {Stock} =
  if left(item) > 0 { "${item} is there" } else { "${item} is sold out" }

fun main() = println(handle offer("tea") with Stock { left(_) -> resume(3) })
```

**What is in it:**

- **[Effects and handlers](https://cajunsystems.github.io/korvai/tour/):** files, the clock, the network and effects of your own can be replaced by a handler, such as in a test.
- **[Typed errors](https://cajunsystems.github.io/korvai/errors/):** a function can fail in several ways, all of them in its type. Records can have rules, and say what is wrong with a value.
- **Concurrency without `async`:** fibers in scopes, `race`, `timeout`, and actors with supervision, on a scheduler of its own.
- **[Tests that repeat](https://cajunsystems.github.io/korvai/testing/):** a run depends only on its seed, so a race that one of them finds can be looked at again, also in a simulated cluster.
- **[The library](https://cajunsystems.github.io/korvai/library/):** files, JSON, dates, and an HTTP client and server.
- **[Java](https://cajunsystems.github.io/korvai/calling-java/):** programs call Java libraries, and Java programs call Korvai.
- **[Projects](https://cajunsystems.github.io/korvai/project/):** several files, libraries from git and jars from Maven, the same on every machine.
- **Small programs:** a jar, or a [native executable](https://cajunsystems.github.io/korvai/compiler/) that starts in milliseconds.

**To install it** on Linux or macOS:

```bash
curl -fsSL https://cajunsystems.github.io/korvai/install.sh | sh
```

With JDK 25.0.3 or later, this takes the Korvai for the JVM, and else the native one, which needs no Java. On Windows, unpack `korvai.zip`, which needs that JDK. [Get started](https://cajunsystems.github.io/korvai/start/) goes on from there.

**What to expect:**

- It is young. 0.5.1 will not break a program, and 0.6 may: [Versions](https://cajunsystems.github.io/korvai/versions/) says what that means.
- The native one runs programs on an interpreter, which is slower, and cannot run those that call Java. Everything else is the same.
- [Clusters](https://cajunsystems.github.io/korvai/cluster/) are tested in simulation and on one machine, and not yet in a real Kubernetes cluster.
- The HTTP server has no TLS, and needs a proxy in front of it for that.

The license is the [Apache License 2.0](https://github.com/CajunSystems/korvai/blob/main/LICENSE). What goes wrong, or is hard to understand, is welcome as an [issue](https://github.com/CajunSystems/korvai/issues).

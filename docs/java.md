# Java interop

**Partly built.** A program can call the classes of the JDK and of libraries, as described under *Declarations*, *Types*, *`null` and exceptions*, *The
effects `Java` and `Blocking`* and *Blocking and cancellation*. A native `korvai` that checks such programs, and Korvai from Java, are still a design, see
[the steps](#in-which-steps). "Measured" marks what was tried on JDK 25 while writing the design.

## In short

- A program **declares** the Java it calls, with Korvai types. `korvai check` compares that with the class file.
- Every such function has the effect `Blocking` in its row, or `Java` if it is known not to wait for anything. **Nothing can handle them**, so they cannot
  be hidden either.
- `null` and exceptions show in the declared type: `Option` and `Fail[JavaError]`. Where they do not, they are panics.
- A program puts Java behind an effect of its own. Tests handle that effect without Java.
- Java calling back into Korvai waits for a later version.

## What it looks like

```korvai
// http.krv
extern type HttpClient = "java.net.http.HttpClient"
extern type Request = "java.net.http.HttpRequest"
extern type Builder = "java.net.http.HttpRequest.Builder"
extern type Response = "java.net.http.HttpResponse"
extern type BodyHandler = "java.net.http.HttpResponse.BodyHandler"
extern type Uri = "java.net.URI"

extern "java.net.URI" {
  fun uri(s: String): Uri / {Java, Fail[JavaError]} = "create"
}
extern "java.net.http.HttpRequest" {
  fun newBuilder(uri: Uri): Builder / {Java}
}
extern "java.net.http.HttpRequest.Builder" {
  fun build(b: Builder): Request / {Java, Fail[JavaError]}
}
extern "java.net.http.HttpResponse.BodyHandlers" {
  fun ofString(): BodyHandler / {Java}
}
extern "java.net.http.HttpResponse" {
  fun statusCode(r: Response): Int / {Java}
  fun body(r: Response): String / {Java}
}
extern "java.net.http.HttpClient" {
  fun newHttpClient(): HttpClient / {Blocking}
  fun sendRequest(c: HttpClient, r: Request, h: BodyHandler): Response / {Blocking, Fail[JavaError]} = "send"
}

pub record Page(status: Int, text: String)
pub type Answer = Got(page: Page) | Broken(error: JavaError)
pub effect Http { get(url: String): Answer }

fun fetch(c: HttpClient, url: String): Page / {Java, Blocking, Fail[JavaError]} = {
  val r = c.sendRequest(newBuilder(uri(url)).build(), ofString())
  Page(r.statusCode(), r.body())
}

pub fun withHttp[A, e](body: () -> A / {Http, Java, Blocking | e}): A / {Java, Blocking | e} = {
  val client = newHttpClient()
  handle body() with Http {
    get(url) -> resume(recover({ Got(fetch(client, url)) }) { e -> Broken(e) })
  }
}
```

The rest of the program has `Http` in its rows. A test handles `Http` with pages of its own, and so can run under
`forAllSeeds`. `get` gives an `Answer` and does not fail, because a failure in a clause is one of the whole `handle`
expression, see [`semantics.md`](semantics.md#handlers).

## Declarations

`extern type T = "a.b.C"` names a Java class. Its values are opaque: they can be passed on and given to Java.

`extern "a.b.C" { ... }` declares functions of that class. The name is that of the Java method, or stands after `=`:

| Declared | Means |
| --- | --- |
| `fun f(x: A): B` | The static method `f`, or if there is none that fits, the method `f` of the first parameter |
| `... = "g"` | The same, but the Java name is `g` |
| `... = "new"` | A constructor |
| `fun utf8(): Charset = "UTF_8"` | Without parameters, and if no method fits: a static field |

If a static method and one of the first parameter both fit, that is an error that shows both.

**Which overload:** the one whose parameters fit the declared types. If several do, the one that is at least as wide as
each other one in every parameter: `long` before `int`, `double` before `float`, `String` before `CharSequence`.
A `List` goes to a `List`, `Collection` or `Iterable` before an array.
Measured on 23 classes for files, HTTP, sockets, JDBC, math and collections: of 1,089 public methods and constructors 45
need a callback. Of the others, 53 declarations fit more than one overload, and this rule settles all of them.

**Why declare, and not import whole classes?** Korvai has no subtypes, no overloads and no `null`, and Java's signatures do not
say what can be `null`. Somebody has to decide; here it is written down once, where a reader and `korvai check` find it.
The cost is typing. A `korvai bind <class>` that prints declarations to start from can come later.

## Types

| Korvai | Java | Notes |
| --- | --- | --- |
| `Int` | `long`, `int`, `short`, `byte` and their boxes | A number that does not fit the parameter is a panic |
| `Double` | `double`, `float` and their boxes | `-0.0` becomes `0.0`, as everywhere |
| `Boolean`, `Unit` | `boolean`, `void` | |
| `String` | `String`; `CharSequence` as a parameter | |
| `Duration` | `java.time.Duration` | |
| `Option[T]` | A reference that can be `null` | Not `java.util.Optional`, which is opaque |
| `List[T]`, `Map[K, V]` | `List`, `Collection`, `Iterable`, `Map`, arrays of objects | Results are copied, as Java may change them later |
| An `extern type` | That class, or one that it extends for a parameter | |

- **Varargs** are a last parameter of type `List[T]`, which can be left out.
- **A generic result** such as `T body()` can be declared as any of these types. The value is checked at the call.
- **A parameter of type `Object`**, or of a type parameter of Java, takes any of these: an `Int` as a `Long`.
- **Arrays of numbers** are opaque: `extern type Bytes = "byte[]"`.
- **Data types, tuples, functions and refs** cannot be passed.
- **`==`** on opaque values asks whether they are the same object, and `toString` prints the class that was declared. Java's own `equals` and
  `toString` can run anything, so they have to be declared like other methods.
- **Not sent to other nodes.** A message with an opaque value in it is a panic, as with functions today.

## `null` and exceptions

| | Declared | Not declared |
| --- | --- | --- |
| `null` | `Option[T]`: `None` | A panic that names the function |
| An exception | `Fail[JavaError]`: a failure | A panic with the exception and its stack trace |
| An `Error`, such as `OutOfMemoryError` | | Always a panic |

A method that declares checked exceptions needs `Fail[JavaError]`; without it `korvai check` reports an error. For others the author chooses.

```korvai
pub record JavaError(kinds: List[String], message: String)   // the exception's class, then the classes it extends
```

It is plain data, so it can be matched, and sent to other nodes. One `Fail` per row still holds:
[`mapFail`](https://cajunsystems.github.io/korvai/errors/) turns it into the program's own error.

## The effects `Java` and `Blocking`

A row says which kind of call it is:

| | For | How it runs on the [new runtime](https://github.com/CajunSystems/korvai/blob/main/docs/runtime-rewrite.md) |
| --- | --- | --- |
| `Java` | What never waits: for a file, the network, a lock or another thread | At once, on a thread that other fibers need too |
| `Blocking` | All else | On a thread of its own, while the fiber waits as it does for a message |

- **`korvai check` decides what can have `Java`**, by a list of the JDK's classes ([`QuickJava.kt`](https://github.com/CajunSystems/korvai/blob/main/src/main/kotlin/korvai/QuickJava.kt)): `Math`, `String`,
  `StringBuilder`, the number types, `java.math`, `java.time`, the collections, `Optional`, the atomics, regular expressions, `URI`, `Path`, `Base64`, `Charset`, and
  what makes an HTTP request or reads a response. Their static fields can have it too. Without the ones in there that do wait, such as `Path.toRealPath` and `UUID.randomUUID`.
- **For all others `Java` is an error**, also if the author knows better. A call that waits on every one of the few threads would stop the whole program.
- **`Blocking` is always allowed.** On the new runtime it costs a call about 40 µs if the program does nothing else, as threads have to be woken, and about 1 µs if many
  fibers do it.
- **An object can be of a class that extends one on the list**, and wait where that does not. This is looked at when the call is made, and it then runs like
  `Blocking`.
- **The old runtime, which programs use until the new one is complete,** has a thread for each fiber, so there both run as [below](#blocking-and-cancellation).

For both:

- **`main` and tests have it by default**, like `Console`, and entries can have it too. `korvai check --deny Java --deny Blocking` rules
  them out in all three, and `korvai why Blocking` shows the way to one.
- **They have no operations and cannot be handled.** A handler for an effect without operations would be empty, and would
  only hide that a function calls Java.
- **There is no way to mark a call as pure.** That would be a way around `--deny`. What pure code needs, such as `sqrt`,
  belongs in the prelude.
- **In a deterministic run they are a panic**, as `readLine` is. A clause of a handler *around* the run can call Java:
  it belongs to the outside.
- **Top-level `val`s cannot call Java.** Create a client in `main`, and hold it in a handler or an actor.

The roadmap said "not allowed in deterministic runs unless a handler replaces it". A handler for `Java` as a whole
would get names and untyped values, so the program's own effect is what gets replaced.

### Java objects and fibers

Fibers share no `var`, but they can share a Java object. Whether that is safe depends on its class: an `HttpClient`
is made for it, a `StringBuilder` is not. The checker cannot know. Keep the second kind inside one actor.

Deterministic runs stay sound: nothing can be done with an opaque value but to call Java, which is refused there.

## Blocking and cancellation

Fibers are virtual threads, so a Java call that blocks holds up only its own fiber. But a plain call is not enough. Measured
with a plain call that blocks for 400 ms:

| | Took |
| --- | --- |
| Two fibers that both block | 407 ms |
| The same call where the clause goes on after `resume` | 406 ms |
| Another fiber performs an operation whose clause goes on after `resume`, while the fiber that the handler was set up in blocks | **401 ms for that operation** |
| A scope that cancels the blocked fiber after 50 ms | **401 ms** |

The last two have to be short. So a Java call works like this on the old runtime. The first two hold for the new one too, and the others are what `Java` and `Blocking` decide there:

1. **Cancelling interrupts the thread.** The fiber then ends as cancelled, whatever the call returned or threw. Its interrupt flag
   does not reach later calls. A `finally` block is not interrupted, as everywhere.
2. **The scope waits for the call to return.** Otherwise it could go on in the background, against the rule that a
   scope leaves nothing behind. A call that ignores interrupts holds up its scope, like a loop without effects.
3. **Inside a handler that other fibers may need, a helper thread makes the call**, and the fiber waits as it does for a message, so it can serve them.
   Those are the handlers inside of which something was forked or spawned, and those around them. Measured: about 6 µs for each call.
   Everywhere else the call is direct, and takes about 0.5 µs.
4. **Calls that are over at once are always direct.** They cannot keep anyone waiting: the clocks of `System`, `Math`, `StrictMath`, and
   from `java.util.concurrent.atomic` `AtomicBoolean`, `AtomicInteger`, `AtomicLong`, `AtomicIntegerArray`, `AtomicLongArray`, `LongAdder` and `DoubleAdder`.
   An object of a class that extends one of these does not count. The list is short on purpose, as a call that blocks must not be on it.
   A fiber that makes such calls in a loop still serves its handlers in between.

What a cancelled call returned is lost, so if it opened something, nothing closes that. Java closes a `Socket` or `FileChannel` that a fiber
is interrupted in. Reading from `System.in` or a plain file does not notice interrupts.

`ThreadLocal`s do not carry over from one call to the next, since a fiber's calls can run on different threads.

## Running and building

**Built so far:** `run`, `test`, `check`, `why` and `build` with a `korvai` that runs on a JVM, for the JDK's classes and for libraries. The programs
can be built to native executables. A native `korvai` says that it cannot look at Java classes yet. A constant that a class gets from an
interface that is not public, such as `JarEntry.LOCSIG`, is a panic in a native executable.

- **Checking reads class files and runs nothing.** For the JDK's classes a native `korvai` uses `lib/ct.sym` of the JDK in `JAVA_HOME`,
  the file that `javac --release` uses. Measured: Java can read it as a zip file of class files, with types, generics and `throws`.
- **A native `korvai` cannot run such programs**, because it cannot load classes. `run` and `test` say so. `check` and
  `build` work.
- **Libraries** will come from the manifest of v0.5. Until then `--class-path` names jars: all of them, as nothing looks for what a library needs
  itself.
- **A built program with libraries** is `app.jar` and a folder `app-libs/` next to it, which holds copies of the jars.
  Signed jars, service files and versions for several JDKs stay as they are. `app.jar` lists them, also in a way that `native-image -jar`
  understands. `korvai build` removes nothing from that folder, so jars from earlier builds stay until you delete them.
- **Libraries see the JDK and each other, and nothing of Korvai.** They have a class loader of their own, both in `korvai run` and in a built
  program, so a library can bring another version of Kotlin's library. It is also the one that they find as the context class loader.
- **What a library's class does needs `Blocking`,** as only classes of the JDK are known never to wait. In a program with libraries, calls with
  `Java` that sort or compare what a collection holds run as if they had `Blocking` too, since that may be an object of a library.
- **Libraries are not shrunk**, since they may look up classes by name. A native executable has room for only one version of a class. So if a
  library comes with Kotlin's, `app.jar` has all of the version that Korvai uses, which comes first there.
- **A library in a native executable** has to tell `native-image` itself what it looks up by name. Many do.

## Korvai from Java

**Not built yet**, except for what it needs of the new runtime: `Live.start` runs a function of Korvai for a thread of Java and gives a
`CompletableFuture`. A thread of the runtime cannot call it, since it must not wait.

`korvai build --library` makes a jar with a Java class for each module and a static method for each `pub` function that Java can call:

- Its effects all have default handlers, and its parameters and result are types from the table above. For the others `korvai build` says why not.
- A failure is thrown as `KorvaiFailure`, a panic as `KorvaiPanic`. Both are unchecked.
- **Each call is like a run of `main`:** actors that it spawns are stopped when it returns. Actors that live longer
  need an object that owns them, which is left for later.
- The host has to pass `--add-exports java.base/jdk.internal.vm=ALL-UNNAMED`, or handlers are slower, see [the compiler](compiler.md#handlers).

## Not in the first version

- **Callbacks.** A Korvai function needs its handlers, and Java may call it later, on another thread or not at all. That is the question of
  actors that outlive a handler again. Those are rejected now, so a callback would need a group too, such as a `scope` that it is not
  called after. With virtual threads the blocking calls cover files, HTTP clients, sockets and JDBC.
  They do not cover servers that call a handler, such as servlets. Small Java adapters are the way until then.
- **Type parameters on `extern` types**, so a `ConcurrentHashMap` cannot hold Korvai values.
- **Extending Java classes** and implementing interfaces.

## What this changes in the roadmap

| Item | Change |
| --- | --- |
| v0.4, `race` and `timeout` | The loser's Java call may ignore the interrupt, and then the result waits for it. The documentation of both has to say so |
| v0.4, actors that outlive a handler | Done. Callbacks need the same rule |
| v0.5, the manifest | Has to name jars as well as Korvai packages, also pinned by hash |
| Smaller jars (done) | Libraries stay whole, and so does Kotlin's library if one of them needs it |
| New: `Bytes` in the prelude | Files and sockets need it. An opaque `byte[]` can only be passed on |
| New: `sqrt`, `pow` and the like in the prelude | So that arithmetic does not need `Java` |
| The runtime rewrite, step 7 | Done. `Java` was one effect for all calls before, so a declaration of one that may wait has to say `Blocking` now |

## In which steps

Each is a PR of its own:

1. **Done.** `extern type` and `extern "..." { }` for the JDK's classes: checking, conversions, `null`, exceptions; compiler and interpreter
2. **Done.** Cancellation, and blocking inside handlers
3. **Done.** `--class-path`, and `korvai build` with libraries
4. A native `korvai`: `check` and `build`
5. A guide with files, HTTP and JDBC, and an example with tests that need no Java
6. `korvai build --library`

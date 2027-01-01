# Java interop

A program can call the classes of the JDK and of libraries, and [Java can call Korvai](#korvai-from-java). What is
[left out](#not-in-the-first-version) is at the end. "Measured" marks what was tried on JDK 25 while writing the design.

To write such a program, start with the guide [Files, HTTP and databases](https://cajunsystems.github.io/korvai/calling-java/). This page has the rules and the
reasons.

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
| `Int` | `long`, `int`, `short`, `byte` and their boxes | For a number that does not fit the parameter see [exceptions](#null-and-exceptions) |
| `Double` | `double`, `float` and their boxes | `-0.0` becomes `0.0`, as everywhere |
| `Boolean`, `Unit` | `boolean`, `void` | |
| `String` | `String`; `CharSequence` as a parameter | |
| `Duration` | `java.time.Duration` | |
| `Bytes` | `byte[]` | Copied both ways, as Java can change an array |
| `Option[T]` | A reference that can be `null` | Not `java.util.Optional`, which is opaque |
| `List[T]`, `Map[K, V]` | `List`, `Collection`, `Iterable`, `Map`, arrays of objects | Results are copied, as Java may change them later |
| An `extern type` | That class, or one that it extends for a parameter | |

- **Varargs** are a last parameter of type `List[T]`, which can be left out.
- **A generic result** such as `T body()` can be declared as any of these types. The value is checked at the call.
- **A parameter of type `Object`**, or of a type parameter of Java, takes any of these: an `Int` as a `Long`.
- **Arrays of other numbers** are opaque: `extern type Ints = "int[]"`. So is a `byte[]` that Java should fill: `extern type Buffer = "byte[]"`.
- **Data types, tuples, functions and refs** cannot be passed.
- **`==`** on opaque values asks whether they are the same object, and `toString` prints the class that was declared. Java's own `equals` and
  `toString` can run anything, so they have to be declared like other methods.
- **Not sent to other nodes.** A message with an opaque value in it is a panic, as with functions today.

## `null` and exceptions

| | Declared | Not declared |
| --- | --- | --- |
| `null` | `Option[T]`: `None` | A panic that names the function |
| An exception | `Fail[JavaError]`: a failure | A panic with the exception and its stack trace |
| A number that does not fit, such as 5000000000 for an `int` | `Fail[JavaError]`: a failure, of the kind `java.lang.ArithmeticException` | A panic |
| An `Error`, such as `OutOfMemoryError` | | Always a panic |

A method that declares checked exceptions needs `Fail[JavaError]`; without it `korvai check` reports an error. For others the author chooses.

```korvai
pub record JavaError(kinds: List[String], message: String)   // the exception's class, then the classes it extends
```

It is plain data, so it can be matched, and sent to other nodes. It can stand next to the program's own errors, as in `Fail[JavaError | OrderError]`, or
[`mapFail`](https://cajunsystems.github.io/korvai/errors/#one-type-for-a-library) turns it into one of them.

## The effects `Java` and `Blocking`

A row says which kind of call it is:

| | For | How it runs |
| --- | --- | --- |
| `Java` | What never waits: for a file, the network, a lock or another thread | At once, on a thread that other fibers need too |
| `Blocking` | All else, also what computes for long | On a thread of its own, while the fiber waits as it does for a message. If nothing else needs the thread that the fiber is on, that one makes the call |

- **`korvai check` decides what can have `Java`**, by a list of the JDK's classes ([`QuickJava.kt`](https://github.com/CajunSystems/korvai/blob/main/src/main/kotlin/korvai/QuickJava.kt)): `Math`, `String`,
  `StringBuilder`, the number types, `java.math`, `java.time`, the collections, `Optional`, the atomics, regular expressions, `URI`, `Path`, `Base64`, `Charset`, and
  what makes an HTTP request or reads a response. Their static fields can have it too. Without the ones in there that do wait, such as `Path.toRealPath` and `UUID.randomUUID`.
- **For all others `Java` is an error**, also if the author knows better. A call that waits on every one of the few threads would stop the whole program.
- **`Blocking` is always allowed.** It costs a call about 1 µs, and about 40 µs if a thread has to be woken for it: where
  there is little else to do, but another fiber could need a handler that the call is in, or the program has set a timer.
- **An object can be of a class that extends one on the list**, and wait where that does not. This is looked at when the call is made, and it then runs like
  `Blocking`.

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

A call with `Blocking` holds up only its own fiber:

1. **Cancelling interrupts the thread.** The fiber then ends as cancelled, whatever the call returned or threw. The interrupt
   does not reach later calls. A `finally` block is not interrupted, as everywhere.
2. **The scope waits for the call to return.** Otherwise it could go on in the background, against the rule that a
   scope leaves nothing behind. A call that ignores interrupts holds up its scope, like a loop without effects.
3. **Others go on meanwhile**, however many calls wait at once. 256 of them can also compute without holding up the rest. That goes for handlers too: one that is set up around the call still serves other fibers.

What a cancelled call returned is lost, so if it opened something, nothing closes that. Java closes a `Socket` or `FileChannel` that a fiber
is interrupted in. Reading from `System.in` or a plain file does not notice interrupts.

**A `ThreadLocal` is only good within one call.** Calls take turns on the same threads, as in any Java server with a pool: the next call of a fiber may be on another
thread and not find what you set, and one of another fiber may find it. So let one method of Java set it, use it and remove it. A thread for each call would avoid
that, but made 20,000 small file reads by many fibers about 8 times slower.

## Running and building

`run`, `test`, `check`, `why` and `build` work for the JDK's classes and for libraries, and the programs can be built to native executables. A
constant that a class gets from an interface that is not public, such as `JarEntry.LOCSIG`, is a panic in a native executable.

- **Checking reads class files and runs nothing.** On a JVM these are the ones of its own JDK. A native `korvai` has none, so it uses the file
  `lib/ct.sym` of a JDK 25 or later, which is there for `javac --release`. It takes the JDK in `JAVA_HOME`, or else in `GRAALVM_HOME`, or that of the
  `java` on the `PATH`. Only programs that name classes of Java need one. `JdkSymbolsTest` compares the file with the JDK, for all public classes.
- **From a newer JDK a native `korvai` still takes the classes of Java 25**, which `ct.sym` has as well. So a program cannot use what would be
  missing where it runs.
- **A native `korvai` cannot call Java**, because it cannot load classes. `run` says so before the program starts. `test` does run the tests, and
  only those that call Java fail: many handle the effects that need it. `check`, `why` and `build` are the same as on a JVM, and so is
  the jar, to the byte.
- **Libraries** are in the [`korvai.toml`](projects.md) of a project, or `--class-path` names their jars: all of them, with what each needs itself.
  `korvai add` says what that is for those from Maven.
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

`korvai build --library` makes a jar with a Java class for each module and a static method for each `pub` function that Java can call. This is
`shop.krv`:

```korvai
pub type Problem = SoldOut(tea: String)

pub fun total(prices: List[Int], discount: Option[Double]): Double = {
  val sum = prices.fold(0, { a, b -> a + b }).toDouble
  match discount {
    Some(d) -> sum * (1.0 - d)
    None -> sum
  }
}

pub fun buy(tea: String, cups: Int): Int / {Fail[Problem], Console} =
  if cups > 3 { fail(SoldOut(tea)) } else { cups * 4 }
```

```
$ korvai build --library --package com.example.shop shop.krv
built shop.jar
  com.example.shop.Shop: total, buy
```

```java
double total = Shop.total(List.of(3L, 4L), null);
try {
    Shop.buy("mint", 5);
} catch (KorvaiFailure e) {
    System.out.println(e.getMessage());   // SoldOut("mint")
}
```

- **Which functions:** all of their effects have default handlers, or are `Fail`, and their parameters and results are types from the table above. An `Int` is a `long`, or
  a `Long` in a list, and `Option` is an object that may be `null`. Functions with type parameters are left out too. `korvai build` says which it leaves out and
  why. Every parameter has to be given, also one with a default.
- **Names:** the class is called after the file, so `util/tea-shop.krv` is `util.TeaShop` in the package that `--package` names. Without that, the package
  is the name of the program.
- **A failure is thrown as `KorvaiFailure`, a panic as `KorvaiPanic`.** Both are unchecked, are in the package `korvai.library`, and have only a text. `null` where the declaration
  has no `Option` is a `NullPointerException` that says which argument it was.
- **Each call is like a run of `main`:** the caller waits, and actors that it spawns are stopped when it returns. Actors that live longer
  need an object that owns them, which is left for later. Top-level `val`s are computed once, at the first call.
- **Any thread can call,** also several at once. Interrupting one cancels its call, which throws a `CancellationException`.
- **A call costs a hand-over to a thread of the runtime and back:** about 40 µs on a virtual machine with 4 cores. So give a function a whole list rather than call it for every item.
- **Nothing of the inside is to be seen.** The runtime, the program and Kotlin's library are loaded by a class loader of their own, from a folder in the jar. So a Java program
  can use another version of Kotlin, and several libraries of Korvai. Only the few classes in `korvai.library` are shared.
  The price is that a Java program with such a library cannot become a native executable, since there it could load no classes.
- **With `--class-path`** the jars are copied to a folder next to the new one, as for a program. Objects of their classes can be passed in and out.
- **Java that Korvai calls can call Korvai again.**

## Not in the first version

- **Callbacks.** A Korvai function needs its handlers, and Java may call it later, on another thread or not at all. That is the question of
  actors that outlive a handler again. Those are rejected now, so a callback would need a group too, such as a `scope` that it is not
  called after. The blocking calls cover files, HTTP clients, sockets and JDBC.
  They do not cover servers that call a handler, such as servlets. Small Java adapters are the way until then.
- **Type parameters on `extern` types**, so a `ConcurrentHashMap` cannot hold Korvai values.
- **Extending Java classes** and implementing interfaces.

## What this changes in the roadmap

| Item | Change |
| --- | --- |
| v0.4, `race` and `timeout` | The loser's Java call may ignore the interrupt, and then the result waits for it. The documentation of both has to say so |
| v0.4, actors that outlive a handler | Done. Callbacks need the same rule |
| v0.5, the manifest | [There](projects.md), for jars in a folder and for those from Maven, pinned by hash |
| Smaller jars (done) | Libraries stay whole, and so does Kotlin's library if one of them needs it |
| `Bytes` in the prelude | Done. Files and sockets need it. An opaque `byte[]` can only be passed on |
| `sqrt`, `pow` and the like in the prelude | Done, so that arithmetic does not need `Java` |
| The runtime rewrite, step 7 | Done. `Java` was one effect for all calls before, so a declaration of one that may wait has to say `Blocking` now |

## In which steps

Each is a PR of its own:

1. **Done.** `extern type` and `extern "..." { }` for the JDK's classes: checking, conversions, `null`, exceptions; compiler and interpreter
2. **Done.** Cancellation, and blocking inside handlers
3. **Done.** `--class-path`, and `korvai build` with libraries
4. **Done.** A native `korvai`: `check`, `why` and `build`, and tests that need no Java
5. **Done.** [A guide](https://cajunsystems.github.io/korvai/calling-java/) with files, HTTP and JDBC, and two examples with tests that need no Java
6. **Done.** `korvai build --library`

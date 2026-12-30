# Files, HTTP and databases

Korvai has no library for files or the network yet. The JDK has, and so do thousands of Java libraries. This page takes two programs apart that use them: one checks links, the other keeps stock in a database.

Both are built in the same way:

1. The program says what it needs as an **effect of its own**.
2. **Declarations** say which Java methods there are, with Korvai types.
3. A **handler** puts the two together.

The rest of the program never sees Java, and neither do its tests.

## Say what you need

`links.krv` reads a file of links, and says which do not work. This is all that it wants to know from outside:

{{show links.krv | effect Files}}

{{show links.krv | type Answer | effect Http}}

Write these for the program, not after the Java class. `get` only gives a status, as nothing here looks at the page.

With that, the part that matters is ordinary Korvai. Each link gets three tries of ten seconds:

{{show links.krv | fun problem}}

`report` runs it for all links at once, with `par`.

## Read a file

First the declarations. `korvai check` compares them with the class files, so a wrong name or type is an error before anything runs:

{{show links.krv | extern type Path | extern "java.nio.file.Files"}}

- **`Java` or `Blocking`:** `Path.of` only makes an object, so `Java` will do. Reading a file waits for the disk, so it has to be `Blocking`. If you get it wrong, the checker says so.
- **`Fail[JavaError]`** turns exceptions into failures. The checker asks for it where Java declares one.
- **`more`** is there because the method is `of(String, String...)`. A last parameter of type `List` can be left out in calls.

Then the handler. This program does not care why a file cannot be read, so every failure becomes `None`:

{{show links.krv | fun withFiles}}

Look at the type: `Files` goes in, and `Java` and `Blocking` come out. Nothing can handle those two, so `main` shows that this program calls Java, and `korvai check --deny Blocking` would refuse it.

## Ask a server

The JDK's HTTP client needs a few more declarations, one block for each class:

{{show links.krv | extern type HttpClient | extern "java.net.http.HttpClient"}}

`request` stands for Java's `send`, since `send` in Korvai is for actors.

{{show links.krv | fun fetch | fun reason}}

- **One client for all.** It is made once, in the function around `handle`, and closed there in the end. Fibers can share it safely. Not every Java object is: keep those that are not inside one actor.
- **Calls run side by side.** A fiber that waits for a server holds up nobody else, also inside a handler.
- **`timeout` reaches into Java.** When the ten seconds are over, the thread in `send` is interrupted, and the client gives up the request.
- **A failure becomes a value.** If it left the clause as a failure, it would end the whole `handle`, and one bad link would end the program.

`main` puts the handlers around the program:

{{show links.krv | fun main}}

```console skip
$ korvai run examples/links.krv
https://example.com/old-page: 404
http://localhost:1/: java.net.ConnectException
2 of 40 links do not work
```

## Test it without Java

A test handles `Http` with servers that it makes up. One takes half an hour to answer, and one is down for two seconds:

{{show links.krv | fun pretend | test "a server may restart"}}

```console
$ korvai test examples/links.krv
ok    tells broken links from good ones
ok    a server may restart
2 passed, 0 failed
```

There is no network, no port and no mock library, and no waiting either: in a [deterministic run](testing.md) time is virtual. Such a run cannot call Java at all, so a test that forgets a handler does not compile or stops at once, and never asks a real server by accident.

## Use a database

JDBC comes with the JDK, and the driver is a library. `stock.krv` lets three customers buy two cups of tea:

{{show stock.krv | fun main | effect Stock}}

The declarations are for `java.sql`, whichever database it is:

{{show stock.krv | extern type Connection | extern "java.sql.PreparedStatement"}}

A connection has to be closed, also if something fails or the fiber is cancelled. `try` and `finally` do that in one place:

{{show stock.krv | fun connected}}

And the handler:

{{show stock.krv | fun withStock}}

- **Each operation has a connection of its own**, because fibers must not share one. For more than a small program take a connection pool, which is a library like any other.
- **`take` is one statement** that looks and takes, so two customers cannot get the same cup. With an operation to look and another to take, somebody could come in between.
- **Here a failure stays one.** Without its database this program cannot go on, so `Fail[JavaError]` is in the row and leaves `withStock`. Decide this for each effect: what callers can deal with is a value, as in `Http`.

The driver goes on the class path. This one is [H2](https://h2database.com), a single jar:

```console skip
$ curl -O https://repo1.maven.org/maven2/com/h2database/h2/2.4.240/h2-2.4.240.jar
$ korvai run --class-path h2-2.4.240.jar examples/stock.krv
ann gets tea
bob gets tea
sorry cem, no tea left
```

Who goes without can differ from run to run. The tests need no driver, since they keep the stock in a `var`:

{{show stock.krv | fun shelf | test "says when there is none left"}}

```console
$ korvai test examples/stock.krv
ok    says when there is none left
1 passed, 0 failed
```

That tests `serve` and not the SQL. For the handler itself, write a `test` that calls `withStock` with a database in memory, and run it with the driver.

## Ship it

```console skip
$ korvai build --class-path h2-2.4.240.jar examples/stock.krv
built stock.jar and stock-libs, which it needs next to it
```

`--native` makes one executable of it all, if the library supports that. H2 does.

## The other way round

A Java program can call Korvai too. `korvai build --library` makes a jar with a class for each file, and a static method for each `pub` function whose types Java has:

```console skip
$ korvai build --library --package com.example.shop shop.krv
built shop.jar
  com.example.shop.Shop: total, buy
```

Put `shop.jar` on the class path like any other. Failures and panics become exceptions, and an `Option` an object that may be `null`. [Korvai from Java](java.md#korvai-from-java) has an example and the rules.

## When it does not work

| What you see | What to do |
| --- | --- |
| `no method 'of' of java.nio.file.Path takes (String)` | Take one of those that the error lists. `String...` is a last parameter `List[String]` |
| A panic about `null` | The method can give `null`: declare its result as an `Option` |
| A panic with a Java stack trace | It threw an exception: add `Fail[JavaError]` to its row |
| `No suitable driver found` | The jar with the driver is not on the `--class-path` |
| An empty message in a `JavaError` | Some exceptions have none. `kinds` has the class of the exception first, then those it extends |
| Java wants a function, a listener or a subclass | That is [not possible yet](java.md#not-in-the-first-version). Look for a method that waits instead, as `send` does and `sendAsync` does not |

[Java interop](java.md) has all the rules: conversions, overloads, cancellation and what is not built yet. Both programs are complete under [Examples](examples.md#linkskrv).

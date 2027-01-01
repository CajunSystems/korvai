# Files, HTTP and databases

Korvai reads files and talks to servers itself. For databases and everything else there is Java: the JDK, and thousands of libraries. This page takes two programs apart. One checks links and needs no Java, the other keeps stock in a database.

## Files and HTTP

`links.krv` reads a file of links, and says which do not work. [Arguments](tour.md#arguments-and-environment-variables), [files](tour.md#files) and [HTTP](tour.md#http) are built in, so all of the program is about links:

{{show links.krv | fun main | fun report}}

`report` asks for all links at once, with `par`. Each gets three tries of ten seconds:

{{show links.krv | type Answer | fun problem}}

- **A 404 is an answer.** `httpGet` only fails if none came. Here both are worth a line in the report, so `ask` makes one type of them.
- **`timeLimit`** is for the whole request, to the end of its answer. When it is over the connection is closed, and nothing goes on behind the program's back. Without it, it is 30 seconds.
- **A fiber that waits for a server holds up nobody else.**

```console skip
$ korvai run examples/links.krv links.txt
https://example.com/old-page: 404
http://localhost:1/: no connection
2 of 40 links do not work
```

### Test it without a network

For most tests `withHttpAnswers({ request -> HttpResponse(200) }) { ... }` is enough. This program is about servers that behave badly, so its tests handle `Http` themselves. One server is too slow, and one is down for two seconds:

{{show links.krv | fun pretend | test "a server may restart"}}

```console
$ korvai test examples/links.krv
ok    a file has a link in each line
ok    tells broken links from good ones
ok    a server may restart
3 passed, 0 failed
```

There is no file, no network, no port and no mock library, and no waiting either: in a [deterministic run](testing.md) time is virtual. A test that forgets a handler does not compile, so it never asks a real server by accident.

## Use a database

A program that calls Java is built in three steps:

1. It says what it needs as an **effect of its own**.
2. **Declarations** say which Java methods there are, with Korvai types.
3. A **handler** puts the two together.

The rest of the program never sees Java, and neither do its tests.

JDBC comes with the JDK, and the driver is a library. `stock.krv` lets three customers buy two cups of tea:

{{show stock.krv | fun main | effect Stock}}

Write the effect for the program, not after the Java class. The declarations are for `java.sql`, whichever database it is, with one block for each class. `korvai check` compares them with the class files, so a wrong name or type is an error before anything runs:

{{show stock.krv | extern type Connection | extern "java.sql.PreparedStatement"}}

- **`Blocking`** is for whatever may wait, such as for a database. What never does, such as `java.net.URI.create`, can have `Java` instead. If you get it wrong, the checker says so.
- **`Fail[JavaError]`** turns exceptions into failures. The checker asks for it where Java declares one.
- **The Java name** stands after `=` if the function has another one here.

A connection has to be closed, also if something fails or the fiber is cancelled. `try` and `finally` do that in one place:

{{show stock.krv | fun connected}}

And the handler. `Stock` goes in, and `Blocking` comes out. Nothing can handle that, so `main` shows that this program calls Java, and `korvai check --deny Blocking` would refuse it.

{{show stock.krv | fun withStock}}

- **Each operation has a connection of its own**, because fibers must not share one. For more than a small program take a connection pool, which is a library like any other.
- **`take` is one statement** that looks and takes, so two customers cannot get the same cup. With an operation to look and another to take, somebody could come in between.
- **Here a failure stays one.** Without its database this program cannot go on, so `Fail[JavaError]` is in the row and leaves `withStock`. Decide this for each effect: what callers can deal with is better a value, as a failure that leaves a clause ends the whole `handle`.

The driver goes on the class path. This one is [H2](https://h2database.com), a single jar:

```console skip
$ curl -O https://repo1.maven.org/maven2/com/h2database/h2/2.4.240/h2-2.4.240.jar
$ korvai run --class-path h2-2.4.240.jar examples/stock.krv
ann gets tea
bob gets tea
sorry cem, no tea left
```

In a [project](cli.md#jars-from-maven) `korvai add com.h2database:h2` does that, and no command needs `--class-path`.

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
| `which is not in the range of Java's int` | Add `Fail[JavaError]` if the number comes from outside; then it is a failure and no panic |
| A panic with a Java stack trace | It threw an exception: add `Fail[JavaError]` to its row |
| `No suitable driver found` | The jar with the driver is not on the `--class-path` |
| An empty message in a `JavaError` | Some exceptions have none. `kinds` has the class of the exception first, then those it extends |
| Java wants a function, a listener or a subclass | That is [not possible yet](java.md#not-in-the-first-version). Look for a method that waits instead, as `send` does and `sendAsync` does not |

[Java interop](java.md) has all the rules: conversions, overloads, cancellation and what is not built yet. Both programs are complete under [Examples](examples.md#linkskrv).

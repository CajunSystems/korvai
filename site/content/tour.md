# Language tour

The whole language, in the order you will meet it. Every example here is compiled when this site is tested.

## Values and functions

```korvai run
val greeting = "hi, "

fun square(n: Int): Int = n * n

fun describe(n: Int, unit: String = "m"): String =
  "${greeting}${square(n)} ${unit}"

fun main() = {
  val short = describe(3)
  val long = describe(n = 4, unit = "km")
  println("${short}; ${long}")
}
```

```output
hi, 9 m; hi, 16 km
```

- A function's body follows `=`. After `=`, braces hold a block, and the block's last expression is its value. There is no `return`.
- `val` names a value. `var` names a local variable that can be assigned again; there are no top-level `var`s.
- A line break ends a statement, except inside `( )` and `[ ]`. An operator that continues a line goes at its end.
- `x.f(a)` is a field, a built-in method, or the function call `f(x, a)`. A built-in method without arguments needs no parentheses: `n.toString`. A function of your own does: `n.half()`.
- `"n = ${n + 1}"` puts the value of any expression in a string, the way `toString` prints it. The expression ends on the same line. A `$` without a brace is just that, and `\${` stands for `${`.
- Nothing else is converted for you: `"n = " + 1` is an error.
- Strings have methods such as `split`, `trim` and `contains`. Text becomes a number as an `Option`: `"42".toInt` is `Some(42)`, and `"4x".toInt` is `None`.
- `Bytes` is for data that is no text. `"hi".toBytes` and `[104, 105].toBytes` make them, and `b.toText` is an `Option`, as not all bytes are text.
- `Int` has 64 bits and wraps around. `Double` literals need digits on both sides of the point, and `10_000` is an `Int`. `Double` has the usual maths, such as `2.0.sqrt`, `x.pow(3.0)` and `x.round`.
- Lists have `map`, `filter`, `fold`, `sortBy`, `groupBy`, `take`, `zip`, `join` and more, and `xs.get(0)` is an `Option`. All are in the [standard library](library.md).
- What has an order can be sorted: numbers, strings, durations, dates, times, instants, and tuples of these. `trips.sortBy { t -> (t.day, -t.length) }` sorts by day, and the longest first within one.
- `90.seconds` and `2.hours` are durations, of the type `Duration`. `d.toSeconds` makes an `Int` of it, and `d * 2` and `d / 2` are durations again.
- Comments start with `//`. There is no other kind.

## Types and matching

```korvai run
type Shape =
  | Circle(radius: Double)
  | Rect(w: Double, h: Double)
  | Dot

record Placed(shape: Shape, x: Int, y: Int)

fun area(s: Shape): Double = match s {
  Circle(r) -> 3.14159 * r * r
  Rect(w, h) if w == h -> w * w
  Rect(w, h) -> w * h
  Dot -> 0.0
}

fun main() = {
  val p = Placed(Rect(3.0, 4.0), x = 1, y = 2)
  println(area(p.shape).toString)
  val (a, b) = (p.x, p.y)
  println((b, a).toString)
}
```

```output
12.0
(2, 1)
```

- A `type` has one or more constructors. A `record` has one, and its fields can be read with a dot. Fields of a `type` are only reached by matching.
- `match` has to cover every case, and the error names the missing one. Guards don't count towards that.
- Patterns are constructors, tuples, lists, literals, names and `_`. A function takes a tuple apart too: `xs.zip(ys).map { (x, y) -> x * y }`.
- `==` compares by value. Lists, maps and records never change. `p.copy(x = 5)` gives a record like `p` with another `x`; name as many fields as you like.
- There is no null. What may be missing is an `Option`: `Some(x)` or `None`. `o.orElse { ... }` gives what to use, or `fail`s, if nothing is there: `text.toInt.orElse { 0 }`. `map` and `flatMap` go on with what is there.

A list is also a queue: `xs.append(x)` puts something at the end, and `[first, ..rest]` takes the first. Both are fast, however long it is.

A list is matched by its length and its items. `..` stands for any number of items at its end, and a name after it gives them:

```korvai run
fun total(prices: List[Int]): Int = match prices {
  [] -> 0
  [first, ..rest] -> first + total(rest)
}

fun order(line: String): String = match line.split(",") {
  [name, "gift", ..] -> "a gift for ${name}"
  [name, count] -> "${count} for ${name}"
  other -> "not an order: ${other}"
}

fun main() = {
  println(total([3, 4, 5]).toString)
  println(order("Ada,2"))
  println(order("Bo,gift,wrapped"))
  println(order("?"))
}
```

```output
12
2 for Ada
a gift for Bo
not an order: ["?"]
```

A `match` has to cover every length too: without the case for `[]`, the error would be `match does not cover []`. The rest is not a copy, so going through a list like this takes linear time.

## Functions as values

```korvai run
fun twice[A](f: (A) -> A, x: A): A = f(f(x))

fun main() = {
  val evens = [1, 2, 3, 4].filter { n -> n % 2 == 0 }
  val sum = evens.fold(0) { acc, n -> acc + n }
  println("${evens} ${sum}")
  val seven = ({ 7 })
  println(twice({ n -> n * 10 }, seven()).toString)
}
```

```output
[2, 4] 6
700
```

A function value is written in braces with an arrow, like `{ n -> n * 10 }`. One that takes no arguments is written `({ ... })`, like `seven` above, since after `=` or `->` and as a statement, braces alone are a block. As an argument, `{ ... }` is enough. A function value that comes last can follow the parentheses. That also works in the head of a `match` or `if`, as in `match xs.find { x -> x > 1 } { ... }`, and `korvai fmt` puts parentheses around the call to make it easier to read. Without an arrow they are needed: `if (timeout(1.second) { f() }) == None { ... }`.

There are no loops in the syntax. Use `map`, `fold` and `forEach`, or recursion: tail calls take no stack, and others can be about a million deep.

## Effects

An effect is what a function does besides giving back a result, such as printing or waiting. Its declaration lists the operations, without saying how they work. A function that uses them says so in its row, after `/`:

```korvai
effect Ask {
  question(text: String): String
}

fun introduce(): String / {Ask} =
  "I am " + question("What is your name?")

fun shout(): Unit / {Ask, Console} =
  println(introduce() + "!")
```

- No row means pure: no effects.
- `/ _` means that there are effects, and the compiler finds out which. `shout(): Unit / _` above would be the same function. Leave out both the result type and the row, and both are inferred.
- `pub` functions write their result type and their row, as others rely on them. Write `/ _` while you work on one, and the error has the whole row to paste.
- An operation is called by its name, `question(...)`, or with its effect, `Ask.question(...)`. The second is needed when two effects share a name.
- A row holds each effect once. A `Fail` can have several types of errors, as in `Fail[LoadError | FileError]`, see [Errors](#errors).

## Changing a `var`

A `var` that never leaves its function is nobody else's business, so the row says nothing. A function value that takes a `var` along is different: it remembers something between calls. Its row says so, with the effect `Mutation`:

```korvai run
fun sum(xs: List[Int]): Int = {
  var total = 0
  xs.forEach { x -> total = total + x }
  total
}

fun counter(): ((Int) -> Int / {Mutation}) = {
  var n = 0
  { x -> { n = n + x; n } }
}

fun main() = {
  println("${sum([1, 2, 3])}")
  val add = counter()
  println("${add(1)} ${add(1)}")
}
```

```output
6
1 2
```

- `sum` is pure: the same list always gives the same number.
- `add(1)` gives another number each time, and the type of `add` tells you. `counter` itself is pure, as each call makes a new `var`.
- The parentheses around `(Int) -> Int / {Mutation}` are needed. Without them, the row would belong to `counter`.
- Only reading such a `var` counts too, since somebody else may have changed it.
- Nothing handles `Mutation`, and `main` and tests may have it. [What a row leaves out](semantics.md#what-a-row-leaves-out) has the exact rule.

## Handlers

A handler gives operations their meaning. `resume` continues where the operation was performed, with its result:

```korvai run
effect State[S] {
  get(): S
  put(s: S): Unit
}

fun runState[S, A, e](init: S, body: () -> A / {State[S] | e}): (A, S) / e = {
  var s = init
  handle body() with State[S] {
    get()    -> resume(s)
    put(n)   -> { s = n; resume(()) }
    return a -> (a, s)
  }
}

fun countTo(n: Int): Unit / {State[Int]} =
  if State.get() < n {
    State.put(State.get() + 1)
    countTo(n)
  }

fun main() = {
  val (_, total) = runState(0) { countTo(1000) }
  println("counted to ${total}")
}
```

```output
counted to 1000
```

- The `e` stands for whatever else `body` performs. `{State[S] | e}` is "State, and the rest"; the result's row is only the rest, because `State` has been handled.
- A clause that doesn't resume abandons the computation, and its value becomes that of the whole `handle`. `finally` blocks still run.
- `resume` can be called once at most.
- `return a -> ...` transforms the result when the body finishes. It's optional.
- A handler has to cover every operation of its effect.

### Operations that fail

A `fail` in a clause ends the whole `handle`, so a `recover` around the operation doesn't see it. For an error that the caller can handle, the operation gives back a function that fails, and a function of yours calls it:

```korvai run
type ModelError = Down | TooLong(limit: Int)

effect Model { answer(prompt: String): (() -> String / {Fail[ModelError]}) }

fun complete(prompt: String): String / {Model, Fail[ModelError]} = (answer(prompt))()

fun greeting(): String / {Model} =
  recover({ complete("Say hello") }) { e: ModelError -> "hello from us, as the model is not there" }

fun main() = {
  println(handle greeting() with Model { answer(_) -> resume({ "hello from the model" }) })
  println(handle greeting() with Model { answer(_) -> resume({ fail(Down) }) })
}
```

```output
hello from the model
hello from us, as the model is not there
```

### Whose is it?

A handler takes what its own code performs, and what the type of a callback names. All else that a callback does goes to its caller:

```korvai run
effect Log { log(line: String): Unit }

// Its own lines are its own business. Those of f are not
fun quiet[A, e](f: () -> A / e): A / e =
  handle { log("starting"); f() } with Log { log(_) -> resume(()) }

// This one is about the lines of f, and the type says so
fun loud[A, e](f: () -> A / {Log | e}): A / {Console | e} =
  handle f() with Log { log(line) -> { println("LOUD ${line}"); resume(()) } }

fun main() =
  handle { quiet({ log("from main") }); loud({ log("for loud") }) }
  with Log { log(line) -> { println(line); resume(()) } }
```

```output
from main
LOUD for loud
```

So nobody has to know which effects a function uses inside, and an error of yours is never taken by a library that happens to have one of the same type. A handler that gets nothing for that reason does not compile. Of errors, a type can name some: with `f: () -> A / {Fail[StoreError] | e}`, all but a `StoreError` goes to the caller.

## Errors

Failure is an effect too, and `recover` is a handler for it that comes with Korvai:

```korvai run
type LoadError = NotFound(id: Int) | Forbidden

fun load(id: Int): String / {Fail[LoadError]} =
  if id == 0 { fail(Forbidden) } else {
    if id > 9 { fail(NotFound(id)) } else { "item ${id}" }
  }

fun show(id: Int): String =
  recover({ load(id) }) { err -> match err {
    NotFound(n) -> "no item ${n}"
    Forbidden -> "not allowed"
  } }

fun main() = [1, 0, 12].forEach { id -> println(show(id)) }
```

```output
item 1
not allowed
no item 12
```

A function that calls two others can fail with the errors of both. `recover` has a case for each type that it handles, and the others go on to whoever is outside:

```korvai run
type LoadError = NotFound(id: Int)

fun load(id: Int): String / {Fail[LoadError]} = if id > 9 { fail(NotFound(id)) } else { "item ${id}" }

fun copy(id: Int): String / {Files, Fail[LoadError | FileError]} = {
  val text = load(id)
  writeText("out/item.txt", text)
  text
}

// A FileError is none of its business, so it stays in the row
fun copyOr(id: Int, other: String): String / {Files, Fail[FileError]} =
  recover({ copy(id) }) { _: LoadError -> other }

fun main() = withFilesInMemory(emptyMap()) {
  println(recover({ copyOr(12, "nothing") }) { e -> "cannot write ${e.path}" })
  println(recover({ copyOr(1, "nothing") }) { e -> "cannot write ${e.path}" })
}
```

```output
nothing
cannot write out/item.txt
```

Forget a case and the error is in the row, up to `main`, which does not compile if an error is left.

As an error is an effect, a `handle` can take both, with a `with` for each. What a part does itself goes to those below it:

```korvai run
effect Log { log(line: String): Unit }
type LoadError = NotFound(id: Int)

fun load(id: Int): String / {Log, Fail[LoadError]} = {
  log("loading ${id}")
  if id > 9 { fail(NotFound(id)) } else { "item ${id}" }
}

fun main() = {
  val text = handle load(12)
  with x: LoadError -> { log("not there"); "nothing" }
  with Log { log(line) -> { println("log: ${line}"); resume(()) } }
  println(text)
}
```

```output
log: loading 12
log: not there
nothing
```

[Layering errors](errors.md) shows all this in a program with several layers.

There are no exceptions, and no `catch`. A bug, such as division by zero, is a panic. `recover` doesn't see it; it ends the program or the actor. `try { ... } finally { ... }` runs its second block in every case.

## Fibers

A fiber is a light thread: it runs at the same time as others, and there can be very many. `fork` starts one, and `join` waits for its result. `par` runs a function on each item of a list, all at once:

```korvai run
fun slowly(n: Int): Int / {Clock} = {
  Clock.sleep((n * 10).millis)
  n * n
}

fun main() = {
  println(par([3, 1, 2]) { n -> slowly(n) }.toString)
  scope {
    val t = fork { slowly(2) }
    println("waiting")
    println(join(t).toString)
  }
}
```

```output
[9, 1, 4]
waiting
4
```

- `par(urls, { u -> load(u) }, atMost = 20)` has no more than 20 at it at the same time, so that a server or database is not asked by thousands at once.
- `scope` waits for every fiber forked in it. If one fails, the others are cancelled and the scope fails with its error.
- A `Task` can't leave its scope, so nothing leaks. End the scope with `()` if you don't need the result.
- Fibers never share a `var`. The checker rejects it, so there are no locks.
- `race([{ a() }, { b() }])` gives the result of the first function to end and cancels the others. `timeout(1.second) { a() }` gives `Some(result)`, or `None` if `a` takes longer. [What is guaranteed](semantics.md#race-and-timeout) has the details.

## Actors

An actor is a function that runs by itself and receives messages. They wait in its mailbox, and it takes one at a time, so nothing else can touch its state in between. Its state is its arguments: to change it, the function calls itself with new ones.

`spawn` starts an actor and gives back a `Ref`, the address to send messages to:

```korvai run
type CounterMsg =
  | Inc(by: Int)
  | Get(replyTo: Ref[Int])

fun counter(n: Int): Unit / {Actor[CounterMsg], Actors} =
  match receive() {
    Inc(k) -> counter(n + k)
    Get(r) -> { send(r, n); counter(n) }
  }

fun main() = {
  val c = spawn("counter") { counter(0) }
  send(c, Inc(2))
  send(c, Inc(3))
  println(handle ask(c, { r -> Get(r) }, 1.second).toString with e: AskError -> "no answer: ${e}")
}
```

```output
5
```

- `Actor[M]` is what only the actor can do: `receive`, `self`, `watch`. `Actors` is what anybody can: `send` and `spawn`.
- `ask` sends a message that carries a `Ref` for the answer, and fails with `TimedOut` if none comes in time, or `Gone(reason)` as soon as the actor has ended.
- `watch(ref) { event -> message }` turns the end of another actor into a message of your own type.
- `spawn("store", mailbox = Bounded(1000)) { ... }` bounds the mailbox, and then `send` waits for room.

## Supervision

A supervisor is an actor that starts others, its children, and starts them again when they fail. A child begins anew with a clean state, and keeps its `Ref` and the messages that wait in its mailbox. Here a negative number makes the counter fail:

```korvai test
type CounterMsg =
  | Inc(by: Int)
  | Get(replyTo: Ref[Int])

fun counter(n: Int): Unit / {Actor[CounterMsg], Actors, Fail[String]} =
  match receive() {
    Inc(k) if k < 0 -> fail("negative increment")
    Inc(k)          -> counter(n + k)
    Get(r)          -> { send(r, n); counter(n) }
  }

val counterKey: ChildKey[CounterMsg] = childKey("counter")

fun supervisor(): Unit / {Actor[SupervisorMsg], Actors, Supervision, Clock, Fail[SupervisorGaveUp]} =
  supervise(OneForOne(maxRestarts = 3, within = 10.seconds), [
    child(counterKey, { counter(0) })
  ])

test "counter survives a crash" {
  val c = findChild(spawn("sup") { supervisor() }, counterKey, 1.second)
  send(c, Inc(-1))
  send(c, Inc(2))
  assert(ask(c, { r -> Get(r) }, 1.second) == 2)
}
```

```output
ok    counter survives a crash
1 passed, 0 failed
```

The strategy says who is started again when one child fails: only that one with `OneForOne`, all of them with `OneForAll`, and with `RestForOne` that one and those after it in the list. A child that fails is restarted unless its `decide` says `Stop` or `Escalate`. After too many restarts the supervisor fails with `SupervisorGaveUp`, which its own supervisor can handle. `supervise(..., backoff = Backoff(100.millis, 10.seconds))` waits before each restart, twice as long every time.

## Arguments and environment variables

`args()` is a list, so a `match` takes it apart. `env(name)` is an environment variable, or `None` if it is not set. Both have the effect `Env`:

```korvai test
fun main() = match args() {
  ["--loud", ..names] -> names.forEach { n -> println(greeting(n) + "!") }
  [] -> exit("usage: hello [--loud] <name>...", 2)
  names -> names.forEach { n -> println(greeting(n)) }
}

fun greeting(name: String): String / {Env} = {
  val word = env("GREETING").orElse { "Hello" }
  "${word}, ${name}"
}

test "greets as it is told" {
  withEnv(emptyMap().put("GREETING", "Hey")) { assert(greeting("Ada") == "Hey, Ada") }
  withEnv(emptyMap(), args = ["--loud", "Ada", "Bo"]) { main() }
}
```

```output
Hello, Ada!
Hello, Bo!
ok    greets as it is told
1 passed, 0 failed
```

```console skip
$ GREETING=Hey korvai run hello.krv --loud Ada
Hey, Ada!
```

- **All that comes after the file is for the program.** Options of `korvai` itself, such as `--node`, come before it. A program that never asks for its arguments takes none, so a misplaced option is an error.
- **A test has to say what it is started with,** as it would depend on the computer otherwise. `withEnv(variables, args = [...]) { ... }` has just these.

`exit(message, code)` ends the program: the message goes to the error stream, and the code to the shell or whatever else has started it. The code is 1 if you give none, so scripts notice that something went wrong. It is an error like any other, `Fail[Exit]`, so `finally` blocks run and a test can `recover` it. The only special thing is that `main` need not handle it.

When somebody else ends it, with Ctrl-C or as Kubernetes does, the program is cancelled, and its `finally` blocks run. `waitForStop()` returns at that moment, so a program can finish what it has before that:

```korvai check
fun main() = {
  spawn("clock") { tick(0) }
  waitForStop()
  println("goodbye")
}

fun tick(n: Int): Unit / {Clock, Console} = { println("${n}"); Clock.sleep(1.second); tick(n + 1) }
```

It has 10 seconds for that, and 10 more for `finally` blocks. [What is guaranteed](https://github.com/CajunSystems/korvai/blob/main/docs/semantics.md#when-the-program-is-asked-to-end) has each step.

If nobody reads the output any more, as after `korvai run list.krv | head`, the program ends at once, as others do: with code 141, and without its `finally` blocks. If the output cannot be written for another reason, such as a full disk, the error stream says so, and the program goes on but does not end with code 0.

## Files

`readText`, `writeText`, `appendText`, `listFolder` and the like need no import and no Java. They have the effects `Files` and `Fail[FileError]`:

```korvai test
fun convert(from: String, to: String): Unit / {Files, Fail[FileError]} = {
  val lines = readText(from).trim.split("\n")
  writeText(to, lines.map { l -> l.split(",").join(" ") }.join("\n"))
}

fun main() = recover({ convert("orders.csv", "report.txt") }) { e -> exit(e.message) }

test "writes a report" {
  withFilesInMemory(emptyMap().put("orders.csv", "tea,2\nmilk,1".toBytes)) {
    convert("orders.csv", "report.txt")
    assert(readText("report.txt") == "tea 2\nmilk 1")
  }
}

test "says what is missing" {
  val problem = withFilesInMemory(emptyMap()) { recover({ convert("orders.csv", "report.txt"); "" }) { e -> e.toString } }
  assert(problem == "FileError(\"orders.csv\", Missing)")
}
```

```output
ok    writes a report
ok    says what is missing
2 passed, 0 failed
```

- **A test has to say which files it means.** `withFilesInMemory(files) { ... }` starts with those files and touches no disk, also in a deterministic run. `withFilesOnDisk { ... }` uses the real ones.
- **A write can stop half way**, as when the disk is full. If others read the file, use `replaceText(path, text)`: they see the old text or the new one, and never a part.
- **After a power cut,** what was written in the last seconds can be gone. `syncFile(path)` waits until a file is on the disk, and `replaceText` does that too. Both have the effect `Sync`. A test can [cut the power](testing.md#cut-the-power).
- **`e.message` is for people,** as in `orders.csv: it is not there, or its folder is not`. `e.problem` is for a `match`.
- `readBytes` and `writeBytes` are for data that is no text. A file is read as a whole, up to 2 GB.

## JSON

A record says what its JSON looks like. `parseJson` reads it, and `toJson` makes it:

```korvai test
record Order(id: Int, item: String, price: Double, note: Option[String])

fun total(text: String): Double / {Fail[Invalid[List[Order]]]} =
  text.parseJson[List[Order]].fold(0.0, { sum, o -> sum + o.price })

fun main() = recover({ println(total(readLine().orElse { "[]" }).toString) }) { e -> println(e.message) }

test "adds up the prices" {
  val orders = [Order(1, "tea", 4.5, None), Order(2, "milk", 2.0, Some("cold"))]
  val text = orders.toJson.toText
  assert(text == "[{\"id\":1,\"item\":\"tea\",\"price\":4.5},{\"id\":2,\"item\":\"milk\",\"price\":2.0,\"note\":\"cold\"}]")
  assert(recover({ total(text) }) { _ -> 0.0 } == 6.5)
}

test "says where it is wrong" {
  val problem = recover({ total("[{\"id\": 1, \"item\": \"tea\", \"price\": \"4.50\"}]"); "" }) { e -> e.message }
  assert(problem == "[0].price: expected Double, found \"4.50\"")
}
```

```output
ok    adds up the prices
ok    says where it is wrong
2 passed, 0 failed
```

- **All that is wrong is reported,** one line for each problem in `e.message`, and as a list in `e.problems`.
- **What can be JSON:** numbers, strings, booleans, lists, maps with `String` keys, records of these and [types with constructors](#json-for-types-with-constructors). An `Option` is `None` if the JSON has `null` or nothing. Everything else is an error when checking.
- **For JSON without a fixed form** there is the type `Json`: `text.parseJson[Json]`, and then `match`. A field can have it too, and `json.to[Order]()` goes on from there.
- **For texts,** such as the cells of a CSV file, there is `toRecord`: `texts.toRecord[Order]()` on a `Map[String, String]` makes numbers and dates of them, and reports all that is wrong. [`fulfil.krv`](examples.md#fulfilkrv) uses it.
- The type has to be known at the call: written there, or from where the value goes, as in `val order: Order = text.parseJson`.
- **For a name that Korvai cannot have** there is `as`: `record User(id as "user-id": Int)`. For a keyword, `_` after it is enough: the field `type_` is `type` in JSON.

### JSON for types with constructors

A constructor without fields is its name. One with fields is an object that has its name as `type`:

```korvai test
type Status = Open | Done(at: Int)

// For an API that has other names
type Event by "kind" =
  | Started as "started"
  | Moved(x: Int, y: Int) as "moved"
  | Other(json: Json) as _

fun events(text: String): List[Event] / {Fail[Invalid[List[Event]]]} = text.parseJson

test "a status in JSON" {
  assert([Open, Done(3)].toJson.toText == "[\"Open\",{\"type\":\"Done\",\"at\":3}]")
}

test "events of an API" {
  assert([Started, Moved(1, 2)].toJson.toText == "[{\"kind\":\"started\"},{\"kind\":\"moved\",\"x\":1,\"y\":2}]")
  val problem = recover({ events("[{\"kind\":\"moved\",\"x\":1}]"); "" }) { e -> e.message }
  assert(problem == "[0].y: this is missing")
}

test "an event that is new" {
  val sizes = recover({ events("[{\"kind\":\"resized\"}]") }) { _ -> [] }.map { e -> match e { Other(json) -> json.toText; _ -> "known" } }
  assert(sizes == ["{\"kind\":\"resized\"}"])
}
```

```output
ok    a status in JSON
ok    events of an API
ok    an event that is new
3 passed, 0 failed
```

- **`as "moved"`** is the name in JSON, after the fields of a constructor or next to the name of a field. The program goes on using its own: `"${status}"` and `match` know nothing of it.
- **`by "kind"`** is the field that says which constructor it is. With it, one without fields is an object too, so `by "type"` is not the same as no `by`.
- **`as _`** takes what has none of the other names. Without it, one new kind of event makes `parseJson` fail for the whole list. A known one with a mistake is still a problem.
- **Names of constructors are part of what you store,** as those of fields are. Add constructors as you like. But if you rename one without an `as` that keeps the old name, what is stored can no longer be read, and nothing warns.

### JSON in generic functions

A function that stores or sends values of any type needs their JSON. `[A: Json]` says so:

```korvai test
record Order(id: Int, item: String)

effect Store { find(key: String): Option[String]; keep(key: String, text: String): Unit }

// Does `body` only if nothing is stored for `key` yet.
fun once[A: Json, e](key: String, body: () -> A / e): A / {Store, Fail[Invalid[A]] | e} = match find(key) {
  Some(text) -> text.parseJson[A]
  None -> { val x = body(); keep(key, x.toJson.toText); x }
}

test "what is stored is not done again" {
  val order = handle once("order-7") { Order(8, "milk") } with Store {
    find(_) -> resume(Some("{\"id\": 7, \"item\": \"tea\"}"))
    keep(_, _) -> resume(())
  }
  assert(order == Order(7, "tea"))
}
```

```output
ok    what is stored is not done again
1 passed, 0 failed
```

- **Nobody passes anything for it.** The compiler knows at each call what `A` is. If that has no JSON, the call is an error: `once needs JSON for its A, but Duration has none`.
- **A generic function that calls `once` with its own `A`** has to say `[A: Json]` too.
- **It works for `A`, `List[A]` and records with an `A` in them,** but not for `Option[A]`: an `A` can be an `Option` itself, and JSON has only one `null`.
- `Json` is the only thing that can be asked for in this way, and only functions can ask for it: no records, types or operations of an effect.

## Rules

A record can say what makes it a good one. Whoever has one then has a good one, and no function has to check again:

```korvai test
type EmailError = NotAnEmail | TooLong(size: Int)

value Email(text: String)
  where text.isEmail else NotAnEmail
  where text.size < 80 else TooLong(text.size)

record Stay(from: Int, to: Int)
  where from < to
  where to - from <= 30

record Signup(email: Email, stay: Stay)

fun signup(text: String): Signup / {Fail[Invalid[Signup]]} = text.parseJson[Signup]

fun longer(stay: Stay, days: Int): Stay / {Fail[Invalid[Stay]]} = stay.copy(to = stay.to + days)

test "says all that is wrong" {
  val problems = recover({ signup("{\"email\": \"ann\", \"stay\": {\"from\": 5, \"to\": 2}}"); "" }) { e -> e.message }
  assert(problems == "email: NotAnEmail\nstay: does not meet from < to")
}

fun text(p: Problem[Signup]): String = match p.error {
  x: EmailError -> match x { NotAnEmail -> "this is no email address"; TooLong(n) -> "${n} characters are too many" }
  x: BuiltinError -> p.message
}

test "errors have types" {
  recover({ signup("{\"email\": \"ann\", \"stay\": {\"from\": 1, \"to\": 2}}"); assert(false) }) { e ->
    assert(e.errors[EmailError] == [NotAnEmail])
    assert(e.problems.map(text) == ["this is no email address"])
  }
}

test "a copy is checked too" {
  val stay = Stay(1, 5)
  assert(recover({ longer(stay, 60); "" }) { e -> e.message } == "does not meet to - from <= 30")
}
```

```output
ok    says all that is wrong
ok    errors have types
ok    a copy is checked too
3 passed, 0 failed
```

- **`where condition else error`** comes after the fields and can use them. The error is a value of a type of yours, the same type for all rules of a record. Without `else` it is the rule itself. A rule is pure, and one that panics is broken too, so no input can crash the program with it.
- **There are checks for the usual texts:** `isEmail`, `isUrl`, `isUuid`, `isTimeZone`, and `matches("[A-Z]{2}-[0-9]{4}")` for any other form. They are ordinary functions, so for numbers and lists write `n > 0` or `items.size <= 10`, or a function of your own.
- **JSON reports every value that is wrong, and a call only its own.** `Signup(Email(a), Stay(b, c))` ends at the first of them that is not valid, as with every error.
- **`RuleError` is an open type.** Each `else` adds its type to it, so nobody keeps a list. `BuiltinError` is the part that Korvai gives itself: a missing field, a wrong type in JSON, a rule without `else`.
- **An `Invalid[Signup]` is what stopped a `Signup` from being made.** It holds a list of errors, each with its place. `e.errors[EmailError]` takes out those of one type, and a `match` on them has to be complete.
- **A `match` covers all errors of its record.** `text` has a case for each type that a `Signup` or something in it can give, and one for `BuiltinError`. A new field with a new error shows this place. For a `Problem[Any]` it is each type of the program.
- **Two records are two errors:** `Fail[Invalid[Order] | Invalid[Prices]]`, with a case for each in `recover`. So the mistake of a customer and a broken file of yours never get the same answer. `x: Invalid[Any]` takes all of them.
- **Making one can fail,** so `Email(input)` and `copy` have a `Fail[Invalid[Email]]` in the row, as `parseJson` does.
- **Constants cannot:** `Stay(1, 5)` is checked by the compiler and needs nothing in the row. `Stay(5, 1)` does not compile.
- **A `value` is a record with one field,** and in JSON it is just that: `"ann@example.com"`. It is useful without rules as well, as nobody mixes up a `value UserId(id: Int)` with a `value OrderId(id: Int)`.

## Dates

```korvai test
record Booking(from: Date, to: Date, booked: Instant)
  where from < to

fun nights(b: Booking): Int = b.from.daysUntil(b.to)

test "dates in JSON" {
  val b = "{\"from\": \"2026-12-30\", \"to\": \"2027-01-02\", \"booked\": \"2026-11-05T18:30:00+01:00\"}".parseJson[Booking]
  assert(nights(b) == 3)
  assert(b.from.weekday == Wednesday)
  assert(b.booked.toTime("Europe/London") == Time(17, 30))
}

test "other forms" {
  assert("12/30/2026".toDate("MM/dd/yyyy") == Some(Date(2026, 12, 30)))
  assert("2026-02-30".toDate == None)
  assert(Date(2026, 1, 31).plusMonths(1).format("d.M.yyyy") == "28.2.2026")
}
```

```output
ok    dates in JSON
ok    other forms
2 passed, 0 failed
```

- **`Date`, `Time` and `Instant`** are records with rules: `Date(2026, 2, 30)` does not compile. The earlier one is less, so `<` and `sort` work.
- **An `Instant` is a moment, the same everywhere.** `Clock.now()` gives one, `now + 2.hours` is another, and `now - start` is a `Duration`.
- **The time zone is always written,** as in `now.toDate("Europe/Paris")`. A program never takes the one of its computer.

## HTTP

`httpGet`, `httpPost`, `httpPut` and `httpDelete` have the effects `Http` and `Fail[HttpError]`, and `main` needs nothing else to use them:

```korvai test
record Order(id: Int, item: String)

fun order(id: Int): Order / {Http, Fail[HttpError]} =
  httpGet("https://shop.example/orders/${id}", headers = [("Accept", "application/json")]).orBadStatus.json[Order]()

fun buy(order: Order): Boolean / {Http, Fail[HttpError]} =
  httpPostJson("https://shop.example/orders", order).status == 201

fun main() = recover({ println(order(7).item) }) { e -> println(e.message) }

test "reads an order" {
  withHttpAnswers({ request -> {
    assert(request.url == "https://shop.example/orders/7")
    jsonResponse(200, Order(7, "tea"))
  } }) {
    assert(recover({ order(7).item }) { _ -> "" } == "tea")
  }
}

test "a shop that is full" {
  withHttpAnswers({ _ -> HttpResponse(503) }) {
    assert(recover({ buy(Order(1, "tea")).toString }) { e -> e.message } == "false")
    assert(recover({ order(7).item }) { e -> e.message } == "https://shop.example/orders/7: the server answered 503")
  }
}
```

```output
ok    reads an order
ok    a shop that is full
2 passed, 0 failed
```

- **Any answer is a response,** also a 404. `response.orBadStatus` makes a failure of those that are not from 200 to 299.
- **`response.text`, `response.json[Order]()` and `response.header("Location")`** read it, and `response.body` has the `Bytes`.
- **`httpPostJson` and `httpPutJson`** take any value that has [JSON](#json). `httpPost` and `httpPut` take `Bytes`, and `httpRequest(HttpRequest("PATCH", url, headers, body))` is for everything else.
- **`e.problem` says what went wrong,** such as `NoConnection`. `e.message` is for people. `BadStatus(response)` has the whole answer, so you can read what the server says about it: `response.json[ShopError]()`.
- **After `NoConnection` it is safe to try again,** as no server got the request. After `Interrupted` and `TookTooLong` one may have it, so a POST could happen twice.
- **Don't wait in an actor** before you try again, as that holds up its mailbox. [`breaker.krv`](examples.md#breakerkrv) shows what to do instead.
- **After 30 seconds a request fails** with `TookTooLong`. That is for all of it, with the body, and `httpGet(url, timeLimit = 5.minutes)` sets another limit. Nothing is tried again by itself.
- **Redirects are followed,** but not from https to http. Another server gets neither `Authorization` nor `Cookie`, but all other headers.
- **A test has to say what the server answers,** with `withHttpAnswers`. `{ _ -> fail(NoConnection) }` is a server that is not there. `withHttpOnNetwork { ... }` asks a real one.

### A server

`serve(8080)` answers requests. The first function here is the edge, where each error becomes a response. The second says what there is, and may fail:

```korvai test
record NewOrder(item: String, count: Int) where count > 0
type ShopError = NoSuchOrder(id: String)

fun answer(request: HttpRequest): HttpResponse = recover({ shop(request) }) {
  e: ShopError -> match e { NoSuchOrder(id) -> textResponse(404, "there is no order ${id}") }
  e: Invalid[NewOrder] -> textResponse(400, e.message)
}

fun shop(request: HttpRequest): HttpResponse / {Fail[ShopError | Invalid[NewOrder]]} =
  match (request.method, request.path) {
    ("POST", ["orders"]) -> jsonResponse(201, request.json[NewOrder]())
    ("GET", ["orders", id]) -> fail(NoSuchOrder(id))
    _ -> textResponse(404, "there is nothing here")
  }

fun main() = serve(8080) { request -> answer(request) }

test "an order needs a number" {
  val response = answer(HttpRequest("POST", "/orders", body = "{\"item\": \"tea\", \"count\": 0}".toBytes))
  assert(response.status == 400)
}
```

```output
ok    an order needs a number
1 passed, 0 failed
```

- **The function that answers cannot fail.** If you forget an error, the program does not compile, as one bad request would end the server for everybody.
- **`request.path`** is a list, for `match`. `request.query` and `request.form` are maps, and `request.query.toRecord[Search]()` checks one. `request.json[NewOrder]()` reads the body.
- **Each request has its own fiber.** They share the handlers around `serve`, such as one for a database. If a client leaves, its request is cancelled and its `finally` blocks run.
- **A crash is a 500** for that client and is printed for you. The server goes on.
- **A test needs no port.** It calls `answer`, or asks it with `withHttpAnswers(answer) { ... }`.
- **Only this computer can reach it,** until you write `serve(8080, answer, host = "0.0.0.0")`.
- **It has [limits](https://github.com/CajunSystems/korvai/blob/main/docs/http.md#limits)** for large bodies, slow clients and the number of connections. When the process is asked to end, it answers what it was asked first.

[`orders-server.krv`](examples.md#orders-serverkrv) is a whole one.

## Metrics

`count` and `gauge` say what goes on in a program, for whoever runs it. `metrics()` has all of that, and what Korvai knows itself: how many actors and fibers there are, and how many messages wait for them.

```korvai test
fun sell(item: String): String / {Metrics} = {
  count("shop.orders", 1)
  "one ${item}"
}

fun answer(request: HttpRequest): HttpResponse / {Metrics} = match request.path {
  ["buy", item] -> textResponse(200, sell(item))
  ["metrics"] -> textResponse(200, metrics().toPrometheus)
  _ -> textResponse(404, "there is nothing here")
}

test "counts what was sold" {
  sell("tea")
  sell("milk")
  assert(metrics().find { m -> m.name == "shop.orders" } == Some(Metric("shop.orders", Counter, 2)))
}
```

- **Prometheus reads `/metrics`**, and Korvai opens no port for that by itself. If `korvai.mailbox.longest` grows there, an actor does not keep up, and `korvai cluster status` says which one.
- **It is an effect like any other.** `handle ... with Metrics { ... }` sends the numbers elsewhere, and nothing that counts has to change.
- **JDK Flight Recorder** hears of each actor that fails or is restarted.

[Metrics](https://github.com/CajunSystems/korvai/blob/main/docs/metrics.md) has all names, and what it costs.

## Java

A program declares what it calls of the JDK, and `korvai check` compares that with the class. Every such function has the effect `Blocking` in its row, or `Java` if it never waits for anything, which only a [list of classes](java.md) can have:

```korvai run
extern type Path = "java.nio.file.Path"
extern "java.nio.file.Path" {
  fun path(first: String, more: List[String]): Path / {Java} = "of"
  fun getParent(p: Path): Option[Path] / {Java}
}
extern "java.nio.file.Files" {
  fun readString(p: Path): String / {Blocking, Fail[JavaError]}
}

fun main() = {
  println(path("notes.txt").getParent().toString)
  println(recover({ path("no", ["such", "file"]).readString() }) { e -> "cannot read ${e.message}" })
}
```

```output
None
cannot read no/such/file
```

- The Java name stands after `=` if it is not that of the function, and `= "new"` is a constructor.
- A result that can be `null` is an `Option`; if `null` comes where none is declared, that is a panic. An exception is a failure with `Fail[JavaError]` in the row, and otherwise a panic too.
- Nothing can handle `Java` and `Blocking`, and [deterministic runs](testing.md) cannot call Java. Put it behind an effect of your own, which a test can then handle without Java:

```korvai test
extern "java.lang.System" {
  fun getProperty(name: String): Option[String] / {Java}
}

effect Computer { system(): Option[String] }

fun withComputer[A, e](body: () -> A / {Computer, Java | e}): A / {Java | e} =
  handle body() with Computer { system() -> resume(getProperty("os.name")) }

fun greeting(): String / {Computer} = match system() {
  Some(name) -> "Hello from ${name}"
  None       -> "Hello"
}

fun main() = withComputer { println(greeting()) }

test "says where it runs" {
  assert(handle greeting() with Computer { system() -> resume(Some("Linux")) } == "Hello from Linux")
}
```

```output
ok    says where it runs
1 passed, 0 failed
```

`--class-path` names the jars of [libraries](cli.md#java-libraries). [Files, HTTP and databases](calling-java.md) is a guide with two whole programs, and [Java interop](java.md) has the rest: which overload is meant, how values are converted, and what is not built yet.

## Modules

One file is one module. What is marked `pub` can be imported, and paths start from the folder of the file you run:

```korvai part
// geo/shapes.krv
pub record Point(x: Int, y: Int)
pub fun origin(): Point = Point(0, 0)
```

```korvai part
// main.krv
import geo.shapes.{Point, origin}

fun main() = println((origin() == Point(0, 0)).toString)
```

In a [project](cli.md#projects), which is a folder with a `korvai.toml`, paths start in its folder `src`, and those of a library start with its name: `import csv.write.{row}`.

A type brings its constructors along, and an effect its operations: `import orders.{Status, Stock}` is enough to use all that `Status` can be and to call what `Stock` has.

Imports come first in a file. The [standard library](library.md) needs none.

# Korvai for AI agents

Korvai is a new language, so it is probably not in your training data. It resembles Kotlin, Koka and Elixir, and copying any of them produces errors. Follow this page instead. Each rule was checked against the compiler.

## Work in this loop

1. Write or change the `.krv` file.
2. Run `korvai check --json <file>`. In a project, which has a `korvai.toml`, leave out the file here and below: that checks all of `src`. It prints a JSON list of `{file, line, column, message, fix}`, and `[]` when the file is right.
3. Apply each `fix`. It is written for the exact error. Repeat from 2 until the list is empty.
4. If the program must not do something, such as reach other machines, run `korvai check --deny Cluster <file>` with the effect for it. `korvai why Cluster <file>` shows the calls that lead to an effect. If a `var` "cannot be shared", `korvai why <var> <file>` shows how it gets to the other fiber.
5. To see how something in the library is called, run `korvai show <name>`, such as `korvai show appendText`, `List.map`, `Files` or a module of a library of the project. Don't guess a signature.
6. Run `korvai test <file>`. For concurrent code, write a `property` with `forAllSeeds` first.
7. If a seed fails, reproduce it with `korvai test --seed <n> <file>`, fix it, then run all seeds again.
8. Run `korvai fmt <file>` at the end. It does not change what the program does.

Exit code 0 means success, 1 a rejected program or failed test, 2 a wrong command. If there is no `korvai`, `curl -fsSL https://cajunsystems.github.io/korvai/install.sh | sh` puts it into `~/.korvai/bin`, which is not on the `PATH` by itself: use `~/.korvai/bin/korvai`.

## A program to start from

This passes `korvai check` and `korvai test`. It has a sum type, a match, a row, a handler and a test.

```korvai test
type Order = Tea | Coffee(shots: Int)

effect Stock {
  take(item: String): Boolean
}

fun name(o: Order): String = match o {
  Tea -> "tea"
  Coffee(n) if n > 1 -> "strong coffee"
  Coffee(_) -> "coffee"
}

fun serve(o: Order): String / {Stock, Fail[String]} =
  if take(name(o)) { "one " + name(o) } else { fail("out of " + name(o)) }

fun onlyTea[A, e](body: () -> A / {Stock | e}): A / e =
  handle body() with Stock { take(item) -> resume(item == "tea") }

fun main() =
  handle println(onlyTea { serve(Tea) })
  with e: String -> println("sorry, ${e}")

test "runs out of coffee" {
  val said = recover({ onlyTea { serve(Coffee(2)) } }) { err -> err }
  assert(said == "out of strong coffee", said)
}
```

```output
ok    runs out of coffee
1 passed, 0 failed
```

## Mistakes to avoid

| Do not write | Write | Why |
| --- | --- | --- |
| `fun f(x: Int): Int { x }` | `fun f(x: Int): Int = x` | A body always follows `=` |
| `return x` | `x` | A block's last expression is its value |
| `"n = " + n`, `"n = $n"` | `"n = ${n}"` | `+` converts nothing, and `$` needs the braces |
| `println(1 + 2)` | `println("${1 + 2}")` | `println` takes a `String` |
| `{ ...p, x: 5 }`, `{ p with x = 5 }`, `p.x = 5` | `p.copy(x = 5, y = 6)` | Records never change, and `copy` needs the names of the fields. A `type` with several constructors has no `copy` |
| `xs[0]`, `xs[i]` | `xs.first`, `xs.get(i)` | `[ ]` is for types and list literals. Both give an `Option`, as there may be no such item |
| `x :: rest`, `[x, *rest]`, `[x, ...rest]` | `[x, ..rest]` | In patterns only, and the rest comes last. To build a list, use `rest.prepend(x)` |
| `xs + ys`, `[x] + xs` | `xs.concat(ys)`, `xs.prepend(x)` | `+` is not for lists |
| `xs.sortWith { a, b -> ... }`, `sortByDescending` | `xs.sortBy { x -> (x.day, -x.size) }` | The key is an `Int`, `Double`, `String`, `Duration`, `Date`, `Time` or `Instant`, or a tuple of these |
| `fun Point.up(): Point` | `fun up(p: Point): Point`, and then `p.up()` | Every function can be called as a method of its first argument |
| `for`, `while` | `xs.forEach { x -> ... }`, `fold`, or tail recursion | There are no loops |
| `try { } catch { }` | `recover({ ... }) { err -> ... }`, or `handle { ... } with x: StoreError -> ...` | Failure is the effect `Fail` |
| `handle { handle { ... } with A { ... } } with B { ... }` | `handle { ... } with A { ... } with B { ... }` | One `handle` can have several parts |
| `null`, `x ?: 0`, `x.getOrElse(0)` | `Option`: `Some(x)`, `None`, and `x.orElse { 0 }`, also with `fail(...)` in it | There is no null. The block only runs for `None` |
| `if timeout(1.second) { f() } == None { }` | `if (timeout(1.second) { f() }) == None { }` | In the head of `if` or `match`, `{ f() }` is taken for the body. `match xs.find { x -> x > 1 } { ... }` works, and `korvai fmt` adds the parentheses |
| `(x) => x + 1`, `fn`, `lambda`, `{ (x) -> x + 1 }` | `{ x -> x + 1 }` | One syntax for function values |
| `pairs.map { p -> p._1 }`, `p.0`, `pairs.map { a, b -> a }` | `pairs.map { (a, _) -> a }` | Tuples have no fields. A pattern takes them apart |
| `val f: () -> Int = { 1 }`, or `{ 1 }` as a result | `({ 1 })` | After `=` or `->` and as a statement, braces are a block. Parentheses make them a function without arguments |
| `fun f[A](x: A): String = x.toJson.toText` | `fun f[A: Json](x: A): String = x.toJson.toText` | A generic function has to say that its `A` has JSON |
| `record User(id: Int as "user-id")` | `record User(id as "user-id": Int)` | The name for JSON is next to that of the field. There are no annotations |
| `class`, `interface`, `object` | `record`, `value`, `type`, `effect` | There are no classes |
| `/* ... */` | `// ...` | One kind of comment |
| `1 + 2.0` | `1.toDouble + 2.0` | No conversion of numbers |
| `2 * 5.seconds`, `d1 / d2` | `5.seconds * 2`, `d1.toMillis / d2.toMillis` | A duration comes first, and is multiplied or divided by an `Int` |
| `Int?`, `List<Int>` | `Option[Int]`, `List[Int]` | Types take square brackets |

## Rows

- A function with a result type and no row is pure: `fun f(): Int = ...` can't print, fail or send.
- A function value that uses a `var` from outside itself has the effect `Mutation`. Say so in the types that it goes to: `record Button(run: () -> Unit / {Mutation})`, and with parentheses as a result, `fun counter(): (() -> Int / {Mutation})`. A `var` that stays inside a function is in no row.
- Write the row after the result type: `: Int / {Fail[String], Clock}`. Order doesn't matter.
- In a private function, write `/ _` for the row if it has effects: `fun load(id: Int): Order / _ = ...`. The compiler infers them. No row still means pure, so leave it out where there are none. In an actor, `Actor[Msg]` says what `receive()` gives, so with `/ _` write `val m: Msg = receive()` or `match receive() { ... }`. Leave out the result type and the row together to have both inferred.
- A `pub` function writes its result type and its whole row. For a long one, write `/ _`, run `korvai check`, and paste the row from the `fix`.
- A row holds one `Fail`, with all types of errors in it: `Fail[ConfigError | StoreError]`, never `{Fail[A], Fail[B]}`. A function that calls two layers has the errors of both. Don't wrap them in a type of its own.
- Handle an error where something can be done about it, with a case for its type, on lines of their own: `recover({ ... }) { x: StoreError -> ... }`. The others pass and stay in the row. At the edge, such as `main` or an HTTP handler, write a case for each and no `_`, so that a new error does not compile until it has an answer. `{ e -> ... }` without a type works only if there is one type.
- Make one type with `mapFail({ ... }) { x: A -> ...; ... }` only at the border of a library that others use. Its function needs a case for each type. See [errors.md]({{site}}/errors.md).
- A function that takes a function is usually generic in its effects: `fun f[A, e](body: () -> A / e): A / e`.
- Handling an effect removes it from the row. `main`, `test` and `property` handle the built-in effects. Only `main` handles `Cluster`, and `Network` exists only inside `Runtime.deterministic(seed).cluster(...)`.

## Handlers

- Handle every operation of the effect, or the checker rejects it.
- If the body of a handler starts an actor or fiber that uses the effect, put `scope { ... }` inside the handler: `handle scope { ... } with Log { ... }`. It has to end before the handler does.
- Call `resume(value)` once to go on, or not at all to give up. For a `Unit` operation it is `resume(())`.
- When a clause does more than one thing, use a block: `put(n) -> { s = n; resume(()) }`.
- A handler does not get what a callback does, unless the callback's type names the effect: `f: () -> A / {Log | e}` to handle its `Log`, and `f: () -> A / e` to leave it to the caller. The same goes for `Fail` and `recover`. "This handler gets nothing" means that the type should name it.
- An operation that can fail gives back a function that fails, and a function around it calls that: `effect Model { answer(p: String): (() -> String / {Fail[ModelError]}) }` with `fun complete(p: String): String / {Model, Fail[ModelError]} = (answer(p))()`. The clause is `answer(p) -> resume({ fail(Down) })` or `resume({ "text" })`. Don't write `fail(Down)` in the clause itself: that ends the whole `handle`, and a `recover` around the operation never sees it, even if the operation has `Fail` in its row.
- Two effects with an operation of the same name need the effect's name in front: `State.get()`.

- One `handle` can have several `with` parts, for errors (`with x: StoreError -> 0`) and effects (`with Log { ... }`). Each is around all that is above it, so what a part performs goes to those below: put `with Log` after the parts that log. An answer that is a `handle` itself needs braces.
- `main` has to handle every error, with a part or a case for each. Only if the program is meant to end with an error, write it in the type: `fun main(): Unit / {Console, Fail[StoreError]}`.
- To handle one error of a callback and leave the others to the caller, name it: `f: () -> A / {Fail[StoreError] | e}`.

## Imports

- `import shop.orders.{Order, Stock, total}` at the top of a file takes what is `pub` in `shop/orders.krv`. In a project, paths start in `src`. What is in [library.md]({{site}}/library.md) needs no import.
- A type brings its constructors along and an effect its operations. Import `Stock`, never `take` from it.

## Concurrency

- `fork` only works inside `scope { }`, which must not end with the `Task`: join it, or end with `()`.
- A `var` can't be used in the body of `fork` or `spawn`. Copy it to a `val` first, or keep the state in an actor's arguments.
- An actor loops by calling itself with its new state: `Inc(k) -> counter(n + k)`.
- Durations are methods of `Int`: `100.millis`, `1.second`, `30.minutes`, `2.hours`. There are no days: `date.plusDays(1)`.
- `Clock.now()` is an `Instant`: `now - start` is a `Duration`, `now.toDate("Europe/Paris")` a `Date`, and `now.sinceEpoch.toMillis` an `Int`. The time zone is always written.
- `readLine()` gives an `Option`, and `None` at the end of the input. `loop { readLine() }` would never end there.
- Durations, dates and instants stop at their longest, first or last value and do not panic. `Int` wraps around. `"NaN".toDouble` and `"1e999".toDouble` are `None`; for a `Double` that you have computed, ask `x.isFinite` before you put it into JSON.
- `Date(2026, 12, 30)`, `Time(14, 5)`, `"2026-12-30".toDate` (an `Option`), `date.format("MM/dd/yyyy")`, `date.plusMonths(1)`, `date.daysUntil(other)`. `<` and `sort` work.
- `ask(ref, { r -> Get(r) }, 1.second)` puts `Fail[AskError]` in the row.
- `ask` fails with `TimedOut` or `Gone(reason)`; `sendWithin` fails with `Timeout`. `lookup` gives `Found(ref)`, `NotFound` or `OtherType(node)`.
- `par(xs, { x -> ... }, atMost = 20)` runs no more than 20 at the same time. Use it for requests, files and databases. Without `atMost` all run at once.
- `timeout(d) { ... }` gives an `Option` and doesn't fail. `race([{ ... }, { ... }])` goes to the first function to end, also if it fails.
- `recover` doesn't catch panics, such as division by zero. Check before dividing. What is known to go wrong does not compile: `n / 0`, `text.matches("(a")`, `exit("no", 256)`, also with a `val` that is such a constant.
- Top-level `val`s can use each other in any order, as functions can.
- In `forAllSeeds`, make up inputs with `Gen.int(from, to)`, `Gen.bool()`, `Gen.oneOf(xs)`, `Gen.string(max)` and `Gen.list(max) { ... }`, not with `Random`: a failure is then reported with the simplest inputs.
- Don't `sleep` in tests to wait for something. Use `Runtime.deterministic(seed).run { }`, where time is virtual.

```korvai test
type Msg = Add(n: Int) | Total(replyTo: Ref[Int])

fun sum(n: Int): Unit / {Actor[Msg], Actors} = match receive() {
  Add(k) -> sum(n + k)
  Total(r) -> { send(r, n); sum(n) }
}

property "every message counts" {
  forAllSeeds(200) { seed ->
    Runtime.deterministic(seed).run {
      val s = spawn("sum") { sum(0) }
      par([1, 2, 3]) { k -> send(s, Add(k)) }
      assert(ask(s, { r -> Total(r) }, 1.second) == 6)
    }
  }
}
```

```output
ok    every message counts
1 passed, 0 failed
```

## JSON

- `text.parseJson[Order]` gives a record, list or map, with `Fail[Invalid[Order]]` in the row: `e.message` has one line for each problem. `order.toJson.toText` makes the text. Don't write a parser or map fields by hand.
- `names.zip(cells).fold(emptyMap(), { m, (k, v) -> m.put(k, v) }).toRecord[Order]()` does the same for texts, such as a line of CSV: `"3"` becomes an `Int`, `""` a `None`, and all that is wrong comes at once, with its field.
- It works for `Int`, `Double`, `String`, `Boolean`, `Date`, `Time`, `Instant`, `List`, `Map[String, A]`, `Option`, records, values and types with constructors of these, and `Json`. Not for tuples or `Duration`.
- `type Status = Open | Done(at: Int)` is `"Open"` and `{"type":"Done","at":1}`. That is right for what a program stores for itself. If you rename a constructor or a field that is stored, keep the old name with `as`, or the old JSON cannot be read. For an API, look at its JSON first, as nothing warns if the names differ: `type Status = Open as "open" | Done(at as "finished-at": Int) as "done"`, and `record User(id as "user-id": Int)`. `as` comes after the fields of a constructor, but before the `:` of a field.
- If each constructor is an object in the JSON of the API, write `by` with the name of the field that tells them apart, also if that is `type`: `type Event by "type" = Ping as "ping" | Delta(text: String) as "delta" | Other(json: Json) as _`. `as _` takes kinds that are not known yet; without it one of them makes all of `parseJson` fail.
- The type has to be known at the call. A generic function says that it needs that: `fun save[A: Json](key: String, x: A)` can use `x.toJson` and `text.parseJson[A]`, and is called as usual. One that calls it with its own `A` has to say `[A: Json]` too. Don't pass functions that read and write the JSON. `[A: Json]` is only for functions, and in them `Option[A]` has no JSON.
- `type_` is the field `type` of the JSON.

## Rules

- Say what a good value is where its type is declared, and don't write functions such as `validate`: `value Email(text: String) where text.isEmail else NotAnEmail`, with `type EmailError = NotAnEmail`. After `else` comes a value of a type of yours, never a string, and all rules of a record give the same type. Without `else` the error is `Broken(rule)`. A record can have several `where`. `text.matches("[A-Z]{2}-[0-9]{4}")` checks any other form, always against all of the text.
- `Email(input)`, `e.copy(...)` and `parseJson` then perform `Fail[Invalid[T]]`, where `T` is what was to be made. `Email("a@b.c")` with only constants does not, as the compiler checks it.
- If a function reads two things, its row has both: `Fail[Invalid[Order] | Invalid[Prices]]`. Write a case for each in `recover`, as one is the mistake of the user and the other one yours; `x: Invalid[Any] -> ...` takes all that are left, and `{ e -> ... }` without a type works for one alone.
- An `Invalid` has errors of many types: `e.errors[EmailError]` is a `List[EmailError]` to `match` on, and `e.message` has all of them for people.
- For a form write `fun text(p: Problem[Signup]): String = match p.error { x: EmailError -> ...; x: BuiltinError -> p.message }` without `_`: it covers each error of a `Signup` and what is in it, or it does not compile, and a case for any other type does not compile either. For all of the program take a `Problem[Any]`, which `p.any` makes. `RuleError` is an open type, to which each `else` adds its own; the program cannot make one. `BuiltinError` is what Korvai gives itself: `Broken(rule)` without `else`, `MissingField`, `Expected(what, found)` (also for a day or time that does not exist), `Unreadable(reason)`. Where only one type matters, end with `_`.
- A `value` has exactly one field and is just that field in JSON. Use one for each kind of id: `value UserId(id: Int)`.
- All rules are asked. One that panics is broken, so a rule can count on another: with `where n != 0 else Zero where 10 / n > 2 else Small`, 0 gives just `Zero`. If no other rule is broken, it is `Broken("10 / n > 2: division by zero")`. Rules are pure and only look at the fields.

## Arguments, environment and files

- `args(): List[String]` and `env(name): Option[String]` have the effect `Env`. Take arguments apart with `match args() { [path] -> ...; _ -> exit("usage: ...", 2) }`. `exit(message)` prints to the error stream and ends the program with code 1. It is `fail(Exit(message, code))`, so whoever calls it has `Fail[Exit]` in the row, and only `main` need not handle it. Don't declare `System.getenv`.
- When Ctrl-C, Docker or Kubernetes ask the program to end, it is cancelled and its `finally` blocks run. To finish work first, `main` calls `waitForStop()` (effect `Shutdown`), which returns then, and not an endless loop with `Clock.sleep`. `serve` returns by itself.
- `count("shop.orders", 1)` and `gauge("shop.open", n)` have `Metrics`, which `main` and tests handle. `metrics()` lists them all with those of the runtime, such as `korvai.mailbox.longest`; serve `textResponse(200, metrics().toPrometheus)` at `/metrics`. Never put an id or what a user sends into a name. Don't write an actor just to count.
- `readText(path)`, `writeText`, `appendText` and `listFolder` have `Files` and `Fail[FileError]`. `e.message` is for people, `e.problem` for a `match`. They don't make the folder: `createFolder(path)` does, with those above it. `replaceText(path, text)` replaces a file so that a power cut leaves the old text or the new one, and `syncFile(path)` waits until a file is on the disk: do that before an effect that must not happen twice. `syncFile` has `Sync` in its row and not `Files`, `replaceText` has both, and a test with `forAllPowerCuts { disk -> ... disk.untilCut { ... } ... disk.afterCut { ... } }` tries all cuts.
- In tests: `withEnv(emptyMap().put("PORT", "80"), args = ["a.csv"]) { ... }` and `withFilesInMemory(emptyMap().put("a.csv", "x".toBytes)) { ... }`.

## HTTP

- `httpGet(url, headers = [("Accept", "text/csv")])`, `httpDelete`, `httpPost(url, bytes)`, `httpPut` and `httpPostJson(url, value)` give an `HttpResponse`, with `Http` and `Fail[HttpError]` in the row. Anything else: `httpRequest(HttpRequest("PATCH", url, headers, body))`. `main` needs no handler and no Java.
- A 404 is a response and not a failure. Write `httpGet(url).orBadStatus.json[Order]()` if only 200 to 299 will do. It fails with `BadStatus(response)`, whose `response.json[ApiError]()` reads the error of the server and can itself fail. `.text` and `.header(name)` are there too.
- A request fails with `TookTooLong` after 30 seconds, body included. For more or less: `httpGet(url, timeLimit = 5.minutes)`. What fails is not tried again by itself, but for a GET or HEAD that lost its connection because of another request. A POST may only be sent again after `NoConnection`: after `Interrupted` or `TookTooLong` the server may have it.
- In tests: `withHttpAnswers({ request -> jsonResponse(200, value) }) { ... }`. For a server that is not there: `withHttpAnswers({ _ -> fail(NoConnection) }) { ... }`.

- A server: `fun main() = serve(8080) { request -> answer(request) }`. `answer` gives an `HttpResponse` for every request and cannot fail: it has a `recover` with a case for each error around a function that is a `match (request.method, request.path) { ("GET", ["orders", id]) -> jsonResponse(200, order(id)); _ -> textResponse(404, "...") }`. There is no router to look for.
- `request.json[NewOrder]()`, `request.query`, `request.form` and `request.header(name)` read a request. Put handlers, such as for a database, around `serve`. Tests call `answer(HttpRequest("GET", "/orders/1"))` and open no port. In a container it needs `host = "0.0.0.0"`.

## Calling Java

Declare what you call, with Korvai types; [calling-java.md]({{site}}/calling-java.md) has declarations for JDBC to copy. Files and HTTP need none. `korvai check` compares it with the class.

- Every such function has `Blocking` in its row, or `Java` if it never waits for anything: `korvai check` allows that for classes like `Math`, `String`, `StringBuilder`, collections and `java.time`. It also has `Fail[JavaError]` if the method throws a checked exception. No type parameters and no other effects.
- A result that can be `null` is an `Option`. Without it, `null` is a panic.
- A number that is too large for an `int` is a `JavaError` if the function has `Fail[JavaError]`, and a panic if not.
- Only `Int`, `Double`, `Boolean`, `String`, `Duration`, `Bytes`, `Unit`, `Option`, `List`, `Map` and `extern` types go in and out. No functions, records or tuples.
- A new project: `korvai new <folder>`, or `korvai new --library <folder>`. Do not write `korvai.toml` from nothing.
- A library of Korvai: `korvai add <repository>` writes it into `korvai.toml`. Never write a commit there yourself.
- For a library of Java, `korvai add com.h2database:h2` writes its jar into `korvai.toml`, and says what else it needs; add that too. Never write a hash there yourself. A jar on the disk goes below `[java]` as `h2 = { file = "lib/h2.jar" }`. Without a project, give every command `--class-path` with its jar and those of what it needs: `korvai check --class-path 'lib/*' app.krv`.
- `Java` and `Blocking` cannot be handled, and a deterministic run cannot call Java. Put it behind an effect of your own, which tests handle.

## Do not use what is not there

These appear in the draft spec or in similar languages, and are not built: `Channel`, `use`, functions of Korvai that Java calls back, a real `Net` effect (`examples/chat.krv` declares its own), a package manager, and a REPL. If a function isn't in [library.md]({{site}}/library.md), it doesn't exist; write it.

## Where to look

- [tour.md]({{site}}/tour.md): the whole language, with examples that compile
- [testing.md]({{site}}/testing.md): seeds, virtual time and simulated clusters, to find races and deadlocks
- [errors.md]({{site}}/errors.md): several errors in one row, layers, and when to make one type
- [calling-java.md]({{site}}/calling-java.md): files, HTTP and databases
- [java.md]({{site}}/java.md): all that can be declared to call Java, and how Java calls Korvai
- [library.md]({{site}}/library.md): every built-in signature
- [examples.md]({{site}}/examples.md): complete programs
- [cli.md]({{site}}/cli.md): commands, options, exit codes
- [semantics.md]({{site}}/semantics.md): what is guaranteed on failure, cancellation and restart
- [cluster.md]({{site}}/cluster.md): guarantees between nodes
- [llms-full.txt]({{site}}/llms-full.txt): everything in one file

To keep these rules in a project, run `korvai agents` in its folder. It adds this page to `AGENTS.md`, and a line to `CLAUDE.md` that includes it, and keeps what else is there. Run it again when korvai is updated.

# Layering errors

An error goes up. It starts in the function where something went wrong, and goes to the one that called it, and on, until a function has a case for it. The row says which errors can still come out of a function, so you see how far each one gets.

Here is a shop with four functions, each calling the one below, and how far each error gets:

{{motion layers}}

This page builds that shop. There are only three things to learn:

| You write | It means |
| --- | --- |
| `Fail[A \| B]` | An `A` or a `B` can come out of here |
| `x: A -> ...` in `recover`, or `with x: A -> ...` | An `A` ends here. Everything else goes on up |
| `Invalid[Order]` | What came in was no `Order`, and here is all that was wrong with it |

## Say what can go wrong

An error is a `type` of your own, and `fail` starts it on its way. A function that calls two others can fail with the errors of both, and its row has them with a `|` in between. Nothing is wrapped:

```korvai run
type ConfigError = Missing(key: String) | NotANumber(key: String)
type StoreError = Full(size: Int)

fun number(config: Map[String, String], key: String): Int / {Fail[ConfigError]} =
  config.get(key).orElse { fail(Missing(key)) }.toInt.orElse { fail(NotANumber(key)) }

fun save(items: List[Int], item: Int, size: Int): List[Int] / {Fail[StoreError]} =
  if items.size >= size { fail(Full(size)) } else { items.append(item) }

// It calls both, so both can come out
fun start(config: Map[String, String]): List[Int] / {Fail[ConfigError | StoreError]} =
  save([], 7, number(config, "size"))

// It has a case for each, so nothing comes out
fun show(config: Map[String, String]): String =
  recover({ "saved ${start(config)}" }) {
    x: ConfigError -> match x {
      Missing(key)    -> "set '${key}'"
      NotANumber(key) -> "'${key}' is not a number"
    }
    x: StoreError -> match x { Full(size) -> "no room for more than ${size}" }
  }

fun main() = {
  println(show(emptyMap()))
  println(show(emptyMap().put("size", "ten")))
  println(show(emptyMap().put("size", "0")))
  println(show(emptyMap().put("size", "3")))
}
```

```output
set 'size'
'size' is not a number
no room for more than 0
saved [7]
```

- **The order in the row does not matter,** and each type is there once.
- **A function that is not `pub` can write `/ _` for its row.** The compiler finds the errors by itself.
- **With one type of error, a case needs no type:** `recover({ ... }) { e -> ... }`. With more there is a case for each, and `_ -> ...` as the last one takes all that are left.

## Handle one, let the others pass

This is the shop from the picture. `total` is at the bottom, and three things can go wrong in it. `available` can help with one of them: it leaves out what is sold out. It has no case for the other two, so they stay in its row:

```korvai run
type OrderError = SoldOut(sku: String)

record Line(sku: String, qty: Int)
record Order(lines: List[Line])
record Prices(all: Map[String, Int])

fun total(o: Order): Int / {Files, Fail[OrderError | FileError | Invalid[Prices]]} = {
  val prices = readText("prices.json").parseJson[Prices]
  o.lines.fold(0, { sum, l -> sum + prices.all.get(l.sku).orElse({ fail(SoldOut(l.sku)) }) * l.qty })
}

// One error ends here, and two pass
fun available(o: Order): Int / {Files, Fail[FileError | Invalid[Prices]]} =
  recover({ total(o) }) {
    x: OrderError -> match x {
      SoldOut(sku) -> available(o.copy(lines = o.lines.filter({ l -> l.sku != sku })))
    }
  }

// Reading the order adds one
fun checkout(body: String): Int / {Files, Fail[FileError | Invalid[Prices] | Invalid[Order]]} =
  available(body.parseJson[Order])

// The edge. All that are left end here
fun reply(body: String): String / {Files, Console} =
  recover({ "200 ${checkout(body)} cents" }) {
    x: FileError       -> sorry("cannot read ${x.path}")
    x: Invalid[Prices] -> sorry(x.message)
    x: Invalid[Order]  -> "400 ${x.message}"
  }

fun sorry(reason: String): String / {Console} = { println("log: ${reason}"); "500 please try again later" }

fun main() = withFilesInMemory(emptyMap()) {
  val order = "{\"lines\": [{\"sku\": \"tea\", \"qty\": 2}, {\"sku\": \"jam\", \"qty\": 1}]}"
  println(reply(order))
  recover({
    writeText("prices.json", "{\"all\": {\"tea\": \"free\"}}")
    println(reply(order))
    writeText("prices.json", "{\"all\": {\"tea\": 300}}")
    println(reply(order))
    println(reply("{\"lines\": [{\"sku\": \"tea\"}]}"))
  }) { e -> println("cannot write ${e.path}") }
}
```

```output
log: cannot read prices.json
500 please try again later
log: all.tea: expected Int, found "free"
500 please try again later
200 600 cents
400 lines[0].qty: this is missing
```

Read the rows from the bottom to the top, and you have the picture again: three errors come out of `total`, two out of `available`, three out of `checkout` and none out of `reply`.

The two `Invalid`s have different names for a reason. A broken order is the mistake of the customer, who gets a 400 and is told what to change. A broken price list is ours, so it goes to the log, and the customer gets a 500.

**You can't forget one.** Leave out the case for `Invalid[Prices]`, and the compiler says what gets out:

```korvai error
record Order(id: Int)
record Prices(all: Map[String, Int])

fun checkout(body: String, prices: String): Int / {Fail[Invalid[Order] | Invalid[Prices]]} =
  body.parseJson[Order].id + prices.parseJson[Prices].all.size

fun reply(body: String, prices: String): String =
  recover({ "200 ${checkout(body, prices)}" }) {
    x: Invalid[Order] -> "400 ${x.message}"
  }
```

```output
demo.krv:8:3: error: this recover, which has no case for Invalid[Prices], performs Fail[Invalid[Prices]], but 'reply' must be pure
 8 |   recover({ "200 ${checkout(body, prices)}" }) {
   |   ^
   = fix: add Fail[Invalid[Prices]] to the row of 'reply', write / _, or handle it here
```

To handle only some errors of one type, look into it and `fail` again with the others:

```korvai part
fun numberOr(config: Map[String, String], key: String, default: Int): Int / {Fail[ConfigError]} =
  recover({ number(config, key) }) { e -> match e {
    Missing(_) -> default
    other      -> fail(other)
  } }
```

If the reason doesn't matter, make it an `Option`: `recover({ Some(number(config, "size")) }) { _ -> None }`.

## Handle errors and effects together

An error is an effect: a function performs it, its row says so, and somebody outside handles it. So `handle` takes errors too, with a `with` for each thing that it takes:

```korvai run
effect Log { log(line: String): Unit }

record Order(item: String, qty: Int) where qty > 0
type StoreError = Full(size: Int)
record Answer(code: Int, text: String)

fun save(o: Order): Unit / {Fail[StoreError]} = if o.qty > 100 { fail(Full(100)) }

fun reply(body: String): Answer / {Console} =
  handle {
    val order = body.parseJson[Order]
    log("got ${order.qty} ${order.item}")
    save(order)
    Answer(200, "saved")
  }
  with x: Invalid[Order] -> { log("bad order"); Answer(400, x.message) }
  with x: StoreError     -> Answer(503, "try again later")
  with Log { log(line) -> { println("log: ${line}"); resume(()) } }

fun main() = {
  println("${reply("{\"item\": \"tea\", \"qty\": 2}")}")
  println("${reply("{\"item\": \"tea\"}")}")
  println("${reply("{\"item\": \"tea\", \"qty\": 500}")}")
}
```

```output
log: got 2 tea
Answer(200, "saved")
log: bad order
Answer(400, "qty: this is missing")
log: got 500 tea
Answer(503, "try again later")
```

**Each part is around all that is above it.** What the body does goes down until a part takes it, and so does what a part does itself:

{{motion parts}}

That is why the first part can call `log`. The order matters for this: put `with Log` first, and the `log` in the part for `Invalid[Order]` has nobody below that takes it, so it is in the row of `reply`.

- **`with x: A -> ...`** takes the errors of type `A`. `with _ -> ...` takes all that are left.
- **All parts give the same type,** here `Answer`.
- **What no part takes stays in the row,** as ever.
- **An answer that is a `handle` itself needs braces,** or the parts after it belong to that one.

### Or recover?

Both do the same with an error that comes out of the body. They differ in where an error goes that comes out of a case:

| | `recover` | `with` |
| --- | --- | --- |
| **Is for** | Errors | Errors and effects |
| **The cases are** | Side by side. One of them runs, and that is all | Below each other. What one of them does goes to those below |
| **An error out of a case goes** | To whoever called | To the parts below, and then to whoever called |
| **Use it** | For one or two errors in the middle of a function | At an edge, where everything ends, or if there are effects to handle as well |

## What nobody handles

An error goes up until something takes it. If nothing does, it gets to `main`, and there the compiler stops it:

```korvai error
type StoreError = Full(size: Int)

fun save(qty: Int): Unit / {Fail[StoreError]} = if qty > 100 { fail(Full(100)) }

fun main() = {
  save(500)
  println("saved")
}
```

```output
demo.krv:5:1: error: nothing handles StoreError, which 'main' can fail with
 5 | fun main() = {
   | ^
   = fix: add a case: handle { ... } with x: StoreError -> ..., or write fun main(): Unit / {Fail[StoreError], Console} to end the program with it
```

To end the program because of an error, `exit("there is no room for more")` in a case of `main` says so on the error stream and [gives a code that is not 0](tour.md#arguments-and-environment-variables). For a small script it can do to name the error in the type of `main`. The program then ends with `uncaught failure: Full(100)`. In a `test` there is nothing to write: an error that nobody handles fails the test.

## Functions that take a function

A handler gets the errors of its own code, and those that the type of a callback names. All others go to the caller, who knows what they mean:

```korvai run
type StoreError = Busy | Full
type OrderError = SoldOut(item: String)

// It is about StoreError. Whatever else f does is in e
fun retry[A, e](times: Int, f: () -> A / {Fail[StoreError] | e}): A / {Fail[StoreError] | e} =
  if times <= 1 { f() } else { handle f() with _: StoreError -> retry(times - 1, f) }

fun buy(item: String): String / {Console, Fail[StoreError | OrderError]} = {
  println("buying ${item}")
  if item == "jam" { fail(SoldOut(item)) } else { fail(Busy) }
}

fun show(item: String): String / {Console} =
  handle retry(3, { buy(item) })
  with x: StoreError -> "gave up: ${x}"
  with x: OrderError -> "no: ${x}"

fun main() = { println(show("tea")); println(show("jam")) }
```

```output
buying tea
buying tea
buying tea
gave up: Busy
buying jam
no: SoldOut("jam")
```

`retry` tries again after a `StoreError`. It never sees the `SoldOut`, and has not heard of `OrderError`.

## Look into an Invalid

`x.message` is enough for a log. To give each mistake an answer of your own, look inside. An `Invalid` has a `Problem` for everything that was wrong, with the place and the error:

{{motion invalid}}

An error in a `Problem` comes from one of two sides:

- **Yours** is what you wrote after `else` in a [rule](tour.md#rules), here `NotAnEmail` and `TooMany(10)`.
- **`BuiltinError`** is what Korvai finds without any rule of yours: a field is missing, there is a text where a number should be, or a rule has no `else`.

`p.error` can be of any of these types, and that is what `RuleError` says: "one of the errors that the rules can give". A `match` on it has a case for each type:

```korvai run
type EmailError = NotAnEmail
type QtyError = TooFew | TooMany(most: Int)

value Email(text: String) where text.isEmail else NotAnEmail
value Qty(n: Int)
  where n > 0 else TooFew
  where n <= 10 else TooMany(10)

record Line(sku: String, qty: Qty)
record Order(email: Email, lines: List[Line])

// Just what can be wrong with an Order, or with something in it
fun text(p: Problem[Order]): String = match p.error {
  x: EmailError   -> "this is no email address"
  x: QtyError     -> match x { TooFew -> "at least one, please"; TooMany(most) -> "${most} at most" }
  x: BuiltinError -> p.message
}

fun check(body: String): String =
  recover({ "thank you, ${body.parseJson[Order].email.text}" }) {
    x: Invalid[Order] -> x.problems.map({ p -> "${p.at}: ${text(p)}" }).join("\n")
  }

fun main() =
  println(check("{\"email\": \"ann\", \"lines\": [{\"sku\": \"tea\", \"qty\": 50}, {\"qty\": 1}]}"))
```

```output
email: this is no email address
lines[0].qty: 10 at most
lines[1].sku: this is missing
```

The compiler knows the rules of `Order`, so it knows which cases there have to be. Add a field with a rule of its own, and `text` does not compile until it has an answer for that too. The rows of the shop stay as they are.

## One type for a library

Between the layers of one program, let errors pass as they are. At the border of a library that is too much: its users would see how it works inside, and their rows would change with it. There, make one type of your own, and turn what comes from below into it with `mapFail`:

{{motion border}}

```korvai run
type StockMsg = Count(item: String, replyTo: Ref[Int])
pub type StockError = NoAnswer | SoldOut(item: String)

pub fun count(stock: Ref[StockMsg], item: String): Int / {Actors, Fail[StockError]} = {
  val n = mapFail({ ask(stock, { r -> Count(item, r) }, 1.second) }) { _ -> NoAnswer }
  if n == 0 { fail(SoldOut(item)) } else { n }
}

fun main() = {
  // It answers once and then ends.
  val stock = spawn("stock") { match receive() { Count(_, r) -> send(r, 0) } }
  println(recover({ "${count(stock, "tea")}" }) { e -> "${e}" })
  println(recover({ "${count(stock, "tea")}" }) { e -> "${e}" })
}
```

```output
SoldOut("tea")
NoAnswer
```

`mapFail(body, f)` runs `body`, and if that fails with `e`, the whole fails with `f(e)`. With several types, `f` needs a case for each: only `recover` lets errors pass.

## When time runs out

A `timeout` that cuts something off is no error, and neither is a fiber that is cancelled. No `recover` sees that. The code just ends there, and only its `finally` blocks run. So whatever comes after the request in this `look` is lost if the limit is first:

```korvai run
record Customer(name: String)
type Metric = Found | Lost

fun look(phone: String): Option[Customer] / {Http, Fiber, Clock, Console} = {
  val found = timeout(2.seconds) {
    recover({ Some(httpGet("https://crm.example/${phone}").orBadStatus.json[Customer]()) }) { e -> { println("in the body: ${e.message}"); None } }
  }
  match found {
    Some(Some(c)) -> { count(Found); Some(c) }
    _ -> { count(Lost); None }   // an error, or no time left
  }
}

fun count(m: Metric): Unit / {Console} = println("${m}")

fun main() = Runtime.deterministic(seed = 1).run {
  withHttpAnswers({ request -> {
    if request.url.contains("slow") { Clock.sleep(1.minute) }
    if request.url.contains("gone") { fail(NoConnection) }
    jsonResponse(200, Customer("Ada"))
  } }) {
    ["1", "gone", "slow"].forEach { phone -> { look(phone); () } }
  }
}
```

```output
Found
in the body: https://crm.example/gone: no connection
Lost
Lost
```

- **Count and log where `timeout` gives its result.** There, nothing gets lost: `None` is a failure too. The slow request above never came to the line in the body.
- **`finally` is for cleaning up:** what has to happen however the block ends, such as giving back a connection.
- **Two limits don't help.** If the request has a `timeLimit` a little below the `timeout`, sometimes the one is first and sometimes the other.

## Which one do I need?

| I want to | Write |
| --- | --- |
| Say that something went wrong | `fail(SoldOut(sku))` |
| Leave an error to whoever calls me | Nothing. It is in the row |
| Handle one error, and let the others pass | `recover({ ... }) { x: OrderError -> ... }` |
| Handle errors and effects in one place | `handle { ... } with x: OrderError -> ... with Log { ... }` |
| Answer all of them, as the edge does | `recover` or `handle` with a case for each type, and no `_`, so that a new error does not compile until it has an answer |
| Go on without a result | `recover({ Some(...) }) { _ -> None }` |
| Give each mistake in the input its own text | `match p.error`, with a case for each type |
| Do something however it ends | `try { ... } finally { ... }` |
| Hide what is below, as a library does | `mapFail({ ... }) { ... }` |

## What to keep in mind

- **A bug is not an error.** Division by zero is a panic, which `recover` and `mapFail` don't see. Don't make a case for it.
- **An actor doesn't have to handle everything.** Let it fail, and its supervisor starts it again. Its `decide` gets the error, and needs a case for each type or `_`.
- **A fiber fails into its scope.** A `recover` around the `fork` never sees that, so it does not compile if it has a case for such an error. Put it inside the fiber, or around the `scope`.
- **Don't handle what you can't help.** A case that turns an error into a text tells the edge less than the error did. Leave it in the row.

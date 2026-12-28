# Layering errors

Each part of a program has errors of its own. This page shows how to put the parts together, so that whoever handles an error sees one type with everything that can go wrong.

A row holds one `Fail`, so a function fails with one type of error. The reasons are in the [design notes](spec-review.md). What follows is what to do with it.

## One type for each layer

A layer is a group of functions that fail with the same type. Here one reads settings, one stores things, and `start` uses both:

```korvai run
// Settings
type ConfigError = Missing(key: String) | NotANumber(key: String, value: String)

fun number(config: Map[String, String], key: String): Int / {Fail[ConfigError]} =
  match config.get(key) {
    None       -> fail(Missing(key))
    Some(text) -> match text.toInt {
      None    -> fail(NotANumber(key, text))
      Some(n) -> n
    }
  }

// Storage
type StoreError = Full(size: Int)

fun save(items: List[Int], item: Int, size: Int): List[Int] / {Fail[StoreError]} =
  if items.size >= size { fail(Full(size)) } else { items.append(item) }

// The program, which uses both
type AppError = Config(error: ConfigError) | Store(error: StoreError)

fun start(config: Map[String, String]): List[Int] / {Fail[AppError]} = {
  val size = mapFail({ number(config, "size") }, Config)
  mapFail({ save([], 7, size) }, Store)
}

fun show(config: Map[String, String]): String =
  recover({ "saved ${start(config)}" }) { e -> match e {
    Config(Missing(key))           -> "set '${key}'"
    Config(NotANumber(key, value)) -> "'${key}' is '${value}', which is not a number"
    Store(Full(size))              -> "no room for more than ${size}"
  } }

fun main() = {
  println(show(emptyMap()))
  println(show(emptyMap().put("size", "ten")))
  println(show(emptyMap().put("size", "0")))
  println(show(emptyMap().put("size", "3")))
}
```

```output
set 'size'
'size' is 'ten', which is not a number
no room for more than 0
saved [7]
```

- `mapFail(body, f)` runs `body`. If it fails with `e`, the whole fails with `f(e)`. A constructor is a function, so `Config` is enough.
- Wrap where one layer calls another, and only there. Functions of the same layer call each other as they are.
- The lower layers don't know `AppError`, so they can be used and tested alone.
- `match` has to cover every case. If storage gets a new error, the compiler shows every place that has to deal with it.

If you forget to wrap, the compiler says where:

```korvai error
type ConfigError = Missing(key: String)
type AppError = Config(error: ConfigError)

fun number(key: String): Int / {Fail[ConfigError]} = fail(Missing(key))
fun start(): Int / {Fail[AppError]} = number("size")
```

```output
demo.krv:5:39: error: number performs Fail[ConfigError], but the Fail here is Fail[AppError]
 5 | fun start(): Int / {Fail[AppError]} = number("size")
   |                                       ^
   = fix: wrap the error with mapFail
```

## Handle some errors, pass on the others

What handles an error can fail itself. That failure goes to the next handler further out:

```korvai run
type ConfigError = Missing(key: String) | NotANumber(key: String, value: String)

fun number(config: Map[String, String], key: String): Int / {Fail[ConfigError]} =
  match config.get(key) {
    None       -> fail(Missing(key))
    Some(text) -> match text.toInt { None -> fail(NotANumber(key, text)); Some(n) -> n }
  }

// A missing number has a default, but a wrong one is still an error.
fun numberOr(config: Map[String, String], key: String, default: Int): Int / {Fail[ConfigError]} =
  recover({ number(config, key) }) { e -> match e {
    Missing(_) -> default
    other      -> fail(other)
  } }

fun show(config: Map[String, String]) = println(recover({ "${numberOr(config, "size", 5)}" }) { e -> "${e}" })

fun main() = {
  show(emptyMap())
  show(emptyMap().put("size", "ten"))
}
```

```output
5
NotANumber("size", "ten")
```

If the reason doesn't matter, turn the failure into an `Option`: `recover({ Some(number(config, "size")) }) { _ -> None }`.

## Errors that come with Korvai

`ask` fails with `AskError`, `sendWithin` with `Timeout`, and `spawnOn` with `SpawnError`. Treat each as a lower layer: wrap it at the call, so that your callers see your type and not how you got the answer.

```korvai run
type StockMsg = Count(item: String, replyTo: Ref[Int])
type StockError = NoAnswer(why: AskError) | SoldOut(item: String)

fun count(stock: Ref[StockMsg], item: String): Int / {Actors, Fail[StockError]} = {
  val n = mapFail({ ask(stock, { r -> Count(item, r) }, 1.second) }, NoAnswer)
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
NoAnswer(Gone(Normal))
```

## When not to wrap

- **A bug is not an error.** Division by zero is a panic, which `recover` and `mapFail` don't see. Don't make a case for it.
- **An actor doesn't have to handle everything.** Let it fail, and its supervisor starts it again. Its `decide` gets the error, so the type should say what is worth a restart.
- **Don't wrap for each function.** A type with one case for every function that was passed on the way tells the reader nothing. A new layer is worth it when its callers would do something else with the error.

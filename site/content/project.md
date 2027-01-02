# Your first project

A tea shop that takes orders over HTTP and keeps them in a database. It uses a library of its own and one from Java, and its tests need neither a port nor a database server. All of it is in [`examples/teashop`](https://github.com/CajunSystems/korvai/tree/main/examples/teashop).

You need Korvai from [Get started](start.md). Each part below stands alone, so stop where you have enough.

## Make it

```console skip
$ korvai new shop
made shop with korvai.toml and src/main.krv
to try it: cd shop, and then korvai run or korvai test
$ cd shop
$ korvai run
hello, korvai
```

`korvai.toml` makes the folder a project. In it no command needs a file.

```toml
[project]
name = "shop"
korvai = "0.6"
```

`korvai` is the version that the project is written for. [Versions](versions.md) says what that does.

## Begin with what it does

What the shop does comes first, without HTTP and without a database. Save this as `src/shop.krv`, next to `main.krv`:

```korvai same teashop/shop/src/shop.krv
pub record NewOrder(item: String, count: Int) where count > 0
pub record Order(id: Int, item: String, count: Int, price: Money)
pub type ShopError = NoSuchItem(item: String) | NoSuchOrder(id: Int) | SoldOut(item: String)

pub effect Shop {
  put(item: String, cents: Int, count: Int): Unit
  price(item: String): Option[Money]
  // Takes them from the stock and notes the order, or does neither.
  sell(item: String, count: Int, price: Money): Option[Order]
  find(id: Int): Option[Order]
}

pub fun buy(new: NewOrder): Order / {Shop, Fail[ShopError]} = {
  val each = price(new.item).orElse { fail(NoSuchItem(new.item)) }
  sell(new.item, new.count, each.times(new.count)).orElse { fail(SoldOut(new.item)) }
}
```

`Shop` is an effect: it says what the shop needs, and not where that is. `buy` has it in its row, and everything that can go wrong. `pub` lets other files import these. `Money` is still missing.

## Put a part into a library

Amounts of money are useful elsewhere, so they get a project of their own, next to this one:

```console skip
$ cd ..
$ korvai new --library money
made money with korvai.toml and src/money.krv
to try it: cd money, and then korvai test; other projects take it with korvai add <this folder>
```

```korvai same teashop/money/src/money.krv
pub value Money(cents: Int)

pub fun plus(a: Money, b: Money): Money = Money(a.cents + b.cents)
pub fun times(a: Money, count: Int): Money = Money(a.cents * count)

test "counting is adding" {
  val cup = Money(350)
  assert(cup.times(3) == cup.plus(cup).plus(cup))
  assert(cup.times(0) == Money(0))
}
```

The shop takes it with one command, which also shows what its functions can do. This one is pure:

```console skip
$ cd shop
$ korvai add ../money
added money from ../money
  money: pure
```

Now `src/shop.krv` can begin with this line:

```korvai same teashop/shop/src/shop.krv
import money.{Money, times}
```

A library from git works the same way: `korvai add https://github.com/ann/korvai-csv`. That writes its exact commit into `korvai.toml`, so everybody gets the same one. Send your own to others by pushing it to a repository with a tag such as `v1.0.0`.

## Answer requests

`src/web.krv` is the edge. It turns requests into calls, and every error into a response:

```korvai same teashop/shop/src/web.krv
pub fun answer(request: HttpRequest): HttpResponse / {Shop} = recover({ route(request) }) {
  e: ShopError -> match e {
    NoSuchItem(item) -> textResponse(404, "there is no ${item} here")
    NoSuchOrder(id) -> textResponse(404, "there is no order ${id}")
    SoldOut(item) -> textResponse(409, "there is not enough ${item} left")
  }
  e: Invalid[NewOrder] -> textResponse(400, e.message)
}

fun route(request: HttpRequest): HttpResponse / {Shop, Fail[ShopError | Invalid[NewOrder]]} =
  match (request.method, request.path) {
    ("POST", ["orders"]) -> jsonResponse(201, buy(request.json[NewOrder]()))
    ("GET", ["orders", id]) -> jsonResponse(200, order(id.toInt.orElse { 0 }))
    (_, ["orders", ..]) -> textResponse(405, "that is not possible here")
    _ -> textResponse(404, "there is nothing here")
  }
```

The row of `answer` has no `Fail`, so the compiler checks that no error is forgotten. [Layering errors](errors.md) explains that.

## Test it without a database

`src/shelf.krv` handles `Shop` in memory. Its `withShelf` is all that the tests need:

```korvai same teashop/shop/src/web.krv
test "an order is there after it was taken" {
  withShelf {
    put("tea", 350, 5)
    assert(asked("POST", "/orders", "{\"item\": \"tea\", \"count\": 2}") == "201 {\"id\":1,\"item\":\"tea\",\"count\":2,\"price\":700}")
    assert(asked("GET", "/orders/1") == "200 {\"id\":1,\"item\":\"tea\",\"count\":2,\"price\":700}")
  }
}
```

`korvai test` runs the tests of all files in `src`.

## Add a database

H2 is a database in a single jar. `korvai add` finds the newest version and writes its hash into `korvai.toml`:

```console skip
$ korvai add com.h2database:h2
korvai: getting h2 2.4.240 from https://repo1.maven.org/maven2
added h2 2.4.240
```

```toml same teashop/shop/korvai.toml
[java]
h2 = { maven = "com.h2database:h2:2.4.240", sha256 = "29b70e427cc1c40cdc376283adbb0cc62853073797bb5fe5761f81fe73d57ce0" }
```

`src/database.krv` handles the same `Shop` with it. Each request gets a connection of its own, and what it does happens together or not at all:

```korvai same teashop/shop/src/database.krv
// Opens a connection for `body` and closes it in every case. If `body` fails or is cancelled, nothing of what it did stays.
fun connected[A, e](url: String, body: (Connection) -> A / {Blocking, Fail[JavaError] | e}): A / {Blocking, Fail[JavaError] | e} = {
  val c = connect(url)
  try {
    c.commitAlone(false)
    val result = body(c)
    c.commit()
    result
  } finally { c.close() }
}
```

[Files, HTTP, databases](calling-java.md) says how `connect` and the others are declared.

## Put it together

`src/main.krv` is what `korvai run` starts. Only here the web meets the database:

```korvai same teashop/shop/src/main.krv
fun main() = {
  val url = "jdbc:h2:mem:shop;DB_CLOSE_DELAY=-1"
  recover({
    createTables(url)
    withDatabase(url) { put("tea", 350, 5); put("cake", 1205, 2) }
  }) { e: JavaError -> exit("no database: ${e.message}") }
  serve(8080) { request ->
    // Without a database one customer gets that answer, and the shop stays open.
    recover({ withDatabase(url) { answer(request) } }) { e: JavaError ->
      println("no database: ${e.message}")
      textResponse(503, "please try again later")
    }
  }
}
```

```console skip
$ korvai run
listening on http://127.0.0.1:8080
```

And in another terminal:

```console skip
$ curl localhost:8080/orders -d '{"item": "tea", "count": 2}'
{"id":1,"item":"tea","count":2,"price":700}
$ curl localhost:8080/orders -d '{"item": "cake", "count": 3}'
there is not enough cake left
```

## Say what it must not do

The shop answers requests, but it has no reason to send any. Say so, and no change and no new version of a library can add that without an error:

```toml same teashop/shop/korvai.toml
[build]
deny = ["Http"]                      # it answers requests, and sends none
```

What a jar does inside is not seen: for that there is the effect `Blocking`, and `korvai why Blocking` shows where it comes from.

## Keep it up to date

```console skip
$ korvai update
h2 2.4.240 is the newest
```

`update` takes the newest libraries from git and jars from Maven, and shows which effects are new. If your project no longer compiles with one, it says why and changes nothing.

## Ship it

```console skip
$ korvai build
built shop.jar and shop-libs, which it needs next to it
$ java -jar shop.jar
listening on http://127.0.0.1:8080
```

Put `korvai.toml` into git. Everybody who clones the project then builds the same program with the same command, and so does your CI:

```console skip
$ korvai fmt --check
$ korvai test
$ korvai build
```

## Next

- [Command line](cli.md#projects): all that a `korvai.toml` can have
- [Versions](versions.md): what can break with a new Korvai
- [Testing concurrency](testing.md): show that two customers never get the same cup

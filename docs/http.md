# HTTP

The design of item 9 of [Everyday data](roadmap.md#everyday-data). **Nothing of it is built yet.** [JSON](json.md), which it needs, is.

## What a program looks like

```korvai
record Order(id: Int, item: String, note: Option[String])

fun order(id: Int): Order / {Http, Fail[HttpError]} =
  httpGet("https://shop.example/orders/${id}").json[Order]()

fun main() = recover({ println(order(7).item) }) { e -> println("${e.url}: ${e.problem}") }

test "reads an order" {
  withHttpAnswers({ r -> jsonResponse(200, Order(7, "tea", None)) }) {
    assert(recover({ order(7).item }) { _ -> "" } == "tea")
  }
}
```

No Java is declared, and the test touches no network.

## Functions

```korvai
record HttpRequest(method: String, url: String, headers: List[(String, String)] = [], body: Bytes = "".toBytes)
record HttpResponse(status: Int, headers: List[(String, String)], body: Bytes)
record HttpError(url: String, problem: HttpProblem)
type HttpProblem = BadRequest(message: String) | NoConnection | Interrupted(message: String) | NotText | NotJson(message: String) | BadStatus(status: Int) | OtherHttpProblem(message: String)

effect Http { httpSend(request: HttpRequest): HttpResult }
```

| | |
| --- | --- |
| `httpGet(url)`, `httpDelete(url)` | Give an `HttpResponse`. All of these take `headers = [("Accept", "text/csv")]` too |
| `httpPost(url, body)`, `httpPut(url, body)` | `body` is `Bytes`. For JSON: `httpPostJson(url, value)` |
| `httpRequest(HttpRequest(...))` | Everything else, such as another method. The others are short for this |
| `response.text`, `response.json[A]()`, `response.header(name)` | A header's name in any case |
| `response.orBadStatus` | Fails with `BadStatus` if it is not from 200 to 299 |

- **A 404 is a response, not a failure.** The server has answered, and many programs want to look at it. `orBadStatus` is one word for the others.
- **Operations give a result, and functions fail**, for the reason in [`files.md`](files.md#the-effect): a failure in a clause ends the whole `handle`.
- **`main` has a default handler, tests do not.** A test that forgets one does not compile. `withHttpOnNetwork { ... }` asks for the real one.
- **A deterministic run** panics without a handler, as with files.
- **Headers are a list of pairs,** as one name may come several times. `httpPostJson` sets `Content-Type`, unless the program gives one.
- **Whole bodies**, up to a limit of 100 MB. Streams come later, for files and HTTP together.
- **No limit on the time by itself.** `timeout(10.seconds) { httpGet(url) }` is there already, and really ends the request. Only connecting has a limit, 10 seconds.
- **Redirects are followed**, but not from https to http.
- **Nothing is tried again.** Only the program knows whether a POST may be sent twice.
- **One client per process**, made at the first request, which keeps connections open.

## Measured

With the client of the JDK, against a local server:

| | |
| --- | --- |
| Interrupting a request that waits | Ends after 4 ms |
| Interrupting in the middle of a body | Ends after 1 ms, and the server sees the connection close |
| A body that is cut short | An error, not a shorter body |
| A line break in a header | Refused, so nobody can smuggle in a header |
| A refused connection, an unknown host | Both `ConnectException` without a message, and only the cause tells them apart |
| A native binary with and without the client | 25.6 MB and 5.2 MB |

So **a native binary gets the client only if the program uses `Http`**, as every small tool would grow by 20 MB otherwise. In a jar it costs nothing, as the JDK has it.

## Tests

- In `CancellationTest`: `httpGet` in `waits` and in `cleanups`.
- A local server for the real handler: slow, cut short, redirects, wrong JSON, very many at once.
- The native binary makes a request, over https too.

## Steps

1. `Http`, the default handler, and handlers for tests
2. JSON for HTTP, the guide, and `links.krv` without its 60 lines of Java
3. Measure a program with HTTP, files and computation, for `limit` and `compute`

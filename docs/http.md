# HTTP

Item 9 of [Everyday data](roadmap.md#everyday-data), built over [JSON](json.md). The [tour](../site/content/tour.md#http) shows how to use it.

## What a program looks like

```korvai
record Order(id: Int, item: String, note: Option[String])

fun order(id: Int): Order / {Http, Fail[HttpError]} =
  httpGet("https://shop.example/orders/${id}").json[Order]()

fun main() = recover({ println(order(7).item) }) { e -> println(e.message) }

test "reads an order" {
  withHttpAnswers({ r -> jsonResponse(200, Order(7, "tea", None)) }) {
    assert(recover({ order(7).item }) { _ -> "" } == "tea")
  }
}
```

No Java is declared, and the test touches no network.

## Functions

```korvai
record HttpRequest(method: String, url: String, headers: List[(String, String)] = [], body: Bytes = "".toBytes, timeLimit: Duration = 30.seconds)
record HttpResponse(status: Int, headers: List[(String, String)] = [], body: Bytes = "".toBytes, url: String = "")
record HttpError(url: String, problem: HttpProblem)
type HttpProblem = BadRequest(message: String) | NoConnection | Interrupted(message: String) | TookTooLong | BadStatus(response: HttpResponse) | BadBody(invalid: Invalid[Any]) | OtherHttpProblem(message: String)

effect Http { httpSend(request: HttpRequest): HttpResult }
```

| | |
| --- | --- |
| `httpGet(url)`, `httpDelete(url)` | Give an `HttpResponse`. All of these take `headers = [("Accept", "text/csv")]` too |
| `httpPost(url, body)`, `httpPut(url, body)` | `body` is `Bytes`. For JSON: `httpPostJson(url, value)`, `httpPutJson(url, value)` |
| `httpRequest(HttpRequest(...))` | Everything else, such as another method. The others are short for this |
| `response.text`, `response.json[A]()`, `response.header(name)` | A header's name in any case. Text is in the encoding that `Content-Type` says, or else UTF-8. What does not fit is `BadBody`, with all that is wrong as in `parseJson` |
| `response.orBadStatus` | Fails with `BadStatus(response)` if it is not from 200 to 299, with all that the server said |
| `jsonResponse(status, value)`, `withHttpAnswers(answer) { ... }` | For tests |
| `e.message` | One line for people, with the URL |

- **A 404 is a response, not a failure.** The server has answered, and many programs want to look at it. `orBadStatus` is one word for the others.
- **Operations give a result, and functions fail**, for the reason in [`files.md`](files.md#the-effect): a failure in a clause ends the whole `handle`.
- **`main` has a default handler, tests do not.** A test that forgets one does not compile. `withHttpOnNetwork { ... }` asks for the real one.
- **A response knows the URL** that was asked for, as `response.json[A]()` needs it for its `HttpError`.
- **`httpPostJson(url, value)` takes a `Json`.** Only the caller knows the type of the value, so the compiler adds `.toJson` to it there.
- **A server that is not there** is `withHttpAnswers({ _ -> fail(NoConnection) }) { ... }` in a test, and the same goes for each other `HttpProblem`. Any other error of the answer is one of the test.
- **A deterministic run** panics without a handler, as with files.
- **Headers are a list of pairs,** as one name may come several times. `httpPostJson` sets `Content-Type`, unless the program gives one.
- **Whole bodies**, up to a limit of 100 MB, or a quarter of the memory that the JVM may use if that is less. Streams come later, for files and HTTP together.
- **30 seconds for a request**, from connecting to the last byte, and then `TookTooLong`. `timeLimit = 5.minutes` sets another one. The first design had no limit, but a
  program that forgets one would wait for ever for a server that does not answer. Connecting has 10 seconds of it, and then it is `NoConnection`. `timeout` around
  several requests works too. A handler of a test gets the `timeLimit` with the request, but nobody measures it there: it can answer `HttpFailed(TookTooLong)`.
- **A request inside a `timeout`** has two limits, and if the outer one is first, there is no `HttpError`: the code after the request does not run any more. So count and log failures where the
  `timeout` gives its result, as `None` is one of them too. A `timeLimit` just below the other one is not safe: with 290 ms in 300 ms, up to 17 of 40 failures were lost. See
  [When time runs out](https://cajunsystems.github.io/korvai/errors/#when-time-runs-out).
- **Redirects are followed**, but not from https to http. Another server, or another port of the same one, gets neither `Authorization` nor `Cookie`. It does get
  all other headers, so a key in a header such as `X-Api-Key` goes along.
  `Content-Type` and the like stay behind when a POST becomes a GET, and after five redirects the next one is the response.
- **Korvai follows them itself,** with the client of the JDK for each step. That client can do it too, but does not say at which step a connection failed: a shop that took an
  order and sent the client on to a server that is down looked like one that was never reached.
- **Nothing is tried again,** except that the client sends a GET once more if the server had closed a connection that was kept open. Only the program knows whether a POST may be sent twice, and [the problem says](#trying-again) what it has to know for that.
- **One client per process**, made at the first request, which keeps connections open.

## Trying again

| `e.problem` | Did a server get the request? | A GET | A POST |
| --- | --- | --- | --- |
| `NoConnection` | No | Again | Again |
| `Interrupted`, `TookTooLong` | Maybe | Again | Only if the server knows it from the first time, such as by an id in it |
| `BadStatus(response)` | Yes, and it answered | What the status and a `Retry-After` say | The same |
| `BadRequest` | No, and it never will | No | No |
| `BadBody` | Yes, and it answered | No, it would be the same again | No |
| `OtherHttpProblem` | Maybe | No, it would be the same again | No |

- **`NoConnection` is a promise.** A redirect to a server that is not there is `Interrupted`, as the first one has the request.
- **A `timeLimit` below 10 seconds can end while it still connects.** That is `TookTooLong`, although nobody has the request: the client does not say how far it came, and
  the cautious answer is the right one.

- **An actor that waits before it tries again holds up its mailbox.** With a server that is down, the records of 30 seconds took half an hour. Better leave the server alone for a while and put aside what
  comes meanwhile: [`examples/breaker.krv`](../examples/breaker.krv) keeps that in the state of the actor. It is an example and not a function of the library, as each program needs other numbers and
  does something else with what it could not send.

## Measured

With the client of the JDK, against a local server:

| | |
| --- | --- |
| Interrupting a request that waits | Ends after 4 ms |
| Interrupting in the middle of a body | Ends after 1 ms, and the server sees the connection close |
| A body that is cut short | An error, not a shorter body |
| A line break in a header | Refused, so nobody can smuggle in a header |
| A refused connection, an unknown host | Both `ConnectException` without a message, and only the cause tells them apart |
| A native Korvai program with and without the client | 29.4 MB and 26.8 MB |

So every native program has the client. A Java program that does nothing else grows from 5 to 26 MB with it, but a Korvai program has most of that already. Leaving it out
of programs that do not use `Http` was built and taken out again, as 2.5 MB are not worth a second way to load a class. In a jar it costs nothing, as the JDK has it.

HTTP/2 is only used with https. Without encryption, the client would ask in each request whether to go on with it, which some servers cannot make sense of. An empty body
is not sent with GET, HEAD and DELETE: the client would say `Content-Length: 0`, which some servers refuse.

## Tests

- `CancellationTest`: a request that waits, one in the middle of the body and one in a `finally` block, over the network and with answers of a test.
- `HttpTest` has a server that is slow, cuts answers short, sends redirects in circles, wrong JSON and too much, and gets very many requests at once.
- Both run in the native binary too. Over https, it shakes hands with a server and refuses its certificate, which nobody has signed. No test asks a server on
  the internet.

## Later

Streams for large bodies, multipart forms, cookies, a server. And measuring a program with HTTP, files and computation, for
[`limit` and `compute`](roadmap.md#mixed-workloads).

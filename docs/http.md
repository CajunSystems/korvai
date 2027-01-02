# HTTP

Item 9 of [Everyday data](done.md#everyday-data), built over [JSON](json.md). The [tour](../site/content/tour.md#http) shows how to use it.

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
- **`httpPostJson(url, value)` takes whatever has JSON.** It is an ordinary function with [`[A: Json]`](generic-json.md), and a program can write its own like it.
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
- **Nothing is tried again,** with one exception: the client sends a `GET` or `HEAD` again if it lost the connection through no fault of its own, as the server had closed one that was kept open, or [another request was cancelled](#trying-again). Only the program knows whether a POST may be sent twice, and [the problem says](#trying-again) what it has to know for that.
- **One client per process**, made at the first request, which keeps connections open.

## A server

```korvai
fun main() = withStock { serve(8080) { request -> answer(request) } }

fun answer(request: HttpRequest): HttpResponse / {Shop} = recover({ shop(request) }) {
  e: ShopError -> match e { NoSuchOrder(id) -> textResponse(404, "there is no order ${id}"); SoldOut(item, left) -> textResponse(409, "only ${left} left") }
  e: Invalid[NewOrder] -> textResponse(400, e.message)
}

fun shop(request: HttpRequest): HttpResponse / {Shop, Fail[ShopError | Invalid[NewOrder]]} =
  match (request.method, request.path) {
    ("POST", ["orders"]) -> jsonResponse(201, add(request.json[NewOrder]()))
    ("GET", ["orders", id]) -> jsonResponse(200, order(id))
    _ -> textResponse(404, "there is nothing here")
  }
```

All of it, with tests: [`examples/orders-server.krv`](../examples/orders-server.krv).

| | |
| --- | --- |
| `serve(port, answer, host, limits)` | Answers each request with what `answer` gives for it. Goes on until the process is asked to end, or this is cancelled |
| `request.path`, `request.query` | `["orders", "a b"]` for `/orders/a%20b?x=1`, and a map with `x`. Without empty parts, and only the first value of a name that comes twice |
| `request.json[A]()`, `request.form` | The body, as with `parseJson`, and that of an HTML form as a map. `request.query.toRecord[Search]()` checks a map |
| `request.header(name)` | In any case |
| `jsonResponse(status, value)`, `textResponse(status, text)` | Or `HttpResponse(status, headers, body)` |

- **There is no router, as `match` is one.** It takes paths apart, and the checker knows what `id` is.
- **The function that answers cannot fail.** One bad request would end the server for all others, so it is an error of the checker, even if something around `serve` would
  recover. A function that only passes its parameter on to `serve` is not looked through.
- **Each request has a fiber**, and all of them are in the scope of `serve`. So they can use the handlers around it, and whatever ends it ends them, with their `finally` blocks.
- **A client that leaves cancels its request.** That includes one that only closes its side to say that it is done, as some tools do: nobody can tell these apart, and
  other servers do the same.
- **A crash is a 500** for the client, which hears nothing else about it, and is printed for whoever runs the server. Everybody else goes on. A response that cannot be
  sent, such as one with a line break in a header, is a crash too. But a crash in a clause of a handler *around* `serve` ends that `handle`, and so the server.
- **`host` is `127.0.0.1`** unless the program says otherwise, so that a program which somebody tries out is not open to the whole network. In a container: `serve(8080, answer, host = "0.0.0.0")`.
- **`HttpServer` in the row** says that a function opens a port. Nothing can handle it, and `korvai check --deny HttpServer` rules it out. A test does not have it: it calls `answer`, or
  asks it with `withHttpAnswers(answer) { httpGet("http://shop/orders/1") }`.
- **If it cannot listen**, `serve` fails with an `Exit`, which ends `main` with a message. Port 0 is any that is free. Which one it is, is only printed.

### Limits

`serve(8080, answer, limits = ServerLimits(maxBody = 10000000))`

| | Default | After that |
| --- | --- | --- |
| `maxBody` | 1,000,000 bytes | 413, without reading the rest |
| `maxHeaders` | 16,384 bytes, with the first line | 431, or 414 if that line is too long |
| `maxConnections` | 10,000 | The one that has been idle for the longest time has to go. If none is idle, new ones wait |
| `requestTime` | 30 seconds | 408 if a request is not complete. Or the connection ends, if the client takes none of its response for that time |
| `idleTime` | 60 seconds | A connection without a request ends |
| `stopTime` | 10 seconds | What is still not answered when the process is asked to end is cancelled |

An answer itself has no limit. `timeout(5.seconds) { ... }` in there sets one.

### How it ends

With `SIGTERM` or Ctrl-C the server lets nobody in any more, closes idle connections, and answers what it was asked, with `Connection: close`. Then `serve` returns, and `main`
goes on after it. What then still runs is [cancelled after a while](semantics.md#when-the-program-is-asked-to-end). However it ends, `serve` returns only when its last connection is closed and the port is free again. A node of a cluster leaves that only afterwards.

### How it works

It is our own, on the sockets and the scheduler that clusters use. The one of the JDK would need a thread for each request that waits for its body, and does not say when a client has left.

- A connection is a task without a fiber or thread, so an idle one costs little.
- It speaks HTTP/1.1, keeps connections open, and answers requests that come one after the other in their order. A client has one request at a time in the program.
- It refuses what two readers could understand in two ways, such as two lengths of a body or a line that ends with only `\n`: a proxy in front of it may be the other reader.
- `Content-Length`, `Connection` and the like are its own, also if the response has them. So a program can pass on a response that it got from somewhere else.

**Measured** on 4 processors, which the clients shared, with a response of 5 bytes: about 90,000 requests per second with 64 connections, and 85,000 with 1,000. The server of the
JDK with virtual threads had about 95,000 with 64. With one connection, both take 0.1 ms for a request.

## Trying again

| `e.problem` | Did a server get the request? | A GET | A POST |
| --- | --- | --- | --- |
| `NoConnection` | No | Again | Again |
| `Interrupted`, `TookTooLong` | Maybe | Again | Only if the server knows it from the first time, such as by an id in it |
| `BadStatus(response)` | Yes, and it answered | What the status and a `Retry-After` say | The same |
| `BadRequest` | No, and it never will | No | No |
| `BadBody` | Yes, and it answered | No, it would be the same again | No |
| `OtherHttpProblem` | Maybe | No, it would be the same again | No |

- **Cancelling one request does not fail those that read.** The client of the JDK can close a connection that it has just given to somebody else. A `GET` or `HEAD` that loses its connection in that way is sent again. Others are `Interrupted`, as the server may have them.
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
- `HttpServerTest` has clients that are slow, leave, send nonsense, or are very many, and processes that are asked to end. `HttpReaderTest` reads random requests, right and wrong, in
  random pieces, which must not change anything.
- `HttpTogetherTest` has the client and the server talk to each other: in one program with 200 requests at a time, through a chain of four servers that the end of one request goes
  through, and with a server that restarts again and again, where no request may come twice.
- `HttpResilienceTest` has 60 clients that do all kinds of wrong things while 30 others check every answer, many large bodies with little memory, a flood of connections, a process with too few
  open files, one that stood still for a second, and one that is asked to end under load.
- All run in the native binary too. Over https, it shakes hands with a server and refuses its certificate, which nobody has signed. No test asks a server on
  the internet.

## Later

Streams for large bodies, multipart forms, cookies. For the server also TLS, WebSockets and HTTP/2, which a proxy in front of it can do until then.
Requests that compute for long [hold up no others](runtime.md#long-computations).

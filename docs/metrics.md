# Metrics

What is this program doing, and is something growing that should not be? A program counts what matters to it, Korvai adds what it knows about actors,
fibers and mailboxes, and all of it is one list.

## What a program looks like

```korvai
effect Shop { pay(item: String): String }

fun buy(item: String): String / {Shop, Metrics} = {
  val receipt = pay(item)
  count("shop.orders", 1)
  receipt
}

fun answer(request: HttpRequest): HttpResponse / {Shop, Metrics} = match request.path {
  ["buy", item] -> textResponse(200, buy(item))
  ["metrics"] -> textResponse(200, metrics().toPrometheus)
  _ -> textResponse(404, "there is nothing here")
}
```

| | |
| --- | --- |
| `count(name, by)` | Adds to a counter, which only goes up and begins at 0 when the program starts |
| `gauge(name, value)` | Sets what something is now, such as how many carts are open |
| `metrics()` | All of them as a `List[Metric]`, sorted by name. A `Metric` has a `name`, a `kind`, which is `Counter` or `Gauge`, and a `value` |
| `metrics().toPrometheus` | The same as the text that [Prometheus](https://prometheus.io) reads. It has no dots in names, so `shop.orders` is `shop_orders` there |

- **Korvai opens no port for this.** The program decides who may see it, and where. `GET /metrics` is what Prometheus asks for by default.
- **`Metrics` is an effect like others**, so the row says who counts, and a handler can send it all elsewhere without a change to `buy`:

  ```korvai
  handle buy("tea") with Metrics {
    count(name, by) -> { println("${name} +${by}"); resume(()) }
    gauge(name, value) -> { println("${name} = ${value}"); resume(()) }
    metrics() -> resume([])
  }
  ```

- **`main` and tests need no handler.** Each test begins with none, and so does each [deterministic run](semantics.md) and each node of a simulated cluster. They give the
  same numbers each time. `Runtime.live.run` is part of the program around it.
- **Names** have letters, digits, `.` and `_`, and begin with a letter. Those with `korvai.` are for the runtime. It is a crash to use one name as both a counter and a gauge, to count
  less than 0, or to have two names that only differ in `.` and `_`.
- **There can be up to 1000.** More are left out, and the program says so once on the error stream. A name made from what users send would otherwise fill the memory.

## What Korvai adds

| Name | |
| --- | --- |
| `korvai.actors` | Actors that are there now, without `main` |
| `korvai.fibers` | Fibers that `fork`, `par` and `race` have started and that have not ended, one for each `timeout` that runs, and one for each request to a server |
| `korvai.mailbox.waiting` | Messages in all mailboxes now |
| `korvai.mailbox.longest` | How many of them are in the fullest one. **If this grows, an actor does not keep up** |
| `korvai.mailbox.dropped` | Messages that were lost since the start, as a mailbox was full and [drops](semantics.md) |
| `korvai.failures` | Actors whose body ended with an error or a crash, and requests whose answer crashed |
| `korvai.restarts` | Actors that a supervisor has started again |
| `korvai.uptime.seconds` | Since the start. Goes by no clock that somebody can set |
| `korvai.http.requests`, `korvai.http.open` | Requests that a server got, and those that have no answer yet. Only once there is a server |

- **No names of actors are in there**, as each `order-17` would be another metric. The next two sections say which actor it is.
- An actor or a fiber that a `finally` block has started is not counted while that block runs.

## Which actor is it?

`korvai cluster status` has these numbers for each node, and its ten fullest mailboxes:

```
cluster shop: 2 nodes
  NODE   ADDRESS        UP      ACTORS  WAITING  FAILURES  RESTARTS  CONNECTED TO
  pod-1  10.9.0.1:7410  2m 5s   2       0        0         0         pod-2
  pod-2  10.9.0.2:7410  2m 2s   2       48210    3         3         pod-1
fullest mailboxes
  pod-2: billing 48197, orders 13
```

A long mailbox is no problem for its exit code, as only you know how long is too long.

## What happened last night?

[JDK Flight Recorder](https://docs.oracle.com/en/java/javase/25/jfapi/) writes down what a JVM does, and costs little. Korvai adds events of its own:

| Event | |
| --- | --- |
| `korvai.ActorFailure` | The actor, its node and the error |
| `korvai.ActorRestart` | The actor, its node and which run this is |
| `korvai.MessageDropped` | The actor whose mailbox was full, and its node |
| `korvai.Metric` | Once a second, each name and value of `metrics()`, also yours |
| `korvai.Mailbox` | Once a second, the ten fullest mailboxes |

```bash
java -XX:StartFlightRecording=maxage=1d,filename=shop.jfr -jar shop.jar
jcmd <process id> JFR.dump filename=now.jfr
jfr print --events 'korvai.*' now.jfr
```

It can also begin later, with `jcmd <process id> JFR.start`. [JDK Mission Control](https://jdk.java.net/jmc/) shows such a file as charts. Native programs do not have this, as
it would make each of them about 10 MB larger. The rest works there too.

## What it costs

| | |
| --- | --- |
| Starting a fiber or an actor, sending a message | Nothing. They are only counted when somebody asks, by going through what the runtime keeps anyway to cancel them |
| `count` and `gauge` | About 10 ns |
| `metrics()` | A few microseconds in most programs. With a million actors about 0.1 s, and a million messages that wait add 0.02 s |
| A failure, a restart or a dropped message | About 10 ns |
| Flight Recorder | Nothing until somebody records |

## Later

- **How long something takes**, such as what 99% of all requests stay below.
- **Labels**, such as `status=500`, so that one name can have several values.

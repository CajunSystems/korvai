# See every effect in the type

Weft is a statically typed language for the JVM. Concurrency, actors and supervision are ordinary effects: a function's type lists the ones it performs, and you choose what handles them.

[Get started](start.md) [For AI agents](agents.md)

{{motion weave}}

| | `counter` | `supervisor` | `app` | `main` |
| --- | --- | --- | --- | --- |
| `Fail[String]` | performs | handles | | |
| `Actors` | performs | performs | performs | handles |
| `Supervision` | | performs | performs | handles |
| `Clock` | | performs | performs | handles |
| `Fail[AskError]` | | | performs | performs |
| `Console` | | | performs | performs |

The functions of a small program, `examples/counter.weft`, and the effects in their types. An orange thread crosses every function that performs the effect, and is tied off where something handles it. What `main` still performs, the runtime handles.

## The checker follows the thread

`load` calls `query`, which can fail. Its type doesn't say so, and that is an error, with the fix attached.

```weft error load.weft
fun query(id: Int): Int / {Fail[String]} =
  if id < 0 { fail("bad id") } else { id }

fun load(id: Int): Int / {Clock} = query(id)
```

```output
load.weft:4:36: error: query performs Fail[String], but 'load' allows only {Clock}
 4 | fun load(id: Int): Int / {Clock} = query(id)
   |                                    ^
   = fix: add Fail[String] to the row of 'load', or handle it here
```

## Swap a handler, not your code

`total` needs prices and doesn't care where they come from. In a test they come from a short handler. Nothing is mocked, and no parameter is passed along.

```weft test prices.weft
effect Prices {
  price(item: String): Int
}

fun total(items: List[String]): Int / {Prices} =
  items.fold(0) { sum, item -> sum + price(item) }

test "adds up the basket" {
  val sum = handle total(["tea", "cup"]) with Prices {
    price(item) -> resume(if item == "tea" { 4 } else { 9 })
  }
  assert(sum == 13)
}
```

```output
ok    adds up the basket
1 passed, 0 failed
```

## A race becomes a seed

Two fibers read a cell, add one, and write it back. A deterministic run depends only on its seed, so Weft tries thousands of schedules, reports one that fails, and replays it whenever you ask.

{{motion race}}

```weft part
property "no lost increments" {
  forAllSeeds(10_000) { seed ->
    Runtime.deterministic(seed).run { concurrentIncrements() }
  }
}
```

```console
$ weft test examples/race.weft
FAIL  no lost increments
      seed 0 failed: an increment was lost (at examples/race.weft:21:3)
      simplest schedule found, with 1 forced choice(s):
...
1 passed, 1 failed
```

## Crash, restart, same address

A supervisor is ordinary Weft code. When a child fails it starts a fresh body on the same mailbox, so callers keep the `Ref` they had.

{{motion restart}}

```weft part
send(c, Inc(5))
send(c, Inc(-1))          // crash -> restart with n = 0
send(c, Inc(2))
println(ask(c, { r -> Get(r) }, 1.second).toString)   // prints 2
```

## Rehearse the split brain

Run one program under several names and the nodes find each other. `send`, `ask` and `watch` work between them as they do within one. In a test, the whole cluster runs in one process, and you cut the links yourself.

{{motion partition}}

```weft part
partition(Node("a"), Node("b"))
partition(Node("a"), Node("c"))
Clock.sleep(20.seconds)
heal(Node("a"), Node("b"))
heal(Node("a"), Node("c"))
```

```console
$ weft test examples/leader.weft
ok    every node agrees on the leader after a partition
1 passed, 0 failed
```

## Your agent can read this too

No model has seen much Weft, so guessing goes badly. Every page here is also plain Markdown at the same address ending in `.md`, and the compiler prints its errors and fixes as JSON. Paste this to start:

```prompt
Read {{site}}/agents.md before you write any Weft. After every change run `weft check --json <file>` and apply the fixes it gives, then run `weft test <file>`.
```

- [agents.md](agents.md): the rules, and the mistakes to avoid
- [llms.txt]({{site}}/llms.txt): an index of every page
- [llms-full.txt]({{site}}/llms-full.txt): all of them in one file

## Where it stands

Weft is young: phases 1 to 5 of its draft spec are built, and there are no releases yet, so you build it from source.

- **Works today:** type and effect checking, JVM bytecode and native executables, actors, supervision, bounded mailboxes, deterministic tests, and clusters, real and simulated.
- **Not yet:** calling Java, a network effect, channels, `race` and `timeout`, and generated inputs for properties.

The [design notes](spec-review.md) keep the full list, with the reasons.

# See every effect in the type

Korvai is a statically typed language for the JVM. Concurrency, actors and supervision are ordinary effects: a function's type lists the ones it performs, and you choose what handles them.

Here is a whole program: three customers, and two cups of tea. The rest of this page takes it apart, then lets it grow.

[Get started](start.md) [For AI agents](agents.md)

{{show shop.krv | // Three | fun main}}

```console
$ korvai run examples/shop.krv
tea for ann
tea for bob
sorry cem, no tea left
```

## Woven apart, held as one

Korvai is how the silk weavers of Kanchipuram join a sari's border to its body. Each is woven by itself, and then their threads are locked together.

Here the body is your functions, and the border is the handlers that decide what effects do. You write them apart, and the types say where they have to meet.

{{motion cloth}}

## A type that tells all

An effect is anything that a function does besides giving back a result: ask the shelf, print, wait, start a thread. In most languages you find out by reading the code, and all the code that it calls. In Korvai the type says it.

`serve` takes a name and gives back a sentence. What stands after the `/` is its row, the list of its effects. This one uses the `Shelf`, and nothing else: it cannot print, wait or start a thread.

Leave the row out, and the program does not compile. The error comes with the fix.

{{show shop.krv | fun serve}}

```output shop.krv String / {Shelf} = => String =
shop.krv:9:6: error: Shelf.cups performs Shelf, but 'serve' must be pure
 9 |   if cups() == 0 {
   |      ^
   = fix: add Shelf to the row of 'serve', write / _, or handle it here
...
```

## You decide what an effect does

`effect` only names what can be asked: how many cups there are, and to take one. It does not say how.

`main` gives the answers. `handle` runs the customers, and each time `serve` asks something, the matching line answers. `resume` goes on where `serve` had stopped. Here the cups are in a variable; they could be in a database, and `serve` would not change.

{{show shop.krv | effect Shelf}}

{{show shop.krv | fun main}}

## So a test needs no mocks

The test brings its own shelf, which is always empty. No parameter is passed along, and no framework is involved.

{{show shop.krv | test "an empty}}

```console
$ korvai test examples/shop.krv
ok    an empty shelf has no tea
1 passed, 0 failed
```

## Even a `var` cannot hide

`main` changes `left`, and no row mentions it. That is fine, because `left` never gets out of `main`.

A function that takes a `var` along is another matter: it remembers something, so each call can give another result. That is an effect too, called `Mutation`, and the type has to say so. If a function has no row, the same arguments always give the same result.

[The tour](tour.md#changing-a-var) has more on it.

```korvai run
fun counter(): ((Int) -> Int / {Mutation}) = {
  var n = 0
  { x -> { n = n + x; n } }
}

fun main() = {
  val add = counter()
  println("${add(1)} ${add(1)} ${add(1)}")
}
```

```output
1 2 3
```

That is the core of Korvai. The rest of the page is about many things at once, and uses the same idea.

## A race replays from its seed

Let the customers come all at once and take the cups themselves. One customer alone is always fine. With several, two can see the same last cup.

{{motion race}}

Whether that happens depends on who gets to go first, and normally the machine decides that anew each time. So the test passes all week, fails once, and passes again when you look.

In a Korvai test, a number decides it: the seed. This is called a deterministic run.

- **One seed, one order.** Think of a deck of cards that is shuffled by number. The same number always gives the same order, on any machine.
- **Many seeds, many orders.** `forAllSeeds` below goes through up to a thousand, and stops at the first that fails. Here that is seed 0, the very first.
- **A failure you can keep.** Run that seed again, and the same customers get in each other's way at the same moment, as often as you need to see why.

The code under test does not change for this. Taking turns and waiting are effects, so the test handles them, as it did with the shelf. It handles the clock too, so the 20 milliseconds in `help` pass at once.

A thousand good runs are strong evidence, not a proof. [Testing](testing.md) shows how to replay a seed and how to read a failure.

{{show self-service.krv | fun help}}

{{show self-service.krv | property "never sells}}

```console
$ korvai test examples/self-service.krv
FAIL  never sells a cup that is not there
      seed 0 failed: -1 cups left (at examples/self-service.krv:28:7)
      simplest schedule found, with 0 forced choice(s):
...
0 passed, 1 failed
```

## An actor takes one message at a time

So the shop hires a clerk, who is an actor: something that runs by itself and does what its messages ask. They queue in its mailbox, and it takes one at a time. The shelf is now the clerk's alone, so nobody else can take a cup between the look at the shelf and the sale. All that customers have is a `Ref`, an address to send messages to.

`receive` waits for the next message, and `clerk` calls itself to wait for another. There is no callback, no `async` and no `await`, and waiting [costs next to nothing](runtime.md).

{{show clerk.krv | type ClerkMsg | fun clerk}}

```console
$ korvai test examples/clerk.krv
ok    never sells a cup that is not there
1 passed, 0 failed
```

## A restart keeps the mailbox

Things go wrong that nobody thought of. Instead of guarding every line, you let the actor fail and start it again from a clean state. That is the work of a supervisor, an actor that looks after others.

Here `shop` starts one, called `owner`, and trips the clerk before anyone is served. The clerk comes back with the same mailbox. Only the message that it stumbled over is gone. Customers keep the `Ref` they had, those who were waiting get their answer, and nobody has to ask again.

`scope` holds it all together: when it ends, everything that was started in it has ended too.

{{motion restart}}

{{show clerk.krv | fun shop}}

## Every effect ends somewhere

Actors, supervision and time are effects too, so they show in the types. Pick one and follow its gold thread. It crosses every function that performs it, and is tied off where something handles it.

{{motion weave}}

| | `sell` | `clerk` | `shop` | `sold` |
| --- | --- | --- | --- | --- |
| `Shelf` | performs | performs | performs | handles |
| `Clock` | performs | performs | performs | performs |
| `Fail[String]` | | performs | handles | |
| `Actors` | | performs | performs | performs |
| `Supervision` | | | performs | performs |

Four functions of the shop with a clerk, `examples/clerk.krv`, and five of its effects. `sold` handles `Shelf` with a variable, as `main` did above. The clerk's failure ends in `shop`, at the supervisor. What is still performed on the right, the runtime handles.

## An error cannot get lost

A failure is an effect as well, so the row says which errors can come out of a function. An error goes up until a function has a case for it, and the others pass. This is how far each one gets in a shop:

{{motion layers}}

Forget one, and the program does not compile. [Layering errors](errors.md) builds this shop.

```korvai error
record Order(id: Int)
record Prices(all: Map[String, Int])

fun checkout(body: String, prices: String)
    : Int / {Fail[Invalid[Order] | Invalid[Prices]]} =
  body.parseJson[Order].id + prices.parseJson[Prices].all.size

fun reply(body: String, prices: String): String =
  recover({ "200 ${checkout(body, prices)}" }) {
    x: Invalid[Order] -> "400 ${x.message}"
  }
```

```output
demo.krv:9:3: error: this recover, which has no case for Invalid[Prices], performs Fail[Invalid[Prices]], but 'reply' must be pure
 9 |   recover({ "200 ${checkout(body, prices)}" }) {
   |   ^
   = fix: add Fail[Invalid[Prices]] to the row of 'reply', write / _, or handle it here
```

## The same calls between machines

One machine is not always enough. Run the program several times, each under a name of its own, and these nodes find each other. A `Ref` can then point to an actor on another node, and `send`, `ask` and `watch` work as before.

What is hard about it is a network that breaks: both sides go on, and neither knows about the other. In a test the whole cluster runs in one process, with a seed as above, and you cut the links yourself. In `examples/leader.krv` three nodes choose a leader, the leader is cut off for a while, and afterwards all have to agree again:

{{motion partition}}

```korvai part
partition(Node("a"), Node("b"))
partition(Node("a"), Node("c"))
Clock.sleep(20.seconds)
heal(Node("a"), Node("b"))
heal(Node("a"), Node("c"))
```

```console
$ korvai test examples/leader.krv
ok    every node agrees on the leader after a partition
1 passed, 0 failed
```

## What it runs on

A fiber is a light thread. Early Korvai gave each fiber and each actor a virtual thread of the JVM, and a message took 511 ns. To see where that time went, we built [Tokio](https://tokio.rs)'s scheduler in 500 lines of Java, and a message took 12 ns. It was never Java that was slow. That scheduler is now [Spindle](https://cajunsystems.github.io/spindle/), a library that you can use from Java without Korvai.

The catch: such code has to be cut into steps by hand. But a row already says where a function can wait, so Korvai's compiler does the cutting. You write plain functions like the clerk above, and get the first line of this table.

A message is sent and forgotten, an `ask` waits for the answer, and the last column is what it takes to start an actor. Less is better:

| ns, on 14 cores | a message | an `ask` | an actor |
| --- | --- | --- | --- |
| **Korvai** | **32** | **130** | **304** |
| Korvai on virtual threads | 511 | 6,496 | 8,651 |
| Tokio | 53 | 115 | 710 |
| Plain virtual threads, JDK 21 | 1,696 | 3,235 | 1,487 |

These are small benchmarks on one machine. The last row is from JDK 21, and [JDK 25 closes much of that gap](runtime.md#what-jdk-25-changes). [The whole story](runtime.md) has all of them, what we took from Tokio, and what is different.

## Your agent can read this too

No model has seen much Korvai, so guessing goes badly. Every page here is also plain Markdown at the same address ending in `.md`, and the compiler prints its errors and fixes as JSON. Paste this to start:

```prompt
Read {{site}}/agents.md before you write any Korvai. After every change run `korvai check --json <file>` and apply the fixes it gives, then run `korvai test <file>`.
```

Or run [`korvai agents`](cli.md#guide-for-ai-agents) in your project once: Codex, opencode, pi and Claude Code then find the rules by themselves.

- [agents.md](agents.md): the rules, and the mistakes to avoid
- [llms.txt]({{site}}/llms.txt): an index of every page
- [llms-full.txt]({{site}}/llms-full.txt): all of them in one file

## Where it stands

Korvai is young: phases 1 to 5 of its draft spec are built, and 0.6 may still [break programs](versions.md).

- **Works today:** type and effect checking, JVM bytecode and native executables, actors, supervision, bounded mailboxes, deterministic tests, files, JSON, HTTP, and clusters, real and simulated. Programs call Java, the JDK as well as libraries, and [Java calls Korvai](java.md#korvai-from-java).
- **Projects:** [several files, libraries from git and jars from Maven](project.md), which are the same on every machine.
- **Next:** clusters in production. The [roadmap](https://github.com/CajunSystems/korvai/blob/main/docs/roadmap.md) has what comes after it.

The [design notes](spec-review.md) keep the full list, with the reasons.

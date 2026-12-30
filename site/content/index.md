# See every effect in the type

Korvai is a statically typed language for the JVM. Concurrency, actors and supervision are ordinary effects: a function's type lists the ones it performs, and you choose what handles them.

Here is a whole program. A shop, three customers, two cups of tea, and a clerk who stumbles. The rest of this page takes it apart.

[Get started](start.md) [For AI agents](agents.md)

{{show shop.krv | // Three | fun sold}}

```console
$ korvai run examples/shop.krv
sold 2 cups to 3 customers
```

## Start with `main`

`main` stocks the shelf, opens a bank and runs the shop. Nothing here says what the program may do to the world, because Korvai works it out: `main` prints, waits and starts actors.

You can also ask why it needs one of its effects:

{{show shop.krv | fun main}}

```console
$ korvai why Clock examples/shop.krv
'main' performs Clock:
  examples/shop.krv:5:18: 'main' calls stocked with a function
  examples/shop.krv:5:31: the function calls bank
...
```

## A type that tells all

`sell` looks at the shelf and charges a customer. What stands after the `/` is its row: it performs `Shelf` and `Payments`, and nothing else. It cannot print, wait or start a thread.

Leave `Payments` out, and the program does not compile. The error comes with the fix.

{{show shop.krv | fun sell}}

```output shop.krv {Shelf, Payments} = => {Shelf} =
shop.krv:38:11: error: Payments.charge performs Payments, but 'sell' allows only {Shelf}
 38 |   else if charge(who, 350) { takeCup(); Bought }
    |           ^
    = fix: add Payments to the row of 'sell', or handle it here
```

## Every effect ends somewhere

Pick an effect and follow its gold thread. It crosses every function that performs it, and is tied off where something handles it.

{{motion weave}}

| | `sell` | `clerk` | `shop` | `main` |
| --- | --- | --- | --- | --- |
| `Shelf` | performs | performs | performs | handles |
| `Payments` | performs | performs | performs | handles |
| `Fail[String]` | | performs | handles | |
| `Actors` | | performs | performs | performs |
| `Supervision` | | | performs | performs |
| `Clock` | | | performs | performs |

The four functions of the program, and six of its effects. `main` handles `Shelf` with `stocked` and `Payments` with `bank`. The clerk's failure ends in `shop`, at the supervisor. What `main` still performs, the runtime handles.

## You decide what an effect does

`effect` only names the operations. A handler gives them a meaning, and `resume` goes on where the program had asked. This one keeps the cups in a variable; another could ask a database. `sell` would not change.

{{show shop.krv | effect Shelf}}

{{show shop.krv | fun stocked}}

## So a test needs no mocks

The test brings its own bank and remembers who has paid. No parameter is passed along, and no framework is involved.

{{show shop.krv | test "who cannot pay}}

```console
$ korvai test examples/shop.krv
ok    who cannot pay leaves the cup for others
ok    never sells a cup that is not there
2 passed, 0 failed
```

## One clerk, one customer at a time

The clerk is an actor: a fiber with a mailbox. Customers ask all at once, and the clerk serves one after the other, so nobody else can take a cup between the look at the shelf and the payment.

`clerk` calls itself to wait for the next message. There is no callback, no `async` and no `await`: `receive` just waits, and [costs next to nothing](runtime.md) while it does.

{{show shop.krv | type ClerkMsg | fun clerk}}

## Without the clerk, a race

Say that customers help themselves. That looks fine, and passes when you try it with one of them. With several, two see the same last cup.

A deterministic run depends only on its seed, so Korvai can try a thousand schedules, report one that fails, and replay it whenever you ask. Time is virtual there, and waiting takes none.

{{motion race}}

{{show self-service.krv | fun help}}

{{show shop.krv | property "never sells}}

```console
$ korvai test examples/self-service.krv
FAIL  never sells a cup that is not there
      seed 0 failed: -1 cups left (at examples/self-service.krv:28:7)
      simplest schedule found, with 0 forced choice(s):
...
0 passed, 1 failed
```

## The clerk stumbles, the shop goes on

`shop` starts a supervisor with one child, and trips the clerk before anyone is served. The supervisor starts the clerk again on the same mailbox. Callers keep the `Ref` they had, and what they sent is still there.

`scope` holds it all together: when it ends, everything that was started in it has ended too.

{{motion restart}}

{{show shop.krv | fun shop}}

## The same calls between machines

Run one program under several names and the nodes find each other. `send`, `ask` and `watch` work between them as they do within one. In a test, the whole cluster runs in one process, and you cut the links yourself. This is from another program, `examples/leader.krv`:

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

Early Korvai ran each fiber on a virtual thread, and a message took 511 ns. To see where that time went, we built [Tokio](https://tokio.rs)'s scheduler in 500 lines of Java, and called it spindle. A message took 12 ns. It was never Java that was slow.

The catch: such code has to be cut into steps by hand. But a row already says where a function can wait, so Korvai's compiler does the cutting. You write the clerk above, and get this:

| ns, on 14 cores | a message | an `ask` | an actor |
| --- | --- | --- | --- |
| **Korvai** | **32** | **130** | **304** |
| Korvai on virtual threads | 511 | 6,496 | 8,651 |
| Tokio | 53 | 115 | 710 |
| Plain virtual threads | 1,696 | 3,235 | 1,487 |

These are small benchmarks on one machine. [The whole story](runtime.md) has all of them, what we took from Tokio, and what is different.

## Your agent can read this too

No model has seen much Korvai, so guessing goes badly. Every page here is also plain Markdown at the same address ending in `.md`, and the compiler prints its errors and fixes as JSON. Paste this to start:

```prompt
Read {{site}}/agents.md before you write any Korvai. After every change run `korvai check --json <file>` and apply the fixes it gives, then run `korvai test <file>`.
```

- [agents.md](agents.md): the rules, and the mistakes to avoid
- [llms.txt]({{site}}/llms.txt): an index of every page
- [llms-full.txt]({{site}}/llms-full.txt): all of them in one file

## Where it stands

Korvai is young: phases 1 to 5 of its draft spec are built, and there are no releases yet, so you build it from source.

- **Works today:** type and effect checking, JVM bytecode and native executables, actors, supervision, bounded mailboxes, deterministic tests, and clusters, real and simulated.
- **Begun:** calling Java, the JDK as well as libraries.
- **Not yet:** calling Korvai from Java, a manifest for dependencies, and a network effect.

The [design notes](spec-review.md) keep the full list, with the reasons.

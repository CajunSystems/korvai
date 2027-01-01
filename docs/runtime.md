# The runtime

Fibers and actors in Korvai run on a scheduler of our own. It follows [Tokio](https://tokio.rs), the runtime that most asynchronous Rust programs use,
and it can do so because effects are in the types. This is how that came about.

## It began with virtual threads

The first Korvai started a virtual thread for each fiber and each actor. It is the obvious choice on the JVM: `receive` blocks the thread, and
the JDK sees to the rest. Handlers that pause used the continuations inside the JDK.

It worked, and it was slow. On an Apple M4 Pro a message between two actors took about 600 ns and an `ask` 2.7 to 6.5 µs, and two actors
that only talked to each other kept five cores busy.

## Was it Java, or the scheduler?

Tokio does the same in tens of nanoseconds. So either Java cannot, or something else was in the way. To find out, we wrote
**Spindle**: Tokio's scheduler, in about 500 lines of Java without dependencies. It has since become a library that you can use from Java, with [its own site](https://cajunsystems.github.io/spindle/) and [repository](https://github.com/CajunSystems/spindle).

| Nanoseconds, all cores | a message | an `ask` |
| --- | --- | --- |
| Spindle | 10 | 27 |
| Tokio | 40 | 86 |
| Virtual threads, without Korvai, on JDK 21 | 1,533 | 2,945 |
| Korvai then | 657 | 6,529 |

**It was the scheduler.** Java runs such code as fast as anything. That Spindle is ahead of Tokio here says little about Rust: in Spindle an actor
is its own mailbox and task, while the Tokio program has a channel and a task that know nothing of each other.

## What JDK 25 changes

The plain virtual threads above ran on JDK 21, and Korvai on JDK 25. JDK 25 hands a paused virtual thread to another core much faster. Spindle's
repository has [the same ping-pong on both](https://github.com/CajunSystems/spindle#speed), on a cloud machine with 4 x86 cores:

| Nanoseconds for a message, all cores | JDK 21 | JDK 25 |
| --- | --- | --- |
| Virtual threads, `LinkedTransferQueue` | 4,205 | 304 |
| Virtual threads, `LinkedBlockingQueue` | 4,287 | 1,035 |
| Spindle, with the continuations inside the JDK | 129 | 119 |

So the distance to plain virtual threads is much smaller on JDK 25 than the tables on this page show. How much smaller depends on the queue and on the machine, and it has not been
measured on the M4 Pro, or for more than ping-pong. The reason for a scheduler of our own still stands: Korvai's 657 ns were on JDK 25 already.

## The catch

Spindle was only that fast with code that nobody wants to write. A scheduler like Tokio's cannot stop a function in the middle. A task has to
return when it must wait, and remember where to go on. In Rust, `async` and `await` tell the compiler where that is. In Java you cut the function
into steps by hand.

We also tried it with plain functions and the continuations inside the JDK. A message took 122 ns then, as each switch alone costs about 110.

## The row knows

Korvai needs no `await`, because its types already say it. Look at the row of this function:

```korvai part
fun pong(peer: Ref[Msg]): Nothing / {Actor[Msg], Actors} = {
  receive()
  send(peer, Pong)
  pong(peer)
}
```

`Actor[Msg]` means that it may wait for a message. A function without a row can never wait. So the compiler knows where a function can stop, and makes the
steps itself. In outline:

```text
pong(peer):
  message = receive()
  if there is none yet:
    keep "after receive, with peer" in a small object, and return
  send(peer, Pong)
  go on from the top
```

If there is a message already, nothing is kept and nothing returns: it is a plain call. A paused fiber is a few such objects, not a stack. And a
function without effects is compiled as if none of this existed. [The compiler](compiler.md) has the details.

You write no `async`, and there are no two kinds of functions: `list.map(f)` works whether `f` waits or not.

## What comes from Tokio

| Idea | What it is for |
| --- | --- |
| A thread for each core, each with a queue of its own; who has nothing to do steals half of another's | Work spreads without a lock that all share |
| The task that was woken last runs next, up to 3 times in a row | If A sends to B, B runs at once on the same core, whose caches still have the message. A conversation keeps one core busy, not five |
| Nobody is woken while somebody is looking for work already, and at most half look at once | New work does not wake the whole machine |
| A look at the queue for all before every 61st task, and before every 8th while there are some in it | What comes from outside is not left waiting, and neither are those that did not fit into a queue, when all others always have something to do |
| A budget of 128 operations, then others get a turn | No actor can keep a core for itself |
| A timer wheel with 6 levels for each worker | The timeout of every `ask` costs the same few steps, whether it is 1 ms or an hour |
| Who has nothing to do waits for the sockets | Clusters need no thread for each connection |

## What is different

- **The same scheduler runs your tests.** `Runtime.deterministic(seed)` has one worker, a virtual clock, and a seed that decides who is next. That is how
  Korvai [finds races](https://cajunsystems.github.io/korvai/testing/) and replays them.
- **A long computation does not hold up others.** Code without effects cannot be stopped in the middle. If one keeps its thread for over a millisecond, a
  thread that watches gives what waited behind it to others, and fires its timers. If that goes on for about 3 ms on all threads at once, others take their
  place until they are done, and the system shares the processors among them. So you need not mark what takes long, or know. See
  [the measurements](#long-computations).
- **Calls that block are marked.** A Java method that may block has `Blocking` in its row, and gets a thread of its own. If nobody else needs the worker, it
  makes the call itself, which is cheaper. Up to 256 such calls get a real thread, and only beyond that virtual ones, of which no more can compute at once than
  there are processors.
- **Actors, supervision and handlers are part of it.** A mailbox is one atomic swap for each message, and a handler is an object that is passed along.

## Where it stands

The whole benchmark suite on the M4 Pro with 14 cores, on December 30, 2026. Nanoseconds for each message, `ask` or actor, with the cores kept busy in brackets:

| | ping-pong | 8 send to 1 | spawn | `ask` | 1,000 pairs |
| --- | --- | --- | --- | --- | --- |
| **Korvai** | 32 (1.0) | 80 | 304 | 130 (1.9) | 9 |
| Korvai on virtual threads | 511 (2.8) | 154 | 8,651 | 6,496 (5.3) | 121 |
| Spindle, steps written by hand | 12 (1.0) | 92 | 326 | 28 (1.0) | 8 |
| Tokio | 53 (1.7) | 276 | 710 | 115 (1.7) | 22 |
| actix | 67 (1.0) | 427 | 417 | 244 (1.0) | 23 |
| kameo | 356 (1.6) | 373 | 2,149 | 376 (1.6) | 71 |
| Virtual threads, on JDK 21 | 1,696 (3.3) | 83 | 1,487 | 3,235 (3.4) | 61 |

Before you quote these:

- **They measure messages and nothing else.** A program that does real work in between will see less of a difference.
- **They are from one machine, and Korvai's are provisional.** Korvai ran on an older build of JDK 25 than it asks for, and the others on their own runtimes, Tokio with its
  usual channels.
- **The virtual threads in the last row are those of JDK 21.** [JDK 25 closes much of that gap](#what-jdk-25-changes).
- **Compare within a table only.** The machine was slower on the second day.
- **An `ask` is a little slower than with Tokio**, and far from what Spindle shows is possible. A part of that is what it does more: it has a timeout, and it hears if the actor ends.

[How the scheduler works](architecture.md) goes into its parts, for whoever wants to change it. [How it was built](https://github.com/CajunSystems/korvai/blob/main/docs/runtime-rewrite.md) has the design, what each step found, and what went wrong on the way.

## Long computations

A server on 4 cores that answers small requests and reads files, while some of its requests compute for about half a second each. Half of the small ones took no longer
than this, in milliseconds:

| At once | A small request, before | now | One that reads a file, before | now |
| --- | --- | --- | --- | --- |
| 4 computations | 46 | 0.2 | 173 | 0.4 |
| 8 computations | 480 | 0.3 | 990 | 0.5 |
| 8 that compute in Java, with `Blocking` | 0.6 | 0.3 | 550 | 0.5 |

- **The computations take a little longer**, as the others now get their part of the processors.
- **There is a limit:** 8 more threads for each processor. If even more compute, the rest waits as before. So `par` over a list whose items each need much memory
  should say how many run at once: `par(xs, f, atMost = 4)`.

## Thanks

To the authors of Tokio, whose scheduler is a joy to read, and to Carl Lerche for [Making the Tokio scheduler 10x faster](https://tokio.rs/blog/2019-10-scheduler), which explains why it is
the way it is. Spindle and `korvai.rt` are written from scratch in Java; the ideas in the table above are theirs.

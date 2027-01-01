# How the scheduler works

This is for whoever wants to change the scheduler, or to know why it is as it is. It describes the code in [`src/main/java/korvai/rt`](https://github.com/CajunSystems/korvai/tree/main/src/main/java/korvai/rt) as it is now.

- [The runtime](runtime.md) tells the story: why not virtual threads, what comes from Tokio, and how fast it is.
- [The compiler](compiler.md) says how a function is made so that it can pause.
- [What is guaranteed](semantics.md) says what a program can count on.

## The parts

```text
 a fiber, an actor, a connection          each is a Task: an object, not a thread
        | wake
        v
 +- LiveWorker ------------+  +- LiveWorker ------------+   one per processor,
 | slot    the last woken  |  | slot                    |   each with a thread
 | local   up to 256 tasks |<-+ local        steals half|
 | timers  a wheel         |  | timers                  |
 +----------+--------------+  +----------+--------------+
            | too many                   |
            v                            v
 +- Live -------------------------------------------------+
 | injector   one queue for all: what comes from outside, |
 |            and what did not fit                        |
 | idle       the workers that sleep                      |
 +--------------------------------------------------------+
   Monitor    one thread that helps when a worker is busy with one task for long
   Driver     waits for the sockets, on the thread of a worker without work
   Blocking   threads for calls of Java that may block
```

| Class | What it is |
| --- | --- |
| `Task` | What can be run. Its state decides alone whether it is |
| `Fiber`, `Actor` | A task that runs code of the program. An actor is a fiber with a mailbox |
| `Job` | A task of the runtime itself that has a socket or waits for a time: connections, the HTTP server, clusters |
| `Ctx` | What running code knows about its fiber: the worker, the handlers, and how to pause |
| `Scheduler` | Decides what runs next. `Live` does so for real, and `Sim` [for tests](#deterministic-runs) |
| `Worker` | What a task may ask of whoever runs it. `LiveWorker`, `Monitor` and the one of `Sim` |

## The life of a task

```text
           a wake                a worker takes it               it is over
   IDLE ------------> SCHEDULED -------------------> RUNNING ---------------> DONE
    ^                     ^                          |  |  |
    |                     |       others go first    |  |  |
    |                     +--------------------------+  |  | a wake
    |                     |                             |  v
    |                     +-----------------------------+- NOTIFIED
    |                          it has to wait,          |
    |                          or others go first       |
    +---------------------------------------------------+
                          it has to wait
```

- **Only who moves a task from `IDLE` to `SCHEDULED` puts it into a queue.** All other wakes at that time do nothing. So a thousand messages to an actor are one entry.
- **Whoever wakes one that runs makes it `NOTIFIED`.** It was perhaps just about to wait, so it runs once more and looks again.
- **An entry in a queue is only a hint.** Whoever takes one has to move the task from `SCHEDULED` to `RUNNING`, and drops the entry if that fails. So it does no harm if a task is in two queues,
  which is how `Monitor` can help without asking the worker.
- **A wake says nothing about why.** The fiber asks what it waits for, `Wait.ready()`, and goes on waiting if that is not there. So to wake too often costs time and breaks nothing. To
  wake too seldom is a program that hangs.

## How a fiber pauses

A fiber has no thread. What it needs while it waits is on the heap. `receive()` in `f`, which `g` has called, with an empty mailbox:

```text
 1. receive   sets cx.wait and cx.unwinding, and returns
 2. f         sees unwinding, puts a frame with its locals into cx.chain, returns
 3. g         does the same
 4. Fiber     has its thread back: poll gives PENDING, and the task becomes IDLE.
              The worker takes another

    ... a message comes: wake, SCHEDULED, and any worker takes it ...

 5. Fiber     asks wait.ready(), takes the message, resumes the frame of f with it
 6. f         runs to its end, and what it gives goes to the frame of g
```

If the message is there already, none of this happens: `receive` returns it, and nothing is allocated.

- **Cancelling** is a wake too. In step 5 the fiber sees that its region is cancelled, and resumes the frame with an `Unwind` instead of a value. That runs the `finally` blocks.
- **A handler that somebody needs** is served in step 5 first, see `Fiber.serve`.
- **More than 2,048 calls inside each other** leave the thread in the same way and go on at once, so a deep recursion needs no deep stack.
- **A function that cannot pause by its type**, but runs a runtime of its own inside, has to keep its stack. Then the worker's thread blocks, and [another takes its place](#long-computations-and-blocked-workers), see `Worker.await`.

## What a worker runs next

`LiveWorker.next()` and `run()` look in this order, and take the first task they find:

| | Where | Why there |
| --- | --- | --- |
| 1 | Every 61st time: the timers, the sockets and the queue for all | Else they would wait for as long as this worker has something of its own |
| 2 | Every 8th time, if the last look found something in the queue for all: that queue | Fibers that did not fit into a queue would get one turn in 61. More often than every 8th costs more than it gives, as all workers meet there |
| 3 | The slot, up to 3 times in a row | If A sends to B, B runs next on the same processor, whose caches still have the message |
| 4 | Its own queue | First in, first out, so all have their turn |
| 5 | The queue for all | |
| 6 | Half of what is in the queue of another, starting at a random one | Only if [not too many](#waking-and-sleeping) search already |
| 7 | Nothing: it sleeps | |

**Where a woken task goes.** Into the slot of the worker that the caller runs on. What was there goes to the end of that worker's queue. If the caller is no worker, such as the thread of a call of Java, it goes to
the queue for all. If a worker's queue is full, the older half of it goes there too. A task that only gets into the slot wakes
nobody else, as its turn comes next.

**When a fiber gives up its turn.** Each operation takes one from a budget of 128. When that is used up, `letOthers` looks whether anybody waits here. If not, the fiber gets another 128 and stays where its
caches are. Code without operations cannot be made to stop, see [below](#long-computations-and-blocked-workers).

## Waking and sleeping

To wake a thread takes some microseconds, far longer than a message. So the rules are about waking as few as possible without leaving work behind. They are Tokio's:

1. New work wakes a sleeping worker only if **nobody is searching**. Whoever searches will find it.
2. **At most half** of the workers search at once.
3. The last one that stops searching because it **has found something wakes another**. So if there is a lot to do, more and more wake up.
4. Who goes to sleep says so first, and **then looks at every queue once more**.

The fourth closes the gap between the two sides:

```text
   who adds a task                      who goes to sleep
   1. puts it into a queue              1. puts itself on the list of the idle
   2. looks who is idle                 2. looks at every queue
```

Whatever the order, at least one of them sees the other. That only holds if no write is still on its way when the read after it happens, so [these fields are `volatile`](#rules-that-keep-it-correct).

**How one sleeps.** Until the next of its timers, or for good. If the program has sockets and nobody waits for them yet, it waits in `Driver`, which ends for a socket, a timer or a wake alike. So no thread is there only for
sockets.

## Timers

Each worker has a wheel with 6 levels of 64 slots, of a millisecond each in the lowest. To set and to take back a timer takes the same few steps however far away it is, and nearly all are taken back: every `ask` sets one.

- **Only the worker itself changes its wheel.** A fiber that has moved to another worker leaves a note for the first one, `disarmRemotely`.
- **A timer may be late, but never early.**
- **Due timers fire** at every 61st task, when a fiber asks whether others wait, before the worker sleeps, and by `Monitor` if the worker is busy with one task.

## Long computations and blocked workers

Code without effects has no place where it could stop. `Monitor` is a thread that looks at all workers every millisecond, and sleeps while all of them do. Each worker counts up when it starts a task and when it ends one. If the
number is odd and the same as at the last look, the worker is still in the same task.

| The same task | What `Monitor` does |
| --- | --- |
| at one look after another | Puts what is in the worker's slot into the queue for all, and fires its timers. Others can steal from its queue anyway |
| at 3 looks or more, and **all that are awake** are that far | Counts them as blocked, if something waits. Each gets a stand-in: one that sleeps, or a new worker |

As long as one worker gets through its tasks, all have their turn, so nobody needs a stand-in. That also keeps a busy machine from starting threads only because one did not get a processor for some milliseconds.

If all workers are in one task each, `Monitor` also runs the `Job`s that wait, a turn at a time, so that other nodes of a cluster do not take this one for dead.

There are at most 8 more threads for each processor. What comes then waits, as each computation may also need memory.

**Afterwards** there is one worker too many. The one that has computed notices first, puts what it has into the queue for all and sleeps. No worker ever ends, as the next such time may come soon.

`Live` counts in this way:

```text
 busy = workers - blocked - idle        never more than the processors for long
```

A worker that blocks its thread, because code that cannot pause has to wait, says so itself with `Live.blocks`, and the rest is the same.

## Calls of Java that may block

`Blocking` decides where a call runs:

| | Where | |
| --- | --- | --- |
| It is a method of Java, nothing else needs this worker or this fiber, and no other worker is blocked | On the thread of the worker itself | To wake two threads takes longer than most calls. If something comes meanwhile, another worker is there for it |
| Otherwise | On one of up to 256 threads, which are kept for 10 seconds | The fiber pauses, and the thread wakes it |
| All 256 are taken | On a virtual thread, and in a native executable on a new one | Of virtual threads only as many compute at once as there are processors. So they come last |

**To cancel a call** interrupts its thread, and waits until it has ended. The thread goes on to the next call afterwards, so `begin`, `end` and `stop` take care that no interrupt comes too late and gets to that one.

## Deterministic runs

`Runtime.deterministic(seed)` runs the same fibers, actors and handlers on another `Scheduler`, `Sim`:

| | `Live` | `Sim` |
| --- | --- | --- |
| Workers | One for each processor, and stand-ins | One |
| Who is next | The order above | The seed decides, among all that can go on |
| A fiber can lose its turn | After 128 operations | Before each operation |
| Time | The clock of the system | Stands still until all wait, and then jumps to the next timer |
| All wait, and there is no timer | It waits | A panic that says who waits for what |

`Worker` is the line between the two. A task learns from nothing else where it runs, and that is why a test sees the same runtime as production.

`Sim` has no threads, so it finds races in programs and in handlers, but none between the workers of `Live`. [Other tests](#how-to-check-a-change) are for those.

## Rules that keep it correct

Most of these were a bug once, here or in [Spindle](https://github.com/CajunSystems/spindle).

1. **The worker comes from `cx.worker`, and is never remembered over a pause.** The fiber may go on elsewhere. The same goes for `Thread.currentThread()` and everything that belongs to a thread.
2. **No lock is held over a pause.**
3. **Only the owner pushes into its queue, uses its slot and changes its wheel.** All others take from the head of the queue, or ask.
4. **Where two sides each write and then read what the other writes, both need `volatile`**, not release and acquire:

   | One side | The other |
   | --- | --- |
   | puts a message into a mailbox, reads the state of the task | sets `RUNNING`, reads the mailbox |
   | puts a task into a queue, reads how many are idle | says that it is idle, reads the queues |
   | cancels a region, wakes its fiber | sets `RUNNING`, reads whether it is cancelled |

5. **Change what somebody waits for first, and wake them afterwards.**
6. **Nothing but a wake ends a wait.** To cancel a fiber wakes it. Who adds a `Wait` has to find all other ways in which it can end, also that the other side is gone, and wake the fiber there.
7. **Each worker that is counted is given back once**, whatever ends its task. `isBlocked` and `isInCall` change only with the lock of `Live`.
8. **The thread of a worker is left as it was found.** An interrupt that was meant for one task must not get to the next.

## The numbers

| | | Where |
| --- | --- | --- |
| Workers | One for each processor | `Live` |
| Operations before others get a turn | 128 | `LiveWorker.BUDGET` |
| Times in a row that the slot goes first | 3 | `LiveWorker.SLOT_POLLS` |
| A look at the queue for all | Every 61st task, or every 8th | `LiveWorker.INJECTOR_INTERVAL`, `CROWDED_INTERVAL` |
| Room in a worker's queue | 256 | `LocalQueue.CAP` |
| Stack of a worker | 16 MB, for 2,048 calls inside each other | `LiveWorker.STACK`, `Ctx.MAX_DEPTH` |
| Frames of a fiber on the heap | About a million, then it is a stack overflow | `Ctx.MAX_FRAMES` |
| A look at all workers | Every millisecond | `Monitor.INTERVAL` |
| Looks until a computation is long | 3 | `Monitor.LONG` |
| More threads for long computations | 8 for each processor | `Live.MOST_FOR_EACH` |
| Threads for calls of Java | 256, then virtual ones | `Blocking.THREADS` |

The budget, the slot's 3 times, every 61st task and the room in a queue are Tokio's. Measure before you change one, with many cores and with few.

## How to check a change

| What | Finds |
| --- | --- |
| `RuntimeSchedulerTest` | Work that is left lying, too many or too few workers, long computations, calls of Java, interrupts |
| `RuntimeStressTest` | Messages that are lost or come twice, with many workers on few processors |
| `CancellationTest` | Each way to wait, with each way to end it |
| `EndingHandlersTest`, `RandomHandlersTest` | Programs that nobody has thought of |
| `RuntimeSimTest` | A seed that gives another schedule than before |

`./gradlew check` runs the tests in four variants: compiled and interpreted, and both again with a pause at every operation. So code runs that otherwise needs bad luck. The tests of `korvai.rt` itself, whose
names begin with `Runtime`, are only in the first two.

**Then break your change on purpose,** such as by leaving out the wake, and look whether a test fails. If none does, the next one who changes this will not notice either.

A hang often needs a machine with too much to do. Run the test in a loop, with a busy program for each processor beside it.

`./gradlew runtimeBench` measures messages. Look at how many cores are kept busy too: it is easy to be faster with all of them awake.

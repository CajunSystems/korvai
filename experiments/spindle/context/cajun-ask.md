# Where Cajun's `ask` time goes

Cajun HEAD (0.7.2), JDK 21.0.9, Apple M4 Pro. Measured with `bench.AskProfile` (`cajun-bench/src/main/java/bench/AskProfile.java`) and Java Flight Recorder (`ask-virtual.jfr`, `ask-virtual-patched.jfr`).

## The same request/reply, done three ways

Microseconds per request, median of 5 runs of 200k sequential requests:

| How | Driver on a platform thread | Driver on a virtual thread |
|---|---|---|
| Cajun `pid.ask(..).get()` | 12.1 | 7.9 (rises to 9.1 in a longer run) |
| Cajun `tell`, with a `CompletableFuture` in the message | 10.4 | 3.4 |
| No Cajun: a virtual thread doing `take()` on a `LinkedBlockingQueue` | 9.5 | 4.1 |

1. **When the caller is a platform thread, the JDK sets the floor.** Waking a parked platform thread and handing off to a virtual thread costs about 9.5 µs with no Cajun at all. The suite's `ask` scenario calls from `main`, so it mostly measures this hand-off. Korvai's `ask` (7.4 µs) is called from an actor, which is a virtual thread. To compare the two fairly, drive Cajun's `ask` from a virtual thread or an actor too.
2. **Cajun's message delivery costs nothing extra.** Request/reply through a plain Cajun `tell` (3.4 µs) is as fast as the raw-JDK baseline (4.1 µs).
3. **The extra cost of `ask` (about 4.5–5.7 µs on a virtual thread) comes from its timeout.** It is not caused by delivering the message.

## Root cause: cancelled timeouts stay in the queue

Each `ask` calls `delayScheduler.schedule(timeoutTask, 5 s)` and cancels the task when the reply arrives. `Executors.newScheduledThreadPool` leaves **cancelled tasks in its queue until their delay runs out** (`removeOnCancel=false` is the JDK default). The effect:

- At ~9 µs per ask, about **550k dead tasks** sit in a single heap behind a single lock.
- About 5 s after the first ask, those tasks start to come due. From then on, the scheduler threads wake for each one and pop it (`DelayedWorkQueue.take`, `finishPoll`, `siftDown` on a heap of ~550k entries). They compete for the queue's lock with the `schedule()` call inside `ask`.
- In the profile, the 4 `actor-system-scheduler` threads take **~20% of all CPU samples**. Messaging itself is in the low single digits. `ActorSystem.shutdown()` appears in the profile as well, because it drains that queue.
- This explains why a run starts at **5.5 µs per ask and settles at 9.1 µs once it is past ~5 s**. Short benchmarks don't see the slowdown, but long-running services do.

## Fix (tested, then reverted so the benchmark stays on unmodified Cajun)

`cajun-ask-remove-on-cancel.patch`, which adds one call after the scheduler is created:

```java
if (this.delayScheduler instanceof java.util.concurrent.ScheduledThreadPoolExecutor stpe) {
    stpe.setRemoveOnCancelPolicy(true);
}
```

With the patch, a virtual-thread driver goes from **9.1 to 6.1 µs per ask (−33%)** and stays flat over time. The suite's platform-driver `ask` doesn't change (13.1 µs), because the platform-thread wake-up dominates it.

## What is left, and further ideas (not tested)

The patched profile shows timeout `schedule` + `cancel` at ~11% of samples and `UUID.randomUUID()` at ~4%. Most of the rest is the JDK unparking virtual threads, which every framework on the JVM pays.

- **Don't create a scheduler task for each `ask`.** Store the deadline in the `PendingAskRequest` and let a single periodic sweep, every 50–100 ms, time out the expired entries. Timeouts are seconds long, so a coarse sweep is enough, and the hot path then never takes the scheduler lock or wakes a scheduler thread. This should recover most of the remaining ~2.7 µs gap to a plain `tell`.
- **Use an `AtomicLong` counter for request IDs instead of `UUID.randomUUID()`.** That saves 0.2 µs single-threaded. More importantly, it removes contention on a shared `SecureRandom` when many threads ask at once.
- **Side finding about `spawn`:** `MailboxProcessor.start()` blocks the spawning thread on a `readyLatch` until the new actor's virtual thread is running. Every spawn therefore costs a full thread hand-off. That probably explains much of the 14 µs per spawn. Not profiled.

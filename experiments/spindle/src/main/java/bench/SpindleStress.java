package bench;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import spindle.Actor;
import spindle.Ask;
import spindle.Coro;
import spindle.Ctx;
import spindle.Frame;
import spindle.Oneshot;
import spindle.Spindle;
import spindle.Task;

/**
 * Randomized stress test for spindle. Runs random scenarios of random size for a given time, each aimed at
 * one race-prone path, and checks exact delivery: counts, checksums and per-sender FIFO order. A scenario
 * that doesn't finish within the timeout is reported as a hang (a lost wake-up).
 *
 *   SpindleStress <workers> <seconds> [seed]
 */
public final class SpindleStress {

    static final long TIMEOUT_S = 30;

    static final class Fn<M> extends Actor<M> {
        private final Predicate<M> h;
        Fn(Spindle rt, Predicate<M> h) { super(rt); this.h = h; }
        @Override protected void receive(M m) { if (!h.test(m)) stop(); }
    }

    static final class Once extends Task {
        private final Runnable body;
        Once(Spindle rt, Runnable body) { super(rt); this.body = body; }
        @Override protected Poll poll() { body.run(); return Poll.READY; }
    }

    final Spindle rt;
    final SplittableRandom rnd;
    final int workers;
    long checks;

    SpindleStress(int workers, long seed) {
        this.workers = workers;
        this.rt = new Spindle(workers);
        this.rnd = new SplittableRandom(seed);
    }

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    static void await(CountDownLatch l, String scenario) throws InterruptedException {
        if (!l.await(TIMEOUT_S, TimeUnit.SECONDS))
            throw new AssertionError("HANG in " + scenario + ": " + l.getCount() + " still outstanding after " + TIMEOUT_S + " s");
    }

    // 1. Random mesh: messages hop between random actors until their TTL runs out. Exercises the LIFO slot,
    //    stealing, overflow to the injector, and wakes that arrive while an actor is running.
    void mesh() throws InterruptedException {
        int actors = 1 + rnd.nextInt(2000);
        int initial = 1 + rnd.nextInt(5000);
        int ttl = rnd.nextInt(200);
        long expected = (long) initial * (ttl + 1);
        AtomicLong delivered = new AtomicLong();
        CountDownLatch done = new CountDownLatch(1);
        List<Fn<Integer>> as = new ArrayList<>(actors);
        long seed = rnd.nextLong();
        for (int i = 0; i < actors; i++) {
            SplittableRandom r = new SplittableRandom(seed + i);
            as.add(new Fn<>(rt, t -> {
                if (delivered.incrementAndGet() == expected) done.countDown();
                if (t > 0) as.get(r.nextInt(as.size())).tell(t - 1);
                return true;
            }));
        }
        rt.spawn(new Once(rt, () -> { for (int i = 0; i < initial; i++) as.get(i % actors).tell(ttl); }));
        await(done, "mesh(actors=" + actors + ", initial=" + initial + ", ttl=" + ttl + ")");
        Thread.sleep(2);   // a duplicate delivery would show up as an over-count
        check(delivered.get() == expected, "mesh delivered " + delivered.get() + ", expected " + expected);
        checks++;
    }

    // 2. Fan-in with FIFO: producers (actors on workers, and plain threads outside the runtime) send
    //    numbered messages to one sink, which checks that each producer's messages arrive in order, once.
    record Seq(int producer, long n) {}

    void fanIn() throws InterruptedException {
        int actorProducers = rnd.nextInt(16);
        int threadProducers = rnd.nextInt(4) + (actorProducers == 0 ? 1 : 0);
        int producers = actorProducers + threadProducers;
        long per = 1 + rnd.nextInt(50_000);
        int chunk = 1 + rnd.nextInt(300);   // actor producers send in chunks and re-tell themselves: yields
        long[] next = new long[producers];
        long[] left = {producers * per};
        String[] err = {null};
        CountDownLatch done = new CountDownLatch(1);
        Fn<Seq> sink = new Fn<>(rt, s -> {
            if (s.n() != next[s.producer()] && err[0] == null)
                err[0] = "producer " + s.producer() + ": got " + s.n() + ", expected " + next[s.producer()];
            next[s.producer()] = s.n() + 1;
            if (--left[0] == 0) { done.countDown(); return false; }
            return true;
        });
        for (int p = 0; p < actorProducers; p++) {
            int id = p;
            long[] sent = {0};
            @SuppressWarnings("unchecked")
            Fn<Object>[] self = new Fn[1];
            self[0] = new Fn<>(rt, m -> {
                for (int i = 0; i < chunk && sent[0] < per; i++) sink.tell(new Seq(id, sent[0]++));
                if (sent[0] < per) { self[0].tell(m); return true; }
                return false;
            });
            self[0].tell(Boolean.TRUE);
        }
        List<Thread> ts = new ArrayList<>();
        for (int p = actorProducers; p < producers; p++) {
            int id = p;
            boolean pauses = rnd.nextBoolean();
            ts.add(Thread.ofPlatform().start(() -> {
                for (long n = 0; n < per; n++) {
                    sink.tell(new Seq(id, n));
                    if (pauses && (n & 1023) == 0) Thread.onSpinWait();
                }
            }));
        }
        String what = "fanIn(actorProducers=" + actorProducers + ", threadProducers=" + threadProducers + ", per=" + per + ", chunk=" + chunk + ")";
        await(done, what);
        for (Thread t : ts) t.join();
        check(err[0] == null, what + ": FIFO broken: " + err[0]);
        checks++;
    }

    // 3. Ask storm: concurrent askers against shared counters. Every reply must be unique, and the replies
    //    must add up to 1 + 2 + ... + n per counter.
    static final class Asker extends Task {
        final Fn<Oneshot<Long>> counter;
        final long n;
        final CountDownLatch done;
        final long[] sum;
        Oneshot<Long> pending;
        long i, mySum;

        Asker(Spindle rt, Fn<Oneshot<Long>> counter, long n, CountDownLatch done, long[] sum) {
            super(rt);
            this.counter = counter; this.n = n; this.done = done; this.sum = sum;
        }

        @Override protected Poll poll() {
            for (int k = 0; k < 64; k++) {
                if (pending == null) { pending = new Oneshot<>(); counter.tell(pending); }
                Long v = pending.poll(this);
                if (v == null) return Poll.PENDING;
                mySum += v;
                pending = null;
                if (++i == n) {
                    synchronized (sum) { sum[0] += mySum; }
                    done.countDown();
                    return Poll.READY;
                }
            }
            return Poll.YIELD;
        }
    }

    void askStorm() throws InterruptedException {
        int askers = 1 + rnd.nextInt(64);
        long each = 1 + rnd.nextInt(20_000);
        long[] count = {0};
        Fn<Oneshot<Long>> counter = new Fn<>(rt, f -> { f.complete(++count[0]); return true; });
        CountDownLatch done = new CountDownLatch(askers);
        long[] sum = {0};
        for (int a = 0; a < askers; a++) rt.spawn(new Asker(rt, counter, each, done, sum));
        String what = "askStorm(askers=" + askers + ", each=" + each + ")";
        await(done, what);
        long n = askers * each;
        synchronized (sum) { check(sum[0] == n * (n + 1) / 2, what + ": reply sum " + sum[0] + ", expected " + n * (n + 1) / 2); }
        checks++;
    }

    // 4. Idle wake-ups: an outside thread sends one message, waits for the reply, and sleeps a little so the
    //    workers park in between. A lost wake-up shows as a hang.
    void idleWakeups() throws InterruptedException {
        int rounds = 50 + rnd.nextInt(300);
        Fn<CountDownLatch> echo = new Fn<>(rt, l -> { l.countDown(); return true; });
        Fn<CountDownLatch> relay = new Fn<>(rt, l -> { echo.tell(l); return true; });
        for (int i = 0; i < rounds; i++) {
            CountDownLatch l = new CountDownLatch(1);
            (rnd.nextBoolean() ? relay : echo).tell(l);
            await(l, "idleWakeups(round " + i + " of " + rounds + ")");
            int pause = rnd.nextInt(4);
            if (pause == 1) Thread.onSpinWait();
            else if (pause == 2) Thread.sleep(0, 50_000);
            else if (pause == 3) Thread.sleep(1);
        }
        checks++;
    }

    // 5. Spawn tree: each actor spawns `fan` children until `depth`, each leaf reports to a collector.
    //    Wide fan-out overflows the 256-slot local queue into the injector.
    void spawnTree() throws InterruptedException {
        int fan = 1 + rnd.nextInt(600);
        int depth = 1 + rnd.nextInt(fan > 30 ? 2 : fan > 6 ? 4 : 8);
        long leaves = 1;
        for (int d = 0; d < depth; d++) leaves *= fan;
        if (leaves > 2_000_000) { depth = 1; leaves = fan; }
        long expected = leaves;
        long[] got = {0};
        CountDownLatch done = new CountDownLatch(1);
        Fn<Object> collector = new Fn<>(rt, m -> {
            if (++got[0] == expected) { done.countDown(); return false; }
            return true;
        });
        int f = fan, dep = depth;
        rt.spawn(new Once(rt, () -> spawnNode(f, dep, collector)));
        await(done, "spawnTree(fan=" + fan + ", depth=" + depth + ")");
        checks++;
    }

    void spawnNode(int fan, int depth, Fn<Object> collector) {
        new Fn<Integer>(rt, d -> {
            if (d == 0) collector.tell(Boolean.TRUE);
            else for (int i = 0; i < fan; i++) spawnNode(fan, d - 1, collector);
            return false;
        }).tell(depth);
    }

    // The rest runs compiled code (Compiled.java): direct style, pausing by unwinding.

    Coro coro(Compiled.Body body, Consumer<Throwable> ended) {
        return new Coro(rt) {
            @Override protected void body(Ctx cx) { body.run(cx); }
            @Override protected void ended(Throwable t) { ended.accept(t); }
        };
    }

    // 6. Pairs that ping-pong with a pausing call some levels in. Both ends have to finish.
    void pingPongs() throws InterruptedException {
        int pairs = 1 + rnd.nextInt(300), depth = rnd.nextInt(6);
        long rounds = 1 + rnd.nextInt(2000);
        CountDownLatch done = new CountDownLatch(2 * pairs);
        AtomicReference<Throwable> err = new AtomicReference<>();
        Consumer<Throwable> ended = t -> { if (t != null) err.set(t); done.countDown(); };
        for (int i = 0; i < pairs; i++) {
            Coro[] pinger = new Coro[1];
            Coro ponger = coro(cx -> Compiled.deepPongLoop(cx, pinger[0], depth), ended);
            pinger[0] = coro(cx -> Compiled.pinger(cx, ponger, rounds, (m, from) -> {}), ended);
            pinger[0].tell(Compiled.Go.I);
        }
        String what = "pingPongs(pairs=" + pairs + ", rounds=" + rounds + ", depth=" + depth + ")";
        await(done, what);
        check(err.get() == null, what + ": " + err.get());
        checks++;
    }

    /** What one asker has seen. Only it writes this, and it is read once the asker has ended. */
    static final class Tally { long ok, sum, timedOut, gone, early; }

    // fun asker(c, n) = { repeat n: recover({ tally(ask(c, { r -> Incr(r) }, d)) }) { e -> tally(e) } }
    static final class F_asker extends Frame {
        final Coro c;
        final long n, nanos;
        final Tally tally;
        long i, start;
        F_asker(Coro c, long n, long nanos, Tally tally) { this.c = c; this.n = n; this.nanos = nanos; this.tally = tally; }
        @Override public Object resume(Ctx cx, Object v) { return go(cx, v, null); }
        @Override public Object resumeThrow(Ctx cx, Throwable t) { return go(cx, null, t); }
        Object go(Ctx cx, Object v, Throwable at) {
            for (;;) {
                try {
                    if (at != null) throw Ctx.sneaky(at);
                    if (v != null) { tally.ok++; tally.sum += (Long) v; i++; }
                    if (i == n) return Compiled.UNIT;
                    start = System.nanoTime();
                    v = Ask.ask(cx, c, Compiled.INCR, nanos);
                    if (cx.unwinding) { cx.push(this); return null; }
                } catch (Ctx.Failure f) {
                    at = null;
                    v = null;
                    i++;
                    if (f.error == Ask.Error.GONE) tally.gone++;
                    else {
                        tally.timedOut++;
                        if (System.nanoTime() - start < nanos) tally.early++;
                    }
                }
            }
        }
    }

    // 7. Asks with a timer each. The actor answers all of them, or none, or ends after some, or is about as slow as the
    //    timeout, so that answer and timer race. An ask must end in exactly one way, and never time out early.
    void askTimers() throws InterruptedException {
        int askers = 1 + rnd.nextInt(64), mode = rnd.nextInt(4);
        long each = 1 + rnd.nextInt(mode == 0 ? 10_000 : mode == 1 ? 10 : 200);
        long total = askers * each, answers = mode == 1 ? 0 : mode == 2 ? rnd.nextLong(total) : total;
        long nanos = mode == 1 ? 1 + rnd.nextInt(5_000_000) : mode == 3 ? 1 + rnd.nextInt(1_500_000) : 60 * Compiled.SECOND;
        long[] count = {0};
        Coro counter = coro(cx -> new Frame() {
            @Override public Object resume(Ctx cx, Object m) {
                for (;; m = Coro.receive(cx)) {
                    if (cx.unwinding) { cx.push(this); return null; }
                    if (m == null) continue;
                    if (mode == 1) continue;
                    if (mode == 3 && (count[0] & 7) == 0) for (long t = System.nanoTime(); System.nanoTime() - t < 100_000; ) Thread.onSpinWait();
                    if (count[0] == answers) return Compiled.UNIT;   // without an answer to this one
                    Coro.send(cx, ((Compiled.Incr) m).replyTo(), ++count[0]);
                }
            }
        }.resume(cx, null), t -> { if (t != null && !(t instanceof Ctx.Unwind)) t.printStackTrace(); });
        CountDownLatch done = new CountDownLatch(askers);
        Tally[] ts = new Tally[askers];
        for (int a = 0; a < askers; a++) {
            Tally t = ts[a] = new Tally();
            rt.spawn(coro(cx -> new F_asker(counter, each, nanos, t).go(cx, null, null), e -> { if (e != null) e.printStackTrace(); else done.countDown(); }));
        }
        String what = "askTimers(askers=" + askers + ", each=" + each + ", mode=" + mode + ", nanos=" + nanos + ")";
        await(done, what);
        Tally all = new Tally();
        for (Tally t : ts) { all.ok += t.ok; all.sum += t.sum; all.timedOut += t.timedOut; all.gone += t.gone; all.early += t.early; }
        String got = what + ": ok=" + all.ok + " timedOut=" + all.timedOut + " gone=" + all.gone + " early=" + all.early + " sum=" + all.sum;
        check(all.ok + all.timedOut + all.gone == total && all.early == 0, got);
        if (mode != 3) {
            check(all.ok == answers && all.sum == answers * (answers + 1) / 2, got);
            check(mode == 1 ? all.timedOut == total : all.timedOut == 0, got);
        } else check(all.gone == 0, got);
        checks++;
        counter.cancel();
    }

    // 8. Cancelling a task that waits in a `try`, from other threads and at any time. Its cleanup runs once and to its end,
    //    although it waits as well.
    void cancels() throws InterruptedException {
        int n = 1 + rnd.nextInt(500);
        boolean cancel = rnd.nextInt(4) != 0;
        int messages = cancel ? rnd.nextInt(50) : 1 + rnd.nextInt(49);
        AtomicInteger cleaned = new AtomicInteger(), wrong = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(n);
        List<Coro> cs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int[] once = {0};
            Coro c = coro(cx -> Compiled.guarded(cx, (m, from) -> {
                once[0]++;
                cleaned.incrementAndGet();
                long got = ((Compiled.Cleaned) m).received();
                if (cancel ? got > messages + 1 : got != messages + 1) wrong.incrementAndGet();
            }), t -> {
                if (once[0] != 1 || t != null && !(cancel && t instanceof Ctx.Unwind)) wrong.incrementAndGet();
                done.countDown();
            });
            c.tell(Compiled.Ping.I);   // so that it is inside the `try` before it can be cancelled
            cs.add(c);
        }
        Thread sender = Thread.ofPlatform().start(() -> {
            for (int k = 1; k < messages; k++) for (Coro c : cs) c.tell(Compiled.Ping.I);
            if (messages > 0) for (Coro c : cs) c.tell(Compiled.Quit.I);
        });
        if (cancel) {
            if (rnd.nextBoolean()) Thread.sleep(0, rnd.nextInt(500_000));
            for (Coro c : cs) c.cancel();
        }
        String what = "cancels(n=" + n + ", cancel=" + cancel + ", messages=" + messages + ")";
        await(done, what);
        sender.join();
        check(cleaned.get() == n && wrong.get() == 0, what + ": cleaned " + cleaned.get() + ", wrong " + wrong.get());
        checks++;
    }

    // 9. Recursion far deeper than the JVM's stack, that pauses at the bottom.
    void deep() throws InterruptedException {
        long n = rnd.nextInt(200_000);
        CountDownLatch done = new CountDownLatch(1);
        Object[] out = {null};
        Coro c = coro(cx -> Compiled.sumMain(cx, n, (m, from) -> out[0] = m), t -> { if (t != null) out[0] = t; done.countDown(); });
        if (rnd.nextBoolean()) rt.spawn(c);
        c.tell(7L);
        await(done, "deep(" + n + ")");
        check(Long.valueOf(7 + n * (n + 1) / 2).equals(out[0]), "deep(" + n + ") gave " + out[0]);
        checks++;
    }

    // 10. Handlers whose clause goes on after `resume`, or does not resume, or is cancelled, over a body that also waits
    //     for messages and so moves between workers.
    void handlers() throws InterruptedException {
        int n = 1 + rnd.nextInt(100), mode = rnd.nextInt(3);
        long ops = 1 + rnd.nextInt(1000), every = 1 + rnd.nextInt(20), waits = ops / every;
        long stop = mode == 1 ? rnd.nextLong(ops) : -1;
        AtomicInteger wrong = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(n);
        List<Coro> cs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int[] closed = {0};
            Object[] got = {null};
            cs.add(coro(cx -> Compiled.emitMain(cx, ops, every, stop, () -> closed[0]++, (m, from) -> {
                if (closed[0] == 1) got[0] = m;   // the body's cleanup comes first
            }), t -> {
                long last = mode == 1 ? stop : ops, sum = last * (last - 1) / 2 - (mode == 1 ? 1 : 0);
                boolean finished = t == null && Long.valueOf(sum).equals(got[0]), cancelled = t instanceof Ctx.Unwind && got[0] == null;
                // If it waits at all, its last message is missing. Otherwise it may be over before it is cancelled.
                boolean ok = mode != 2 ? finished : cancelled || waits == 0 && finished;
                if (!ok || closed[0] != 1) wrong.incrementAndGet();
                done.countDown();
            }));
        }
        for (Coro c : cs) rt.spawn(c);
        for (long k = mode == 2 ? 1 : 0; k < waits; k++) for (Coro c : cs) c.tell(Compiled.Ping.I);
        if (mode == 2) {
            if (rnd.nextBoolean()) Thread.sleep(rnd.nextInt(3), rnd.nextInt(1_000_000));
            for (Coro c : cs) c.cancel();
        }
        String what = "handlers(n=" + n + ", ops=" + ops + ", every=" + every + ", mode=" + mode + ")";
        await(done, what);
        check(wrong.get() == 0, what + ": " + wrong.get() + " wrong");
        checks++;
    }

    public static void main(String[] args) throws Exception {
        int workers = Integer.parseInt(args[0]);
        int seconds = Integer.parseInt(args[1]);
        long seed = args.length > 2 ? Long.parseLong(args[2]) : System.nanoTime();
        SpindleStress s = new SpindleStress(workers, seed);
        long end = System.nanoTime() + seconds * 1_000_000_000L;
        int[] runs = new int[10];
        String[] names = {"mesh", "fanIn", "askStorm", "idleWakeups", "spawnTree", "pingPongs", "askTimers", "cancels", "deep", "handlers"};
        try {
            while (System.nanoTime() < end) {
                int k = s.rnd.nextInt(runs.length);
                switch (k) {
                    case 0 -> s.mesh();
                    case 1 -> s.fanIn();
                    case 2 -> s.askStorm();
                    case 3 -> s.idleWakeups();
                    case 4 -> s.spawnTree();
                    case 5 -> s.pingPongs();
                    case 6 -> s.askTimers();
                    case 7 -> s.cancels();
                    case 8 -> s.deep();
                    default -> s.handlers();
                }
                runs[k]++;
            }
        } catch (Throwable t) {
            System.out.println("FAIL workers=" + workers + " seed=" + seed + ": " + t);
            System.exit(1);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < runs.length; i++) sb.append(' ').append(names[i]).append('=').append(runs[i]);
        System.out.println("PASS workers=" + workers + " seed=" + seed + " scenarios=" + s.checks + sb);
        System.exit(0);
    }
}

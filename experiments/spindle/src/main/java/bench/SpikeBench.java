package bench;

import java.util.concurrent.CountDownLatch;
import spindle.Coro;
import spindle.Ctx;
import spindle.Ref;
import spindle.Spindle;

/**
 * The benchmark's scenarios with {@link Compiled} code: step 0 of docs/runtime-rewrite.md. {@code DEPTH=n} puts the
 * {@code receive} of the ponger n calls further in. {@code EMIT=n} measures n operations on a handler instead.
 */
public final class SpikeBench implements Harness.Scenarios {
    private final Spindle rt;
    private final int depth = Integer.parseInt(Harness.env("DEPTH", "0"));

    SpikeBench(int threads) { rt = new Spindle(threads); }

    private long timed(CountDownLatch done, Compiled.Body main) throws InterruptedException {
        long t = System.nanoTime();
        rt.spawn(Compiled.spawn(rt, main));
        Harness.await(done);
        return System.nanoTime() - t;
    }

    private Coro startPair(Ctx cx, long rounds, Ref done) {
        Coro q = Compiled.spawn(rt, depth == 0 ? Compiled::ponger : null);
        Coro p = Compiled.spawn(rt, c -> Compiled.pinger(c, q, rounds, done));
        Coro.send(cx, q, new Compiled.SetPeer(p));
        return p;
    }

    @Override public long pingPong(long rounds) throws Exception {
        CountDownLatch l = new CountDownLatch(1);
        Ref done = new Compiled.Latch(l);
        return timed(l, cx -> {
            if (depth == 0) Coro.send(cx, startPair(cx, rounds, done), Compiled.Go.I);
            else {
                Coro[] peer = new Coro[1];
                Coro q = Compiled.spawn(rt, c -> Compiled.deepPongLoop(c, peer[0], depth));
                peer[0] = Compiled.spawn(rt, c -> Compiled.pinger(c, q, rounds, done));
                Coro.send(cx, peer[0], Compiled.Go.I);
            }
            return Compiled.UNIT;
        });
    }

    @Override public long pairs(int n, long rounds) throws Exception {
        CountDownLatch l = new CountDownLatch(n);
        Ref done = new Compiled.Latch(l);
        return timed(l, cx -> {
            Coro[] ps = new Coro[n];
            for (int i = 0; i < n; i++) ps[i] = startPair(cx, rounds, done);
            for (Coro p : ps) Coro.send(cx, p, Compiled.Go.I);
            return Compiled.UNIT;
        });
    }

    @Override public long fanIn(int producers, long per) throws Exception {
        CountDownLatch l = new CountDownLatch(1);
        return timed(l, cx -> {
            Coro s = Compiled.spawn(rt, c -> Compiled.sink(c, producers * per, 0, new Compiled.Latch(l)));
            for (int i = 0; i < producers; i++) Coro.send(cx, Compiled.spawn(rt, Compiled::producer), new Compiled.Produce(s, per));
            return Compiled.UNIT;
        });
    }

    @Override public long spawn(long n) throws Exception {
        CountDownLatch l = new CountDownLatch(1);
        return timed(l, cx -> Compiled.spawnWorkers(cx, rt, n, Compiled.spawn(rt, c -> Compiled.collector(c, n, new Compiled.Latch(l)))));
    }

    @Override public long ask(long n) throws Exception {
        CountDownLatch l = new CountDownLatch(1);
        Object[] last = {null};
        Ref out = (m, from) -> { last[0] = m; l.countDown(); };
        long t = timed(l, cx -> Compiled.askMain(cx, Compiled.spawn(rt, c -> Compiled.counter(c, 0)), n, out));
        if ((Long) last[0] != n) throw new IllegalStateException("ask: got " + last[0] + ", expected " + n);
        return t;
    }

    @Override public void close() { rt.shutdown(); }

    /** Operations whose clause goes on after {@code resume}, in one {@code handle}. */
    private long emit(long n) throws Exception {
        CountDownLatch l = new CountDownLatch(1);
        Object[] sum = {null};
        Ref out = (m, from) -> { sum[0] = m; l.countDown(); };
        long t = timed(l, cx -> Compiled.emitMain(cx, n, Long.MAX_VALUE, -1, () -> {}, out));
        if ((Long) sum[0] != n * (n - 1) / 2) throw new IllegalStateException("emit: got " + sum[0]);
        return t;
    }

    public static void main(String[] args) throws Exception {
        int threads = Harness.env("MODE", "default").equals("single") ? 1 : Runtime.getRuntime().availableProcessors();
        SpikeBench b = new SpikeBench(threads);
        long ops = Long.parseLong(Harness.env("EMIT", "0"));
        if (ops == 0) Harness.run(b.depth == 0 ? "spike" : "spike_depth" + b.depth, b);
        for (int i = 0; i < 20; i++) {
            long t = b.emit(ops);
            if (i >= 15) System.out.printf("emit %d: %.2f ms, %d ns per operation%n", ops, t / 1e6, t / ops);
        }
        System.exit(0);
    }
}

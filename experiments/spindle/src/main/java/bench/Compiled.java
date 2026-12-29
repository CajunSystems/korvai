package bench;

import java.util.concurrent.CountDownLatch;
import spindle.Ask;
import spindle.Coro;
import spindle.Ctx;
import spindle.Frame;
import spindle.Handler;
import spindle.Ref;
import spindle.Sleep;
import spindle.Spindle;

/**
 * What the compiler would make of the programs in {@code context/bench.krv} and a few more, written by hand (section 4.3 of
 * docs/runtime-rewrite.md). For each function that can pause:
 *
 * <ul>
 * <li>{@code f} is the fast path. After each call that can pause it looks at {@code cx.unwinding}. If that is set it saves its
 *     locals in a frame and returns.
 * <li>{@code F_f} is that frame. Its {@code resume} is the second copy of the body, entered at a label. Bytecode can jump into
 *     the middle of a loop or a {@code try}; Java cannot, so here the part after the label comes first, or behind an {@code if}.
 * <li>A tail call of another function needs no frame: there is nothing left to do after it.
 * <li>{@code cx.depth} counts calls that are not tail calls.
 * </ul>
 */
final class Compiled {
    private Compiled() {}

    static final Object UNIT = new Object();

    // Constructors, as Emit makes them: a class each, and one object if there are no fields.
    record SetPeer(Ref peer) {}
    static final class Ping { static final Ping I = new Ping(); }
    static final class Quit { static final Quit I = new Quit(); }
    static final class Go { static final Go I = new Go(); }
    static final class Pong { static final Pong I = new Pong(); }
    record Item(long v) {}
    record Produce(Ref to, long count) {}
    static final class Hello { static final Hello I = new Hello(); }
    static final class Greet { static final Greet I = new Greet(); }
    record Incr(Ref replyTo) {}
    static final class Stop { static final Stop I = new Stop(); }
    static final class Finished { static final Finished I = new Finished(); }

    static IllegalStateException noMatch() { return new IllegalStateException("no branch matches"); }

    /** A lambda without parameters that can pause. */
    interface Body { Object run(Ctx cx); }

    static Coro spawn(Spindle rt, Body body) {
        return new Coro(rt) { @Override protected void body(Ctx cx) { body.run(cx); } };
    }

    /** Stands for `done` in bench.krv, as the harness waits on a thread of its own. */
    record Latch(CountDownLatch l) implements Ref {
        @Override public void deliver(Object m, Ctx from) { l.countDown(); }
    }

    // ---------- ping-pong ----------

    // fun ponger() = match receive() { SetPeer(p) -> pongLoop(p); Ping -> ponger(); Quit -> () }
    static Object ponger(Ctx cx) {
        for (;;) {
            Object m = Coro.receive(cx);
            if (cx.unwinding) { cx.push(new F_ponger()); return null; }
            if (m instanceof SetPeer s) return pongLoop(cx, s.peer());
            else if (m instanceof Ping) continue;
            else if (m instanceof Quit) return UNIT;
            else throw noMatch();
        }
    }

    static final class F_ponger extends Frame {
        @Override public Object resume(Ctx cx, Object value) {
            Object m = value;
            for (;;) {
                if (m instanceof SetPeer s) return pongLoop(cx, s.peer());
                else if (m instanceof Quit) return UNIT;
                else if (!(m instanceof Ping)) throw noMatch();
                m = Coro.receive(cx);
                if (cx.unwinding) { cx.push(this); return null; }
            }
        }
    }

    // fun pongLoop(p) = match receive() { Ping -> { send(p, Pong); pongLoop(p) }; SetPeer(q) -> pongLoop(q); Quit -> () }
    static Object pongLoop(Ctx cx, Ref p) {
        for (;;) {
            Object m = Coro.receive(cx);
            if (cx.unwinding) { cx.push(new F_pongLoop(p)); return null; }
            if (m instanceof Ping) Coro.send(cx, p, Pong.I);
            else if (m instanceof SetPeer s) p = s.peer();
            else if (m instanceof Quit) return UNIT;
            else throw noMatch();
        }
    }

    static final class F_pongLoop extends Frame {
        Ref p;
        F_pongLoop(Ref p) { this.p = p; }
        @Override public Object resume(Ctx cx, Object value) {
            Ref p = this.p;
            Object m = value;
            for (;;) {
                if (m instanceof Ping) Coro.send(cx, p, Pong.I);
                else if (m instanceof SetPeer s) p = s.peer();
                else if (m instanceof Quit) return UNIT;
                else throw noMatch();
                m = Coro.receive(cx);
                if (cx.unwinding) { this.p = p; cx.push(this); return null; }
            }
        }
    }

    // fun pinger(peer, left, done) = match receive() { Go -> ..; Pong -> if left == 1 { .. } else { ..; pinger(peer, left - 1, done) } }
    static Object pinger(Ctx cx, Ref peer, long left, Ref done) {
        for (;;) {
            Object m = Coro.receive(cx);
            if (cx.unwinding) { cx.push(new F_pinger(peer, left, done)); return null; }
            if (m instanceof Go) Coro.send(cx, peer, Ping.I);
            else if (m instanceof Pong) {
                if (left == 1) {
                    Coro.send(cx, peer, Quit.I);
                    Coro.send(cx, done, Finished.I);
                    return UNIT;
                }
                Coro.send(cx, peer, Ping.I);
                left--;
            } else throw noMatch();
        }
    }

    static final class F_pinger extends Frame {
        Ref peer, done;
        long left;
        F_pinger(Ref peer, long left, Ref done) { this.peer = peer; this.left = left; this.done = done; }
        @Override public Object resume(Ctx cx, Object value) {
            Ref peer = this.peer, done = this.done;
            long left = this.left;
            Object m = value;
            for (;;) {
                if (m instanceof Go) Coro.send(cx, peer, Ping.I);
                else if (m instanceof Pong) {
                    if (left == 1) {
                        Coro.send(cx, peer, Quit.I);
                        Coro.send(cx, done, Finished.I);
                        return UNIT;
                    }
                    Coro.send(cx, peer, Ping.I);
                    left--;
                } else throw noMatch();
                m = Coro.receive(cx);
                if (cx.unwinding) { this.peer = peer; this.left = left; this.done = done; cx.push(this); return null; }
            }
        }
    }

    // The same with `receive` some calls further in: fun next(d) = if d == 0 { receive() } else { val m = next(d - 1); m }
    static Object next(Ctx cx, long d) {
        if (cx.tooDeep()) { cx.push(new F_next(0, d)); return null; }
        if (d == 0) return Coro.receive(cx);
        cx.depth++;
        Object m = next(cx, d - 1);
        cx.depth--;
        if (cx.unwinding) { cx.push(new F_next(1, d)); return null; }
        return m;
    }

    static final class F_next extends Frame {
        final int label;
        final long d;
        F_next(int label, long d) { this.label = label; this.d = d; }
        @Override public Object resume(Ctx cx, Object value) { return label == 0 ? next(cx, d) : value; }
    }

    static Object deepPongLoop(Ctx cx, Ref p, long d) {
        for (;;) {
            cx.depth++;
            Object m = next(cx, d);
            cx.depth--;
            if (cx.unwinding) { cx.push(new F_deepPongLoop(p, d)); return null; }
            if (m instanceof Ping) Coro.send(cx, p, Pong.I);
            else if (m instanceof Quit) return UNIT;
            else throw noMatch();
        }
    }

    static final class F_deepPongLoop extends Frame {
        Ref p;
        long d;
        F_deepPongLoop(Ref p, long d) { this.p = p; this.d = d; }
        @Override public Object resume(Ctx cx, Object value) {
            Ref p = this.p;
            long d = this.d;
            Object m = value;
            for (;;) {
                if (m instanceof Ping) Coro.send(cx, p, Pong.I);
                else if (m instanceof Quit) return UNIT;
                else throw noMatch();
                cx.depth++;
                m = next(cx, d);
                cx.depth--;
                if (cx.unwinding) { this.p = p; this.d = d; cx.push(this); return null; }
            }
        }
    }

    // ---------- fan-in ----------

    static Object sink(Ctx cx, long left, long sum, Ref done) {
        for (;;) {
            Object m = Coro.receive(cx);
            if (cx.unwinding) { cx.push(new F_sink(left, sum, done)); return null; }
            if (!(m instanceof Item i)) throw noMatch();
            if (left == 1) { Coro.send(cx, done, Finished.I); return UNIT; }
            left--;
            sum += i.v();
        }
    }

    static final class F_sink extends Frame {
        long left, sum;
        final Ref done;
        F_sink(long left, long sum, Ref done) { this.left = left; this.sum = sum; this.done = done; }
        @Override public Object resume(Ctx cx, Object value) {
            long left = this.left, sum = this.sum;
            Object m = value;
            for (;;) {
                if (!(m instanceof Item i)) throw noMatch();
                if (left == 1) { Coro.send(cx, done, Finished.I); return UNIT; }
                left--;
                sum += i.v();
                m = Coro.receive(cx);
                if (cx.unwinding) { this.left = left; this.sum = sum; cx.push(this); return null; }
            }
        }
    }

    static Object producer(Ctx cx) {
        Object m = Coro.receive(cx);
        if (cx.unwinding) { cx.push(new F_producer()); return null; }
        if (!(m instanceof Produce p)) throw noMatch();
        return produceLoop(cx, p.to(), 0, p.count());
    }

    static final class F_producer extends Frame {
        @Override public Object resume(Ctx cx, Object m) {
            if (!(m instanceof Produce p)) throw noMatch();
            return produceLoop(cx, p.to(), 0, p.count());
        }
    }

    /** Only sends, so it cannot pause. */
    static Object produceLoop(Ctx cx, Ref s, long i, long n) {
        for (; i != n; i++) Coro.send(cx, s, new Item(i));
        return UNIT;
    }

    // ---------- spawn ----------

    static Object collector(Ctx cx, long left, Ref done) {
        for (;;) {
            Object m = Coro.receive(cx);
            if (cx.unwinding) { cx.push(new F_collector(left, done)); return null; }
            if (!(m instanceof Hello)) throw noMatch();
            if (left-- == 1) { Coro.send(cx, done, Finished.I); return UNIT; }
        }
    }

    static final class F_collector extends Frame {
        long left;
        final Ref done;
        F_collector(long left, Ref done) { this.left = left; this.done = done; }
        @Override public Object resume(Ctx cx, Object value) {
            long left = this.left;
            Object m = value;
            for (;;) {
                if (!(m instanceof Hello)) throw noMatch();
                if (left-- == 1) { Coro.send(cx, done, Finished.I); return UNIT; }
                m = Coro.receive(cx);
                if (cx.unwinding) { this.left = left; cx.push(this); return null; }
            }
        }
    }

    static Object worker(Ctx cx, Ref c) {
        Object m = Coro.receive(cx);
        if (cx.unwinding) { cx.push(new F_worker(c)); return null; }
        if (!(m instanceof Greet)) throw noMatch();
        Coro.send(cx, c, Hello.I);
        return UNIT;
    }

    static final class F_worker extends Frame {
        final Ref c;
        F_worker(Ref c) { this.c = c; }
        @Override public Object resume(Ctx cx, Object m) {
            if (!(m instanceof Greet)) throw noMatch();
            Coro.send(cx, c, Hello.I);
            return UNIT;
        }
    }

    static Object spawnWorkers(Ctx cx, Spindle rt, long n, Ref c) {
        for (; n != 0; n--) Coro.send(cx, spawn(rt, k -> worker(k, c)), Greet.I);
        return UNIT;
    }

    // ---------- ask ----------

    // fun counter(n) = match receive() { Incr(r) -> { send(r, n + 1); counter(n + 1) }; Stop -> () }
    static Object counter(Ctx cx, long n) {
        for (;;) {
            Object m = Coro.receive(cx);
            if (cx.unwinding) { cx.push(new F_counter(n)); return null; }
            if (m instanceof Incr i) Coro.send(cx, i.replyTo(), n + 1);
            else if (m instanceof Stop) return UNIT;
            else throw noMatch();
            n++;
        }
    }

    static final class F_counter extends Frame {
        long n;
        F_counter(long n) { this.n = n; }
        @Override public Object resume(Ctx cx, Object value) {
            long n = this.n;
            Object m = value;
            for (;;) {
                if (m instanceof Incr i) Coro.send(cx, i.replyTo(), n + 1);
                else if (m instanceof Stop) return UNIT;
                else throw noMatch();
                n++;
                m = Coro.receive(cx);
                if (cx.unwinding) { this.n = n; cx.push(this); return null; }
            }
        }
    }

    static final Ask.Make INCR = (cx, r) -> new Incr(r);
    static final long SECOND = 1_000_000_000;

    // fun askLoop(c, i, n, last) = if i == n { last } else { askLoop(c, i + 1, n, ask(c, { r -> Incr(r) }, 5.seconds)) }
    static long askLoop(Ctx cx, Coro c, long i, long n, long last) {
        for (; i != n; i++) {
            Object v = Ask.ask(cx, c, INCR, 5 * SECOND);
            if (cx.unwinding) { cx.push(new F_askLoop(c, i, n)); return 0; }
            last = (Long) v;
        }
        return last;
    }

    static final class F_askLoop extends Frame {
        final Coro c;
        long i;
        final long n;
        F_askLoop(Coro c, long i, long n) { this.c = c; this.i = i; this.n = n; }
        @Override public Object resume(Ctx cx, Object value) {
            long i = this.i, last = (Long) value;
            for (i++; i != n; i++) {
                Object v = Ask.ask(cx, c, INCR, 5 * SECOND);
                if (cx.unwinding) { this.i = i; cx.push(this); return null; }
                last = (Long) v;
            }
            return last;
        }
    }

    // val last = askLoop(c, 0, n, 0); send(c, Stop); out(last)
    static Object askMain(Ctx cx, Coro c, long n, Ref out) {
        cx.depth++;
        long last = askLoop(cx, c, 0, n, 0);
        cx.depth--;
        if (cx.unwinding) { cx.push(new F_askMain(c, out)); return null; }
        Coro.send(cx, c, Stop.I);
        Coro.send(cx, out, last);
        return UNIT;
    }

    static final class F_askMain extends Frame {
        final Coro c;
        final Ref out;
        F_askMain(Coro c, Ref out) { this.c = c; this.out = out; }
        @Override public Object resume(Ctx cx, Object value) {
            long last = (Long) value;
            Coro.send(cx, c, Stop.I);
            Coro.send(cx, out, last);
            return UNIT;
        }
    }

    // ---------- recursion that is deeper than the stack, and pauses at the bottom ----------

    // fun sumTo(n) = if n == 0 { receive() } else { n + sumTo(n - 1) }
    static long sumTo(Ctx cx, long n) {
        if (cx.tooDeep()) { cx.push(new F_sumTo(0, n)); return 0; }
        if (n == 0) {
            Object v = Coro.receive(cx);
            if (cx.unwinding) { cx.push(new F_sumTo(1, n)); return 0; }
            return (Long) v;
        }
        cx.depth++;
        long r = sumTo(cx, n - 1);
        cx.depth--;
        if (cx.unwinding) { cx.push(new F_sumTo(2, n)); return 0; }
        return n + r;
    }

    static final class F_sumTo extends Frame {
        final int label;
        final long n;
        F_sumTo(int label, long n) { this.label = label; this.n = n; }
        @Override public Object resume(Ctx cx, Object value) {
            return switch (label) {
                case 0 -> sumTo(cx, n);
                case 1 -> value;
                default -> n + (Long) value;
            };
        }
    }

    static Object sumMain(Ctx cx, long n, Ref out) {
        cx.depth++;
        long r = sumTo(cx, n);
        cx.depth--;
        if (cx.unwinding) { cx.push(new F_sumMain(out)); return null; }
        Coro.send(cx, out, r);
        return UNIT;
    }

    static final class F_sumMain extends Frame {
        final Ref out;
        F_sumMain(Ref out) { this.out = out; }
        @Override public Object resume(Ctx cx, Object r) { Coro.send(cx, out, r); return UNIT; }
    }

    // ---------- try/finally around a receive, with a cleanup that pauses too ----------

    record Cleaned(long received) {}

    // fun guarded(out, n) = try { receive(); guarded'(out, n + 1) } finally { Clock.sleep(1.milli); send(out, Cleaned(n)) }
    // `finally` is a catch, as a real one would also run when the function returns in order to pause.
    static Object guarded(Ctx cx, Ref out) {
        boolean masked = cx.masked;
        int depth = cx.depth;
        long n = 0;
        Throwable thrown = null;
        try {
            for (;;) {
                Object m = Coro.receive(cx);
                if (cx.unwinding) { cx.push(new F_guarded(0, out, n, masked, null)); return null; }
                n++;
                if (m instanceof Quit) break;
            }
        } catch (Throwable t) {
            cx.depth = depth;
            thrown = t;
        }
        cx.masked = true;
        Sleep.sleep(cx, 1_000_000);
        if (cx.unwinding) { cx.push(new F_guarded(1, out, n, masked, thrown)); return null; }
        Coro.send(cx, out, new Cleaned(n));
        cx.masked = masked;
        if (thrown != null) throw Ctx.sneaky(thrown);
        return UNIT;
    }

    static final class F_guarded extends Frame {
        int label;
        final Ref out;
        long n;
        final boolean masked;
        Throwable thrown;
        F_guarded(int label, Ref out, long n, boolean masked, Throwable thrown) {
            this.label = label; this.out = out; this.n = n; this.masked = masked; this.thrown = thrown;
        }
        @Override public Object resume(Ctx cx, Object value) { return go(cx, value, null); }
        @Override public Object resumeThrow(Ctx cx, Throwable t) { return go(cx, null, t); }

        private Object go(Ctx cx, Object value, Throwable at) {
            int depth = cx.depth;
            long n = this.n;
            Throwable thrown = this.thrown;
            if (label == 0) {
                try {
                    if (at != null) throw Ctx.sneaky(at);
                    Object m = value;
                    for (;;) {
                        n++;
                        if (m instanceof Quit) break;
                        m = Coro.receive(cx);
                        if (cx.unwinding) { this.n = n; cx.push(this); return null; }
                    }
                } catch (Throwable t) {
                    cx.depth = depth;
                    thrown = t;
                }
                cx.masked = true;
                Sleep.sleep(cx, 1_000_000);
                if (cx.unwinding) { label = 1; this.n = n; this.thrown = thrown; cx.push(this); return null; }
            } else if (at != null) {   // the cleanup itself crashed; the first problem counts
                cx.masked = masked;
                throw Ctx.sneaky(thrown != null ? thrown : at);
            }
            Coro.send(cx, out, new Cleaned(n));
            cx.masked = masked;
            if (thrown != null) throw Ctx.sneaky(thrown);
            return UNIT;
        }
    }

    // ---------- an effect whose clause goes on after resume ----------

    // effect Emit { emit(n: Int): Int }
    // handle emitLoop(0, n, pauses) with Emit {
    //   emit(v) -> if v == stop { -1 } else { v + resume(v) }
    // }
    static final class EmitHandler extends Handler {
        final Body body;
        final long stop;
        EmitHandler(Body body, long stop) { this.body = body; this.stop = stop; }

        @Override protected Object body(Ctx cx) { return body.run(cx); }

        @Override protected Object clause(Ctx cx, int op, Object arg, Resumption resume) {
            long v = (Long) arg;
            if (v == stop) return -1L;
            Object r = resume.resume(cx, v);
            if (cx.unwinding) { cx.push(new F_emitClause(v)); return null; }
            return v + (Long) r;
        }
    }

    static final class F_emitClause extends Frame {
        final long v;
        F_emitClause(long v) { this.v = v; }
        @Override public Object resume(Ctx cx, Object r) { return v + (Long) r; }
    }

    // fun emitLoop(i, n, every) = try { loop: emit(i); if i % every == 0 { receive() } } finally { closed() }
    static Object emitLoop(Ctx cx, long i, long n, long every, Runnable closed) {
        return new F_emitLoop(i, n, every, closed).go(cx, 0, null, null);
    }

    /** Fast path and resume copy in one, as section 9 of the design suggests where size matters. */
    static final class F_emitLoop extends Frame {
        long i;
        final long n, every;
        final Runnable closed;
        int label;
        F_emitLoop(long i, long n, long every, Runnable closed) { this.i = i; this.n = n; this.every = every; this.closed = closed; }
        @Override public Object resume(Ctx cx, Object value) { return go(cx, label, value, null); }
        @Override public Object resumeThrow(Ctx cx, Throwable t) { return go(cx, label, null, t); }

        Object go(Ctx cx, int label, Object value, Throwable at) {
            long i = this.i;
            try {
                if (at != null) throw Ctx.sneaky(at);
                for (; ; label = 0) {
                    if (label == 0) {
                        if (i == n) break;
                        value = Handler.perform(cx, Handler.evidence(cx, EmitHandler.class), 0, i);
                        if (cx.unwinding) { this.i = i; this.label = 1; cx.push(this); return null; }
                    }
                    if (label <= 1) {
                        if ((Long) value != i) throw new IllegalStateException("resumed with " + value + ", not " + i);
                        i++;
                        if (i % every != 0) continue;
                        Coro.receive(cx);
                        if (cx.unwinding) { this.i = i; this.label = 2; cx.push(this); return null; }
                    }
                }
            } catch (Throwable t) {
                closed.run();
                throw t;
            }
            closed.run();
            return 0L;
        }
    }

    // out(handle emitLoop(..) with Emit { .. })
    static Object emitMain(Ctx cx, long n, long every, long stop, Runnable closed, Ref out) {
        cx.depth++;
        Object r = new EmitHandler(c -> emitLoop(c, 0, n, every, closed), stop).handle(cx);
        cx.depth--;
        if (cx.unwinding) { cx.push(new F_sumMain(out)); return null; }
        Coro.send(cx, out, r);
        return UNIT;
    }
}

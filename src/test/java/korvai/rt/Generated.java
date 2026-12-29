package korvai.rt;

/**
 * What the compiler makes of a few functions, more or less (docs/runtime-rewrite.md, 4.3), written by hand. Each has a copy for
 * the start, one that goes on after a pause, and a class for its frames.
 */
final class Generated {
    private Generated() { }

    record SetPeer(Ref peer) { }
    enum Msg { GO, PING, PONG }
    record Incr(Ref replyTo) { }

    // ---- fun ponger() = match receive() { SetPeer(p) -> pongLoop(p) } ----

    static Object ponger(Ctx cx) {
        Object m = Actors.receive(cx);
        if (cx.unwinding) {
            cx.push(new PongerFrame());
            return null;
        }
        return pongLoop(cx, ((SetPeer) m).peer);
    }

    static final class PongerFrame extends Frame {
        @Override public Object resume(Ctx cx, Object v) { return pongLoop(cx, ((SetPeer) v).peer); }
    }

    // ---- fun pongLoop(p) = { receive(); send(p, PONG); pongLoop(p) } ----

    static Object pongLoop(Ctx cx, Ref p) {
        for (;;) {
            Actors.receive(cx);
            if (cx.unwinding) {
                cx.push(new PongLoopFrame(p, 0));
                return null;
            }
            Actors.send(cx, p, Msg.PONG);
            if (cx.unwinding) {
                cx.push(new PongLoopFrame(p, 1));
                return null;
            }
        }
    }

    static final class PongLoopFrame extends Frame {
        private final Ref p;
        private int label;

        PongLoopFrame(Ref p, int label) {
            this.p = p;
            this.label = label;
        }

        @Override public Object resume(Ctx cx, Object v) {
            int at = label;
            for (;;) {
                if (at == 0) {
                    Actors.send(cx, p, Msg.PONG);
                    if (cx.unwinding) return again(cx, 1);
                }
                Actors.receive(cx);
                if (cx.unwinding) return again(cx, 0);
                at = 0;
            }
        }

        private Object again(Ctx cx, int at) {
            label = at;
            cx.push(this);
            return null;
        }
    }

    // ---- fun pinger(q, n) = { receive(); pingLoop(q, n) } and
    //      fun pingLoop(q, left) = if left > 0 { send(q, PING); receive(); pingLoop(q, left - 1) } ----

    static Object pinger(Ctx cx, Ref q, long n) {
        Actors.receive(cx);
        if (cx.unwinding) {
            cx.push(new PingLoopFrame(q, n, 1));
            return null;
        }
        return new PingLoopFrame(q, n, 1).resume(cx, null);
    }

    static final class PingLoopFrame extends Frame {
        private final Ref q;
        private long left;
        private int label;

        PingLoopFrame(Ref q, long left, int label) {
            this.q = q;
            this.left = left;
            this.label = label;
        }

        /** 0 is after `send`, 1 after `receive`. */
        @Override public Object resume(Ctx cx, Object v) {
            int at = label;
            long left = this.left;
            for (;;) {
                if (at == 1) {
                    if (left == 0) return null;
                    Actors.send(cx, q, Msg.PING);
                    if (cx.unwinding) return again(cx, left, 0);
                }
                Actors.receive(cx);
                left--;
                if (cx.unwinding) return again(cx, left, 1);
                at = 1;
            }
        }

        private Object again(Ctx cx, long left, int at) {
            this.left = left;
            label = at;
            cx.push(this);
            return null;
        }
    }

    // ---- fun counter(n) = match receive() { Incr(r) -> { send(r, n + 1); counter(n + 1) } } ----

    static Object counter(Ctx cx) { return new CounterFrame().resume(cx, null); }

    static final class CounterFrame extends Frame {
        private long n;
        private boolean received;

        @Override public Object resume(Ctx cx, Object v) {
            for (;;) {
                if (received) {
                    received = false;
                    Actors.send(cx, ((Incr) v).replyTo, ++n);
                    if (cx.unwinding) {
                        cx.push(this);
                        return null;
                    }
                }
                received = true;
                v = Actors.receive(cx);
                if (cx.unwinding) {
                    cx.push(this);
                    return null;
                }
            }
        }
    }

    // ---- fun askLoop(s, n, last) = if n == 0 { last } else { askLoop(s, n - 1, ask(s, Incr, 5.seconds)) } ----

    static Object askLoop(Ctx cx, Ref s, long n, Object last) {
        for (; n > 0; n--) {
            last = Actors.ask(cx, s, (c, r) -> new Incr((Ref) r), 5_000_000_000L);
            if (cx.unwinding) {
                cx.push(new AskLoopFrame(s, n - 1));
                return null;
            }
        }
        return last;
    }

    static final class AskLoopFrame extends Frame {
        private final Ref s;
        private long n;

        AskLoopFrame(Ref s, long n) {
            this.s = s;
            this.n = n;
        }

        @Override public Object resume(Ctx cx, Object last) {
            while (n > 0) {
                n--;
                last = Actors.ask(cx, s, (c, r) -> new Incr((Ref) r), 5_000_000_000L);
                if (cx.unwinding) {
                    cx.push(this);
                    return null;
                }
            }
            return last;
        }
    }
}

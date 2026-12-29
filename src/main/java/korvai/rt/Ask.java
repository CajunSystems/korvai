package korvai.rt;

import korvai.Exit;
import korvai.RemoteRef;

/** One {@code ask}: the address for the answer, what the asker waits for, its timer, and its entry at the actor in case that ends. */
final class Ask extends Timer implements Ref {
    private static final Object NONE = new Object();

    private volatile Object value = NONE;
    private volatile boolean gone;
    private Object reason;
    /** Where this is an entry, if it is one. */
    private final Actor target;

    /** If that is on another node: what tells that it has ended. */
    private RemoteRef far;
    private ClusterNode.Watch watch;
    private final ClusterNode node;
    /** What other nodes call this, or 0. */
    private volatile long number;

    private Ask(Ctx cx, Recipient to) {
        super(cx.fiber);
        node = cx.env.actor().node;
        far = ClusterNode.far(to, cx);
        target = far == null && to instanceof Actor a ? a : null;
    }

    static Object ask(Ctx cx, Recipient to, Actor.Map request, long nanos) {
        cx.check();
        Ask ask = new Ask(cx, to);
        Actor target = ask.target;
        Object m = request.map(cx, ask);
        if (target != null && !target.listen(ask)) return new AskError(cx.fiber.rt.host.gone(target.reason()));
        if (ask.far != null || target != null && target.bounded != null) return new Sending(ask, c -> Actors.sendWithinNow(c, to, m, nanos), nanos).start(cx);
        ((Ref) to).deliver(m, cx);
        return ask.await(cx, nanos);
    }

    /** The same for a program that handles {@code Actors}: {@code send} performs {@code sendWithin}. */
    static Object through(Ctx cx, Recipient to, Actor.Map request, java.util.function.Function<Object, Body> send, long nanos) {
        cx.check();
        Ask ask = new Ask(cx, to);
        Actor target = ask.target;
        Object m = request.map(cx, ask);
        if (target != null && !target.listen(ask)) return new AskError(cx.fiber.rt.host.gone(target.reason()));
        return new Sending(ask, send.apply(m), nanos).start(cx);
    }

    private Object await(Ctx cx, long nanos) {
        if (ready() || nanos <= 0) return take(cx);
        if (far != null) return new Far(nanos).start(cx);
        arm(cx, nanos);
        return cx.pause(this);
    }

    /** Waits for an actor on another node. Most answers come soon, and then there is no need to watch it. */
    private final class Far extends Machine {
        private static final long SOON = 2_000_000;

        private final long nanos;
        private long start;
        private Timer soon;

        Far(long nanos) { this.nanos = nanos; }

        @Override Object go(Ctx cx, Object v, Exit x) {
            if (at++ == 0) {
                start = cx.worker.now();
                if (nanos > SOON && !(cx.fiber.rt instanceof Sim)) {
                    soon = new Timer(cx.fiber) {
                        @Override boolean ready() { return Ask.this.ready() || due; }
                        @Override Object take(Ctx cx) { return null; }
                    };
                    soon.arm(cx, SOON);
                    return pause(cx, soon);
                }
            }
            if (soon != null) soon.disarm(cx);
            if (x != null) {
                leave(cx);
                throw x;
            }
            if (!ready()) watch = node.watch(far, Ask.this, cx.worker);
            // Whatever an actor sent before it ended is here before the news of its end.
            far = null;
            return await(cx, nanos - (cx.worker.now() - start));
        }
    }

    /** Has to get the request into a mailbox that may be full. That is part of the time limit. */
    private static final class Sending extends Machine {
        private final Ask ask;
        private final Body send;
        private final long nanos;
        private long start;

        Sending(Ask ask, Body send, long nanos) {
            this.ask = ask;
            this.send = send;
            this.nanos = nanos;
        }

        @Override Object go(Ctx cx, Object v, Exit x) {
            if (at++ == 0) {
                start = cx.worker.now();
                try {
                    v = send.run(cx);
                } catch (Throwable t) {
                    x = Exits.of(t);
                }
                if (cx.unwinding) {
                    cx.push(this);
                    return null;
                }
            }
            if (x != null) {
                ask.leave(cx);
                throw x;
            }
            // Without the request there is no answer. But the actor may have ended, and that is the better reason.
            return ask.await(cx, v != Boolean.FALSE ? nanos - (cx.worker.now() - start) : 0);
        }
    }

    // Each of these writes a field and then reads the state of the fiber, which writes its state and then reads the fields.

    @Override public void deliver(Object m, Ctx from) { answer(m, from == null ? null : from.worker); }

    void answer(Object m, Worker from) {
        if (over || value != NONE) return;
        value = m;
        fiber.wake(from);
    }

    @Override void hear(Actor a, Actor.Sign sign, Worker from) {
        // One that is restarted is not gone: the request may still be in its mailbox.
        if (sign == Actor.Sign.CLOSED) isGone(a.reason(), from);
    }

    void isGone(Object why, Worker from) {
        if (over) return;
        reason = why;
        gone = true;
        fiber.wake(from);
    }

    @Override public String name() { return "reply"; }
    @Override public ClusterNode node() { return node; }

    /** Other nodes call it {@code number} from now on. It may be over already, or be at any time. */
    void isKnown(long number) {
        this.number = number;
        if (over) node.forget(this, number);
    }

    @Override boolean ready() { return value != NONE || gone || due; }

    @Override Object take(Ctx cx) {
        boolean g = gone;   // before the value: an actor that answers and ends has answered
        Object v = value;
        leave(cx);
        if (v != NONE) return v;
        Host h = cx.fiber.rt.host;
        return new AskError(g ? h.gone(reason) : h.timedOut());
    }

    @Override void abandon(Ctx cx) { leave(cx); }

    private void leave(Ctx cx) {
        disarm(cx);
        if (target != null) target.ignore(this); else over = true;
        if (number != 0) node.forget(this, number);
        if (watch != null) {
            watch.cancel(cx.worker);
            watch = null;
        }
        value = null;   // this may stay at the actor for a while, and whoever has the address may keep it
    }
}

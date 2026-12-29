package korvai.rt;

import korvai.Exit;

/** One {@code ask}: the address for the answer, what the asker waits for, its timer, and its entry at the actor in case that ends. */
final class Ask extends Timer implements Ref {
    private static final Object NONE = new Object();

    private volatile Object value = NONE;
    private volatile boolean gone;
    private Object reason;
    /** Where this is an entry, if it is one. */
    private final Actor target;

    private Ask(Fiber fiber, Actor target) {
        super(fiber);
        this.target = target;
    }

    static Object ask(Ctx cx, Ref to, Actor.Map request, long nanos) {
        cx.check();
        Actor target = to instanceof Actor a ? a : null;
        Ask ask = new Ask(cx.fiber, target);
        Object m = request.map(cx, ask);
        if (target != null && !target.listen(ask)) return new AskError(cx.fiber.rt.host.gone(target.reason()));
        if (target != null && target.bounded != null) return new Sending(ask, c -> Actors.sendWithinNow(c, target, m, nanos), nanos).start(cx);
        to.deliver(m, cx);
        return ask.await(cx, nanos);
    }

    /** The same for a program that handles {@code Actors}: {@code send} performs {@code sendWithin}. */
    static Object through(Ctx cx, Ref to, Actor.Map request, java.util.function.Function<Object, Body> send, long nanos) {
        cx.check();
        Actor target = to instanceof Actor a ? a : null;
        Ask ask = new Ask(cx.fiber, target);
        Object m = request.map(cx, ask);
        if (target != null && !target.listen(ask)) return new AskError(cx.fiber.rt.host.gone(target.reason()));
        return new Sending(ask, send.apply(m), nanos).start(cx);
    }

    private Object await(Ctx cx, long nanos) {
        if (ready() || nanos <= 0) return take(cx);
        arm(cx, nanos);
        return cx.pause(this);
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

    @Override public void deliver(Object m, Ctx from) {
        if (over || value != NONE) return;
        value = m;
        fiber.wake(from == null ? null : from.worker);
    }

    @Override void hear(Actor a, Actor.Sign sign, Worker from) {
        // One that is restarted is not gone: the request may still be in its mailbox.
        if (over || sign != Actor.Sign.CLOSED) return;
        reason = a.reason();
        gone = true;
        fiber.wake(from);
    }

    @Override public String name() { return "reply"; }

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
        value = null;   // this may stay at the actor for a while, and whoever has the address may keep it
    }
}

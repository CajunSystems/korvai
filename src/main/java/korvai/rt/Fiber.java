package korvai.rt;

import korvai.Exit;
import korvai.Killed;
import korvai.Unwind;

/** A task that runs a {@link Body}, and resumes it whenever what it waits for has come. */
abstract class Fiber extends Task {
    final Ctx cx = new Ctx(this);
    private boolean active;
    /** What this has to go on with instead of what it waits for, as when {@link Sim} finds that nobody will ever wake it. */
    Exit doom;
    /** Somebody may have a {@link Request} for a handler whose body this is in. */
    volatile boolean wanted;
    /** It has started others, or taken over a body that may have. They can need the handlers that this is in. */
    boolean hasOthers;
    /** The call that blocks the thread this runs on, or null. */
    volatile Blocking.Here call;
    /** For {@link Sim}: its node has crashed, so this must not do anything any more. */
    boolean dropped;
    /** For {@link Sim}: less than that of those that have started later. */
    int order;

    Fiber(Scheduler rt) { super(rt); }

    abstract String name();

    /** All of it. */
    abstract Region region();

    /** Gives the next body to run, with {@link Ctx#env} set for it. If there is none, null, and {@link #resting} says why. */
    abstract Body begin();

    /** Whether {@link #begin} has something to do. */
    abstract boolean hasBody();

    /** After {@link #begin} gave null: READY if it never will give one again. */
    abstract Poll resting();

    /** The body is over. */
    abstract void ended(Object value, Exit exit);

    /** False if a poll would find that it still has to wait. Only while nobody else runs. */
    final boolean canGoOn() {
        if (!active) return hasBody();
        Wait w = cx.wait;
        return w == null || wanted && asked() != null || doom != null || cx.env.region().cancelled || w.ready();
    }

    /** The innermost handler that has a request which can be dealt with now, or null. */
    private Handler asked() {
        for (Handler h = cx.env.within(); h != null; h = h.enclosing()) if (h.isPending()) return h;
        return null;
    }

    /** Whether {@link Worker#await} is over: {@code w} is ready, or {@link #serve} has something to do first. */
    final boolean canStopWaiting(Wait w) {
        if (w.ready()) return true;
        Handler h = wanted ? asked() : null;
        return h != null && cx.chain.has(h);
    }

    /**
     * Before what is there to go on with: deals with a request, if there is one. If this {@code stays} on the stack, only the frames of
     * what it has called are on the heap, and a handler further out has to wait until the caller has left it.
     */
    private void serve(boolean stays) {
        wanted = false;
        Handler h = asked();
        if (h == null) return;
        if (stays && !cx.chain.has(h)) {
            wanted = true;
            return;
        }
        // The clause runs inside of these, which may have been asked too. Those inside of h have their turn when it resumes.
        for (Handler i = h.enclosing(); i != null; i = i.enclosing()) if (i.isPending()) wanted = true;
        Wait w = cx.wait;
        cx.wait = null;
        cx.chain.pushFirst(h.serving(cx.chain.cut(h), cx.env, w));
    }

    @Override final Poll poll(Worker worker) {
        cx.worker = worker;
        cx.budget = worker.budget();
        Body b = null;
        if (!active) {
            b = begin();
            if (b == null) return resting();
            active = true;
            cx.depth = 0;
        }
        Object value = null;
        Exit exit = null;
        try {
            value = goOn(b, false);
            if (value instanceof Poll p) return p;
        } catch (Throwable t) {
            if (dropped || t instanceof Killed) return Poll.PENDING;   // for good
            exit = Exits.of(t);
        }
        active = false;
        ended(value, exit);
        return resting();
    }

    /**
     * For a caller that cannot pause, of something that has left the stack all the same, because it was too deep or for a handler: goes
     * on with that here. All frames there are belong to it, as those of whoever has paused before are with {@link Ctx#run}.
     */
    final Object finish() { return goOn(null, true); }

    /**
     * Starts {@code b}, or goes on with the frames if that is null, up to the end. Gives what they come to, or throws it. This is the only
     * place where a fiber waits. It gives a {@link Poll} if it has to leave its thread for that. If it {@code stays}, as its caller
     * cannot pause, it blocks the thread instead.
     */
    private Object goOn(Body b, boolean stays) {
        Ctx cx = this.cx;
        Object value = null;
        Throwable thrown = null;
        boolean left = b != null || stays;
        if (left) try {
            if (b != null) value = b.run(cx);
            if (cx.unwinding) value = cx.run(null, null);
        } catch (Throwable t) {
            thrown = t;
        }
        for (;; left = true) {
            if (left) {
                if (dropped && !stays) return Poll.PENDING;   // for good
                if (!cx.unwinding) {
                    if (thrown != null) throw Ctx.sneaky(thrown);
                    return value;
                }
                Exit x = cx.overflow();
                if (x != null) doom = x;
                else if (stays) { }
                else if (cx.yields) {
                    if (!wanted) {
                        cx.yields = false;
                        return Poll.YIELD;
                    }
                } else if (cx.wait != null && !wanted && !cx.again) return Poll.PENDING;
                // Otherwise the stack was too deep. Nobody else has to notice, least of all a deterministic schedule.
                cx.yields = false;
            }
            cx.again = false;
            if (wanted && doom == null) serve(stays);
            value = null;
            thrown = null;
            Wait w = cx.wait;
            if (w != null) {
                if (stays && !w.hidden) {
                    cx.chain = new Chain();
                    throw new AssertionError("something paused that cannot do so by its type");
                }
                if (doom != null || cx.env.region().cancelled) {
                    w.abandon(cx);
                    thrown = doom != null ? doom : Left.cancelled(cx.env.region());
                    doom = null;
                } else try {
                    if (!w.ready()) {
                        if (!stays) return Poll.PENDING;
                        cx.worker.await(this, w);
                        if (!w.ready()) continue;   // somebody needs a handler first
                    }
                    value = w.take(cx);
                } catch (Throwable t) {
                    thrown = t;
                }
                cx.wait = null;
            } else if (doom != null) {
                thrown = doom;
                doom = null;
            }
            cx.unwinding = false;
            try {
                value = cx.run(value, thrown);
                thrown = null;
            } catch (Throwable t) {
                thrown = t;
            }
        }
    }
}

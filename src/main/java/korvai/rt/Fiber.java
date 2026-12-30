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

    /** Before what is there to go on with: deals with a request, if there is one. All frames are on the heap now. */
    private void serve() {
        wanted = false;
        Handler h = asked();
        if (h != null) serve(h);
    }

    /** {@link #asked}, if the frames up to that handler are on the heap. Those of a caller that cannot pause are not. */
    private Handler askedHere() {
        Handler h = wanted ? asked() : null;
        return h != null && cx.chain.has(h) ? h : null;
    }

    /** Whether {@link Worker#await} is over: {@code w} is ready, or {@link #serveHere} has something to do first. */
    final boolean canStopWaiting(Wait w) { return w.ready() || askedHere() != null; }

    /** For {@link Ctx#finish}: deals with a request, if there is one that can be dealt with there. */
    final boolean serveHere() {
        if (!wanted) return false;
        wanted = false;
        Handler h = asked();
        if (h == null) return false;
        if (cx.chain.has(h)) {
            serve(h);
            return true;
        }
        wanted = true;   // for whoever is further out
        return false;
    }

    private void serve(Handler h) {
        // The clause runs inside of these, which may have been asked too. Those inside of h have their turn when it resumes.
        for (Handler i = h.enclosing(); i != null; i = i.enclosing()) if (i.isPending()) wanted = true;
        Wait w = cx.wait;
        cx.wait = null;
        cx.chain.pushFirst(h.serving(cx.chain.cut(h), cx.env, w));
    }

    @Override final Poll poll(Worker worker) {
        Ctx cx = this.cx;
        cx.worker = worker;
        cx.budget = worker.budget();
        Object value = null;
        Throwable thrown = null;
        boolean left = !active;
        if (left) {
            Body b = begin();
            if (b == null) return resting();
            active = true;
            cx.depth = 0;
            try {
                value = b.run(cx);
                if (cx.unwinding) value = cx.run(null, null);
            } catch (Throwable t) {
                thrown = t;
            }
        }
        for (;; left = true) {
            if (left) {
                if (dropped || thrown instanceof Killed) return Poll.PENDING;   // for good
                if (!cx.unwinding) break;
                Exit x = cx.overflow();
                if (x != null) doom = x;
                else if (cx.yields) {
                    cx.yields = false;
                    if (!wanted) return Poll.YIELD;
                } else if (cx.wait != null && !wanted && !cx.again) return Poll.PENDING;
                // Otherwise the stack was too deep. Nobody else has to notice, least of all a deterministic schedule.
                cx.yields = false;
            }
            cx.again = false;
            if (wanted && doom == null) serve();
            value = null;
            thrown = null;
            Wait w = cx.wait;
            if (w != null) {
                if (doom != null || cx.env.region().cancelled) {
                    w.abandon(cx);
                    thrown = doom != null ? doom : new Unwind();
                    doom = null;
                } else if (!w.ready()) return Poll.PENDING;
                else try {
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
        active = false;
        ended(value, thrown == null ? null : Exits.of(thrown));
        return resting();
    }
}

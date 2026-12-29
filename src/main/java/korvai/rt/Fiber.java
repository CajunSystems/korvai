package korvai.rt;

import korvai.Exit;
import korvai.Unwind;

/** A task that runs a {@link Body}, and resumes it whenever what it waits for has come. */
abstract class Fiber extends Task {
    final Ctx cx = new Ctx(this);
    private boolean active;
    /** Set by {@link Sim} if this will never be woken: what its wait throws. */
    Exit doom;
    /** For {@link Sim}: how many had started before this one. */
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
        return w == null || doom != null || cx.env.region().cancelled || w.ready();
    }

    @Override final Poll poll(Worker worker) {
        Ctx cx = this.cx;
        cx.worker = worker;
        cx.budget = worker.budget();
        Object value = null;
        Throwable thrown = null;
        if (!active) {
            Body b = begin();
            if (b == null) return resting();
            active = true;
            cx.depth = 0;
            try {
                value = b.run(cx);
            } catch (Throwable t) {
                thrown = t;
            }
        } else {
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
            }
            cx.unwinding = false;
            try {
                value = cx.resume(value, thrown);
                thrown = null;
            } catch (Throwable t) {
                thrown = t;
            }
        }
        while (cx.unwinding) {
            if (cx.yields) {
                cx.yields = false;
                return Poll.YIELD;
            }
            if (cx.wait != null) return Poll.PENDING;
            // The stack was too deep, and is empty now. Nobody else has to notice, least of all a deterministic schedule.
            cx.unwinding = false;
            try {
                value = cx.resume(null, null);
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

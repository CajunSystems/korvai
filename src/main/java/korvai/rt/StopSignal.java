package korvai.rt;

import kotlin.Unit;

/**
 * Whether a process is asked to end, or a node of a simulated cluster, and who waits for that. Those go on by themselves then. All others
 * are cancelled.
 */
final class StopSignal {
    /** What those who have waited for it may take until they are cancelled too, and what {@code finally} blocks may take then. In nanoseconds. */
    static final long LAST_WORK = 10_000_000_000L, CLEANUP = 10_000_000_000L;

    private final Members waiting = new Members();
    private volatile boolean asked;

    /** Gives whether anybody has waited for it. */
    boolean ask(Worker by) {
        asked = true;
        Member first = waiting.first();
        for (Member m = first; m != null; m = Members.after(m)) ((Asked) m).by.wake(by);
        return first != null;
    }

    Object await(Ctx cx) {
        cx.check();
        Asked w = new Asked(cx.fiber);
        waiting.add(w);
        return w.ready() ? w.take(cx) : cx.pause(w);
    }

    private final class Asked extends Wait {
        private final Fiber by;
        Asked(Fiber by) { this.by = by; }

        @Override boolean ready() { return asked; }
        @Override void abandon(Ctx cx) { waiting.remove(this); }

        @Override Object take(Ctx cx) {
            waiting.remove(this);
            return Unit.INSTANCE;
        }
    }
}

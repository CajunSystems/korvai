package korvai.rt;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import korvai.Exit;
import korvai.Panic;

/** Owns what is started in a scope, an actor or a runtime. None of it outlives the group. */
final class Group {
    /** What {@link #outcome} is if the group was over before anything failed. */
    record Won(Object value) { }

    /** An entry for an actor, which would otherwise be kept in memory until it is unlinked. */
    static final class Owned extends Member {
        private volatile Actor actor;
        Owned(Actor a) { actor = a; }
        /** Null if it has just ended. */
        Actor actor() { return actor; }
        void clear() { actor = null; }
    }

    final Region region;
    /** The one that waits for the rest at the end. */
    private final Fiber owner;
    final boolean isScope;
    /** Those around it. */
    final Node handlers;
    final Members actors = new Members();
    @SuppressWarnings("unused")
    private volatile int live;
    /** The first {@link Exit}, or {@link Won}. Only that one counts. */
    private volatile Object outcome;
    volatile boolean closed;

    Group(Region region, Fiber owner, boolean isScope, Node handlers) {
        this.region = region;
        this.owner = owner;
        this.isScope = isScope;
        this.handlers = handlers;
        region.group = this;
    }

    Object outcome() { return outcome; }

    /** Whether {@code exit} is the first failure, which cancels the others. */
    boolean fail(Exit exit, Worker from) { return decide(exit, from); }

    void win(Object value, Worker from) { decide(new Won(value), from); }

    private boolean decide(Object o, Worker from) {
        if (!OUTCOME.compareAndSet(this, null, o)) {
            // Whoever was first may not have come to that yet, and what this wakes next has to see it.
            region.cancelled = true;
            return false;
        }
        region.cancel(from);
        return true;
    }

    /** Before a fiber starts. */
    void enter() { LIVE.getAndAdd(this, 1); }

    /** The last thing that a fiber does. */
    void leave(Worker from) {
        if ((int) LIVE.getAndAdd(this, -1) == 1) owner.wake(from);
    }

    boolean isIdle() { return live == 0; }

    /** Until all fibers have ended. */
    final Wait idle = new Wait() {
        @Override boolean ready() { return live == 0; }
        @Override Object take(Ctx cx) { return null; }
    };

    /** The first failure is the one that counts, but a crash is a bug, and nobody else would hear of this one. */
    static void unheard(Host host, Exit exit) {
        if (exit instanceof Panic) host.report("a fiber crashed, but its scope already had another result: " + host.describe(exit));
    }

    private static final VarHandle LIVE = Handles.of(MethodHandles.lookup(), "live", int.class);
    private static final VarHandle OUTCOME = Handles.of(MethodHandles.lookup(), "outcome", Object.class);
}

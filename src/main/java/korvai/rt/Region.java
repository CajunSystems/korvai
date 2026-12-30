package korvai.rt;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayDeque;

/**
 * What can be cancelled as one: the whole of a fiber, or the part of it in a scope or under a time limit, with everything that
 * was started in there. The fiber sees it at its next effect operation, or at once if it waits.
 *
 * <p>This is the only place that knows what is cancelled. {@link #cancelled} is for the fiber itself, about what it is in. It is set from the
 * outside in, so whoever learns from somebody else that something was cancelled may still find it false for a moment, and asks
 * {@link #isBeingCancelled}. A deterministic run has a region of its own, as it may see only between two tasks what happens around it.
 */
public final class Region extends Member {
    private final Region parent;
    private final Fiber fiber;
    volatile boolean cancelled;
    private volatile Members children;

    /** Belongs to {@code fiber}. Without a {@code parent} nothing outside can cancel it, as in a {@code finally} block. */
    Region(Region parent, Fiber fiber) {
        this.parent = parent;
        this.fiber = fiber;
    }

    /**
     * From now on it is cancelled with its parent, if it has one, which can wake the fiber at once. So a new fiber has to be
     * complete by then.
     */
    Region link() {
        if (parent == null) return this;
        parent.children().add(this);
        // Whoever cancels it sets this first and then goes through the children.
        if (parent.cancelled) cancelled = true;
        return this;
    }

    private Members children() {
        Members c = children;
        if (c != null) return c;
        c = new Members();
        return CHILDREN.compareAndSet(this, null, c) ? c : children;
    }

    /** It is over, and cancelling the parent need not come here any more. */
    void close() {
        if (parent != null) parent.children.remove(this);
    }

    /** The same as {@link #cancelled}, but true from the moment that one around it is. */
    boolean isBeingCancelled() {
        for (Region r = this; r != null; r = r.parent) if (r.cancelled) return true;
        return false;
    }

    boolean isOf(Fiber f) { return fiber == f; }

    /** {@code from} is the worker that the caller runs on, or null. */
    void cancel(Worker from) {
        ArrayDeque<Region> rest = null;   // not a recursion, as scopes can be nested deeper than the stack
        for (Region r = this; r != null; r = rest == null ? null : rest.poll()) {
            r.cancelled = true;
            r.fiber.wake(from);
            Blocking.Here call = r.fiber.call;
            if (call != null) call.stop();
            Members cs = r.children;
            if (cs == null) continue;
            for (Member m = cs.first(); m != null; m = Members.after(m)) {
                if (rest == null) rest = new ArrayDeque<>();
                rest.add((Region) m);
            }
        }
    }

    private static final VarHandle CHILDREN = Handles.of(MethodHandles.lookup(), "children", Members.class);
}

package korvai.rt;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayDeque;
import java.util.function.Predicate;
import korvai.Exit;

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
    /** What this is in without being cancelled with it: for a {@code finally} block, and for a deterministic run. */
    private Region around;
    private boolean isApart;
    /** For the body of a handler: is in the region that has resumed it, if that is another one than the handler is in. */
    private volatile Region resumer;
    /** What this is the {@link #resumer} of. */
    private Region body;
    volatile boolean cancelled;
    /** For the body of a handler: what the clause has failed with that gave it up, or null. Set before it is cancelled. */
    Exit why;
    /** For the body of a handler: a clause has given it up before anything else ended it. That stays the reason, whatever is cancelled later. */
    boolean isGivenUp;
    private volatile Members children;
    /** What is started in here, if this has a group of its own. Only {@link Meter} needs to come there from here. */
    Group group;

    /** Belongs to {@code fiber}. Without a {@code parent} nothing outside can cancel it. */
    Region(Region parent, Fiber fiber) {
        this.parent = parent;
        this.fiber = fiber;
    }

    /** For a {@code finally} block in {@code around}. */
    static Region apart(Region around, Fiber fiber) {
        Region r = new Region(null, fiber);
        r.around = around;
        r.isApart = true;
        return r;
    }

    /** For a deterministic run, which sees to it by itself that it is cancelled with {@code r}. */
    void around(Region r) { around = r; }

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
        Region r = resumer;
        if (r != null) r.close();
    }

    /**
     * This is the body of a handler, and {@code r} is where a clause resumes it. That can be in a scope or under a limit of the clause, which
     * then cancels this too.
     */
    void resumedIn(Region r, Fiber f, Worker from) {
        Region old = resumer;
        if (old != null) {
            if (old.parent == r) return;
            old.close();
            resumer = null;
        }
        // The clause itself is where the handler is, but apart from that if it does something for a `finally` block.
        if (r == parent || r.isApart && r.around == parent) return;
        Region link = new Region(r, f);
        link.body = this;
        resumer = link;
        if (link.link().cancelled) cancel(from);
    }

    /** What {@link #any} takes for around this: what cancels it, also what a deterministic run is in, or also what a {@code finally} block is in. */
    private enum Far { CANCELS, RUNS, ALL }

    /** Calls {@code f} for this and all around it, until that gives true. */
    private boolean any(Far far, Predicate<Region> f) {
        for (Region r = this; r != null; ) {
            if (f.test(r)) return true;
            Region by = r.resumer, up = r.parent;
            // Usually the clause is in what the handler is in, so that this comes there anyway.
            if (by != null && (up == null || by.reaches(up))) up = by;
            else if (by != null && by.any(far, f)) return true;
            r = up != null || far == Far.CANCELS || r.isApart && far == Far.RUNS ? up : r.around;
        }
        return false;
    }

    private boolean reaches(Region other) {
        for (Region r = this; r != null; r = r.parent) if (r == other) return true;
        return false;
    }

    /** The same as {@link #cancelled}, but true from the moment that one around it is. */
    boolean isBeingCancelled() { return cancelled || any(Far.CANCELS, r -> r.cancelled); }

    /** The outermost one around this that is cancelled, or this, but none around what was given up. */
    Region outermostCancelled() {
        Region[] out = {this};
        any(Far.CANCELS, r -> {
            if (!r.cancelled) return false;
            if (r.body == null) out[0] = r;
            return r.isGivenUp;
        });
        return out[0];
    }

    /** What this is in, or null. */
    Region outside() { return resumer != null ? resumer.parent : parent != null ? parent : around; }

    boolean isInside(Region other) { return any(Far.ALL, r -> r == other); }

    /** The same, but not for what is in a {@code finally} block in there, and goes on if {@code other} is cancelled. */
    boolean isPartOf(Region other) { return any(Far.RUNS, r -> r == other); }

    Fiber fiber() { return fiber; }

    /** The latest that is cancelled with this, or null. */
    Member firstChild() {
        Members c = children;
        return c == null ? null : c.first();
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
            if (r.body != null) {
                if (rest == null) rest = new ArrayDeque<>();
                rest.add(r.body);
            }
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

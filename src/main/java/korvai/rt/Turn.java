package korvai.rt;

/**
 * Of a clause that changes a {@code var} which a handler further out changes too. Until it resumes its body or ends, that one and all
 * in between start no clause in its fiber, except for what is part of this: the clause may wait for that.
 */
final class Turn {
    /** The one that this is a part of, or null. */
    final Turn next;
    private final Handler by, last;
    private volatile boolean open = true;

    /** For a clause of {@code by}. {@code last} is the outermost handler that has to wait. */
    Turn(Turn next, Handler by, Handler last) {
        this.next = live(next);
        this.by = by;
        this.last = last;
        for (Handler h = by.enclosing(); ; h = h.enclosing()) {
            h.heldBy(this);
            if (h == last) break;
        }
    }

    /** {@code t}, or the first around it that is not over, so that none are kept for longer than they have to be. */
    static Turn live(Turn t) {
        while (t != null && !t.open) t = t.next;
        return t;
    }

    boolean isOpen() { return open; }

    /** Whether what has {@code t} is a part of this. */
    boolean has(Turn t) {
        for (; t != null; t = t.next) if (t == this) return true;
        return false;
    }

    /** Before the body goes on, as {@code by} may be elsewhere then. */
    void end(Ctx cx) {
        if (!open) return;
        open = false;
        for (Handler h = by.enclosing(); h != null; h = h.enclosing()) {
            h.goesOn(cx);
            if (h == last) break;
        }
    }
}

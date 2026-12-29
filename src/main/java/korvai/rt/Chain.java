package korvai.rt;

/** Frames of a paused computation, innermost first. Callers push theirs after their callees, so they go to the end. */
final class Chain {
    Frame head, tail;

    boolean isEmpty() { return head == null; }

    void push(Frame f) { link(f, f); }

    /** Takes all of {@code c}. */
    void append(Chain c) {
        if (c.head == null) return;
        link(c.head, c.tail);
        c.head = c.tail = null;
    }

    void link(Frame first, Frame last) {
        // So that nobody has to look for a handler among the frames.
        if (first instanceof Handler h) h.before = tail;
        if (head == null) head = first; else tail.next = first;
        tail = last;
    }

    /** {@code f} goes on before all others. */
    void pushFirst(Frame f) {
        f.next = head;
        if (head instanceof Handler h) h.before = f;
        if (f instanceof Handler h) h.before = null;
        if (head == null) tail = f;
        head = f;
    }

    /** Whether there are more than {@code n}. */
    boolean isLongerThan(int n) {
        for (Frame f = head; f != null; f = f.next) if (n-- == 0) return true;
        return false;
    }

    /** Takes away the frames before {@code h}, which are those of its body, and {@code h} itself. */
    Chain cut(Handler h) {
        assert has(h);
        Chain body = new Chain();
        Frame last = h.before;
        if (last != null) {
            body.head = head;
            body.tail = last;
            last.next = null;
        }
        head = h.next;
        if (head == null) tail = null; else if (head instanceof Handler o) o.before = null;
        h.next = h.before = null;
        return body;
    }

    private boolean has(Handler h) {
        Frame before = null;
        for (Frame f = head; f != null; f = f.next) {
            if (f == h) return h.before == before;
            before = f;
        }
        return false;
    }
}

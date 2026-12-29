package korvai.rt;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * A set that any thread can add to and remove from without a lock, the latest first. Adding is one CAS. Those removed are only
 * marked, unless they are the latest. Now and then somebody unlinks them, after as many as there were members the last time, so
 * that costs constant time for each.
 *
 * <p>Both of these see each other, whichever comes first: whoever adds something and then looks at a flag, and whoever sets the
 * flag and then goes through the members.
 */
final class Members {
    private static final Member CLOSED = new Member();

    private volatile Member head;
    @SuppressWarnings("unused")
    private volatile int removed;
    private volatile int purgeAt = 64;
    @SuppressWarnings("unused")
    private volatile int purging;

    /** False if this is closed. */
    boolean add(Member m) {
        for (;;) {
            Member h = head;
            if (h == CLOSED) return false;
            m.next = h;
            if (HEAD.compareAndSet(this, h, m)) return true;
        }
    }

    void remove(Member m) {
        m.over = true;
        // What comes next may have been removed too by now, but the way from there leads to all that have not.
        if (head == m && HEAD.compareAndSet(this, m, m.next)) return;
        if ((int) REMOVED.getAndAdd(this, 1) + 1 >= purgeAt) purge();
    }

    /** The latest, or null. */
    Member first() {
        Member h = head;
        return h == CLOSED ? null : live(h);
    }

    static Member after(Member m) { return live(m.next); }

    private static Member live(Member m) {
        while (m != null && m.over) m = m.next;
        return m;
    }

    /** Lets nobody in any more, if there is nobody. */
    boolean closeIfEmpty() {
        Member h = head;
        return h == CLOSED || live(h) == null && HEAD.compareAndSet(this, h, CLOSED);
    }

    /** Lets nobody in any more, and gives those who were there, the latest first. */
    Member close() {
        Member h = (Member) HEAD.getAndSet(this, CLOSED);
        return h == CLOSED ? null : live(h);
    }

    /** From {@code m} on, the oldest first. */
    static Member[] oldestFirst(Member m) {
        int n = 0;
        for (Member x = m; x != null; x = after(x)) n++;
        Member[] all = new Member[n];
        // There may be fewer by now, but not more.
        for (; m != null && n > 0; m = after(m)) all[--n] = m;
        return n == 0 ? all : java.util.Arrays.copyOfRange(all, n, all.length);
    }

    /** Only one at a time changes links. Others may go along them meanwhile: an old link leads to the same members in the end. */
    private void purge() {
        if (!PURGING.compareAndSet(this, 0, 1)) return;
        int left = 0, gone = 0;
        for (Member m = head; m != null && m != CLOSED; ) {
            Member n = m.next;
            for (; n != null && n.over; n = n.next) gone++;
            m.next = n;
            left++;
            m = n;
        }
        purgeAt = Math.max(64, left);
        REMOVED.getAndAdd(this, -gone);
        purging = 0;
    }

    private static final VarHandle HEAD = Handles.of(MethodHandles.lookup(), "head", Member.class);
    private static final VarHandle REMOVED = Handles.of(MethodHandles.lookup(), "removed", int.class);
    private static final VarHandle PURGING = Handles.of(MethodHandles.lookup(), "purging", int.class);
}

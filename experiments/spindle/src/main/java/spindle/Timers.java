package spindle;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * A worker's timers: Tokio's hierarchical wheel, 6 levels of 64 slots, 1 ms per slot in the lowest. Arming, cancelling and
 * finding the next deadline take constant time however far away the deadline is. (One wheel of 512 slots, as section 4.5 of
 * the design has it, would put the 5 s timeout of nearly every ask into its sorted overflow.)
 *
 * <p>Only the worker itself touches the wheel. A task that has moved to another worker cancels its timer through
 * {@link #cancelled}, which the owner empties before it looks at the wheel.
 */
final class Timers {
    private static final int LEVELS = 6, BITS = 6, SLOTS = 1 << BITS;
    private static final long MAX = (1L << LEVELS * BITS) - 1, TICK = 1_000_000;

    /** Entries are linked both ways, so that one can take itself out. */
    abstract static class Timer extends Wait {
        Timer prev, next;
        int slot = -1;
        long tick;
        Timers wheel;
        Timer nextCancelled;

        /** Its time has come. On the wheel's worker. */
        abstract void fire(Worker w);

        /** By the task that armed it, on any worker, and once at most. */
        final void disarm(Worker w) {
            if (wheel == null) return;
            if (wheel == w.timers) w.timers.remove(this);
            else wheel.cancelRemotely(this);
            wheel = null;
        }
    }

    private final Worker owner;
    private final long base = System.nanoTime();
    private final Timer[] slots = new Timer[LEVELS * SLOTS];
    private final long[] occupied = new long[LEVELS];
    /** All ticks up to this one are done. */
    private long elapsed;
    private int count;
    @SuppressWarnings("unused")
    private volatile Timer cancelled;

    Timers(Worker owner) { this.owner = owner; }

    boolean isEmpty() { return count == 0; }

    void arm(Timer t, long nanos) {
        t.wheel = this;
        // Rounded up, as a timer may be late but never early.
        t.tick = (System.nanoTime() - base + Math.max(0, nanos) + TICK - 1) / TICK;
        count++;
        insert(t);
    }

    private void insert(Timer t) {
        long at = Math.min(Math.max(t.tick, elapsed + 1), elapsed + MAX / 2);
        int level = Math.min(LEVELS - 1, (63 - Long.numberOfLeadingZeros((elapsed ^ at) | SLOTS - 1)) / BITS);
        int i = (int) (at >>> level * BITS) & SLOTS - 1, s = level * SLOTS + i;
        Timer first = slots[s];
        t.prev = null;
        t.next = first;
        if (first != null) first.prev = t;
        slots[s] = t;
        t.slot = s;
        occupied[level] |= 1L << i;
    }

    private void remove(Timer t) {
        int s = t.slot;
        if (s < 0) return;   // it has fired
        t.slot = -1;
        count--;
        if (t.next != null) t.next.prev = t.prev;
        if (t.prev != null) t.prev.next = t.next;
        else if ((slots[s] = t.next) == null) occupied[s / SLOTS] &= ~(1L << s % SLOTS);
        t.prev = t.next = null;
    }

    private void cancelRemotely(Timer t) {
        do t.nextCancelled = cancelled; while (!CANCELLED.compareAndSet(this, t.nextCancelled, t));
    }

    /** The lowest occupied slot that comes next, or -1. All those in a lower level come before those in a higher one. */
    private int nextSlot() {
        for (int l = 0; l < LEVELS; l++) {
            if (occupied[l] == 0) continue;
            int now = (int) (elapsed >>> l * BITS) & SLOTS - 1;
            return l * SLOTS + (now + Long.numberOfTrailingZeros(Long.rotateRight(occupied[l], now)) & SLOTS - 1);
        }
        return -1;
    }

    private long startOf(int slot) {
        int shift = slot / SLOTS * BITS;
        long range = (long) SLOTS << shift, t = (elapsed & -range) + ((long) (slot % SLOTS) << shift);
        return t <= elapsed ? t + range : t;
    }

    /** In {@link System#nanoTime} when something has to be done next. There must be a timer. */
    long nextDeadline() { return base + startOf(nextSlot()) * TICK; }

    /** Fires what is due, and says whether anything was. */
    boolean advance() {
        if (cancelled != null)
            for (Timer t = (Timer) CANCELLED.getAndSet(this, null); t != null; t = t.nextCancelled) remove(t);
        long now = (System.nanoTime() - base) / TICK;
        boolean fired = false;
        for (int s; (s = nextSlot()) >= 0; ) {
            long at = startOf(s);
            if (at > now) break;
            elapsed = at;
            Timer t = slots[s];
            slots[s] = null;
            occupied[s / SLOTS] &= ~(1L << s % SLOTS);
            while (t != null) {
                Timer next = t.next;
                t.prev = t.next = null;
                if (t.tick <= at) {
                    t.slot = -1;
                    count--;
                    t.fire(owner);
                    fired = true;
                } else insert(t);   // to a lower level
                t = next;
            }
        }
        elapsed = Math.max(elapsed, now);
        return fired;
    }

    private static final VarHandle CANCELLED;
    static {
        try {
            CANCELLED = MethodHandles.lookup().findVarHandle(Timers.class, "cancelled", Timer.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}

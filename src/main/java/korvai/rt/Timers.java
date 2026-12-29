package korvai.rt;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * A worker's timers: Tokio's hierarchical wheel, 6 levels of 64 slots, 1 ms per slot in the lowest. Arming, cancelling and
 * finding the next deadline take constant time however far away the deadline is.
 *
 * <p>Only the worker itself touches the wheel. A task that has moved to another worker cancels its timer through
 * {@link #disarmed}, which the owner empties before it looks at the wheel. And if the worker is busy with one task for long,
 * {@link Monitor} fires what is due with {@link #fireFor}, which changes nothing here.
 */
final class Timers {
    private static final int LEVELS = 6, BITS = 6, SLOTS = 1 << BITS;
    private static final long MAX = (1L << LEVELS * BITS) - 1, TICK = 1_000_000;

    private final Worker owner;
    private final long base = System.nanoTime();
    private final Timer[] slots = new Timer[LEVELS * SLOTS];
    private final long[] occupied = new long[LEVELS];
    /** All ticks up to this one are done. */
    private long elapsed;
    private int count;
    @SuppressWarnings("unused")
    private volatile Timer disarmed;

    Timers(Worker owner) { this.owner = owner; }

    boolean isEmpty() { return count == 0; }

    void arm(Timer t, long nanos) {
        // Rounded up, as a timer may be late but never early.
        t.tick = Math.max(1, (System.nanoTime() - base + nanos + TICK - 1) / TICK);
        count++;
        insert(t);
    }

    private void insert(Timer t) {
        long at = Math.min(Math.max(t.tick, elapsed + 1), elapsed + MAX / 2);
        int level = Math.min(LEVELS - 1, (63 - Long.numberOfLeadingZeros((elapsed ^ at) | SLOTS - 1)) / BITS);
        int i = (int) (at >>> level * BITS) & SLOTS - 1, s = level * SLOTS + i;
        Timer first = slots[s];
        t.before = null;
        t.after = first;
        if (first != null) first.before = t;
        slots[s] = t;
        t.slot = s;
        occupied[level] |= 1L << i;
    }

    void disarm(Timer t) {
        int s = t.slot;
        if (s < 0) return;   // it has fired
        t.slot = -1;
        count--;
        if (t.after != null) t.after.before = t.before;
        if (t.before != null) t.before.after = t.after;
        else if ((slots[s] = t.after) == null) occupied[s / SLOTS] &= ~(1L << s % SLOTS);
        t.before = t.after = null;
    }

    void disarmRemotely(Timer t) {
        do t.nextDisarmed = disarmed; while (!DISARMED.compareAndSet(this, t.nextDisarmed, t));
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
        if (disarmed != null) for (Timer t = (Timer) DISARMED.getAndSet(this, null); t != null; ) {
            Timer next = t.nextDisarmed;
            t.nextDisarmed = null;
            disarm(t);
            t = next;
        }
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
                Timer next = t.after;
                t.before = t.after = null;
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

    /**
     * Fires what is due without changing the wheel, while its worker is busy with something else. This reads what the
     * worker may be writing, so it can miss a timer or see it twice. The next call or the worker itself finds the rest.
     */
    void fireFor() {
        if (count == 0) return;
        long now = (System.nanoTime() - base) / TICK, done = elapsed;
        for (int s = 0; s < slots.length; s++) {
            Timer t = slots[s];
            if (t == null) continue;
            // As startOf, but for the time as it was when the worker last looked.
            int shift = s / SLOTS * BITS;
            long range = (long) SLOTS << shift, at = (done & -range) + ((long) (s % SLOTS) << shift);
            if ((at <= done ? at + range : at) > now) continue;
            // The links may change underneath, even into a circle.
            for (int left = count + SLOTS; t != null && left > 0; left--, t = t.after)
                if (t.tick != 0 && t.tick <= now && t.slot >= 0) t.fire(null);
        }
    }

    private static final VarHandle DISARMED = Handles.of(MethodHandles.lookup(), "disarmed", Timer.class);
}

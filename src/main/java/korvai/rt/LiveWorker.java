package korvai.rt;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.SplittableRandom;
import java.util.concurrent.locks.LockSupport;
import korvai.Pos;
import korvai.Unwind;

/**
 * One thread of {@link Live}. It looks for work in its slot, in its own queue, in the queue for all and in those of others, and
 * every 61st time in the queue for all first, and every 8th while there are some in it.
 *
 * <p>The slot holds the task that was woken last. If A sends to B, B runs next on the same processor, whose caches still have the
 * message. Nobody else can steal it from there, and after 3 of these in a row it goes to the end of the queue.
 */
final class LiveWorker extends Worker implements Runnable {
    private static final int SLOT_POLLS = 3, INJECTOR_INTERVAL = 61, CROWDED_INTERVAL = 8, BUDGET = 128;

    /** What {@link Ctx#MAX_DEPTH} calls have to fit into. */
    static final long STACK = 16 << 20;

    private final Live live;
    final Thread thread;
    final LocalQueue local = new LocalQueue();
    final Timers timers = new Timers(this);
    private final SplittableRandom random;
    private Task slot;
    private int slotPolls, tick;
    private boolean searching;
    /** It is time to see whether there are too many workers. */
    private boolean asks;
    volatile boolean notified;
    /** It waits in {@link Driver} instead of parking, or is about to. */
    volatile boolean driving;
    /** Odd while a task runs. For {@link Monitor}. */
    private long polls;
    // What Monitor saw last.
    long seen;
    Task handed;
    int looks;
    /** It is counted as blocked, since it computes for long or is in a call. Changes with the lock of {@link Live}. */
    volatile boolean isBlocked;
    /** Only its own thread says when that is over. */
    boolean isInCall;

    private static final class WorkerThread extends Thread {
        WorkerThread(Runnable r, String name) { super(null, r, name, STACK); }
    }

    LiveWorker(Live live, int index) {
        super(live);
        this.live = live;
        random = new SplittableRandom(index * 0x9E3779B97F4A7C15L);
        thread = new WorkerThread(this, "korvai-" + index);
        thread.setDaemon(true);
    }

    static boolean isCurrent() { return Thread.currentThread() instanceof WorkerThread; }

    @Override public void run() {
        while (!live.shutdown) {
            if (asks) {
                asks = false;
                if (live.areTooMany() && leave()) continue;
            }
            Task t = next();
            if (t == null && startSearching()) t = steal();
            if (t == null) {
                park();
                continue;
            }
            if (searching) stopSearching();
            POLLS.setOpaque(this, polls + 1);
            t.run(this);
            Thread.interrupted();   // is not meant for the next task
            POLLS.setOpaque(this, polls + 1);
            if (isBlocked) {
                live.goesOn(this);
                asks = true;   // there is one more now
            }
        }
    }

    /**
     * There were some in the queue for all at the last look. Those in our own may always have something to do, and then the others would
     * get one turn in 61. More often than every 8th time costs more than it gives, as all workers meet at that queue.
     */
    private boolean isCrowded;

    private Task next() {
        if (++tick % INJECTOR_INTERVAL == 0) {
            asks = true;
            if (!timers.isEmpty()) timers.advance();
            Driver d = live.driver;
            if (d != null) look(d, this);
            Task t = live.injector.poll();
            isCrowded = t != null;
            if (t != null) return t;
        } else if (isCrowded && tick % CROWDED_INTERVAL == 0) {
            Task t = live.injector.poll();
            if (t != null) return t;
            isCrowded = false;
        }
        Task t = slot;
        if (t != null) {
            SLOT.setOpaque(this, null);
            if (slotPolls++ < SLOT_POLLS) return t;
            local.push(t, live.injector);
        }
        slotPolls = 0;
        t = local.pop();
        return t != null ? t : live.injector.poll();
    }

    @Override void schedule(Task t) {
        Task last = slot;
        SLOT.setOpaque(this, t);
        if (last != null) yielded(last);
    }

    @Override void yielded(Task t) {
        local.push(t, live.injector);
        live.notifyParked();
    }

    @Override void await(Fiber f, Wait w) {
        if (f.canStopWaiting(w)) return;
        // Others steal what is in the queue, and Monitor sees to the timers.
        Task t = slot;
        SLOT.setOpaque(this, null);
        if (t != null) live.inject(t);
        live.blocks(this);
        try {
            if (f.block(f, w, live)) return;
            // Nobody waits for this program any more. The next operation gives up the turn, for good.
            f.cx.budget = 0;
            throw new Unwind();
        } finally {
            live.goesOn(this);
        }
    }

    @Override boolean tryCall() { return slot == null && local.isEmpty() && timers.isEmpty() && live.injector.isEmpty() && live.tryCall(this); }
    @Override void called() { live.called(this); }

    @Override int budget() { return BUDGET; }

    /** Not if nobody waits here. The task would only wake another worker, which then takes it away from its caches. */
    @Override boolean letOthers(Ctx cx, Object what, Pos pos) {
        // A fiber that is alone here takes no other task from the queue and ends none, so this has to look too.
        if (isBlocked) live.goesOn(this);
        if (live.areTooMany()) return asks = true;
        if (slot != null || !local.isEmpty() || !live.injector.isEmpty() || live.shutdown || !timers.isEmpty() && timers.advance()) return true;
        cx.budget = BUDGET;
        POLLS.setOpaque(this, polls + 2);   // it is not stuck
        return false;
    }

    @Override long now() { return System.nanoTime(); }
    @Override long date() { return System.currentTimeMillis() * 1_000_000; }
    @Override void arm(Timer t, long nanos) { timers.arm(t, nanos); }
    @Override void disarm(Timer t) { timers.disarm(t); }
    @Override void disarmRemotely(Timer t) { timers.disarmRemotely(t); }

    // ---- For the monitor ----

    long polls() { return (long) POLLS.getOpaque(this); }
    Task slot() { return (Task) SLOT.getOpaque(this); }

    // ---- Without work ----

    private boolean startSearching() {
        if (searching) return true;
        return searching = live.tryStartSearching();
    }

    /** Found some. The last one to stop wakes another, so that new work keeps spreading. */
    private void stopSearching() {
        searching = false;
        if (live.stopSearching()) live.notifyParked();
    }

    private Task steal() {
        LiveWorker[] all = live.workers;
        int n = all.length, start = random.nextInt(n);
        for (int i = 0; i < n; i++) {
            LiveWorker v = all[(start + i) % n];
            if (v == this) continue;
            Task t = v.local.stealInto(local);
            if (t != null) return t;
        }
        return live.injector.poll();
    }

    /**
     * Says first that it is idle and then looks at every queue once more, while others add a task and then look who is idle. So
     * either it finds the task or they find it.
     */
    private void park() {
        if (searching) {
            searching = false;
            live.stopSearching();
        }
        if (!timers.isEmpty() && timers.advance()) return;   // that has woken something
        live.addIdle(this);
        if (live.hasWork() && live.goesOnFor(this)) return;
        sleep();
    }

    /** Leaves what it has to the others and sleeps, if there are too many. */
    private boolean leave() {
        if (!timers.isEmpty()) timers.advance();
        if (!live.leave(this)) return false;
        if (searching) {
            searching = false;
            live.stopSearching();
        }
        Task t = slot;
        SLOT.setOpaque(this, null);
        if (t != null) live.injector.add(t);
        while ((t = local.pop()) != null) live.injector.add(t);
        live.notifyParked();
        sleep();
        return true;
    }

    /** Until somebody wakes it, or one of its timers or a socket does. It is idle already. */
    private void sleep() {
        asks = true;
        boolean timed = !timers.isEmpty();
        long deadline = timed ? timers.nextDeadline() : 0;
        Driver d = live.driver;
        if (d != null && d.take()) {
            try {
                driving = true;
                if (drive(d, timed, deadline)) return;
            } finally {
                driving = false;
                d.release();
            }
        } else while (!notified) {
            if (live.shutdown) return;
            Thread.interrupted();   // or parking would end at once, again and again
            if (!timed) {
                LockSupport.park(live);
                continue;
            }
            long left = deadline - System.nanoTime();
            if (left > 0) LockSupport.parkNanos(live, left);
            else if (live.removeIdle(this)) return;   // the next round fires what is due
            else Thread.onSpinWait();                 // somebody has just taken this one, and says so in a moment
        }
        notified = false;
        searching = true;   // whoever woke it has counted it already
    }

    /** Waits for sockets too. True if there is something to do, and false if somebody has woken this for that. */
    private boolean drive(Driver d, boolean timed, long deadline) {
        while (!notified) {
            if (live.shutdown) return true;
            Thread.interrupted();   // or this would not wait
            long left = timed ? deadline - System.nanoTime() : -1;
            if (!timed || left > 0) d.poll(this, left);
            // Who was woken for a socket is here, or others have stolen it already.
            if ((slot != null || timed && System.nanoTime() >= deadline) && live.removeIdle(this)) return true;
        }
        return false;
    }

    /** Wakes those whose sockets are ready, unless somebody else sees to that. */
    static void look(Driver d, Worker by) {
        if (!d.take()) return;
        try {
            d.poll(by, 0);
        } finally {
            d.release();
        }
    }

    /** After {@link #notified} was set. */
    void unpark() {
        if (driving) live.driver.wakeup(); else LockSupport.unpark(thread);
    }

    private static final VarHandle SLOT = Handles.of(MethodHandles.lookup(), "slot", Task.class);
    private static final VarHandle POLLS = Handles.of(MethodHandles.lookup(), "polls", long.class);
}

package korvai.rt;

import java.util.concurrent.locks.LockSupport;
import korvai.Pos;

/**
 * Helps the tasks of a worker that is busy with a single one for long, as code without effects cannot be made to stop. What is
 * in its queue others steal anyway. This adds what is in its slot to the queue for all, and fires its timers. If it takes longer,
 * another worker takes its place. This takes nothing from the worker, which goes on as if this did not exist: a task's state
 * decides who gets to run it.
 */
final class Monitor extends Worker implements Runnable {
    private static final long INTERVAL = 1_000_000;
    /** After so many looks at the same task of a worker, another one takes its place. */
    private static final int LONG = 3;

    private final Live live;
    final Thread thread;
    private volatile boolean asleep;

    Monitor(Live live) {
        super(live);
        this.live = live;
        thread = new Thread(null, this, "korvai-monitor", LiveWorker.STACK);
        thread.setDaemon(true);
    }

    @Override public void run() {
        live.record();
        while (!live.shutdown) {
            // While all are idle there is nothing to do, and no reason to keep a processor from sleeping.
            for (LiveWorker w : live.workers) if (w.isBlocked && (w.polls() & 1) == 0) live.computesNoMore(w);
            asleep = true;
            while (live.allIdle() && !live.shutdown) {
                // The last one to park may have found this at the driver. Another one that wakes up takes it.
                Driver d = live.driver;
                if (d != null && !d.isTaken()) live.notifyParked();
                Thread.interrupted();   // or parking would end at once, again and again
                if (timers.isEmpty()) LockSupport.park(this);
                else {
                    timers.advance();
                    if (!timers.isEmpty()) LockSupport.parkNanos(this, timers.nextDeadline() - System.nanoTime());
                }
            }
            asleep = false;
            Thread.interrupted();
            LockSupport.parkNanos(this, INTERVAL);
            // Whoever waited there may have found something that takes long.
            Driver d = live.driver;
            if (d != null) LiveWorker.look(d, null);
            if (!timers.isEmpty()) timers.advance();
            boolean allStuck = true;
            int forLong = 0;
            for (LiveWorker w : live.workers) {
                long polls = w.polls();
                boolean stuck = (polls & 1) == 1 && polls == w.seen;
                w.seen = polls;
                if (!stuck) {
                    allStuck = false;
                    w.handed = null;
                    w.looks = 0;
                    if (w.isBlocked) live.computesNoMore(w);
                    continue;
                }
                if (++w.looks >= LONG && !w.isBlocked) forLong++;
                w.timers.fireFor();
                Task t = w.slot();
                if (t == null || t == w.handed || !t.isScheduled()) continue;
                w.handed = t;
                live.inject(t);
            }
            // Not as soon as one does: while another goes on, all have their turn. And on a busy machine one may just not get a processor.
            if (forLong > 0 && forLong >= live.busy()) for (LiveWorker w : live.workers) if (w.looks >= LONG) live.computes(w, w.seen);
            // Other nodes must not think that this one is gone.
            if (allStuck && d != null) for (Job j : live.jobs) if (j.isScheduled()) j.run(this);
        }
    }

    // ---- As a worker, for a job at a time ----

    private final Timers timers = new Timers(this);

    @Override void schedule(Task t) { live.inject(t); }
    @Override void yielded(Task t) { live.inject(t); }
    @Override long now() { return System.nanoTime(); }
    @Override long date() { return System.currentTimeMillis() * 1_000_000; }
    @Override void arm(Timer t, long nanos) { timers.arm(t, nanos); }
    @Override void disarm(Timer t) { timers.disarm(t); }
    @Override void disarmRemotely(Timer t) { timers.disarmRemotely(t); }
    // It never runs a fiber.
    @Override int budget() { throw new AssertionError(); }
    @Override boolean letOthers(Ctx cx, Object what, Pos pos) { throw new AssertionError(); }
    @Override void await(Fiber f, Wait w) { throw new AssertionError(); }

    void workerWoken() {
        if (asleep) LockSupport.unpark(thread);
    }
}

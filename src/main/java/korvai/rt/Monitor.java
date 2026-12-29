package korvai.rt;

import java.util.concurrent.locks.LockSupport;

/**
 * Helps the tasks of a worker that is busy with a single one for long, as code without effects cannot be made to stop. What is
 * in its queue others steal anyway. This adds what is in its slot to the queue for all, and fires its timers. It takes nothing
 * from the worker, which goes on as if this did not exist: a task's state decides who gets to run it.
 */
final class Monitor implements Runnable {
    private static final long INTERVAL = 1_000_000;

    private final Live live;
    final Thread thread;
    private volatile boolean asleep;

    Monitor(Live live) {
        this.live = live;
        thread = new Thread(this, "korvai-monitor");
        thread.setDaemon(true);
    }

    @Override public void run() {
        while (!live.shutdown) {
            // While all are idle there is nothing to do, and no reason to keep a processor from sleeping.
            asleep = true;
            while (live.allIdle() && !live.shutdown) {
                Thread.interrupted();   // or parking would end at once, again and again
                LockSupport.park(this);
            }
            asleep = false;
            Thread.interrupted();
            LockSupport.parkNanos(this, INTERVAL);
            for (LiveWorker w : live.workers) {
                long polls = w.polls();
                boolean stuck = (polls & 1) == 1 && polls == w.seen;
                w.seen = polls;
                if (!stuck) {
                    w.handed = null;
                    continue;
                }
                w.timers.fireFor();
                Task t = w.slot();
                if (t == null || t == w.handed || !t.isScheduled()) continue;
                w.handed = t;
                live.inject(t);
            }
        }
    }

    void workerWoken() {
        if (asleep) LockSupport.unpark(thread);
    }
}

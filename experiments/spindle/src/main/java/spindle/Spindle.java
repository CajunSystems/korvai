package spindle;

import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * A Tokio-style runtime for the JVM: N platform worker threads, a local run queue per worker plus a LIFO
 * slot, work-stealing, a global injector, and Tokio's rules for waking idle workers (at most half the
 * workers search at once, and a worker is woken only when no one is already searching).
 *
 * <p>There is no I/O reactor or timer wheel. The benchmarks do no I/O and use no timeouts, so those parts
 * would never run. In Tokio, one parked worker blocks in epoll/kqueue instead of a plain park.
 */
public final class Spindle {
    /** Messages an actor handles per poll before it yields (Tokio's coop budget is 128). */
    public static final int BUDGET = 128;

    final Worker[] workers;
    final ConcurrentLinkedQueue<Task> injector = new ConcurrentLinkedQueue<>();
    private final AtomicInteger searchers = new AtomicInteger();
    private final ArrayDeque<Worker> idle = new ArrayDeque<>();
    private volatile int idleCount;
    volatile boolean shutdown;

    public Spindle(int threads) {
        workers = new Worker[threads];
        for (int i = 0; i < threads; i++) workers[i] = new Worker(this, i);
        for (Worker w : workers) w.start();
    }

    public int threads() { return workers.length; }

    /** Starts a task. Callable from any thread. */
    public void spawn(Task t) { t.wake(); }

    void schedule(Task t, Worker from) {
        Worker w = from != null ? from : Thread.currentThread() instanceof Worker cw ? cw : null;
        if (w != null && w.rt == this) {
            w.scheduleLocal(t);
        } else {
            injector.add(t);
            notifyParked();
        }
    }

    /** Wakes one idle worker if there is new work and nobody is already searching for it. */
    void notifyParked() {
        if (searchers.get() != 0 || idleCount == 0) return;
        Worker w;
        synchronized (idle) {
            if (searchers.get() != 0) return;
            w = idle.pollLast();
            if (w == null) return;
            idleCount = idle.size();
            searchers.incrementAndGet();   // the woken worker starts out searching
        }
        w.notified = true;
        LockSupport.unpark(w);
    }

    boolean tryStartSearching() {
        int s = searchers.get();
        if (2 * s >= workers.length) return false;
        searchers.incrementAndGet();
        return true;
    }

    /** True if this was the last searcher. */
    boolean stopSearching() { return searchers.decrementAndGet() == 0; }

    void addIdle(Worker w) {
        synchronized (idle) {
            idle.addLast(w);
            idleCount = idle.size();
        }
    }

    /** False if a notifier already took w off the list (and is about to wake it). */
    boolean removeIdle(Worker w) {
        synchronized (idle) {
            boolean removed = idle.remove(w);
            idleCount = idle.size();
            return removed;
        }
    }

    boolean hasWork() {
        if (!injector.isEmpty()) return true;
        for (Worker w : workers) if (!w.local.isEmpty()) return true;
        return false;
    }

    public void shutdown() {
        shutdown = true;
        for (Worker w : workers) LockSupport.unpark(w);
    }
}

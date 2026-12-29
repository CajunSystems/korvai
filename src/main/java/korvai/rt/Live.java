package korvai.rt;

import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * Runs tasks on a thread per processor, which steal work from each other. Grew out of experiments/spindle, where the README
 * says more: a slot for the task woken last, a queue per worker, one queue for all, and Tokio's rules for waking idle workers,
 * by which at most half of them search at once and nobody is woken while somebody searches.
 */
public final class Live extends Scheduler {
    /** Changes only if there are more, see {@link #blocks}. */
    volatile LiveWorker[] workers;
    private final int threads;
    private int blocked;
    final ConcurrentLinkedQueue<Task> injector = new ConcurrentLinkedQueue<>();
    private final AtomicInteger searchers = new AtomicInteger();
    private final ArrayDeque<LiveWorker> idle = new ArrayDeque<>();
    private volatile int idleCount;
    private final SecureRandom random = new SecureRandom();
    final Monitor monitor = new Monitor(this);
    volatile boolean shutdown;
    /** Those that have not ended. Also the lock for {@link #shutdown}, so that none of them is missed. */
    private final HashSet<Started> programs = new HashSet<>();

    public Live(int threads, Host host) {
        super(host);
        this.threads = threads;
        LiveWorker[] workers = new LiveWorker[threads];
        for (int i = 0; i < threads; i++) workers[i] = new LiveWorker(this, i);
        this.workers = workers;
        for (LiveWorker w : workers) w.thread.start();
        monitor.thread.start();
    }

    /**
     * Runs {@code body} as the main actor and waits for it and all that it has started. Not for a thread of a runtime. If this is
     * shut down before that, it throws an {@link IllegalStateException}.
     */
    public Object run(Body body) {
        CompletableFuture<Object> program = start(body);
        boolean interrupted = false;
        try {
            for (;;) try {
                return program.get();
            } catch (InterruptedException e) {
                interrupted = true;
                program.cancel(true);
            }
        } catch (ExecutionException e) {
            throw Ctx.sneaky(e.getCause());
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /**
     * For code of Java that calls the program: starts {@code body} as {@link #run} does, without waiting for it. To cancel what this gives is
     * to cancel the program, and it is done only once that has ended.
     */
    public CompletableFuture<Object> start(Body body) {
        if (LiveWorker.isCurrent()) throw new IllegalStateException("this would block a worker of the runtime");
        Started program = new Started(this);
        synchronized (programs) {
            if (shutdown) throw new IllegalStateException("the runtime has been shut down");
            programs.add(program);
        }
        program.start(body);
        return program;
    }

    void ended(Started program) {
        synchronized (programs) {
            programs.remove(program);
        }
    }

    @Override long random(long bound) { return random.nextLong(bound); }

    @Override void inject(Task t) {
        injector.add(t);
        notifyParked();
    }

    /** A worker is about to block its thread. There are as many others as ever, if need be with a new one, which then stays. */
    synchronized void blocks() {
        LiveWorker[] all = workers;
        if (all.length - ++blocked < threads) {
            LiveWorker w = new LiveWorker(this, all.length);
            LiveWorker[] more = Arrays.copyOf(all, all.length + 1);
            more[all.length] = w;
            workers = more;
            w.thread.start();
        }
        notifyParked();
    }

    synchronized void goesOn() { blocked--; }

    /** Wakes an idle worker if there is new work and nobody searches for it already. */
    void notifyParked() {
        if (searchers.get() != 0 || idleCount == 0) return;
        LiveWorker w;
        synchronized (idle) {
            if (searchers.get() != 0) return;
            w = idle.pollLast();
            if (w == null) return;
            idleCount = idle.size();
            searchers.incrementAndGet();   // it starts out searching
        }
        w.notified = true;
        LockSupport.unpark(w.thread);
        monitor.workerWoken();
    }

    boolean tryStartSearching() {
        if (2 * searchers.get() >= workers.length) return false;
        searchers.incrementAndGet();
        return true;
    }

    /** True if this was the last one. */
    boolean stopSearching() { return searchers.decrementAndGet() == 0; }

    void addIdle(LiveWorker w) {
        synchronized (idle) {
            idle.addLast(w);
            idleCount = idle.size();
        }
    }

    /** False if somebody has already taken it off the list, and is about to wake it. */
    boolean removeIdle(LiveWorker w) {
        synchronized (idle) {
            if (!idle.remove(w)) return false;
            idleCount = idle.size();
        }
        monitor.workerWoken();
        return true;
    }

    boolean allIdle() { return idleCount == workers.length; }

    boolean hasWork() {
        if (!injector.isEmpty()) return true;
        for (LiveWorker w : workers) if (!w.local.isEmpty()) return true;
        return false;
    }

    /** Stops the threads. What still runs is dropped where it is, and whoever waits for it is told. */
    public void shutdown() {
        List<Started> left;
        synchronized (programs) {
            shutdown = true;
            left = List.copyOf(programs);
        }
        for (Started p : left) p.completeExceptionally(new IllegalStateException("the runtime was shut down before the program had ended"));
        for (LiveWorker w : workers) LockSupport.unpark(w.thread);
        LockSupport.unpark(monitor.thread);
    }
}

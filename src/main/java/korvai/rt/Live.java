package korvai.rt;

import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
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
    /** How many more threads than usual there may be for long computations, for each usual one. */
    private static final int MOST_FOR_EACH = 8;

    /** Changes only if there are more, see {@link #blocks}. */
    volatile LiveWorker[] workers;
    private final int threads;
    private volatile int blocked;
    /** A worker without anything else to do is in {@link Worker#tryCall such a call}. */
    private volatile boolean calling;
    final ConcurrentLinkedQueue<Task> injector = new ConcurrentLinkedQueue<>();
    private final AtomicInteger searchers = new AtomicInteger();
    private final ArrayDeque<LiveWorker> idle = new ArrayDeque<>();
    private volatile int idleCount;
    /** Of all that runs here and on no node. */
    private final Meter meter;
    /** Ends what {@link Flight} does. */
    private volatile Runnable deaf;
    private final SecureRandom random = new SecureRandom();
    final Monitor monitor = new Monitor(this);
    volatile boolean shutdown;
    /** Null until something needs it. */
    volatile Driver driver;
    /** Those that are not over. */
    final Set<Job> jobs = ConcurrentHashMap.newKeySet();
    final Set<HttpServer> servers = ConcurrentHashMap.newKeySet();
    final StopSignal stop = new StopSignal();
    /** What runs is cancelled, and so is what starts now. */
    private volatile boolean isEnding;
    /** Those that have not ended. Also the lock for {@link #shutdown}, so that none of them is missed. */
    private final HashSet<Started> programs = new HashSet<>();

    public Live(int threads, Host host) {
        super(host);
        this.threads = threads;
        meter = new Meter(host, System.nanoTime());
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
    public Object run(Body body) { return run(body, null); }

    /** The same on a node of a cluster, which may be null. */
    public Object run(Body body, ClusterNode node) {
        CompletableFuture<Object> program = start(body, node, true);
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

    /** Whether this thread is one of a runtime, which can call Java but must not wait for a program. */
    public static boolean isWorker() { return LiveWorker.isCurrent(); }

    /**
     * For code of Java that calls the program: starts {@code body} as {@link #run} does, without waiting for it. To cancel what this gives is
     * to cancel the program, and it is done only once that has ended.
     */
    public CompletableFuture<Object> start(Body body) { return start(body, null, false); }

    private CompletableFuture<Object> start(Body body, ClusterNode node, boolean isWaitedFor) {
        if (LiveWorker.isCurrent()) throw new IllegalStateException("this would block a worker of the runtime");
        Started program = new Started(this, node, node != null ? node.meter : meter, isWaitedFor);
        synchronized (programs) {
            if (shutdown) throw new IllegalStateException("the runtime has been shut down");
            programs.add(program);
        }
        program.start(body);
        if (isEnding) program.cancel(true);
        return program;
    }

    /**
     * For a process that is asked to end, from a thread that it waits for. Whoever waits to hear of that goes on, servers answer what they
     * were asked, and the program can end by itself. If it does not, or nobody waits, it is cancelled. Gives whether it has ended.
     */
    public boolean end() {
        long limit = stop.ask(null) ? StopSignal.LAST_WORK : 0;
        for (HttpServer s : servers) {
            s.stop();
            limit = Math.max(limit, Math.max(StopSignal.LAST_WORK, s.limits.stopping() + LAST_WORDS));
        }
        hasEnded(limit);
        List<Started> rest;
        synchronized (programs) {
            isEnding = true;
            rest = List.copyOf(programs);
        }
        for (Started p : rest) p.cancel(true);
        return hasEnded(StopSignal.CLEANUP);
    }

    /** From a thread that has time for that, and is not needed for the start of the program. */
    void record() {
        Runnable end = Flight.listen(this::tell);
        deaf = end;
        if (shutdown) end.run();
    }

    /** For {@link Flight}. */
    private void tell() {
        HashSet<Meter> all = new HashSet<>();
        synchronized (programs) { for (Started p : programs) all.add(p.meter); }
        for (Meter m : all) {
            m.each(System.nanoTime(), (name, isGauge, value) -> Flight.metric(name, value));
            for (Meter.Waiting w : m.look().fullest()) Flight.mailbox(w.actor(), w.messages());
        }
    }

    /** Waits for that, but not for longer than {@code limit}. */
    private boolean hasEnded(long limit) {
        long deadline = System.nanoTime() + limit, left;
        synchronized (programs) {
            while (!shutdown && !programs.isEmpty()) {
                if ((left = deadline - System.nanoTime()) <= 0) return false;
                try {
                    programs.wait(Math.max(1, left / 1_000_000));
                } catch (InterruptedException e) {
                    return false;
                }
            }
        }
        return true;
    }

    private static final long LAST_WORDS = 2_000_000_000L;

    void ended(Started program) {
        synchronized (programs) {
            programs.remove(program);
            programs.notifyAll();
        }
    }

    @Override long random(long bound) { return random.nextLong(bound); }

    @Override void inject(Task t) {
        injector.add(t);
        notifyParked();
    }

    /**
     * A worker is about to block its thread. There are as many others as ever, if need be with a new one. That one stays for the next
     * such call, but no more than {@link #threads} are ever busy for long, see {@link #isFull} and {@link #leave}.
     */
    synchronized void blocks(LiveWorker w) {
        w.isInCall = true;
        count(w);
        replace();
        notifyParked();
    }

    synchronized void goesOn(LiveWorker w) {
        w.isInCall = false;
        if (!w.isBlocked) return;
        w.isBlocked = false;
        blocked--;
    }

    private void count(LiveWorker w) {
        if (w.isBlocked) return;   // it has computed for long before
        w.isBlocked = true;
        blocked++;
    }

    /**
     * The same for one that computes for long, as others would have to wait for its end. It does not know of this, so the system has
     * to share the processors among more threads than there are. Not without end, as each may also need memory: what comes then waits.
     */
    synchronized void computes(LiveWorker w, long polls) {
        if (w.isBlocked || w.polls() != polls || blocked >= MOST_FOR_EACH * threads || !hasWork()) return;
        count(w);
        replace();
        notifyParked();
    }

    /** It was counted just as its task ended, and may not have seen that. */
    synchronized void computesNoMore(LiveWorker w) {
        if (w.isBlocked && !w.isInCall) goesOn(w);
    }

    private void replace() {
        LiveWorker[] all = workers;
        if (all.length - blocked >= threads) return;
        LiveWorker w = new LiveWorker(this, all.length);
        LiveWorker[] more = Arrays.copyOf(all, all.length + 1);
        more[all.length] = w;
        workers = more;
        w.thread.start();
    }

    /** The same for a worker that has nothing in its queue, unless another one is blocked already: every call would need one more. */
    boolean tryCall(LiveWorker w) {
        synchronized (this) {
            if (blocked != 0) return false;
            w.isInCall = true;
            count(w);
            replace();
            calling = true;
        }
        // Whoever added it may have seen this one busy, and woken nobody.
        if (hasWork()) notifyParked();
        return true;
    }

    void called(LiveWorker w) {
        synchronized (this) {
            goesOn(w);
            calling = false;
        }
        monitor.workerWoken();
    }

    /** For something that has a socket. */
    synchronized Driver driver() {
        if (driver == null) driver = new Driver();
        return driver;
    }

    /** How many are neither idle nor blocked. */
    int busy() { return workers.length - blocked - idleCount; }

    /**
     * As many are busy as there should be, so nobody is woken for new work: they find it, at the latest when they look at every queue
     * before they park or block.
     */
    private boolean isFull() { return busy() >= threads; }

    /** One that was blocked goes on, and the one that took its place does so too. Or one has woken by itself, for a timer or a socket. */
    boolean areTooMany() { return workers.length > threads && busy() > threads; }

    /** Makes {@code w} idle if there are too many. If several ask at once, only as many as have to go do so. */
    boolean leave(LiveWorker w) {
        synchronized (idle) {
            if (!areTooMany()) return false;
            idle.addLast(w);
            idleCount = idle.size();
            return true;
        }
    }

    /** Wakes an idle worker if there is new work and nobody searches for it already. */
    void notifyParked() {
        if (searchers.get() != 0 || idleCount == 0 || isFull()) return;
        LiveWorker w;
        synchronized (idle) {
            if (searchers.get() != 0 || isFull()) return;
            w = idle.pollLast();
            if (w == null) return;
            // Whoever waits for sockets can stay there, if there is another.
            if (w.driving && !idle.isEmpty()) {
                LiveWorker other = idle.pollLast();
                idle.addLast(w);
                w = other;
            }
            idleCount = idle.size();
            searchers.incrementAndGet();   // it starts out searching
        }
        w.notified = true;
        w.unpark();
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

    /** For one that has just seen work. False if others are there for that, or if somebody is about to wake it. */
    boolean goesOnFor(LiveWorker w) {
        synchronized (idle) {
            return !isFull() && removeIdle(w);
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

    /** Nobody needs {@link Monitor}, also not the worker that only waits for a call. */
    boolean allIdle() { return idleCount + (calling ? 1 : 0) == workers.length; }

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
        Runnable end = deaf;
        if (end != null) end.run();
        Driver d = driver;
        if (d != null) d.close();
    }
}

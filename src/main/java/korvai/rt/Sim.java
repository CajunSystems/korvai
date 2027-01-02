package korvai.rt;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;
import java.util.random.RandomGenerator;
import java.util.random.RandomGeneratorFactory;
import java.util.stream.Collectors;
import korvai.Decisions;
import korvai.Exit;
import korvai.Exploration;
import korvai.Killed;
import korvai.Op;
import korvai.Pos;

/**
 * Runs tasks one at a time, so that a run depends on nothing but the program, the seed and the {@link Decisions}. Before each
 * effect operation, and whenever a fiber waits, it chooses who goes on. Time is virtual: it moves only when everybody waits, and
 * then straight to the next timer.
 *
 * <p>All of it is on the heap between two tasks, so {@link Regions#deterministic} can run it as part of a fiber of {@link Live}.
 * The handlers around the run belong to that world. While one of them has to do something for a task, nothing goes on in here,
 * so how long that takes changes nothing.
 */
public final class Sim extends Scheduler {
    private final RandomGenerator schedule;
    /** What the program's own {@code Random} draws from. Separate, so that changing the schedule does not change it. */
    private final RandomGenerator random;
    private final Decisions decisions;
    private final SimWorker worker = new SimWorker();

    /** In the order in which they have started. */
    private final LinkedHashSet<Fiber> fibers = new LinkedHashSet<>();
    private final HashMap<Fiber, String> names = new HashMap<>();
    private int count, forks;
    /**
     * Those that have been woken: who can go on, which stays so until it runs, and who could not when last asked. To wake one of those
     * again does nothing, so each step asks them all. They are few: most are woken only when they can go on.
     */
    private final Ready ready = new Ready();
    private final LinkedHashSet<Fiber> woken = new LinkedHashSet<>();
    /** The nodes that stand still, each with those of its fibers that were to go on. */
    private final HashMap<ClusterNode, LinkedHashSet<Fiber>> frozen = new HashMap<>();

    private record Due(long at, long order) implements Comparable<Due> {
        @Override public int compareTo(Due o) { return at != o.at ? Long.compare(at, o.at) : Long.compare(order, o.order); }
    }
    private final TreeMap<Due, Timer> timers = new TreeMap<>();
    private final HashMap<Timer, Due> armed = new HashMap<>();
    private long now, timerCount;

    /** Woken by others than the tasks in here. Only this may be touched while the run stands still, or by other threads. */
    private final ConcurrentLinkedQueue<Task> arrivals = new ConcurrentLinkedQueue<>();
    /** Those that wait for a handler around the run. */
    private final ArrayDeque<Fiber> outside = new ArrayDeque<>();
    /** The fiber that this is part of, or null. */
    volatile Fiber driver;
    /** What the tasks have done, if somebody wants to know. */
    private ArrayList<Exploration.Event> events;

    private Root root;
    /** If this run is one. */
    Nodes.Simulated cluster;
    private boolean over;
    private final long maxSteps;
    private long steps;
    /** Who goes next, if the last one has chosen already. */
    private Fiber chosen;
    /** Why the run cannot go on. */
    private Exit broken;

    /** After {@code maxSteps} operations the run has most likely no end, and fails. */
    public Sim(Host host, long seed, long maxSteps, Decisions decisions) {
        super(host);
        this.maxSteps = maxSteps;
        this.decisions = decisions;
        schedule = RandomGeneratorFactory.of("L64X128MixRandom").create(seed);
        random = RandomGeneratorFactory.of("L64X128MixRandom").create(~seed);
    }

    /** Runs {@code body} as the main actor, once, on a thread of its own. Whatever still runs when that has ended is dropped. */
    public Object run(Body body) {
        Throwable[] failed = new Throwable[1];
        Thread t = new Thread(null, () -> {
            try {
                start(null, null, body);
                while (!drive(Integer.MAX_VALUE, null)) { }
            } catch (Throwable e) {
                failed[0] = e;
            }
        }, "korvai-sim", LiveWorker.STACK);
        t.setDaemon(true);
        t.start();
        boolean interrupted = false;
        for (;;) {
            try {
                t.join();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        if (failed[0] != null) throw Ctx.sneaky(failed[0]);
        if (root.exit() != null) throw root.exit();
        return root.value();
    }

    Root root() { return root; }

    /** From now on {@link #events} says what happens. */
    void trace() { events = new ArrayList<>(); }
    List<Exploration.Event> events() { return events; }

    /** {@code handlers} are those around the run. */
    void start(Node handlers, Turn turn, Body body) {
        Meter meter = new Meter(host, now);
        root = new Root(this, null, meter) {
            @Override void over(Worker w) { over = true; }
        };
        meter.begins(root);
        root.turn = turn;
        root.start(worker, null, handlers, body);
    }

    /**
     * Runs up to that many tasks. False if it is not over yet, either because of that or because it is {@link #isStuck stuck}.
     * {@code around} is the region that this is part of, or null.
     */
    boolean drive(int tasks, Region around) {
        while (!over) {
            if (isStuck() || tasks-- == 0) return false;
            // Only between two tasks, as nothing outside may change anything while one runs. After an answer has come, as a handler
            // that has ended cancels this first: a task that is told so must not end before the others are cancelled too.
            if (around != null && around.cancelled && !root.region().cancelled) root.region().cancel(worker);
            if (!outside.isEmpty()) chosen = outside.poll();
            step();
        }
        return true;
    }

    /** Whether a handler around the run has to do something first. */
    boolean isStuck() {
        Fiber f = outside.peek();
        // It is woken after the answer, but also if it is cancelled, and then it goes on waiting.
        return f != null && !(f.cx.wait.ready() && f.isScheduled());
    }

    /** A fiber in here has an answer from outside. That does not wake it if it has been cancelled before. */
    void answered(Worker from) {
        Fiber d = driver;
        if (d != null && (from == null || from.rt != this)) d.wake(from);
    }

    private void step() {
        Fiber f = chosen != null ? chosen : choose(null);
        chosen = null;
        unschedule(f);
        f.run(worker);
        if (f.isDone()) {
            fibers.remove(f);
            names.remove(f);
        }
        if (broken != null) throw broken;
    }

    /** {@code f}, which runs now, is about to wait for a handler around the run. */
    void leaves(Fiber f) { outside.add(f); }

    /** Somebody who can go on, among them the one that is {@code running}, if any. */
    private Fiber choose(Fiber running) {
        for (;;) {
            for (Task t; (t = arrivals.poll()) != null; ) if (t.isScheduled()) worker.schedule(t);
            woken.removeIf(f -> {
                if (outside.contains(f) || !f.canGoOn()) return false;
                ready.add(f);
                return true;
            });
            int first = running == null ? 0 : 1, all = first + ready.size();
            if (all > 0) {
                int i = decisions.choose(all, schedule);
                if (i < first) return running;
                Fiber f = ready.get(i - first);
                assert f.canGoOn() : names.get(f) + " could go on before";
                return f;
            }
            assert allWoken();
            if (timers.isEmpty()) {
                Exit deadlock = Exits.panic("deadlock: everything is waiting (" + String.join(", ", waiting()) + ")");
                if (root.isRunning()) throw broken = deadlock;   // see await
                root.doom = deadlock;
                root.wake(worker);
                continue;
            }
            now = Math.max(now, timers.firstKey().at);
            while (!timers.isEmpty() && timers.firstKey().at <= now) {
                Timer t = timers.pollFirstEntry().getValue();
                armed.remove(t);
                t.fire(worker);
            }
        }
    }

    private void unschedule(Fiber f) {
        ready.remove(f);
        woken.remove(f);
    }

    /** Only for an assertion, as it asks everybody. */
    private boolean allWoken() {
        for (Fiber f : fibers) assert f.isRunning() || isFrozen(f) || outside.contains(f) || !f.canGoOn() : names.get(f) + " was not woken";
        return true;
    }

    private List<String> waiting() { return fibers.stream().map(names::get).distinct().collect(Collectors.toList()); }

    @Override void started(Fiber f) {
        if (count == ready.room()) {
            ready.renumber(fibers);
            count = fibers.size();
        }
        f.order = count++;
        fibers.add(f);
        ClusterNode n = nodeOf(f);
        names.put(f, (n == null ? "" : n.name() + "/") + (f instanceof Forked ? "fiber " + ++forks : f.name()));
    }

    // ---- For simulated clusters ----

    private static ClusterNode nodeOf(Fiber f) { return f instanceof Actor a ? a.node : f.cx.env.actor().node; }

    /** Nothing on {@code n} runs until it is {@link #thaw thawed}. Its timers are due when they are, which it finds out then. */
    void freeze(ClusterNode n) {
        LinkedHashSet<Fiber> held = new LinkedHashSet<>();
        for (Fiber f : fibers) {
            if (nodeOf(f) != n || !woken.contains(f) && !ready.contains(f)) continue;
            unschedule(f);
            held.add(f);
        }
        frozen.put(n, held);
    }

    void thaw(ClusterNode n) {
        LinkedHashSet<Fiber> held = frozen.remove(n);
        if (held != null) woken.addAll(held);
    }

    private boolean isFrozen(Fiber f) { return !frozen.isEmpty() && frozen.containsKey(nodeOf(f)); }

    /** What runs on {@code n} stays where it is for good, without running its {@code finally} blocks. */
    void drop(ClusterNode n) {
        frozen.remove(n);
        for (Fiber f : List.copyOf(fibers)) {
            if (nodeOf(f) != n) continue;
            f.dropped = true;
            fibers.remove(f);
            unschedule(f);
            outside.remove(f);
            names.remove(f);
            if (chosen == f) chosen = null;
            // Or what is around the run would know it for as long as that lasts.
            if (f instanceof Root r) r.region().close();
        }
        armed.entrySet().removeIf(e -> e.getKey().fiber != null && e.getKey().fiber.dropped && timers.remove(e.getValue()) != null);
    }

    long now() { return now; }

    /** One of so many options. */
    int choose(int options) { return decisions.choose(options, schedule); }

    /** Does {@code what} after that time, unless that is {@link #forget forgotten}. */
    Timer after(long nanos, Consumer<Worker> what) {
        Timer t = new Timer.Alarm(null) {
            @Override void fired(Worker from) { what.accept(from); }
        };
        worker.arm(t, nanos);
        return t;
    }

    /** It is not wanted any more. */
    void forget(Timer t) { worker.disarm(t); }

    @Override long random(long bound) { return random.nextLong(bound); }

    @Override void inject(Task t) {
        arrivals.add(t);
        Fiber d = driver;
        if (d != null) d.wake(null);
    }

    private final class SimWorker extends Worker {
        SimWorker() { super(Sim.this); }

        @Override void schedule(Task t) {
            Fiber f = (Fiber) t;
            if (f.dropped) return;
            LinkedHashSet<Fiber> held = frozen.isEmpty() ? null : frozen.get(nodeOf(f));
            (held != null ? held : woken).add(f);
        }
        @Override void yielded(Task t) { schedule(t); }

        /** Runs the others here, on top of the fiber that waits. */
        @Override void await(Fiber f, Wait w) {
            while (isFrozen(f) || !f.canStopWaiting(w)) {
                step();
                // Then it only has to leave the stack.
                if (over || f.dropped) throw new Killed();
            }
            chosen = null;
        }

        @Override int budget() { return 0; }

        @Override boolean letOthers(Ctx cx, Object what, Pos pos) {
            if (++steps > maxSteps) {
                // Only the whole run can fail with this: a supervisor would go on, or the test would never look at the actor.
                broken = Exits.panic("still running after " + maxSteps + " steps; Runtime.deterministic(seed, maxSteps = ...) allows more");
                return true;
            }
            Fiber f = choose(cx.fiber);
            if (f == cx.fiber) {
                performs(cx, what, pos);
                return false;
            }
            chosen = f;
            return true;
        }

        /** So that the schedule stays the same. */
        @Override void pausesAnyway(Ctx cx, Object what) {
            chosen = cx.fiber;
            if (events != null && what != null) events.removeLast();   // it comes again when the task goes on
        }

        @Override void performs(Ctx cx, Object what, Pos pos) {
            if (events != null && what != null) events.add(new Exploration.Event(names.getOrDefault(cx.fiber, "?"), what instanceof Op op ? op.getName() : (String) what, pos));
        }

        @Override long now() { return now; }
        @Override long date() { return now; }

        @Override void arm(Timer t, long nanos) {
            Due d = new Due(now + nanos, timerCount++);
            timers.put(d, t);
            armed.put(t, d);
        }

        @Override void disarm(Timer t) {
            Due d = armed.remove(t);
            if (d != null) timers.remove(d);
        }

        @Override void disarmRemotely(Timer t) { throw new AssertionError("there is only one worker"); }
    }
}

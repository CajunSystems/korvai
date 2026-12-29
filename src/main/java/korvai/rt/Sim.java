package korvai.rt;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.random.RandomGenerator;
import java.util.random.RandomGeneratorFactory;
import java.util.stream.Collectors;
import korvai.Decisions;
import korvai.Exit;

/**
 * Runs tasks one at a time, so that a run depends on nothing but the program, the seed and the {@link Decisions}. Before each
 * effect operation, and whenever a fiber waits, it chooses who goes on. Time is virtual: it moves only when everybody waits, and
 * then straight to the next timer.
 */
public final class Sim extends Scheduler {
    private static final int MAX_STEPS = 1_000_000;

    private final RandomGenerator random;
    private final Decisions decisions;
    private final SimWorker worker = new SimWorker();

    /** In the order in which they have started. */
    private final LinkedHashSet<Fiber> fibers = new LinkedHashSet<>();
    private final HashMap<Fiber, String> names = new HashMap<>();
    private int count, forks;
    /** Those that have been woken, by their {@link Fiber#order}. */
    private final TreeSet<Fiber> scheduled = new TreeSet<>((a, b) -> Integer.compare(a.order, b.order));

    private record Due(long at, long order) implements Comparable<Due> {
        @Override public int compareTo(Due o) { return at != o.at ? Long.compare(at, o.at) : Long.compare(order, o.order); }
    }
    private final TreeMap<Due, Timer> timers = new TreeMap<>();
    private final HashMap<Timer, Due> armed = new HashMap<>();
    private long now, timerCount;

    private Root root;
    private boolean over;
    private int steps;
    /** Who goes next, if the last one has chosen already. */
    private Fiber chosen;
    /** Why the run cannot go on. */
    private Exit broken;

    public Sim(Host host, long seed, Decisions decisions) {
        super(host);
        this.decisions = decisions;
        random = RandomGeneratorFactory.of("L64X128MixRandom").create(seed);
    }

    /** Runs {@code body} as the main actor, once. Whatever still runs when that has ended is dropped. */
    public Object run(Body body) {
        Throwable[] failed = new Throwable[1];
        Thread t = new Thread(null, () -> {
            try {
                loop(body);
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

    private void loop(Body body) {
        root = new Root(this) {
            @Override void over(Worker w) { over = true; }
        };
        root.start(null, null, null, body);
        while (!over) {
            Fiber f = chosen != null ? chosen : choose(null);
            chosen = null;
            scheduled.remove(f);
            f.run(worker);
            if (f.isDone()) {
                fibers.remove(f);
                names.remove(f);
            }
            if (broken != null) throw broken;
        }
    }

    /** Somebody who can go on, among them the one that is {@code running}, if any. */
    private Fiber choose(Fiber running) {
        for (;;) {
            ArrayList<Fiber> ready = new ArrayList<>();
            if (running != null) ready.add(running);
            for (Fiber f : scheduled) if (f.canGoOn()) ready.add(f);
            if (!ready.isEmpty()) return ready.get(decisions.choose(ready.size(), random));
            for (Fiber f : fibers) assert !f.canGoOn() : names.get(f) + " was not woken";
            if (timers.isEmpty()) {
                root.doom = Exits.panic("deadlock: everything is waiting (" + String.join(", ", waiting()) + ")");
                root.wake(null);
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

    private List<String> waiting() { return fibers.stream().map(names::get).distinct().collect(Collectors.toList()); }

    @Override void started(Fiber f) {
        f.order = count++;
        fibers.add(f);
        names.put(f, f instanceof Forked ? "fiber " + ++forks : f.name());
    }

    @Override long random(long bound) { return random.nextLong(bound); }

    @Override void inject(Task t) { scheduled.add((Fiber) t); }

    private final class SimWorker extends Worker {
        SimWorker() { super(Sim.this); }

        @Override void schedule(Task t) { inject(t); }
        @Override void yielded(Task t) { inject(t); }
        @Override int budget() { return 0; }

        @Override boolean letOthers(Ctx cx) {
            if (++steps > MAX_STEPS) {
                // Only the whole run can fail with this: a supervisor would go on, or the test would never look at the actor.
                broken = Exits.panic("still running after " + MAX_STEPS + " steps");
                return true;
            }
            Fiber f = choose(cx.fiber);
            if (f == cx.fiber) return false;
            chosen = f;
            return true;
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

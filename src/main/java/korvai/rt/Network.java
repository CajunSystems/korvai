package korvai.rt;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import korvai.Exploration;
import korvai.NodeId;

/**
 * Connects the nodes of a simulated cluster. Delays come from the decisions of the run, and links break and nodes crash only when the
 * program says so, or in a storm, which decides about that too. Nothing happening is always decision 0, so the simplest failure has
 * the fewest faults.
 */
final class Network implements Transport {
    private static final long MILLI = 1_000_000, SECOND = 1_000 * MILLI;
    private static final long[] DELAYS = {1, 3, 10, 40};
    /** How long a node goes unheard before the others give it up, in milliseconds. */
    private static final long[] SUSPECT_AFTER = {5_000, 5_500, 6_000};
    /** The same in a storm, where the connection can also end for both at once, as it does if only the program of a node has ended. */
    private static final long[] NOTICED_AFTER = {5_000, 5_500, 6_000, 0};
    /** By how much a clock is ahead in a storm, in seconds. */
    private static final long[] AHEAD = {0, 2, -2, 60, -60};
    /** How long a node that goes on runs before it reads what has come, in milliseconds. */
    private static final long[] READ_AFTER = {0, 1, 20, 100};
    private static final long FURTHEST = 100L * 365 * 24 * 3600 * SECOND;
    /** For how long a node freezes in a storm, in milliseconds: too short for the others to notice, and not. */
    private static final long[] FREEZES = {2_000, 8_000, 15_000};
    /** How long a storm pauses between two faults, in milliseconds. */
    private static final long[] PAUSES = {3_000, 500, 8_000};

    /** Between two names, whoever has them now. */
    private static final class Link {
        /** Nothing gets through, until somebody heals it. */
        boolean cut;
        /** Both nodes run and know that they are connected. */
        boolean up;
        /** Counts connections, so that messages of an old one can be told apart. */
        int connection;
        final HashMap<NodeId, Long> busyUntil = new HashMap<>();
        /** When each of the two gives up the other. */
        final ArrayList<Timer> suspicions = new ArrayList<>();
    }

    private final Sim sim;
    /** Of each name the one that was started last. */
    private final List<ClusterNode> nodes = new ArrayList<>();
    private final HashMap<Set<String>, Link> links = new HashMap<>();
    private final HashSet<ClusterNode> crashed = new HashSet<>();

    /** A node stands still, or has gone on and has not yet read what has come. */
    private static final class Freeze {
        long until;
        boolean isOver;
        /** Counts how often it has begun, as it can do so again before all is read. */
        int round;
        /** What has come to it meanwhile, in that order: messages, and that connections are gone. */
        final ArrayDeque<Consumer<Worker>> unread = new ArrayDeque<>();
        /** Who on it has frozen it, and goes on after that. */
        final ArrayList<Fiber> callers = new ArrayList<>();
    }
    private final HashMap<ClusterNode, Freeze> frozen = new HashMap<>();
    /** A node is asked to end and has not done so yet. */
    private static final class Stopping {
        /** For when the time is up that it has for what it does now. */
        Timer limit;
        /** Another one of that name is to start after that. */
        boolean again;
    }
    private final HashMap<ClusterNode, Stopping> stopping = new HashMap<>();
    private long starts;
    /** What runs on the nodes. */
    private final Nodes.Simulated cluster;
    /** When the storm ends. */
    private final long until;
    private boolean isStormy;
    private final List<Exploration.Fault> faults = new ArrayList<>();

    /** Nothing runs on the nodes before {@link #start}. */
    Network(Sim sim, List<String> names, long storm, Nodes.Simulated cluster) {
        this.sim = sim;
        this.cluster = cluster;
        until = sim.now() + storm;
        isStormy = storm > 0;
        for (String n : names) nodes.add(new ClusterNode(new NodeId(n, 0), this, sim.host, sim.now()));
    }

    void start(Worker by) {
        for (int i = 0; i < nodes.size(); i++) for (int j = 0; j < i; j++) {
            links.put(Set.of(nodes.get(i).name(), nodes.get(j).name()), new Link());
            connect(nodes.get(j), nodes.get(i), by);
        }
        if (isStormy) {
            for (ClusterNode n : nodes) shiftClock(n, AHEAD[sim.choose(AHEAD.length)] * SECOND);
            pause();
        }
        for (ClusterNode n : List.copyOf(nodes)) cluster.launch(n, by);
    }

    /** The one that is called so now, or null. */
    ClusterNode node(String name) {
        for (ClusterNode n : nodes) if (n.name().equals(name)) return n;
        return null;
    }

    /** Those that were started last, one for each name and in the order of the names. */
    List<ClusterNode> nodes() { return nodes; }

    @Override public long now() { return sim.now(); }
    @Override public ClusterNode.Waiters busy(NodeId to) { return null; }

    private Link between(ClusterNode a, ClusterNode b) { return a == b ? null : links.get(Set.of(a.name(), b.name())); }

    @Override public void send(ClusterNode from, NodeId id, byte[] message, Worker by) {
        ClusterNode to = node(id.getName());
        Link link = between(from, to);
        // While it is up, both are the ones that run now.
        if (!link.up) return;
        long at = Math.max(link.busyUntil.getOrDefault(id, 0L), sim.now() + DELAYS[sim.choose(DELAYS.length)] * MILLI);
        link.busyUntil.put(id, at);
        int connection = link.connection;
        sim.after(at - sim.now(), w -> {
            // What has come to the machine is there, even if the connection ends before anybody reads it.
            if (link.connection == connection && node(to.name()) == to && !crashed.contains(to)) reach(to, x -> to.receive(from.id, message, () -> true, x), w);
        });
    }

    // ---- Faults ----

    private void happened(String what) { if (sim.events() != null) faults.add(new Exploration.Fault(sim.now(), what)); }
    List<Exploration.Fault> faults() { return faults; }

    private String pair(ClusterNode a, ClusterNode b) { return nodes.indexOf(a) < nodes.indexOf(b) ? a.name() + "-" + b.name() : b.name() + "-" + a.name(); }

    void partition(ClusterNode a, ClusterNode b) {
        Link link = between(a, b);
        if (link == null || link.cut) return;
        happened(pair(a, b) + " breaks");
        link.cut = true;
        breaks(link, a, b);
    }

    private void breaks(Link link, ClusterNode a, ClusterNode b) {
        if (!link.up) return;
        link.up = false;
        link.connection++;
        suspect(link, a, b);
        suspect(link, b, a);
    }

    private void suspect(Link link, ClusterNode x, ClusterNode y) {
        long[] after = isStormy ? NOTICED_AFTER : SUSPECT_AFTER;
        link.suspicions.add(sim.after(after[sim.choose(after.length)] * MILLI, w -> reach(x, v -> loses(x, y, v), w)));
    }

    private void loses(ClusterNode x, ClusterNode y, Worker by) {
        // If it is up, that is a later connection, as there is none before both know that the old one is gone.
        if (between(x, y).up) return;
        x.peerLost(y.id, by);
        // Another one of that name may have been waiting for this.
        connect(node(x.name()), node(y.name()), by);
    }

    /** Does what {@code n} has to do itself: now, or once it reads what has come. */
    private void reach(ClusterNode n, Consumer<Worker> what, Worker by) {
        Freeze f = frozen.get(n);
        if (f != null) f.unread.add(what); else what.accept(by);
    }

    void heal(ClusterNode a, ClusterNode b, Worker by) {
        Link link = between(a, b);
        if (link == null || !link.cut) return;
        happened(pair(a, b) + " heals");
        link.cut = false;
        // They have noticed by now that the old connection is gone.
        reach(a, w -> loses(a, b, w), by);
        reach(b, w -> loses(b, a, w), by);
    }

    /** Connects them if that is possible: a node turns away another one for as long as it believes that an older one of that name runs. */
    private void connect(ClusterNode a, ClusterNode b, Worker by) {
        Link link = between(a, b);
        if (link.up || link.cut || crashed.contains(a) || crashed.contains(b) || frozen.containsKey(a) || frozen.containsKey(b) || a.knowsName(b.name()) || b.knowsName(a.name())) return;
        link.up = true;
        link.connection++;
        link.busyUntil.clear();
        link.suspicions.forEach(sim::forget);
        link.suspicions.clear();
        a.peerUp(b.id, by);
        b.peerUp(a.id, by);
    }

    /** Stops {@code n} without warning. What runs there never goes on, maybe the caller included. */
    void crash(ClusterNode n, Worker by) {
        if (crashed.contains(n)) return;
        happened(n.name() + " crashes");
        boolean again = startsAgain(n);
        drop(n);
        if (again) restart(n, by);
    }

    private void drop(ClusterNode n) {
        isOver(n);
        for (ClusterNode o : nodes) if (o != n) breaks(between(n, o), n, o);
        sim.drop(n);
    }

    private void isOver(ClusterNode n) {
        crashed.add(n);
        frozen.remove(n);
        Stopping s = stopping.remove(n);
        if (s != null && s.limit != null) sim.forget(s.limit);
    }

    /** Asks {@code n} to end, as a process is that gets the signal SIGTERM. {@link Live#end} does the same with a real one. */
    void stop(ClusterNode n, Worker by) {
        if (crashed.contains(n) || stopping.containsKey(n)) return;
        happened(n.name() + " is asked to end");
        Stopping s = new Stopping();
        stopping.put(n, s);
        reach(n, w -> {
            if (stopping.get(n) != s) return;
            boolean isHeard = n.stop.ask(w);
            if (isHeard && !cluster.hasReturned(n)) limit(n, s, StopSignal.LAST_WORK, v -> cancel(n, s, v)); else cancel(n, s, w);
        }, by);
    }

    private void cancel(ClusterNode n, Stopping s, Worker by) {
        cluster.cancel(n, by);
        limit(n, s, StopSignal.CLEANUP, w -> leave(n, w));
    }

    private void limit(ClusterNode n, Stopping s, long nanos, Consumer<Worker> what) {
        s.limit = sim.after(nanos, w -> reach(n, v -> { if (stopping.get(n) == s) what.accept(v); }, w));
    }

    /** All that ran on {@code n} has ended. That may not have been because of {@link #stop}. */
    void ended(ClusterNode n) {
        Stopping s = stopping.get(n);
        if (s != null) sim.after(0, w -> { if (stopping.get(n) == s) leave(n, w); });
    }

    /** The process is gone, whatever it still did. The others are told, once they have all that it has sent. */
    private void leave(ClusterNode n, Worker by) {
        happened(n.name() + " has ended");
        boolean again = startsAgain(n);
        isOver(n);
        for (ClusterNode o : nodes) if (o != n && between(n, o).up) {
            Link link = between(n, o);
            link.up = false;
            int connection = link.connection;
            long at = Math.max(link.busyUntil.getOrDefault(o.id, 0L), sim.now() + DELAYS[sim.choose(DELAYS.length)] * MILLI);
            sim.after(at - sim.now(), w -> {
                if (link.connection != connection) return;
                link.connection++;
                reach(o, v -> loses(o, n, v), w);
            });
        }
        sim.drop(n);
        if (again) restart(n, by);
        cluster.changed(by);
    }

    boolean isStopping(ClusterNode n) { return stopping.containsKey(n); }

    boolean startsAgain(ClusterNode n) {
        Stopping s = stopping.get(n);
        return s != null && s.again;
    }

    boolean isCrashed(ClusterNode n) { return crashed.contains(n); }

    /** Starts another node of that name and on the same machine, once the old one is gone if that is about to end. */
    void restart(ClusterNode old, Worker by) {
        Stopping s = stopping.get(old);
        if (s != null) {
            s.again = true;
            return;
        }
        happened(old.name() + " starts again");
        if (!crashed.contains(old)) drop(old);
        ClusterNode n = new ClusterNode(new NodeId(old.name(), ++starts), this, sim.host, sim.now());
        n.ahead = old.ahead;
        nodes.set(nodes.indexOf(old), n);
        crashed.remove(old);
        cluster.forget(old);
        for (ClusterNode o : nodes) if (o != n) connect(n, o, by);
        cluster.launch(n, by);
    }

    /**
     * Nothing on {@code n} runs for that long, and nobody is told. What others send arrives and waits. If it takes too long they give it up,
     * which it finds out only when it reads that, after all they have sent before.
     */
    void freeze(ClusterNode n, long nanos) {
        if (nanos <= 0 || crashed.contains(n)) return;
        happened(n.name() + " freezes for " + seconds(nanos));
        boolean isFrozen = isFrozen(n);
        Freeze f = frozen.computeIfAbsent(n, k -> new Freeze());
        f.until = Math.max(f.until, sim.now() + Math.min(nanos, FURTHEST));
        sim.after(f.until - sim.now(), w -> { if (frozen.get(n) == f && !f.isOver && sim.now() >= f.until) thaw(n, f, w); });
        if (isFrozen) return;
        f.isOver = false;
        int round = ++f.round;
        sim.freeze(n);
        for (ClusterNode o : nodes) if (o != n && between(n, o).up) {
            Link link = between(n, o);
            int connection = link.connection;
            sim.after(SUSPECT_AFTER[sim.choose(SUSPECT_AFTER.length)] * MILLI, w -> reach(o, v -> {
                if (frozen.get(n) != f || f.isOver || f.round != round || link.connection != connection) return;
                link.up = false;
                link.connection++;
                reach(n, x -> loses(n, o, x), v);
                loses(o, n, v);
            }, w));
        }
    }

    private void thaw(ClusterNode n, Freeze f, Worker by) {
        f.isOver = true;
        sim.thaw(n);
        for (Fiber c : f.callers) c.wake(by);
        f.callers.clear();
        // It may do something before it looks at what has come, and then it still believes what it did before.
        int round = f.round;
        long wait = READ_AFTER[sim.choose(READ_AFTER.length)] * MILLI;
        if (wait == 0) read(n, f, by); else sim.after(wait, w -> { if (frozen.get(n) == f && f.isOver && f.round == round) read(n, f, w); });
    }

    private void read(ClusterNode n, Freeze f, Worker by) {
        frozen.remove(n);
        for (Consumer<Worker> what : f.unread) {
            what.accept(by);
            // That its time was up may have been one of them.
            if (crashed.contains(n) || node(n.name()) != n) return;
        }
        for (ClusterNode o : nodes) if (o != n) connect(n, o, by);
    }

    boolean isFrozen(ClusterNode n) {
        Freeze f = frozen.get(n);
        return f != null && !f.isOver;
    }

    /** {@code f} runs on {@code n}, which is frozen, and is about to wait for the end of that. */
    void waits(ClusterNode n, Fiber f) { frozen.get(n).callers.add(f); }

    private static String seconds(long nanos) { return (nanos / (double) SECOND + "s").replace(".0s", "s"); }

    void shiftClock(ClusterNode n, long by) {
        if (by == 0) return;
        happened("the clock of " + n.name() + " is set " + seconds(Math.abs(by)) + " " + (by > 0 ? "ahead" : "back"));
        if (Math.abs(n.ahead / 2 + by / 2) > FURTHEST / 2) throw Exits.panic("no clock is that far off");
        n.ahead += by;
    }

    // ---- The storm ----

    /** Until it is over nobody is done, as a node that has crashed comes back. */
    boolean isStormy() { return isStormy; }

    private void pause() { sim.after(Math.min(PAUSES[sim.choose(PAUSES.length)] * MILLI, until - sim.now()), this::gust); }

    private void gust(Worker w) {
        // Then the nodes that are left end, and whoever has crashed stays away.
        if (cluster.isCancelled()) isStormy = false;
        else if (sim.now() >= until) {
            for (ClusterNode n : List.copyOf(nodes)) if (crashed.contains(n) || stopping.containsKey(n)) restart(n, w);
            for (ClusterNode a : nodes) for (ClusterNode b : nodes) heal(a, b, w);
            isStormy = false;
        } else {
            strike(w);
            pause();
        }
        cluster.changed(w);
    }

    private void strike(Worker w) {
        // Links more often than nodes.
        int what = sim.choose(5);
        if (what == 3) {
            ClusterNode n = any();
            if (crashed.contains(n)) restart(n, w); else crash(n, w);
        } else if (what == 4) {
            freeze(any(), Math.min(FREEZES[sim.choose(FREEZES.length)] * MILLI, until - sim.now()));
        } else if (what != 0) {
            ClusterNode a = any(), b = any();
            Link link = between(a, b);
            if (link != null && link.cut) heal(a, b, w); else partition(a, b);
        }
    }

    private ClusterNode any() { return nodes.get(sim.choose(nodes.size())); }
}

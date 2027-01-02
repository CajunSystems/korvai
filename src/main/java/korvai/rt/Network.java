package korvai.rt;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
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
    private static final long FURTHEST = 100L * 365 * 24 * 3600 * SECOND;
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
        for (String n : names) nodes.add(new ClusterNode(new NodeId(n, 0), this, sim.host));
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
        sim.after(at - sim.now(), w -> { if (link.connection == connection) to.receive(from.id, message, () -> true, w); });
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
        link.suspicions.add(sim.after(after[sim.choose(after.length)] * MILLI, w -> {
            x.peerLost(y.id, w);
            // Another one of that name may have been waiting for this.
            connect(node(x.name()), node(y.name()), w);
        }));
    }

    void heal(ClusterNode a, ClusterNode b, Worker by) {
        Link link = between(a, b);
        if (link == null || !link.cut) return;
        happened(pair(a, b) + " heals");
        link.cut = false;
        // They have noticed by now that the old connection is gone.
        a.peerLost(b.id, by);
        b.peerLost(a.id, by);
        connect(a, b, by);
    }

    /** Connects them if that is possible: a node turns away another one for as long as it believes that an older one of that name runs. */
    private void connect(ClusterNode a, ClusterNode b, Worker by) {
        Link link = between(a, b);
        if (link.up || link.cut || crashed.contains(a) || crashed.contains(b) || a.knowsName(b.name()) || b.knowsName(a.name())) return;
        link.up = true;
        link.connection++;
        link.busyUntil.clear();
        link.suspicions.forEach(sim::forget);
        link.suspicions.clear();
        a.peerUp(b.id, by);
        b.peerUp(a.id, by);
    }

    /** Stops {@code n} without warning. What runs there never goes on, maybe the caller included. */
    void crash(ClusterNode n) {
        if (crashed.contains(n)) return;
        happened(n.name() + " crashes");
        stop(n);
    }

    private void stop(ClusterNode n) {
        crashed.add(n);
        for (ClusterNode o : nodes) if (o != n) breaks(between(n, o), n, o);
        sim.drop(n);
    }

    boolean isCrashed(ClusterNode n) { return crashed.contains(n); }

    /** Starts another node of that name and on the same machine. */
    void restart(ClusterNode old, Worker by) {
        happened(old.name() + " starts again");
        if (!crashed.contains(old)) stop(old);
        ClusterNode n = new ClusterNode(new NodeId(old.name(), ++starts), this, sim.host);
        n.ahead = old.ahead;
        nodes.set(nodes.indexOf(old), n);
        crashed.remove(old);
        cluster.forget(old);
        for (ClusterNode o : nodes) if (o != n) connect(n, o, by);
        cluster.launch(n, by);
    }

    void shiftClock(ClusterNode n, long by) {
        if (by == 0) return;
        happened("the clock of " + n.name() + " is set " + (Math.abs(by) / (double) SECOND + "s ").replace(".0s", "s") + (by > 0 ? "ahead" : "back"));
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
            for (ClusterNode n : List.copyOf(nodes)) if (crashed.contains(n)) restart(n, w);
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
        int what = sim.choose(4);
        if (what == 3) {
            ClusterNode n = any();
            if (crashed.contains(n)) restart(n, w); else crash(n);
        } else if (what != 0) {
            ClusterNode a = any(), b = any();
            Link link = between(a, b);
            if (link != null && link.cut) heal(a, b, w); else partition(a, b);
        }
    }

    private ClusterNode any() { return nodes.get(sim.choose(nodes.size())); }
}

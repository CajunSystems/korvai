package korvai.rt;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import korvai.NodeId;

/** Connects the nodes of a simulated cluster. Delays come from the decisions of the run, and links break only when the program says so. */
final class Network implements Transport {
    private static final long MILLI = 1_000_000;
    private static final long[] DELAYS = {1, 3, 10, 40};
    /** How long a node goes unheard before the others give it up, in milliseconds. */
    private static final long SUSPECT_AFTER = 5_000;

    private static final class Link {
        boolean up = true;
        /** Counts connections, so that messages of an old one can be told apart. */
        int connection;
        final HashMap<NodeId, Long> busyUntil = new HashMap<>();
    }

    private final Sim sim;
    final List<ClusterNode> nodes = new ArrayList<>();
    private final LinkedHashMap<NodeId, ClusterNode> byId = new LinkedHashMap<>();
    private final HashMap<Set<ClusterNode>, Link> links = new HashMap<>();
    private final HashSet<ClusterNode> crashed = new HashSet<>();

    Network(Sim sim, List<String> names) {
        this.sim = sim;
        for (String n : names) {
            ClusterNode node = new ClusterNode(new NodeId(n, 0), this, sim.host);
            nodes.add(node);
            byId.put(node.id, node);
        }
        for (ClusterNode a : nodes) for (ClusterNode b : nodes) if (a != b) {
            links.computeIfAbsent(Set.of(a, b), k -> new Link());
            a.peerUp(b.id, null);
        }
    }

    /** Null if there is none. */
    ClusterNode node(String name) { return byId.get(new NodeId(name, 0)); }

    @Override public long now() { return sim.now(); }
    @Override public ClusterNode.Waiters busy(NodeId to) { return null; }

    @Override public void send(ClusterNode from, NodeId id, byte[] message, Worker by) {
        ClusterNode to = byId.get(id);
        Link link = links.get(Set.of(from, to));
        if (!link.up) return;
        long at = Math.max(link.busyUntil.getOrDefault(id, 0L), sim.now() + DELAYS[sim.choose(DELAYS.length)] * MILLI);
        link.busyUntil.put(id, at);
        int connection = link.connection;
        sim.after(at - sim.now(), w -> { if (link.connection == connection) to.receive(from.id, message, () -> true, w); });
    }

    private Link between(ClusterNode a, ClusterNode b) { return a == b ? null : links.get(Set.of(a, b)); }

    void partition(ClusterNode a, ClusterNode b) {
        Link link = between(a, b);
        if (link == null || !link.up) return;
        link.up = false;
        int connection = ++link.connection;
        suspect(link, connection, a, b);
        suspect(link, connection, b, a);
    }

    private void suspect(Link link, int connection, ClusterNode x, ClusterNode y) {
        sim.after((SUSPECT_AFTER + 500L * sim.choose(3)) * MILLI, w -> { if (link.connection == connection) x.peerLost(y.id, w); });
    }

    void heal(ClusterNode a, ClusterNode b, Worker by) {
        Link link = between(a, b);
        if (link == null || link.up || crashed.contains(a) || crashed.contains(b)) return;
        link.up = true;
        link.connection++;
        link.busyUntil.clear();
        a.peerLost(b.id, by);
        b.peerLost(a.id, by);
        a.peerUp(b.id, by);
        b.peerUp(a.id, by);
    }

    /** Stops {@code n} without warning. What runs there never goes on, maybe the caller included. */
    void crash(ClusterNode n) {
        if (!crashed.add(n)) return;
        for (ClusterNode o : nodes) if (o != n) partition(n, o);
        sim.drop(n);
    }

    boolean isCrashed(ClusterNode n) { return crashed.contains(n); }
}

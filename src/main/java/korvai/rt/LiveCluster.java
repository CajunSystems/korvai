package korvai.rt;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.channels.SelectionKey;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import korvai.Address;
import korvai.ClusterConfig;
import korvai.Decoder;
import korvai.Discovery;
import korvai.Encoder;
import korvai.Hello;
import korvai.NodeId;
import korvai.NodeMetrics;
import korvai.NodeStatus;
import korvai.Panic;
import korvai.Purpose;
import korvai.Refused;
import korvai.Tls;
import korvai.Undecodable;

/**
 * A member of a cluster of processes. Every two nodes have one {@link Connection}, whichever of them made it, and a node that hears of
 * others connects to them too.
 *
 * <p>The tables of this are guarded by the {@link #node}, as they have to agree with whom that can reach.
 */
public final class LiveCluster implements Transport {
    private static final long MILLI = 1_000_000L, SECOND = 1_000 * MILLI, START_WAIT = 8 * SECOND, FORGET = 86_400 * SECOND;
    private static final long RETRY_MIN = 50 * MILLI, RETRY_MAX = 5 * SECOND;
    static final long STOP_WAIT = 2 * SECOND;
    private static final int MAX_COMPLAINTS = 100, MAX_STRANGERS = 64;

    final Live rt;
    final NodeId id;
    final ClusterNode node;
    final Tls tls;
    private final ClusterConfig config;
    private final long started = System.nanoTime();
    private ServerSocketChannel server;
    private Address address;
    private Caller caller;

    private final HashMap<NodeId, Connection> links = new HashMap<>();
    private final LinkedHashMap<Address, Target> targets = new LinkedHashMap<>();
    private boolean settled, stopping;
    private final HashSet<String> complaints = new HashSet<>();
    /** Addresses that turned out to be this node's. */
    private final HashSet<Address> own = new HashSet<>();
    /** Whether the first search for members is still going on. */
    private boolean searching;
    /** Those that are not over. */
    private final HashSet<Connection> connections = new HashSet<>();
    /** Those that have called and not shown yet that they know the secret, the first one first. */
    private final LinkedHashSet<Connection> strangers = new LinkedHashSet<>();

    /** An address that a member may have. */
    private static final class Target {
        NodeId id;
        boolean calling;
        int failures;
        long next = System.nanoTime();
        /** When it was last known to be of use. */
        long seen = next;
        String complaint;
        Refused refusal;

        Target() { }
        Target(NodeId id) { this.id = id; }

        /** Nobody was reached yet, though somebody may be there. */
        boolean isUntried() { return failures == 0 && id == null; }
    }

    public LiveCluster(ClusterConfig config, Live rt) {
        this.config = config;
        this.rt = rt;
        id = new NodeId(config.getNode(), new SecureRandom().nextLong());
        node = new ClusterNode(id, this, rt.host, System.nanoTime());
        tls = new Tls(config.getHome().getSecret());
        searching = config.getDiscover() != null;
    }

    public ClusterNode node() { return node; }
    /** Where this node takes connections. */
    public Address address() { return address; }

    Path secretFile() { return config.getHome().getSecretFile(); }
    void report(String problem) { rt.host.report(problem); }

    // ---- Life. These two block the thread that calls them, which must not be a worker's ----

    /** Joins the cluster. Returns once every member known so far has been tried, or throws a {@link Panic}. */
    public void start() throws InterruptedException {
        Address listen = config.getListen();
        ServerSocketChannel s;
        try {
            s = ServerSocketChannel.open();
            synchronized (node) { server = s; }
            s.socket().bind(new InetSocketAddress(listen.getHost(), listen.getPort()));
            // Numeric, since a name could mean something else on another machine.
            InetAddress at = InetAddress.getByName(listen.getHost());
            address = new Address(at.getHostAddress(), s.socket().getLocalPort());
            // The name first, so that of two nodes that start at once at least one sees the other.
            List<Address> others = config.getHome().announce(config.getCluster(), id, at.isAnyLocalAddress() ? new Address("127.0.0.1", address.getPort()) : address);
            synchronized (node) {
                for (Address a : config.getJoin()) targets.put(a, new Target());
                for (Address a : others) targets.put(a, new Target());
            }
            new Acceptor(s).wake(null);
        } catch (IOException e) {
            throw new Panic("cannot listen on " + listen + ": " + e.getMessage(), null, List.of());
        }
        synchronized (node) { caller = new Caller(); }
        caller.wake(null);
        if (config.getDiscover() != null) new Finder(config.getDiscover()).wake(null);

        Refused why;
        synchronized (node) {
            long deadline = System.nanoTime() + START_WAIT;
            for (;;) {
                why = null;
                boolean untried = searching;
                for (Target t : targets.values()) {
                    if (why == null) why = t.refusal;
                    untried |= t.isUntried();
                }
                // Of nodes that start at once with one name, the first by id stays. Otherwise, one that has just died can seem to hold
                // its name for a while.
                Hello holder = why == null ? null : why.getHolder();
                boolean certain = holder != null && (holder.getSettled() || holder.getId().compareTo(id) < 0);
                long left = deadline - System.nanoTime();
                if (stopping || certain || left <= 0 || why == null && !untried) break;
                node.wait(Math.max(1, left / MILLI));
            }
            settled = why == null;
        }
        if (why == null) return;
        stop();
        throw new Panic(why.getMessage(), null, List.of());
    }

    /** Leaves the cluster, once what was sent is on its way. */
    public void stop() {
        List<Connection> open;
        synchronized (node) {
            stopping = true;
            open = List.copyOf(links.values());
            for (Connection c : open) c.send(Connection.Frame.GOODBYE, new byte[0], null);
            for (Connection c : connections) if (!open.contains(c)) c.drop(null);
            node.notifyAll();
        }
        config.getHome().withdraw(config.getCluster(), id);
        if (server != null) {
            try {
                server.close();
            } catch (IOException e) {
                // It is of no use any more, which is all that was wanted.
            }
            rt.driver().changed();
        }
        for (Job j : rt.jobs) j.wake(null);   // to end
        boolean interrupted = false;
        synchronized (node) {
            long deadline = System.nanoTime() + STOP_WAIT, left;
            while (!rt.shutdown && !connections.isEmpty() && (left = deadline - System.nanoTime()) > 0) try {
                node.wait(Math.max(1, left / MILLI));
            } catch (InterruptedException e) {
                interrupted = true;
            }
            for (Connection c : connections) c.closeNow();
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    /** Something has changed that {@link #start}, {@link #stop} or the {@link Caller} waits for. With the lock. */
    private void changed(Worker by) {
        node.notifyAll();
        if (caller != null) caller.wake(by);
    }

    // ---- Transport ----

    @Override public long now() { return System.currentTimeMillis() * MILLI; }

    @Override public void send(ClusterNode from, NodeId to, byte[] message, Worker by) {
        Connection c = links.get(to);
        if (c != null) c.send(Connection.Frame.MESSAGE, message, by);
    }

    @Override public ClusterNode.Waiters busy(NodeId to) {
        Connection c = links.get(to);
        return c != null && c.full ? c.room : null;
    }

    // ---- Finding others ----

    /** Takes connections. */
    private final class Acceptor extends Job {
        private static final int AT_ONCE = 16;
        private final ServerSocketChannel server;
        private final SelectionKey key;

        Acceptor(ServerSocketChannel server) throws IOException {
            super(LiveCluster.this.rt);
            this.server = server;
            key = driver.add(server, this);
        }

        @Override Poll poll(Worker w) {
            for (int i = 0; i < AT_ONCE; i++) try {
                SocketChannel c = server.accept();
                if (c == null) {
                    awaitReadable(key, SelectionKey.OP_ACCEPT);
                    return Poll.PENDING;
                }
                try {
                    Connection s = connection(c, null);
                    met(s, w);
                    s.wake(w);
                } catch (IOException e) {
                    c.close();   // whoever called finds out from its own side
                }
            } catch (IOException | RuntimeException e) {
                if (!server.isOpen() || !key.isValid()) return over(w);
                wakeAt(w, System.nanoTime() + 100 * MILLI);   // such as when there are too many open files
                return Poll.PENDING;
            }
            return Poll.YIELD;
        }
    }

    Connection connection(SocketChannel c, Connection.Call called) throws IOException {
        Connection all = new Connection(this, c, called);
        synchronized (node) {
            if (!stopping) {
                connections.add(all);
                return all;
            }
        }
        all.over(null);
        all.closeNow();
        throw new IOException("this node is stopping");
    }

    /**
     * Notes that {@code c} has called. If there are too many, the one that has waited longest has to go, of the address that has the
     * most. So whoever only occupies places cannot keep a member out.
     */
    private void met(Connection c, Worker w) {
        Connection out = null;
        synchronized (strangers) {
            strangers.add(c);
            if (strangers.size() <= MAX_STRANGERS) return;
            HashMap<InetAddress, Integer> count = new HashMap<>();
            for (Connection s : strangers) count.merge(s.there(), 1, Integer::sum);
            int most = java.util.Collections.max(count.values());
            for (Iterator<Connection> i = strangers.iterator(); out == null; ) {
                Connection s = i.next();
                if (count.get(s.there()) < most) continue;
                out = s;
                i.remove();
            }
        }
        out.drop(w);
    }

    void known(Connection c) { synchronized (strangers) { strangers.remove(c); } }

    /** Calls the members that this node is not connected to. */
    private final class Caller extends Job {
        Caller() { super(LiveCluster.this.rt); }

        @Override Poll poll(Worker w) {
            ArrayList<Map.Entry<Address, Target>> due = new ArrayList<>();
            long now = System.nanoTime(), next = now + FORGET;
            synchronized (node) {
                if (stopping) return over(w);
                for (Map.Entry<Address, Target> e : targets.entrySet()) {
                    Target t = e.getValue();
                    if (t.calling || t.id != null && links.containsKey(t.id)) continue;
                    if (t.next > now) next = Math.min(next, t.next);
                    else {
                        t.calling = true;
                        due.add(Map.entry(e.getKey(), t));
                    }
                }
            }
            // To look up a name can take long.
            for (Map.Entry<Address, Target> e : due) Thread.startVirtualThread(() -> call(e.getKey(), e.getValue()));
            wakeAt(w, next);
            return Poll.PENDING;
        }
    }

    private void call(Address a, Target t) {
        SocketChannel c = null;
        try {
            InetAddress at = InetAddress.getByName(a.getHost());
            InetSocketAddress to = new InetSocketAddress(at, a.getPort());   // fails for a bad port
            c = SocketChannel.open();
            c.configureBlocking(false);
            Connection made = connection(c, (peer, why) -> called(a, t, at, peer, why));
            try {
                c.connect(to);
            } catch (IOException | RuntimeException e) {   // the latter for IPv6 if Java is told to use IPv4 only
                made.fail(e);
            }
            made.wake(null);
        } catch (IOException | RuntimeException e) {
            try {
                if (c != null) c.close();
            } catch (IOException x) {
                // Which is all that was wanted.
            }
            called(a, t, null, null, e);
        }
    }

    /** What came of a call: a connection to {@code peer}, or why there is none. */
    private void called(Address a, Target t, InetAddress at, NodeId peer, Throwable why) {
        boolean asked = config.getJoin().contains(a);
        Refused refused = why instanceof Refused r ? r : null, refusal = refused != null && refused.getNameTaken() ? refused : null;
        // Nodes on this machine take connections for as long as they run.
        boolean gone = why instanceof ConnectException && !asked && at != null && at.isLoopbackAddress();
        NodeId found = refused != null ? refused.getPeer() : peer;
        String complaint = null;
        if (refused != null) complaint = refused.getReport() ? refused.getMessage() : null;
        else if (why != null && asked) complaint = why instanceof UnknownHostException ? "there is no host '" + a.getHost() + "' yet" : why.getMessage() == null ? "no answer" : why.getMessage();
        boolean news;
        synchronized (node) {
            long now = System.nanoTime();
            t.calling = false;
            if (id.equals(found)) own.add(a);   // which a node can come across
            if (gone || id.equals(found) || now - t.seen > FORGET && !asked) targets.remove(a);
            if (found != null) t.id = found;
            t.refusal = refusal;
            t.failures = found != null && links.containsKey(found) ? 0 : t.failures + 1;
            if (found != null) t.seen = now;
            t.next = now + Math.min(RETRY_MIN << Math.min(t.failures, 10), RETRY_MAX);
            news = complaint != null && !complaint.equals(t.complaint) && !stopping && (settled || refusal == null);
            t.complaint = complaint;
            changed(null);
        }
        if (gone) Thread.startVirtualThread(() -> config.getHome().forget(config.getCluster(), a));
        if (news) report("node " + id.getName() + " cannot join " + a + ", and keeps trying: " + complaint);
    }

    /** Looks for members again and again, since they come and go. */
    private final class Finder extends Job {
        private final Discovery by;
        private Set<Address> before = Set.of();
        private volatile Set<Address> found;
        private boolean looking;
        private long next = System.nanoTime();

        Finder(Discovery by) {
            super(LiveCluster.this.rt);
            this.by = by;
        }

        private void look() {
            Set<Address> all;
            try {
                all = new HashSet<>(by.find());
            } catch (RuntimeException e) {
                all = before;
            }
            found = all;
            wake(null);
        }

        @Override Poll poll(Worker w) {
            Set<Address> found = this.found;
            synchronized (node) {
                if (stopping) return over(w);
                if (found != null) {
                    this.found = null;
                    looking = false;
                    long now = System.nanoTime();
                    for (Address a : found) if (!own.contains(a)) targets.computeIfAbsent(a, x -> new Target()).seen = now;
                    // A node that is not in the list any more is gone for good, unless it is still connected.
                    targets.entrySet().removeIf(e -> before.contains(e.getKey()) && !found.contains(e.getKey()) && !links.containsKey(e.getValue().id)
                        && !config.getJoin().contains(e.getKey()));
                    before = found;
                    searching = false;
                    next = now + (links.isEmpty() ? SECOND : 5 * SECOND);
                    changed(w);
                }
            }
            if (looking) return Poll.PENDING;
            if (System.nanoTime() < next) wakeAt(w, next);
            else {
                looking = true;
                Thread.startVirtualThread(this::look);
            }
            return Poll.PENDING;
        }
    }

    // ---- For connections, while they are made ----

    Hello hello() {
        synchronized (node) { return new Hello(Purpose.MEMBER, config.getCluster(), id, settled, address.getHost(), address.getPort()); }
    }

    /** {@code all} if whoever asks knows of metrics. */
    byte[] status(boolean all) {
        Meter.Look l = node.meter.look();
        NodeMetrics m = !all ? null : new NodeMetrics(l.waiting(), node.meter.failures.sum(), node.meter.restarts.sum(), l.fullest().stream().map(w -> new kotlin.Pair<>(w.actor(), w.messages())).toList());
        synchronized (node) {
            TreeMap<NodeId, Address> peers = new TreeMap<>();
            for (Connection c : links.values()) peers.put(c.peer, c.address);
            return new NodeStatus(id, config.getCluster(), address, (System.nanoTime() - started) / MILLI, (int) l.actors(), peers, node.ownNames(), node.ownGroups(), m)
                .toByteArray();
        }
    }

    /** Where this node reaches the sender of {@code h}, if it can. */
    Address seenAt(Hello h, Connection c) {
        InetAddress host = numeric(h.getHost());
        if (host.isAnyLocalAddress()) return new Address(c.there().getHostAddress(), h.getPort());
        return host.isLoopbackAddress() && !c.isLocal() ? null : new Address(h.getHost(), h.getPort());
    }

    /** Never looks up a name, which could take long. */
    private static InetAddress numeric(String host) {
        try {
            return InetAddress.ofLiteral(host);
        } catch (IllegalArgumentException e) {
            throw new Undecodable("a bad address");
        }
    }

    Connection.Verdict verdict(Hello h) {
        synchronized (node) {
            if (!h.getCluster().equals(config.getCluster())) return Connection.Verdict.OTHER_CLUSTER;
            NodeId peer = h.getId();
            String name = peer.getName();
            for (NodeId p : links.keySet()) if (p.getName().equals(name) && !p.equals(peer)) return Connection.Verdict.NAME_TAKEN;
            return name.equals(id.getName()) ? Connection.Verdict.NAME_TAKEN : Connection.Verdict.WELCOME;
        }
    }

    /** Makes {@code c} the connection to its node, if nothing is against that. */
    Connection.Verdict open(Connection c, Hello h, boolean arbiter, Worker w) {
        synchronized (node) {
            Connection old = links.get(c.peer);
            if (old != null) {
                if (arbiter) return Connection.Verdict.CONNECTED;
                detach(old, w);   // the arbiter knows that it is dead
                old.drop(w);
            }
            Connection.Verdict v = verdict(h);
            if (v != Connection.Verdict.WELCOME) return v;
            if (stopping) throw new Refused("this node is stopping", c.peer, false, false, null);
            links.put(c.peer, c);
            // An earlier node of that name is gone.
            targets.entrySet().removeIf(e -> e.getValue().id != null && e.getValue().id.getName().equals(c.peer.getName()) && !e.getValue().id.equals(c.peer)
                && !config.getJoin().contains(e.getKey()));
            // Either side can call again when the connection is lost.
            if (c.address != null) targets.computeIfAbsent(c.address, a -> new Target()).id = c.peer;
            node.peerUp(c.peer, w);
            for (Connection o : links.values()) if (o != c) {
                introduce(c, o, w);
                introduce(o, c, w);
            }
            changed(w);
            return v;
        }
    }

    /** Tells the node at {@code to} about {@code other}. An address on this machine means nothing on another one. */
    private void introduce(Connection to, Connection other, Worker w) {
        Address at = other.address;
        if (at == null || numeric(at.getHost()).isLoopbackAddress() && !to.isLocal()) return;
        Encoder e = new Encoder(node);
        e.string(at.getHost());
        e.count(at.getPort());
        to.send(Connection.Frame.MEMBERS, e.toByteArray(), w);
    }

    // ---- For connections, while they last ----

    /** With the lock. */
    boolean isLink(Connection c) { return links.get(c.peer) == c; }

    void heardOf(byte[] member, Worker w) {
        Decoder d = new Decoder(member, node);
        String host = d.string();
        long port = d.readLong();
        if (port < 1 || port > 0xffff) throw new Undecodable("bad port");
        Address a = new Address(host, (int) port);
        synchronized (node) {
            if (targets.putIfAbsent(a, new Target()) == null) changed(w);
        }
    }

    /** The node at the other end says that it stops. */
    void left(Connection c, Worker w) {
        synchronized (node) {
            targets.entrySet().removeIf(e -> c.peer.equals(e.getValue().id) && !config.getJoin().contains(e.getKey()));
            // It waits for what this node still had to say.
            c.send(Connection.Frame.GOODBYE, new byte[0], w);
            detach(c, w);
        }
    }

    private void detach(Connection c, Worker w) {
        if (!isLink(c)) return;
        links.remove(c.peer);
        node.peerLost(c.peer, w);
        c.room.signalAll(w);
        for (Target t : targets.values()) if (c.peer.equals(t.id)) t.seen = System.nanoTime();
        changed(w);
    }

    void lost(Connection c, Worker w, Throwable why) {
        synchronized (node) { detach(c, w); }
        // Otherwise it was broken, or silent for too long.
        if (why != null && !(why instanceof IOException)) report("node " + id.getName() + " drops its connection to " + c.peer.getName() + ": " + (why instanceof Undecodable || why instanceof Refused ? why.getMessage() : why));
    }

    /** There is no link, because of {@code why}. */
    void failed(Connection c, Connection.Call called, Throwable why) {
        known(c);
        if (called != null) {
            called.ended(null, why);
            return;
        }
        if (why instanceof IOException) return;   // whoever called finds out from its own side
        if (why instanceof Refused r && !r.getReport()) return;
        String text = "node " + id.getName() + " turned away " + c.there().getHostAddress() + ": " + (why instanceof Refused ? why.getMessage() : why);
        synchronized (node) {
            // Whoever it is will keep trying.
            if (complaints.size() >= MAX_COMPLAINTS || !complaints.add(text)) return;
        }
        report(text);
    }

    void ended(Connection c) {
        known(c);
        synchronized (node) {
            connections.remove(c);
            node.notifyAll();
        }
    }
}

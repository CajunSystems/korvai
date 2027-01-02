package korvai.rt;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import korvai.ActorNameV;
import korvai.Ctor;
import korvai.DataV;
import korvai.Decoder;
import korvai.Directory;
import korvai.Encoder;
import korvai.EntryV;
import korvai.Exit;
import korvai.NodeId;
import korvai.Panic;
import korvai.Pos;
import korvai.RemoteRef;
import korvai.SpawnProblem;
import korvai.Undecodable;
import korvai.Unwind;
import korvai.ValuesKt;
import kotlin.Unit;

/**
 * One member of a cluster: which others it can reach, and its own copy of the names and groups. Every node tells the others
 * about its own actors only, so when a node is lost everything it said is dropped, and when it is back it says it all again.
 *
 * <p>Its monitor guards all of its state, and that of its {@link LiveCluster}. What waits for something in here is a fiber that
 * pauses, and never a thread that holds the lock.
 */
public final class ClusterNode implements Directory {
    /** Enough that a sender need not wait for answers to come back, unless the mailbox is full. */
    static final long WINDOW = 256;
    private static final int REMEMBER = 1_000, MAX_EVENT = 1 << 20;

    final NodeId id;
    /** How much later the clock of its machine is than that of the run, in nanoseconds. Only in a simulation. */
    long ahead;
    /** The same. */
    final StopSignal stop = new StopSignal();
    private final Transport transport;
    private final Host host;
    private final TreeSet<NodeId> peers = new TreeSet<>();
    /** How many actors run on this node. */
    final LongAdder running = new LongAdder();

    /** Starts an actor on this node, or gives null if the node is stopping. */
    interface Starter { Actor start(EntryV entry, Object arg, Worker by); }

    /** Set once the node takes requests. */
    volatile Starter starter;

    ClusterNode(NodeId id, Transport transport, Host host) {
        this.id = id;
        this.transport = transport;
        this.host = host;
    }

    public String name() { return id.getName(); }

    synchronized List<String> reachable() {
        ArrayList<String> all = new ArrayList<>();
        for (NodeId p : peers) all.add(p.getName());
        all.add(name());
        Collections.sort(all);
        return all;
    }

    // ---- For operations ----

    /** The node that a fiber is on. */
    static ClusterNode of(Ctx cx) {
        ClusterNode n = cx.env.actor().node;
        if (n == null) throw Exits.panic("this is not running in a cluster; start it with --node <name>");
        return n;
    }

    /** {@code to} as seen from another node than its own, or null if it is right here. */
    static RemoteRef far(Recipient to, Ctx cx) {
        if (to instanceof RemoteRef r) return r;
        ClusterNode here = cx.env.actor().node;
        if (here == null) return null;
        // In a simulation, code on one node can hold a value of another that never was in a message.
        ClusterNode there = ((Ref) to).node();
        return there == null || there == here ? null : there.addressOf((Ref) to);
    }

    /** Sends {@code message} without waiting for room. */
    private static void post(RemoteRef to, Object message, Ctx from) {
        ClusterNode n = of(from);
        byte[] m = n.delivery(to, false, message);
        synchronized (n) {
            if (n.peers.contains(to.getNode())) n.transport.send(n, to.getNode(), m, from.worker);
        }
    }

    /**
     * Sends {@code message}, once the connection and the actor's mailbox have room, unless this is in a {@code finally} block. With a
     * limit of {@code nanos} from 0 on, this gives whether they had in time. It panics if the message cannot be sent, and nobody is
     * told if it does not arrive.
     */
    Object send(Ctx cx, RemoteRef to, Object message, long nanos) {
        if (to.getNode().equals(id)) return nanos < 0 ? Unit.INSTANCE : (Object) true;   // it has ended, or `actorAt` would have found it
        if (!cx.env.masked()) return new Send(to, message, nanos, cx.at).start(cx);
        post(to, message, cx);
        return nanos < 0 ? Unit.INSTANCE : (Object) true;
    }

    // ---- Addresses ----

    /** What other nodes may know of, by the number that it has for them. */
    private final HashMap<Long, Ref> known = new HashMap<>();
    /** The numbers of those, and of the {@link #ended}. */
    private final HashMap<Ref, Long> numbers = new HashMap<>();
    private long count;

    /** Some that have ended, to tell who asks late how they did. */
    private final LinkedHashMap<Long, Actor> ended = new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, Actor> eldest) {
            if (size() <= REMEMBER) return false;
            numbers.remove(eldest.getValue());
            return true;
        }
    };

    @Override public RemoteRef address(Object v) {
        if (v instanceof RemoteRef r) return r;
        if (!(v instanceof Ref r)) return null;
        ClusterNode n = r.node();
        if (n == null) throw Exits.panic("an actor started outside the cluster cannot be known on other nodes");
        return n.addressOf(r);
    }

    private synchronized RemoteRef addressOf(Ref r) {
        Long number = numbers.get(r);
        if (number == null) {
            long n = number = ++count;
            numbers.put(r, n);
            known.put(n, r);
            if (r instanceof Actor a) {
                if (!a.listen(new End(by -> closed(n, a, by)))) closed(n, a, null);
            } else ((Ask) r).isKnown(n);
        }
        return new RemoteRef(id, number, r.name(), r instanceof Actor a && a.bounded != null ? a.bounded.window() : 0);
    }

    private synchronized void closed(long number, Actor a, Worker by) {
        known.remove(number);
        ended.put(number, a);
        intakes.forEach((p, taken) -> {
            Long n = taken.remove(number);
            if (n != null) accept(p, number, n, by);
        });
    }

    /** Nobody waits for an answer there any more. */
    synchronized void forget(Ask a, long number) {
        known.remove(number);
        numbers.remove(a);
    }

    @Override public Object actorAt(RemoteRef r) {
        if (!r.getNode().equals(id)) return r;
        synchronized (this) {
            Ref here = known.get(r.getId());
            if (here == null) here = ended.get(r.getId());
            return here == null ? r : here;
        }
    }

    @Override public Ctor constructor(String type, String name) { return host.constructor(type, name); }
    @Override public EntryV entry(String name) { return host.entry(name); }

    /** In an actor that has to do something here when it ends. */
    private static final class End extends Member {
        private final Consumer<Worker> run;
        End(Consumer<Worker> run) { this.run = run; }
        @Override void hear(Actor a, Actor.Sign sign, Worker from) { if (sign == Actor.Sign.CLOSED) run.accept(from); }
    }

    // ---- Fibers that wait ----

    /** Those that wait for the same thing. */
    static final class Waiters {
        private ArrayList<Room> all = new ArrayList<>();

        /** They look again whether they can go on. */
        void signalAll(Worker by) {
            ArrayList<Room> all = this.all;
            this.all = new ArrayList<>();
            for (Room r : all) {
                r.signalled = true;
                r.fiber.wake(by);
            }
        }
    }

    private static final class Room extends Timer {
        private volatile boolean signalled;
        Room(Fiber fiber) { super(fiber); }
        @Override boolean ready() { return signalled || due; }
        @Override Object take(Ctx cx) { return null; }
    }

    /** One fiber that sends something, as soon as there is room for it. */
    private final class Send extends Machine {
        private final NodeId to;
        private final RemoteRef actor;
        private final long nanos;
        private final Pos pos;
        private Object message;
        private byte[] bytes;
        /** The place among the messages to the actor, if they are counted. */
        private Flow flow;
        private Room room;
        /** Where {@link #room} is, or was before it was signalled. */
        private Waiters among;
        private boolean started;

        Send(RemoteRef actor, Object message, long nanos, Pos pos) {
            this.to = actor.getNode();
            this.actor = actor;
            this.message = message;
            this.nanos = nanos;
            this.pos = pos;
        }

        Send(NodeId to, byte[] bytes, Pos pos) {
            this.to = to;
            this.bytes = bytes;
            this.pos = pos;
            actor = null;
            nanos = -1;
        }

        @Override Object go(Ctx cx, Object v, Exit x) {
            boolean sent = false;
            try {
                if (x != null) throw x;
                if (bytes == null) {
                    boolean counted = actor.getWindow() > 0;
                    if (counted && !reserve(cx)) return more(cx);
                    among = null;
                    bytes = delivery(actor, counted, message);
                    message = null;
                }
                sent = put(cx);
                return sent ? done(cx, true) : more(cx);
            } catch (Exit e) {
                leave(cx, sent);
                throw e;
            }
        }

        /** There was no room yet. */
        private Object more(Ctx cx) {
            if (nanos == 0 || room.due) return done(cx, false);
            if (!started && nanos > 0) room.arm(cx, nanos);
            started = true;
            return pause(cx, room);
        }

        private Object done(Ctx cx, boolean sent) {
            leave(cx, sent);
            return nanos < 0 ? Unit.INSTANCE : (Object) sent;
        }

        private void await(Ctx cx, Waiters w) {
            if (room == null) room = new Room(cx.fiber);
            room.signalled = false;
            among = w;
            w.all.add(room);
        }

        private void leave(Ctx cx, boolean sent) {
            if (room == null && (flow == null || sent)) return;
            synchronized (ClusterNode.this) {
                if (room != null) {
                    room.disarm(cx);
                    if (among != null) among.all.remove(room);
                }
                if (flow != null && !sent) accepted(actor, flow, 1, cx.worker);
            }
        }

        /** Counts one more message that is on its way to the actor, if there may be one. */
        private boolean reserve(Ctx cx) {
            synchronized (ClusterNode.this) {
                if (!peers.contains(to)) return true;
                Flow f = flows.computeIfAbsent(actor, r -> new Flow());
                if (f.open < actor.getWindow()) {
                    f.open++;
                    flow = f;
                    return true;
                }
                await(cx, f.changed);
                return false;
            }
        }

        /** Whether it is sent, or need not be. */
        private boolean put(Ctx cx) {
            synchronized (ClusterNode.this) {
                // What was sent before the connection was lost may not arrive, so this must not either.
                if (!peers.contains(to) || flow != null && flows.get(actor) != flow) return true;
                Waiters busy = transport.busy(to);
                if (busy == null) transport.send(ClusterNode.this, to, bytes, cx.worker);
                else if (among == null || among == busy) {
                    await(cx, busy);
                    return false;
                }
                return true;
            }
        }

        @Override public Pos pos() { return pos; }
    }

    // ---- Starting actors elsewhere ----

    /** Waits for what the other node says. */
    private static final class Answer extends Wait {
        private final Fiber fiber;
        private final NodeId from;
        private volatile Object value;

        Answer(Fiber fiber, NodeId from) {
            this.fiber = fiber;
            this.from = from;
        }

        void give(Object v, Worker by) {
            if (value != null) return;
            value = v;
            fiber.wake(by);
        }

        @Override boolean ready() { return value != null; }
        @Override Object take(Ctx cx) { return value; }
    }

    private final TreeMap<Long, Answer> requests = new TreeMap<>();
    private long requestCount;

    /** Starts {@code entry} on the node called {@code node} and gives its {@code Ref}, or a {@link SpawnProblem}. */
    Object spawnOn(Ctx cx, String node, EntryV entry, Object arg) {
        if (node.equals(name())) return start(entry, arg, cx.worker);
        return new SpawnOn(node, entry, arg, cx.at).start(cx);
    }

    private Object start(EntryV entry, Object arg, Worker by) {
        Starter s = starter;
        Actor a = s == null ? null : s.start(entry, arg, by);
        return a == null ? SpawnProblem.UNREACHABLE : a;
    }

    private final class SpawnOn extends Machine {
        private final String node;
        private final EntryV entry;
        private final Object arg;
        private final Pos pos;
        private long number;
        private Answer answer;

        SpawnOn(String node, EntryV entry, Object arg, Pos pos) {
            this.node = node;
            this.entry = entry;
            this.arg = arg;
            this.pos = pos;
        }

        @Override Object go(Ctx cx, Object v, Exit x) {
            try {
                if (x != null) throw x;
                if (at == 0) {
                    at = 1;
                    synchronized (ClusterNode.this) { number = ++requestCount; }
                    byte[] m = message(Kind.SPAWN, e -> {
                        e.writeLong(number);
                        e.entry(entry);
                        e.value(arg);
                    });
                    synchronized (ClusterNode.this) {
                        for (NodeId p : peers) if (p.getName().equals(node)) answer = new Answer(cx.fiber, p);
                        if (answer == null) return SpawnProblem.UNREACHABLE;
                        requests.put(number, answer);
                    }
                    // If the node is lost before there is room, that is the answer.
                    new Send(answer.from, m, pos).start(cx);
                    if (cx.unwinding) {
                        cx.push(this);
                        return null;
                    }
                }
                if (at == 1) {
                    at = 2;
                    if (!answer.ready()) return pause(cx, answer);
                    v = answer.value;
                }
                synchronized (ClusterNode.this) { requests.remove(number); }
                return v;
            } catch (Exit e) {
                synchronized (ClusterNode.this) { requests.remove(number); }
                throw e;
            }
        }

        @Override public Pos pos() { return pos; }
    }

    private void spawnAsked(NodeId from, Decoder d, BooleanSupplier current, Worker by) {
        long n = d.readLong();
        Object a;
        try {
            EntryV e = d.entry();
            Object arg = d.value();
            synchronized (this) { if (!current.getAsBoolean()) return; }
            a = start(e, arg, by);
        } catch (Undecodable e) {
            a = SpawnProblem.NO_ENTRY;
        }
        Object answer = a;
        byte[] m = message(Kind.SPAWNED, e -> {
            e.writeLong(n);
            e.bool(answer instanceof Actor);
            if (answer instanceof Actor actor) e.ref(addressOf(actor)); else e.writeByte(((SpawnProblem) answer).ordinal());
        });
        synchronized (this) { if (peers.contains(from) && current.getAsBoolean()) transport.send(this, from, m, by); }
    }

    // ---- Names and groups ----

    /** {@code ref} holds {@code name} since {@code since}. */
    private record Claim(ActorNameV name, RemoteRef ref, long since) {
        /** Every node has to pick the same winner: the older claim, then the first node by name. */
        boolean beats(Claim o) { return since != o.since ? since < o.since : ref.getNode().compareTo(o.ref.getNode()) < 0; }
    }

    /** The actor behind a claim of this node's own. If another claim beats it, it gets what {@code lost} makes of the winner. */
    private record Holder(Actor actor, Actor.Map lost) { }

    /** Every claim heard of, not only the winning one, because the winner may go away. */
    private final ArrayList<Claim> claims = new ArrayList<>();
    private final LinkedHashMap<Claim, Holder> holders = new LinkedHashMap<>();
    private final LinkedHashMap<ActorNameV, LinkedHashSet<RemoteRef>> groups = new LinkedHashMap<>();

    /** The actor with the name, the {@link NodeId} of one with that name but another message type, or null. */
    synchronized Object lookup(ActorNameV n) {
        Claim c = holder(n.getName());
        return c == null ? null : c.name.getType().equals(n.getType()) ? actorAt(c.ref) : c.ref.getNode();
    }

    private Claim holder(String name) {
        Claim best = null;
        for (Claim c : claims) if (c.name.getName().equals(name) && (best == null || c.beats(best))) best = c;
        return best;
    }

    synchronized boolean register(ActorNameV n, Actor actor, Actor.Map lost, Worker by) {
        RemoteRef ref = addressOf(actor);
        Claim held = holder(n.getName());
        if (held != null) return held.name.equals(n) && held.ref.equals(ref);
        Claim claim = new Claim(n, ref, transport.now() + ahead);
        claims.add(claim);
        holders.put(claim, new Holder(actor, lost));
        tellAll(claimed(claim), by);
        if (!actor.listen(new End(w -> giveUp(claim, w)))) giveUp(claim, by);
        return true;
    }

    private synchronized Holder giveUp(Claim c, Worker by) {
        Holder h = holders.remove(c);
        if (h == null) return null;
        claims.remove(c);
        tellAll(message(Kind.RELEASED, e -> write(e, c)), by);
        return h;
    }

    private void heardClaim(Claim c, Worker by) {
        claims.add(c);
        for (Claim mine : List.copyOf(holders.keySet())) {
            if (!mine.name.getName().equals(c.name.getName()) || !c.beats(mine)) continue;
            Holder h = giveUp(mine, by);
            // An actor with another message type cannot be told who won, so it only loses the name.
            if (mine.name.equals(c.name)) h.actor.tell(c.ref, h.lost, by);
        }
    }

    synchronized void join(ActorNameV group, Actor actor, Worker by) {
        RemoteRef ref = addressOf(actor);
        if (!groups.computeIfAbsent(group, g -> new LinkedHashSet<>()).add(ref)) return;
        tellAll(joined(group, ref), by);
        if (!actor.listen(new End(w -> leave(group, ref, w)))) leave(group, ref, by);
    }

    private synchronized void leave(ActorNameV group, RemoteRef ref, Worker by) {
        left(group, ref);
        tellAll(message(Kind.LEFT, e -> {
            e.name(group);
            e.ref(ref);
        }), by);
    }

    private void left(ActorNameV group, RemoteRef ref) {
        LinkedHashSet<RemoteRef> members = groups.get(group);
        if (members == null) return;
        members.remove(ref);
        if (members.isEmpty()) groups.remove(group);
    }

    /** By node, so that the order is the same in every run. */
    synchronized List<Object> members(ActorNameV group) {
        LinkedHashSet<RemoteRef> members = groups.get(group);
        return members == null ? List.of() : members.stream().sorted(Comparator.comparing(RemoteRef::getNode)).map(this::actorAt).toList();
    }

    synchronized Map<String, String> ownNames() {
        TreeMap<String, String> all = new TreeMap<>();
        holders.forEach((c, h) -> all.put(c.name.getName(), h.actor.name()));
        return all;
    }

    synchronized Map<String, Integer> ownGroups() {
        TreeMap<String, Integer> all = new TreeMap<>();
        groups.forEach((g, ms) -> {
            int n = (int) ms.stream().filter(m -> m.getNode().equals(id)).count();
            if (n > 0) all.put(g.getName(), n);
        });
        return all;
    }

    // ---- Messages. An actor that is slow must not hold up the others on its node, so the connection never waits for a mailbox.
    // Instead, each node may have a limited number of messages to one actor under way, and hears when they get into its mailbox ----

    /** Messages to one actor of another node. */
    private static final class Flow {
        /** How many are on the way or waiting for room, as far as is known here. */
        private long open;
        private final Waiters changed = new Waiters();
    }

    private final HashMap<RemoteRef, Flow> flows = new HashMap<>();
    /** For each node, how many of its messages to an actor got in that it was not told of yet. */
    private final TreeMap<NodeId, TreeMap<Long, Long>> intakes = new TreeMap<>();

    /** Those of {@code f} that are not on the way any more. */
    private void accepted(RemoteRef to, Flow f, long count, Worker by) {
        if (f == null || flows.get(to) != f) return;
        f.open = Math.max(0, f.open - count);
        // Whoever waits comes back, with a new one if need be.
        if (f.open == 0) flows.remove(to);
        f.changed.signalAll(by);
    }

    private void accept(NodeId from, long actor, long count, Worker by) {
        transport.send(this, from, message(Kind.ACCEPTED, e -> {
            e.writeLong(actor);
            e.writeLong(count);
        }), by);
    }

    private byte[] delivery(RemoteRef to, boolean counted, Object message) {
        return message(Kind.DELIVER, e -> {
            e.writeLong(to.getId());
            e.bool(counted);
            e.value(message);
        });
    }

    private void arrived(NodeId from, long to, boolean counted, Object message, Worker by) {
        Ref r = known.get(to);
        TreeMap<Long, Long> taken = intakes.get(from);
        if (r instanceof Actor a) a.deliver(message, by, !counted || taken == null ? null : w -> isIn(a, from, to, taken, w));
        else {
            if (r instanceof Ask a) a.answer(message, by);
            if (counted && taken != null) accept(from, to, 1, by);
        }
    }

    private synchronized void isIn(Actor a, NodeId from, long to, TreeMap<Long, Long> taken, Worker by) {
        if (intakes.get(from) != taken) return;   // the connection that it came by is gone
        long n = taken.getOrDefault(to, 0L) + 1;
        if (n >= a.bounded.window() / 4 || !known.containsKey(to)) {
            taken.remove(to);
            accept(from, to, n, by);
        } else taken.put(to, n);
    }

    // ---- Watching ----

    /** An actor on this node that watches one on another, or a fiber that waits for its answer. */
    final class Watch {
        private final long number;
        private final RemoteRef target;
        private final Actor by;
        private final Actor.Map to;
        private final Ask ask;
        private Member end;

        private Watch(long number, RemoteRef target, Actor by, Actor.Map to, Ask ask) {
            this.number = number;
            this.target = target;
            this.by = by;
            this.to = to;
            this.ask = ask;
        }

        void cancel(Worker w) {
            synchronized (ClusterNode.this) {
                if (watches.remove(number) != null && peers.contains(target.getNode()))
                    transport.send(ClusterNode.this, target.getNode(), message(Kind.UNWATCH, e -> e.writeLong(number)), w);
            }
        }
    }

    private final TreeMap<Long, Watch> watches = new TreeMap<>();
    private long watchCount;

    /** The same as {@link Actor#watchedBy}. */
    synchronized void watch(RemoteRef target, Actor by, Actor.Map to, Worker w) {
        Watch x = start(new Watch(++watchCount, target, by, to, null), w);
        if (!watches.containsKey(x.number)) return;
        x.end = new End(x::cancel);
        if (!by.listen(x.end)) x.cancel(w);
    }

    /** Tells {@code ask} if {@code target} ends. */
    synchronized Watch watch(RemoteRef target, Ask ask, Worker w) { return start(new Watch(++watchCount, target, null, null, ask), w); }

    private Watch start(Watch x, Worker w) {
        watches.put(x.number, x);
        NodeId at = x.target.getNode();
        if (at.equals(id)) tell(x.number, host.down(host.stopped()), true, w);
        else if (!peers.contains(at)) tell(x.number, host.down(nodeLost()), true, w);
        else transport.send(this, at, message(Kind.WATCH, e -> {
            e.writeLong(x.number);
            e.writeLong(x.target.getId());
            e.bool(x.ask != null);
        }), w);
        return x;
    }

    private Object nodeLost() { return host.data("NodeLost"); }

    private void tell(long watch, Object event, boolean last, Worker w) {
        Watch x = last ? watches.remove(watch) : watches.get(watch);
        if (x == null) return;
        if (x.ask != null) {
            if (last) x.ask.isGone(((DataV) event).get(0), w);
            return;
        }
        x.by.tell(event, x.to, w);
        if (last && x.end != null) x.by.ignore(x.end);
    }

    /** At an actor of this node, for a {@link Watch} of another. */
    private final class Watcher extends Member {
        private final NodeId from;
        /** Those of the connection that it came by. */
        private final TreeMap<Long, Watcher> all;
        private final long number;
        private final Actor target;
        /** For somebody who waits for an answer, and only wants to know if there will be none. */
        private final boolean quiet;

        Watcher(NodeId from, TreeMap<Long, Watcher> all, long number, Actor target, boolean quiet) {
            this.from = from;
            this.all = all;
            this.number = number;
            this.target = target;
            this.quiet = quiet;
        }

        @Override boolean watches() { return !quiet; }

        @Override void hear(Actor a, Actor.Sign sign, Worker w) {
            boolean last = sign == Actor.Sign.CLOSED;
            if (!last && quiet) return;
            byte[] m = event(number, last ? host.down(a.reason()) : host.restarted(), last);
            synchronized (ClusterNode.this) {
                if (all.get(number) != this || watchers.get(from) != all) return;
                if (last) all.remove(number);
                transport.send(ClusterNode.this, from, m, w);
            }
        }
    }

    /** Those that other nodes asked for, by the number that they gave them. */
    private final TreeMap<NodeId, TreeMap<Long, Watcher>> watchers = new TreeMap<>();

    private void watched(NodeId from, long number, long target, boolean quiet, Worker by) {
        TreeMap<Long, Watcher> all = watchers.get(from);
        if (all == null) return;
        Actor a = known.get(target) instanceof Actor x ? x : ended.get(target);
        if (a != null) {
            Watcher w = new Watcher(from, all, number, a, quiet);
            all.put(number, w);
            if (a.listen(w)) return;
            all.remove(number);
        }
        transport.send(this, from, event(number, host.down(a == null ? host.stopped() : a.reason()), true), by);
    }

    private byte[] event(long watch, Object event, boolean last) {
        byte[] sent = eventBytes(event);
        return message(Kind.WATCH_EVENT, e -> {
            e.writeLong(watch);
            e.bool(last);
            e.blob(sent);
        });
    }

    /** An actor can fail with a value that cannot be sent, but its watchers have to be told all the same. */
    private byte[] eventBytes(Object event) {
        try {
            Encoder e = new Encoder(this);
            e.value(event);
            byte[] all = e.toByteArray();
            if (all.length <= MAX_EVENT) return all;
        } catch (Panic e) {
            // The same.
        }
        Encoder e = new Encoder(this);
        e.value(host.down(host.data("Crashed", "it failed with a value that cannot be sent to another node: " + ValuesKt.brief(event, false, 1_000))));
        return e.toByteArray();
    }

    private Object eventOf(NodeId from, byte[] bytes) {
        try {
            return new Decoder(bytes, this).value();
        } catch (Undecodable e) {
            return host.down(host.data("Crashed", "it ended on " + from.getName() + ", which runs another version of the program: " + e.getMessage()));
        }
    }

    // ---- What nodes say to each other ----

    private enum Kind { DELIVER, WATCH, WATCH_EVENT, CLAIMED, RELEASED, JOINED, LEFT, SPAWN, SPAWNED, ACCEPTED, UNWATCH }
    private static final Kind[] KINDS = Kind.values();

    private byte[] message(Kind kind, Consumer<Encoder> write) {
        Encoder e = new Encoder(this);
        e.writeByte(kind.ordinal());
        write.accept(e);
        return e.toByteArray();
    }

    private void tellAll(byte[] m, Worker by) { for (NodeId p : peers) transport.send(this, p, m, by); }

    private static void write(Encoder e, Claim c) {
        e.name(c.name);
        e.ref(c.ref);
        e.writeLong(c.since);
    }

    private static Claim readClaim(Decoder d) { return new Claim(d.name(), d.ref(), d.readLong()); }

    private byte[] claimed(Claim c) { return message(Kind.CLAIMED, e -> write(e, c)); }

    private byte[] joined(ActorNameV group, RemoteRef ref) {
        return message(Kind.JOINED, e -> {
            e.name(group);
            e.ref(ref);
        });
    }

    /**
     * Handles a message, or says why it cannot and drops it. It counts only while the connection that it came through is the
     * {@code current} one, which is asked with the lock: {@link #peerLost} has forgotten all that came before.
     */
    void receive(NodeId from, byte[] message, BooleanSupplier current, Worker by) {
        try {
            Decoder d = new Decoder(message, this);
            int kind = d.readByte();
            if (kind >= KINDS.length) throw new Undecodable("a message of an unknown kind");
            // What takes long is read before the lock is taken.
            switch (KINDS[kind]) {
                case DELIVER -> {
                    long to = d.readLong();
                    boolean counted = d.bool();
                    Object m;
                    try {
                        m = d.value();
                    } catch (Undecodable e) {
                        if (counted) synchronized (this) { if (current.getAsBoolean() && peers.contains(from)) accept(from, to, 1, by); }
                        throw e;
                    }
                    synchronized (this) { if (current.getAsBoolean()) arrived(from, to, counted, m, by); }
                }
                case WATCH_EVENT -> {
                    long w = d.readLong();
                    boolean last = d.bool();
                    Object e = eventOf(from, d.blob());
                    synchronized (this) { if (current.getAsBoolean()) tell(w, e, last, by); }
                }
                case SPAWN -> spawnAsked(from, d, current, by);
                default -> { synchronized (this) { if (current.getAsBoolean()) apply(from, KINDS[kind], d, by); } }
            }
        } catch (Undecodable e) {
            host.report(name() + " dropped a message from " + from.getName() + ", which may run another version of the program: " + e.getMessage());
        }
    }

    private void apply(NodeId from, Kind kind, Decoder d, Worker by) {
        switch (kind) {
            case ACCEPTED -> {
                RemoteRef to = new RemoteRef(from, d.readLong(), "");
                accepted(to, flows.get(to), d.readLong(), by);
            }
            case WATCH -> watched(from, d.readLong(), d.readLong(), d.bool(), by);
            case UNWATCH -> {
                TreeMap<Long, Watcher> all = watchers.get(from);
                Watcher w = all == null ? null : all.remove(d.readLong());
                if (w != null) w.target.ignore(w);
            }
            case CLAIMED -> heardClaim(readClaim(d), by);
            case RELEASED -> claims.remove(readClaim(d));
            case JOINED -> groups.computeIfAbsent(d.name(), g -> new LinkedHashSet<>()).add(d.ref());
            case LEFT -> left(d.name(), d.ref());
            case SPAWNED -> {
                Answer to = requests.get(d.readLong());
                Object a;
                if (d.bool()) a = d.ref();
                else {
                    int problem = d.readByte();
                    if (problem >= SpawnProblem.values().length) throw new Undecodable("an unknown answer");
                    a = SpawnProblem.values()[problem];
                }
                if (to != null && to.from.equals(from)) to.give(a, by);
            }
            default -> throw new AssertionError(kind);
        }
    }

    // ---- Membership ----

    /** Whether it believes that a node of that name can be reached. */
    synchronized boolean knowsName(String name) {
        for (NodeId p : peers) if (p.getName().equals(name)) return true;
        return false;
    }

    synchronized void peerUp(NodeId p, Worker by) {
        if (!peers.add(p)) return;
        intakes.put(p, new TreeMap<>());
        watchers.put(p, new TreeMap<>());
        for (Claim c : holders.keySet()) transport.send(this, p, claimed(c), by);
        groups.forEach((g, ms) -> { for (RemoteRef m : ms) if (m.getNode().equals(id)) transport.send(this, p, joined(g, m), by); });
    }

    /** Messages to or from {@code p} may have been lost, so nothing it said counts any more. */
    synchronized void peerLost(NodeId p, Worker by) {
        if (!peers.remove(p)) return;
        intakes.remove(p);
        for (Watcher w : watchers.remove(p).values()) w.target.ignore(w);
        ArrayList<Flow> lost = new ArrayList<>();
        for (Iterator<Map.Entry<RemoteRef, Flow>> i = flows.entrySet().iterator(); i.hasNext(); ) {
            Map.Entry<RemoteRef, Flow> f = i.next();
            if (!f.getKey().getNode().equals(p)) continue;
            lost.add(f.getValue());
            i.remove();
        }
        for (Flow f : lost) f.changed.signalAll(by);
        claims.removeIf(c -> c.ref.getNode().equals(p));
        for (LinkedHashSet<RemoteRef> ms : groups.values()) ms.removeIf(m -> m.getNode().equals(p));
        groups.values().removeIf(LinkedHashSet::isEmpty);
        for (Answer a : requests.values()) if (a.from.equals(p)) a.give(SpawnProblem.UNREACHABLE, by);
        for (Watch w : List.copyOf(watches.values())) if (w.target.getNode().equals(p)) tell(w.number, host.down(nodeLost()), true, by);
    }

    /** Has started an actor for {@link #starter}, unless whoever owns it is over. */
    static Actor launch(Actor a, Worker by, Node handlers, Body body) {
        try {
            a.launch(by, null, handlers, body);
            return a;
        } catch (Unwind e) {
            return null;
        }
    }
}

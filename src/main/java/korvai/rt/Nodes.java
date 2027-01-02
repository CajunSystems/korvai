package korvai.rt;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.Predicate;
import korvai.Exit;
import korvai.Exploration;
import korvai.Pos;
import korvai.Unwind;
import kotlinx.collections.immutable.ExtensionsKt;

/** What runs on the nodes of a cluster. */
public final class Nodes {
    private Nodes() { }

    /** A program that runs as a node of its own: {@code start} joins the cluster and may block. */
    public static Body program(ClusterNode node, Callable<?> start, Body body) { return cx -> new Main(node, start, body).start(cx); }

    /**
     * The body of the outer one of two main actors. Actors that other nodes start belong to it, and the program is a runtime
     * inside of it, so they end once the program has.
     */
    private static final class Main extends Machine {
        private final ClusterNode node;
        private final Callable<?> start;
        private final Body body;

        Main(ClusterNode node, Callable<?> start, Body body) {
            this.node = node;
            this.start = start;
            this.body = body;
        }

        @Override Object go(Ctx cx, Object v, Exit x) {
            if (x != null) throw x;
            if (at == 0) {
                at = 1;
                Scheduler rt = cx.fiber.rt;
                Group group = cx.env.group();
                Node handlers = cx.env.handlers();
                Turn turn = cx.env.turn();
                node.starter = (e, arg, by) -> {
                    String name = e.getName();
                    Actor a = new Actor(rt, name.substring(name.lastIndexOf('.') + 1), group, null, Operations.mailbox(e.getMailbox()), node, node.meter);
                    a.turn = turn;
                    return ClusterNode.launch(a, by, handlers, c -> Code.force(((Fn) e.getBody()).enter1(c, arg, e.getPos()), c));
                };
                if (start != null) Blocking.callNow(cx, start);
                if (cx.unwinding) {
                    cx.push(this);
                    return null;
                }
            }
            if (at == 1) {
                at = 2;
                v = Regions.runtime(cx, body);
                if (cx.unwinding) {
                    cx.push(this);
                    return null;
                }
            }
            return v;
        }
    }

    /** What the nodes of a simulated cluster have come to. This is the body of the main actor of the run, which is on none of them. */
    static final class Simulated extends Machine {
        private final Sim sim;
        private final List<String> names;
        private final long storm;
        private final Fn body;
        private final Pos pos;
        private Env outer;
        private Fiber fiber;
        private Network network;
        private final HashMap<ClusterNode, Object> results = new HashMap<>();
        private final HashSet<ClusterNode> closed = new HashSet<>();
        private final HashMap<ClusterNode, Root> roots = new HashMap<>();
        private final ArrayList<Fiber> done = new ArrayList<>();
        private Exit failure;

        Simulated(Sim sim, List<String> names, long storm, Object body, Pos pos) {
            this.sim = sim;
            this.names = names;
            this.storm = storm;
            this.body = (Fn) body;
            this.pos = pos;
        }

        /** Something has happened that somebody may wait for. */
        void changed(Worker by) {
            for (Fiber f : done) f.wake(by);
            fiber.wake(by);
        }

        /** Whether nobody is left, if {@code isOver} says who has gone. */
        private boolean isLast(Predicate<ClusterNode> isOver) {
            return failure != null || !network.isStormy() && network.nodes().stream().allMatch(n -> !network.startsAgain(n) && (isOver.test(n) || network.isCrashed(n)));
        }

        /** What is to be in the report of a failure. */
        List<Exploration.Fault> faults() { return storm > 0 && network != null ? network.faults() : List.of(); }

        private final Wait end = new Wait() {
            @Override boolean ready() { return isLast(closed::contains); }
            @Override Object take(Ctx cx) { return null; }
        };

        @Override Object go(Ctx cx, Object v, Exit x) {
            if (at++ == 0) {
                outer = cx.env;
                fiber = cx.fiber;
                sim.cluster = this;
                network = new Network(sim, names, storm, this);
                network.start(cx.worker);
                // To be cancelled is to wait until the nodes are.
                cx.env = outer.masked(cx.fiber);
                return pause(cx, end);
            }
            cx.env = outer;
            if (x != null) throw x;
            if (failure != null) throw failure;
            cx.check();
            Host h = sim.host;
            return ExtensionsKt.toPersistentList(network.nodes().stream().map(n -> results.containsKey(n) ? h.some(results.get(n)) : h.none()).toList());
        }

        /** Another one has taken its place. */
        void forget(ClusterNode n) {
            results.remove(n);
            roots.remove(n);
            done.removeIf(f -> f.dropped);
        }

        boolean isCancelled() { return outer.region().cancelled; }

        /** Runs the body on {@code n}. */
        void launch(ClusterNode n, Worker by) {
            Root r = new Root(sim, n, n.meter) {
                @Override void over(Worker w) {
                    fail(exit());
                    closed.add(n);
                    changed(w);
                    network.ended(n);
                }
            };
            roots.put(n, r);
            n.meter.begins(r);
            r.turn = outer.turn();
            r.start(by, outer.region(), outer.handlers(), new Main(n, null, c -> new OnNode(n).start(c))::start);
        }

        /** Whether its body has returned, and it only waits for the others. */
        boolean hasReturned(ClusterNode n) { return results.containsKey(n); }

        void cancel(ClusterNode n, Worker by) { roots.get(n).region().cancel(by); }

        private void fail(Exit x) { if (failure == null && x != null && !(x instanceof Unwind)) failure = x; }

        Network network() { return network; }

        /** The body on one node, which stays until all of them have returned. */
        private final class OnNode extends Machine {
            private final ClusterNode node;
            OnNode(ClusterNode node) { this.node = node; }

            private final Wait all = new Wait() {
                @Override boolean ready() { return isLast(results::containsKey); }
                @Override Object take(Ctx cx) { return null; }
            };

            @Override Object go(Ctx cx, Object v, Exit x) {
                if (at == 0) {
                    at = 1;
                    try {
                        v = Code.call(cx, body, sim.host.data("Node", node.name()), pos);
                    } catch (Throwable t) {
                        x = Exits.of(Code.at(Exits.of(t), pos));
                    }
                    if (cx.unwinding) {
                        cx.push(this);
                        return null;
                    }
                }
                if (x != null) {
                    // It counts at once, before its actors have ended.
                    fail(x);
                    changed(cx.worker);
                    throw x;
                }
                if (at == 1) {
                    at = 2;
                    results.put(node, v);
                    done.add(cx.fiber);
                    changed(cx.worker);
                    // A process ends then.
                    return network.isStopping(node) ? null : pause(cx, all);
                }
                return null;
            }

            @Override public Pos pos() { return pos; }
        }
    }

    // ---- The effect Network ----

    private static Simulated cluster(Ctx cx) {
        Simulated c = cx.fiber.rt instanceof Sim s ? s.cluster : null;
        if (c == null) throw Exits.panic("this is not running in a simulated cluster");
        return c;
    }

    private static ClusterNode node(Simulated c, String name) {
        ClusterNode n = c.network.node(name);
        if (n == null) throw Exits.panic("there is no node '" + name + "'");
        return n;
    }

    static void partition(Ctx cx, String a, String b) {
        Simulated c = cluster(cx);
        c.network.partition(node(c, a), node(c, b));
    }

    static void heal(Ctx cx, String a, String b) {
        Simulated c = cluster(cx);
        c.network.heal(node(c, a), node(c, b), cx.worker);
    }

    private static final Wait NEVER = new Wait() {
        @Override boolean ready() { return false; }
        @Override Object take(Ctx cx) { throw new AssertionError(); }
    };

    /** Gives {@code v}, unless the caller is on that node. */
    static Object crash(Ctx cx, String name, Object v) {
        Simulated c = cluster(cx);
        ClusterNode n = node(c, name);
        c.network.crash(n, cx.worker);
        c.changed(cx.worker);
        return cx.fiber.dropped ? cx.pause(NEVER) : v;
    }

    /** A caller on that node goes on until it is cancelled. */
    static void stop(Ctx cx, String name) {
        Simulated c = cluster(cx);
        c.network.stop(node(c, name), cx.worker);
    }

    /** The same as {@link #crash}: a caller on that node is part of the one that is gone. */
    static Object restart(Ctx cx, String name, Object v) {
        Simulated c = cluster(cx);
        c.network.restart(node(c, name), cx.worker);
        c.changed(cx.worker);
        return cx.fiber.dropped ? cx.pause(NEVER) : v;
    }

    /** A caller on that node goes on when it does. */
    static Object freeze(Ctx cx, String name, long nanos, Object v) {
        Simulated c = cluster(cx);
        ClusterNode n = node(c, name);
        c.network.freeze(n, nanos);
        if (!c.network.isFrozen(n) || ClusterNode.of(cx) != n) return v;
        c.network.waits(n, cx.fiber);
        return cx.pause(new Wait() {
            @Override boolean ready() { return !c.network.isFrozen(n); }
            @Override Object take(Ctx x) { return v; }
        });
    }

    static void shiftClock(Ctx cx, String name, long by) {
        Simulated c = cluster(cx);
        c.network.shiftClock(node(c, name), by);
    }
}

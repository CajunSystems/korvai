package korvai.rt;

import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;
import korvai.ActorNameV;
import korvai.DataV;
import korvai.DurationV;
import korvai.EntryV;
import korvai.Exit;
import korvai.Failure;
import korvai.NodeId;
import korvai.Panic;
import korvai.Pos;
import korvai.RemoteRef;
import korvai.SpawnProblem;
import kotlin.Unit;
import kotlinx.collections.immutable.ExtensionsKt;

/**
 * The operations of the prelude's effects, by their names, which compiled code calls directly. Each does what it means by default,
 * unless the program has a handler for the effect around this.
 */
public final class Operations {
    private Operations() { }

    static Object perform(Ctx cx, String what, Pos pos, Body op) {
        cx.at = pos;
        try {
            return cx.point(what, pos) ? cx.defer(what, pos, op) : op.run(cx);
        } catch (Panic p) {
            throw (Panic) Code.at(p, pos);
        }
    }

    /** The program's handler for a built-in effect, or null. */
    private static Handler handler(Ctx cx, String effect) {
        Node n = cx.env.handlers();
        return n == null ? null : Node.find(n, effect);
    }

    private static Host host(Ctx cx) { return cx.fiber.rt.host; }
    private static long nanos(Object d) { return ((DurationV) d).getNanos(); }

    /** What an operation that pauses has to do with its result. */
    private interface Then { Object apply(Ctx cx, Object v); }

    private static Object then(Ctx cx, Object v, Pos pos, Then then) {
        if (!cx.unwinding) return then.apply(cx, v);
        cx.push(new Frame() {
            @Override public Object resume(Ctx cx, Object v) { return then.apply(cx, v); }
            @Override public Pos pos() { return pos; }
        });
        return null;
    }

    // ---- Fail ----

    public static Object fail(Ctx cx, Object error, Pos pos) {
        cx.check();
        throw failure(cx, error, pos);
    }

    /** For the handler that it goes to, or if there is none, what the fiber ends with. */
    static Exit failure(Ctx cx, Object error, Pos pos) {
        return failure(cx, error, pos, null);
    }

    /** The same for one that has come from another fiber, and has to go {@code past} a handler. */
    static Exit failure(Ctx cx, Object error, Pos pos, Object past) {
        Node n = cx.env.handlers();
        if (past != null && Node.has(n, (Node) past)) {
            if (Node.edgeBetween(n, (Node) past)) return new Failure(error, pos, past);
            n = ((Node) past).next;
        }
        Handler h = Node.ofFailure(n, error);
        return h == null ? new Failure(error, pos, Node.leftToPass(n, error)) : new Aborted(h, error, pos, cx.env.region());
    }

    // ---- Console, Clock and Random ----

    public static Object println(Ctx cx, Object s, Pos pos) {
        Handler h = handler(cx, "Console");
        if (h != null) return h.perform(cx, "println", pos, s);
        return perform(cx, "println", pos, c -> {
            c.check();
            host(c).println((String) s);
            return Unit.INSTANCE;
        });
    }

    public static Object readLine(Ctx cx, Pos pos) {
        Handler by = handler(cx, "Console");
        if (by != null) return by.perform(cx, "readLine", pos);
        Host h = host(cx);
        return perform(cx, "readLine", pos, c -> {
            if (c.fiber.rt instanceof Sim) throw Exits.panic("a deterministic run cannot read the terminal; handle Console");
            return Blocking.callNow(c, h::readLine);
        });
    }

    public static Object now(Ctx cx, Pos pos) {
        Handler h = handler(cx, "Clock");
        if (h != null) return h.perform(cx, "now", pos);
        return perform(cx, "now", pos, c -> {
            c.check();
            long now = Clocks.now(c);
            return host(c).data("Instant", Math.floorDiv(now, 1_000_000_000L), Math.floorMod(now, 1_000_000_000L));
        });
    }

    public static Object sleep(Ctx cx, Object d, Pos pos) {
        Handler h = handler(cx, "Clock");
        if (h != null) return h.perform(cx, "sleep", pos, d);
        return perform(cx, "sleep", pos, c -> Clocks.sleepNow(c, nanos(d)));
    }

    public static Object nextInt(Ctx cx, Object bound, Pos pos) {
        Handler h = handler(cx, "Random");
        if (h != null) return h.perform(cx, "nextInt", pos, bound);
        return perform(cx, "nextInt", pos, c -> {
            c.check();
            long b = (Long) bound;
            if (b <= 0) throw Exits.panic("the bound of nextInt must be positive");
            return c.fiber.rt.random(b);
        });
    }

    // ---- Shutdown ----

    public static Object waitForStop(Ctx cx, Pos pos) {
        Handler h = handler(cx, "Shutdown");
        if (h != null) return h.perform(cx, "waitForStop", pos);
        return perform(cx, "waitForStop", pos, c -> {
            if (c.fiber.rt instanceof Live l) return l.stop.await(c);
            ClusterNode n = c.env.actor().node;
            if (n == null) throw Exits.panic("nobody asks a deterministic run to end; handle Shutdown, or use a simulated cluster and stop(node)");
            return n.stop.await(c);
        });
    }

    // ---- Metrics ----

    public static Object count(Ctx cx, Object name, Object by, Pos pos) {
        Handler h = handler(cx, "Metrics");
        if (h != null) return h.perform(cx, "count", pos, name, by);
        return perform(cx, "count", pos, c -> {
            c.check();
            c.env.actor().meter.count((String) name, (Long) by);
            return Unit.INSTANCE;
        });
    }

    public static Object gauge(Ctx cx, Object name, Object value, Pos pos) {
        Handler h = handler(cx, "Metrics");
        if (h != null) return h.perform(cx, "gauge", pos, name, value);
        return perform(cx, "gauge", pos, c -> {
            c.check();
            c.env.actor().meter.gauge((String) name, (Long) value);
            return Unit.INSTANCE;
        });
    }

    public static Object metrics(Ctx cx, Pos pos) {
        Handler h = handler(cx, "Metrics");
        if (h != null) return h.perform(cx, "metrics", pos);
        return perform(cx, "metrics", pos, c -> {
            c.check();
            Host to = host(c);
            Object gauge = to.data("Gauge"), counter = to.data("Counter");
            java.util.ArrayList<Object> all = new java.util.ArrayList<>();
            c.env.actor().meter.each(c.worker.now(), (name, isGauge, value) -> all.add(to.data("Metric", name, isGauge ? gauge : counter, value)));
            return ExtensionsKt.toPersistentList(all);
        });
    }

    // ---- Env ----

    public static Object env(Ctx cx, Object name, Pos pos) {
        Handler h = handler(cx, "Env");
        return h != null ? h.perform(cx, "env", pos, name) : start(cx, "env", host -> host.env((String) name), pos);
    }

    public static Object args(Ctx cx, Pos pos) {
        Handler h = handler(cx, "Env");
        return h != null ? h.perform(cx, "args", pos) : start(cx, "args", Host::args, pos);
    }

    /** What the program was started with is not up to the seed either. */
    private static Object start(Ctx cx, String what, Function<Host, Object> of, Pos pos) {
        return perform(cx, what, pos, c -> {
            if (c.fiber.rt instanceof Sim) throw Exits.panic("a deterministic run cannot see what the program was started with; handle Env, as withEnv does");
            c.check();
            return of.apply(host(c));
        });
    }

    // ---- Files ----

    private static Object file(Ctx cx, String what, Pos pos, Object... args) {
        Handler h = handler(cx, "Files");
        return h != null ? h.perform(cx, what, pos, args) : disk(cx, what, pos, args);
    }

    /** Does it on the disk, whoever handles {@code Files}. */
    public static Object disk(Ctx cx, String what, Pos pos, Object... args) {
        return outside(cx, what, "a deterministic run cannot use the disk; handle Files, as withFilesInMemory does", h -> h.disk(what, args), pos);
    }

    /** Does something with the world outside that may take long. A deterministic run cannot, and says so with {@code refusal}. */
    private static Object outside(Ctx cx, String what, String refusal, Function<Host, Object> work, Pos pos) {
        Host h = host(cx);
        return perform(cx, what, pos, c -> {
            if (c.fiber.rt instanceof Sim) throw Exits.panic(refusal);
            c.check();
            return Blocking.callNow(c, new Foreign() {
                @Override public boolean blocks() { return true; }
                @Override public Object call() { return work.apply(h); }
                @Override public Object failure(Throwable t) { throw Ctx.sneaky(t); }
            }, pos);
        });
    }

    public static Object fileRead(Ctx cx, Object path, Pos pos) { return file(cx, "fileRead", pos, path); }
    public static Object fileWrite(Ctx cx, Object path, Object data, Object append, Pos pos) { return file(cx, "fileWrite", pos, path, data, append); }
    public static Object fileList(Ctx cx, Object path, Pos pos) { return file(cx, "fileList", pos, path); }
    public static Object fileStat(Ctx cx, Object path, Pos pos) { return file(cx, "fileStat", pos, path); }
    public static Object folderCreate(Ctx cx, Object path, Pos pos) { return file(cx, "folderCreate", pos, path); }
    public static Object fileDelete(Ctx cx, Object path, Pos pos) { return file(cx, "fileDelete", pos, path); }
    public static Object fileMove(Ctx cx, Object from, Object to, Pos pos) { return file(cx, "fileMove", pos, from, to); }

    public static Object fileSync(Ctx cx, Object path, Pos pos) {
        Handler h = handler(cx, "Sync");
        return h != null ? h.perform(cx, "fileSync", pos, path) : disk(cx, "fileSync", pos, path);
    }

    /** Nothing but {@code forAllPowerCuts} has such a disk, which the compiler says already. */
    public static Object simulatedDisk(Ctx cx, Pos pos) { return simulated(cx, "simulatedDisk", pos); }
    public static Object keepDisk(Ctx cx, Object disk, Pos pos) { return simulated(cx, "keepDisk", pos, disk); }

    private static Object simulated(Ctx cx, String what, Pos pos, Object... args) {
        Handler h = handler(cx, "SimulatedDisk");
        if (h == null) throw new Panic("the power can only be cut inside forAllPowerCuts", pos, List.of());
        return h.perform(cx, what, pos, args);
    }

    // ---- HTTP ----

    public static Object httpSend(Ctx cx, Object request, Pos pos) {
        Handler h = handler(cx, "Http");
        return h != null ? h.perform(cx, "httpSend", pos, request) : network(cx, pos, request);
    }

    /** Sends it over the network, whoever handles {@code Http}. */
    public static Object network(Ctx cx, Pos pos, Object... args) {
        return outside(cx, "httpSend", "a deterministic run cannot use the network; handle Http, as withHttpAnswers does", h -> h.http(args), pos);
    }

    // ---- Java ----

    /** Calls Java, on this thread if that does not block. A deterministic run cannot do it, and says so with {@code refusal}. */
    public static Object java(Ctx cx, String name, String refusal, Supplier<Foreign> prepare, Pos pos) {
        return perform(cx, name, pos, c -> {
            if (c.fiber.rt instanceof Sim) throw Exits.panic(refusal);
            c.check();
            Foreign f = prepare.get();
            if (f.blocks()) return Blocking.callNow(c, f, pos);
            try {
                return f.call();
            } catch (Throwable t) {
                throw failure(c, f.failure(t), pos);
            }
        });
    }

    // ---- Fiber ----

    public static Object fork(Ctx cx, Object body, Pos pos) {
        Handler h = handler(cx, "Fiber");
        if (h != null) return h.perform(cx, "fork", pos, body);
        return perform(cx, "fork", pos, c -> Forked.forkNow(c, Code.body(body, pos)));
    }

    public static Object join(Ctx cx, Object task, Pos pos) {
        Handler h = handler(cx, "Fiber");
        if (h != null) return h.perform(cx, "join", pos, task);
        // It can find only after a pause that there is no value.
        return then(cx, perform(cx, "join", pos, c -> ((Forked) task).joinNow(c, false)), pos, (c, v) -> v);
    }

    public static Object joinOption(Ctx cx, Object task, Pos pos) {
        Handler h = handler(cx, "Fiber");
        if (h != null) return h.perform(cx, "joinOption", pos, task);
        return then(cx, perform(cx, "joinOption", pos, c -> ((Forked) task).joinNow(c, true)), pos, (c, v) -> v == Forked.NONE ? host(c).none() : host(c).some(v));
    }

    public static Object cancel(Ctx cx, Object task, Pos pos) {
        Handler h = handler(cx, "Fiber");
        if (h != null) return h.perform(cx, "cancel", pos, task);
        return perform(cx, "cancel", pos, ((Forked) task)::cancelNow);
    }

    public static Object yield(Ctx cx, Pos pos) {
        Handler h = handler(cx, "Fiber");
        if (h != null) return h.perform(cx, "yield", pos);
        cx.budget = 0;
        return perform(cx, "yield", pos, Clocks::yielded);
    }

    // ---- Actor and Actors ----

    public static Object receive(Ctx cx, Pos pos) {
        Handler h = handler(cx, "Actor");
        if (h != null) return h.perform(cx, "receive", pos);
        return perform(cx, "receive", pos, Actors::receiveNow);
    }

    public static Object receiveWithin(Ctx cx, Object d, Pos pos) {
        Handler h = handler(cx, "Actor");
        if (h != null) return h.perform(cx, "receiveWithin", pos, d);
        return then(cx, perform(cx, "receiveWithin", pos, c -> Actors.receiveWithinNow(c, nanos(d))), pos, (c, m) -> m == Actor.NOTHING ? host(c).none() : host(c).some(m));
    }

    public static Object self(Ctx cx, Pos pos) {
        Handler h = handler(cx, "Actor");
        if (h != null) return h.perform(cx, "self", pos);
        return perform(cx, "self", pos, Actors::selfNow);
    }

    public static Object watch(Ctx cx, Object target, Object message, Pos pos) {
        Handler h = handler(cx, "Actor");
        if (h != null) return h.perform(cx, "watch", pos, target, message);
        return perform(cx, "watch", pos, c -> {
            RemoteRef far = ClusterNode.far((Recipient) target, c);
            Actor.Map to = (x, event) -> Code.callNow(x, message, event, pos);
            if (far != null) {
                c.check();
                ClusterNode.of(c).watch(far, c.env.actor(), to, c.worker);
                return Unit.INSTANCE;
            }
            if (!(target instanceof Actor a)) throw Exits.panic("this is where an answer goes, and not an actor that can be watched");
            return Actors.watchNow(c, a, to);
        });
    }

    public static Object send(Ctx cx, Object to, Object message, Pos pos) {
        Handler h = handler(cx, "Actors");
        if (h != null) return h.perform(cx, "send", pos, to, message);
        return perform(cx, "send", pos, c -> Actors.sendNow(c, (Recipient) to, message));
    }

    public static Object sendWithin(Ctx cx, Object to, Object message, Object d, Pos pos) {
        Handler h = handler(cx, "Actors");
        if (h != null) return h.perform(cx, "sendWithin", pos, to, message, d);
        return then(cx, perform(cx, "sendWithin", pos, c -> Actors.sendWithinNow(c, (Recipient) to, message, nanos(d))), pos, (c, sent) -> {
            if (sent == Boolean.TRUE) return Unit.INSTANCE;
            return fail(c, host(c).timeout(), pos);
        });
    }

    /** The prelude's function. */
    public static Object ask(Ctx cx, Object[] args, Pos pos) {
        Recipient to = (Recipient) args[0];
        Actor.Map request = (x, answer) -> Code.callNow(x, args[1], answer, pos);
        long nanos = nanos(args[2]);
        Handler h = handler(cx, "Actors");
        Object v = perform(cx, "ask", pos, h == null ? c -> Ask.ask(c, to, request, nanos)
            : c -> Ask.through(c, to, request, m -> x -> h.perform(x, "sendWithin", pos, to, m, args[2]), nanos));
        return then(cx, v, pos, (c, a) -> a instanceof AskError e ? fail(c, e.error(), pos) : a);
    }

    public static Object spawn(Ctx cx, Object name, Object body, Object mailbox, Pos pos) {
        Handler h = handler(cx, "Actors");
        if (h != null) return h.perform(cx, "spawn", pos, name, body, mailbox);
        return perform(cx, "spawn", pos, c -> spawn(c, name, body, Limit.of(mailbox), null, pos));
    }

    private static Object spawn(Ctx cx, Object name, Object body, Limit limit, Actor supervisor, Pos pos) {
        return Actors.spawnNow(cx, (String) name, Code.body(body, pos), limit == null ? 0 : limit.capacity, limit == null ? null : limit.onFull, supervisor);
    }

    /** What the prelude's {@code Bounded} says. */
    private record Limit(long capacity, OnFull onFull) {
        /** Null if there is none. */
        static Limit of(Object mailbox) {
            DataV m = (DataV) mailbox;
            if (m.getCtor().getArity() == 0) return null;
            long capacity = (Long) m.get(0);
            if (capacity < 1) throw Exits.panic("a mailbox needs a capacity of at least 1");
            return new Limit(capacity, switch (((DataV) m.get(1)).getCtor().getName()) {
                case "Block" -> OnFull.BLOCK;
                case "DropNewest" -> OnFull.DROP_NEWEST;
                default -> OnFull.DROP_OLDEST;
            });
        }
    }

    /** What an {@link EntryV} has as its mailbox. */
    public static Object limit(Object mailbox) { return Limit.of(mailbox); }

    /** The mailbox for that, or null if it has no limit. */
    static Bounded mailbox(Object limit) { return limit instanceof Limit l ? new Bounded((int) Math.min(l.capacity, Integer.MAX_VALUE), l.onFull) : null; }

    // ---- Cluster ----

    private interface OnNode { Object apply(ClusterNode n, Ctx cx); }

    private static Object onNode(Ctx cx, String what, Pos pos, OnNode op) {
        return perform(cx, what, pos, c -> {
            c.check();
            return op.apply(ClusterNode.of(c), c);
        });
    }

    private static Object node(Ctx cx, String name) { return host(cx).data("Node", name); }
    private static String name(Object node) { return (String) ((DataV) node).get(0); }

    public static Object node(Ctx cx, Pos pos) {
        Handler h = handler(cx, "Cluster");
        if (h != null) return h.perform(cx, "node", pos);
        return onNode(cx, "node", pos, (n, c) -> node(c, n.name()));
    }

    public static Object nodes(Ctx cx, Pos pos) {
        Handler h = handler(cx, "Cluster");
        if (h != null) return h.perform(cx, "nodes", pos);
        return onNode(cx, "nodes", pos, (n, c) -> ExtensionsKt.toPersistentList(n.reachable().stream().map(p -> node(c, p)).toList()));
    }

    public static Object lookup(Ctx cx, Object name, Pos pos) {
        Handler h = handler(cx, "Cluster");
        if (h != null) return h.perform(cx, "lookup", pos, name);
        return onNode(cx, "lookup", pos, (n, c) -> {
            Object found = n.lookup((ActorNameV) name);
            if (found == null) return host(c).data("NotFound");
            return found instanceof NodeId o ? host(c).data("OtherType", node(c, o.getName())) : host(c).data("Found", found);
        });
    }

    public static Object members(Ctx cx, Object group, Pos pos) {
        Handler h = handler(cx, "Cluster");
        if (h != null) return h.perform(cx, "members", pos, group);
        return onNode(cx, "members", pos, (n, c) -> ExtensionsKt.toPersistentList(n.members((ActorNameV) group)));
    }

    public static Object register(Ctx cx, Object name, Object lost, Pos pos) {
        Handler h = handler(cx, "Cluster");
        if (h != null) return h.perform(cx, "register", pos, name, lost);
        return onNode(cx, "register", pos, (n, c) -> n.register((ActorNameV) name, c.env.actor(), (x, winner) -> Code.callNow(x, lost, winner, pos), c.worker));
    }

    public static Object joinGroup(Ctx cx, Object group, Pos pos) {
        Handler h = handler(cx, "Cluster");
        if (h != null) return h.perform(cx, "joinGroup", pos, group);
        return onNode(cx, "joinGroup", pos, (n, c) -> {
            n.join((ActorNameV) group, c.env.actor(), c.worker);
            return Unit.INSTANCE;
        });
    }

    public static Object spawnOn(Ctx cx, Object node, Object entry, Object arg, Pos pos) {
        Handler h = handler(cx, "Cluster");
        if (h != null) return h.perform(cx, "spawnOn", pos, node, entry, arg);
        return then(cx, onNode(cx, "spawnOn", pos, (n, c) -> n.spawnOn(c, name(node), (EntryV) entry, arg)), pos,
            (c, v) -> v instanceof SpawnProblem p ? fail(c, host(c).data(p.getCtor()), pos) : v);
    }

    // ---- Network ----

    public static Object partition(Ctx cx, Object a, Object b, Pos pos) {
        Handler h = handler(cx, "Network");
        if (h != null) return h.perform(cx, "partition", pos, a, b);
        return perform(cx, "partition", pos, c -> {
            c.check();
            Nodes.partition(c, name(a), name(b));
            return Unit.INSTANCE;
        });
    }

    public static Object heal(Ctx cx, Object a, Object b, Pos pos) {
        Handler h = handler(cx, "Network");
        if (h != null) return h.perform(cx, "heal", pos, a, b);
        return perform(cx, "heal", pos, c -> {
            c.check();
            Nodes.heal(c, name(a), name(b));
            return Unit.INSTANCE;
        });
    }

    public static Object crash(Ctx cx, Object node, Pos pos) {
        Handler h = handler(cx, "Network");
        if (h != null) return h.perform(cx, "crash", pos, node);
        return perform(cx, "crash", pos, c -> {
            c.check();
            return Nodes.crash(c, name(node), Unit.INSTANCE);
        });
    }

    public static Object stop(Ctx cx, Object node, Pos pos) {
        Handler h = handler(cx, "Network");
        if (h != null) return h.perform(cx, "stop", pos, node);
        return perform(cx, "stop", pos, c -> {
            c.check();
            Nodes.stop(c, name(node));
            return Unit.INSTANCE;
        });
    }

    public static Object restart(Ctx cx, Object node, Pos pos) {
        Handler h = handler(cx, "Network");
        if (h != null) return h.perform(cx, "restart", pos, node);
        return perform(cx, "restart", pos, c -> {
            c.check();
            return Nodes.restart(c, name(node), Unit.INSTANCE);
        });
    }

    public static Object freeze(Ctx cx, Object node, Object d, Pos pos) {
        Handler h = handler(cx, "Network");
        if (h != null) return h.perform(cx, "freeze", pos, node, d);
        return perform(cx, "freeze", pos, c -> {
            c.check();
            return Nodes.freeze(c, name(node), nanos(d), Unit.INSTANCE);
        });
    }

    public static Object shiftClock(Ctx cx, Object node, Object by, Pos pos) {
        Handler h = handler(cx, "Network");
        if (h != null) return h.perform(cx, "shiftClock", pos, node, by);
        return perform(cx, "shiftClock", pos, c -> {
            c.check();
            Nodes.shiftClock(c, name(node), nanos(by));
            return Unit.INSTANCE;
        });
    }

    // ---- Supervision ----

    /** How to start a child. */
    private record Boot(Object start, Object decide, Limit limit) { }

    public static Object boot(Ctx cx, Object[] args, Pos pos) { return new Boot(args[0], args[1], Limit.of(args[2])); }
    public static Object decide(Ctx cx, Object[] args, Pos pos) { return Code.callNow(cx, ((Boot) args[0]).decide, args[1], pos); }

    public static Object startChild(Ctx cx, Object name, Object boot, Pos pos) {
        Handler h = handler(cx, "Supervision");
        if (h != null) return h.perform(cx, "startChild", pos, name, boot);
        Boot b = (Boot) boot;
        return perform(cx, "startChild", pos, c -> spawn(c, name, b.start, b.limit, c.env.actor(), pos));
    }

    public static Object haltChild(Ctx cx, Object child, Pos pos) {
        Handler h = handler(cx, "Supervision");
        if (h != null) return h.perform(cx, "haltChild", pos, child);
        return perform(cx, "haltChild", pos, c -> Actors.haltNow(c, (Actor) child));
    }

    public static Object restartChild(Ctx cx, Object child, Object boot, Pos pos) {
        Handler h = handler(cx, "Supervision");
        if (h != null) return h.perform(cx, "restartChild", pos, child, boot);
        return perform(cx, "restartChild", pos, c -> Actors.restartNow(c, (Actor) child, Code.body(((Boot) boot).start, pos)));
    }

    public static Object releaseChild(Ctx cx, Object child, Object reason, Pos pos) {
        Handler h = handler(cx, "Supervision");
        if (h != null) return h.perform(cx, "releaseChild", pos, child, reason);
        return perform(cx, "releaseChild", pos, c -> Actors.releaseNow(c, (Actor) child, reason));
    }

    public static Object uptime(Ctx cx, Pos pos) {
        Handler h = handler(cx, "Supervision");
        if (h != null) return h.perform(cx, "uptime", pos);
        return perform(cx, "uptime", pos, c -> {
            c.check();
            return new DurationV(c.worker.now());
        });
    }

    public static Object incarnation(Ctx cx, Object child, Pos pos) {
        Handler h = handler(cx, "Supervision");
        if (h != null) return h.perform(cx, "incarnation", pos, child);
        return perform(cx, "incarnation", pos, c -> {
            c.check();
            return ((Actor) child).incarnation();
        });
    }

    // ---- Gen. Their names in the prelude could not be those of methods ----

    public static Object genInt(Ctx cx, Object from, Object to, Pos pos) {
        Handler h = handler(cx, Handler.GEN);
        return h != null ? h.perform(cx, "int", pos, from, to) : Properties.nextInt(cx, from, to, pos);
    }

    public static Object genBool(Ctx cx, Pos pos) {
        Handler h = handler(cx, Handler.GEN);
        return h != null ? h.perform(cx, "bool", pos) : Properties.bool(cx, pos);
    }

    public static Object genOneOf(Ctx cx, Object all, Pos pos) {
        Handler h = handler(cx, Handler.GEN);
        return h != null ? h.perform(cx, "oneOf", pos, all) : Properties.oneOf(cx, all, pos);
    }

    public static Object genString(Ctx cx, Object max, Pos pos) {
        Handler h = handler(cx, Handler.GEN);
        return h != null ? h.perform(cx, "string", pos, max) : Properties.string(cx, max, pos);
    }

    public static Object genList(Ctx cx, Object max, Object item, Pos pos) {
        Handler h = handler(cx, Handler.GEN);
        return h != null ? h.perform(cx, "list", pos, max, item) : Properties.list(cx, max, item, pos);
    }

    // ---- Functions of the prelude ----

    public static Object race(Ctx cx, Object bodies, Pos pos) {
        List<Body> all = ((List<?>) bodies).stream().map(b -> Code.body(b, pos)).toList();
        if (all.isEmpty()) throw new Panic("race needs at least one function", pos, List.of());
        return Regions.race(cx, all);
    }

    public static Object timeLimit(Ctx cx, Object timer, Object body, Pos pos) {
        return then(cx, Regions.timeLimit(cx, Code.body(timer, pos), Code.body(body, pos)), pos, (c, v) -> v == Regions.TIME_UP ? host(c).none() : host(c).some(v));
    }

    // ---- Syntax ----

    public static Object tryFinally(Fn body, Fn cleanup, Ctx cx, Pos pos) { return Regions.tryFinally(cx, Code.body(body, pos), Code.body(cleanup, pos)); }
}

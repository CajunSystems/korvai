package korvai.rt;

import java.util.HashSet;
import java.util.List;
import java.util.function.Function;
import korvai.Decisions;
import korvai.Exit;
import korvai.Exploration;
import korvai.Failure;
import korvai.Killed;
import korvai.Panic;
import korvai.Pos;
import korvai.Unwind;
import kotlin.Unit;

/** {@code scope}, {@code race}, {@code timeout} and {@code finally}. */
public final class Regions {
    /** What {@link #timeLimit} gives if the time was up. */
    public static final Object TIME_UP = new Object();

    private Regions() { }

    /** How a region ended: with a result, or with the exit that came first. */
    private record End(Object result, Exit exit, /** That is one of the body, and not of a fiber. */ boolean isOwn) { }

    public static Object scope(Ctx cx, Body body) { return new Scope(body, null, Join.ALL, true, true).start(cx); }

    /** The first of {@code bodies} to end decides, however it ends. Each is a scope. */
    public static Object race(Ctx cx, List<Body> bodies) {
        if (bodies.isEmpty()) throw Exits.panic("race needs at least one function");
        return new Race(bodies).start(cx);
    }

    /** Runs {@code body} like a scope in this same fiber, unless {@code timer}, in one of its own, returns before it has ended. */
    public static Object timeLimit(Ctx cx, Body timer, Body body) { return new TimeLimit(timer, body).start(cx); }

    /** Runs {@code body} as the main actor of a runtime inside this one, and waits for it and all that it has started. */
    public static Object runtime(Ctx cx, Body body) { return new Inner(body).start(cx); }

    /** The same for a deterministic run, which this fiber runs by itself. */
    public static Object deterministic(Ctx cx, long seed, long maxSteps, Body body, Pos pos) { return run(cx, seed, maxSteps, sim -> body, pos); }

    /** The same for {@code body} on each of the nodes of a cluster, which are called {@code names}. */
    public static Object cluster(Ctx cx, long seed, long maxSteps, List<String> names, long storm, Object body, Pos pos) {
        if (names.isEmpty() || new HashSet<>(names).size() != names.size()) throw new Panic("a cluster needs one or more nodes with different names", pos, List.of());
        if (storm < 0) throw new Panic("a storm cannot last for less than no time", pos, List.of());
        return run(cx, seed, maxSteps, sim -> c -> new Nodes.Simulated(sim, names, storm, body, pos).start(c), pos);
    }

    private static Object run(Ctx cx, long seed, long maxSteps, Function<Sim, Body> body, Pos pos) {
        if (cx.fiber.rt instanceof Sim) throw new Panic("a deterministic run cannot start another one", pos, List.of());
        Exploration x = Node.inputs(cx.env.handlers());
        Sim sim = new Sim(cx.fiber.rt.host, seed, maxSteps, x == null ? new Decisions(false, null) : x.getDecisions());
        if (x != null && x.getTrace()) sim.trace();
        return new Deterministic(sim, x, body.apply(sim)).start(cx);
    }

    /** {@code cleanup} always runs, and cancelling does not interrupt it. */
    public static Object tryFinally(Ctx cx, Body body, Body cleanup) { return new Finally(body, cleanup).start(cx); }

    /** A body of the program, of which this counts the call. */
    static Object call(Ctx cx, Body body) {
        int depth = cx.depth;
        cx.depth = depth + 1;
        Object v = body.run(cx);
        cx.depth = depth;
        return v;
    }

    /** Goes on in the fiber's present region with how one inside it ended. */
    private static Object leave(Ctx cx, Object result, Exit exit) { return leave(cx, result, exit, false); }

    private static Object leave(Ctx cx, Object result, Exit exit, boolean isOwn) {
        // A bug counts even if nobody waits for the result any more. What has a place to go on has decided already. An error that nothing in
        // this fiber handles was there first, unless all of the fiber is cancelled.
        if (exit instanceof Panic || exit instanceof Left || isOwn && exit instanceof Failure && Left.isFurther(cx, exit, Left.cancelled(cx.env.region()))) throw exit;
        cx.check();
        // A task's failure becomes the scope's own, so handlers around the scope get to see it.
        if (exit instanceof Failure f) throw Operations.failure(cx, f.getError(), f.getPos(), f.getPast());
        if (exit != null) throw exit;
        return result;
    }

    /** How a body that has a result waits for its fibers. If it is cancelled then, that counts instead of the result. */
    private enum Join { ALL, /** Being cancelled does not count if there are none left. */ REST, /** Whatever still runs has nothing to do with the result. */ NONE }

    /**
     * Runs a body with a group of its own, and ends that before it gives an {@link End}: fibers first, then the actors, the
     * latest first. An actor's body is run in the same way, but there are no fibers in its group and its exit is its own.
     */
    static final class Scope extends Machine {
        private final Body body;
        /** Whose part this is, or null for the fiber's present region. */
        private final Region parent;
        private final Join join;
        /** Leave with the result at once, instead of giving an {@link End}. */
        private final boolean leaves;
        private final boolean isScope;
        private Env outer;
        Group group;
        private Object result;
        private Exit exit;

        private Scope(Body body, Region parent, Join join, boolean leaves, boolean isScope) {
            this.body = body;
            this.parent = parent;
            this.join = join;
            this.leaves = leaves;
            this.isScope = isScope;
        }

        /** For an actor, whose region and group {@link Ctx#env} has already. */
        static Scope ofActor(Body body) { return new Scope(body, null, Join.NONE, true, false); }

        @Override Object go(Ctx cx, Object v, Exit x) {
            int depth = cx.depth;
            for (;;) switch (at) {
                case 0 -> {
                    outer = cx.env;
                    if (isScope) {
                        Region r = new Region(parent == null ? outer.region() : parent, cx.fiber).link();
                        group = new Group(r, cx.fiber, true, outer.handlers());
                        cx.env = outer.in(r, group);
                    } else group = outer.group();
                    at = 1;
                    try {
                        v = call(cx, body);
                    } catch (Throwable t) {
                        x = Exits.of(t);
                    }
                    if (cx.unwinding) {
                        cx.push(this);
                        return null;
                    }
                }
                case 1 -> {   // the body has ended
                    // What is in the outer one of a time limit is no code of the program, and says itself what that has come to.
                    if (x instanceof Aborted a) throw isScope && join == Join.NONE ? a.keepWith(cx, this) : a.keep(cx, this);
                    if (x instanceof Killed) throw x;
                    cx.depth = depth;
                    result = v;
                    at = 2;
                    if (x != null || join == Join.NONE || join == Join.REST && group.isIdle()) continue;
                    if (group.region.cancelled) x = Left.cancelled(group.region);
                    else if (!group.isIdle()) return pause(cx, group.idle);
                }
                case 2 -> {   // so have its fibers, or it was cut off
                    at = 3;
                    exit = x;
                    x = null;
                    if (isScope && exit != null) {
                        // Before the others are cancelled, as what they fail with because of that comes second.
                        if (exit instanceof Unwind || !group.fail(exit, cx.worker)) group.region.cancel(cx.worker);
                    }
                    cx.env = cx.env.masked(cx.fiber);
                    if (!group.isIdle()) return pause(cx, group.idle);
                }
                case 3 -> {   // now the actors
                    if (x != null) {
                        // Nothing can cancel this, but a deterministic run may find that it would wait forever.
                        cx.env = outer;
                        throw x;
                    }
                    Member m = group.actors.first();
                    if (m == null) {
                        if (!group.actors.closeIfEmpty()) continue;
                        group.closed = true;
                        at = 4;
                        continue;
                    }
                    Actor a = ((Group.Owned) m).actor();
                    if (a == null) continue;   // it has just taken itself off the list
                    a.stop(cx.worker);
                    Wait w = a.until(Actor.Phase.CLOSED, cx.fiber);
                    if (w != null) return pause(cx, w);
                }
                default -> {
                    cx.env = outer;
                    if (!isScope) {
                        if (exit != null) throw exit;
                        return result;
                    }
                    group.region.close();
                    Exit first = group.outcome() instanceof Exit e ? e : exit;
                    if (exit != first) Group.unheard(cx.fiber.rt.host, exit);
                    return leaves ? leave(cx, result, first, first == exit) : new End(result, first, first == exit);
                }
            }
        }
    }

    /** What runs for somebody outside of the program, who can give it up, and whom its bugs are for. */
    interface Apart {
        /** Before it starts. To cancel {@code r} is to give it up. */
        void runs(Region r, Worker w);
        /** Can find that this is a bug too, by throwing a {@link Panic}. */
        void ended(Object result, Worker w);
        void crashed(Panic p, Worker w);
    }

    /** Runs {@code body} like a scope in this same fiber. If it panics or is given up, this goes on all the same. */
    static Object apart(Ctx cx, Body body, Apart by) { return new ApartFrom(body, by).start(cx); }

    private static final class ApartFrom extends Machine {
        private final Body body;
        private final Apart by;
        private Region limit;

        ApartFrom(Body body, Apart by) {
            this.body = body;
            this.by = by;
        }

        @Override Object go(Ctx cx, Object v, Exit x) {
            if (at++ == 0) {
                limit = new Region(cx.env.region(), cx.fiber).link();
                by.runs(limit, cx.worker);
                try {
                    v = new Scope(body, limit, Join.ALL, false, true).start(cx);
                } catch (Aborted a) {
                    x = a;
                }
                if (cx.unwinding) {
                    cx.push(this);
                    return null;
                }
            }
            if (x instanceof Aborted a) throw a.keepWith(cx, this);
            limit.close();
            if (x != null) throw x;
            End e = (End) v;
            if (e.exit() instanceof Panic p) by.crashed(p, cx.worker);
            else if (!(e.exit() instanceof Left l) || l.ends(cx.env.region())) {
                Object result = leave(cx, e.result(), e.exit(), e.isOwn());
                try {
                    by.ended(result, cx.worker);
                } catch (Panic p) {
                    by.crashed(p, cx.worker);
                }
            }
            return Unit.INSTANCE;
        }
    }

    private static final class Race extends Machine {
        private final Scope scope;

        Race(List<Body> bodies) {
            scope = new Scope(cx -> {
                for (Body b : bodies) Forked.forkNow(cx, c -> new Entrant(b).start(c));
                return null;
            }, null, Join.ALL, false, true);
        }

        @Override Object go(Ctx cx, Object v, Exit x) {
            if (at++ == 0) {
                v = scope.start(cx);
                if (cx.unwinding) {
                    cx.push(this);
                    return null;
                }
            }
            if (x != null) throw x;
            return scope.group.outcome() instanceof Group.Won w ? leave(cx, w.value(), null) : leave(cx, null, ((End) v).exit());
        }
    }

    private static final class Entrant extends Machine {
        private final Body body;
        Entrant(Body body) { this.body = body; }

        @Override Object go(Ctx cx, Object v, Exit x) {
            if (at++ == 0) {
                v = scope(cx, body);
                if (cx.unwinding) {
                    cx.push(this);
                    return null;
                }
            }
            if (x != null) throw x;
            cx.env.group().win(v, cx.worker);
            return null;
        }
    }

    /** The outer region is for the timer, and only the inner one is cancelled when the time is up. */
    private static final class TimeLimit extends Machine {
        private final Body timer, body;
        TimeLimit(Body timer, Body body) {
            this.timer = timer;
            this.body = body;
        }

        @Override Object go(Ctx cx, Object v, Exit x) {
            if (at++ == 0) {
                try {
                    v = new Scope(c -> new Limited().start(c), null, Join.NONE, false, true).start(cx);
                } catch (Aborted a) {
                    x = a;
                }
                if (cx.unwinding) {
                    cx.push(this);
                    return null;
                }
            }
            if (x instanceof Aborted a) throw a.keepWith(cx, this);
            if (x != null) throw x;
            End around = (End) v;
            if (around.exit() != null) return leave(cx, null, around.exit(), around.isOwn());
            End inside = (End) around.result();
            // Only the timer cancels the body and nothing around it. Any other exit is the body's own, whenever it came.
            return inside.exit() instanceof Left l && !l.ends(cx.env.region()) ? leave(cx, TIME_UP, null) : leave(cx, inside.result(), inside.exit(), inside.isOwn());
        }

        private final class Limited extends Machine {
            private Region limit;

            @Override Object go(Ctx cx, Object v, Exit x) {
                if (at++ == 0) {
                    limit = new Region(cx.env.region(), cx.fiber).link();
                    Forked.forkNow(cx, c -> new Alarm(limit).start(c));
                    // If it is done after all, a result is not thrown away: it may be a message that nobody else gets.
                    try {
                        v = new Scope(body, limit, Join.REST, false, true).start(cx);
                    } catch (Aborted a) {
                        x = a;
                    }
                    if (cx.unwinding) {
                        cx.push(this);
                        return null;
                    }
                }
                if (x instanceof Aborted a) throw a.keepWith(cx, this);
                limit.close();
                if (x != null) throw x;
                cx.env.group().region.cancel(cx.worker);
                return v;
            }
        }

        private final class Alarm extends Machine {
            private final Region limit;
            Alarm(Region limit) { this.limit = limit; }

            @Override Object go(Ctx cx, Object v, Exit x) {
                if (at++ == 0) {
                    call(cx, timer);
                    if (cx.unwinding) {
                        cx.push(this);
                        return null;
                    }
                }
                if (x != null) throw x;
                limit.cancel(cx.worker);
                return null;
            }
        }
    }

    private static final class Finally extends Machine {
        private final Body body, cleanup;
        private Env outer;
        private Object result;
        private Exit exit;

        Finally(Body body, Body cleanup) {
            this.body = body;
            this.cleanup = cleanup;
        }

        @Override Object go(Ctx cx, Object v, Exit x) {
            int depth = cx.depth;
            if (at == 0) {
                at = 1;
                outer = cx.env;
                try {
                    v = call(cx, body);
                } catch (Throwable t) {
                    x = Exits.of(t);
                }
                if (cx.unwinding) {
                    cx.push(this);
                    return null;
                }
            }
            // The clause comes first, whichever block this is in.
            if (x instanceof Aborted a) throw a.keep(cx, this);
            if (x instanceof Killed) throw x;
            if (at == 1) {
                at = 2;
                result = v;
                exit = x;
                x = null;
                cx.depth = depth;
                cx.env = outer.masked(cx.fiber);
                try {
                    call(cx, cleanup);
                } catch (Aborted a) {
                    waits();
                    throw a.keep(cx, this);
                } catch (Throwable t) {
                    x = Exits.of(t);
                }
                if (cx.unwinding) {
                    waits();
                    cx.push(this);
                    return null;
                }
            }
            cx.env = outer;
            cx.depth = depth;
            if (exit == null) {
                if (x != null) throw x;
                return result;
            }
            if (Left.isFurther(cx, x, exit)) throw x;
            // The first problem is the one that counts, but nobody else would hear of this one.
            if (x instanceof Panic || x instanceof Failure) {
                Host h = cx.fiber.rt.host;
                h.report("a 'finally' block crashed: " + h.describe(x));
            }
            throw exit;
        }

        /** The block goes on later, or a clause for its error comes first. */
        private void waits() {
            if (exit instanceof Left l) l.settle();
        }
    }

    /** Cancelling reaches the other runtime by its region, and this waits until that has ended. */
    private static final class Inner extends Machine {
        private final Body body;
        private Env outer;
        private Root root;

        Inner(Body body) { this.body = body; }

        @Override Object go(Ctx cx, Object v, Exit x) {
            if (at++ == 0) {
                cx.check();
                outer = cx.env;
                cx.env = outer.masked(cx.fiber);
                root = new Root(cx.fiber.rt, outer.actor().node, outer.actor().meter);
                root.turn = outer.turn();
                root.start(cx.worker, outer.region(), outer.handlers(), body);
                Wait w = root.until(Actor.Phase.CLOSED, cx.fiber);
                if (w != null) {
                    w.hidden = true;
                    return pause(cx, w);
                }
            }
            cx.env = outer;
            if (x != null) throw x;
            return leave(cx, root.value(), root.exit());
        }
    }

    private static final class Deterministic extends Machine {
        /** How many tasks to run before others get to see whether they want a turn. */
        private static final int SLICE = 128;

        private final Sim sim;
        /** Who wants to know what has happened, or null. */
        private final Exploration by;
        private final Body body;
        private Env outer;

        Deterministic(Sim sim, Exploration by, Body body) {
            this.sim = sim;
            this.by = by;
            this.body = body;
        }

        private final Wait answer = new Wait() {
            { hidden = true; }
            @Override boolean ready() { return !sim.isStuck(); }
            @Override Object take(Ctx cx) { return null; }
        };

        @Override Object go(Ctx cx, Object v, Exit x) {
            if (at++ == 0) {
                cx.check();
                outer = cx.env;
                cx.env = outer.masked(cx.fiber);
                sim.start(outer.handlers(), outer.turn(), body);
                sim.root().region().around(outer.region());
                // Its tasks need the whole stack.
                cx.push(this);
                return cx.goOn(null, null);
            }
            while (x == null) {
                sim.driver = cx.fiber;
                try {
                    if (sim.drive(SLICE, outer.region())) break;
                } catch (Throwable t) {
                    x = Exits.of(t);
                    break;
                }
                if (sim.isStuck()) return pause(cx, answer);
                if (cx.point()) {
                    cx.defer(c -> null);
                    cx.push(this);
                    return null;
                }
            }
            cx.env = outer;
            if (sim.events() != null) by.happened(sim.events(), sim.cluster == null ? List.of() : sim.cluster.faults());
            if (x != null) throw x;
            return leave(cx, sim.root().value(), sim.root().exit());
        }
    }
}

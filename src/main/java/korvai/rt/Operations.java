package korvai.rt;

import java.util.List;
import korvai.DataV;
import korvai.DurationV;
import korvai.Exit;
import korvai.Failure;
import korvai.Panic;
import korvai.Pos;
import kotlin.Unit;

/**
 * The operations of the prelude's effects, by their names: what they mean where no handler of the program changes that. Compiled
 * code calls these directly.
 */
public final class Operations {
    private Operations() { }

    private static Object perform(Ctx cx, Pos pos, Body op) {
        cx.at = pos;
        try {
            return cx.point() ? cx.defer(op) : op.run(cx);
        } catch (Panic p) {
            throw (Panic) Code.at(p, pos);
        }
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
        throw new Failure(error, pos);
    }

    // ---- Console, Clock and Random ----

    public static Object println(Ctx cx, Object s, Pos pos) {
        return perform(cx, pos, c -> {
            c.check();
            host(c).println((String) s);
            return Unit.INSTANCE;
        });
    }

    public static Object readLine(Ctx cx, Pos pos) {
        Host h = host(cx);
        return perform(cx, pos, c -> {
            if (c.fiber.rt instanceof Sim) throw Exits.panic("a deterministic run cannot read the terminal; handle Console");
            return Blocking.callNow(c, h::readLine);
        });
    }

    public static Object now(Ctx cx, Pos pos) {
        return perform(cx, pos, c -> {
            c.check();
            return new DurationV(Clocks.now(c));
        });
    }

    public static Object sleep(Ctx cx, Object d, Pos pos) { return perform(cx, pos, c -> Clocks.sleepNow(c, nanos(d))); }

    public static Object nextInt(Ctx cx, Object bound, Pos pos) {
        return perform(cx, pos, c -> {
            c.check();
            long b = (Long) bound;
            if (b <= 0) throw Exits.panic("the bound of nextInt must be positive");
            return c.fiber.rt.random(b);
        });
    }

    // ---- Fiber ----

    public static Object fork(Ctx cx, Object body, Pos pos) { return perform(cx, pos, c -> Forked.forkNow(c, Code.body(body, pos))); }

    public static Object join(Ctx cx, Object task, Pos pos) {
        // It can find only after a pause that there is no value.
        return then(cx, perform(cx, pos, c -> ((Forked) task).joinNow(c, false)), pos, (c, v) -> v);
    }

    public static Object joinOption(Ctx cx, Object task, Pos pos) {
        return then(cx, perform(cx, pos, c -> ((Forked) task).joinNow(c, true)), pos, (c, v) -> v == Forked.NONE ? host(c).none() : host(c).some(v));
    }

    public static Object cancel(Ctx cx, Object task, Pos pos) { return perform(cx, pos, ((Forked) task)::cancelNow); }
    public static Object yield(Ctx cx, Pos pos) { return Clocks.yield(cx); }

    // ---- Actor and Actors ----

    public static Object receive(Ctx cx, Pos pos) { return perform(cx, pos, Actors::receiveNow); }

    public static Object receiveWithin(Ctx cx, Object d, Pos pos) {
        return then(cx, perform(cx, pos, c -> Actors.receiveWithinNow(c, nanos(d))), pos, (c, m) -> m == Actor.NOTHING ? host(c).none() : host(c).some(m));
    }

    public static Object self(Ctx cx, Pos pos) { return Actors.self(cx); }

    public static Object watch(Ctx cx, Object target, Object message, Pos pos) {
        return perform(cx, pos, c -> {
            if (!(target instanceof Actor a)) throw Exits.panic("this is where an answer goes, and not an actor that can be watched");
            return Actors.watchNow(c, a, (x, event) -> Code.callNow(x, message, event, pos));
        });
    }

    public static Object send(Ctx cx, Object to, Object message, Pos pos) { return perform(cx, pos, c -> Actors.sendNow(c, (Ref) to, message)); }

    public static Object sendWithin(Ctx cx, Object to, Object message, Object d, Pos pos) {
        return then(cx, perform(cx, pos, c -> Actors.sendWithinNow(c, (Ref) to, message, nanos(d))), pos, (c, sent) -> {
            if (sent == Boolean.TRUE) return Unit.INSTANCE;
            return fail(c, host(c).timeout(), pos);
        });
    }

    /** The prelude's function. */
    public static Object ask(Ctx cx, Object[] args, Pos pos) {
        Object v = perform(cx, pos, c -> Ask.ask(c, (Ref) args[0], (x, answer) -> Code.callNow(x, args[1], answer, pos), nanos(args[2])));
        return then(cx, v, pos, (c, a) -> a instanceof AskError e ? fail(c, e.error(), pos) : a);
    }

    public static Object spawn(Ctx cx, Object name, Object body, Object mailbox, Pos pos) {
        return perform(cx, pos, c -> spawn(c, name, body, Limit.of(mailbox), null, pos));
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

    // ---- Supervision ----

    /** How to start a child. */
    private record Boot(Object start, Object decide, Limit limit) { }

    public static Object boot(Ctx cx, Object[] args, Pos pos) { return new Boot(args[0], args[1], Limit.of(args[2])); }
    public static Object decide(Ctx cx, Object[] args, Pos pos) { return Code.callNow(cx, ((Boot) args[0]).decide, args[1], pos); }

    public static Object startChild(Ctx cx, Object name, Object boot, Pos pos) {
        Boot b = (Boot) boot;
        return perform(cx, pos, c -> spawn(c, name, b.start, b.limit, c.env.actor(), pos));
    }

    public static Object haltChild(Ctx cx, Object child, Pos pos) { return perform(cx, pos, c -> Actors.haltNow(c, (Actor) child)); }
    public static Object restartChild(Ctx cx, Object child, Object boot, Pos pos) {
        return perform(cx, pos, c -> Actors.restartNow(c, (Actor) child, Code.body(((Boot) boot).start, pos)));
    }
    public static Object releaseChild(Ctx cx, Object child, Object reason, Pos pos) { return perform(cx, pos, c -> Actors.releaseNow(c, (Actor) child, reason)); }
    public static Object incarnation(Ctx cx, Object child, Pos pos) {
        return perform(cx, pos, c -> {
            c.check();
            return ((Actor) child).incarnation();
        });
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

    /**
     * {@code handle body() with Fail}, whose clause gets the error and cannot resume. {@code ret} gets the result, unless it is null.
     * May give a {@link TailCall}, since what they do comes after everything else here.
     */
    public static Object handleFail(Fn body, Fn clause, Fn ret, Ctx cx, Pos pos) { return new HandleFail(body, clause, ret, pos).start(cx); }

    private static final class HandleFail extends Machine {
        private final Fn body, clause, ret;
        private final Pos pos;

        HandleFail(Fn body, Fn clause, Fn ret, Pos pos) {
            this.body = body;
            this.clause = clause;
            this.ret = ret;
            this.pos = pos;
        }

        @Override Object go(Ctx cx, Object v, Exit x) {
            if (at++ == 0) {
                int depth = cx.depth;
                try {
                    v = Code.call(cx, body, pos);
                } catch (Throwable t) {
                    x = Exits.of(t);
                    cx.depth = depth;
                }
                if (cx.unwinding) {
                    cx.push(this);
                    return null;
                }
            }
            if (x instanceof Failure f) return clause.enter1(cx, f.getError(), pos);
            if (x != null) throw x;
            return ret == null ? v : ret.enter1(cx, v, pos);
        }

        @Override public Pos pos() { return pos; }
    }
}

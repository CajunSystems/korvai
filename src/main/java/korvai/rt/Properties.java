package korvai.rt;

import java.util.Iterator;
import java.util.List;
import korvai.Attempt;
import korvai.Exit;
import korvai.Exploration;
import korvai.Killed;
import korvai.Panic;
import korvai.Pos;
import korvai.Unwind;
import kotlin.Unit;

/**
 * {@code forAllSeeds} and {@code replay}, and the effect {@code Gen}. The {@link Exploration} that makes up the inputs is in a
 * {@link Node} around the body, so everything that is started in there finds it, also in a deterministic run.
 */
public final class Properties {
    private Properties() { }

    /** Runs {@code body} for each of {@code attempts}, which decides by how one ends what the next one is. */
    public static Object explore(Ctx cx, Iterator<Attempt> attempts, Object body, Pos pos) { return new Explore(attempts, (Fn) body, pos).start(cx); }

    private static final class Explore extends Machine {
        private final Iterator<Attempt> attempts;
        private final Fn body;
        private final Pos pos;
        private Env outer;
        private Attempt attempt;

        Explore(Iterator<Attempt> attempts, Fn body, Pos pos) {
            this.attempts = attempts;
            this.body = body;
            this.pos = pos;
        }

        @Override Object go(Ctx cx, Object v, Exit x) {
            if (outer == null) outer = cx.env;
            int depth = cx.depth;
            for (;;) {
                if (at == 1) {   // an attempt is over
                    at = 0;
                    cx.env = outer;
                    cx.depth = depth;
                    if (x instanceof Unwind || x instanceof Killed) throw x;
                    attempt.setExit(x);
                    x = null;
                    // A body that only computes would keep the others waiting.
                    if (!(cx.fiber.rt instanceof Sim) && cx.point()) {
                        cx.defer(c -> null);
                        cx.push(this);
                        return null;
                    }
                }
                if (x != null) throw x;
                cx.check();
                if (!attempts.hasNext()) return Unit.INSTANCE;
                attempt = attempts.next();
                at = 1;
                cx.env = outer.with(Node.inputs(outer.handlers(), attempt.getExploration()));
                try {
                    Code.call(cx, body, attempt.getSeed(), pos);
                } catch (Throwable t) {
                    x = (Exit) Code.at(Exits.of(t), pos);
                }
                if (cx.unwinding) {
                    cx.push(this);
                    return null;
                }
            }
        }

        @Override public Pos pos() { return pos; }
    }

    /** Runs {@code body}, and gives what went wrong as a text, or {@code None}. A failure in there goes no further. */
    public static Object attempt(Ctx cx, Object body, Pos pos) { return new Attempted((Fn) body, pos).start(cx); }

    private static final class Attempted extends Machine {
        private final Fn body;
        private final Pos pos;
        private Env outer;
        private int depth;

        Attempted(Fn body, Pos pos) {
            this.body = body;
            this.pos = pos;
        }

        @Override Object go(Ctx cx, Object v, Exit x) {
            if (at == 0) {
                cx.check();
                at = 1;
                // Somebody may try one after the other, and a body that only computes would keep the others waiting.
                if (!(cx.fiber.rt instanceof Sim) && cx.point()) {
                    cx.defer(c -> null);
                    cx.push(this);
                    return null;
                }
            }
            if (at == 1) {
                at = 2;
                outer = cx.env;
                depth = cx.depth;
                cx.env = outer.with(Node.keepingFailures(outer.handlers()));
                try {
                    Code.call(cx, body, pos);
                } catch (Throwable t) {
                    x = (Exit) Code.at(Exits.of(t), pos);
                }
                if (cx.unwinding) {
                    cx.push(this);
                    return null;
                }
            }
            cx.env = outer;
            cx.depth = depth;
            if (x instanceof Unwind || x instanceof Killed) throw x;
            // What a `finally` block fails with after that is of no interest.
            cx.check();
            Host host = cx.fiber.rt.host;
            return x == null ? host.none() : host.some(host.describe(x));
        }

        @Override public Pos pos() { return pos; }
    }

    private static Exploration inputs(Ctx cx, Pos pos) {
        cx.check();
        Exploration x = Node.inputs(cx.env.handlers());
        if (x == null) throw new Panic("Gen can only be used inside forAllSeeds or replay", pos, List.of());
        return x;
    }

    // ---- Gen. An input is nothing that others can see, so none of these is a point where they could go first ----

    static Object nextInt(Ctx cx, Object from, Object to, Pos pos) { return inputs(cx, pos).number((Long) from, (Long) to, pos); }
    static Object bool(Ctx cx, Pos pos) { return inputs(cx, pos).bool(pos); }
    static Object oneOf(Ctx cx, Object all, Pos pos) { return inputs(cx, pos).oneOf((List<?>) all, pos); }
    static Object string(Ctx cx, Object max, Pos pos) { return inputs(cx, pos).string((Long) max, pos); }
    static Object list(Ctx cx, Object max, Object item, Pos pos) { return new Items(inputs(cx, pos), (Long) max, (Fn) item, pos).start(cx); }

    private static final class Items extends Machine {
        private final Exploration inputs;
        private final Exploration.Items items;
        private final Fn item;
        private final Pos pos;
        private Env outer;

        Items(Exploration inputs, long max, Fn item, Pos pos) {
            this.inputs = inputs;
            items = inputs.new Items(max, pos);
            this.item = item;
            this.pos = pos;
        }

        @Override Object go(Ctx cx, Object v, Exit x) {
            if (at == 0) {
                at = 1;
                outer = cx.env;
                // What an item is made of is not an input of its own.
                cx.env = outer.with(Node.parts(outer.handlers(), inputs.parts()));
            } else if (x == null) items.add(v);
            try {
                if (x != null) throw x;
                while (items.more()) {
                    v = Code.call(cx, item, pos);
                    if (cx.unwinding) {
                        cx.push(this);
                        return null;
                    }
                    items.add(v);
                }
            } catch (Throwable t) {
                if (t instanceof Aborted a) throw a;   // which knows where to go on
                cx.env = outer;
                throw t;
            }
            cx.env = outer;
            return inputs.input(items.list(), pos);
        }

        @Override public Pos pos() { return pos; }
    }
}

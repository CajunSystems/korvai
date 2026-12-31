package korvai.rt;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import korvai.Exit;
import korvai.Pos;

/**
 * Runs something of the caller's inside of a function's own handlers, which are none of the caller's business: for some effects,
 * its operations go past them.
 */
public final class Past extends Machine {
    /**
     * Where a function's own handlers begin. With {@code inside}, {@code node} is the first of them, or else the one around them,
     * and they are not there yet.
     */
    private static final class Mark {
        final Node node;
        final boolean inside;
        /** What was found last, as a function often calls the same thing again and again. Fibers may share it, and then find it anew. */
        Last last;

        Mark(Node node, boolean inside) {
            this.node = node;
            this.inside = inside;
        }
    }

    /** {@code to} is {@code from} with the entry that goes past the handlers. */
    private record Last(Env from, String effects, Env to) { }

    /** For each text that is in a program. */
    private static final ConcurrentHashMap<String, Set<String>> SETS = new ConcurrentHashMap<>();

    private final Env inner;
    private final Fn body;
    private final Pos pos;
    private Env outer;

    private Past(Env inner, Fn body, Pos pos) {
        this.inner = inner;
        this.body = body;
        this.pos = pos;
    }

    public static Object mark(Ctx cx, Object inside) { return new Mark(cx.env.handlers(), (Boolean) inside); }

    /** {@code effects} are their names, with a {@code |} between. */
    public static Object run(Ctx cx, Object mark, Object effects, Object body, Pos pos) {
        Mark m = (Mark) mark;
        Env env = cx.env;
        Node first = env.handlers();
        if (first != null && first.isPast(m.node, m.inside, effects)) return Code.call(cx, (Fn) body, pos);
        Last last = m.last;
        if (last != null && last.from == env && last.effects == effects) return new Past(last.to, (Fn) body, pos).start(cx);
        Set<String> names = SETS.get(effects);
        if (names == null) names = SETS.computeIfAbsent((String) effects, e -> Set.of(e.split("\\|")));
        boolean any = false;
        for (Node n = first; n != null; n = n.next) {
            if (!m.inside && n == m.node) break;
            any |= n.isFor(names);
            if (m.inside ? n == m.node : n.origin == m.node) {
                if (!any) break;
                Env to = env.with(Node.past(first, n, names, (String) effects));
                // Of the first entry nothing can change that this looks at. Those behind it can go on somewhere else.
                if (n == first) m.last = new Last(env, (String) effects, to);
                return new Past(to, (Fn) body, pos).start(cx);
            }
        }
        return Code.call(cx, (Fn) body, pos);
    }

    @Override Object go(Ctx cx, Object v, Exit x) {
        if (at == 0) {
            at = 1;
            outer = cx.env;
            cx.env = inner;
            try {
                v = Code.call(cx, body, pos);
            } catch (Throwable t) {
                if (t instanceof Aborted a) throw a;   // which knows where to go on
                cx.env = outer;
                throw t;
            }
            if (cx.unwinding) {
                cx.push(this);
                return null;
            }
        } else if (x instanceof Aborted) throw x;
        cx.env = outer;
        if (x != null) throw x;
        return v;
    }

    @Override public Pos pos() { return pos; }
}

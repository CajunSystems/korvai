package korvai.rt;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.BinaryOperator;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import korvai.DataV;
import korvai.Exit;
import korvai.Operators;
import korvai.Pos;
import kotlin.Unit;
import kotlinx.collections.immutable.ExtensionsKt;
import kotlinx.collections.immutable.PersistentList;
import kotlinx.collections.immutable.PersistentMap;

/** The methods of lists that call a function for each item, which may pause. */
public final class Lists {
    private Lists() { }

    private abstract static class Loop extends Machine {
        private final Iterator<?> items;
        final Fn fn;
        private final Pos pos;
        Object item;

        Loop(Object items, Object fn, Pos pos) {
            this.items = ((List<?>) items).iterator();
            this.fn = (Fn) fn;
            this.pos = pos;
        }

        /** Takes what the function gave for {@link #item}, and says whether to go on. */
        abstract boolean took(Object v);
        abstract Object result();
        Object call(Ctx cx, Pos pos) { return Code.call(cx, fn, item, pos); }

        @Override final Object go(Ctx cx, Object v, Exit x) {
            if (x != null) throw x;
            if (at == 0) at = 1; else if (!took(v)) return result();
            while (items.hasNext()) {
                item = items.next();
                v = call(cx, pos);
                if (cx.unwinding) {
                    cx.push(this);
                    return null;
                }
                if (!took(v)) break;
            }
            return result();
        }

        @Override public Pos pos() { return pos; }
    }

    private static PersistentList.Builder<Object> builder() { return ExtensionsKt.persistentListOf().builder(); }

    /** The {@code problems} with a text of {@code f} for the error of each that is {@code mine}. */
    public static Object describe(
        Ctx cx, Object problems, Predicate<Object> mine, Object f, BinaryOperator<Object> with, UnaryOperator<Object> end, Pos pos
    ) {
        return new Loop(problems, f, pos) {
            private final PersistentList.Builder<Object> out = builder();
            @Override Object call(Ctx cx, Pos pos) { return mine.test(item) ? Code.call(cx, fn, ((DataV) item).get(1), pos) : null; }
            @Override boolean took(Object v) { return out.add(mine.test(item) ? with.apply(item, v) : item); }
            @Override Object result() { return end.apply(out.build()); }
        }.start(cx);
    }

    public static Object map(Ctx cx, Object xs, Object f, Pos pos) {
        return new Loop(xs, f, pos) {
            private final PersistentList.Builder<Object> out = builder();
            @Override boolean took(Object v) { return out.add(v); }
            @Override Object result() { return out.build(); }
        }.start(cx);
    }

    public static Object filter(Ctx cx, Object xs, Object f, Pos pos) {
        return new Loop(xs, f, pos) {
            private final PersistentList.Builder<Object> out = builder();
            @Override boolean took(Object v) {
                if ((Boolean) v) out.add(item);
                return true;
            }
            @Override Object result() { return out.build(); }
        }.start(cx);
    }

    public static Object flatMap(Ctx cx, Object xs, Object f, Pos pos) {
        return new Loop(xs, f, pos) {
            private final PersistentList.Builder<Object> out = builder();
            @Override boolean took(Object v) {
                out.addAll((List<?>) v);
                return true;
            }
            @Override Object result() { return out.build(); }
        }.start(cx);
    }

    /** Asks for each key once. */
    public static Object sortBy(Ctx cx, Object xs, Object f, Pos pos) {
        record Keyed(Object key, Object item) { }
        return new Loop(xs, f, pos) {
            private final ArrayList<Keyed> all = new ArrayList<>();
            @Override boolean took(Object v) { return all.add(new Keyed(v, item)); }
            @Override Object result() {
                all.sort((a, b) -> Operators.order(a.key, b.key));
                PersistentList.Builder<Object> out = builder();
                for (Keyed k : all) out.add(k.item);
                return out.build();
            }
        }.start(cx);
    }

    public static Object groupBy(Ctx cx, Object xs, Object f, Pos pos) {
        return new Loop(xs, f, pos) {
            private final LinkedHashMap<Object, PersistentList.Builder<Object>> groups = new LinkedHashMap<>();
            @Override boolean took(Object v) { return groups.computeIfAbsent(v, _ -> builder()).add(item); }
            @Override Object result() {
                PersistentMap.Builder<Object, Object> out = ExtensionsKt.persistentMapOf().builder();
                groups.forEach((k, g) -> out.put(k, g.build()));
                return out.build();
            }
        }.start(cx);
    }

    public static Object any(Ctx cx, Object xs, Object f, Pos pos) { return isSome(cx, xs, f, pos, true); }
    public static Object all(Ctx cx, Object xs, Object f, Pos pos) { return isSome(cx, xs, f, pos, false); }

    /** Looks for one for which the function gives {@code wanted}, and gives that if there is one. */
    private static Object isSome(Ctx cx, Object xs, Object f, Pos pos, boolean wanted) {
        return new Loop(xs, f, pos) {
            private boolean found;
            @Override boolean took(Object v) { return !(found = (Boolean) v == wanted); }
            @Override Object result() { return found == wanted; }
        }.start(cx);
    }

    public static Object find(Ctx cx, Object xs, Object f, Pos pos) {
        Host h = cx.fiber.rt.host;
        return new Loop(xs, f, pos) {
            private boolean found;
            @Override boolean took(Object v) { return !(found = (Boolean) v); }
            @Override Object result() { return found ? h.some(item) : h.none(); }
        }.start(cx);
    }

    public static Object forEach(Ctx cx, Object xs, Object f, Pos pos) {
        return new Loop(xs, f, pos) {
            @Override boolean took(Object v) { return true; }
            @Override Object result() { return Unit.INSTANCE; }
        }.start(cx);
    }

    public static Object fold(Ctx cx, Object xs, Object init, Object f, Pos pos) {
        return new Loop(xs, f, pos) {
            private Object sum = init;
            @Override Object call(Ctx cx, Pos pos) { return Code.call(cx, fn, sum, item, pos); }
            @Override boolean took(Object v) {
                sum = v;
                return true;
            }
            @Override Object result() { return sum; }
        }.start(cx);
    }

    /** One list of what all of {@code parts} give, for literals that are too long for one method. */
    public static Object concat(Fn[] parts, Ctx cx, Pos pos) {
        return new Loop(List.of(parts), null, pos) {
            private final PersistentList.Builder<Object> out = builder();
            @Override Object call(Ctx cx, Pos pos) { return Code.call(cx, (Fn) item, pos); }
            @Override boolean took(Object v) {
                out.addAll((List<?>) v);   // whose own result is false for an empty part
                return true;
            }
            @Override Object result() { return out.build(); }
        }.start(cx);
    }
}

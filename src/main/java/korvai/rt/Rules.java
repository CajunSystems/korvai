package korvai.rt;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import korvai.Exit;
import korvai.Panic;
import korvai.Pos;
import kotlinx.collections.immutable.ExtensionsKt;

/** Asks the rules of records. These are pure, but the interpreter leaves the stack in any function when that is full. */
public final class Rules {
    private Rules() { }

    /**
     * What {@code rules} give, each a list, of which {@code texts} has a line for each. A panic must not end more than the rule: often the fields
     * come from outside. It is a {@code problem} of its own, unless another rule is broken, as the one that panics may count on that.
     */
    public static Object broken(Ctx cx, String texts, List<?> rules, Function<String, Object> problem, Pos pos) {
        return new Machine() {
            private final List<Object> errors = new ArrayList<>(0), panics = new ArrayList<>(0);
            private int depth;

            @Override Object go(Ctx cx, Object v, Exit x) {
                if (at == 0) depth = cx.depth; else took(cx, v, x);
                while (at < rules.size()) {
                    Fn rule = (Fn) rules.get(at++);
                    v = null;
                    x = null;
                    try {
                        v = Code.call(cx, rule, pos);
                    } catch (Throwable t) {
                        x = Exits.of(t);
                    }
                    if (cx.unwinding) {
                        cx.push(this);
                        return null;
                    }
                    took(cx, v, x);
                }
                return ExtensionsKt.toPersistentList(errors.isEmpty() ? panics : errors);
            }

            private void took(Ctx cx, Object v, Exit x) {
                cx.depth = depth;
                if (x instanceof Panic p) panics.add(problem.apply(texts.split("\n")[at - 1] + ": " + p.getMsg()));
                else if (x != null) throw x;
                else errors.addAll((List<?>) v);
            }

            @Override public Pos pos() { return pos; }
        }.start(cx);
    }

    /** What to ask, one after the other. */
    public interface Questions {
        /** Goes on to the next one, and says whether there is any. */
        boolean next();
        Fn check();
        Object[] fields();

        /** Takes the errors of the rules that are broken. */
        void answer(List<?> broken);

        /** What it all comes to. */
        Object end(Ctx cx);
    }

    public static Object ask(Ctx cx, Questions qs, Pos pos) {
        return new Machine() {
            @Override Object go(Ctx cx, Object v, Exit x) {
                if (x != null) throw x;
                if (at == 0) at = 1; else qs.answer((List<?>) v);
                while (qs.next()) {
                    int depth = cx.depth;
                    cx.depth = depth + 1;
                    v = Code.force(qs.check().enter(cx, qs.fields(), pos), cx);
                    cx.depth = depth;
                    if (cx.unwinding) {
                        cx.push(this);
                        return null;
                    }
                    qs.answer((List<?>) v);
                }
                return qs.end(cx);
            }

            @Override public Pos pos() { return pos; }
        }.start(cx);
    }
}

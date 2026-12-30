package korvai.rt;

import java.util.List;
import korvai.Exit;
import korvai.Pos;

/** Asks the rules of the records in some JSON. These are pure, but the interpreter leaves the stack in any function when that is full. */
public final class Rules {
    private Rules() { }

    /** What to ask, one after the other. */
    public interface Questions {
        /** Goes on to the next one, and says whether there is any. */
        boolean next();
        Fn check();
        Object[] fields();

        /** Takes the answer: a list for each rule, with a message in it if that is broken. */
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

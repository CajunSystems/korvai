package korvai.rt;

import java.util.List;
import korvai.Panic;
import korvai.Pos;

/** What compiled code and the functions that it is given to need to call each other. */
public final class Code {
    private Code() { }

    /** For compiled code. */
    public static TailCall tailCall(Fn fn, Object[] args, Pos pos) { return new TailCall(fn, args, pos); }

    /** Makes the tail calls that {@code v} may stand for. If one pauses, whoever resumes it makes those that are left. */
    public static Object force(Object v, Ctx cx) {
        while (v instanceof TailCall t) v = t.fn().enter(cx, t.args(), t.pos());
        return v;
    }

    // ---- Calls by the runtime, which count for the depth of the stack ----

    static Object call(Ctx cx, Fn fn, Pos pos) {
        int depth = cx.depth;
        cx.depth = depth + 1;
        Object v = force(fn.enter0(cx, pos), cx);
        cx.depth = depth;
        return v;
    }

    static Object call(Ctx cx, Fn fn, Object a, Pos pos) {
        int depth = cx.depth;
        cx.depth = depth + 1;
        Object v = force(fn.enter1(cx, a, pos), cx);
        cx.depth = depth;
        return v;
    }

    static Object call(Ctx cx, Fn fn, Object a, Object b, Pos pos) {
        int depth = cx.depth;
        cx.depth = depth + 1;
        Object v = force(fn.enter2(cx, a, b, pos), cx);
        cx.depth = depth;
        return v;
    }

    /** Calls a function whose type says that it cannot pause, maybe for a fiber that has paused itself. */
    public static Object callNow(Ctx cx, Object fn, Object a, Pos pos) { return cx.aside((Fn) fn, a, pos); }

    public static Body body(Object fn, Pos pos) {
        Fn f = (Fn) fn;
        return cx -> force(f.enter0(cx, pos), cx);
    }

    /** The same for a function that takes {@code args}. */
    public static Body body(Fn fn, Object[] args, Pos pos) { return cx -> force(fn.enter(cx, args, pos), cx); }

    /** {@code t}, which says where it comes from if nothing has yet. The runtime itself does not know. */
    static Throwable at(Throwable t, Pos pos) { return t instanceof Panic p && p.getPos() == null && pos != null && !p.isReport() ? new Panic(p.getMsg(), pos, List.copyOf(p.getTrace())) : t; }
}

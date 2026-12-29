package korvai.rt;

import kotlin.Unit;

/** What fibers do with time. */
public final class Clocks {
    private Clocks() { }

    /** Nanoseconds since 1970, or since the start of a deterministic run. */
    public static long now(Ctx cx) { return cx.worker.date(); }

    public static Object sleep(Ctx cx, long nanos) { return cx.point() ? cx.defer(c -> sleepNow(c, nanos)) : sleepNow(cx, nanos); }

    static Object sleepNow(Ctx cx, long nanos) {
        cx.check();
        if (nanos <= 0) return Unit.INSTANCE;
        Sleep s = new Sleep(cx.fiber);
        s.arm(cx, nanos);
        return cx.pause(s);
    }

    private static final class Sleep extends Timer {
        Sleep(Fiber fiber) { super(fiber); }
        @Override boolean ready() { return due; }
        @Override Object take(Ctx cx) { return Unit.INSTANCE; }
        @Override void abandon(Ctx cx) { disarm(cx); }
    }

    /** Lets others go first in any case, if there are any. */
    public static Object yield(Ctx cx) {
        cx.budget = 0;
        if (cx.point()) return cx.defer(Clocks::yielded);
        return yielded(cx);
    }

    private static Object yielded(Ctx cx) {
        cx.check();
        return Unit.INSTANCE;
    }
}

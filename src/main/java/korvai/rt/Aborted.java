package korvai.rt;

import korvai.Pos;
import korvai.Unwind;

/**
 * A failure on its way to the handler that it is for, whose clause comes first. For everything in between this is the end, as if it
 * were cancelled. But what has to clean up only leaves itself here, and gets {@link Left} once the clause is over. Unlike
 * other operations {@code fail} is thrown, so that functions that can do no more than fail need no code for pauses.
 */
final class Aborted extends Unwind {
    final Handler to;
    final Object error;
    final Pos pos;
    /** Where it came from. */
    final Region region;
    /** What has to clean up, innermost first, and where the first of these is. */
    final Chain kept = new Chain();
    Env env;

    Aborted(Handler to, Object error, Pos pos, Region region) {
        this.to = to;
        this.error = error;
        this.pos = pos;
        this.region = region;
    }

    /** {@code f} goes on when the clause is over, as if what it has called had thrown {@link Left} then. */
    Aborted keep(Ctx cx, Frame f) {
        // What it has called was code of the program. That is gone, and what comes from further inside is not for `f`.
        if (!kept.isEmpty()) kept.push(new Gone(to.outer().region()));
        return keepWith(cx, f);
    }

    /** The same for what has called the last one directly, and gets what that comes to. */
    Aborted keepWith(Ctx cx, Frame f) {
        if (kept.isEmpty()) env = cx.env;
        kept.push(f);
        return this;
    }

    private static final class Gone extends Frame {
        private final Region to;
        Gone(Region to) { this.to = to; }

        @Override public Object resume(Ctx cx, Object v) { throw Left.to(to); }
    }
}

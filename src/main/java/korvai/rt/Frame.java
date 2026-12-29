package korvai.rt;

import korvai.Pos;

/**
 * What a paused function has to remember: its live locals, and the label of the call at which it paused. The compiler makes one
 * for each function that can pause; the runtime's own are {@link Machine}s.
 */
public abstract class Frame {
    /** Whoever called this one. */
    Frame next;

    /** Goes on after the call that paused, which came to {@code value}. */
    public abstract Object resume(Ctx cx, Object value);

    /** Goes on by throwing {@code t} from that call. Only a function that catches something has to do more than this. */
    public Object resumeThrow(Ctx cx, Throwable t) { throw Ctx.sneaky(t); }

    /** Where the call was that paused, or null. */
    public Pos pos() { return null; }
}

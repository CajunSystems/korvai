package spindle;

/**
 * What a paused function has to remember: its live locals and the label of the call at which it paused. The compiler would
 * make a subclass per pausable function, whose two methods jump to the label. Chained from the innermost function outwards.
 */
public abstract class Frame {
    Frame next;

    /** Goes on just after the call that paused, which came to {@code value}. */
    public abstract Object resume(Ctx cx, Object value);

    /** Goes on by throwing {@code t} from that call. Only functions with a {@code try} around a pausing call do more than this. */
    public Object resumeThrow(Ctx cx, Throwable t) { throw Ctx.sneaky(t); }
}

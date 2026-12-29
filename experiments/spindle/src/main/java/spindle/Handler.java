package spindle;

/**
 * An installed handler of one effect whose clauses do not end in {@code resume}, for operations performed in its own task.
 * An operation unwinds up to here, which saves the frames of the body in a {@link Resumption}. Then the clause runs.
 *
 * <p>A clause that goes on after {@code resume} is pausable code, so calling {@code resume} pauses it: its frames join
 * {@link #waiting}, and the body goes on from here. When the body is over its result goes to those frames, the latest first.
 * So neither the clauses nor the body are ever on top of each other.
 */
public abstract class Handler extends Frame {
    /** The clause for operation {@code op}. Pausable. */
    protected abstract Object clause(Ctx cx, int op, Object arg, Resumption resume);

    /** What the {@code handle} gives if the body returns {@code v}. Does not pause in this spike. */
    protected Object result(Object v) { return v; }

    /** The body. Pausable. */
    protected abstract Object body(Ctx cx);

    // The body is running, a clause is, or the body is being ended because a clause has not resumed it.
    private static final int BODY = 0, CLAUSE = 1, DISCARD = 2;

    private Handler outer;
    private boolean masked;   // around the handle
    private int state = BODY;

    // What the stack unwinds to here for: an operation, or the call of `resume` by a clause.
    private int op;
    private Object arg;
    private Resumption resuming;

    /** What the running clause may resume. */
    private Resumption current;
    /** The frames of clauses that wait for {@code resume} to return, the latest first. */
    private Frame waiting, lastWaiting;
    /** What the clause that did not resume came to. */
    private Object kept;
    private Throwable keptThrown;

    /** What {@code resume} is in a clause: the frames of the body, from the operation up to the handler. One object, no thread. */
    public static final class Resumption {
        private final Handler handler;
        private final Frame frames, last;
        private final Handler evidence;
        private final boolean masked;
        private boolean used;

        Resumption(Handler h, Frame frames, Frame last, Ctx cx) {
            handler = h;
            this.frames = frames;
            this.last = last;
            evidence = cx.evidence;
            masked = cx.masked;
        }

        /** {@code resume(v)}, not as a tail call. Pauses the clause. */
        public Object resume(Ctx cx, Object v) {
            if (used) throw new IllegalStateException("resume was called twice");
            if (handler.current != this) throw new IllegalStateException("resume was called after its handler clause returned");
            used = true;
            handler.resuming = this;
            handler.arg = v;
            cx.unwinding = true;
            cx.target = handler;
            return null;
        }
    }

    /** {@code handle body with this}. Pauses. */
    public final Object handle(Ctx cx) {
        outer = cx.evidence;
        masked = cx.masked;
        cx.evidence = this;
        int depth = cx.depth;
        Object v = null;
        Throwable thrown = null;
        try {
            v = body(cx);
        } catch (Throwable t) {
            thrown = t;
        }
        return drive(cx, v, thrown, depth);
    }

    /** Performs an operation of the effect that {@code h} handles. Pauses. */
    public static Object perform(Ctx cx, Handler h, int op, Object arg) {
        cx.check();
        h.op = op;
        h.arg = arg;
        cx.unwinding = true;
        cx.target = h;
        return null;
    }

    public static Handler evidence(Ctx cx, Class<? extends Handler> effect) {
        Handler h = cx.evidence;
        while (h != null && h.getClass() != effect) h = h.outer;
        if (h == null) throw new IllegalStateException("no handler");
        return h;
    }

    @Override public Object resume(Ctx cx, Object v) { return drive(cx, v, null, cx.depth); }
    @Override public Object resumeThrow(Ctx cx, Throwable t) { return drive(cx, null, t, cx.depth); }

    /** The body or a clause has come to {@code v} or {@code thrown}, or is unwinding. */
    private Object drive(Ctx cx, Object v, Throwable thrown, int depth) {
        for (;;) {
            if (cx.unwinding) {
                if (cx.target != this) {   // it is for someone further out
                    cx.push(this);
                    return null;
                }
                Frame last = cx.tail, frames = cx.take();
                Object a = arg;
                arg = null;
                if (resuming != null) {
                    // The clause called `resume`: it waits, and the body goes on.
                    Resumption r = resuming;
                    resuming = null;
                    current = null;
                    if (frames != null) {
                        last.next = waiting;
                        if (waiting == null) lastWaiting = last;
                        waiting = frames;
                    }
                    state = BODY;
                    cx.evidence = r.evidence;
                    cx.masked = r.masked;
                    thrown = null;
                    try {
                        v = cx.run(r.frames, r.last, a, null, depth);
                    } catch (Throwable t) {
                        thrown = t;
                    }
                    continue;
                }
                if (state == DISCARD) throw new UnsupportedOperationException("not in this spike: an operation in the cleanup of a body that is given up");
                current = new Resumption(this, frames, last, cx);
                state = CLAUSE;
                cx.evidence = outer;   // a clause is outside its handler
                cx.depth = depth;
                thrown = null;
                try {
                    v = clause(cx, op, a, current);
                } catch (Throwable t) {
                    thrown = t;
                }
                continue;
            }
            if (state == CLAUSE) {
                // The clause is over and has not resumed the body, so nobody will. Its cleanup runs before anything else.
                Resumption r = current;
                current = null;
                r.used = true;
                kept = v;
                keptThrown = thrown;
                state = DISCARD;
                cx.evidence = r.evidence;
                cx.masked = r.masked;
                try {
                    cx.run(r.frames, r.last, null, Ctx.Unwind.I, depth);
                } catch (Ctx.Unwind expected) {
                } catch (Throwable t) {
                    t.printStackTrace();
                }
                continue;
            }
            if (state == DISCARD) {
                v = kept;
                thrown = keptThrown;
            } else if (thrown == null) v = result(v);
            // The handler is done. All that is left are clauses that wait for what the body came to.
            cx.evidence = outer;
            cx.masked = masked;
            cx.depth = depth;
            Frame w = waiting;
            waiting = null;
            if (w != null) return cx.run(w, lastWaiting, v, thrown, depth);
            if (thrown != null) throw Ctx.sneaky(thrown);
            return v;
        }
    }
}

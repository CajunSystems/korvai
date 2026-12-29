package korvai.rt;

import korvai.Unwind;

/**
 * What code knows about the fiber that it runs in. There is one per fiber, which every function that can pause gets.
 *
 * <p>An operation that has to wait sets {@link #unwinding} and returns something meaningless. Each caller that sees this
 * {@link #push pushes} a frame with its locals and returns too, until the fiber has left the worker's stack. Nothing is
 * allocated unless that happens. Later the frames are resumed one after the other, the innermost first.
 */
public final class Ctx {
    /** So many calls may be nested on the stack before a function that can pause moves them to the heap. */
    static final int MAX_DEPTH = 2048;

    final Fiber fiber;
    /** Set before each poll. Code that remembers this over a pause, or asks for the current thread, gets the wrong one. */
    Worker worker;
    Env env;

    public boolean unwinding;
    /** Why it does: to wait for this, or to let others go first, or else because the stack is too deep. */
    Wait wait;
    boolean yields;

    /** Calls that are not tail calls, counted by the callers. */
    public int depth;
    /** Operations until others get a turn. */
    int budget;

    /** The frames, innermost first. Callers push theirs after their callees, so they go to the end. */
    private Frame head, tail;

    Ctx(Fiber fiber) { this.fiber = fiber; }

    public void push(Frame f) {
        if (head == null) head = f; else tail.next = f;
        tail = f;
    }

    // ---- Operations ----

    /** Before each operation: whether others have to go first. Then it has to be {@link #defer deferred}. */
    boolean point() { return --budget < 0 && worker.letOthers(this); }

    /** Performs {@code op} once it is this fiber's turn again. It must not come to another {@link #point}. */
    Object defer(Body op) {
        unwinding = true;
        yields = true;
        push(new Frame() {
            @Override public Object resume(Ctx cx, Object v) { return op.run(cx); }
        });
        return null;
    }

    void check() {
        if (env.region().cancelled) throw new Unwind();
    }

    Object pause(Wait w) {
        unwinding = true;
        wait = w;
        return null;
    }

    /** At the start of a function that can pause: whether it has to leave the stack first, with a frame that starts it again. */
    public boolean tooDeep() {
        if (depth <= MAX_DEPTH) return false;
        unwinding = true;
        return true;
    }

    // ---- For the fiber ----

    /**
     * Resumes all frames, each with what the one inside it came to. If one pauses, those not yet resumed go behind the frames
     * that it leaves, and this returns with {@link #unwinding} set. That takes the same time however many they are.
     */
    Object resume(Object value, Throwable thrown) {
        Frame f = head, last = tail;
        head = tail = null;
        while (f != null) {
            Frame next = f.next;
            f.next = null;
            depth = 0;
            try {
                value = thrown == null ? f.resume(this, value) : f.resumeThrow(this, thrown);
                thrown = null;
            } catch (Throwable t) {
                thrown = t;
            }
            if (unwinding) {
                assert thrown == null;
                if (next != null) {
                    push(next);
                    tail = last;
                }
                return null;
            }
            f = next;
        }
        if (thrown != null) throw sneaky(thrown);
        return value;
    }

    @SuppressWarnings("unchecked")
    static <T extends Throwable> RuntimeException sneaky(Throwable t) throws T { throw (T) t; }
}

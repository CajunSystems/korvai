package korvai.rt;

import korvai.Pos;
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
    static final int MAX_DEPTH = Integer.getInteger("korvai.rt.depth", 2048);
    /** For tests: pauses at every operation, also if nobody waits for a turn. */
    private static final boolean PAUSES = Boolean.getBoolean("korvai.rt.pauses");
    /** So many frames may be on the heap for one fiber. A recursion that goes deeper has most likely no end. */
    static final int MAX_FRAMES = 1 << 20;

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
    private int frames;
    /** Where the last operation was performed. */
    Pos at;

    Ctx(Fiber fiber) { this.fiber = fiber; }

    public void push(Frame f) {
        if (head == null) head = f; else tail.next = f;
        tail = f;
        frames++;
    }

    // ---- Operations ----

    /** Before each operation: whether others have to go first. Then it has to be {@link #defer deferred}. */
    boolean point() { return PAUSES || --budget < 0 && worker.letOthers(this); }

    /** Performs {@code op} once it is this fiber's turn again. It must not come to another {@link #point}. */
    Object defer(Body op) {
        unwinding = true;
        yields = true;
        Pos pos = at;
        push(new Frame() {
            @Override public Object resume(Ctx cx, Object v) { return op.run(cx); }
            @Override public Pos pos() { return pos; }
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
        int rest = frames;
        head = tail = null;
        frames = 0;
        while (f != null) {
            Frame next = f.next;
            f.next = null;
            rest--;
            depth = 0;
            try {
                value = thrown == null ? f.resume(this, value) : f.resumeThrow(this, Code.at(thrown, f.pos()));
                // What it leaves to its caller is made here, as that has paused too.
                value = Code.force(value, this);
                thrown = null;
            } catch (Throwable t) {
                thrown = Code.at(t, f.pos());
            }
            if (unwinding) {
                assert thrown == null;
                if (next != null) {
                    push(next);
                    tail = last;
                    frames += rest - 1;
                }
                return null;
            }
            f = next;
        }
        if (thrown != null) throw sneaky(thrown);
        return value;
    }

    /** Goes on after {@link #tooDeep}, now that the stack is empty. */
    Object deepen() {
        assert wait == null && !yields;
        unwinding = false;
        return resume(null, frames > MAX_FRAMES ? Exits.panic("stack overflow") : null);
    }

    /**
     * For a caller that cannot pause, of something that has left the stack because it was too deep: goes on with that here, where
     * it is not as deep. All frames there are belong to it, as those of whoever has paused before are with {@link #resume}.
     */
    public Object finish() {
        for (;;) {
            if (wait != null || yields) {
                wait = null;
                yields = unwinding = false;
                head = tail = null;
                frames = 0;
                throw new AssertionError("something paused that cannot do so by its type");
            }
            Object v = deepen();
            if (!unwinding) {
                depth = MAX_DEPTH / 2;   // nobody knows any more
                return v;
            }
        }
    }

    /**
     * Calls something that cannot pause by its type while the frames of the fiber may be waiting, as when it gets a message: the
     * call must not touch them.
     */
    Object aside(Fn fn, Object a, Pos pos) {
        boolean unwinding = this.unwinding, yields = this.yields;
        Wait wait = this.wait;
        Frame head = this.head, tail = this.tail;
        int frames = this.frames, depth = this.depth;
        this.unwinding = this.yields = false;
        this.wait = null;
        this.head = this.tail = null;
        this.frames = 0;
        if (unwinding) this.depth = 0;
        try {
            Object v = Code.force(fn.enter1(this, a, pos), this);
            return this.unwinding ? finish() : v;
        } finally {
            this.unwinding = unwinding;
            this.yields = yields;
            this.wait = wait;
            this.head = head;
            this.tail = tail;
            this.frames = frames;
            this.depth = depth;
        }
    }

    @SuppressWarnings("unchecked")
    static <T extends Throwable> RuntimeException sneaky(Throwable t) throws T { throw (T) t; }
}

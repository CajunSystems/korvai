package korvai.rt;

import korvai.Exit;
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
    static final boolean PAUSES = Boolean.getBoolean("korvai.rt.pauses");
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

    /** The frames. */
    Chain chain = new Chain();
    /** About how many have been added since they were last counted. */
    int grown;
    /** Unwinding only up to the {@code handle} of this one, for an operation. */
    Handler target;
    /** Unwinding only to go on with other frames, which get one of these. */
    private boolean goes;
    private Object goValue;
    private Throwable goThrown;
    /** {@link #wait} may be over already. */
    boolean again;
    /** Where the last operation was performed. */
    Pos at;

    Ctx(Fiber fiber) { this.fiber = fiber; }

    public void push(Frame f) { chain.push(f); }

    // ---- Operations ----

    /**
     * Before each operation: whether others have to go first. Then it has to be {@link #defer deferred}. {@code what} is an
     * {@code Op} or a name, for the report about a deterministic run, or null.
     */
    boolean point(Object what, Pos pos) {
        if (fiber.wanted || --budget < 0 && worker.letOthers(this, what, pos)) return true;
        if (!PAUSES) return false;
        worker.pausesAnyway(this, what);
        return true;
    }

    boolean point() { return point(null, null); }

    /** Performs {@code op} once it is this fiber's turn again. It must not come to another {@link #point}. */
    Object defer(Object what, Pos pos, Body op) {
        unwinding = true;
        yields = true;
        push(new Frame() {
            @Override public Object resume(Ctx cx, Object v) {
                cx.worker.performs(cx, what, pos);
                return op.run(cx);
            }
            @Override public Pos pos() { return pos; }
        });
        return null;
    }

    Object defer(Body op) { return defer(null, at, op); }

    void check() {
        if (env.region().cancelled) throw new Unwind();
    }

    Object pause(Wait w) {
        unwinding = true;
        wait = w;
        return null;
    }

    /** Waits for something that this fiber has waited for before. */
    Object waitAgain(Wait w) {
        again = true;
        return pause(w);
    }

    /** Leaves the body of {@code h}, which has been told the operation that this is for. */
    Object leaveFor(Handler h) {
        unwinding = true;
        target = h;
        return null;
    }

    /** Leaves the stack, and goes on with the first of the frames, as if what it waits for had come to this. */
    Object goOn(Object value, Throwable thrown) {
        unwinding = goes = true;
        goValue = value;
        goThrown = thrown;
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
     * that it leaves, and this returns with {@link #unwinding} set. That takes the same time however many they are. It may be set
     * before this too, for something that does not make the fiber wait.
     */
    Object run(Object value, Throwable thrown) {
        for (;;) {
            if (unwinding) {
                assert thrown == null;
                if (target != null) {
                    Handler h = target;
                    target = null;
                    h.left(chain.cut(h));
                    chain.pushFirst(h);
                } else if (goes) {
                    goes = false;
                    value = goValue;
                    thrown = goThrown;
                    goValue = goThrown = null;
                    Exit x = overflow();
                    if (x != null) thrown = x;
                } else return null;
                unwinding = false;
            }
            Frame f = chain.head, last = chain.tail;
            if (f == null) {
                if (thrown != null) throw sneaky(thrown);
                return value;
            }
            Frame next = f.next;
            f.next = null;
            chain.head = chain.tail = null;
            depth = 0;
            try {
                value = thrown == null ? f.resume(this, value) : f.resumeThrow(this, Code.at(thrown, f.pos()));
                // What it leaves to its caller is made here, as that has paused too.
                value = Code.force(value, this);
                thrown = null;
            } catch (Throwable t) {
                thrown = Code.at(t, f.pos());
            }
            // Otherwise a clause that ends in `resume` would leave one of these for each operation.
            if (unwinding && next instanceof Handler.End e && e.isSpent(fiber)) {
                Frame n = next.next;
                next.next = null;
                next = n;
            }
            if (next != null) chain.link(next, last);
        }
    }

    /**
     * After each time that the stack was left: null, or a panic to go on with if there are too many frames. It counts them only now
     * and then, as {@link #depth} says about how many have been added.
     */
    Exit overflow() {
        grown += depth;
        if (grown < MAX_FRAMES) return null;
        grown = 0;
        return chain.isLongerThan(MAX_FRAMES) ? Exits.panic("stack overflow") : null;
    }

    /**
     * For a caller that cannot pause, of something that has left the stack all the same, because it was too deep or for a handler:
     * goes on with that here. All frames there are belong to it, as those of whoever has paused before are with {@link #run}.
     */
    public Object finish() {
        for (Exit x = null;; ) {
            Object v = run(null, x);
            if (!unwinding) {
                depth = MAX_DEPTH / 2;   // nobody knows any more
                return v;
            }
            Wait w = wait;
            // An operation that is handled in here gives nobody a turn.
            yields = again = false;
            // Whoever runs in there may need a handler that is in there too.
            if (fiber.serveHere()) {
                unwinding = false;
                x = overflow();
                continue;
            }
            unwinding = false;
            wait = null;
            if (w != null) {
                if (!w.hidden) {
                    chain = new Chain();
                    throw new AssertionError("something paused that cannot do so by its type");
                }
                try {
                    wait = w;
                    worker.await(fiber, w);
                    if (!w.ready()) {
                        fiber.serveHere();
                        x = overflow();
                        continue;
                    }
                    wait = null;
                    w.take(this);
                } catch (Exit e) {
                    wait = null;
                    x = e;
                    continue;
                }
            }
            x = overflow();
        }
    }

    /**
     * Calls something that cannot pause by its type while the frames of the fiber may be waiting, as when it gets a message: the
     * call must not touch them.
     */
    Object aside(Fn fn, Object a, Pos pos) {
        boolean unwinding = this.unwinding, yields = this.yields, again = this.again;
        Wait wait = this.wait;
        Chain chain = this.chain;
        int depth = this.depth;
        this.unwinding = this.yields = this.again = false;
        this.wait = null;
        this.chain = new Chain();
        if (unwinding) this.depth = 0;
        try {
            Object v = Code.force(fn.enter1(this, a, pos), this);
            return this.unwinding ? finish() : v;
        } finally {
            this.unwinding = unwinding;
            this.yields = yields;
            this.again = again;
            this.wait = wait;
            this.chain = chain;
            this.depth = depth;
        }
    }

    @SuppressWarnings("unchecked")
    static <T extends Throwable> RuntimeException sneaky(Throwable t) throws T { throw (T) t; }
}

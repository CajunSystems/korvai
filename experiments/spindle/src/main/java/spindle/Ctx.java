package spindle;

/**
 * What compiled code knows about the task it runs in. There is one per task, passed to every pausable function.
 *
 * <p>Pausing: an operation that cannot complete sets {@link #unwinding} and returns a dummy. Every caller that sees the flag
 * {@link #push pushes} a frame and returns a dummy too, up to the task's base, or to the {@link Handler} that the operation
 * is for. Nothing is allocated unless that happens.
 */
public final class Ctx {
    /** Calls that may be nested on the JVM's stack before a pausable function moves them to the heap. */
    static final int MAX_DEPTH = 2048;

    final Coro task;
    /** Written by the scheduler before each poll. The only way to learn on which worker this runs. */
    Worker worker;

    public boolean unwinding;
    /** For whom the stack unwinds: a handler, or null for the task's base. */
    Handler target;
    /** What the pause at the base is for; null if it only moves a deep stack to the heap. */
    Wait wait;
    boolean yield;
    /**
     * The frames saved so far, innermost first. Callers push after their callees, so new frames go to the end, while resuming
     * starts at the head. That takes both ends, unlike what section 4.3 of the design says.
     */
    Frame head, tail;

    volatile boolean cancelled;
    public boolean masked;
    public int depth;
    int budget;
    /** The innermost handler here. Whoever changes it leaves a frame behind that restores it. */
    Handler evidence;

    Ctx(Coro task) { this.task = task; }

    public void push(Frame f) {
        if (head == null) head = f; else tail.next = f;
        tail = f;
    }

    /** Takes the frames up to {@link #tail}, which the caller has to read before this. */
    Frame take() {
        Frame f = head;
        head = tail = null;
        unwinding = false;
        return f;
    }

    /** At each effect operation. */
    void check() {
        if (cancelled && !masked) throw Unwind.I;
    }

    Object pause(Wait w) {
        unwinding = true;
        target = null;
        wait = w;
        return null;
    }

    /** At the start of a pausable function whose caller has counted it in {@link #depth}: whether it has to give up its stack first. */
    public boolean tooDeep() {
        if (depth <= MAX_DEPTH) return false;
        pause(null);
        return true;
    }

    /**
     * Resumes frames one after the other, each with what the one inside it came to. If one pauses again, the others join
     * the frames it has saved and this returns null with {@link #unwinding} set. That takes the same time however many
     * they are, as {@code last} is the last of them.
     */
    Object run(Frame f, Frame last, Object value, Throwable thrown, int depth) {
        while (f != null) {
            Frame next = f.next;
            f.next = null;   // it may be pushed again
            this.depth = depth;
            try {
                value = thrown == null ? f.resume(this, value) : f.resumeThrow(this, thrown);
                thrown = null;
            } catch (Throwable t) {
                assert !unwinding;
                thrown = t;
            }
            if (unwinding && target != null) {
                // After a pause the handler that this is for is not on the JVM's stack, but one of these frames.
                while (next != null && next != target) {
                    Frame n = next.next;
                    next.next = null;
                    push(next);
                    next = n;
                }
                if (next == null) return null;
                // It sees the flag, and takes the frames that have been pushed.
            } else if (unwinding) {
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
    public static <T extends Throwable> RuntimeException sneaky(Throwable t) throws T { throw (T) t; }

    /** The task was cancelled. Only cleanup sees this. */
    public static final class Unwind extends RuntimeException {
        static final Unwind I = new Unwind();
        private Unwind() { super(null, null, false, false); }
    }

    /** {@code fail(error)}. */
    public static final class Failure extends RuntimeException {
        public final Object error;
        public Failure(Object error) { super(String.valueOf(error), null, false, false); this.error = error; }
    }
}

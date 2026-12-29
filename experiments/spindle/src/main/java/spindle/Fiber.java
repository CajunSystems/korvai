package spindle;

import jdk.internal.vm.Continuation;
import jdk.internal.vm.ContinuationScope;

/**
 * A direct-style actor: its body is ordinary code that calls {@link #receive()}, as a Korvai actor's does,
 * run as a JDK continuation (what virtual threads are built on) that spindle schedules. When the mailbox is
 * empty, receive() yields the continuation and the task returns PENDING; a send wakes it like any task.
 * So this is a virtual thread with Tokio's scheduler instead of the JDK's ForkJoinPool.
 *
 * <p><b>Inside a fiber, send with {@link #send} and reply with {@link #complete}, never {@code tell()} or
 * {@code Oneshot.complete()}.</b> A fiber can yield on one worker and resume on another. The JIT assumes
 * {@code Thread.currentThread()} doesn't change within a compiled method (true for virtual threads, not for raw
 * continuations on platform threads), so once tell() is inlined into a fiber's loop it can push into the
 * previous worker's owner-only queue from the wrong thread and duplicate tasks. send() and complete() pass the
 * worker read from the heap after the last yield instead. A ThreadLocal has the same problem.
 *
 * <p>Needs {@code --add-exports java.base/jdk.internal.vm=ALL-UNNAMED}. Code in a fiber must not block the
 * thread (locks, sleep, I/O, Thread.yield): it runs on a spindle worker, and would block the whole worker.
 * Nor may it yield while holding a monitor, which pins the continuation.
 */
public abstract class Fiber<M> extends Task {
    static final ContinuationScope SCOPE = new ContinuationScope("spindle");

    private final Mailbox<M> mailbox = new Mailbox<>();
    private final Continuation cont = new Continuation(SCOPE, this::body);
    private int budget;
    private boolean yielded;

    protected Fiber(Spindle rt) { super(rt); }

    /** The actor's code, in direct style. It ends when this returns. */
    protected abstract void body();

    /** From outside any fiber. */
    public final void tell(M m) {
        mailbox.offer(m);
        wake();
    }

    /** Sends from inside this fiber's body. */
    protected final <T> void send(Fiber<T> to, T m) {
        to.mailbox.offer(m);
        to.wake(carrier);
    }

    /** Completes a Oneshot from inside this fiber's body. */
    protected final <T> void complete(Oneshot<T> o, T v) { o.complete(v, carrier); }

    /** The next message, suspending this fiber until one comes. */
    protected final M receive() {
        for (;;) {
            M m = mailbox.poll();
            if (m != null) {
                if (--budget < 0) {   // used up its turn: let others run first (Tokio's coop budget)
                    yielded = true;
                    Continuation.yield(SCOPE);
                }
                return m;
            }
            Continuation.yield(SCOPE);
        }
    }

    /** The value of `o`, suspending this fiber until it is there: `.await` on a future. */
    protected final <T> T await(Oneshot<T> o) {
        for (;;) {
            T v = o.poll(this);
            if (v != null) return v;
            Continuation.yield(SCOPE);
        }
    }

    @Override
    protected final Poll poll() {
        budget = Spindle.BUDGET;
        yielded = false;
        cont.run();
        if (cont.isDone()) return Poll.READY;
        return yielded ? Poll.YIELD : Poll.PENDING;
    }
}

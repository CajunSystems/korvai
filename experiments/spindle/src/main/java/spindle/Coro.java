package spindle;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * A fiber with a mailbox that runs compiled code: a task whose poll starts {@link #body}, or resumes the frames that it left
 * when it paused.
 */
public abstract class Coro extends Task implements Ref {
    private final Ctx cx = new Ctx(this);
    private final Mailbox<Object> mailbox = new Mailbox<>();
    private boolean started;
    private volatile boolean closed;

    /** Asks that want to hear if this actor ends, the latest first; {@link #CLOSED} once it has. See {@link #watch}. */
    @SuppressWarnings("unused")
    private volatile Ask askers;
    private int purgeAt = 64;
    private static final Ask CLOSED = new Ask(null);

    protected Coro(Spindle rt) { super(rt); }

    /** The function that it runs. Its result does not matter, but it may pause. */
    protected abstract void body(Ctx cx);

    /** Called on a worker when the body is over; {@code t} is null if it returned. */
    protected void ended(Throwable t) {
        if (t != null && !(t instanceof Ctx.Unwind)) t.printStackTrace();
    }

    /** From outside the runtime. */
    public final void tell(Object m) {
        if (closed) return;
        mailbox.offer(m);
        wake();
    }

    @Override public final void deliver(Object m, Ctx from) {
        if (closed) return;
        mailbox.offer(m);
        wake(from.worker);
    }

    public final void cancel() {
        cx.cancelled = true;
        wake();
    }

    @Override
    protected final Poll poll() {
        Ctx cx = this.cx;
        cx.worker = carrier;
        cx.budget = Spindle.BUDGET;
        Object value = null;
        Throwable thrown = null;
        Wait w = cx.wait;
        if (w != null) {
            if (cx.cancelled && !cx.masked) {
                w.abandon(cx);
                thrown = Ctx.Unwind.I;
            } else {
                try {
                    value = w.poll(cx);
                    if (value == Wait.PENDING) return Poll.PENDING;
                } catch (Throwable t) {
                    thrown = t;
                }
            }
            cx.wait = null;
        }
        try {
            if (started) {
                Frame last = cx.tail;
                cx.run(cx.take(), last, value, thrown, 0);
            } else {
                started = true;
                cx.depth = 0;
                body(cx);
            }
            while (cx.unwinding) {
                assert cx.target == null : "an operation went past its handler";
                if (cx.wait != null) {
                    cx.unwinding = false;   // the frames stay where they are
                    boolean y = cx.yield;
                    cx.yield = false;
                    return y ? Poll.YIELD : Poll.PENDING;
                }
                // The stack was too deep, and is empty now. Nobody else has to know, least of all a deterministic schedule.
                Frame last = cx.tail;
                cx.run(cx.take(), last, null, null, 0);
            }
            end(null);
        } catch (Throwable t) {
            end(t);
        }
        return Poll.READY;
    }

    private void end(Throwable t) {
        closed = true;
        for (Ask a = (Ask) ASKERS.getAndSet(this, CLOSED); a != null; a = a.nextAsker) a.gone(cx);
        ended(t);
    }

    // ---- What compiled code calls ----

    public static void send(Ctx cx, Ref to, Object m) {
        cx.check();
        to.deliver(m, cx);
    }

    /** Pauses. */
    public static Object receive(Ctx cx) {
        cx.check();
        Coro me = cx.task;
        if (--cx.budget < 0) cx.yield = true;
        else {
            Object m = me.mailbox.poll();
            if (m != null) return m;
        }
        return cx.pause(me.receiving);
    }

    private final Wait receiving = new Wait() {
        @Override Object poll(Ctx cx) {
            if (askers != null) purge();
            cx.budget--;
            Object m = mailbox.poll();
            return m == null ? PENDING : m;
        }
    };

    // ---- Who asks this actor ----

    /** False if this actor has ended. One CAS per ask; there is nothing to do when the answer comes. */
    boolean watch(Ask a) {
        for (;;) {
            Ask h = askers;
            if (h == CLOSED) return false;
            a.nextAsker = h;
            a.behind = h == null ? 0 : h.behind + 1;
            if (ASKERS.compareAndSet(this, h, a)) return true;
        }
    }

    /** Drops the asks that are over, once there are twice as many as were left the last time. Only this actor does that. */
    private void purge() {
        if (askers.behind < purgeAt) return;
        Ask a = (Ask) ASKERS.getAndSet(this, null), first = null, last = null;
        int n = 0;
        while (a != null) {
            Ask next = a.nextAsker;
            if (!a.over) {
                a.nextAsker = first;
                a.behind = n++;
                if (first == null) last = a;
                first = a;
            }
            a = next;
        }
        purgeAt = Math.max(64, 2 * n);
        // Others may have come in the meantime. Only this actor closes the list, so it is not closed.
        while (first != null) {
            Ask h = askers;
            last.nextAsker = h;
            first.behind = n + (h == null ? 0 : h.behind);
            if (ASKERS.compareAndSet(this, h, first)) return;
        }
    }

    private static final VarHandle ASKERS;
    static {
        try {
            ASKERS = MethodHandles.lookup().findVarHandle(Coro.class, "askers", Ask.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}

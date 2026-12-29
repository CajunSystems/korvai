package spindle;

/**
 * One {@code ask}: the reply address, what the asker waits for, its timer, and its place among those who want to hear if the
 * actor ends. One object for all four.
 */
public final class Ask extends Timers.Timer implements Ref {
    /** Compiled lambdas from a reply address to a message. */
    public interface Make { Object message(Ctx cx, Ref replyTo); }

    public enum Error { TIMED_OUT, GONE }

    private static final Object NONE = new Object();

    private final Coro task;
    private volatile Object value = NONE;
    private volatile boolean due, gone;
    /** The asker looks no more. */
    volatile boolean over;

    Ask nextAsker;
    /** How many are after this one in the list. */
    int behind;

    Ask(Coro task) { this.task = task; }

    /** Pauses. Fails with an {@link Error}. */
    public static Object ask(Ctx cx, Coro target, Make make, long nanos) {
        cx.check();
        Ask a = new Ask(cx.task);
        Object m = make.message(cx, a);
        if (!target.watch(a)) throw new Ctx.Failure(Error.GONE);
        target.deliver(m, cx);
        cx.worker.timers.arm(a, nanos);
        return cx.pause(a);
    }

    // Each of these writes its field and then reads the state of the task; the task writes its state and then reads the fields.

    @Override public void deliver(Object m, Ctx from) {
        if (over || value != NONE) return;
        value = m;
        task.wake(from.worker);
    }

    @Override void fire(Worker w) {
        due = true;
        task.wake(w);
    }

    void gone(Ctx from) {
        if (over) return;
        gone = true;
        task.wake(from.worker);
    }

    @Override Object poll(Ctx cx) {
        boolean g = gone;   // before the value: an actor that answers and ends has answered
        Object v = value;
        if (v == NONE && !g && !due) return PENDING;
        abandon(cx);
        if (v != NONE) return v;
        throw new Ctx.Failure(g ? Error.GONE : Error.TIMED_OUT);
    }

    @Override void abandon(Ctx cx) {
        over = true;
        disarm(cx.worker);
        if (value != NONE) value = null;   // it may stay in the actor's list for a while
    }
}

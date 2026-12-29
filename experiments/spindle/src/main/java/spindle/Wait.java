package spindle;

/** What a paused task waits for. A task may be woken for any reason, so it looks here whether the wait is over. */
public abstract class Wait {
    static final Object PENDING = new Object();

    /** The value, or {@link #PENDING}. May throw instead. */
    abstract Object poll(Ctx cx);

    /** The task was cancelled and will not look again. */
    void abandon(Ctx cx) {}
}

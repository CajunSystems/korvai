package spindle;

/**
 * A single-value channel, polled like a Rust future: {@link #poll(Task)} returns the value or registers
 * the task to be woken when it arrives. Values may not be null.
 */
public final class Oneshot<T> {
    private static final Object EMPTY = new Object();
    private volatile Object value = EMPTY;
    private volatile Task waiter;

    public void complete(T v) { complete(v, null); }

    void complete(T v, Worker from) {
        value = v;
        Task w = waiter;           // write value, then read waiter...
        if (w != null) w.wake(from);
    }

    /** The value, or null after registering {@code cx} to be woken. */
    @SuppressWarnings("unchecked")
    public T poll(Task cx) {
        Object v = value;
        if (v != EMPTY) return (T) v;
        waiter = cx;               // ...write waiter, then read value: one side always sees the other
        v = value;
        return v == EMPTY ? null : (T) v;
    }
}

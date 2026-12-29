package spindle;

/**
 * An actor is a task whose poll drains its mailbox: up to {@link Spindle#BUDGET} messages, then it yields
 * so one busy actor can't hog a worker (Tokio's coop budget).
 */
public abstract class Actor<M> extends Task {
    private final Mailbox<M> mailbox = new Mailbox<>();
    private boolean stopped;

    protected Actor(Spindle rt) { super(rt); }

    public final void tell(M m) {
        mailbox.offer(m);
        wake();
    }

    protected abstract void receive(M m);

    /** Ends the actor after the current message. Later messages are dropped. */
    protected final void stop() { stopped = true; }

    @Override
    protected final Poll poll() {
        for (int i = 0; i < Spindle.BUDGET; i++) {
            M m = mailbox.poll();
            if (m == null) return Poll.PENDING;
            receive(m);
            if (stopped) return Poll.READY;
        }
        return Poll.YIELD;
    }
}

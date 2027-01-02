package korvai.rt;

import java.util.ArrayDeque;
import kotlin.Unit;

/**
 * A mailbox that holds a limited number of messages. Those of the runtime itself are {@link Actor.Event}s, which always get in
 * and take up no room.
 *
 * <p>This is the one place that uses a lock, for a few instructions at a time and never while anybody is woken or pauses: to
 * drop the oldest message, a sender has to take out what only the receiver may take from a {@link Mailbox}.
 */
final class Bounded {
    static final Sender STUCK = new Sender(null, null, null, null);

    /** Hears that there was room for a message. */
    interface In { void isIn(Worker from); }

    private final int capacity;
    private final OnFull onFull;
    private final ArrayDeque<Object> queue = new ArrayDeque<>();
    /** Messages in the queue that take up room. */
    private int held;
    /** In the order in which they get in. Empty unless the mailbox is full. */
    private final ArrayDeque<Sender> senders = new ArrayDeque<>();
    private boolean closed;
    /** Whose it is. */
    Actor owner;

    Bounded(int capacity, OnFull onFull) {
        this.capacity = capacity;
        this.onFull = onFull;
    }

    /** A message for which there was no room. Its sender waits for that, unless it is null. */
    static final class Sender extends Timer {
        private final Bounded mailbox;
        private final Object message;
        /** Instead of a fiber that waits, or null. */
        private final In in;
        /** Whether its sender wants to know if this is {@link #done}. */
        boolean answers;
        private volatile boolean done;

        private Sender(Bounded mailbox, Fiber fiber, Object message, In in) {
            super(fiber);
            this.mailbox = mailbox;
            this.message = message;
            this.in = in;
        }

        private void done(Worker from) {
            done = true;
            if (fiber != null) fiber.wake(from);
            if (in != null) in.isIn(from);
        }

        @Override boolean ready() { return done || due; }

        @Override Object take(Ctx cx) {
            disarm(cx);
            if (!done) mailbox.giveUp(this);
            return answers ? (Object) done : Unit.INSTANCE;
        }

        @Override void abandon(Ctx cx) {
            disarm(cx);
            mailbox.giveUp(this);
        }
    }

    private synchronized void giveUp(Sender s) { if (!s.done) senders.remove(s); }

    /** Never held up. */
    synchronized void add(Actor.Event e) { if (!closed) queue.add(e); }

    /**
     * Null if the message is in or dropped, or else what it waits as, on behalf of {@code by}. If that is the {@code receiver},
     * it does not wait, and this is {@link #STUCK}. Asking first would not do, as others can fill the mailbox in between.
     */
    Sender offer(Object message, Fiber by, boolean receiver) { return offer(message, by, receiver, null); }

    synchronized Sender offer(Object message, Fiber by, boolean receiver, In in) {
        if (closed) return null;
        if (held == capacity) switch (onFull) {
            case BLOCK -> {
                if (receiver) return STUCK;
                Sender s = new Sender(this, by, message, in);
                senders.add(s);
                return s;
            }
            case DROP_NEWEST -> {
                owner.meter.dropped(owner);
                return null;
            }
            case DROP_OLDEST -> {
                owner.meter.dropped(owner);
                for (var i = queue.iterator(); i.hasNext(); ) if (!(i.next() instanceof Actor.Event)) {
                    i.remove();
                    held--;
                    break;
                }
            }
        }
        held++;
        queue.add(message);
        return null;
    }

    /** How many messages of one other node may be on their way to this at once, or 0 if nobody waits for room. */
    long window() { return onFull == OnFull.BLOCK ? Math.min(capacity, ClusterNode.WINDOW) : 0; }

    synchronized boolean isEmpty() { return queue.isEmpty(); }
    /** Those who wait for room are not counted. */
    synchronized long length() { return queue.size(); }

    /** The next message, or null. */
    Object poll(Worker w) {
        Object m;
        Sender s = null;
        synchronized (this) {
            m = queue.poll();
            if (m != null && !(m instanceof Actor.Event)) {
                held--;
                s = senders.poll();
                if (s != null) {
                    held++;
                    queue.add(s.message);
                    s.done = true;   // here, or it could give up although its message is in
                }
            }
        }
        if (s != null) s.done(w);
        return m;
    }

    /** Drops all messages, and those that come later. */
    void close(Worker w) {
        Sender[] waiting;
        synchronized (this) {
            closed = true;
            queue.clear();
            waiting = senders.toArray(new Sender[0]);
            senders.clear();
            for (Sender s : waiting) s.done = true;
        }
        for (Sender s : waiting) s.done(w);
    }
}

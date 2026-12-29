package korvai.rt;

import java.util.ArrayDeque;

/**
 * A mailbox that holds a limited number of messages. Those of the runtime itself are {@link Actor.Event}s, which always get in
 * and take up no room.
 *
 * <p>This is the one place that uses a lock, for a few instructions at a time and never while anybody is woken or pauses: to
 * drop the oldest message, a sender has to take out what only the receiver may take from a {@link Mailbox}.
 */
final class Bounded {
    private final int capacity;
    private final OnFull onFull;
    private final ArrayDeque<Object> queue = new ArrayDeque<>();
    /** Messages in the queue that take up room. */
    private int held;
    /** In the order in which they get in. Empty unless the mailbox is full. */
    private final ArrayDeque<Sender> senders = new ArrayDeque<>();
    private boolean closed;

    Bounded(int capacity, OnFull onFull) {
        this.capacity = capacity;
        this.onFull = onFull;
    }

    /** A message for which there was no room. Its sender waits for that, unless it is null. */
    final class Sender extends Timer {
        private final Object message;
        /** Whether its sender wants to know if this is {@link #done}. */
        boolean answers;
        private volatile boolean done;

        private Sender(Fiber fiber, Object message) {
            super(fiber);
            this.message = message;
        }

        private void done(Worker from) {
            done = true;
            if (fiber != null) fiber.wake(from);
        }

        @Override boolean ready() { return done || due; }

        @Override Object take(Ctx cx) {
            disarm(cx);
            if (!done) giveUp(this);
            return answers ? done : null;
        }

        @Override void abandon(Ctx cx) {
            disarm(cx);
            giveUp(this);
        }
    }

    private synchronized void giveUp(Sender s) { if (!s.done) senders.remove(s); }

    /** Never held up. */
    synchronized void add(Actor.Event e) { if (!closed) queue.add(e); }

    /** Null if the message is in or dropped, or else what it waits as, on behalf of {@code by}. */
    synchronized Sender offer(Object message, Fiber by) {
        if (closed) return null;
        if (held == capacity) switch (onFull) {
            case BLOCK -> {
                Sender s = new Sender(by, message);
                senders.add(s);
                return s;
            }
            case DROP_NEWEST -> { return null; }
            case DROP_OLDEST -> {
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

    /** Whether a sender would have to wait. */
    synchronized boolean blocks() { return onFull == OnFull.BLOCK && !closed && held == capacity; }

    synchronized boolean isEmpty() { return queue.isEmpty(); }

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

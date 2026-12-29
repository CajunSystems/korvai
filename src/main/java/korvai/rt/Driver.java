package korvai.rt;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.SelectableChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Waits for sockets. As in Tokio, no thread is there only for that: a worker without work waits here instead of parking, if no other
 * does. While all are busy they look in here now and then, and so does {@link Monitor}. There is one only in a program that uses sockets.
 */
final class Driver {
    /** What has a socket. */
    interface Source {
        /** It is ready for one of {@code ops}, which it is not told again before it asks with {@link #want}. */
        void ready(int ops, Worker by);
    }

    private final Selector selector;
    private final AtomicBoolean held = new AtomicBoolean();
    private volatile boolean waiting;

    Driver() {
        try {
            selector = Selector.open();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Whether the caller is the one who may {@link #poll} from now on, until it calls {@link #release}. */
    boolean take() { return !held.get() && held.compareAndSet(false, true); }
    void release() { held.set(false); }
    boolean isTaken() { return held.get(); }

    /** Wakes those whose sockets are ready. Without any it waits for up to {@code nanos}, or for good if that is negative. */
    void poll(Worker by, long nanos) {
        try {
            if (nanos == 0) selector.selectNow(k -> ready(k, by));
            else {
                waiting = true;
                // Rounded up, as a timer may be late but never early.
                selector.select(k -> ready(k, by), nanos < 0 ? 0 : (nanos + 999_999) / 1_000_000);
            }
        } catch (ClosedSelectorException e) {
            // The runtime has been shut down.
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            waiting = false;
        }
    }

    private static void ready(SelectionKey k, Worker by) {
        int ops;
        try {
            ops = k.readyOps();
            k.interestOpsAnd(~ops);
        } catch (CancelledKeyException e) {
            return;   // whoever has the socket has just closed it
        }
        ((Source) k.attachment()).ready(ops, by);
    }

    SelectionKey add(SelectableChannel c, Source s) throws IOException {
        c.configureBlocking(false);
        return c.register(selector, 0, s);
    }

    /** From any thread. */
    void want(SelectionKey k, int ops) {
        try {
            k.interestOpsOr(ops);
        } catch (CancelledKeyException e) {
            return;   // the runtime has been shut down, and nobody will hear of anything
        }
        changed();
    }

    /** Something about a key has changed, or its channel was closed, which is complete only once whoever waits here has seen it. */
    void changed() { if (waiting) selector.wakeup(); }

    void wakeup() { selector.wakeup(); }

    void close() {
        try {
            selector.close();
        } catch (IOException e) {
            // It is of no use any more, which is all that was wanted.
        }
    }
}

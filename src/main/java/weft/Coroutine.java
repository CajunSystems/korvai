package weft;

import jdk.internal.vm.Continuation;
import jdk.internal.vm.ContinuationScope;

/**
 * A computation that can suspend itself, frames and all, and be run on from there. It has to stay on one thread,
 * because compiled code may remember which thread it is on.
 *
 * <p>This is the only use of the JDK's internal continuations, which need
 * {@code --add-exports java.base/jdk.internal.vm=ALL-UNNAMED}. Without it handlers fall back to a thread each.
 */
final class Coroutine {
    static final boolean AVAILABLE = available();

    private final ContinuationScope scope = new ContinuationScope("weft");
    private final Continuation continuation;

    Coroutine(Runnable body) {
        continuation = new Continuation(scope, body);
    }

    /** Runs the body until it suspends or ends. A StackOverflowError may mean that the body can never go on. */
    void run() {
        ensureRoom(ROOM);
        continuation.run();
    }

    boolean isDone() {
        return continuation.isDone();
    }

    /** Called from inside the body, however deep, other coroutines included. */
    void suspend() {
        ensureRoom(ROOM);
        Continuation.yield(scope);
    }

    /**
     * Overflows the stack now if it is about to, because the JDK's code for continuations does not survive it. Any
     * method call fails if the stack is nearly full, so this only has to go deeper than that code does.
     */
    private static int ensureRoom(int frames) {
        return frames == 0 ? 0 : 1 + ensureRoom(frames - 1);
    }

    private static final int ROOM = 64;

    private static boolean available() {
        try {
            new Coroutine(() -> { }).run();
            return true;
        } catch (IllegalAccessError e) {
            return false;
        }
    }
}

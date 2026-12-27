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

    /** Runs the body until it suspends or ends. */
    void run() {
        continuation.run();
    }

    boolean isDone() {
        return continuation.isDone();
    }

    /** Called from inside the body, however deep, other coroutines included. */
    void suspend() {
        Continuation.yield(scope);
    }

    private static boolean available() {
        try {
            new Coroutine(() -> { }).run();
            return true;
        } catch (IllegalAccessError e) {
            return false;
        }
    }
}

package korvai.rt;

import java.util.concurrent.CompletableFuture;

/**
 * A program that runs. It is done once the program and all that it has started have ended, with its value or the {@link korvai.Exit}
 * that ended it. What is to happen after that never runs on a thread of the runtime, so it may block.
 */
final class Started extends CompletableFuture<Object> {
    private final Live rt;
    private final Root root;

    Started(Live rt, ClusterNode node) {
        this.rt = rt;
        this.root = new Root(rt, node) {
            @Override void over(Worker w) {
                Started.this.rt.ended(Started.this);
                Thread.startVirtualThread(() -> {
                    if (exit() == null) complete(value()); else completeExceptionally(exit());
                });
            }
        };
    }

    void start(Body body) { root.start(null, null, null, body); }

    /** Tells the program to end. As for whoever cancels a fiber, it has to do that by itself, {@code finally} blocks included. */
    @Override public boolean cancel(boolean mayInterrupt) {
        if (isDone()) return false;
        root.region().cancel(null);
        return true;
    }

    /** A stage that comes after this one is an ordinary one, and cancelling it does nothing to the program. */
    @Override public <U> CompletableFuture<U> newIncompleteFuture() { return new CompletableFuture<>(); }
}

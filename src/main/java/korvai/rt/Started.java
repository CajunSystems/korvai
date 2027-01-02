package korvai.rt;

import java.util.concurrent.CompletableFuture;

/**
 * A program that runs. It is done once the program and all that it has started have ended, with its value or the {@link korvai.Exit}
 * that ended it. What is to happen after that never runs on a thread of the runtime, so it may block. Only if all there is to do is to
 * wake the one that waits, {@code isWaitedFor}, no other thread is needed for that.
 */
final class Started extends CompletableFuture<Object> {
    private final Live rt;
    private final Root root;
    final Meter meter;

    Started(Live rt, ClusterNode node, Meter meter, boolean isWaitedFor) {
        this.rt = rt;
        this.meter = meter;
        this.root = new Root(rt, node, meter) {
            @Override void over(Worker w) {
                meter.ended(this);
                Started.this.rt.ended(Started.this);
                if (isWaitedFor) complete(); else Thread.startVirtualThread(this::complete);
            }

            private void complete() {
                if (exit() == null) Started.this.complete(value()); else completeExceptionally(exit());
            }
        };
    }

    void start(Body body) {
        meter.begins(root);
        root.start(null, null, null, body);
    }

    /** Tells the program to end. As for whoever cancels a fiber, it has to do that by itself, {@code finally} blocks included. */
    @Override public boolean cancel(boolean mayInterrupt) {
        if (isDone()) return false;
        Region r = root.region();
        if (r == null) return false;   // it has not begun
        r.cancel(null);
        return true;
    }

    /** A stage that comes after this one is an ordinary one, and cancelling it does nothing to the program. */
    @Override public <U> CompletableFuture<U> newIncompleteFuture() { return new CompletableFuture<>(); }
}

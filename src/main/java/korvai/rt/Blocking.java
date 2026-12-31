package korvai.rt;

import java.util.concurrent.Callable;
import korvai.Exit;
import korvai.Pos;
import korvai.Unwind;

/**
 * Calls of Java that may block. Each gets a thread of its own, a virtual one on a JVM, while its fiber pauses and the worker does
 * something else. But if there is nothing else to do, a method of Java blocks the worker's thread, as waking two others takes longer
 * than most calls.
 */
public final class Blocking {
    /**
     * In a native executable a virtual thread that was interrupted and has to wait for a {@code synchronized} block never lets go of
     * its carrier: GraalVM 25 parks it again and again without clearing the interrupt, so that it returns at once. As many of them as
     * there are processors keep all others from running, among them the one whose turn it is to have the lock, for good.
     */
    private static final boolean VIRTUAL = System.getProperty("org.graalvm.nativeimage.imagecode") == null;

    private Blocking() { }

    /** Gives what {@code call} does, or throws what it throws. If this is cancelled, that is interrupted, and this waits for its end. */
    public static Object call(Ctx cx, Callable<?> call) { return cx.point() ? cx.defer(c -> callNow(c, call)) : callNow(cx, call); }

    static Object callNow(Ctx cx, Callable<?> call) {
        cx.check();
        if (cx.fiber.rt instanceof Sim) throw Exits.panic("a deterministic run cannot make a blocking call");
        return new Call(cx.fiber, call, null, null).start(cx);
    }

    /** The same for a method of Java. */
    static Object callNow(Ctx cx, Foreign f, Pos pos) {
        Worker w = cx.worker;
        if (!canStay(cx) || !w.tryCall()) return new Call(cx.fiber, f::call, f, pos).start(cx);
        Here here = new Here(cx.env.region());
        Object result = null;
        Throwable thrown = null;
        cx.fiber.call = here;
        // Whoever cancels it from now on sees the call.
        if (here.region.cancelled) here.stop();
        try {
            result = f.call();
        } catch (Throwable t) {
            thrown = t;
        }
        here.end();
        cx.fiber.call = null;
        w.called();
        cx.check();
        if (thrown != null) throw Operations.failure(cx, f.failure(thrown), pos);
        return result;
    }

    /** Whether nobody can ask this fiber for anything before the call is over, but to stop it. */
    private static boolean canStay(Ctx cx) {
        return !Ctx.PAUSES && (!cx.fiber.hasOthers || !Handler.canBeAsked(cx.env.within())) && cx.env.region().isOf(cx.fiber);
    }

    /** A call on the thread of the worker. */
    static final class Here {
        private final Region region;
        private final Thread thread = Thread.currentThread();
        private boolean over;

        Here(Region region) { this.region = region; }

        /** Interrupts the call if it was cancelled. */
        synchronized void stop() {
            if (!over && region.cancelled) thread.interrupt();
        }

        /** From now on nobody interrupts it, and what comes next does not see that somebody has. */
        synchronized void end() {
            over = true;
            Thread.interrupted();
        }
    }

    private static final class Call extends Machine implements Runnable {
        private final Fiber fiber;
        private final Callable<?> call;
        /** Knows what the program gets for an exception, or null. */
        private final Foreign java;
        private final Pos pos;
        private Thread thread;
        private Env outer;
        private Exit cancelled;
        private Object result;
        private Throwable thrown;
        private volatile boolean done;

        Call(Fiber fiber, Callable<?> call, Foreign java, Pos pos) {
            this.fiber = fiber;
            this.call = call;
            this.java = java;
            this.pos = pos;
        }

        @Override public void run() {
            try {
                result = call.call();
            } catch (Throwable t) {
                thrown = t;
            }
            done = true;
            fiber.wake(null);
        }

        private final Wait end = new Wait() {
            @Override boolean ready() { return done; }
            @Override Object take(Ctx cx) { return null; }
        };

        @Override Object go(Ctx cx, Object v, Exit x) {
            switch (at++) {
                case 0 -> {
                    if (VIRTUAL) thread = Thread.startVirtualThread(this);
                    else {
                        thread = new Thread(null, this, "blocking call");
                        thread.setDaemon(true);
                        thread.start();
                    }
                    return pause(cx, end);
                }
                case 1 -> {
                    if (!(x instanceof Unwind)) {
                        if (x != null) throw x;
                        if (thrown != null) throw java == null ? Ctx.sneaky(thrown) : Operations.failure(cx, java.failure(thrown), pos);
                        return result;
                    }
                    cancelled = x;
                    // The thread is only for this call, so an interrupt that comes too late disturbs nobody.
                    thread.interrupt();
                    outer = cx.env;
                    cx.env = outer.masked(cx.fiber);
                    if (!done) return pause(cx, end);
                    cx.env = outer;
                    throw cancelled;
                }
                default -> {
                    cx.env = outer;
                    throw cancelled;
                }
            }
        }
    }
}

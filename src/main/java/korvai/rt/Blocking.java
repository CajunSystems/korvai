package korvai.rt;

import java.util.concurrent.Callable;
import korvai.Exit;
import korvai.Pos;
import korvai.Unwind;

/** Calls of Java that may block. Each gets a virtual thread of its own, while its fiber pauses and the worker does something else. */
public final class Blocking {
    private Blocking() { }

    /** Gives what {@code call} does, or throws what it throws. If this is cancelled, that is interrupted, and this waits for its end. */
    public static Object call(Ctx cx, Callable<?> call) { return cx.point() ? cx.defer(c -> callNow(c, call)) : callNow(cx, call); }

    static Object callNow(Ctx cx, Callable<?> call) {
        cx.check();
        if (cx.fiber.rt instanceof Sim) throw Exits.panic("a deterministic run cannot make a blocking call");
        return new Call(cx.fiber, call, null, null).start(cx);
    }

    /** The same for a method of Java. */
    static Object callNow(Ctx cx, Foreign f, Pos pos) { return new Call(cx.fiber, f::call, f, pos).start(cx); }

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
                    thread = Thread.startVirtualThread(this);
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

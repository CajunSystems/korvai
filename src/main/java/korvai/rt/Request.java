package korvai.rt;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import korvai.Exit;
import korvai.Pos;

/** What a fiber wants from a {@link Handler} whose body runs in another one, and waits for. */
final class Request extends Wait {
    enum Kind {
        PERFORM,
        /** A clause that ran in the fiber that performed the operation has failed, which ends the whole {@code handle}. */
        RAISE,
        /** Its body has to end. The answer is that it has. */
        STOP,
    }

    final Kind kind;
    private final Fiber by;
    final int op;
    final Object[] args;
    /** Where the fiber is. */
    final Region region;
    final Turn turn;
    /** For {@link Kind#RAISE}. */
    final Exit raised;

    @SuppressWarnings("unused")
    private volatile boolean taken;
    private volatile boolean done;
    private Object value;
    private Exit exit;

    Request(Kind kind, Ctx cx, int op, Object[] args, Exit raised) {
        this.kind = kind;
        by = cx.fiber;
        this.op = op;
        this.args = args;
        region = cx.env.region();
        turn = cx.env.turn();
        this.raised = raised;
    }

    /** Only the first answer counts. */
    void answer(Object v, Exit x, Worker from) {
        if (!TAKEN.compareAndSet(this, false, true)) return;
        value = v;
        exit = x;
        done = true;
        by.wake(from);
        if (by.rt instanceof Sim s) s.answered(from);
    }

    @Override boolean ready() { return done; }

    @Override Object take(Ctx cx) {
        if (exit != null) throw exit;
        return value;
    }

    /** Sends the request and waits. The answer always comes in the end, so cancelling does not interrupt this. */
    static Object send(Ctx cx, Handler to, Request r, Pos pos) { return new Sending(to, r, pos).start(cx); }

    private static final class Sending extends Machine {
        private final Handler to;
        private final Request r;
        private final Pos pos;
        private Env outer;

        Sending(Handler to, Request r, Pos pos) {
            this.to = to;
            this.r = r;
            this.pos = pos;
        }

        @Override Object go(Ctx cx, Object v, Exit x) {
            if (at++ == 0) {
                outer = cx.env;
                cx.env = outer.masked(cx.fiber);
                if (to.isOutside(cx.fiber)) ((Sim) cx.fiber.rt).leaves(cx.fiber);
                to.request(r, cx.worker);
                return pause(cx, r);
            }
            cx.env = outer;
            if (x != null) throw x;
            return v;
        }

        @Override public Pos pos() { return pos; }
    }

    private static final VarHandle TAKEN = Handles.of(MethodHandles.lookup(), "taken", boolean.class);
}

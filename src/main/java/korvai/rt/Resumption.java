package korvai.rt;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.List;
import korvai.Panic;
import korvai.Pos;

/**
 * What {@code resume} is in a clause: the frames of the body, from the operation up to the handler. To call it puts them before
 * those of the caller, with the handler between them, so that the caller gets what the {@code handle} comes to. A clause that
 * goes on after that is therefore never on the stack meanwhile, and one that does not leaves nothing behind.
 */
final class Resumption implements Fn {
    private static final int FRESH = 0, USED = 1, CLOSED = 2, /** Fresh, but not just now. */ MOVING = 3;

    final Handler handler;
    final Chain frames;
    /** Where the body is. */
    final Env env;
    /** What the body waits for, if it did not perform the operation itself. */
    final Wait wait;
    /** Of the fiber that did, or null. */
    final Request request;
    /** Where the clause runs, or would without a turn. */
    Env clause;
    /** The same with the turn that it is in. */
    Env inTurn;
    /** What others wait for until this is called or the clause ends, or null. */
    Turn turn;

    private volatile int state;
    /** The fiber that has called this. */
    private volatile Fiber by;

    Resumption(Handler handler, Chain frames, Env env, Wait wait, Request request) {
        this.handler = handler;
        this.frames = frames;
        this.env = env;
        this.wait = wait;
        this.request = request;
    }

    /** {@code to} takes over the code around the clause, and the body with it, unless somebody has gone on with that. */
    void moveTo(Fiber to) {
        if (!STATE.compareAndSet(this, FRESH, MOVING)) return;
        handler.ownedBy(to);
        Handler.adopt(frames, to);
        state = FRESH;
    }

    /** Whether it was fresh, and is {@code next} now. */
    private boolean leaveFresh(int next) {
        for (;;) {
            int s = (int) STATE.compareAndExchange(this, FRESH, next);
            if (s != MOVING) return s == FRESH;
            Thread.onSpinWait();
        }
    }

    /** The clause is over. False if it has resumed the body. */
    boolean close() { return leaveFresh(CLOSED); }

    /** Whether {@code f} has called this, so that the clause has nothing more to do with the body. */
    boolean usedBy(Fiber f) { return by == f; }

    @Override public Object enter(Ctx cx, Object[] args, Pos pos) {
        if (handler.isOutside(cx.fiber)) {
            throw new Panic(cx.fiber.rt instanceof Sim ? "a deterministic run cannot resume the body of a handler around it"
                : "the body of a handler in a deterministic run cannot be resumed outside of it", pos, List.of());
        }
        if (!leaveFresh(USED)) throw new Panic(state == USED ? "resume was called twice" : "resume was called after its handler clause returned", pos, List.of());
        return resume(cx, args[0]);
    }

    /** For a clause whose result is what it resumes with. */
    Object result(Ctx cx, Object v) {
        state = USED;
        return resume(cx, v);
    }

    private Object resume(Ctx cx, Object v) {
        Handler h = handler;
        endTurn(cx);
        if (h.owner != cx.fiber) h.moveTo(cx.fiber, frames);
        by = cx.fiber;
        cx.chain.append(frames);
        cx.push(h);
        Env o = h.outer();
        // The body is not in the turn of the clause, and neither is what comes after it.
        Env here = cx.env == inTurn ? clause : cx.env.in(o.turn());
        if (here != o) {
            if (clause == o) h.outer(here);
            else {
                // The clause is for an operation in a `finally` block, which is not where the next one will be. So what cancels that has to
                // cancel the next one too, besides what is between this and the clause.
                Region joint = null;
                if (here.region() != clause.region()) {
                    joint = new Region(o.region(), cx.fiber).link();
                    joint.resumedIn(here.region(), cx.fiber, cx.worker);
                }
                cx.push(new Restore(here, joint));
                if (here != clause) h.outer(new Env(joint == null ? o.region() : joint, here.group(), here.actor(), here.ownsMailbox(), o.masked(), here.handlers(), here.within(), here.turn()));
            }
        }
        h.resumedIn(h.outer().region(), cx);
        cx.env = env;
        servesAgain(cx.fiber);
        if (request == null) return cx.goOn(v, null);
        request.answer(v, null, cx.worker);
        return wait == null ? cx.goOn(null, null) : cx.waitAgain(wait);
    }

    void endTurn(Ctx cx) { if (turn != null) turn.end(cx); }

    /** The body is there again. Others may have asked for something that could not be done meanwhile. */
    void servesAgain(Fiber f) {
        for (Handler i = env.within(); i != null; i = i == handler ? null : i.enclosing()) if (i.isAsked()) f.wanted = true;
    }

    /** Sets back where the code after a call is. */
    static final class Restore extends Frame {
        private final Env env;
        /** Is over then, or null. */
        private final Region region;

        Restore(Env env) { this(env, null); }

        Restore(Env env, Region region) {
            this.env = env;
            this.region = region;
        }

        @Override public Object resume(Ctx cx, Object v) {
            cx.env = env;
            if (region != null) region.close();
            return v;
        }

        @Override public Object resumeThrow(Ctx cx, Throwable t) {
            cx.env = env;
            if (region != null) region.close();
            throw Ctx.sneaky(t);
        }
    }

    private static final VarHandle STATE = Handles.of(MethodHandles.lookup(), "state", int.class);
}

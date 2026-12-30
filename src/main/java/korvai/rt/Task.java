package korvai.rt;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.concurrent.locks.LockSupport;

/**
 * What a scheduler runs. {@link #poll} does what it can and says whether the task is over (READY), waits for a {@link #wake}
 * (PENDING), or only lets others go first (YIELD).
 *
 * <p>Its state decides alone whether it is run. An entry in a queue is a hint: whoever takes one moves the task from SCHEDULED to
 * RUNNING, or finds that somebody else has. So there may be more than one entry, which {@link Monitor} makes use of.
 */
abstract class Task {
    enum Poll { READY, PENDING, YIELD }

    static final int IDLE = 0, SCHEDULED = 1, RUNNING = 2, NOTIFIED = 3, DONE = 4;

    private volatile int state = IDLE;
    final Scheduler rt;
    /** Only with assertions: who polls this, to catch two at once. */
    private volatile Thread runner;

    Task(Scheduler rt) { this.rt = rt; }

    /** Called by one worker at a time. */
    abstract Poll poll(Worker w);

    final boolean isScheduled() { return state == SCHEDULED; }

    final boolean isRunning() {
        int s = state;
        return s == RUNNING || s == NOTIFIED;
    }

    /** The thread that is in {@link #block}. */
    private volatile Thread blocked;

    /** Blocks the thread that runs this until this, which is {@code f}, can stop waiting for {@code w}, or {@code live} is shut down. Gives whether it can. */
    final boolean block(Fiber f, Wait w, Live live) {
        blocked = Thread.currentThread();
        for (;;) {
            // Whoever wakes this from now on finds it running, and then wakes the thread.
            STATE.compareAndSet(this, NOTIFIED, RUNNING);
            if (f.canStopWaiting(w) || live.shutdown) break;
            Thread.interrupted();   // or parking would end at once, again and again
            LockSupport.park(w);
        }
        blocked = null;
        // It may have been woken for something else too.
        STATE.compareAndSet(this, RUNNING, NOTIFIED);
        return f.canStopWaiting(w);
    }

    /** Who else to wake, as they have taken over something from this one. Almost always null. */
    private volatile Handler.Forward[] forwards;

    /** From now on {@code f} is woken whenever this is. Two handlers of this fiber can move at once. */
    final synchronized void forwardTo(Handler.Forward f) {
        Handler.Forward[] old = forwards;
        ArrayList<Handler.Forward> all = new ArrayList<>();
        if (old != null) for (Handler.Forward o : old) if (o.to != null && o != f) all.add(o);
        all.add(f);
        forwards = all.toArray(new Handler.Forward[0]);
    }

    /** Asks for a poll, from any thread and any number of times. {@code from} is the worker that the caller runs on, or null. */
    final void wake(Worker from) {
        Handler.Forward[] others = forwards;
        if (others != null) for (Handler.Forward f : others) {
            Task to = f.to;
            if (to != null && to != this) to.wakeOnly(from);
        }
        wakeOnly(from);
    }

    private void wakeOnly(Worker from) {
        for (;;) {
            int s = state;
            if (s == IDLE) {
                if (STATE.compareAndSet(this, IDLE, SCHEDULED)) {
                    if (from != null && from.rt == rt) from.schedule(this); else rt.inject(this);
                    return;
                }
            } else if (s == RUNNING) {
                if (STATE.compareAndSet(this, RUNNING, NOTIFIED)) {
                    Thread t = blocked;
                    if (t != null) LockSupport.unpark(t);
                    return;
                }
            } else return;
        }
    }

    /** Polls the task, unless this entry for it is out of date. */
    final void run(Worker w) {
        // Then the task reads its mailbox and whatever else it waits for, while others write there and then read the state.
        // So either it sees what they wrote, or they see that it runs.
        if (!STATE.compareAndSet(this, SCHEDULED, RUNNING)) return;
        assert enter() : this + " is polled by " + runner + " as well";
        Poll p = poll(w);
        assert leave();
        if (p == Poll.READY) state = DONE;
        else if (p == Poll.YIELD || !STATE.compareAndSet(this, RUNNING, IDLE)) {
            state = SCHEDULED;
            w.yielded(this);
        }
    }

    final boolean isDone() { return state == DONE; }

    private boolean enter() { return RUNNER.compareAndSet(this, null, Thread.currentThread()); }
    private boolean leave() { runner = null; return true; }

    private static final VarHandle STATE = Handles.of(MethodHandles.lookup(), "state", int.class);
    private static final VarHandle RUNNER = Handles.of(MethodHandles.lookup(), "runner", Thread.class);
}

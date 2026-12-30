package korvai.rt;

import korvai.Pos;

/** What a task may ask of the worker that runs it. It learns which one that is from {@link Ctx#worker} and nowhere else. */
abstract class Worker {
    final Scheduler rt;

    Worker(Scheduler rt) { this.rt = rt; }

    /** Runs a task that the current one has woken. */
    abstract void schedule(Task t);

    /** Runs the task again after others. */
    abstract void yielded(Task t);

    /** How many operations a task may perform before it asks {@link #letOthers}. */
    abstract int budget();

    /** Whether the task has to give others a turn before its next operation. */
    abstract boolean letOthers(Ctx cx, Object what, Pos pos);

    /**
     * Returns once {@code w} is ready or {@link Fiber#canStopWaiting} for another reason, for a fiber that has to keep its stack: a
     * runtime inside a function whose type does not say that it waits. Others go on meanwhile.
     */
    abstract void await(Fiber f, Wait w);

    /** Whether the task may block this thread with a call, as nobody needs that meanwhile. Then {@link #called} has to follow. */
    boolean tryCall() { return false; }

    void called() { throw new AssertionError(); }

    /** The task pauses before its next operation, although {@link #letOthers} did not ask for that. Only for tests. */
    void pausesAnyway(Ctx cx, Object what) { }

    /** The task performs {@code what} now, after others had their turn. See {@link Ctx#point}. */
    void performs(Ctx cx, Object what, Pos pos) { }

    /** The time in nanoseconds that timeouts go by, from any starting point. */
    abstract long now();

    /** The time of day in nanoseconds since 1970. */
    abstract long date();

    abstract void arm(Timer t, long nanos);

    /** Takes back a timer that this worker has armed. */
    abstract void disarm(Timer t);

    /** The same, from any other. */
    abstract void disarmRemotely(Timer t);
}

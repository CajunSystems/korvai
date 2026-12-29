package korvai.rt;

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
    abstract boolean letOthers(Ctx cx);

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

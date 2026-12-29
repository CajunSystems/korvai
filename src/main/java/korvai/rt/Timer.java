package korvai.rt;

/** A wait that has a time limit, if it was {@link #arm armed}. */
abstract class Timer extends Wait {
    final Fiber fiber;
    volatile boolean due;

    // For Timers. All but `tick` belongs to the worker that has armed it.
    Timer before, after, nextDisarmed;
    int slot = -1;
    long tick;
    /** Belongs to the fiber. */
    private Worker armedBy;

    Timer(Fiber fiber) { this.fiber = fiber; }

    /** By its fiber. */
    final void arm(Ctx cx, long nanos) {
        armedBy = cx.worker;
        // So that no sum of it and the time can overflow. It is longer than anybody waits.
        armedBy.arm(this, Math.min(Math.max(nanos, 0), Long.MAX_VALUE / 4));
    }

    /** By its fiber, which may have moved to another worker. */
    final void disarm(Ctx cx) {
        Worker w = armedBy;
        if (w == null) return;
        armedBy = null;
        if (w == cx.worker) w.disarm(this); else w.disarmRemotely(this);
    }

    /** May be called twice, as {@link Monitor} does not wait for the worker. */
    final void fire(Worker from) {
        if (due) return;
        due = true;
        fiber.wake(from);
    }
}

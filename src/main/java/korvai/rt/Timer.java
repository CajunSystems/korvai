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

    final void arm(Ctx cx, long nanos) { arm(cx.worker, nanos); }

    /** By its fiber, on {@code w}. */
    final void arm(Worker w, long nanos) {
        armedBy = w;
        // So that no sum of it and the time can overflow. It is longer than anybody waits.
        armedBy.arm(this, Math.min(Math.max(nanos, 0), Long.MAX_VALUE / 4));
    }

    final void disarm(Ctx cx) { disarm(cx.worker); }

    /** By its fiber, which may have moved to another worker, {@code by}. */
    final void disarm(Worker by) {
        Worker w = armedBy;
        if (w == null) return;
        armedBy = null;
        if (w == by) w.disarm(this); else w.disarmRemotely(this);
    }

    /** May be called twice, as {@link Monitor} does not wait for the worker. */
    final void fire(Worker from) {
        if (due) return;
        due = true;
        fired(from);
    }

    void fired(Worker from) { fiber.wake(from); }

    /** For something that is not a fiber, and looks at {@link #due} itself. */
    static class Alarm extends Timer {
        private final Task task;

        Alarm(Task task) {
            super(null);
            this.task = task;
        }

        @Override void fired(Worker from) { task.wake(from); }
        @Override boolean ready() { return due; }
        @Override Object take(Ctx cx) { return null; }
    }
}

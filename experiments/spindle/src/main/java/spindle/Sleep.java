package spindle;

/** {@code Clock.sleep}. */
public final class Sleep extends Timers.Timer {
    private final Coro task;
    private volatile boolean due;

    private Sleep(Coro task) { this.task = task; }

    /** Pauses. */
    public static void sleep(Ctx cx, long nanos) {
        cx.check();
        Sleep s = new Sleep(cx.task);
        cx.worker.timers.arm(s, nanos);
        cx.pause(s);
    }

    @Override void fire(Worker w) {
        due = true;
        task.wake(w);
    }

    @Override Object poll(Ctx cx) { return due ? null : PENDING; }

    @Override void abandon(Ctx cx) { disarm(cx.worker); }
}

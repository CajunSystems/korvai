package korvai.rt;

import java.nio.channels.SelectionKey;

/** A task of the runtime itself that waits for time to pass or for a socket. {@link Monitor} runs it if nobody else can. */
abstract class Job extends Task implements Driver.Source {
    final Driver driver;
    private Alarm alarm;
    private long alarmAt;
    /** What the socket may be ready for, as far as is known. */
    private volatile boolean readable = true, writable = true;

    private static final class Alarm extends Timer.Alarm { Alarm(Task task) { super(task); } }

    Job(Live rt) {
        super(rt);
        driver = rt.driver();
        rt.jobs.add(this);
    }

    /**
     * Polls this at that time, by {@link System#nanoTime}. It can also be earlier, as one that is set stays: mostly the time is
     * put off again and again, and nothing has to be done about that.
     */
    final void wakeAt(Worker w, long time) {
        if (alarm != null) {
            if (alarmAt <= time && !alarm.due) return;
            alarm.disarm(w);
        }
        alarm = new Alarm(this);
        alarmAt = time;
        alarm.arm(w, time - System.nanoTime());
    }

    final Poll over(Worker w) {
        if (alarm != null) alarm.disarm(w);
        ((Live) rt).jobs.remove(this);
        return Poll.READY;
    }

    @Override public final void ready(int ops, Worker by) {
        if ((ops & SelectionKey.OP_WRITE) != 0) writable = true;
        if ((ops & ~SelectionKey.OP_WRITE) != 0) readable = true;
        wake(by);
    }

    // The driver sets one of these only after the job has cleared it and asked to be told.

    final boolean readable() { return readable; }
    final boolean writable() { return writable; }

    /** Looks at the socket itself the next time, in case the driver has not come to it yet. */
    final void readAnyway() { readable = true; }

    /** There was nothing to read, accept or connect. */
    final void awaitReadable(SelectionKey k, int op) {
        readable = false;
        driver.want(k, op);
    }

    final void awaitWritable(SelectionKey k) {
        writable = false;
        driver.want(k, SelectionKey.OP_WRITE);
    }
}

package korvai.rt;

/** Decides which task runs next: {@link Live} on many threads, {@link Sim} on one and by a seed. */
public abstract class Scheduler {
    final Host host;

    Scheduler(Host host) { this.host = host; }

    /** Runs a task that something outside this scheduler has woken. */
    abstract void inject(Task t);

    /** Before a fiber is woken for the first time. */
    void started(Fiber f) { }
}

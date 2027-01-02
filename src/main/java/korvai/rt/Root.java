package korvai.rt;

import korvai.Exit;

/** The main actor of a runtime. Whoever runs that gets to know how it ended, so nobody else is told. */
class Root extends Actor {
    private Object value;
    private Exit exit;

    Root(Scheduler rt, ClusterNode node, Meter meter) { super(rt, "main", null, null, null, node, meter); }

    /** {@code parent} is what it is cancelled with, or null, and {@code handlers} are those around the runtime. */
    final void start(Worker from, Region parent, Node handlers, Body body) { launch(from, parent, handlers, body); }

    /** It has ended, with all that it had started. */
    void over(Worker w) { }

    /** Once it has ended. */
    final Object value() { return value; }
    final Exit exit() { return exit; }

    @Override void ended(Object value, Exit exit) {
        this.value = value;
        this.exit = exit;
        super.ended(value, exit);
        over(cx.worker);
    }

    @Override void unheard(Exit exit) { }
    @Override void failed(Exit exit) { }
}

package korvai.rt;

import java.util.List;
import korvai.Exit;
import korvai.Failure;
import korvai.Opaque;
import korvai.Panic;
import korvai.Pos;
import korvai.Unwind;
import kotlin.Unit;

/** What {@code fork} starts, and its {@code Task}. */
public final class Forked extends Fiber implements Opaque {
    /** What {@link #joinOption} gives if there is no value. */
    public static final Object NONE = new Object();

    private Body body;
    /** The handlers for {@code Fail} between where this was forked, which is {@link #at}, and the scope: the checker takes a failure to be for them. */
    private final List<Node> around;
    private final Pos at;
    private final Group group;
    private final Region region;
    private volatile boolean done;
    private Object value;
    private Exit exit;
    private final Members joiners = new Members();

    private Forked(Ctx by, Body body) {
        super(by.fiber.rt);
        this.body = body;
        Env e = by.env;
        group = e.group();
        group.enter();
        region = new Region(group.region, this);
        cx.env = new Env(region, group, e.actor(), false, Node.edge(e.handlers(), false));
        around = Node.failsBetween(e.handlers(), group.handlers);
        at = by.at;
        region.link();
    }

    @Override Region region() { return region; }

    /** What this is started in. */
    Region scope() { return group.region; }

    @Override String name() { return "fiber"; }
    @Override public String getShown() { return "Task"; }
    @Override public String getTypeName() { return "Task"; }

    @Override boolean hasBody() { return body != null; }

    @Override Body begin() {
        Body b = body;
        body = null;
        return b;
    }

    @Override Poll resting() { return Poll.READY; }

    @Override void ended(Object value, Exit exit) {
        region.close();
        // The scope would fail with an error that its row does not have, and that the handlers around it may not expect.
        if (exit instanceof Failure f && !around.isEmpty() && (exit = Node.through(around, f)) == null)
            exit = new Panic("a forked fiber failed inside a handler for Fail that is inside its scope: " + rt.host.describe(f), at, List.of());
        if (exit instanceof Left l) {
            // It was in something that ends as a whole, with the scope in it, which may have no other way to know.
            if (!group.region.isBeingCancelled() && l.ends(group.region)) group.fail(l, cx.worker);
        } else if (exit != null && !(exit instanceof Unwind) && !group.fail(exit, cx.worker)) Group.unheard(rt.host, exit);
        this.value = value;
        this.exit = exit;
        done = true;
        for (Member m = joiners.close(); m != null; m = Members.after(m)) ((Join) m).fiber.wake(cx.worker);
        group.leave(cx.worker);
    }

    // ---- Operations ----

    public static Object fork(Ctx cx, Body body) {
        return cx.point() ? cx.defer(c -> forkNow(c, body)) : forkNow(cx, body);
    }

    static Forked forkNow(Ctx cx, Body body) {
        cx.check();
        Group g = cx.env.group();
        if (!g.isScope) throw Exits.panic("fork can only be used inside a scope");
        cx.fiber.hasOthers = true;
        Forked f = new Forked(cx, body);
        f.rt.started(f);
        f.wake(cx.worker);
        return f;
    }

    public Object cancel(Ctx cx) { return cx.point() ? cx.defer(this::cancelNow) : cancelNow(cx); }

    Object cancelNow(Ctx cx) {
        cx.check();
        region.cancel(cx.worker);
        return Unit.INSTANCE;
    }

    /** Its value. Panics if there is none. */
    public Object join(Ctx cx) { return cx.point() ? cx.defer(c -> joinNow(c, false)) : joinNow(cx, false); }

    /** Its value, or {@link #NONE}. */
    public Object joinOption(Ctx cx) { return cx.point() ? cx.defer(c -> joinNow(c, true)) : joinNow(cx, true); }

    Object joinNow(Ctx cx, boolean option) {
        cx.check();
        if (group.closed) throw Exits.panic("this Task has escaped the scope that created it");
        Join j = new Join(cx.fiber, option);
        return done || !joiners.add(j) ? j.take(cx) : cx.pause(j);
    }

    private final class Join extends Wait {
        final Fiber fiber;
        private final boolean option;

        Join(Fiber fiber, boolean option) {
            this.fiber = fiber;
            this.option = option;
        }

        @Override boolean ready() { return done; }
        @Override void abandon(Ctx cx) { joiners.remove(this); }

        @Override Object take(Ctx cx) {
            if (exit == null) return value;
            boolean cancelled = exit instanceof Unwind;
            // The scope is being cancelled, and raises the failure itself. A `finally` block goes on without a value.
            if (!cancelled) cx.check();
            // The task may have been cancelled together with this fiber, and have heard of it first.
            else if (cx.env.region().isBeingCancelled()) throw Left.cancelled(cx.env.region());
            if (option) return NONE;
            throw Exits.panic("joined a task that " + (cancelled ? "was cancelled" : "has failed") + "; use joinOption");
        }
    }
}

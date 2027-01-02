package korvai.rt;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import korvai.Exit;
import korvai.Unwind;
import kotlin.Unit;

/**
 * An actor, which is its own mailbox and address. It outlives any one run ("incarnation") of its body, so a supervised actor
 * keeps its reference and queued messages when it is restarted.
 *
 * <p>All that happens to it is done by the actor itself, whenever it does not run its body. Others only leave a request in
 * {@link #next} or {@link #closing} and wake it.
 */
public class Actor extends Fiber implements Ref {
    enum Phase { RUNNING, /** The body has ended, and could be started again. */ HALTED, CLOSED }
    enum Sign { RESTARTED, CLOSED }

    /** What {@link Actors#receiveWithin} gives if no message came. */
    public static final Object NOTHING = new Object();
    private static final Object NULL = new Object();

    /** A message of the runtime itself. The receiver makes its message from it, if there is a {@code to}. */
    record Event(Object event, Map to) { }

    /** A function of the program that cannot pause. */
    @FunctionalInterface
    public interface Map { Object map(Ctx cx, Object value); }

    private final String name;
    private final Group owner;
    private final Group.Owned owned = new Group.Owned(this);
    private final Actor supervisor;
    /** The node of a cluster that it is on, or null. */
    final ClusterNode node;
    final Meter meter;

    private final Mailbox<Object> open;
    /** Instead of {@link #open} if it has a limit. */
    final Bounded bounded;

    /** Those who hear of its {@link Sign}s: watchers, askers, and the entries of actors that it watches. */
    private final Members listeners = new Members();
    /** Those who wait for a {@link Phase}, if there ever was one. */
    private volatile Members waiting;

    private volatile Phase phase = Phase.RUNNING;
    private volatile long incarnation;
    private volatile Region region;
    /** The body to run next. */
    private volatile Body next;
    /** Around it. Written before {@link #next}. */
    private Node handlers;
    /** That of the clause that has started it, or null. Set before {@link #launch}. */
    Turn turn;
    /** Whoever cancels the body does not need to be told that it ended. */
    private volatile boolean halting;
    /** It is to close once the body has ended, for this reason. */
    private volatile Object closing;
    private volatile boolean closed;
    /** Written before {@link #closed}. */
    private Object reason;

    Actor(Scheduler rt, String name, Group owner, Actor supervisor, Bounded bounded, ClusterNode node, Meter meter) {
        super(rt);
        this.name = name;
        this.owner = owner;
        this.supervisor = supervisor;
        this.bounded = bounded;
        this.node = node;
        this.meter = meter;
        if (bounded != null) bounded.owner = this;
        open = bounded == null ? new Mailbox<>() : null;
    }

    @Override public String name() { return name; }
    @Override public ClusterNode node() { return node; }
    public long incarnation() { return incarnation; }
    @Override Region region() { return region; }

    // ---- Requests, by anybody ----

    /** The first run. */
    final void launch(Worker from, Region parent, Node handlers, Body body) {
        prepare(parent, handlers, body);
        if (owner != null && !owner.actors.add(owned)) throw new Unwind();
        rt.started(this);
        wake(from);
    }

    private void prepare(Region parent, Node around, Body body) {
        handlers = Node.edge(around, true);
        region = new Region(parent, this).link();
        incarnation++;   // nobody else does, as the body does not run
        next = body;
    }

    /** Runs a body again, or for the first time. The last one must have ended. */
    final void restart(Worker from, Node handlers, Body body) {
        if (phase != Phase.HALTED) throw Exits.panic("actor '" + name + "' cannot be started now");
        halting = false;
        phase = Phase.RUNNING;
        prepare(null, handlers, body);
        meter.restarted(this);
        wake(from);
    }

    /** Ends the body, {@code finally} blocks included, and keeps the mailbox. See {@link #until}. */
    final void halt(Worker from) {
        halting = true;
        region.cancel(from);
    }

    /** Ends the body and the actor. */
    final void stop(Worker from) {
        close(from, rt.host.stopped());
        region.cancel(from);
    }

    /** Closes the mailbox for good once the body has ended. */
    final void close(Worker from, Object why) {
        CLOSING.compareAndSet(this, null, why);
        wake(from);
    }

    /** What to wait for until it has come to {@code p}, or null if it has. */
    final Wait until(Phase p, Fiber by) {
        if (phase.compareTo(p) >= 0) return null;
        Members all = waiting;
        if (all == null) {
            all = new Members();
            if (!WAITING.compareAndSet(this, null, all)) all = waiting;
        }
        Until w = new Until(p, by, all);
        all.add(w);
        if (!w.ready()) return w;
        all.remove(w);
        return null;
    }

    private final class Until extends Wait {
        private final Phase least;
        private final Fiber by;
        private final Members all;

        Until(Phase least, Fiber by, Members all) {
            this.least = least;
            this.by = by;
            this.all = all;
        }

        @Override boolean ready() { return phase.compareTo(least) >= 0; }
        @Override void abandon(Ctx cx) { all.remove(this); }

        @Override Object take(Ctx cx) {
            all.remove(this);
            return Unit.INSTANCE;
        }
    }

    // ---- Its life, by itself ----

    @Override final boolean hasBody() { return closing != null || next != null; }

    @Override final Body begin() {
        // First, as a body that was requested before it was stopped need not start.
        Object why = closing;
        if (why != null) {
            finish(why, null);
            return null;
        }
        Body b = next;
        if (b == null) return null;
        next = null;
        if (incarnation > 1) {
            Member first = listeners.first();
            if (first != null) for (Member m : Members.oldestFirst(first)) m.hear(this, Sign.RESTARTED, cx.worker);
        }
        cx.env = new Env(region, new Group(region, this, false, handlers), this, true, handlers, turn);
        return Regions.Scope.ofActor(b)::start;
    }

    @Override final Poll resting() { return closed ? Poll.READY : Poll.PENDING; }

    @Override void ended(Object value, Exit exit) {
        region.close();
        Host h = rt.host;
        if (exit != null && !(exit instanceof Unwind)) failed(exit);
        Object stop = closing;
        if (stop != null || halting) {
            // Nobody asks why it ended, but a crash is a bug all the same.
            if (exit != null && !(exit instanceof Unwind)) unheard(exit);
            if (stop != null) finish(stop, null); else become(Phase.HALTED);
            return;
        }
        Object why = exit == null ? h.normal() : exit instanceof Unwind ? h.stopped() : h.failed(exit);
        if (supervisor == null) {
            finish(why, exit);
            return;
        }
        long i = incarnation;
        become(Phase.HALTED);
        // From here on the supervisor may start it again.
        supervisor.tell(h.childDown(this, i, why), null, cx.worker);
    }

    private void become(Phase p) {
        phase = p;
        Members all = waiting;
        if (all != null) for (Member m = all.first(); m != null; m = Members.after(m)) ((Until) m).by.wake(cx.worker);
    }

    /** Tells everybody that it is over, and why. If nobody hears of {@code exit}, that is reported. */
    private void finish(Object why, Exit exit) {
        Worker w = cx.worker;
        reason = why;
        closed = true;
        if (open != null) while (open.poll() != null) { } else bounded.close(w);
        boolean watched = false;
        Member last = listeners.close();
        if (last != null) for (Member m : Members.oldestFirst(last)) {
            watched |= m.watches();
            m.hear(this, Sign.CLOSED, w);
        }
        if (!watched && exit != null && !(exit instanceof Unwind)) unheard(exit);
        if (owner != null) {
            owner.actors.remove(owned);
            owned.clear();
        }
        become(Phase.CLOSED);   // last, as whoever has stopped it goes on then
    }

    void failed(Exit exit) { meter.failed(this, exit); }
    void unheard(Exit exit) { rt.host.report(name, exit); }

    // ---- Those who listen ----

    /** Adds one that hears of all that happens from now on. False if it has ended, for the {@link #reason}. */
    final boolean listen(Member m) { return listeners.add(m); }
    final void ignore(Member m) { listeners.remove(m); }
    /** Once {@link #listen} was false. */
    final Object reason() { return reason; }

    /** Sends {@code by} the events about this actor for as long as both are there. Neither keeps the other in memory. */
    final void watchedBy(Actor by, Map to, Worker from) {
        Watcher w = new Watcher(by, to);
        Watching back = new Watching(this, w);
        w.back = back;
        if (!listeners.add(w)) by.tell(rt.host.down(reason), to, from);
        else if (!by.listeners.add(back)) ignore(w);
        else if (w.over) by.ignore(back);   // it has ended in between, and may not have seen `back` in there
    }

    private static final class Watcher extends Member {
        private volatile Actor by;
        private final Map to;
        private Watching back;

        Watcher(Actor by, Map to) {
            this.by = by;
            this.to = to;
        }

        @Override boolean watches() { return true; }

        @Override void hear(Actor a, Sign sign, Worker from) {
            Actor by = this.by;
            if (by == null) return;
            Host h = a.rt.host;
            by.tell(sign == Sign.RESTARTED ? h.restarted() : h.down(a.reason), to, from);
            if (sign == Sign.CLOSED) {
                over = true;
                by.ignore(back);
            }
        }
    }

    /** In the actor that watches, so that it can tell the other when it has ended itself. */
    private static final class Watching extends Member {
        private volatile Actor target;
        private final Watcher watcher;

        Watching(Actor target, Watcher watcher) {
            this.target = target;
            this.watcher = watcher;
        }

        @Override void hear(Actor a, Sign sign, Worker from) {
            if (sign != Sign.CLOSED) return;
            target.ignore(watcher);
            watcher.by = null;
        }
    }

    // ---- The mailbox ----

    /** A message of the runtime itself, which is never held up. */
    final void tell(Object event, Map to, Worker from) {
        if (closed) return;
        Event e = new Event(event, to);
        if (open != null) open.offer(e); else bounded.add(e);
        wake(from);
    }

    /** For a message of another node: {@code in} is told once there was room for it, or no need for any more. */
    final void deliver(Object message, Worker from, Bounded.In in) {
        Object m = message == null ? NULL : message;
        if (!closed && bounded != null) {
            Bounded.Sender s = bounded.offer(m, null, false, in);
            wake(from);
            if (s != null) return;   // it hears of it later
        } else if (!closed) {
            open.offer(m);
            wake(from);
        }
        if (in != null) in.isIn(from);
    }

    @Override public final void deliver(Object message, Ctx from) {
        Worker w = from == null ? null : from.worker;
        if (closed) return;
        Object m = message == null ? NULL : message;
        if (open != null) open.offer(m); else bounded.offer(m, null, false);
        wake(w);
    }

    /**
     * For a sender that waits if it has to: null if it does not, or else for what. It is a panic if it has to and is the
     * {@code receiver}, as it would wait forever.
     */
    final Bounded.Sender offer(Object message, Ctx from, boolean receiver) {
        Bounded.Sender s = bounded.offer(message == null ? NULL : message, from.fiber, receiver);
        if (s == Bounded.STUCK) throw Exits.panic("actor '" + name + "' would wait forever: its own mailbox is full, and only it can make room");
        if (s == null) wake(from.worker);
        return s;
    }

    /** How many messages are in the mailbox, for anybody. */
    final long waiting() { return open != null ? open.length() : bounded.length(); }

    private boolean isEmpty() { return open != null ? open.isEmpty() : bounded.isEmpty(); }

    /** The next message as the mailbox has it, or null. */
    final Object poll(Ctx cx) { return open != null ? open.poll() : bounded.poll(cx.worker); }

    static Object message(Ctx cx, Object m) {
        if (m instanceof Event e) return e.to == null ? e.event : e.to.map(cx, e.event);
        return m == NULL ? null : m;
    }

    /** Until there is a message. */
    final Wait arrival = new Wait() {
        @Override boolean ready() { return !isEmpty(); }
        @Override Object take(Ctx cx) { return message(cx, poll(cx)); }
    };

    /** The same, with a time limit. */
    final class Arrival extends Timer {
        Arrival() { super(Actor.this); }

        @Override boolean ready() { return due || !isEmpty(); }
        @Override void abandon(Ctx cx) { disarm(cx); }

        @Override Object take(Ctx cx) {
            disarm(cx);
            Object m = poll(cx);
            return m == null ? NOTHING : message(cx, m);
        }
    }

    private static final VarHandle CLOSING = Handles.of(MethodHandles.lookup(), "closing", Object.class);
    private static final VarHandle WAITING = Handles.of(MethodHandles.lookup(), "waiting", Members.class);
}

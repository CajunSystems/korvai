package korvai.rt;

/** What actors can do. All of these are effect operations: a fiber may have to let others go first, and notices here that it is cancelled. */
public final class Actors {
    private Actors() { }

    // ---- Receiving ----

    public static Object receive(Ctx cx) { return cx.point() ? cx.defer(Actors::receiveNow) : receiveNow(cx); }

    private static Object receiveNow(Ctx cx) {
        cx.check();
        Actor a = mailbox(cx);
        Object m = a.poll(cx);
        return m != null ? Actor.message(cx, m) : cx.pause(a.arrival);
    }

    /** A message, or {@link Actor#NOTHING} if none comes in time. */
    public static Object receiveWithin(Ctx cx, long nanos) {
        return cx.point() ? cx.defer(c -> receiveWithinNow(c, nanos)) : receiveWithinNow(cx, nanos);
    }

    private static Object receiveWithinNow(Ctx cx, long nanos) {
        cx.check();
        Actor a = mailbox(cx);
        Object m = a.poll(cx);
        if (m != null) return Actor.message(cx, m);
        if (nanos <= 0) return Actor.NOTHING;
        Actor.Arrival w = a.new Arrival();
        w.arm(cx, nanos);
        return cx.pause(w);
    }

    private static Actor mailbox(Ctx cx) {
        if (cx.env.ownsMailbox()) return cx.env.actor();
        throw Exits.panic("a forked fiber cannot receive; only the actor's own body reads its mailbox");
    }

    public static Object self(Ctx cx) { return cx.point() ? cx.defer(Actors::selfNow) : selfNow(cx); }

    private static Object selfNow(Ctx cx) {
        cx.check();
        return cx.env.actor();
    }

    // ---- Sending ----

    /** Waits for room if the mailbox is full and {@link OnFull#BLOCK blocks}. */
    public static Object send(Ctx cx, Ref to, Object message) {
        return cx.point() ? cx.defer(c -> sendNow(c, to, message)) : sendNow(cx, to, message);
    }

    private static Object sendNow(Ctx cx, Ref to, Object message) {
        cx.check();
        // Whoever has to end before a `finally` block has room may be waiting for the block itself.
        if (!(to instanceof Actor a) || a.bounded == null || cx.env.masked()) {
            to.deliver(message, cx);
            return null;
        }
        if (a == cx.env.actor() && cx.env.ownsMailbox() && a.bounded.blocks())
            throw Exits.panic("actor '" + a.name() + "' would wait forever: its own mailbox is full, and only it can make room");
        Wait w = a.offer(message, cx);
        return w == null ? null : cx.pause(w);
    }

    /** Whether the message was sent in time, as a {@link Boolean}. */
    public static Object sendWithin(Ctx cx, Ref to, Object message, long nanos) {
        return cx.point() ? cx.defer(c -> sendWithinNow(c, to, message, nanos)) : sendWithinNow(cx, to, message, nanos);
    }

    static Object sendWithinNow(Ctx cx, Ref to, Object message, long nanos) {
        cx.check();
        if (!(to instanceof Actor a) || a.bounded == null || cx.env.masked()) {
            to.deliver(message, cx);
            return true;
        }
        Bounded.Sender s = a.offer(message, cx);
        if (s == null) return true;
        s.answers = true;
        s.arm(cx, nanos);
        return cx.pause(s);
    }

    /** The answer, or an {@link AskError}. */
    public static Object ask(Ctx cx, Ref to, Actor.Map request, long nanos) {
        return cx.point() ? cx.defer(c -> Ask.ask(c, to, request, nanos)) : Ask.ask(cx, to, request, nanos);
    }

    // ---- Others ----

    /** Ends when the innermost scope, actor or runtime around this does. */
    public static Object spawn(Ctx cx, String name, Body body, long capacity, OnFull onFull) {
        return cx.point() ? cx.defer(c -> spawnNow(c, name, body, capacity, onFull, null)) : spawnNow(cx, name, body, capacity, onFull, null);
    }

    public static Object spawn(Ctx cx, String name, Body body) { return spawn(cx, name, body, 0, null); }

    /** Without {@code onFull} the mailbox has no limit. */
    private static Object spawnNow(Ctx cx, String name, Body body, long capacity, OnFull onFull, Actor supervisor) {
        cx.check();
        if (onFull != null && capacity < 1) throw Exits.panic("a mailbox needs a capacity of at least 1");
        Bounded b = onFull == null ? null : new Bounded((int) Math.min(capacity, Integer.MAX_VALUE), onFull);
        Actor a = new Actor(cx.fiber.rt, name, cx.env.group(), supervisor, b);
        a.launch(cx.worker, null, body);
        return a;
    }

    /** Sends this actor the events about {@code target}, each as what {@code to} makes of it. */
    public static Object watch(Ctx cx, Actor target, Actor.Map to) {
        return cx.point() ? cx.defer(c -> watchNow(c, target, to)) : watchNow(cx, target, to);
    }

    private static Object watchNow(Ctx cx, Actor target, Actor.Map to) {
        cx.check();
        target.watchedBy(cx.env.actor(), to, cx.worker);
        return null;
    }

    // ---- For supervisors ----

    /** An actor whose end this one hears of, as {@link Host#childDown}, and can start again. */
    public static Object startChild(Ctx cx, String name, Body body, long capacity, OnFull onFull) {
        return cx.point() ? cx.defer(c -> spawnNow(c, name, body, capacity, onFull, c.env.actor()))
            : spawnNow(cx, name, body, capacity, onFull, cx.env.actor());
    }

    /** Ends its body and waits for that. The mailbox stays. */
    public static Object haltChild(Ctx cx, Actor child) { return cx.point() ? cx.defer(c -> haltNow(c, child)) : haltNow(cx, child); }

    private static Object haltNow(Ctx cx, Actor child) {
        cx.check();
        child.halt(cx.worker);
        Wait w = child.until(Actor.Phase.HALTED, cx.fiber);
        return w == null ? null : cx.pause(w);
    }

    public static Object restartChild(Ctx cx, Actor child, Body body) {
        return cx.point() ? cx.defer(c -> restartNow(c, child, body)) : restartNow(cx, child, body);
    }

    private static Object restartNow(Ctx cx, Actor child, Body body) {
        cx.check();
        child.restart(cx.worker, body);
        return null;
    }

    /** It is not started again: closes its mailbox and tells the watchers {@code reason}. */
    public static Object releaseChild(Ctx cx, Actor child, Object reason) {
        return cx.point() ? cx.defer(c -> releaseNow(c, child, reason)) : releaseNow(cx, child, reason);
    }

    private static Object releaseNow(Ctx cx, Actor child, Object reason) {
        cx.check();
        child.close(cx.worker, reason);
        return null;
    }
}

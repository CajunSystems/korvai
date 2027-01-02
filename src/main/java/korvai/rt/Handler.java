package korvai.rt;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import korvai.ClauseDef;
import korvai.EffectTag;
import korvai.Exit;
import korvai.Failure;
import korvai.HandlerDef;
import korvai.Op;
import korvai.Panic;
import korvai.Pos;
import korvai.Unwind;

/**
 * An installed handler, and the frame of its {@code handle}. A clause that always ends in {@code resume(x)} is a plain call by
 * whoever performs the operation. For any other the fiber leaves its body up to here, and the frames of that are a
 * {@link Resumption} for the clause, which runs in the place of the {@code handle}.
 *
 * <p>Other fibers that the body has started cannot do that, and neither may they run a clause that has to take turns with the
 * others. They send a {@link Request} to the fiber that has the body, its {@link #owner}, which deals with it at its next
 * operation, or at once if it waits.
 */
public final class Handler extends Frame {
    static final String FAIL = "Fail", ACTOR = "Actor", GEN = "Gen";

    private final HandlerDef def;
    private final Fn[] clauses;
    private final Fn ret;
    private final Pos pos;
    private final Node node;
    /** Cancelled when the body is given up, so that it performs nothing any more but what its {@code finally} blocks do. */
    private final Region region;
    /** Around the {@code handle}, or whoever has resumed the body since. */
    private Env outer;

    /** The fiber that has the body. Another one if that has called {@code resume}. */
    volatile Fiber owner;
    private volatile boolean finished;
    /** A clause has ended without going on with the body. */
    private boolean givenUp;
    /** The owner runs a clause as a plain call that others have to wait for. */
    private boolean busy;
    /** The innermost handler around the operation that {@link #busy} is about. */
    private Handler asking;
    /** One of those from {@link #asking} up to this has been asked for something, and has to wait until this is not busy. */
    private boolean holdsUp;

    /** The same as {@link #busy}, for the handlers around this that change a {@code var} which the clause does too. Or null. */
    private Turn turn;
    /** Clauses of handlers in the body that this has to wait for, the last one first. Some may be over. */
    private Held held;
    private record Held(Turn by, Held next) { }

    /** Created with the first request. */
    private volatile Mailbox<Request> requests;
    /** Those that had to wait for a {@link Turn}. They came before the others. Only for the owner. */
    private java.util.ArrayDeque<Request> waiting;
    /** Those that are answered when the body has ended. */
    private Request stop;
    /** Where the owners before this one send what wakes them, as something in the body may still have them for its fiber. */
    private Forward forward;

    /** In a {@link Chain}: the frame before this one. */
    Frame before;

    /** The body, after it has been left for the operation that follows. */
    private Chain left;
    private int op;
    private Object[] args;
    private Env env;
    /** Or else a clause that was called directly has failed. */
    private Exit raised;

    // The last one for which a clause was called directly, and where that ran.
    private Env from, direct;

    /** Whoever wakes a fiber that has had a body wakes this one too. */
    static final class Forward { volatile Fiber to; }

    private Handler(HandlerDef def, Fn[] clauses, Fn ret, Env outer, Fiber owner, Pos pos) {
        this.def = def;
        this.clauses = clauses;
        this.ret = ret;
        this.outer = outer;
        this.owner = owner;
        this.pos = pos;
        node = new Node(key(def.getEffect()), this, outer.handlers());
        region = new Region(outer.region(), owner).link();
    }

    private static Object key(EffectTag e) { return e.getBuiltin() ? e.getName().intern() : e; }

    Env outer() { return outer; }

    /** Whether a failure with {@code error} is for this handler of {@code Fail}. Others go on to the next. */
    boolean takes(Object error) { return def.takes(error); }

    /** Whether {@code f} is in a deterministic run and this is not. */
    boolean isOutside(Fiber f) { return owner.rt != f.rt; }

    /** The body goes on inside of {@code e}. */
    void outer(Env e) {
        outer = e;
        node.next = e.handlers();
        from = direct = null;
    }

    void resumedIn(Region r, Ctx cx) { region.resumedIn(r, cx.fiber, cx.worker); }

    /** Whether another fiber could need {@code h} or one around it. Not for {@code Fail}, which stays in its fiber, unless its body has moved. */
    static boolean canBeAsked(Handler h) {
        for (; h != null; h = h.enclosing()) if (h.node.effect != FAIL || h.forward != null) return true;
        return false;
    }

    /** The next handler that the owner has to serve. */
    Handler enclosing() { return outer.within(); }

    @Override public Pos pos() { return pos; }

    // ---- The body ----

    /**
     * {@code handle body() with ...}. {@code clauses} are in the order of the operations, and those that are not tail-resumptive get
     * {@code resume} after the arguments. {@code ret} gets the result, unless it is null. May give a {@link TailCall}.
     */
    public static Object handle(HandlerDef def, Fn body, Fn[] clauses, Fn ret, Ctx cx, Pos pos) {
        return new Handler(def, clauses, ret, cx.env, cx.fiber, pos).start(cx, body);
    }

    private Object start(Ctx cx, Fn body) {
        Env o = outer;
        int depth = cx.depth;
        cx.env = new Env(region, o.group(), o.actor(), o.ownsMailbox(), o.masked(), node, this, o.turn());
        Object v = null;
        Exit x = null;
        try {
            v = Code.call(cx, body, pos);
        } catch (Throwable t) {
            x = Exits.of(t);
        }
        cx.depth = depth;
        if (!cx.unwinding) return ended(cx, v, x);
        if (cx.target != this) {
            cx.push(this);
            return null;
        }
        cx.target = null;
        cx.unwinding = false;
        Chain frames = cx.chain;
        cx.chain = new Chain();
        return performed(cx, frames);
    }

    /** The body has performed {@link #op}, and this is resumed next. */
    void left(Chain body) { left = body; }

    @Override public Object resume(Ctx cx, Object v) {
        Chain body = left;
        if (body == null) return ended(cx, v, null);
        left = null;
        return performed(cx, body);
    }

    @Override public Object resumeThrow(Ctx cx, Throwable t) { return ended(cx, null, Exits.of(t)); }

    private Object ended(Ctx cx, Object v, Exit x) {
        Env o = outer;
        cx.env = o;
        if (x instanceof Aborted a) {
            // Fibers that the body has started may still use this while something in there has to clean up.
            boolean open = !a.kept.isEmpty();
            if (a.to == this && open) return clause(cx, 0, new Object[] {a.error}, isApart(a.region), new Resumption(this, a.kept, a.env, null, null));
            if (open) throw a.keep(cx, this);
            over(cx.worker);
            if (a.to != this) throw a;
            ClauseDef c = def.getClauses()[0];
            Object[] args = c.getTailResumptive() ? new Object[] {a.error} : new Object[] {a.error, new Resumption(this, a.kept, o, null, null)};
            return clauses[0].enter(cx, args, c.getPos());
        }
        over(cx.worker);
        if (x != null) throw x;
        // A body that was given up can still end like this, if its `finally` blocks end a `handle` in there. Nobody gets that.
        return ret == null || givenUp ? v : ret.enter1(cx, v, pos);
    }

    /** Nobody can use it any more. */
    private void over(Worker w) {
        finished = true;
        region.close();
        if (waiting != null) for (Request r; (r = waiting.poll()) != null; ) refuse(r, w);
        Mailbox<Request> q = requests;
        if (q != null) for (Request r; (r = q.poll()) != null; ) refuse(r, w);
        if (stop != null) stop.answer(null, null, w);
        if (forward != null) forward.to = null;
    }

    private void refuse(Request r, Worker w) { r.answer(null, r.kind == Request.Kind.STOP ? null : exited(), w); }

    private Panic exited() { return Exits.panic("the handler for " + def.getEffect().getName() + " has already returned"); }

    // ---- Operations ----

    /** Compiled code calls these for the effects of the program. */
    public static Object perform(Ctx cx, Op op, Pos pos) {
        Handler h = of(cx, op);
        int i = op.getIndex();
        if (cx.point(op, pos)) return h.defer(cx, i, pos, NOTHING);
        Fn simple = h.simple(cx, i);
        if (simple == null) return h.performNow(cx, i, NOTHING, pos);
        try {
            return Code.force(simple.enter0(cx, pos), cx);
        } catch (Throwable t) {
            return h.raise(cx, Exits.of(t));
        }
    }

    public static Object perform(Ctx cx, Op op, Object a, Pos pos) {
        Handler h = of(cx, op);
        int i = op.getIndex();
        if (cx.point(op, pos)) return h.defer(cx, i, pos, a);
        Fn simple = h.simple(cx, i);
        if (simple == null) return h.performNow(cx, i, new Object[] {a}, pos);
        try {
            return Code.force(simple.enter1(cx, a, pos), cx);
        } catch (Throwable t) {
            return h.raise(cx, Exits.of(t));
        }
    }

    public static Object perform(Ctx cx, Op op, Object[] args, Pos pos) {
        Handler h = of(cx, op);
        return cx.point(op, pos) ? h.defer(cx, op.getIndex(), pos, args) : h.performNow(cx, op.getIndex(), args, pos);
    }

    /** For the built-in effects. */
    Object perform(Ctx cx, String op, Pos pos, Object... args) {
        ClauseDef[] cs = def.getClauses();
        for (int i = 0; i < cs.length; i++) if (cs[i].getOp().getName().equals(op)) return cx.point(op, pos) ? defer(cx, i, pos, args) : performNow(cx, i, args, pos);
        throw new AssertionError(op);
    }

    private Object defer(Ctx cx, int op, Pos pos, Object... args) {
        return cx.defer(def.getClauses()[op].getOp(), pos, c -> performNow(c, op, args, pos));
    }

    private static final Object[] NOTHING = {};

    private static Handler of(Ctx cx, Op op) {
        Handler h = Node.find(cx.env.handlers(), op.getEffect());
        if (h == null) throw Exits.panic("there is no handler for " + op.getEffect().getName());
        return h;
    }

    /** The clause if it does nothing but compute, and can be called with nothing around it. */
    private Fn simple(Ctx cx, int op) {
        if (cx.fiber != owner || finished || !def.getClauses()[op].getSimple()) return null;
        cx.check();
        return clauses[op];
    }

    private Object performNow(Ctx cx, int op, Object[] args, Pos pos) {
        cx.at = pos;
        cx.check();
        if (finished) throw new Panic(exited().getMsg(), pos, java.util.List.of());
        boolean own = cx.fiber == owner;
        ClauseDef c = def.getClauses()[op];
        // What is around a deterministic run is not part of it, so only what cannot tell runs in there.
        if (c.getTailResumptive() && (own || !def.getSerial() && (c.getSimple() || !isOutside(cx.fiber)))) return direct(cx, op, args, own);
        if (!own) return Request.send(cx, this, new Request(Request.Kind.PERFORM, cx, op, args, null), pos);
        this.op = op;
        this.args = args;
        env = cx.env;
        return cx.leaveFor(this);
    }

    // ---- Clauses that are called directly ----

    private Object direct(Ctx cx, int op, Object[] args, boolean own) {
        Env saved = cx.env;
        boolean serial = def.getSerial();
        Turn mine = own ? startTurn(saved.turn()) : null;
        Env inner = own && from == saved ? direct : directly(saved, serial);
        if (own) {
            from = saved;
            direct = inner;
            if (serial) {
                busy = true;
                asking = saved.within();
                turn = mine;
            }
        }
        if (mine != null) inner = inner.in(mine);
        int depth = cx.depth;
        cx.env = inner;
        cx.depth = depth + 1;
        Object v = null;
        Exit x = null;
        try {
            v = Code.force(clauses[op].enter(cx, args, def.getClauses()[op].getPos()), cx);
        } catch (Throwable t) {
            x = Exits.of(t);
        }
        cx.depth = depth;
        Direct end = x == null && !cx.unwinding && own && !serial ? null : new Direct(saved, own);
        if (cx.unwinding) {
            cx.push(end);
            return null;
        }
        if (end != null) return end.go(cx, v, x);
        cx.env = saved;
        return v;
    }

    /** A clause of this has failed in the owner's own call. That ends the {@code handle}, so nothing in the body gets to see it. */
    private Object raise(Ctx cx, Exit x) {
        // Another handler gets the failure, or this is cancelled. Both end the body too.
        if (x instanceof Unwind) throw x;
        raised = x;
        env = cx.env;
        return cx.leaveFor(this);
    }

    /** Where a clause runs that is called in {@code e}: with the handlers around this one, but cancelled with who performs the operation. */
    private Env directly(Env e, boolean serial) {
        Env o = outer;
        // One that takes turns is not cancelled before its end.
        boolean apart = serial && !e.masked();
        return new Env(
            apart ? o.region() : e.region(), o.group(), o.actor(), e.ownsMailbox() && o.ownsMailbox(), apart ? o.masked() : e.masked(),
            node.next, e.within(), e.turn());
    }

    /** What comes after such a clause. */
    private final class Direct extends Machine {
        private final Env saved;
        private final boolean own;

        Direct(Env saved, boolean own) {
            this.saved = saved;
            this.own = own;
        }

        @Override Object go(Ctx cx, Object v, Exit x) {
            cx.env = saved;
            if (at == 0 && own && def.getSerial()) {
                assert owner == cx.fiber : "a clause that takes turns has left the owner of its handler";
                busy = false;
                if (turn != null) turn.end(cx);
                turn = null;
                if (holdsUp || isAsked()) cx.fiber.wanted = true;
                holdsUp = false;
            }
            // Without turns, the body of a handler in there may have gone to another fiber meanwhile, and this with it.
            if (at == 0 && x != null && own && owner == cx.fiber) return raise(cx, x);
            if (at == 0 && x != null && (x instanceof Aborted || !(x instanceof Unwind))) {
                // It belongs to the `handle`, so that is where its failure surfaces, and this is cancelled. A `finally` block in the
                // clause waits for that.
                at = 1;
                Exit raised = x;
                if (x instanceof Aborted a) {
                    if (!a.kept.isEmpty()) {
                        cx.env = a.env;
                        cx.chain.append(a.kept);
                    }
                    raised = new Failure(a.error, a.pos);
                }
                cx.push(this);
                Chain rest = cx.chain;
                cx.chain = new Chain();
                Object r = Request.send(cx, Handler.this, new Request(Request.Kind.RAISE, cx, 0, null, raised), pos);
                cx.chain.append(rest);
                return r;
            }
            if (x != null) throw x;
            return v;
        }
    }

    // ---- Clauses that run here ----

    /**
     * Whether an operation in {@code r} is one of a {@code finally} block in the body, or of what was started in one. Then nothing cancels the
     * clause either.
     */
    private boolean isApart(Region r) { return !r.isPartOf(region); }

    /** The body, whose {@code frames} these are, has been left for an operation. */
    Object performed(Ctx cx, Chain frames) {
        Object[] a = args;
        Resumption r = new Resumption(this, frames, env, null, null);
        Exit x = raised;
        args = null;
        env = null;
        raised = null;
        return x == null ? clause(cx, op, a, isApart(r.env.region()), r) : new End(r, outer, false).go(cx, null, x);
    }

    private Object clause(Ctx cx, int op, Object[] args, boolean isApart, Resumption r) {
        Env o = outer;
        ClauseDef c = def.getClauses()[op];
        boolean tail = c.getTailResumptive();
        if (!tail) {
            args = java.util.Arrays.copyOf(args, args.length + 1);
            args[args.length - 1] = r;
        }
        Turn by = Turn.live(r.request != null ? r.request.turn : r.env.turn());
        r.turn = startTurn(by);
        r.clause = isApart ? o.masked(cx.fiber) : o;
        r.inTurn = cx.env = r.clause.in(r.turn != null ? r.turn : by);
        int depth = cx.depth;
        cx.depth = depth + 1;
        Object v = null;
        Exit x = null;
        try {
            v = Code.force(clauses[op].enter(cx, args, c.getPos()), cx);
        } catch (Throwable t) {
            x = Exits.of(t);
        }
        cx.depth = depth;
        if (cx.unwinding) {
            if (!r.usedBy(cx.fiber)) cx.push(new End(r, o, tail));
            else if (r.clause != o) cx.push(new Resumption.Restore(o));
            return null;
        }
        return new End(r, o, tail).go(cx, v, x);
    }

    /** What comes after a clause. If that has not resumed the body, nobody will, and the {@code finally} blocks in there run. */
    final class End extends Machine {
        private final Resumption r;
        private final Env around;
        /** The clause gives what it resumes with. */
        private final boolean resumes;

        End(Resumption r, Env around, boolean resumes) {
            this.r = r;
            this.around = around;
            this.resumes = resumes;
        }

        /** Nothing is left to do here, as {@code resume} was the last thing in the clause. */
        boolean isSpent(Fiber f) { return r.usedBy(f) && r.clause == around; }

        @Override Object go(Ctx cx, Object v, Exit x) {
            cx.env = around;
            r.endTurn(cx);
            if (x instanceof Aborted a) throw a.keep(cx, this);
            if (resumes && x == null) return r.result(cx, v);
            if (r.close()) {
                givenUp = true;
                // The body still has to clean up, and that can end more of what is around here.
                if (x instanceof Left l) l.settle();
                // Before the fiber that has performed the operation ends, as others in the body may wait for that one.
                region.why = x;
                if (!region.isBeingCancelled()) region.isGivenUp = true;
                boolean isApart = isApart(r.request != null ? r.request.region : r.env.region());
                region.cancel(cx.worker);
                if (r.request != null && r.request.kind != Request.Kind.STOP) r.request.answer(null, Left.to(around.region()), cx.worker);
                if (!r.frames.isEmpty() || r.wait != null) {
                    cx.chain.append(r.frames);
                    cx.push(Handler.this);
                    cx.push(new Outcome(around, v, x, isApart));
                    cx.env = r.env;
                    r.servesAgain(cx.fiber);
                    // Something in a `finally` block goes on waiting. It gets no result from this handler any more, though.
                    if (r.wait != null) return cx.waitAgain(r.wait);
                    return cx.goOn(null, r.request == null ? Left.to(around.region(), x) : null);
                }
                over(cx.worker);
            } else if (!r.usedBy(cx.fiber) && !finished && owner != cx.fiber) {
                // Another fiber has resumed the body and is not done with it, but this ends the `handle`.
                cx.push(new Outcome(around, v, x, false));
                Chain rest = cx.chain;
                cx.chain = new Chain();
                Object s = Request.send(cx, Handler.this, new Request(Request.Kind.STOP, cx, 0, null, null), pos);
                cx.chain.append(rest);
                return s;
            }
            if (x != null) throw x;
            return v;
        }

        @Override public Pos pos() { return pos; }
    }

    /** What a clause has come to, for when the body that it has given up is over. */
    private static final class Outcome extends Frame {
        private final Env around;
        private final Object value;
        private final Exit exit;
        /** The clause was called for a {@code finally} block. */
        private final boolean isCleanup;

        Outcome(Env around, Object value, Exit exit, boolean isCleanup) {
            this.isCleanup = isCleanup;
            this.around = around;
            this.value = value;
            this.exit = exit;
        }

        @Override public Object resume(Ctx cx, Object v) {
            cx.env = around;
            if (exit != null) throw exit;
            return value;
        }

        @Override public Object resumeThrow(Ctx cx, Throwable t) {
            Exit x = Exits.of(t);
            cx.env = around;
            if (x instanceof Aborted a) throw a.keep(cx, this);
            Host h = cx.fiber.rt.host;
            // Something that ends more than the body: it did so before the clause was called, or was further out than what that has come to.
            if (x instanceof Left l ? l.ends(around.region()) || l.staysFor(cx, around.region(), exit) : x instanceof Failure) {
                // Without a `finally` block, two fibers have failed at the same time, and then one of the errors is lost.
                if (exit instanceof Panic || isCleanup && exit instanceof Failure) h.report("a 'finally' block crashed: " + h.describe(exit));
                throw x;
            }
            // Nobody waits for how the body ends, but a crash is a bug.
            if (x instanceof Panic) h.report("the body of a handler that did not resume it crashed: " + h.describe(x));
            return resume(cx, null);
        }
    }

    // ---- For other fibers ----

    boolean isAsked() {
        Mailbox<Request> q = requests;
        return q != null && !q.isEmpty() || waiting != null && !waiting.isEmpty();
    }

    /**
     * For a clause of this that is performed in {@code by}. Null if no handler around this has to wait for it. If a clause of this has
     * called {@code resume} in another fiber, those around it belong to a different one, and do not wait.
     */
    private Turn startTurn(Turn by) {
        if (def.getChanges().length == 0) return null;
        Handler last = null;
        for (Handler h = enclosing(); h != null; h = h.enclosing()) if (def.sharesWith(h.def)) last = h;
        return last == null ? null : new Turn(by, this, last);
    }

    void heldBy(Turn t) {
        holder();
        held = new Held(t, held);
    }

    /** The turn that this has to wait for, or null. */
    private Turn holder() {
        while (held != null && !held.by.isOpen()) held = held.next;
        return held == null ? null : held.by;
    }

    /** One that this had to wait for is over. */
    void goesOn(Ctx cx) {
        Fiber o = owner;
        if (o == cx.fiber) {
            if (isAsked()) o.wanted = true;
            return;
        }
        o.wanted = true;
        o.wake(cx.worker);
    }

    /** The next request that can be dealt with now, or null. Those before it are kept. */
    private Request next(boolean take) {
        Turn t = holder();
        Mailbox<Request> q = requests;
        if (t != null && q != null) {
            if (waiting == null) waiting = new java.util.ArrayDeque<>();
            for (Request r; (r = q.poll()) != null; ) waiting.add(r);
        }
        if (waiting != null) for (var i = waiting.iterator(); i.hasNext(); ) {
            Request r = i.next();
            // The others end the whole `handle`, and run no clause.
            if (t != null && r.kind == Request.Kind.PERFORM && !t.has(r.turn)) continue;
            if (take) i.remove();
            return r;
        }
        return t == null && take && q != null ? q.poll() : null;
    }

    /**
     * Whether the owner, which is in the body, can do now what somebody else has asked for. Not while it runs a clause of this, or of
     * a handler around this for an operation in the body of this. The clause would be put aside with the body, and what runs instead
     * could wait for its turn after it.
     */
    boolean isPending() {
        if (busy || !isAsked() || holder() != null && next(false) == null) return false;
        for (Handler h = enclosing(); h != null; h = h.enclosing()) if (h.busy && h.isAskedThrough(this)) {
            h.holdsUp = true;
            return false;
        }
        return true;
    }

    /** False for the handlers in the clause itself. */
    private boolean isAskedThrough(Handler inner) {
        for (Handler h = asking; h != this; h = h.enclosing()) if (h == inner) return true;
        return false;
    }

    void request(Request r, Worker from) {
        Mailbox<Request> q = requests;
        if (q == null) {
            q = new Mailbox<>();
            if (!REQUESTS.compareAndSet(this, null, q)) q = requests;
        }
        q.offer(r);
        if (finished) {
            refuse(r, from);   // the owner may not have seen it any more
            return;
        }
        Fiber o = owner;
        o.wanted = true;
        o.wake(from);
    }

    /** Runs as a frame: does what the next request asks for, while the body, whose {@code frames} these are, waits for {@code w}. */
    Frame serving(Chain frames, Env e, Wait w) {
        Request q = next(true);
        Resumption r = new Resumption(this, frames, e, w, q);
        return new Frame() {
            @Override public Object resume(Ctx cx, Object none) {
                if (q.kind == Request.Kind.PERFORM) {
                    boolean isApart = isApart(q.region);
                    if (!region.cancelled || isApart) return clause(cx, q.op, q.args, isApart, r);
                    // It was sent before the body was cancelled, and whoever has sent it is in there. No clause may run any more
                    // after one that has failed.
                    q.answer(null, Left.to(outer.region()), cx.worker);
                    cx.env = outer;
                    return r.result(cx, null);
                }
                Env o = cx.env = outer;
                Exit x = q.raised;
                if (x == null) {
                    stop = q;
                    x = Left.to(q.region);
                } else if (x instanceof Failure f) x = Operations.failure(cx, f.getError(), f.getPos(), f.getPast());
                return new End(r, o, false).go(cx, null, x);
            }
        };
    }

    /** {@code f} goes on with the body, which another fiber has left. */
    void moveTo(Fiber f, Chain frames) {
        ownedBy(f);
        adopt(frames, f);
        f.wanted = true;
    }

    /**
     * Also if it comes with a body around it, as it may leave that one later. All owners so far wake {@code f} from now on, each
     * directly.
     */
    void ownedBy(Fiber f) {
        if (forward == null) forward = new Forward();
        forward.to = f;
        owner.forwardTo(forward);
        owner = f;
        f.hasOthers = true;
    }

    static void adopt(Chain frames, Fiber f) {
        for (Frame x = frames.head; x != null; x = x.next) {
            if (x instanceof Handler h) h.ownedBy(f);
            // A clause may not have gone on with its body yet, which is only there then.
            else if (x instanceof End e) e.r.moveTo(f);
        }
    }

    private static final VarHandle REQUESTS = Handles.of(MethodHandles.lookup(), "requests", Mailbox.class);
}

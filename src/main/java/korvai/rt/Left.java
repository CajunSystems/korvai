package korvai.rt;

import korvai.Exit;
import korvai.Failure;
import korvai.Panic;
import korvai.Unwind;

/**
 * What code gets that is cut off, since it was cancelled, a handler has given it up or an error has left it. All of it ends up to the
 * place where something else goes on. A clause or a fiber that has only resumed the code can be in between, as well as {@code finally}
 * blocks, which no region tells of this. Those must not take it for an end of their own, such as the limit of a {@code timeout}.
 */
final class Left extends Unwind {
    /** Where it goes on. Null if that is outside of everything, or if there is a {@link #cancelled}. */
    private final Region to;
    /** This is in what was cancelled. How much that is can still grow, until this is {@link #settled}. */
    private final Region cancelled;

    /** What the clause has failed with that has given this up, or null. It goes on with that, so nothing that comes later counts more. */
    private final Exit why;

    /** What counts instead of this, if that is known already. Other threads can have this too, and see all of it or nothing. */
    private volatile Left settled;

    private Left(Region to, Region cancelled, Exit why) {
        this.to = to;
        this.cancelled = cancelled;
        this.why = why;
    }

    static Left to(Region r) { return to(r, null); }

    static Left to(Region r, Exit why) { return new Left(r, null, why); }

    static Left cancelled(Region r) { return new Left(null, r, null); }

    /**
     * Other code runs before this goes on, and what is cancelled only then is not the reason for this. Goes through all that is around it, so it is only for
     * who keeps this meanwhile.
     */
    void settle() {
        if (cancelled == null || settled != null) return;
        Region r = cancelled.outermostCancelled();
        settled = new Left(r.outside(), null, r.why);
    }

    /** Null if that is outside of everything. Only few want to know, so it is not looked for before. */
    private Region to() {
        if (cancelled == null) return to;
        Left s = settled;
        return s != null ? s.to : cancelled.outermostCancelled().outside();
    }

    private Exit why() {
        if (cancelled == null) return why;
        Left s = settled;
        return s != null ? s.why : cancelled.outermostCancelled().why;
    }

    /** Whether {@code r} ends too. */
    boolean ends(Region r) {
        Region to = to();
        return r != to && (to == null || r != null && r.isInside(to));
    }

    /** Whether {@code r} ends too, and would not by itself: it is not cancelled, or that ends less than this. */
    boolean endsMoreOf(Region r) { return ends(r) && (!r.isBeingCancelled() || ends(cancelled(r).to())); }

    /**
     * Whether a clause of the handler in {@code around} has given up the body with something that counts more than {@code later}, which is what
     * the next one has come to, for a {@code finally} block in there.
     */
    boolean staysFor(Ctx cx, Region around, Exit later) {
        return later != null && why() instanceof Exit first && first != later && to() == around && !isFurther(cx, later, first);
    }

    /** Whether {@code x} counts, although {@code first} has come before it, as that would not have ended as much. A crash always stays. */
    static boolean isFurther(Ctx cx, Exit x, Exit first) {
        if (first instanceof Left f && f.why() instanceof Exit why) return isFurther(cx, x, why);
        // One that ends the fiber, as nothing in there handles it.
        if (x instanceof Failure) return first instanceof Left f && !f.ends(cx.fiber.region());
        if (!(x instanceof Left l)) return false;
        if (l.why() instanceof Exit why && isFurther(cx, why, first)) return true;
        return first instanceof Left f ? l.ends(f.to()) : first instanceof Failure && cx.fiber instanceof Forked own && l.ends(own.scope());
    }
}

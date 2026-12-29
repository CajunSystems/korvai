package korvai.rt;

import korvai.Exit;

/**
 * A function of the runtime itself that calls others which may pause. It is its own frame. Its steps are the cases of a
 * {@code switch} on {@link #at}, and each gets what the call that ended the one before came to.
 */
abstract class Machine extends Frame {
    int at;

    /** {@code v} is what the last call gave, or {@code x} is how it ended instead. */
    abstract Object go(Ctx cx, Object v, Exit x);

    final Object start(Ctx cx) { return go(cx, null, null); }

    @Override public final Object resume(Ctx cx, Object v) { return go(cx, v, null); }
    @Override public final Object resumeThrow(Ctx cx, Throwable t) { return go(cx, null, Exits.of(t)); }

    /** Pauses: gives what {@link #go} has to return. */
    final Object pause(Ctx cx, Wait w) {
        cx.pause(w);
        cx.push(this);
        return null;
    }
}

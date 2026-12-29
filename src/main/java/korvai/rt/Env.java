package korvai.rt;

/**
 * The part of a {@link Ctx} that depends on where in the program it is, and not on the fiber alone. Whoever changes it leaves a
 * frame behind that sets it back. Handlers will be here too.
 */
record Env(
    Region region, Group group, Actor actor,
    /** Not so in forked fibers, which share the actor's address but may not read its mailbox. */
    boolean ownsMailbox,
    /** In a {@code finally} block, which cancelling does not interrupt. */
    boolean masked
) {
    /** A new region each time, as a scope or a time limit inside it can be cancelled. */
    Env masked(Fiber f) { return new Env(new Region(null, f), group, actor, ownsMailbox, true); }

    Env in(Region r, Group g) { return new Env(r, g, actor, ownsMailbox, masked); }
    Env in(Region r) { return new Env(r, group, actor, ownsMailbox, masked); }
}

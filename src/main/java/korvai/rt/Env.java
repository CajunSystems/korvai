package korvai.rt;

/**
 * The part of a {@link Ctx} that depends on where in the program it is, and not on the fiber alone. Whoever changes it leaves a
 * frame behind that sets it back.
 */
record Env(
    Region region, Group group, Actor actor,
    /** Not so in forked fibers, which share the actor's address but may not read its mailbox. */
    boolean ownsMailbox,
    /** In a {@code finally} block, which cancelling does not interrupt. */
    boolean masked,
    /** The handlers that operations go to, innermost first, or null. */
    Node handlers,
    /** The innermost handler whose body the fiber is in, and that it has to serve. */
    Handler within,
    /** The innermost clause that this is a part of and that others wait for, or null. It may be over. See {@link Turn#live}. */
    Turn turn
) {
    /** For the start of a fiber. */
    Env(Region region, Group group, Actor actor, boolean ownsMailbox, Node handlers, Turn turn) {
        this(region, group, actor, ownsMailbox, false, handlers, null, turn);
    }

    /** A new region each time, as a scope or a time limit inside it can be cancelled. */
    Env masked(Fiber f) { return new Env(Region.apart(region, f), group, actor, ownsMailbox, true, handlers, within, turn); }

    Env with(Node h) { return new Env(region, group, actor, ownsMailbox, masked, h, within, turn); }

    Env in(Region r, Group g) { return new Env(r, g, actor, ownsMailbox, masked, handlers, within, turn); }

    Env in(Turn t) { return t == turn ? this : new Env(region, group, actor, ownsMailbox, masked, handlers, within, t); }
}

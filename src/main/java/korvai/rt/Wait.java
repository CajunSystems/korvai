package korvai.rt;

/** What a paused fiber waits for. It may be woken for any reason, and then looks here whether the wait is over. */
abstract class Wait extends Member {
    /** The types of the program may not say that something waits for this, see {@link Worker#await}. */
    boolean hidden;

    /** Whether {@link #take} has something to give. Changes nothing. Only the fiber itself calls this. */
    abstract boolean ready();

    /** What the operation gives, or throws. Called once, when this is {@link #ready}. */
    abstract Object take(Ctx cx);

    /** The fiber was cancelled and will not look again. */
    void abandon(Ctx cx) { }
}

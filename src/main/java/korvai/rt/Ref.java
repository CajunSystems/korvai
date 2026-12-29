package korvai.rt;

import korvai.Opaque;

/** Where a message can go: to an actor, or as the answer to an {@link Ask}. */
public interface Ref extends Opaque {
    /** Never waits. {@code from} is the worker that the caller runs on, or null. */
    void deliver(Object message, Ctx from);

    String name();

    @Override default String getShown() { return "Ref(" + name() + ")"; }
    @Override default String getTypeName() { return "Ref"; }
}

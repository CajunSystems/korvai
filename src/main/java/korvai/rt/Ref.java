package korvai.rt;

import korvai.Opaque;

/** Where a message can go right here: to an actor, or as the answer to an {@link Ask}. */
public interface Ref extends Recipient, Opaque {
    /** Never waits. {@code from} is the worker that the caller runs on, or null. */
    void deliver(Object message, Ctx from);

    String name();

    /** The node of a cluster that it is on. Null if that is this program and the program is not in a cluster. */
    default ClusterNode node() { return null; }

    @Override default String getShown() { return "Ref(" + (node() == null ? "" : node().name() + "/") + name() + ")"; }
    @Override default String getTypeName() { return "Ref"; }
}

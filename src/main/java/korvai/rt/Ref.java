package korvai.rt;

/** Where a message can go: to an actor, or as the answer to an {@link Ask}. */
public interface Ref {
    /** Never waits. {@code from} is the worker that the caller runs on, or null. */
    void deliver(Object message, Ctx from);
}

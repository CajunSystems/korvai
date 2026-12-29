package spindle;

/** What a message can be sent to: an actor, or the reply address of an {@link Ask}. */
public interface Ref {
    void deliver(Object m, Ctx from);
}

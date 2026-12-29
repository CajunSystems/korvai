package korvai.rt;

/** One of the handlers around some code, or the edge of a fiber. They are linked from the inside to the outside. */
final class Node {
    /** What it handles: the {@code EffectTag}, or the name if that is a built-in one. Null for an edge. */
    final Object effect;
    final Handler handler;
    /** Changes if the body goes on somewhere else: what it does not handle goes to the handlers around whoever resumed it. */
    volatile Node next;
    /** This is the edge of an actor, which has a mailbox of its own. */
    private final boolean ofActor;

    Node(Object effect, Handler handler, Node next) {
        this.effect = effect;
        this.handler = handler;
        this.next = next;
        ofActor = false;
    }

    private Node(Node next, boolean ofActor) {
        effect = handler = null;
        this.next = next;
        this.ofActor = ofActor;
    }

    /** For a new fiber that is started in {@code around}. A failure in it goes no further than this. */
    static Node edge(Node around, boolean ofActor) { return around == null ? null : new Node(around, ofActor); }

    /** The innermost handler of {@code effect}, or null. */
    static Handler find(Node n, Object effect) {
        for (; n != null; n = n.next) {
            if (n.effect == effect) return n.handler;
            if (n.ofActor && effect == Handler.ACTOR) return null;
        }
        return null;
    }

    /** The handler that a failure goes to, or null if it ends the fiber. */
    static Handler ofFailure(Node n) {
        for (; n != null && n.effect != null; n = n.next) if (n.effect == Handler.FAIL) return n.handler;
        return null;
    }

    /** Whether there is a handler for {@code Fail} between {@code from} and {@code to}. */
    static boolean failsBetween(Node from, Node to) {
        for (Node n = from; n != null && n != to; n = n.next) if (n.effect == Handler.FAIL) return true;
        return false;
    }
}

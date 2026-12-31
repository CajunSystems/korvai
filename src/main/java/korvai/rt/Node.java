package korvai.rt;

import java.util.ArrayList;
import java.util.List;
import korvai.Exploration;

/** One of the handlers around some code, or the edge of a fiber, or where the inputs of a property come from. They are linked from the inside to the outside. */
final class Node {
    /** What it handles: the {@code EffectTag}, or the name if that is a built-in one. Null for an edge. */
    final Object effect;
    final Handler handler;
    /** Changes if the body goes on somewhere else: what it does not handle goes to the handlers around whoever resumed it. */
    volatile Node next;
    /** This is the edge of an actor, which has a mailbox of its own. */
    private final boolean ofActor;
    /** For an entry for {@code Gen} that is no handler: where the inputs come from. */
    private final Exploration inputs;

    Node(Object effect, Handler handler, Node next) {
        this.effect = effect;
        this.handler = handler;
        this.next = next;
        ofActor = false;
        inputs = null;
    }

    /** What is around the body of {@code forAllSeeds}: the inputs come from {@code x}, and a failure in it goes no further. */
    static Node inputs(Node around, Exploration x) { return parts(new Node(around, false), x); }

    /** The same for what is inside of an input. A failure there is not kept in. */
    static Node parts(Node around, Exploration x) { return new Node(around, x); }

    private Node(Node next, Exploration inputs) {
        effect = Handler.GEN;
        handler = null;
        this.next = next;
        ofActor = false;
        this.inputs = inputs;
    }

    /** Where {@code Gen} without a handler gets its inputs, or null if that is nowhere. */
    static Exploration inputs(Node n) {
        for (; n != null; n = n.next) if (n.inputs != null) return n.inputs;
        return null;
    }

    private Node(Node next, boolean ofActor) {
        effect = handler = null;
        this.next = next;
        this.ofActor = ofActor;
        inputs = null;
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

    /** The handler that a failure with {@code error} goes to, or null if it ends the fiber. */
    static Handler ofFailure(Node n, Object error) {
        for (; n != null && n.effect != null; n = n.next) if (n.effect == Handler.FAIL && n.handler.takes(error)) return n.handler;
        return null;
    }

    /** The handlers for {@code Fail} between {@code from} and {@code to}. */
    static List<Handler> failsBetween(Node from, Node to) {
        List<Handler> out = List.of();
        for (Node n = from; n != null && n != to; n = n.next) if (n.effect == Handler.FAIL) {
            if (out.isEmpty()) out = new ArrayList<>(1);
            out.add(n.handler);
        }
        return out;
    }
}

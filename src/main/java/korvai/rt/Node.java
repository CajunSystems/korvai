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
    /** What was {@link #next} at first. */
    final Node origin;
    /** What {@link #effect} is for an entry that is no handler: operations of {@link #effects} go on after {@link #barrier}. */
    private static final Object PAST = new Object();
    private Node barrier;
    private java.util.Set<String> effects;
    /** The same as it is in the program, which is quicker to compare. */
    private String written;

    static Node past(Node around, Node barrier, java.util.Set<String> effects, String written) {
        Node n = new Node(PAST, null, around);
        n.barrier = barrier;
        n.effects = effects;
        n.written = written;
        return n;
    }

    /** Whether operations of {@code written} go past the handlers that begin at {@code mark} already, so that nothing is left to do. */
    boolean isPast(Node mark, boolean inside, Object written) {
        return effect == PAST && this.written == written && (inside ? barrier : barrier.origin) == mark;
    }

    private static String name(Object effect) { return effect instanceof korvai.EffectTag t ? t.getName() : (String) effect; }

    /** Whether this handles one of {@code names}, or is about where they go. */
    boolean isFor(java.util.Set<String> names) { return effect == PAST ? false : effect != null && names.contains(name(effect)); }

    private boolean passes(Object effect) { return this.effect == PAST && effects.contains(name(effect)); }

    /** Whether a fiber has its edge between {@code from} and {@code to}. */
    static boolean edgeBetween(Node from, Node to) {
        for (Node n = from; n != null && n != to; n = n.next) if (n.effect == null) return true;
        return false;
    }

    static boolean has(Node from, Node n) {
        for (; from != null; from = from.next) if (from == n) return true;
        return false;
    }

    Node(Object effect, Handler handler, Node next) {
        this.effect = effect;
        this.handler = handler;
        this.next = origin = next;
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
        this.next = origin = next;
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
        this.next = origin = next;
        this.ofActor = ofActor;
        inputs = null;
    }

    /** For a new fiber that is started in {@code around}. A failure in it goes no further than this. */
    static Node edge(Node around, boolean ofActor) { return around == null ? null : new Node(around, ofActor); }

    /** The innermost handler of {@code effect}, or null. */
    static Handler find(Node n, Object effect) {
        for (; n != null; n = n.next) {
            if (n.effect == effect) return n.handler;
            if (n.passes(effect)) n = n.barrier;
            if (n.ofActor && effect == Handler.ACTOR) return null;
        }
        return null;
    }

    /** The handler that a failure with {@code error} goes to, or null if it ends the fiber. */
    static Handler ofFailure(Node n, Object error) {
        for (; n != null && n.effect != null; n = n.next) {
            if (n.effect == Handler.FAIL && n.handler.takes(error)) return n.handler;
            if (n.passes(Handler.FAIL)) {
                if (edgeBetween(n, n.barrier)) return null;
                n = n.barrier;
            }
        }
        return null;
    }

    /** What a failure still has to go past when it leaves its fiber, or null. */
    static Node leftToPass(Node n) {
        for (; n != null && n.effect != null; n = n.next) if (n.passes(Handler.FAIL)) {
            if (edgeBetween(n, n.barrier)) return n.barrier;
            n = n.barrier;
        }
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

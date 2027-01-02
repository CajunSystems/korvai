package korvai.rt;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * Unbounded multi-producer, single-consumer queue (Vyukov's intrusive linked queue): one atomic swap per
 * send, no CAS loop, no lock.
 *
 * <p>{@code next} is volatile (not release-only) on purpose. A sender writes {@code next} and then reads
 * the task's state in {@link Task#wake}; the consumer writes the state and then reads {@code next}. That is a
 * store-then-load on both sides, which only sequentially consistent accesses order.
 */
final class Mailbox<M> {
    static final class Node<M> {
        M value;
        volatile Node<M> next;
        Node(M value) { this.value = value; }
    }

    private Node<M> head;              // consumer only, but for length()
    @SuppressWarnings("unused")
    private volatile Node<M> tail;     // producers swap it

    Mailbox() {
        Node<M> stub = new Node<>(null);
        head = stub;
        tail = stub;
    }

    @SuppressWarnings("unchecked")
    void offer(M m) {
        Node<M> n = new Node<>(m);
        Node<M> prev = (Node<M>) TAIL.getAndSet(this, n);
        prev.next = n;
    }

    /**
     * The next message, or null. Can return null for a moment after a send swapped the tail but before it
     * linked the node; that send's wake() comes after the link, so the message is not lost.
     */
    M poll() {
        Node<M> n = head.next;
        if (n == null) return null;
        HEAD.setOpaque(this, n);   // the same as a plain write, except that length() sees it soon
        M v = n.value;
        n.value = null;
        return v;
    }

    /** How many there are about now, for anybody. Takes as long as there are many. */
    @SuppressWarnings("unchecked")
    long length() {
        Node<M> n = (Node<M>) HEAD.getOpaque(this), end = tail;   // in this order, so that the second one is not behind
        long count = 0;
        // Those that are taken out meanwhile still lead to the next one.
        while (n != end && (n = n.next) != null) count++;
        return count;
    }

    /** Consumer only. */
    boolean isEmpty() { return head.next == null; }
    private static final VarHandle HEAD = Handles.of(MethodHandles.lookup(), "head", Node.class);

    private static final VarHandle TAIL = Handles.of(MethodHandles.lookup(), "tail", Node.class);
}

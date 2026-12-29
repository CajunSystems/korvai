package korvai.rt;

import korvai.NodeId;

/** How a node reaches the others. Messages between two nodes arrive in order or not at all. */
interface Transport {
    /** Never waits. With the lock of {@code from}, by a task on {@code by} or null. */
    void send(ClusterNode from, NodeId to, byte[] message, Worker by);

    /** Null if {@code to} keeps up with what is sent to it. If not, these are signalled once it does, or is lost. With the lock. */
    ClusterNode.Waiters busy(NodeId to);

    long now();
}

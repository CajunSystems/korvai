package korvai.rt;

import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import korvai.Address;
import korvai.HandshakeKt;
import korvai.Hello;
import korvai.NodeId;
import korvai.Purpose;
import korvai.Refused;
import korvai.Undecodable;

/**
 * A socket, from the first byte on. The two sides set up TLS, show each other that they know the secret and agree on whether to stay
 * connected. After that it carries {@link Frame}s until one of them leaves or is lost.
 *
 * <p>All of this is one task, which never waits for the socket. Others only add to its {@link #queue}, or tell it to {@link #drop}.
 */
final class Connection extends Job {
    enum Frame { HEARTBEAT, MESSAGE, MEMBERS, GOODBYE }
    private static final Frame[] FRAMES = Frame.values();

    enum Verdict { WELCOME, CONNECTED, NAME_TAKEN, OTHER_CLUSTER }
    private static final Verdict[] VERDICTS = Verdict.values();

    private enum Phase { CONNECTING, TLS, HELLO, PROOF, VERDICT, LINKED, CLOSING, OVER }

    private static final long SECOND = 1_000_000_000L, ANSWER = 5 * SECOND, HANDSHAKE = 15 * SECOND, HEARTBEAT = SECOND;
    /** How long the other node goes unheard before it is given up. */
    private static final long SILENCE = 5 * SECOND;
    private static final int MAX_HELLO = 1_024, MAX_FRAME = 16 << 20, RECORD = 1 << 14;
    /** How many TLS records this takes in or sends before others have a turn. */
    private static final int TURN = 16;
    /**
     * Actors wait from {@code HIGH} bytes on until there are only {@code LOW}. That keeps the connection busy, and what comes after
     * them is soon sent.
     */
    private static final long HIGH = 1 << 20, LOW = HIGH / 2;
    /** What nodes say among themselves does not wait, so there is a point where a connection has to be given up. */
    private static final long MAX_QUEUED = 64L << 20;

    private final LiveCluster cluster;
    private final SocketChannel channel;
    private final SelectionKey key;
    private final SSLEngine tls;
    /** Whether this node has called. Then {@code called} is told once what came of it. */
    private final Call called;
    private final long begun = System.nanoTime();
    private long heard = begun, said = begun;
    /** Equal to {@link #heard} if this has looked once more since then. */
    private long gaveUp = begun - 1;
    private Phase phase;

    /** Learns that this is a connection to {@code peer}, or why it is not. */
    interface Call { void ended(NodeId peer, Throwable why); }

    /** Set before this is a link. */
    NodeId peer;
    /** Where this node reaches the other, if it can. */
    Address address;
    private InetAddress there;
    private boolean isLocal;

    private byte[] hello, theirHello;
    private Hello theirs;

    // What has come in, as it came and in clear.
    private ByteBuffer sealed, clear;
    private final byte[] head = new byte[5];
    private int headSize;
    private byte[] body;
    private int bodySize;

    // What goes out. That of the handshake comes before all frames.
    private final ArrayDeque<byte[]> first = new ArrayDeque<>();
    private record Out(Frame kind, byte[] bytes) { }
    private final ConcurrentLinkedQueue<Out> queue = new ConcurrentLinkedQueue<>();
    private final AtomicLong queued = new AtomicLong();
    private byte[] sending;
    private int sent;
    /** What comes after that. */
    private byte[] after;
    private ByteBuffer packed, packets;
    private boolean saidGoodbye;
    /** The other node has left, and waits for what this one still has to say. */
    private boolean leaving;

    /** Whether more is queued than is good, so that actors have to wait before they send more. */
    volatile boolean full;
    /** Signalled when this is no longer {@link #full}, or lost. */
    final ClusterNode.Waiters room = new ClusterNode.Waiters();
    private volatile boolean dropped;
    private Exception failed;

    /** {@code called} is null if the other one has called. */
    Connection(LiveCluster cluster, SocketChannel channel, Call called) throws IOException {
        super(cluster.rt);
        this.cluster = cluster;
        this.channel = channel;
        this.called = called;
        try {
            channel.socket().setTcpNoDelay(true);
            key = driver.add(channel, this);
            tls = cluster.tls.engine(called != null);
            int packet = tls.getSession().getPacketBufferSize();
            sealed = ByteBuffer.allocate(4 * packet).flip();
            clear = ByteBuffer.allocate(tls.getSession().getApplicationBufferSize());
            packed = ByteBuffer.allocate(RECORD).flip();
            packets = ByteBuffer.allocate(4 * packet).flip();
            phase = channel.isConnected() ? Phase.TLS : Phase.CONNECTING;
            if (phase == Phase.TLS) connected();
        } catch (IOException | RuntimeException e) {
            // Such as when whoever has called is gone already. Nobody will run this.
            over(null);
            closeNow();
            throw e;
        }
    }

    /** The address of whoever is at the other end. */
    InetAddress there() { return there; }
    boolean isLocal() { return isLocal; }

    private void connected() throws IOException {
        there = ((InetSocketAddress) channel.getRemoteAddress()).getAddress();
        isLocal = there.isLoopbackAddress() || there.equals(((InetSocketAddress) channel.getLocalAddress()).getAddress());
        tls.beginHandshake();
        phase = Phase.TLS;
        heard = System.nanoTime();
    }

    /** Gives this up, from any thread. */
    void drop(Worker by) {
        dropped = true;
        wake(by);
    }

    /** Without this having a say, as nobody runs it any more. */
    void closeNow() {
        try {
            channel.close();
        } catch (IOException e) {
            // Which is all that was wanted.
        }
    }

    /** Before this runs: it could not even begin to connect. */
    void fail(Exception why) { failed = why; }

    @Override Poll poll(Worker w) {
        if (phase == Phase.OVER) return Poll.READY;
        try {
            if (failed != null) throw failed;
            if (dropped) throw new IOException("closed");
            if (phase == Phase.CONNECTING) {
                if (channel.finishConnect()) connected();
                else if (readable()) awaitReadable(key, SelectionKey.OP_CONNECT);
            }
            boolean more = false;
            if (phase != Phase.CONNECTING) {
                more = write(w);
                if (phase != Phase.CLOSING) {
                    more |= read(w);
                    // It may have been an answer that this has to go on with.
                    more |= write(w);
                }
                if (isDone(phase) && !more && !packets.hasRemaining()) {
                    end(w, null);
                    return Poll.READY;
                }
            }
            long now = System.nanoTime(), limit = deadline();
            // Also if there is always more to read: the other side hears nothing of that.
            boolean beats = phase == Phase.LINKED && !saidGoodbye;
            if (beats && now >= said + HEARTBEAT) {
                said = now;
                queue.add(new Out(Frame.HEARTBEAT, new byte[0]));
                return Poll.YIELD;
            }
            if (more) return Poll.YIELD;
            if (now >= limit && gaveUp != heard) {
                // Something may have come in while this whole process stood still.
                gaveUp = heard;
                readAnyway();
                return Poll.YIELD;
            }
            if (now >= limit) throw new SocketTimeoutException(phase == Phase.CONNECTING ? "Connect timed out" : "Read timed out");
            wakeAt(w, beats ? Math.min(limit, said + HEARTBEAT) : limit);
            return Poll.PENDING;
        } catch (Refused e) {
            if (phase == Phase.LINKED || first.isEmpty() && sending == null) {
                end(w, e);
                return Poll.READY;
            }
            // The other side has to be told.
            cluster.failed(this, called, e);
            phase = Phase.CLOSING;
            return Poll.YIELD;
        } catch (Undecodable e) {
            end(w, phase == Phase.LINKED ? e : new Refused("it does not speak like a node: " + e.getMessage(), null, false, false, null));
            return Poll.READY;
        } catch (Throwable t) {
            end(w, t);
            return Poll.READY;
        }
    }

    private boolean isDone(Phase p) { return p == Phase.CLOSING || leaving && saidGoodbye; }

    private long deadline() {
        if (leaving) return heard + LiveCluster.STOP_WAIT;
        return phase == Phase.LINKED ? heard + SILENCE : Math.min(heard + ANSWER, begun + HANDSHAKE);
    }

    /** It is of no use any more, because of {@code why} if that is not null. */
    private void end(Worker w, Throwable why) {
        Phase was = phase;
        phase = Phase.OVER;
        over(w);
        closeNow();
        driver.changed();
        if (was == Phase.LINKED) cluster.lost(this, w, why);
        else if (was != Phase.CLOSING) cluster.failed(this, called, why);
        cluster.ended(this);
    }

    // ---- What goes out ----

    /** With the lock of the node. */
    void send(Frame kind, byte[] bytes, Worker by) {
        if (bytes.length > MAX_FRAME) throw Exits.panic("a message of " + bytes.length + " bytes is too large to be sent to another node");
        long before = queued.getAndAdd(bytes.length);
        if (before > MAX_QUEUED) return;   // it is being dropped
        if (before + bytes.length > HIGH) full = true;
        queue.add(new Out(kind, bytes));
        if (before + bytes.length > MAX_QUEUED) {
            cluster.report("node " + cluster.node.name() + " drops its connection to " + peer.getName() + ", which does not keep up");
            dropped = true;
        }
        wake(by);
    }

    /** Before this is a link. */
    private void say(byte[] bytes) {
        first.add(ByteBuffer.allocate(4 + bytes.length).putInt(bytes.length).put(bytes).array());
    }

    private void say(Verdict v) { say(new byte[] {(byte) v.ordinal()}); }

    /** Sends as much as the socket takes. True if there is more to send and it may take that too. */
    private boolean write(Worker w) throws IOException {
        for (int i = 0; ; i++) {
            while (packets.hasRemaining()) {
                if (!writable()) return false;
                if (channel.write(packets) == 0) awaitWritable(key);
            }
            if (i == TURN / 4) return true;
            packets.clear();
            try {
                while (packets.remaining() >= packets.capacity() / 4 && pack(w)) {
                    SSLEngineResult r = tls.wrap(packed, packets);
                    if (r.getStatus() != SSLEngineResult.Status.OK) throw new IOException("TLS: " + r.getStatus());
                }
            } finally {
                packets.flip();
            }
            if (!packets.hasRemaining()) return false;
            said = System.nanoTime();
        }
    }

    /** Fills {@link #packed}. False if there is nothing to send, not even for TLS itself. */
    private boolean pack(Worker w) {
        for (;;) switch (tls.getHandshakeStatus()) {
            case NEED_TASK -> tls.getDelegatedTask().run();
            case NEED_WRAP -> { return true; }
            case NEED_UNWRAP, NEED_UNWRAP_AGAIN -> { return false; }
            default -> {
                if (phase == Phase.TLS) {
                    phase = Phase.HELLO;
                    hello = cluster.hello().toByteArray();
                    say(hello);
                    say(cluster.tls.proof(tls.getSession(), called != null, hello));
                }
                if (packed.hasRemaining()) return true;   // TLS did not take all of it
                packed.clear();
                while (packed.hasRemaining() && (sending != null || next(w))) {
                    int n = Math.min(packed.remaining(), sending.length - sent);
                    packed.put(sending, sent, n);
                    sent += n;
                    if (sent == sending.length) sending = null;
                }
                packed.flip();
                return packed.hasRemaining();
            }
        }
    }

    /** Whether there is something else to put into {@link #sending}. */
    private boolean next(Worker w) {
        sent = 0;
        sending = after != null ? after : first.poll();
        after = null;
        if (sending != null) return true;
        Out o = phase != Phase.LINKED || saidGoodbye ? null : queue.poll();
        if (o == null) return false;
        if (o.kind == Frame.GOODBYE) saidGoodbye = true;   // that is the last thing the other side hears
        if (queued.addAndGet(-o.bytes.length) <= LOW && full) synchronized (cluster.node) {
            full = false;
            room.signalAll(w);
        }
        sending = ByteBuffer.allocate(5).putInt(o.bytes.length).put((byte) o.kind.ordinal()).array();
        after = o.bytes;
        return true;
    }

    // ---- What comes in ----

    /** Takes what has come. True if there may be more. */
    private boolean read(Worker w) throws IOException {
        for (int i = 0; i < TURN && phase != Phase.CLOSING && !leaving; i++) {
            switch (tls.getHandshakeStatus()) {
                case NEED_TASK -> {
                    tls.getDelegatedTask().run();
                    continue;
                }
                case NEED_WRAP -> {
                    write(w);
                    if (tls.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_WRAP) return false;   // the socket is full
                }
                default -> { }
            }
            SSLEngineResult r = tls.unwrap(sealed, clear);
            switch (r.getStatus()) {
                case OK -> {
                    heard = System.nanoTime();
                    clear.flip();
                    take(w);
                    clear.clear();
                }
                case BUFFER_UNDERFLOW -> {
                    if (!readable()) return false;
                    sealed.compact();
                    int n = channel.read(sealed);
                    sealed.flip();
                    if (n < 0) throw new EOFException("the connection was closed");
                    if (n == 0) {
                        awaitReadable(key, SelectionKey.OP_READ);
                        return false;
                    }
                }
                case BUFFER_OVERFLOW -> clear = ByteBuffer.allocate(2 * clear.capacity());
                case CLOSED -> throw new EOFException("the connection was closed");
            }
        }
        return phase != Phase.CLOSING && !leaving;
    }

    /** Puts together the messages that are in {@link #clear}, and handles those that are complete. */
    private void take(Worker w) {
        while (clear.hasRemaining() && phase != Phase.CLOSING && !leaving) {
            boolean frames = phase == Phase.LINKED;
            if (body == null) {
                int size = frames ? 5 : 4, n = Math.min(size - headSize, clear.remaining());
                clear.get(head, headSize, n);
                headSize += n;
                if (headSize < size) return;
                int length = ByteBuffer.wrap(head).getInt();
                if (length < 0 || length > (frames ? MAX_FRAME : MAX_HELLO) || frames && (head[4] < 0 || head[4] >= FRAMES.length)) throw unlikeANode();
                body = new byte[length];
                bodySize = 0;
            }
            int n = Math.min(body.length - bodySize, clear.remaining());
            clear.get(body, bodySize, n);
            bodySize += n;
            if (bodySize < body.length) return;
            byte[] all = body;
            body = null;
            headSize = 0;
            if (frames) frame(FRAMES[head[4]], all, w); else answer(all, w);
        }
    }

    private static Refused unlikeANode() { return new Refused("it does not speak like a node", null, false, false, null); }

    /** One more step of the handshake. */
    private void answer(byte[] m, Worker w) {
        switch (phase) {
            case HELLO -> {
                theirHello = m;
                phase = Phase.PROOF;
            }
            case PROOF -> {
                if (!MessageDigest.isEqual(m, cluster.tls.proof(tls.getSession(), called == null, theirHello))) throw HandshakeKt.otherSecret(cluster.secretFile());
                cluster.known(this);
                theirs = Hello.Companion.read(theirHello);
                if (theirs.getPurpose() == Purpose.STATUS) {
                    say(cluster.status());
                    phase = Phase.CLOSING;
                    return;
                }
                NodeId id = theirs.getId();
                if (id.equals(cluster.id)) throw new Refused("it is this node", id, false, false, null);
                address = cluster.seenAt(theirs, this);
                peer = id;
                if (!isArbiter()) {
                    Verdict v = cluster.verdict(theirs);
                    say(v);
                    refuse(v, true);
                }
                phase = Phase.VERDICT;
            }
            case VERDICT -> {
                if (m.length == 0 || m[0] < 0 || m[0] >= VERDICTS.length) throw unlikeANode();
                // The arbiter hears first whether the other has anything against it.
                refuse(VERDICTS[m[0]], false);
                Verdict v = cluster.open(this, theirs, isArbiter(), w);
                if (isArbiter()) say(v);
                refuse(v, true);
                phase = Phase.LINKED;
                if (called != null) called.ended(peer, null);
            }
            default -> throw new AssertionError(phase);
        }
    }

    /**
     * Whether two nodes are connected is for the one with the lower {@link NodeId} to decide. Otherwise two that call each other at the
     * same time could each drop the connection that the other kept.
     */
    private boolean isArbiter() { return cluster.id.compareTo(peer) < 0; }

    private void refuse(Verdict v, boolean mine) {
        String text;
        switch (v) {
            case WELCOME -> { return; }
            case CONNECTED -> throw new Refused("already connected", peer, false, false, null);
            case OTHER_CLUSTER -> throw new Refused("it belongs to another cluster", peer, true, false, null);
            case NAME_TAKEN -> {
                boolean same = peer.getName().equals(cluster.id.getName()), us = same || !mine;
                throw new Refused("the cluster already has a node named '" + (us ? cluster.id : peer).getName() + "'", peer, true, us, same ? theirs : null);
            }
        }
    }

    private void frame(Frame kind, byte[] m, Worker w) {
        switch (kind) {
            case HEARTBEAT -> { }
            // After a reconnect there may still be some here from before.
            case MESSAGE -> cluster.node.receive(peer, m, () -> cluster.isLink(this), w);
            case MEMBERS -> cluster.heardOf(m, w);
            case GOODBYE -> {
                cluster.left(this, w);
                leaving = true;
            }
        }
    }
}

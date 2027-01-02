package korvai.rt;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.SelectionKey;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import korvai.Opaque;
import korvai.Pos;
import kotlin.Unit;

/**
 * Listens for clients, each of which gets an {@link HttpConnection}, and has their requests until the fiber that calls {@link #next} takes
 * them. The prelude's {@code serve} starts a fiber for each.
 *
 * <p>It ends in one of two ways. {@link #stop} is for a process that is asked to end: nobody new gets in, and what was asked before is still
 * answered. {@link #close} is for a {@code serve} that is over or was cancelled, and waits for nothing.
 */
public final class HttpServer extends Job implements Opaque {
    /** In bytes and nanoseconds. */
    public record Limits(int body, int head, int connections, long reading, long idle, long stopping) { }

    private static final int AT_ONCE = 64, BACKLOG = 1024;
    private static final long RETRY = 100_000_000L, LOOK_AGAIN = 500_000;

    final Live live;
    final Limits limits;
    final Meter meter;
    private final ServerSocketChannel channel;
    private final SelectionKey key;
    private final String address;
    private final Set<HttpConnection> connections = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<HttpConnection.Asked> asked = new ConcurrentLinkedQueue<>();
    /** The fiber that waits for the next request. */
    private volatile Fiber taker;
    private volatile boolean stopping, closed, isOver;
    private volatile long stopsAt;
    /** It has as many connections as it may have, and somebody waits for one to end: */
    private volatile boolean isFull;
    private SocketChannel waiting;

    private HttpServer(Live live, Address at, long port, Limits limits, Meter meter) throws IOException {
        super(live);
        this.live = live;
        this.limits = limits;
        this.meter = meter;
        ServerSocketChannel c = null;
        try {
            if (port < 0 || port > 65535) throw new IOException("a port is from 0 to 65535");
            c = ServerSocketChannel.open();
            c.bind(new InetSocketAddress(at.at, (int) port), BACKLOG);
            address = at.with(c.socket().getLocalPort());
            key = driver.add(c, this);
        } catch (IOException | RuntimeException e) {
            over(null);
            if (c != null) c.close();
            throw e;
        }
        channel = c;
        live.servers.add(this);
    }

    String address() { return address; }
    boolean isStopping() { return stopping; }

    @Override public String getShown() { return "HttpListening"; }
    @Override public String getTypeName() { return "HttpListening"; }

    // ---- For the prelude ----

    private static final String REFUSAL = "a deterministic run cannot listen for requests; ask the function that answers them";

    /** Looks up where to listen, which can take as long as it wants. It is apart from {@link #listen}, as nobody would close what that opens if it were cut off. */
    public static Object address(Ctx cx, Object host, Pos pos) {
        return Operations.java(cx, "httpAddress", REFUSAL, () -> new Foreign() {
            @Override public boolean blocks() { return true; }
            @Override public Object call() throws IOException { return new Address((String) host, InetAddress.getByName((String) host)); }

            @Override public Object failure(Throwable t) {
                if (!(t instanceof IOException)) throw Ctx.sneaky(t);
                return cannot(cx, (String) host, "there is no such host");
            }
        }, pos);
    }

    /** What the program has of it. */
    private record Address(String name, InetAddress at) implements Opaque {
        @Override public String getShown() { return "HttpAddress"; }
        @Override public String getTypeName() { return "HttpAddress"; }

        String with(long port) { return (name.indexOf(':') >= 0 ? "[" + name + "]" : name) + ":" + port; }
    }

    private static Object cannot(Ctx cx, String where, String why) { return cx.fiber.rt.host.data("Exit", "cannot listen on " + where + ": " + why, 1L); }

    public static Object listen(Ctx cx, Object address, Object port, Limits limits, Pos pos) {
        Address a = (Address) address;
        long p = (Long) port;
        return Operations.java(cx, "httpListen", REFUSAL, () -> new Foreign() {
            @Override public boolean blocks() { return false; }

            @Override public Object call() throws IOException {
                HttpServer s = new HttpServer((Live) cx.fiber.rt, a, p, limits, cx.env.actor().meter);
                s.meter.serves = true;
                s.wake(cx.worker);
                s.rt.host.report("listening on http://" + s.address);
                return s;
            }

            @Override public Object failure(Throwable t) {
                if (!(t instanceof IOException)) throw Ctx.sneaky(t);
                return cannot(cx, a.with(p), t.getMessage());
            }
        }, pos);
    }

    /** The next request as an {@code Option}, or {@code None} once this is stopped and everybody has their answers. */
    public static Object next(Ctx cx, Object server, Pos pos) {
        HttpServer s = (HttpServer) server;
        return Operations.perform(cx, "httpNext", pos, c -> {
            c.check();
            s.taker = c.fiber;
            Wait w = s.new Next();
            return w.ready() ? w.take(c) : c.pause(w);
        });
    }

    private final class Next extends Wait {
        @Override boolean ready() { return !asked.isEmpty() || closed || stopping && connections.isEmpty(); }

        @Override Object take(Ctx cx) {
            HttpConnection.Asked a = asked.poll();
            return a == null ? rt.host.none() : rt.host.some(new Question(a));
        }
    }

    /** What the program has of a request until it is answered. */
    private record Question(HttpConnection.Asked asked) implements Opaque {
        @Override public String getShown() { return "HttpAsked"; }
        @Override public String getTypeName() { return "HttpAsked"; }
    }

    /** Answers with what {@code answer} gives for the request. */
    public static Object answer(Ctx cx, Object question, Fn answer, Pos pos) {
        HttpConnection.Asked a = ((Question) question).asked;
        HttpReader.Request r = a.request;
        Host host = cx.fiber.rt.host;
        return Regions.apart(cx, Code.body(answer, new Object[] {host.httpRequest(r.method(), r.url(), r.headers(), r.body())}, pos), a);
    }

    /** Ends this at once, and returns when the port is free and the last connection closed: nobody would do that any more once the program has ended. */
    public static Object close(Ctx cx, Object server, Pos pos) {
        HttpServer s = (HttpServer) server;
        return Operations.perform(cx, "httpClose", pos, c -> {
            s.taker = c.fiber;
            s.close(c.worker);
            return s.gone.ready() ? s.gone.take(c) : c.pause(s.gone);
        });
    }

    private final Wait gone = new Wait() {
        @Override boolean ready() { return isOver && connections.isEmpty(); }
        @Override Object take(Ctx cx) { return Unit.INSTANCE; }
    };

    // ---- For connections ----

    void ask(HttpConnection.Asked a, Worker w) {
        asked.add(a);
        wakeTaker(w);
    }

    private void wakeTaker(Worker w) {
        Fiber f = taker;
        if (f != null) f.wake(w);
    }

    /** {@code c} has nothing to do, so it can go if somebody waits to get in. */
    void rests(Worker w) { if (isFull) wake(w); }

    void ended(HttpConnection c, Worker w) {
        connections.remove(c);
        if (isFull) wake(w);
        if (stopping && connections.isEmpty()) wakeTaker(w);
    }

    // ---- The end ----

    /** Lets nobody in any more, from any thread. */
    void stop() {
        if (stopping) return;
        stopsAt = System.nanoTime() + limits.stopping();
        stopping = true;
        stopListening();
        wake(null);
        for (HttpConnection c : connections) c.wake(null);
        wakeTaker(null);
    }

    boolean isClosed() { return closed; }

    private void close(Worker w) {
        if (closed) return;
        stopping = closed = true;
        stopListening();
        live.servers.remove(this);
        for (HttpConnection c : connections) c.drop(w);
        wake(w);
    }

    private void stopListening() {
        try {
            channel.close();
        } catch (IOException e) {
            // It is of no use any more, which is all that was wanted.
        }
        driver.changed();
    }

    // ---- Listening ----

    @Override Poll poll(Worker w) {
        if (closed) {
            // One may have come in meanwhile.
            turnAway();
            for (HttpConnection c : connections) c.drop(w);
            if (channel.isRegistered()) {
                // The port is taken until the driver has seen that the channel is closed.
                driver.changed();
                wakeAt(w, System.nanoTime() + LOOK_AGAIN);
                return Poll.PENDING;
            }
            over(w);
            isOver = true;
            wakeTaker(w);
            return Poll.READY;
        }
        if (stopping) {
            turnAway();
            if (System.nanoTime() - stopsAt >= 0) for (HttpConnection c : connections) c.drop(w);
            else wakeAt(w, stopsAt);
            return Poll.PENDING;
        }
        for (int i = 0; i < AT_ONCE; i++) {
            try {
                if (waiting == null && (waiting = channel.accept()) == null) {
                    awaitReadable(key, SelectionKey.OP_ACCEPT);
                    return Poll.PENDING;
                }
                // Whoever is waiting is let in first: otherwise somebody would have to go for a client that may never come.
                if (connections.size() >= limits.connections() && !makeRoom(w)) return Poll.PENDING;
                SocketChannel c = waiting;
                waiting = null;
                HttpConnection n;
                try {
                    n = new HttpConnection(this, c);
                } catch (IOException | RuntimeException e) {
                    c.close();
                    throw e;
                }
                connections.add(n);
                n.wake(w);
            } catch (IOException | RuntimeException e) {
                if (stopping) return Poll.YIELD;
                wakeAt(w, System.nanoTime() + RETRY);   // such as when there are too many open files
                return Poll.PENDING;
            }
        }
        return Poll.YIELD;
    }

    /** Asks the one that has said nothing for the longest time to go. False if there is no room yet: then this is woken once there may be. */
    private boolean makeRoom(Worker w) {
        isFull = true;
        HttpConnection idlest = null;
        for (HttpConnection c : connections) {
            if (c.isAskedToGo()) {
                idlest = null;
                break;
            }
            if (c.isIdle() && (idlest == null || c.since() - idlest.since() < 0)) idlest = c;
        }
        if (idlest != null) idlest.askToGo(w);
        // One may have ended before that could be seen.
        boolean hasRoom = connections.size() < limits.connections();
        if (hasRoom) isFull = false;
        return hasRoom;
    }

    private void turnAway() {
        try {
            if (waiting != null) waiting.close();
        } catch (IOException e) {
            // Which is all that was wanted.
        }
        waiting = null;
    }
}

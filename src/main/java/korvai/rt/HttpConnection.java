package korvai.rt;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import korvai.Panic;

/**
 * One client of an {@link HttpServer}. This is a task that never waits for the socket, so a client that says nothing costs no thread and no
 * fiber. It reads one request at a time, and reads on only once that is answered: whoever sends many at once waits in the socket.
 */
final class HttpConnection extends Job {
    private enum Phase { READING, ANSWERING, LEAVING, OVER }

    private static final int BUFFER = 1 << 13, TURN = 16;
    private static final long LEAVE = 1_000_000_000L;

    private final HttpServer server;
    private final SocketChannel channel;
    private final SelectionKey key;
    private final HttpReader reader;
    private volatile Phase phase = Phase.READING;
    /** What was read and not looked at, from 0 to its position. Null while there is nothing. */
    private ByteBuffer in;
    private final java.util.ArrayDeque<ByteBuffer> out = new java.util.ArrayDeque<>();
    private Asked asked;
    /** When the present phase has begun, or when the client has last taken something. */
    private volatile long since = System.nanoTime();
    /** Until the first request has come, and while there is a part of one. */
    private volatile boolean isUrgent = true;
    private boolean hasLookedAgain;
    private volatile boolean dropped, askedToGo;

    HttpConnection(HttpServer server, SocketChannel channel) throws IOException {
        super(server.live);
        this.server = server;
        this.channel = channel;
        reader = new HttpReader(server.limits.head(), server.limits.body(), server.address());
        try {
            channel.socket().setTcpNoDelay(true);
            key = driver.add(channel, this);
        } catch (IOException | RuntimeException e) {
            over(null);
            throw e;
        }
    }

    /** A request that waits for its answer. It can be for a fiber that the client has made needless by leaving. */
    final class Asked implements Regions.Apart {
        final HttpReader.Request request;
        private Region region;
        private boolean isGone;
        private volatile Host.HttpAnswer answer;

        Asked(HttpReader.Request request) { this.request = request; }

        @Override public void runs(Region r, Worker w) {
            synchronized (this) {
                region = r;
                if (!isGone) return;
            }
            r.cancel(w);
        }

        /** Nobody wants an answer any more. */
        void gone(Worker w) {
            Region r;
            synchronized (this) {
                isGone = true;
                r = region;
            }
            if (r != null) r.cancel(w);
        }

        @Override public void crashed(Panic p, Worker w) {
            rt.host.report("a request crashed: " + request.method() + " " + request.path() + ": " + rt.host.describe(p));
            answer(plain(500, "something went wrong here"), w);
        }

        @Override public void ended(Object response, Worker w) { answer(rt.host.httpAnswer(response), w); }

        private void answer(Host.HttpAnswer a, Worker w) {
            answer = a;
            wake(w);
        }
    }

    /** Nothing that it has asked is answered yet, and no part of a request is there. Only a guess, from any thread. */
    boolean isIdle() { return phase == Phase.READING && !isUrgent; }
    long since() { return since; }

    /** It goes if it really is idle. If not, it tells the server, which then has to ask another one. */
    void askToGo(Worker by) {
        askedToGo = true;
        wake(by);
    }

    boolean isAskedToGo() { return askedToGo; }

    /** Gives this up, from any thread. */
    void drop(Worker by) {
        dropped = true;
        wake(by);
    }

    void closeNow() {
        try {
            channel.close();
        } catch (IOException e) {
            // Which is all that was wanted.
        }
    }

    @Override Poll poll(Worker w) {
        if (phase == Phase.OVER) return Poll.READY;
        try {
            for (int i = 0; i < TURN; i++) {
                if (dropped || phase == Phase.LEAVING && System.nanoTime() - deadline() >= 0) return end(w);
                if (askedToGo) {
                    readAnyway();
                    if (isIdle() && in == null && out.isEmpty() && !read()) return end(w);
                    askedToGo = false;
                    server.rests(w);
                }
                if (!step(w)) {
                    if (phase == Phase.OVER) return end(w);
                    long limit = deadline(), now = System.nanoTime();
                    if (limit == Long.MAX_VALUE) return Poll.PENDING;
                    if (now - limit < 0) {
                        wakeAt(w, limit);
                        return Poll.PENDING;
                    }
                    if (!hasLookedAgain) {
                        // Something may have come in while this whole process stood still.
                        hasLookedAgain = true;
                        readAnyway();
                        continue;
                    }
                    if (phase != Phase.READING || !reader.hasBegun() || !out.isEmpty()) return end(w);
                    refuse(new HttpReader.Bad(408, "the request did not come in time"));
                }
            }
            return Poll.YIELD;
        } catch (IOException e) {
            return end(w);   // the client is gone, which is its own business
        }
    }

    private long deadline() {
        HttpServer.Limits l = server.limits;
        if (!out.isEmpty()) return since + l.reading();
        return switch (phase) {
            case READING -> since + (isUrgent ? l.reading() : l.idle());
            case LEAVING -> since + LEAVE;
            default -> Long.MAX_VALUE;
        };
    }

    private void begin(Phase p) {
        phase = p;
        since = System.nanoTime();
        hasLookedAgain = false;
    }

    /** Does the next thing that there is to do. False if it has to wait for that, or if it is over. */
    private boolean step(Worker w) throws IOException {
        if (!out.isEmpty()) return write();
        switch (phase) {
            case READING -> {
                if (in != null) {
                    in.flip();
                    boolean wasBegun = reader.hasBegun();
                    try {
                        HttpReader.Request r = reader.next(in);
                        if (r != null) {
                            keep();
                            ask(r, w);
                            return true;
                        }
                    } catch (HttpReader.Bad e) {
                        refuse(e);
                        return true;
                    }
                    in = null;
                    if (!wasBegun && reader.hasBegun() && !isUrgent) {
                        isUrgent = true;
                        begin(Phase.READING);
                    }
                    if (reader.expects()) {
                        out.add(ascii("HTTP/1.1 100 Continue\r\n\r\n"));
                        return true;
                    }
                }
                if (!server.isStopping() || reader.hasBegun()) return read();
                // One that was on its way before the client could know still counts.
                readAnyway();
                if (read()) return true;
                phase = Phase.OVER;
                return false;
            }
            case ANSWERING -> {
                Host.HttpAnswer a = asked.answer;
                if (a == null) {
                    // What comes now is for later. But so this learns that the client is gone.
                    return (in == null || in.hasRemaining()) && read();
                }
                boolean keeps = asked.request.keeps() && !server.isStopping() && !says(a, "close");
                write(a, asked.request.method(), keeps);
                asked = null;
                isUrgent = false;
                begin(keeps ? Phase.READING : Phase.LEAVING);
                if (keeps) server.rests(w);
                return true;
            }
            case LEAVING -> {
                // If there is something unread when this closes, the client may never see the answer.
                if (channel.isOpen() && !channel.socket().isOutputShutdown()) channel.shutdownOutput();
                in = null;
                return read();
            }
            default -> { return false; }
        }
    }

    private void ask(HttpReader.Request r, Worker w) {
        asked = new Asked(r);
        begin(Phase.ANSWERING);
        server.ask(asked, w);
    }

    /** Leaves what was not looked at in {@link #in}. */
    private void keep() {
        if (in.hasRemaining()) in.compact(); else in = null;
    }

    /** Reads what there is. False if that is nothing, or the end. */
    private boolean read() throws IOException {
        if (!readable()) return false;
        if (in == null) in = ByteBuffer.allocate(BUFFER);
        int n = channel.read(in);
        if (n > 0) {
            hasLookedAgain = false;
            return true;
        }
        if (in.position() == 0) in = null;
        if (n < 0) phase = Phase.OVER; else awaitReadable(key, SelectionKey.OP_READ);
        return false;
    }

    private boolean write() throws IOException {
        if (!writable()) return false;
        long n = channel.write(out.toArray(new ByteBuffer[0]));
        while (!out.isEmpty() && !out.peek().hasRemaining()) out.remove();
        if (n > 0) {
            since = System.nanoTime();
            hasLookedAgain = false;
        } else if (!out.isEmpty()) awaitWritable(key);
        return n > 0 || out.isEmpty();
    }

    private Poll end(Worker w) {
        phase = Phase.OVER;
        over(w);
        closeNow();
        driver.changed();
        if (asked != null) asked.gone(w);
        server.ended(this, w);
        return Poll.READY;
    }

    // ---- Answers ----

    private void refuse(HttpReader.Bad e) {
        write(plain(e.status, e.getMessage()), "GET", false);
        in = null;
        begin(Phase.LEAVING);
    }

    static Host.HttpAnswer plain(int status, String text) {
        return new Host.HttpAnswer(status, List.of("Content-Type", "text/plain; charset=utf-8"), ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)));
    }

    private static boolean says(Host.HttpAnswer a, String what) {
        for (int i = 0; i < a.headers().size(); i += 2)
            if (a.headers().get(i).equalsIgnoreCase("Connection") && HttpReader.says(a.headers().get(i + 1), what)) return true;
        return false;
    }

    /** What only this connection knows, so a program has no say in it, such as when it passes on the response of another server. */
    private static boolean isOurs(String header) {
        return switch (header.toLowerCase(java.util.Locale.ROOT)) {
            case "connection", "content-length", "transfer-encoding", "keep-alive", "upgrade", "trailer" -> true;
            default -> false;
        };
    }

    private void write(Host.HttpAnswer a, String method, boolean keeps) {
        StringBuilder b = new StringBuilder(256).append("HTTP/1.1 ").append(a.status()).append(' ').append(reason(a.status())).append("\r\n");
        boolean hasDate = false;
        for (int i = 0; i < a.headers().size(); i += 2) {
            String name = a.headers().get(i);
            if (isOurs(name)) continue;
            hasDate |= name.equalsIgnoreCase("Date");
            b.append(name).append(": ").append(a.headers().get(i + 1)).append("\r\n");
        }
        if (!hasDate) b.append("Date: ").append(Date.now()).append("\r\n");
        boolean hasBody = a.status() != 204 && a.status() != 304;
        if (hasBody) b.append("Content-Length: ").append(a.body().remaining()).append("\r\n");
        // An old client that wants to keep the connection has to be told that this does too.
        b.append(keeps ? "Connection: keep-alive\r\n\r\n" : "Connection: close\r\n\r\n");
        out.add(ascii(b.toString()));
        if (hasBody && !method.equals("HEAD") && a.body().hasRemaining()) out.add(a.body());
    }

    private static ByteBuffer ascii(String s) { return ByteBuffer.wrap(s.getBytes(StandardCharsets.ISO_8859_1)); }

    /** For people who look at it. Programs only look at the number. */
    private static String reason(int status) {
        return switch (status) {
            case 200 -> "OK";
            case 201 -> "Created";
            case 202 -> "Accepted";
            case 204 -> "No Content";
            case 301 -> "Moved Permanently";
            case 302 -> "Found";
            case 303 -> "See Other";
            case 304 -> "Not Modified";
            case 307 -> "Temporary Redirect";
            case 308 -> "Permanent Redirect";
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 408 -> "Request Timeout";
            case 409 -> "Conflict";
            case 413 -> "Content Too Large";
            case 414 -> "URI Too Long";
            case 417 -> "Expectation Failed";
            case 422 -> "Unprocessable Content";
            case 429 -> "Too Many Requests";
            case 431 -> "Request Header Fields Too Large";
            case 500 -> "Internal Server Error";
            case 501 -> "Not Implemented";
            case 502 -> "Bad Gateway";
            case 503 -> "Service Unavailable";
            case 504 -> "Gateway Timeout";
            case 505 -> "HTTP Version Not Supported";
            default -> "";
        };
    }

    /** It changes once a second, and to write it takes longer than the rest of the head. */
    private record Date(long second, String text) {
        private static volatile Date last = new Date(0, "");

        static String now() {
            long second = System.currentTimeMillis() / 1000;
            Date d = last;
            if (d.second != second) last = d = new Date(second, DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC)).replaceFirst(", (\\d) ", ", 0$1 "));
            return d.text;
        }
    }
}

package korvai.rt;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Takes requests of HTTP/1.1 apart, in whatever pieces they come. It is strict where two readers could understand a request in two ways, as a
 * proxy in front of this may be the other one, and who knows that could send a request which the proxy does not see.
 */
final class HttpReader {
    /** {@code headers} are names and values in turn. {@code path} is that of the {@code url}, for reports. */
    record Request(String method, String url, String path, List<String> headers, byte[] body, /** Another one may follow. */ boolean keeps) { }

    /** Nothing that follows can be understood any more, so the connection has to end after this answer. */
    static final class Bad extends Exception {
        final int status;

        Bad(int status, String message) {
            super(message, null, false, false);
            this.status = status;
        }
    }

    private enum At { START, HEADERS, BODY, CHUNK, CHUNK_DATA, CHUNK_END, TRAILERS }

    private static final int MAX_CHUNK_LINE = 256, FIRST_PIECE = 1 << 16;

    private final int maxHead, maxBody;
    private final String here;
    private At at = At.START;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream(128);
    private int head;
    /** There was an empty line before the request. */
    private boolean wasEmpty;
    private String method, target;
    private boolean isOld;
    private List<String> headers = new ArrayList<>();
    private byte[] body;
    private int bodySize;
    /** Of the body or of the present chunk. */
    private long left;
    private boolean expects;

    /** {@code here} is where this listens, for a client that does not say whom it means. */
    HttpReader(int maxHead, int maxBody, String here) {
        this.maxHead = maxHead;
        this.maxBody = maxBody;
        this.here = here;
    }

    /** Whether a request has begun and is not complete. */
    boolean hasBegun() { return at != At.START || head > 0; }

    /** True once for a client that waits for a word before it sends the body. */
    boolean expects() {
        boolean e = expects;
        expects = false;
        return e;
    }

    /** The next request, or null if {@code in} ends before that does. */
    Request next(ByteBuffer in) throws Bad {
        for (;;) switch (at) {
            case BODY, CHUNK_DATA -> {
                int n = (int) Math.min(left, in.remaining());
                if (body.length - bodySize < n) body = java.util.Arrays.copyOf(body, (int) Math.min(maxBody, Math.max(2L * body.length, bodySize + n)));
                in.get(body, bodySize, n);
                bodySize += n;
                left -= n;
                if (left > 0) return null;
                if (at == At.BODY) return end();
                at = At.CHUNK_END;
            }
            default -> {
                if (!readLine(in)) return null;
                byte[] l = line.toByteArray();
                line.reset();
                switch (at) {
                    case START -> {
                        if (l.length > 0) start(l);
                        else if (wasEmpty) throw new Bad(400, "this is no request of HTTP");
                        else {   // some clients send such a line after a body
                            wasEmpty = true;
                            head = 0;
                        }
                    }
                    case HEADERS -> {
                        if (l.length > 0) header(l);
                        else if (begins()) return end();
                    }
                    case CHUNK -> chunk(l);
                    case CHUNK_END -> {
                        if (l.length > 0) throw new Bad(400, "a chunk is longer than it says");
                        at = At.CHUNK;
                    }
                    default -> {   // what could be said there is nothing that a program has to know
                        if (l.length == 0) return end();
                    }
                }
            }
        }
    }

    /** Reads up to the end of a line into {@link #line}, without that. */
    private boolean readLine(ByteBuffer in) throws Bad {
        boolean chunks = at == At.CHUNK || at == At.CHUNK_END;
        while (in.hasRemaining()) {
            byte b = in.get();
            if (chunks ? line.size() > MAX_CHUNK_LINE : ++head > maxHead)
                throw chunks ? new Bad(400, "a chunk says too much") : at == At.START ? new Bad(414, "the address is too long") : new Bad(431, "the headers are too long");
            if (b != '\n') {
                line.write(b);
                continue;
            }
            byte[] l = line.toByteArray();
            if (l.length == 0 || l[l.length - 1] != '\r') throw new Bad(400, "a line does not end as it has to");
            line.reset();
            line.write(l, 0, l.length - 1);
            return true;
        }
        return false;
    }

    private void start(byte[] l) throws Bad {
        String[] parts = new String(l, StandardCharsets.ISO_8859_1).split(" ", -1);
        if (parts.length != 3 || !HttpHeaders.isToken(parts[0]) || !parts[2].matches("HTTP/[0-9]\\.[0-9]")) throw new Bad(400, "this is no request of HTTP");
        if (!parts[2].startsWith("HTTP/1.")) throw new Bad(505, "only HTTP/1.1 is spoken here");
        method = parts[0];
        target = parts[1];
        isOld = parts[2].equals("HTTP/1.0");
        for (int i = 0; i < target.length(); i++) if (target.charAt(i) <= ' ' || target.charAt(i) >= 127 || target.charAt(i) == '#') throw new Bad(400, "this is no address");
        if (method.equals("CONNECT")) throw new Bad(501, "this is no proxy");
        at = At.HEADERS;
    }

    private void header(byte[] l) throws Bad {
        String s = new String(l, StandardCharsets.ISO_8859_1);
        int colon = s.indexOf(':');
        // Also for a line that goes on with the one before, or with a space before the colon.
        if (colon < 0 || !HttpHeaders.isToken(s.substring(0, colon))) throw new Bad(400, "this is no header");
        String value = trim(s.substring(colon + 1));
        if (!HttpHeaders.isValue(value)) throw new Bad(400, "a header has a control character in it");
        headers.add(s.substring(0, colon));
        headers.add(value);
    }

    private static String trim(String s) {
        int from = 0, to = s.length();
        while (from < to && (s.charAt(from) == ' ' || s.charAt(from) == '\t')) from++;
        while (from < to && (s.charAt(to - 1) == ' ' || s.charAt(to - 1) == '\t')) to--;
        return s.substring(from, to);
    }

    /** All values of a header, separated by commas, or null. */
    private String all(String name) {
        String all = null;
        for (int i = 0; i < headers.size(); i += 2) if (headers.get(i).equalsIgnoreCase(name)) all = all == null ? headers.get(i + 1) : all + "," + headers.get(i + 1);
        return all;
    }

    /** After the headers: finds out how long the body is. True if there is none. */
    private boolean begins() throws Bad {
        String length = all("Content-Length"), coding = all("Transfer-Encoding"), expect = all("Expect");
        if (coding != null) {
            if (length != null || isOld) throw new Bad(400, "it is not clear how long the body is");
            if (!coding.equalsIgnoreCase("chunked")) throw new Bad(501, "a body can only be chunked");
            at = At.CHUNK;
        } else if (length != null) {
            if (!length.matches("[0-9]{1,18}")) throw new Bad(400, "it is not clear how long the body is");
            left = Long.parseLong(length);
            if (left > maxBody) throw tooLong();
            at = At.BODY;
        }
        if (expect != null && !expect.equalsIgnoreCase("100-continue")) throw new Bad(417, "nothing else than 100-continue can be expected");
        if (at == At.HEADERS || at == At.BODY && left == 0) return true;
        expects = expect != null && !isOld;
        // Not all that it says, as it may never come.
        body = new byte[(int) Math.min(at == At.BODY ? left : 1024, FIRST_PIECE)];
        return false;
    }

    private Bad tooLong() { return new Bad(413, "the body is longer than " + maxBody + " bytes"); }

    private void chunk(byte[] l) throws Bad {
        String s = new String(l, StandardCharsets.ISO_8859_1);
        int semicolon = s.indexOf(';');
        String size = trim(semicolon < 0 ? s : s.substring(0, semicolon));
        if (!size.matches("[0-9a-fA-F]{1,15}") || !HttpHeaders.isValue(s)) throw new Bad(400, "a chunk does not say how long it is");
        left = Long.parseLong(size, 16);
        if (left > maxBody - bodySize) throw tooLong();
        at = left == 0 ? At.TRAILERS : At.CHUNK_DATA;
    }

    private Request end() throws Bad {
        String host = null, connection = all("Connection");
        for (int i = 0; i < headers.size(); i += 2) if (headers.get(i).equalsIgnoreCase("Host")) {
            if (host != null) throw new Bad(400, "it has more than one Host");
            host = headers.get(i + 1);
        }
        if (host == null && !isOld) throw new Bad(400, "it has no Host");
        String path = target;
        if (path.regionMatches(true, 0, "http://", 0, 7) || path.regionMatches(true, 0, "https://", 0, 8)) {
            int from = path.indexOf("//") + 2, to = from;
            while (to < path.length() && path.charAt(to) != '/' && path.charAt(to) != '?') to++;
            host = path.substring(from, to);
            path = path.startsWith("/", to) ? path.substring(to) : "/" + path.substring(to);
        } else if (path.equals("*") && method.equals("OPTIONS")) path = "/*";
        else if (!path.startsWith("/")) throw new Bad(400, "this is no address");
        if (host == null || host.isEmpty()) host = here;
        if (!host.matches("[A-Za-z0-9._~%:\\[\\]-]+")) throw new Bad(400, "this is no Host");
        int query = path.indexOf('?');
        Request r = new Request(
            method, "http://" + host + path, query < 0 ? path : path.substring(0, query), headers,
            body == null ? new byte[0] : bodySize == body.length ? body : java.util.Arrays.copyOf(body, bodySize),
            isOld ? says(connection, "keep-alive") : !says(connection, "close"));
        at = At.START;
        head = bodySize = 0;
        wasEmpty = expects = false;
        headers = new ArrayList<>();
        body = null;
        return r;
    }

    static boolean says(String connection, String what) {
        if (connection != null) for (String s : connection.split(",")) if (s.trim().equalsIgnoreCase(what)) return true;
        return false;
    }
}

package korvai.rt;

/** What the headers of HTTP can have in them. */
public final class HttpHeaders {
    private HttpHeaders() { }

    public static boolean isToken(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || "!#$%&'*+-.^_`|~".indexOf(c) >= 0)) return false;
        }
        return !s.isEmpty();
    }

    /** Without control characters, and with nothing that has no place in a byte. */
    public static boolean isValue(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < ' ' && c != '\t' || c == 127 || c > 255) return false;
        }
        return true;
    }
}

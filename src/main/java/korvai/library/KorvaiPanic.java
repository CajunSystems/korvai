package korvai.library;

/** A bug in a program of Korvai, such as a division by zero. The message says where. */
public final class KorvaiPanic extends RuntimeException {
    public KorvaiPanic(String message) { super(message); }
}

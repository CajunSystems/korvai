package korvai.library;

/** A function of Korvai has failed: it performed {@code fail(error)}. The message is that error, as Korvai prints it. */
public final class KorvaiFailure extends RuntimeException {
    public KorvaiFailure(String message) { super(message); }
}

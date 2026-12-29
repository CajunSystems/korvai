package korvai.rt;

/** What an {@code ask} gives without an answer. The caller fails with {@code error}, for which it knows the handlers. */
public record AskError(Object error) { }

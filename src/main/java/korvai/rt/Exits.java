package korvai.rt;

import java.util.List;
import korvai.Exit;
import korvai.Panic;

final class Exits {
    private Exits() { }

    static Exit of(Throwable t) {
        if (t instanceof Exit e) return e;
        return panic(t instanceof StackOverflowError ? "stack overflow" : "internal error: " + t);
    }

    static Panic panic(String message) { return new Panic(message, null, List.of()); }
}

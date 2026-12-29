package korvai.rt;

import korvai.Exit;

/** What the runtime needs from the program it runs: the values of the prelude's types, and where to report crashes. */
public interface Host {
    Object down(Object reason);
    Object restarted();
    Object childDown(Actor child, long incarnation, Object reason);
    Object normal();
    Object stopped();
    /** The reason if it ended with a failure or a panic. */
    Object failed(Exit exit);
    Object timedOut();
    Object gone(Object reason);

    /** The prelude's {@code Option}. */
    Object some(Object value);
    Object none();
    /** The error of {@code sendWithin}. */
    Object timeout();

    void println(String line);
    /** Waits until there is one. Stops if it is interrupted. */
    String readLine() throws InterruptedException;

    /** An actor crashed or failed and nobody else hears of it. */
    void report(String actor, Exit exit);
    void report(String problem);
    String describe(Exit exit);
}

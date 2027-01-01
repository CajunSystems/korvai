package korvai.rt;

import java.nio.ByteBuffer;
import java.util.List;
import korvai.Ctor;
import korvai.EntryV;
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

    // For clusters.

    /** What the prelude's {@code constructor} makes of {@code fields}. */
    Object data(String constructor, Object... fields);
    /** The program's constructor of that type and name, or null. */
    Ctor constructor(String type, String name);
    /** The program's entry of that name, or null. */
    EntryV entry(String name);

    void println(String line);
    /** Waits until there is one. Stops if it is interrupted. */
    Object readLine() throws InterruptedException;

    /** Does what an operation of {@code Files} means, and gives its result. It may block, and stops if it is interrupted. */
    Object disk(String operation, Object[] args);

    /** Sends the request that is the argument, and gives what came of it. It may block, and stops if it is interrupted. */
    Object http(Object[] args);

    /** An {@code HttpRequest}. {@code headers} are names and values in turn. */
    Object httpRequest(String method, String url, List<String> headers, byte[] body);

    record HttpAnswer(int status, List<String> headers, ByteBuffer body) { }

    /** What to send for an {@code HttpResponse}, or a {@link korvai.Panic} if that cannot be sent. */
    HttpAnswer httpAnswer(Object response);

    /** The environment variable of that name as an {@code Option}. */
    Object env(String name);
    /** What the program was started with, as a list. */
    Object args();

    /** An actor crashed or failed and nobody else hears of it. */
    void report(String actor, Exit exit);
    void report(String problem);
    String describe(Exit exit);
}

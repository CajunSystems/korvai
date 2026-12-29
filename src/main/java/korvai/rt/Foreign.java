package korvai.rt;

/** One call of a method of Java. */
public interface Foreign {
    /** Whether it may wait for something, and so needs a thread of its own. */
    boolean blocks();

    /** Makes the call, maybe in another thread. */
    Object call() throws Exception;

    /** What the program fails with if {@link #call} has thrown {@code t}. Or this throws what else that stands for. */
    Object failure(Throwable t);
}

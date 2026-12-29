package korvai.rt;

/** A function without parameters that may pause: then it returns with {@link Ctx#unwinding} set. */
@FunctionalInterface
public interface Body {
    Object run(Ctx cx);
}

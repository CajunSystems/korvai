package korvai.rt;

import korvai.Pos;

/** One with more parameters than three. The compiled code itself is {@code run}. */
@FunctionalInterface
public interface FnN extends Fn {
    Object run(Ctx cx, Object[] args);
    @Override default Object enter(Ctx cx, Object[] args, Pos pos) { return run(cx, args); }
}

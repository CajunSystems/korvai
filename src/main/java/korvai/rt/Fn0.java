package korvai.rt;

import korvai.Pos;

/** One with no parameters. The compiled code itself is {@code run}. */
@FunctionalInterface
public interface Fn0 extends Fn {
    Object run(Ctx cx);
    @Override default Object enter(Ctx cx, Object[] args, Pos pos) { return run(cx); }
    @Override default Object enter0(Ctx cx, Pos pos) { return run(cx); }
}

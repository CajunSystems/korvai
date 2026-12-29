package korvai.rt;

import korvai.Pos;

/** One with one parameter. The compiled code itself is {@code run}. */
@FunctionalInterface
public interface Fn1 extends Fn {
    Object run(Ctx cx, Object a);
    @Override default Object enter(Ctx cx, Object[] args, Pos pos) { return run(cx, args[0]); }
    @Override default Object enter1(Ctx cx, Object a, Pos pos) { return run(cx, a); }
}

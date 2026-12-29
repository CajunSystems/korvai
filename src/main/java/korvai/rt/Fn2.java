package korvai.rt;

import korvai.Pos;

/** One with two parameters. The compiled code itself is {@code run}. */
@FunctionalInterface
public interface Fn2 extends Fn {
    Object run(Ctx cx, Object a, Object b);
    @Override default Object enter(Ctx cx, Object[] args, Pos pos) { return run(cx, args[0], args[1]); }
    @Override default Object enter2(Ctx cx, Object a, Object b, Pos pos) { return run(cx, a, b); }
}

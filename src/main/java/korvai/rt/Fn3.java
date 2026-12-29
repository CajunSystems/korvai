package korvai.rt;

import korvai.Pos;

/** One with three parameters. The compiled code itself is {@code run}. */
@FunctionalInterface
public interface Fn3 extends Fn {
    Object run(Ctx cx, Object a, Object b, Object c);
    @Override default Object enter(Ctx cx, Object[] args, Pos pos) { return run(cx, args[0], args[1], args[2]); }
    @Override default Object enter3(Ctx cx, Object a, Object b, Object c, Pos pos) { return run(cx, a, b, c); }
}

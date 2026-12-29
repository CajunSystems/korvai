package korvai.rt;

import korvai.Opaque;
import korvai.Pos;

/**
 * A function value of a compiled program. {@code enter} performs a call up to the function's own tail call, which it returns as
 * a {@link TailCall} instead of making. If the function pauses, it returns something meaningless with {@link Ctx#unwinding}
 * set. {@link Code} has what callers need for both.
 */
public interface Fn extends Opaque {
    Object enter(Ctx cx, Object[] args, Pos pos);
    default Object enter0(Ctx cx, Pos pos) { return enter(cx, new Object[0], pos); }
    default Object enter1(Ctx cx, Object a, Pos pos) { return enter(cx, new Object[] {a}, pos); }
    default Object enter2(Ctx cx, Object a, Object b, Pos pos) { return enter(cx, new Object[] {a, b}, pos); }
    default Object enter3(Ctx cx, Object a, Object b, Object c, Pos pos) { return enter(cx, new Object[] {a, b, c}, pos); }

    @Override default String getShown() { return "<function>"; }
    @Override default String getTypeName() { return "a function"; }
}

package korvai.rt;

import korvai.Pos;

/** A function of the prelude that the runtime implements. It may pause. */
@FunctionalInterface
public interface Native {
    Object invoke(Ctx cx, Object[] args, Pos pos);
}

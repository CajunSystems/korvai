package korvai.rt;

import korvai.Pos;

/** A call that a function leaves to its caller, or to {@link Ctx#resume} if that has paused. */
public record TailCall(Fn fn, Object[] args, Pos pos) { }

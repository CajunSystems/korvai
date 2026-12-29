package korvai;

/**
 * Reserves stack. A recursion of many small calls would do too, but the processor only foresees the last 16 or so returns,
 * and each of the others costs as much as a hundred instructions. So these are few calls with frames that are large.
 */
final class StackRoom {
    private StackRoom() { }

    /**
     * Overflows the stack now if [frames] large ones do not fit. One takes about 1 KB in a JVM that has compiled this, 0.5 KB in
     * a native executable, and 2 KB in the interpreter, where whatever needs the room has larger frames as well.
     */
    static long ensure(int frames) {
        return fill(frames,
            frames, frames, frames, frames, frames, frames, frames, frames, frames, frames, frames, frames, frames,
            frames, frames, frames, frames, frames, frames, frames, frames, frames, frames, frames, frames, frames,
            frames, frames, frames, frames, frames, frames, frames, frames, frames, frames, frames, frames, frames,
            frames, frames, frames, frames, frames, frames, frames, frames, frames, frames, frames, frames, frames,
            frames, frames, frames, frames, frames, frames, frames, frames);
    }

    /** The arguments go through the stack, as there are too many for registers, and each call passes them on in another order. */
    private static long fill(
        int frames,
        long p0, long p1, long p2, long p3, long p4, long p5, long p6, long p7, long p8, long p9, long p10, long p11,
        long p12, long p13, long p14, long p15, long p16, long p17, long p18, long p19, long p20, long p21, long p22,
        long p23, long p24, long p25, long p26, long p27, long p28, long p29, long p30, long p31, long p32, long p33,
        long p34, long p35, long p36, long p37, long p38, long p39, long p40, long p41, long p42, long p43, long p44,
        long p45, long p46, long p47, long p48, long p49, long p50, long p51, long p52, long p53, long p54, long p55,
        long p56, long p57, long p58, long p59
    ) {
        // Only the interpreter has room for these.
        long l0, l1, l2, l3, l4, l5, l6, l7, l8, l9, l10, l11, l12, l13, l14, l15, l16, l17, l18, l19, l20, l21, l22,
            l23, l24, l25, l26, l27, l28, l29, l30, l31, l32, l33, l34, l35, l36, l37, l38, l39, l40, l41, l42, l43,
            l44, l45, l46, l47, l48, l49, l50, l51, l52, l53, l54, l55, l56, l57, l58, l59, l60, l61;
        if (frames == 0) return p0;
        return p59 + fill(frames - 1,
            p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, p14, p15, p16, p17, p18, p19, p20, p21, p22, p23,
            p24, p25, p26, p27, p28, p29, p30, p31, p32, p33, p34, p35, p36, p37, p38, p39, p40, p41, p42, p43, p44,
            p45, p46, p47, p48, p49, p50, p51, p52, p53, p54, p55, p56, p57, p58, p59, p0);
    }
}

import java.util.function.Function;

/** The same with plain records: what the JVM can do, with integers boxed in data and functions as in korvai. */
final class Bench {
    record Node(Object l, Object v, Object r) { }
    record Pair(Object h, Object t) { }

    static long next(long x) { return Math.addExact(Math.multiplyExact(x, 1103515245L), 12345L) % 2147483648L; }

    static Object insert(Object t, long v) {
        if (!(t instanceof Node n)) return new Node(null, v, null);
        long x = (Long) n.v;
        return v < x ? new Node(insert(n.l, v), n.v, n.r) : v > x ? new Node(n.l, n.v, insert(n.r, v)) : n;
    }

    static long sum(Object t) {
        return t instanceof Node n ? Math.addExact(Math.addExact(sum(n.l), (Long) n.v), sum(n.r)) : 0;
    }

    static long tree() {
        Object t = null;
        long x = 42;
        for (int i = 0; i < 200_000; i++) { t = insert(t, x); x = next(x); }
        return sum(t);
    }

    static long versions() {
        Object t = null, acc = null;
        long x = 42, s = 0;
        for (int i = 0; i < 20_000; i++) { t = insert(t, x); x = next(x); acc = new Pair(t, acc); }
        for (; acc instanceof Pair p; acc = p.t) if (p.h instanceof Node n) s = Math.addExact(s, (Long) n.v);
        return s;
    }

    static Object range(long n) {
        Object acc = null;
        for (; n > 0; n--) acc = new Pair(n, acc);
        return acc;
    }

    static Object mapRev(Object xs, Function<Object, Object> f) {
        Object acc = null;
        for (; xs instanceof Pair p; xs = p.t) acc = new Pair(f.apply(p.h), acc);
        return acc;
    }

    static Object keepRev(Object xs, Function<Object, Object> f) {
        Object acc = null;
        for (; xs instanceof Pair p; xs = p.t) if ((Boolean) f.apply(p.h)) acc = new Pair(p.h, acc);
        return acc;
    }

    static long total(Object xs) {
        long acc = 0;
        for (; xs instanceof Pair p; xs = p.t) acc = Math.addExact(acc, (Long) p.h);
        return acc;
    }

    static long lists() {
        long acc = 0;
        for (long k = 20; k > 0; k--) {
            long c = k;
            Object xs = mapRev(range(100_000), x -> Math.addExact(Math.multiplyExact((Long) x, 3L), c));
            acc = Math.addExact(acc, total(keepRev(xs, x -> (Long) x % 2 == 0)));
        }
        return acc;
    }

    static Function<Object, Object> compose(Function<Object, Object> f, long k) {
        return x -> Math.addExact((Long) f.apply(x), k);
    }

    static long closures() {
        long acc = 0;
        for (long k = 20_000; k > 0; k--) {
            Function<Object, Object> f = x -> x;
            for (int n = 100; n > 0; n--) f = compose(f, n);
            acc = Math.addExact(acc, (Long) f.apply(k));
        }
        return acc;
    }

    static void timed(String name, java.util.function.LongSupplier f) {
        long t = System.nanoTime();
        long r = f.getAsLong();
        System.out.printf("%s %d %.1fms%n", name, r, (System.nanoTime() - t) / 1e6);
    }

    public static void main(String[] args) {
        for (int i = 0; i < 10; i++) {
            timed("tree", Bench::tree);
            timed("versions", Bench::versions);
            timed("lists", Bench::lists);
            timed("closures", Bench::closures);
        }
    }
}

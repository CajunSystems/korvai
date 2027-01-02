package korvai.rt;

import java.util.Collection;

/** The fibers that can go on, by their {@link Fiber#order}. All it does takes logarithmic time, also to find the one at an index. */
final class Ready {
    private Fiber[] all = new Fiber[64];
    /** A Fenwick tree: at {@code i} how many there are among the {@code i & -i} orders before {@code i}. */
    private int[] sums = new int[all.length + 1];
    private int size;

    int size() { return size; }

    /** How many orders there can be. A power of two. */
    int room() { return all.length; }

    boolean contains(Fiber f) { return all[f.order] == f; }

    void add(Fiber f) {
        if (all[f.order] == f) return;
        all[f.order] = f;
        count(f.order, 1);
    }

    void remove(Fiber f) {
        if (all[f.order] != f) return;
        all[f.order] = null;
        count(f.order, -1);
    }

    private void count(int order, int n) {
        size += n;
        for (int i = order + 1; i < sums.length; i += i & -i) sums[i] += n;
    }

    /** The one with {@code index} others before it. */
    Fiber get(int index) {
        int at = 0;
        for (int step = all.length; step > 0; step >>= 1) {
            if (at + step < sums.length && sums[at + step] <= index) index -= sums[at += step];
        }
        return all[at];
    }

    /** Gives {@code live}, which are all there are, new orders from 0 on, and has room for at least as many again. */
    void renumber(Collection<Fiber> live) {
        Fiber[] old = all;
        all = new Fiber[Math.max(64, Integer.highestOneBit(live.size()) * 4)];
        sums = new int[all.length + 1];
        int before = size;
        size = 0;
        int n = 0;
        for (Fiber f : live) {
            boolean ready = old[f.order] == f;
            f.order = n++;
            if (ready) add(f);
        }
        assert size == before : "somebody who can go on is not among the live";
    }
}

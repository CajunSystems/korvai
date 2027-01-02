package korvai.rt;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import korvai.Exit;

/**
 * The metrics of a program, or of a node of a cluster: those that it counts itself, and those of the runtime.
 *
 * <p>How many actors, fibers and messages there are is only found out when somebody asks. That goes through all of them, by what the
 * runtime keeps anyway to cancel them, so that starting a fiber or sending a message costs nothing more.
 */
final class Meter {
    static final int MOST = 1_000, FULLEST = 10;
    private static final String OURS = "korvai.";

    /** The length of an actor's mailbox. */
    record Waiting(String actor, long messages) { }

    /** What there is at one moment. {@code fullest} has the longest mailbox first, and none that is empty. */
    record Look(long actors, long fibers, long waiting, List<Waiting> fullest) { }

    private static final class Own {
        final boolean isGauge;
        final LongAdder count = new LongAdder();
        volatile long value;

        Own(boolean isGauge) { this.isGauge = isGauge; }
        long now() { return isGauge ? value : count.sum(); }
    }

    private final Host host;
    private final long start;
    /** The main actors that are not inside of another one. */
    private final Set<Root> roots = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Own> own = new ConcurrentHashMap<>();
    /** More than {@link #MOST} were asked for. */
    private boolean isFull;
    final LongAdder failures = new LongAdder(), restarts = new LongAdder(), dropped = new LongAdder(), requests = new LongAdder(), open = new LongAdder();
    /** There is or was a server. */
    volatile boolean serves;

    /** {@code start} is a time of {@link Worker#now}. */
    Meter(Host host, long start) {
        this.host = host;
        this.start = start;
    }

    void begins(Root r) { roots.add(r); }
    void ended(Root r) { roots.remove(r); }

    // ---- What the program counts ----

    void count(String name, long by) {
        if (by < 0) throw Exits.panic("a counter only goes up, so '" + name + "' cannot count " + by + "; use gauge for what also goes down");
        Own o = own(name, false);
        if (o != null) o.count.add(by);
    }

    void gauge(String name, long value) {
        Own o = own(name, true);
        if (o != null) o.value = value;
    }

    private Own own(String name, boolean isGauge) {
        Own o = own.get(name);
        if (o == null && (o = add(name, isGauge)) == null) return null;
        if (o.isGauge != isGauge) throw Exits.panic("'" + name + "' is a " + (o.isGauge ? "gauge and not a counter" : "counter and not a gauge"));
        return o;
    }

    /** Null if there are too many already. A name that is made from what a user sends would otherwise fill the memory. */
    private synchronized Own add(String name, boolean isGauge) {
        Own o = own.get(name);
        if (o != null) return o;
        if (!isName(name)) throw Exits.panic("'" + name + "' cannot be the name of a metric; use letters, digits, '.' and '_', and a letter first");
        if (name.startsWith(OURS)) throw Exits.panic("'" + name + "' cannot be counted, as names with 'korvai.' are for the runtime");
        // Prometheus has no dots.
        String flat = name.replace('.', '_');
        for (String n : own.keySet()) if (n.replace('.', '_').equals(flat)) throw Exits.panic("there is '" + n + "' already, and Prometheus could not tell '" + name + "' from it");
        if (flat.startsWith("korvai_")) throw Exits.panic("'" + name + "' cannot be counted, as names with 'korvai_' are for the runtime");
        if (own.size() == MOST) {
            if (!isFull) host.report("there are " + MOST + " metrics, so '" + name + "' and any other new one is left out; does a name have something in it that is always different?");
            isFull = true;
            return null;
        }
        o = new Own(isGauge);
        own.put(name, o);
        return o;
    }

    private static boolean isName(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean isLetter = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
            if (!isLetter && (i == 0 || !(c >= '0' && c <= '9' || c == '.' || c == '_'))) return false;
        }
        return !s.isEmpty();
    }

    // ---- What the runtime counts ----

    void failed(Actor a, Exit exit) {
        failures.increment();
        if (Flight.isOn && a.rt instanceof Live) Flight.failed(a, host.describe(exit));
    }

    void restarted(Actor a) {
        restarts.increment();
        if (Flight.isOn && a.rt instanceof Live) Flight.restarted(a);
    }

    void dropped(Actor a) {
        dropped.increment();
        if (Flight.isOn && a.rt instanceof Live) Flight.dropped(a);
    }

    // ---- Asking ----

    interface Each { void metric(String name, boolean isGauge, long value); }

    /** In the order of their names. */
    void each(long now, Each f) {
        record Value(boolean isGauge, long value) { }
        TreeMap<String, Value> all = new TreeMap<>();
        own.forEach((n, o) -> all.put(n, new Value(o.isGauge, o.now())));
        Look l = look();
        all.put("korvai.actors", new Value(true, l.actors));
        all.put("korvai.fibers", new Value(true, l.fibers));
        all.put("korvai.mailbox.waiting", new Value(true, l.waiting));
        all.put("korvai.mailbox.longest", new Value(true, l.fullest.isEmpty() ? 0 : l.fullest.getFirst().messages));
        all.put("korvai.mailbox.dropped", new Value(false, dropped.sum()));
        all.put("korvai.failures", new Value(false, failures.sum()));
        all.put("korvai.restarts", new Value(false, restarts.sum()));
        all.put("korvai.uptime.seconds", new Value(true, (now - start) / 1_000_000_000L));
        if (serves) {
            all.put("korvai.http.requests", new Value(false, requests.sum()));
            all.put("korvai.http.open", new Value(true, open.sum()));
        }
        all.forEach((n, v) -> f.metric(n, v.isGauge, v.value));
    }

    /**
     * Goes through all that runs, while it does. So something that starts or ends at this moment may be missing, and so is what a
     * {@code finally} block has started, as nothing outside leads there.
     */
    Look look() {
        long actors = 0, fibers = 0, waiting = 0;
        ArrayList<Waiting> fullest = new ArrayList<>();
        ArrayDeque<Actor> next = new ArrayDeque<>(roots);
        ArrayDeque<Region> inside = new ArrayDeque<>();   // no recursion, as scopes can be nested deeper than the stack
        for (Actor a; (a = next.poll()) != null; ) {
            if (!(a instanceof Root)) actors++;
            long n = a.waiting();
            waiting += n;
            if (n > 0 && (fullest.size() < FULLEST || fullest.getLast().messages < n)) {
                int i = 0;
                while (i < fullest.size() && fullest.get(i).messages >= n) i++;
                fullest.add(i, new Waiting(a.name(), n));
                if (fullest.size() > FULLEST) fullest.removeLast();
            }
            Region top = a.region();
            if (top != null) inside.add(top);
            for (Region r; (r = inside.poll()) != null; ) {
                Group g = r.group;
                // An actor that was started again is only here, and not among the regions.
                if (g != null) for (Member m = g.actors.first(); m != null; m = Members.after(m)) {
                    Actor child = ((Group.Owned) m).actor();
                    if (child != null) next.add(child);
                }
                for (Member m = r.firstChild(); m != null; m = Members.after(m)) {
                    Region c = (Region) m;
                    Fiber f = c.fiber();
                    if (f.region() != c) inside.add(c);   // a scope, a limit or the body of a handler
                    else if (f instanceof Root inner) next.add(inner);
                    else if (!(f instanceof Actor)) {
                        fibers++;
                        inside.add(c);
                    }
                }
            }
        }
        return new Look(actors, fibers, waiting, fullest);
    }
}

package korvai.rt;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.FlightRecorder;
import jdk.jfr.FlightRecorderListener;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.Period;
import jdk.jfr.StackTrace;

/**
 * What JDK Flight Recorder hears of. Its first event takes more than 100 ms, even if nobody records, so nothing of it is touched
 * before somebody does.
 */
final class Flight {
    private Flight() { }

    /** Somebody records, or has done so before. */
    static volatile boolean isOn;

    /** Calls {@code each} once a second while somebody records, to {@link #metric tell} the metrics. Gives how to end that. */
    static Runnable listen(Runnable each) {
        try {
            return Listener.listen(each);
        } catch (LinkageError e) {
            return () -> { };   // a Java that was made without it
        }
    }

    static void failed(Actor a, String error) {
        Failure e = new Failure();
        e.actor = a.name();
        e.node = node(a);
        e.error = error;
        e.commit();
    }

    static void restarted(Actor a) {
        Restart e = new Restart();
        e.actor = a.name();
        e.node = node(a);
        e.run = a.incarnation();
        e.commit();
    }

    static void dropped(Actor a) {
        Dropped e = new Dropped();
        e.actor = a.name();
        e.node = node(a);
        e.commit();
    }

    static void metric(String name, long value) {
        Metric e = new Metric();
        e.name = name;
        e.value = value;
        e.commit();
    }

    static void mailbox(String actor, long waiting) {
        Mailbox e = new Mailbox();
        e.actor = actor;
        e.waiting = waiting;
        e.commit();
    }

    private static String node(Actor a) { return a.node == null ? null : a.node.name(); }

    private static final class Listener implements FlightRecorderListener {
        private final Runnable each;
        private boolean isOver, isAdded;

        private Listener(Runnable each) { this.each = each; }

        static Runnable listen(Runnable each) {
            Listener l = new Listener(each);
            FlightRecorder.addListener(l);
            return l::end;
        }

        /** At once, if it is there already. */
        @Override public synchronized void recorderInitialized(FlightRecorder r) {
            if (isOver || isAdded) return;
            isAdded = true;
            FlightRecorder.addPeriodicEvent(Metric.class, each);
            isOn = true;
        }

        private synchronized void end() {
            isOver = true;
            FlightRecorder.removeListener(this);
            if (isAdded) FlightRecorder.removePeriodicEvent(each);
        }
    }

    @Name("korvai.ActorFailure") @Label("Actor Failure") @Category("Korvai") @StackTrace(false)
    @Description("The body of an actor ended with an error or a crash")
    static final class Failure extends Event {
        @Label("Actor") String actor;
        @Label("Node") String node;
        @Label("Error") String error;
    }

    @Name("korvai.ActorRestart") @Label("Actor Restart") @Category("Korvai") @StackTrace(false)
    @Description("A supervisor has started an actor again")
    static final class Restart extends Event {
        @Label("Actor") String actor;
        @Label("Node") String node;
        @Label("Run") @Description("2 for the first restart") long run;
    }

    @Name("korvai.MessageDropped") @Label("Message Dropped") @Category("Korvai") @StackTrace(false)
    @Description("A mailbox was full and could not take a message, or dropped its oldest one")
    static final class Dropped extends Event {
        @Label("Actor") String actor;
        @Label("Node") String node;
    }

    @Name("korvai.Metric") @Label("Metric") @Category("Korvai") @StackTrace(false) @Period("1 s")
    @Description("What metrics() gives, for each name")
    static final class Metric extends Event {
        @Label("Name") String name;
        @Label("Value") long value;
    }

    @Name("korvai.Mailbox") @Label("Mailbox") @Category("Korvai") @StackTrace(false)
    @Description("One of the fullest mailboxes, together with the metrics")
    static final class Mailbox extends Event {
        @Label("Actor") String actor;
        @Label("Waiting") long waiting;
    }
}

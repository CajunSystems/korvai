package korvai.rt;

/** An entry of {@link Members}, in one list at most. */
class Member {
    /** It counts no more, although it may stay in the list for a while. */
    volatile boolean over;
    Member next;

    /** Whether whoever listens learns why an actor has failed, so that it need not be reported. */
    boolean watches() { return false; }

    /** Something has happened to the actor that this listens to. */
    void hear(Actor a, Actor.Sign sign, Worker from) { }
}

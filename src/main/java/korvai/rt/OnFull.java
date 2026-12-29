package korvai.rt;

/** What becomes of a message for which there is no room in a mailbox. */
public enum OnFull { /** The sender waits. */ BLOCK, DROP_NEWEST, DROP_OLDEST }

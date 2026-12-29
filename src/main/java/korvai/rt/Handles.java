package korvai.rt;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

final class Handles {
    private Handles() { }

    /** A field of the class that looks it up. */
    static VarHandle of(MethodHandles.Lookup l, String field, Class<?> type) {
        try {
            return l.findVarHandle(l.lookupClass(), field, type);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}

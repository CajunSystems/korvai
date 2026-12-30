package korvai.library;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.util.Collections;
import java.util.Enumeration;
import java.util.function.BiFunction;

/**
 * What the classes that {@code korvai build --library} makes call. The program, the runtime and Kotlin's library are in a folder of the jar,
 * from where a class loader of their own takes them. So they are in nobody's way: the Java program can use Kotlin itself, and other
 * libraries that were made with other versions of Korvai. Only this package is shared by all of them, so it has to stay as it is.
 */
public final class Library {
    private final ClassLoader outside;
    private final String folder;
    private volatile BiFunction<String, Object[], Object> program;

    /** The library whose files are in {@code folder}, next to the class {@code neighbour}. */
    public Library(Class<?> neighbour, String folder) {
        this.outside = neighbour.getClassLoader();
        this.folder = folder;
    }

    /** Calls the function with that name. The first call starts the program. */
    public Object call(String function, Object[] args) {
        BiFunction<String, Object[], Object> p = program;
        return (p != null ? p : start()).apply(function, args);
    }

    @SuppressWarnings("unchecked")
    private synchronized BiFunction<String, Object[], Object> start() {
        if (program != null) return program;
        try {
            Class<?> entry = new Inside(outside, folder).loadClass("korvai.Embedded");
            return program = (BiFunction<String, Object[], Object>) entry.getMethod("start", ClassLoader.class).invoke(null, outside);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException r) throw r;
            if (e.getCause() instanceof Error r) throw r;
            throw new IllegalStateException(e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("the jar of this library is not complete: there is no " + folder, e);
        }
    }

    /** Sees the JDK and what is in the folder, and of the outside only this package. */
    private static final class Inside extends ClassLoader {
        static { registerAsParallelCapable(); }

        private static final String SHARED = Library.class.getPackageName() + ".";
        private final ClassLoader outside;
        private final String folder;

        Inside(ClassLoader outside, String folder) {
            super("korvai", getPlatformClassLoader());
            this.outside = outside;
            this.folder = folder;
        }

        @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
            if (name.startsWith(SHARED)) return outside.loadClass(name);
            try (InputStream in = outside.getResourceAsStream(folder + name.replace('.', '/') + ".class")) {
                if (in == null) throw new ClassNotFoundException(name);
                byte[] bytes = in.readAllBytes();
                return defineClass(name, bytes, 0, bytes.length, Library.class.getProtectionDomain());
            } catch (IOException e) {
                throw new ClassNotFoundException(name, e);
            }
        }

        @Override protected URL findResource(String name) { return outside.getResource(folder + name); }

        @Override protected Enumeration<URL> findResources(String name) {
            URL found = findResource(name);
            return found == null ? Collections.emptyEnumeration() : Collections.enumeration(Collections.singleton(found));
        }
    }
}

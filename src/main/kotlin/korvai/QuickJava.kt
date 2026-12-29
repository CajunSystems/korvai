package korvai

/**
 * What of the JDK never waits for anything: no file, network, lock, other thread or source of randomness. Only that can be declared with
 * the effect `Java`, as it runs on a thread that other fibers need too. All else is `Blocking`. If in doubt, something is not here: that
 * costs a call some microseconds, while a mistake stops the program.
 */
object QuickJava {
    /** Their objects can also be given to others, which may then call `toString`, `equals`, `hashCode` and `compareTo`. */
    private val VALUES = named(
        "java.lang.", "Math StrictMath String StringBuilder Character Boolean Byte Short Integer Long Float Double Number",
    ) + named("java.util.", "Base64 Base64\$Encoder Base64\$Decoder HexFormat Locale OptionalInt OptionalLong OptionalDouble Random StringJoiner UUID") +
        named("java.util.concurrent.atomic.", "AtomicBoolean AtomicInteger AtomicIntegerArray AtomicLong AtomicLongArray DoubleAdder LongAdder") +
        named("java.util.regex.", "Pattern Matcher") +
        named("java.net.", "URI URLEncoder URLDecoder") +
        named("java.net.http.", "HttpHeaders HttpRequest HttpRequest\$Builder HttpRequest\$BodyPublishers HttpResponse HttpResponse\$BodyHandlers") +
        named("java.nio.charset.", "Charset StandardCharsets") +
        named("java.nio.file.", "Path Paths")
    private val VALUE_PACKAGES = listOf("java.math.", "java.time.")

    /** The classes that objects have of which a program only knows an interface or an abstract class. */
    private val BEHIND_VALUES = named("jdk.internal.net.http.", "HttpRequestBuilderImpl HttpRequestImpl HttpResponseImpl ImmutableHttpRequest") +
        named("sun.nio.fs.", "UnixPath WindowsPath")
    private val PACKAGES_BEHIND_VALUES = listOf("jdk.internal.net.http.RequestPublishers\$", "sun.nio.cs.")

    /**
     * These hold objects of any class, and may call [OF_CONTENTS] for them. Others of their methods only compare what they hold with what they
     * are given, or sort it. No class of the JDK waits in that. One of a library could, see [isQuickWithLibraries].
     */
    private val HOLDERS = named(
        "java.util.",
        "ArrayDeque ArrayList Arrays BitSet Collection Collections Deque HashMap HashSet LinkedHashMap LinkedHashSet LinkedList List Map Optional PriorityQueue Queue Set TreeMap TreeSet",
    ) + "java.util.concurrent.atomic.AtomicReference"
    private const val BEHIND_HOLDERS = "java.util.ImmutableCollections$"
    private val OF_CONTENTS = setOf("toString", "equals", "hashCode")

    /** Of `java.lang.System`, only these. */
    private val OF_SYSTEM = setOf("nanoTime", "currentTimeMillis", "getenv", "getProperty", "lineSeparator", "identityHashCode")

    private val EXCEPT = mapOf(
        "java.util.UUID" to setOf("randomUUID"),
        "java.net.URI" to setOf("toURL"),
        "java.nio.file.Path" to setOf("toRealPath", "toUri", "register"),
        "java.net.http.HttpRequest\$BodyPublishers" to setOf("ofFile"),
        "java.net.http.HttpResponse\$BodyHandlers" to setOf("ofFile", "ofFileDownload"),
    )

    private fun named(prefix: String, names: String) = names.split(' ').map { prefix + it }.toSet()
    private fun isValue(name: String) = name in VALUES || VALUE_PACKAGES.any(name::startsWith)

    /** For tests. */
    internal val classes get() = VALUES + HOLDERS + EXCEPT.keys

    /** Whether `Java` is enough for a function that is this member. */
    fun isQuick(kind: JavaKind, owner: String, member: String, descriptor: String): Boolean = when {
        // Reading one can run the class's initializer, which can do anything.
        kind == JavaKind.FIELD -> isValue(owner) || owner in HOLDERS
        owner == "java.lang.System" -> member in OF_SYSTEM
        // These wait for other threads, which do parts of the work.
        member.startsWith("parallel") -> false
        // Every object has this one.
        member == "wait" || member in EXCEPT[owner].orEmpty() -> false
        // Looks for a file system, which can be one of a library.
        owner.startsWith("java.nio.file.") && "Ljava/net/URI;" in descriptor -> false
        else -> isValue(owner) || owner in HOLDERS && member !in OF_CONTENTS
    }

    /** What [isQuick] says about a class does not hold for those that extend it. So this looks at the objects that a call gets. */
    fun isQuickOn(kind: JavaKind, args: Array<Any?>): Boolean {
        for (i in args.indices) if (!(if (i == 0 && kind == JavaKind.METHOD) isQuickReceiver(args[i]) else holdsValues(args[i]))) return false
        return true
    }

    /**
     * Whether what [isQuickOn] allows also holds if a program has libraries. A collection can then hold objects whose `compareTo` waits, or have
     * a comparator that does. The other methods here only ever ask what they are given, such as `x.equals(held)`, and that is no such object.
     */
    fun isQuickWithLibraries(member: String, args: Array<Any?>): Boolean {
        val c = ((args.firstOrNull() as? JavaV)?.value ?: return true).javaClass
        return when {
            CLASSES.get(c) != Sort.HOLDER -> true
            c.name in SORTED -> false
            // Where many keys have the same hash, adding one compares those that are there.
            c.name in HASHED -> member in OF_HASHED
            else -> member != "sort"
        }
    }

    private val SORTED = named("java.util.", "PriorityQueue TreeMap TreeSet")
    private val HASHED = named("java.util.", "HashMap HashSet LinkedHashMap LinkedHashSet")
    private val OF_HASHED = setOf("contains", "containsKey", "containsValue", "get", "getOrDefault", "isEmpty", "size")

    private fun isQuickReceiver(v: Any?) = if (v is JavaV) CLASSES.get(v.value.javaClass) != Sort.OTHER else holdsValues(v)

    private fun holdsValues(v: Any?): Boolean = when (v) {
        is JavaV -> CLASSES.get(v.value.javaClass) == Sort.VALUE
        is DataV -> v.size == 0 || holdsValues(v[0])   // an Option
        is List<*> -> v.all(::holdsValues)
        is Map<*, *> -> v.all { (k, x) -> holdsValues(k) && holdsValues(x) }
        else -> true
    }

    private enum class Sort { VALUE, HOLDER, OTHER }

    private val CLASSES = object : ClassValue<Sort>() {
        override fun computeValue(c: Class<*>): Sort {
            val name = c.name
            return when {
                // Nobody else can have a class in a package of the JDK.
                c.isArray -> if (c.componentType.isPrimitive) Sort.VALUE else Sort.OTHER
                isValue(name) || name in BEHIND_VALUES || PACKAGES_BEHIND_VALUES.any(name::startsWith) || c.isEnum && c.classLoader == null -> Sort.VALUE
                name in HOLDERS || name.startsWith(BEHIND_HOLDERS) -> Sort.HOLDER
                else -> Sort.OTHER
            }
        }
    }
}

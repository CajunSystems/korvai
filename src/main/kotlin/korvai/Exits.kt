package korvai

// How a computation ends other than with a value.

sealed class Exit(message: String?) : RuntimeException(message, null, false, false)

/** The computation was cancelled or its handler discarded it. Only `finally` blocks see this. */
open class Unwind : Exit(null)

/** `fail(error)` that no handler in the fiber caught; it ends the fiber. */
class Failure @JvmOverloads constructor(val error: Any?, val pos: Pos, /** A handler that it goes past, wherever it is thrown again. */ val past: Any? = null) : Exit(null)

/** A bug in the program, such as a failed match. Handlers cannot catch it; supervisors see it. */
class Panic @JvmOverloads constructor(
    val msg: String, val pos: Pos?,
    /** Where in Java it comes from, line by line, if it does. */
    val trace: List<String> = emptyList(),
    /** [msg] says itself where the problem is, so it needs no [pos]. */
    val isReport: Boolean = false,
) : Exit(msg) {
    fun text() = if (pos == null) msg else "$msg (at $pos)"
}

/** The simulated machine this ran on is gone, so not even `finally` blocks run. */
class Killed : Exit(null)

/** Whether this is a native executable, which cannot load classes that were compiled after it was built. */
val isNative = System.getProperty("org.graalvm.nativeimage.imagecode") != null

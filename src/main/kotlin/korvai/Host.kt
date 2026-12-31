package korvai

import java.io.IOException
import java.io.PrintStream
import java.nio.charset.Charset
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/** The outside world, replaceable in tests. */
class Host(
    val out: PrintStream = System.out, val err: PrintStream = System.err,
    /** The only seed for `forAllSeeds` to try, to replay a failure. */
    val seed: Long? = null,
    /** Makes the program's main function run as a node of a cluster. */
    val cluster: ClusterConfig? = null,
    /** What the program was started with. */
    val args: List<String> = emptyList(),
    val env: (String) -> String? = System::getenv,
    private val readLine: () -> String? = { STDIN.readLine() },
) {
    /** What `forAllSeeds(count)` tries. */
    fun seeds(count: Long): Iterable<Long> = if (seed != null) listOf(seed) else 0 until count

    /** Those that wait for a line, and lines that nobody waited for any more once they came. Guarded by [input]. */
    private val waiting = ArrayDeque<(String?) -> Unit>()
    private val unread = ArrayDeque<String?>()
    private val input = ReentrantLock()
    private val wanted = input.newCondition()
    private val reader by lazy {
        // A blocking read cannot be interrupted, so it gets a thread of its own. Its line is for whoever waits by then.
        thread(isDaemon = true, name = "korvai-stdin") {
            var ended = false
            while (true) {
                input.withLock { while (waiting.isEmpty()) wanted.await() }
                val line = if (ended) null else try {
                    readLine()
                } catch (e: IOException) {
                    // Such as a folder, or an input that is closed. There is nothing more to read, and whoever waits must hear that.
                    err.println("cannot read the input: ${e.message}")
                    ended = true
                    null
                }
                input.withLock { deliver(line, last = true) }
            }
        }
    }

    private fun deliver(line: String?, last: Boolean) {
        val next = waiting.removeFirstOrNull()
        if (next != null) next(line) else if (last) unread.addLast(line) else unread.addFirst(line)
    }

    /** Reads a line for [receive], which gets it from [callback] and may be cancelled while it waits. */
    fun <A> readLine(callback: (String?) -> Unit, receive: () -> A): A {
        var given: List<String?>? = null
        val request = { line: String? ->
            given = listOf(line)
            callback(line)
        }
        input.withLock {
            waiting.addLast(request)
            if (unread.isNotEmpty()) deliver(unread.removeFirst(), last = false)
            wanted.signal()
        }
        reader
        try {
            return receive()
        } catch (t: Throwable) {
            input.withLock {
                waiting.remove(request)
                given?.let { deliver(it.single(), last = false) }
            }
            throw t
        }
    }

    private companion object {
        /** What is no text in its encoding becomes U+FFFD, as in a file. `readln` would fail there. */
        val STDIN by lazy { System.`in`.bufferedReader(Charset.defaultCharset()) }
    }
}

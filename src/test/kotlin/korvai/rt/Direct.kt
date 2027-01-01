package korvai.rt

import java.util.Collections
import korvai.Exit
import korvai.Failure
import korvai.Panic
import korvai.Pos
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

// Stands in for the compiler, so that the runtime has tests of its own: Kotlin turns a `suspend` function into the same kind
// of state machine, and [Do] is the frame that holds one. What the compiler makes is written out in Generated.java.

val POS = Pos("test", 1, 1)

data class Down(val reason: Any?)
data object Restarted
data class ChildDown(val child: Actor, val incarnation: Long, val reason: Any?)
data object Normal
data object Stopped
data class Failed(val error: Any?)
data class Crashed(val text: String)
data object TimedOut
data class Gone(val reason: Any?)

/** Keeps what is reported. */
class TestHost : Host {
    val reports: MutableList<String> = Collections.synchronizedList(ArrayList())

    override fun down(reason: Any?) = Down(reason)
    override fun restarted() = Restarted
    override fun childDown(child: Actor, incarnation: Long, reason: Any?) = ChildDown(child, incarnation, reason)
    override fun normal() = Normal
    override fun stopped() = Stopped
    override fun failed(exit: Exit) = if (exit is Failure) Failed(exit.error) else Crashed((exit as Panic).text())
    override fun timedOut() = TimedOut
    override fun gone(reason: Any?) = Gone(reason)
    override fun some(value: Any?) = listOf(value)
    override fun none() = listOf<Any?>()
    override fun timeout() = TimedOut
    override fun data(constructor: String, vararg fields: Any?) = throw UnsupportedOperationException()
    override fun constructor(type: String, name: String) = null
    override fun entry(name: String) = null
    override fun println(line: String) = kotlin.io.println(line)
    override fun readLine() = ""
    override fun disk(operation: String, args: Array<Any?>) = error("no disk")
    override fun http(args: Array<Any?>) = error("no network")
    override fun httpRequest(method: String, url: String, headers: List<String>, body: ByteArray) = throw UnsupportedOperationException()
    override fun httpAnswer(response: Any) = throw UnsupportedOperationException()
    override fun env(name: String) = none()
    override fun args() = listOf<Any?>()
    override fun report(actor: String, exit: Exit) = report("$actor: ${describe(exit)}")
    override fun report(problem: String) { reports += problem }
    override fun describe(exit: Exit) = when (exit) {
        is Failure -> "failed with ${exit.error}"
        is Panic -> exit.text()
        else -> "cancelled"
    }
}

/** A body in direct style. */
fun body(block: suspend Do.() -> Any?) = Body { cx -> Do(cx).start(block) }

class Do(val cx: Ctx) : Frame() {
    private var waiting: Continuation<Any?>? = null
    private var outcome: Result<Any?>? = null

    fun start(block: suspend Do.() -> Any?): Any? {
        val r = block.startCoroutineUninterceptedOrReturn(this, object : Continuation<Any?> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<Any?>) { outcome = result }
        })
        return if (r === COROUTINE_SUSPENDED) null else r
    }

    override fun resume(cx: Ctx, value: Any?) = goOn(Result.success(value))
    override fun resumeThrow(cx: Ctx, t: Throwable) = goOn(Result.failure(t))

    private fun goOn(r: Result<Any?>): Any? {
        waiting!!.also { waiting = null }.resumeWith(r)
        return if (cx.unwinding) null else outcome!!.getOrThrow()
    }

    /** Calls something that may pause. */
    suspend fun call(b: Body): Any? = suspendCoroutineUninterceptedOrReturn { k ->
        val v = b.run(cx)
        if (!cx.unwinding) v
        else {
            waiting = k
            cx.push(this)
            COROUTINE_SUSPENDED
        }
    }

    suspend fun receive() = call(Actors::receive)
    /** Null if nothing came. */
    suspend fun receiveWithin(ms: Long) = call { Actors.receiveWithin(it, ms * MS) }.takeIf { it !== Actor.NOTHING }
    suspend fun self() = call(Actors::self) as Actor
    suspend fun send(to: Any?, m: Any?) = call { Actors.send(it, to as Ref, m) }
    suspend fun sendWithin(to: Any?, m: Any?, ms: Long) = call { Actors.sendWithin(it, to as Ref, m, ms * MS) } as Boolean
    suspend fun ask(to: Any?, ms: Long, request: (Ref) -> Any?) = call { Actors.ask(it, to as Ref, { _, r -> request(r as Ref) }, ms * MS) }
        .let { if (it is AskError) it.error() else it }
    suspend fun spawn(name: String, bound: Pair<Int, OnFull>? = null, block: suspend Do.() -> Any?) =
        call { Actors.spawn(it, name, body(block), bound?.first?.toLong() ?: 0, bound?.second) } as Actor
    suspend fun watch(a: Actor, to: (Any?) -> Any? = { it }) = call { Actors.watch(it, a) { _, e -> to(e) } }
    suspend fun startChild(name: String, block: suspend Do.() -> Any?) = call { Actors.startChild(it, name, body(block), 0, null) } as Actor
    suspend fun haltChild(a: Actor) = call { Actors.haltChild(it, a) }
    suspend fun restartChild(a: Actor, block: suspend Do.() -> Any?) = call { Actors.restartChild(it, a, body(block)) }
    suspend fun releaseChild(a: Actor, reason: Any?) = call { Actors.releaseChild(it, a, reason) }

    suspend fun sleep(ms: Long) = call { Clocks.sleep(it, ms * MS) }
    suspend fun yield() = call(Clocks::yield)
    /** In milliseconds. */
    fun now() = Clocks.now(cx) / MS

    suspend fun fork(block: suspend Do.() -> Any?) = call { Forked.fork(it, body(block)) } as Forked
    suspend fun join(f: Forked) = call(f::join)
    /** Null if there is no value. */
    suspend fun joinOption(f: Forked) = call(f::joinOption).takeIf { it !== Forked.NONE }
    suspend fun cancel(f: Forked) = call(f::cancel)
    suspend fun scope(block: suspend Do.() -> Any?) = call { Regions.scope(it, body(block)) }
    suspend fun race(vararg blocks: suspend Do.() -> Any?) = call { Regions.race(it, blocks.map(::body)) }
    /** Null if the time was up. */
    suspend fun timeout(ms: Long, block: suspend Do.() -> Any?) =
        call { Regions.timeLimit(it, body { sleep(ms) }, body(block)) }.takeIf { it !== Regions.TIME_UP }
    suspend fun ensuring(cleanup: suspend Do.() -> Any?, block: suspend Do.() -> Any?) =
        call { Regions.tryFinally(it, body(block), body(cleanup)) }
    suspend fun runtime(block: suspend Do.() -> Any?) = call { Regions.runtime(it, body(block)) }
    suspend fun <A> blocking(run: () -> A) = call { Blocking.call(it, run) }
    /** As a method of Java that may block. */
    suspend fun java(run: () -> Any?) = call {
        Blocking.callNow(it, object : Foreign {
            override fun blocks() = true
            override fun call() = run()
            override fun failure(t: Throwable) = "threw ${t.message}"
        }, POS)
    }

    fun fail(error: Any?): Nothing = throw Failure(error, POS)
    fun crash(message: String): Nothing = throw Panic(message, null)
    suspend fun forever(): Nothing {
        while (true) sleep(1_000_000)
    }

    companion object {
        const val MS = 1_000_000L
    }
}

package korvai

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Begins a line that says what the test is at, for when it does not end. */
private const val STEP = "at: "

/**
 * Ends a computation in every way, while it waits for everything that a fiber can wait for, with everything in its `finally` block
 * that takes time or could be cancelled itself. Whichever three come together, the blocks run once, from the inside out, to their
 * end, and before anything after them.
 */
class CancellationTest : KorvaiTest() {
    private val server = TestServer()

    @AfterTest
    fun close() = server.close()

    private fun request(path: String) = "withHttpOnNetwork { recover({ httpGet(\"${server.base}$path\").status }) { _: HttpError -> 0 } }"

    /** Ways to wait for longer than any test. Or to leave: these end in the same way, without help from outside. */
    private val waits = mapOf(
        "sleep" to "long()",
        "yield" to "loop { yield(); Clock.sleep(1.millis) }",
        "join" to "scope { val t = fork { long() }; join(t) }",
        "joinOption" to "scope { val t = fork { long() }; num(joinOption(t)) }",
        "the end of a scope" to "scope { fork { long() }; 1 }",
        "par" to "par([1, 2, 3]) { _ -> long() }.size",
        "a few at a time" to "par([1, 2, 3, 4, 5], { _ -> long() }, atMost = 2).size",
        "race" to "race([{ long() }, { long() + 1 }])",
        "timeout" to "num(timeout(120.minutes) { long() })",
        "a call" to "{ val n = long(); n + 1 }",
        "a deep call" to "deep(3000)",
        "recover" to "recover({ long(); fail(1) }) { n: Int -> n }",
        "a body whose power can go" to "{ forAllPowerCuts { disk -> { disk.untilCut { try { writeText(\"a\", \"x\"); long() } finally { deleteFile(\"a\") } } } }; 1 }",
        "a body when the power is back" to "{ forAllPowerCuts { disk -> { disk.untilCut { writeText(\"a\", \"x\") }; disk.afterCut { long() } } }; 1 }",
        "recover that is for another error" to "recover({ recover({ other(); long(); fail(1) }) { _: OtherError -> 0 } }) { n: Int -> n }",
        "a case, with a finally block of its body to come" to "recover({ recover({ try { fail(1) } finally { Clock.sleep(1.millis) }; other(); 0 }) { _: OtherError -> 0 } }) { _: Int -> long() }",
        "try" to "try { long() } finally { Clock.sleep(1.millis) }",
        "ask" to "scope { val a = idle(); recover({ ask(a, { r -> r }, 60.minutes) }) { _ -> 0 } }",
        // In a `finally` block it does not wait for room, but the body goes on to do so.
        "send" to "scope { val a = full(); send(a, me()); long() }",
        "sendWithin" to "scope { val a = full(); recover({ sendWithin(a, me(), 60.minutes); long() }) { _ -> 0 } }",
        "receive" to "alone { val m: Int = receive(); m }",
        "receiveWithin" to "alone { val m: Option[Int] = receiveWithin(60.minutes); num(m) }",
        "watch" to "alone { val a: Ref[Int] = spawn(\"a\") { long() }; watch(a, { _ -> 1 }); receive() }",
        "a supervisor" to "Runtime.live.run { recover({ supervise(OneForOne(3, 10.seconds), [child(childKey(\"c\"), { alone { receive() } })]); 1 }) { _: SupervisorGaveUp -> 0 } }",
        "a clause" to "handle op() with Op { op() -> resume(long()) }",
        "a clause that takes turns" to "{ var n = 0; handle { op(); long() } with Op { op() -> { n = n + 1; turn(); resume(n) } } }",
        "a clause for another fiber" to "{ var n = 0; handle { par([1, 2, 3]) { _ -> op() }; long() } with Op { op() -> { n = n + 1; turn(); resume(n) } } }",
        "a clause that takes turns with one further out" to "{ var n = 0; handle { par([1, 2, 3]) { _ -> { count(\"n\", 1); op() } }; long() } with Op { op() -> { n = n + 1; turn(); resume(n) } } with Metrics { count(_, _) -> { n = n + 1; turn(); resume(()) }; gauge(_, _) -> resume(()); metrics() -> resume([]) } }",
        "a turn in a clause" to "{ var n = 0; handle scope { fork { op() }; fork { op() }; long() } with Op { op() -> { n = n + 1; turn(); resume(n) } } }",
        "a resumed body" to "handle { op(); long() } with Op { op() -> { val r = resume(1); r + 1 } }",
        "a body in another fiber" to "handle { op(); long() } with Op { op() -> scope { val t = fork { resume(1) }; join(t) } }",
        "a body in another fiber that others use" to "handle { op(); par([1, 2]) { _ -> op() + long() }.size } with Op { op() -> scope { val t = fork { resume(1) }; join(t) } }",
        "a request" to "withHttpAnswers({ _ -> { long(); HttpResponse(200) } }) { recover({ httpGet(\"a\").status }) { _: HttpError -> 0 } }",
        "a body that is started with something else" to "withEnv(emptyMap()) { long() + args().size }",
        "what is there if nothing else is" to "{ val none: Option[Int] = None; none.orElse { long() } }",
        "a change to what may be there" to "num(Some(1).map { _ -> long() })",
        "two that may be there" to "num(Some(1).flatMap { _ -> Some(long()) })",
        "a runtime" to "Runtime.live.run { long() }",
        "a runtime that no type shows" to "hide({ Runtime.live.run { long() } })",
        "fibers of a runtime that no type shows" to
            "hide({ var n = 0; handle Runtime.live.run { par([1, 2, 3]) { _ -> op() }; long() } with Op { op() -> { n = n + 1; resume(n) } } })",
        "a runtime that uses a handler around it" to "handle Runtime.live.run { op() } with Op { op() -> { long(); resume(1) } }",
        "a metric that is sent elsewhere" to "handle { count(\"n\", 1); 1 } with Metrics { count(_, _) -> { long(); resume(()) }; gauge(_, _) -> resume(()); metrics() -> resume([]) }",
        "a gauge that is sent elsewhere" to "handle { gauge(\"n\", 1); 1 } with Metrics { count(_, _) -> resume(()); gauge(_, _) -> { long(); resume(()) }; metrics() -> resume([]) }",
        "metrics from elsewhere" to "handle metrics().size with Metrics { count(_, _) -> resume(()); gauge(_, _) -> resume(()); metrics() -> { long(); resume([]) } }",
        "metrics that several fibers send" to "{ var n = 0; handle { par([1, 2, 3]) { _ -> count(\"n\", 1) }; long() } with Metrics { count(_, _) -> { n = n + 1; turn(); resume(()) }; gauge(_, _) -> resume(()); metrics() -> resume([]) } }",
        "a finally block" to "{ try { () } finally { Clock.sleep(20.millis) }; long() }",
        "a clause that gives up" to "handle { op(); 1 } with Op { op() -> long() }",
        "a clause, past a handler for the same" to "handle pastOp({ op() }) with Op { op() -> resume(long()) }",
        "a clause that takes turns, past a handler" to "{ var n = 0; handle pastOp({ par([1, 2, 3]) { _ -> op() }; long() }) with Op { op() -> { n = n + 1; turn(); resume(n) } } }",
        "a body in another fiber, past a handler" to "handle pastOp({ op(); long() }) with Op { op() -> scope { val t = fork { resume(1) }; join(t) } }",
        "nothing, and gives up past a handler" to "pastQuit({ quit() })",
        "nothing, and fails past a recover" to "pastFail({ fail(\"own\") })",
        "a function that names another error" to "named({ other(); long() })",
        "a case for an error that a callback names" to "handle named({ failIn(\"x\") }) with _: String -> long()",
        "fibers, in a function that names another error" to "named({ par([1, 2, 3]) { _ -> other(); long() }.size })",
        "nothing, and fails past a function that names another error" to "named({ other(); fail(\"own\") })",
        "nothing, and gives up" to "quit()",
        "nothing, and fails" to "fail(\"own\")",
        "nothing, and gives up in a fiber" to "scope { fork { quit() }; long() }",
        "nothing, and fails in a fiber" to "scope { fork { fail(\"own\") }; long() }",
        "nothing, and fails in a clause" to "{ var n = 0; handle scope { fork { op() }; long() } with Op { op() -> { n = n + 1; fail(\"own\") } } }",
    )

    /** Ways to end `body`. */
    private val ends = mapOf(
        "timeout" to "{ timeout(5.millis) { body() }; () }",
        "race" to "{ race([body, { begun(); 1 }]); () }",
        "cancel" to "scope { val t = fork { body() }; begun(); cancel(t); joinOption(t); () }",
        "cancel, and no join" to "scope { val t = fork { body() }; begun(); cancel(t) }",
        "cancel twice" to "{ timeout(6.millis) { scope { val t = fork { body() }; begun(); cancel(t); Clock.sleep(1.millis); cancel(t) } }; () }",
        "one of a few at a time fails" to "recover({ par([1, 2, 3], { i -> { if i == 1 { body(); () } else { begun(); failIn(\"s\") } } }, atMost = 2); () }) { _: String -> () }",
        "a sibling fails" to "recover({ scope { fork { body() }; fork { begun(); failIn(\"s\") }; () } }) { _: String -> () }",
        "a fiber of the scope fails" to "recover({ scope { fork { begun(); failIn(\"s\") }; body(); () } }) { _: String -> () }",
        "a fiber fails, past the recover around the others" to
            "recover({ scope { recover({ fork { begun(); failIn(\"s\") }; body(); other() }) { _: OtherError -> () } } }) { _: String -> () }",
        "the scope fails" to "recover({ scope { fork { body() }; begun(); failIn(\"s\") } }) { _: String -> () }",
        "the scope fails, past a recover" to "recover({ recover({ scope { fork { body() }; begun(); other(); failIn(\"s\") } }) { _: OtherError -> () } }) { _: String -> () }",
        "a clause fails, past a recover" to "recover({ recover({ handle scope { fork { begun(); stop() }; fork { body() }; other() } with Stop { stop() -> failIn(\"s\") } }) { _: OtherError -> () } }) { _: String -> () }",
        "reading JSON fails" to "recover({ scope { fork { body() }; begun(); mapFail({ \"[1]\".parseJson[Json].to[Int] }) { e: Invalid[Any] -> e.message }; () } }) { _: String -> () }",
        "making a record of texts fails" to "recover({ scope { fork { body() }; begun(); mapFail({ emptyMap().put(\"n\", \"x\").toRecord[Evens]() }) { e: Invalid[Any] -> e.message }; () } }) { _: String -> () }",
        "a rule is broken" to "recover({ scope { fork { body() }; begun(); mapFail({ Even(3 * begins()) }) { e: Invalid[Any] -> e.message }; () } }) { _: String -> () }",
        "a copy breaks a rule" to "recover({ scope { fork { body() }; begun(); mapFail({ Even(2).copy(n = 3 * begins()) }) { e: Invalid[Any] -> e.message }; () } }) { _: String -> () }",
        "a clause gives up" to "handle scope { fork { begun(); stop() }; body(); () } with Stop { stop() -> () }",
        "a clause for a metric gives up" to "handle scope { fork { begun(); count(\"end\", 1) }; fork { begun(); count(\"end\", 1) }; body(); () } with Metrics { count(n, _) -> if n == \"end\" { () } else { resume(()) }; gauge(_, _) -> resume(()); metrics() -> resume([]) }",
        "a clause gives up that was asked past a handler" to "handle scope { fork { begun(); pastStop({ stop() }) }; body(); () } with Stop { stop() -> () }",
        "a clause gives up around a handler that is passed" to "{ val _: Int = handle pastStop({ scope { fork { begun(); stop() }; body() } }) with Stop { stop() -> 0 }; () }",
        "a fiber fails past a recover" to "recover({ scope { fork { begun(); pastFail({ failIn(\"s\") }) }; fork { pastFail(body) }; () } }) { _: String -> () }",
        "several fibers fail past a function that names another error" to
            "recover({ scope { fork { named({ par([1, 2, 3]) { _ -> begun(); other(); failIn(\"s\") }.size }) }; fork { named(body) }; () } }) { _: String -> () }",
        "a fiber fails that a function which names another error has around it, and its scope not" to
            "recover({ scope { named({ other(); fork { begun(); failIn(\"s\") }; body() }); () } }) { _: String -> () }",
        "a clause that waits fails, past a function that names another error" to
            "recover({ named({ handle scope { fork { begun(); stop() }; fork { body() }; other(); 1 } with Stop { stop() -> { Clock.sleep(1.millis); failIn(\"s\") } } }); () }) { _: String -> () }",
        "a clause that takes turns gives up" to "{ var n = 0; handle scope { fork { begun(); stop() }; body(); () } with Stop { stop() -> { n = n + 1; Clock.sleep(1.millis); () } } }",
        "a clause fails" to "recover({ handle scope { fork { begun(); stop() }; fork { body() }; () } with Stop { stop() -> failIn(\"s\") } }) { _: String -> () }",
        "a clause gives up after resuming in a fiber" to "handle scope { fork { begun(); stop() }; body(); () } with Stop { stop() -> scope { val t = fork { begun(); 1 }; join(t); () } }",
        "a clause gives up that others wait for" to "{ var n = 0; handle scope { fork { askers() }; body(); () } with Stop { stop() -> { n = n + 1; Clock.sleep(1.millis); if n > 1 { () } else { resume(1) } } } }",
        "a clause fails that others wait for" to "recover({ var n = 0; handle scope { fork { askers() }; body(); () } with Stop { stop() -> { n = n + 1; Clock.sleep(1.millis); if n > 1 { failIn(\"s\") } else { resume(1) } } } }) { _: String -> () }",
        "a handler around a runtime gives up" to "handle Runtime.live.run { scope { fork { askers() }; body(); () } } with Stop { stop() -> () }",
        "a handler around a runtime fails" to "recover({ handle Runtime.live.run { scope { fork { askers() }; body(); () } } with Stop { stop() -> failIn(\"s\") } }) { _: String -> () }",
        "its actor is stopped" to "scope { val a: Ref[Int] = spawn(\"a\") { body() }; begun() }",
        "the actor that its scope is in is stopped" to "scope { val a: Ref[Int] = spawn(\"a\") { scope { fork { body() }; () } }; begun() }",
        "its supervisor is stopped" to
            "scope { spawn(\"s\") { supervise(OneForOne(3, 10.seconds), [child(childKey(\"c\"), { val _: Option[Int] = receiveWithin(1.millis); body() }, decide = { _: String -> Stop })]) }; begun() }",
        "the runtime is cancelled" to "{ race([{ Runtime.live.run { body() } }, { begun(); 1 }]); () }",
        "in a finally block" to "try { () } finally { timeout(5.millis) { body() }; () }",
        "in a finally block of something cancelled" to "{ timeout(1.millis) { try { long() } finally { timeout(5.millis) { body() }; () } }; () }",
        "both at once" to "{ timeout(5.millis) { race([body, { Clock.sleep(5.millis); 1 }]) }; () }",
    )

    /** What takes time in a `finally` block. */
    private val cleanups = mapOf(
        "nothing" to "()",
        "sleep" to "Clock.sleep(3.millis)",
        "yield" to "{ yield(); yield() }",
        "note" to "{ note(\"x\"); drop(\"x\") }",
        "scope" to "scope { fork { Clock.sleep(2.millis) }; fork { yield() }; () }",
        "join" to "scope { val t = fork { Clock.sleep(2.millis); 1 }; join(t); () }",
        "cancel" to "scope { val t = fork { long() }; Clock.sleep(1.millis); cancel(t); joinOption(t); () }",
        "timeout" to "{ timeout(2.millis) { long() }; () }",
        "race" to "{ race([{ long() }, { Clock.sleep(1.millis); 1 }]); () }",
        "try" to "try { Clock.sleep(1.millis) } finally { note(\"x\"); Clock.sleep(1.millis); drop(\"x\") }",
        "recover" to "recover({ Clock.sleep(1.millis); fail(1) }) { _: Int -> Clock.sleep(1.millis) }",
        "an error that passes a recover" to
            "recover({ recover({ try { other(); failIn(\"s\") } finally { Clock.sleep(1.millis) } }) { _: OtherError -> note(\"wrong\") } }) { _: String -> Clock.sleep(1.millis) }",
        "a note, past a handler" to "{ pastLog({ note(\"x\"); Clock.sleep(1.millis); drop(\"x\"); 1 }); () }",
        "an error, past a recover" to "recover({ pastFail({ Clock.sleep(1.millis); failIn(\"s\") }); note(\"wrong\") }) { _: String -> Clock.sleep(1.millis) }",
        "an error, past a function that names another one" to
            "recover({ named({ try { other(); failIn(\"s\") } finally { Clock.sleep(1.millis) } }); note(\"wrong\") }) { _: String -> Clock.sleep(1.millis) }",
        "ask" to "scope { val a = echo(); recover({ ask(a, { r -> r }, 1.minute); () }) { _ -> note(\"wrong\") } }",
        "receive" to "{ alone { val m: Option[Int] = receiveWithin(2.millis); num(m) }; () }",
        "a handler" to "{ var n = 0; handle { par([1, 2]) { _ -> op() }; () } with Op { op() -> { n = n + 1; Clock.sleep(1.millis); resume(n) } } }",
        "a clause that gives up" to "handle scope { fork { op() }; long(); () } with Op { op() -> () }",
        "a clause that fails" to "recover({ handle scope { fork { op() }; long(); () } with Op { op() -> failIn(\"s\") } }) { _: String -> () }",
        "a body in another fiber" to "handle { op(); Clock.sleep(1.millis) } with Op { op() -> scope { val t = fork { resume(1) }; join(t) } }",
        "a runtime" to "Runtime.live.run { Clock.sleep(1.millis) }",
        "a runtime that no type shows" to "{ hide({ Runtime.live.run { Clock.sleep(1.millis); 1 } }); () }",
        "a runtime where a request is made, which blocks the thread" to
            "scope { val a = echo(); recover({ ask(a, { r -> { hide({ Runtime.live.run { Clock.sleep(1.millis); 1 } }); r } }, 1.minute); () }) { _ -> note(\"wrong\") } }",
        "a deep recursion without effects" to "{ steps(2500); () }",
        "files in memory" to "withFilesInMemory(emptyMap()) { recover({ writeText(\"a\", \"x\"); readText(\"a\"); () }) { _: FileError -> note(\"wrong\") } }",
        "a disk whose power goes" to
            "forAllPowerCuts { disk -> { disk.untilCut { Clock.sleep(1.millis); replaceText(\"a\", \"x\") }; val t = disk.afterCut { Clock.sleep(1.millis); recover({ readText(\"a\") }) { _ -> \"x\" } }; if t != \"x\" { note(\"wrong\") } } }",
        "what it was started with" to "withEnv(emptyMap().put(\"A\", \"1\")) { Clock.sleep(1.millis); if env(\"A\") != Some(\"1\") { note(\"wrong\") } }",
        "a request" to "withHttpAnswers({ r -> { Clock.sleep(1.millis); jsonResponse(200, r.url) } }) { recover({ val r = httpGet(\"a\").orBadStatus; if r.json[String]() != \"a\" || r.text == \"a\" { note(\"wrong\") } }) { _: HttpError -> note(\"wrong\") } }",
        "metrics" to "{ count(\"n\", 1); gauge(\"g\", 2); metrics(); () }",
        "metrics that are sent elsewhere" to "handle { count(\"n\", 1); gauge(\"n\", 1); if metrics() != [] { note(\"wrong\") } } with Metrics { count(_, _) -> { Clock.sleep(1.millis); resume(()) }; gauge(_, _) -> { yield(); resume(()) }; metrics() -> { Clock.sleep(1.millis); resume([]) } }",
        "JSON that is wrong" to "{ recover({ \"[1, x]\".parseJson[List[Int]]; note(\"wrong\") }) { _: Invalid[Any] -> Clock.sleep(1.millis) }; () }",
        "a rule in JSON that is broken" to "{ recover({ \"[2, 3]\".parseJson[List[Even]]; note(\"wrong\") }) { _: Invalid[Any] -> Clock.sleep(1.millis) }; () }",
        "a rule for a record of texts that is broken" to "{ recover({ emptyMap().put(\"n\", \"3\").toRecord[Evens](); note(\"wrong\") }) { _: Invalid[Any] -> Clock.sleep(1.millis) }; () }",
        "a rule for a record of texts that leaves the stack" to "{ recover({ val d = emptyMap().put(\"n\", \"5000\").toRecord[Deeps](); if d.n != Deep(5000) { note(\"wrong\") } }) { _: Invalid[Any] -> note(\"wrong\") }; () }",
        "a rule in JSON that leaves the stack" to "{ recover({ val d = \"[5000, 5001]\".parseJson[List[Deep]]; if d.size != 2 { note(\"wrong\") } }) { _: Invalid[Any] -> note(\"wrong\") }; () }",
        "a copy that breaks a rule" to "{ recover({ Even(2).copy(n = 3 * begins()); note(\"wrong\") }) { _: Invalid[Any] -> Clock.sleep(1.millis) }; () }",
        "fail" to "failIn(\"cleanup\")",
    )

    /** What `serve` answers, and who leaves before it does, is in HttpServerTest. */
    private val serving = "recover({ serve(0) { _ -> HttpResponse(200) } }) { _: Exit -> () }"

    /** These cannot be in a deterministic run. They are not combined with each other, as none of them can be in another one. */
    private val liveWaits = mapOf(
        "a deterministic run that uses a handler around it" to "handle Runtime.deterministic(1).run { op() } with Op { op() -> { long(); resume(1) } }",
        "fibers of a deterministic run that use a handler around it" to
            "{ var n = 0; handle Runtime.deterministic(1).run { par([1, 2, 3]) { _ -> loop { op() } }.size } with Op { op() -> { n = n + 1; turn(); resume(n) } } }",
        "a server that does not answer" to request("/slow"),
        "the rest of an answer" to request("/stuck"),
        "a server that another one sent it on to" to request("/to?/slow"),
        "the end of the process" to "{ waitForStop(); 1 }",
        "a server that nobody asks" to "{ $serving; 1 }",
        "a search" to "{ forAllSeeds(1_000_000_000) { s -> { Runtime.deterministic(s).run { Clock.sleep(1.second) } } }; 1 }",
    )
    private val liveEnds = mapOf(
        "a handler around a deterministic run gives up" to "handle Runtime.deterministic(1).run { scope { fork { askers() }; body(); () } } with Stop { stop() -> () }",
        "a handler around a deterministic run fails" to
            "recover({ handle Runtime.deterministic(1).run { scope { fork { askers() }; body(); () } } with Stop { stop() -> failIn(\"s\") } }) { _: String -> () }",
    )
    private val liveCleanups = mapOf(
        "a deterministic run" to "Runtime.deterministic(1).run { par([1, 2]) { _ -> Clock.sleep(1.second) }; () }",
        "a server" to "{ timeout(2.millis) { $serving }; () }",
        "a request over the network" to "{ val status = ${request("/hello")}; if status != 200 { note(\"wrong\") } }",
        "a file" to "withFilesOnDisk { recover({ listFolder(\"\"); () }) { _: FileError -> note(\"wrong\") } }",
    )

    /**
     * What the prelude has that is in none of these, and why. Whatever can wait, or runs something that can, belongs into the maps
     * above. If it cannot be there, a test of its own has to show what happens if it is cancelled, and is named here.
     */
    private val elsewhere = mapOf(
        "gives an answer at once" to "now nextInt println self node nodes members lookup register joinGroup incarnation uptime",
        "only for searches, as `a search` is there" to "replay int bool string oneOf list",
        "waits for a person: `a cancelled readLine leaves the line to the next one`" to "readLine",
        "a cluster: `a cancelled cluster cleans up on every node that is there`, the same in a storm in StormTest, and LiveClusterTest" to
            "DeterministicRuntime.cluster entry spawnOn partition heal crash restart freeze shiftClock",
        "calls that block: `a file that nobody writes to can be cancelled, and holds up nobody` and `files in a finally block`" to
            "fileRead fileWrite fileList fileStat folderCreate fileDelete fileMove fileSync",
        "ends in one of the operations of Files and Sync" to "syncFile readBytes writeBytes appendText createFolder fileInfo moveFile",
        "ends in the operation of Http, as `httpGet` does" to "httpSend httpRequest httpDelete httpPost httpPut httpPostJson httpPutJson",
        "what `untilCut` and `afterCut` perform, and only `forAllPowerCuts` handles" to "simulatedDisk keepDisk",
        "what `supervise` performs" to "startChild restartChild haltChild releaseChild",
        "only asks: `ask` is there" to "findChild",
        "is a `fail`" to "exit",
    )

    /** What makes a request cannot leave the stack, so the fiber blocks its thread. It is not in `waits`, as no handler further out can end it. */
    @Test
    fun `a runtime where a request is made can be cancelled`() {
        for (rt in listOf("Runtime.live", "Runtime.deterministic(1)")) assertEquals("ended\ncleaned\nend", main("""
            $rt.run {
              handle scope {
                fork {
                  try {
                    val a: Ref[Ref[Int]] = spawn("idle") { Clock.sleep(60.minutes) }
                    recover({ ask(a, { r -> { hide({ Runtime.live.run { Clock.sleep(60.minutes); 1 } }); r } }, 60.minutes); () }) { _ -> () }
                    println("late")
                  } finally { println("cleaned") }
                }
                Clock.sleep(20.millis)
                fail("no")
              } with _: String -> println("ended")
              println("end")
            }
        """, "fun hide(f: () -> Int): Int = f()"), rt)
    }

    @Test
    fun `everything that can wait is in here`() {
        val decls = Korvai.prelude.decls
        val pure = setOf("Fail", "Mutation")
        fun Row?.waits() = this != null && effects.any { it.name !in pure }
        val names = decls.filterIsInstance<EffectDecl>().filter { it.isPub }.flatMap { e -> e.ops.map { it.name } } + decls.filterIsInstance<FunDecl>()
            .filter { f -> (f.isPub || f.receiver != null) && (f.row.waits() || f.row?.effects?.isNotEmpty() == true || f.params.any { p -> (p.type as? FunType)?.row.waits() }) }.map { it.fullName }
        val said = elsewhere.values.flatMap { it.split(' ') }
        val code = listOf(waits, ends, cleanups, liveWaits, liveEnds, liveCleanups).flatMap { it.values }.joinToString("\n")
        val used = names.filter { Regex("(?<![A-Za-z])${it.substringAfter('.')}(?![A-Za-z])").containsMatchIn(code) }
        assertEquals("", (names - used.toSet() - said.toSet()).distinct().joinToString(), "a new way to wait has to be in `waits`, `ends` and `cleanups`, see .claude/skills/scenarios")
        assertEquals("", (said - names.toSet()).joinToString(), "the prelude does not have these any more")
        assertEquals("", said.filter { it in used && '.' !in it }.joinToString(), "these are in the scenarios, so they need no reason")
    }

    private fun table(cases: Map<String, String>, param: String) = "[\n" + cases.entries.joinToString(",\n") { (name, code) -> "(\"$name\", { $param$code })" } + ",\n]"

    private fun source(live: Boolean, main: String, waits: Map<String, String> = this.waits): String {
        val row = "{Fiber, Actors, Supervision, Clock, Metrics, Log, Quit, Fail[String]${if (live) ", Blocking, HttpServer, Shutdown" else ""}}"
        return """
            effect Log { note(s: String): Unit; drop(s: String): Unit; seen(s: String): Boolean }
            effect Quit { quit(): Int }
            effect Op { op(): Int }
            effect Stop { stop(): Int }
            type OtherError = Other
            value One(n: Int) where n < 1
            value Two(n: Int) where n < 2
            value Else(n: Int) where n < 1 else Other
            record Three(b: One, a: Else, c: Two)
            fun three(): Invalid[Three] = recover({ "{\"b\": 5, \"a\": 5, \"c\": 5}".parseJson[Three]; Invalid([]) }) { e -> e }
            value Even(n: Int) where n % 2 == 0
            record Evens(n: Even)
            record Deeps(n: Deep)
            value Deep(n: Int) where steps(n) == n
            fun steps(n: Int): Int = if n == 0 { 0 } else { 1 + steps(n - 1) }
            // Not a constant, so that the program asks the rule.
            fun begins(): Int = [1].fold(0, { a, b -> a + b })
            fun long(): Int / {Clock} = { Clock.sleep(60.minutes); 1 }
            // Nothing interrupts a clause that takes turns, and only virtual time is quick.
            fun turn(): Unit / {Clock} = Clock.sleep(${if (live) "5.millis" else "60.minutes"})
            fun deep(n: Int): Int / {Clock} = if n == 0 { long() } else { deep(n - 1) + 1 }
            // By its type it does not wait, and nobody can see what it calls.
            fun hide(f: () -> Int): Int = f()
            fun num(x: Option[Int]): Int = match x { Some(n) -> n; None -> 0 }
            fun failIn[A](s: String): A / {Fail[String]} = fail(s)
            // The body has begun, and has had some time to wait.
            fun begun(): Unit / {Clock, Log} = if seen("in") { Clock.sleep(2.millis) } else { Clock.sleep(1.millis); begun() }
            // It never does fail.
            fun other(): Unit / {Fail[OtherError]} = if begins() == 0 { fail(Other) } else { () }
            // These handle what they perform themselves, and what `f` does goes past them.
            fun pastOp[e](f: () -> Int / e): Int / e = handle { op(); f() } with Op { op() -> resume(0) }
            fun pastStop[e](f: () -> Int / e): Int / e = handle { if begins() == 0 { stop(); () }; f() } with Stop { stop() -> 0 }
            fun pastQuit[e](f: () -> Int / e): Int / e = handle { if begins() == 0 { quit(); () }; f() } with Quit { quit() -> 0 }
            fun pastFail[e](f: () -> Int / e): Int / e = recover({ val r = f(); if begins() == 0 { fail("lib") } else { r } }) { _: String -> 0 }
            // It handles both, but of `f` only the one that is named.
            fun named[e](f: () -> Int / {Fail[OtherError] | e}): Int / e = handle { val r = f(); if begins() == 0 { fail("lib") } else { r } } with _: OtherError -> 0 with _: String -> 0
            fun pastLog[e](f: () -> Int / e): Int / e = handle { note("lib"); f() } with Log { note(_) -> resume(()); drop(_) -> resume(()); seen(_) -> resume(false) }
            fun askers(): Unit / {Fiber, Clock, Log, Stop} = { par([1, 2, 3, 4]) { _ -> begun(); stop() }; () }
            fun idle(): Ref[Ref[Int]] / {Actors, Clock} = spawn("idle") { long() }
            fun echo(): Ref[Ref[Int]] / {Actors, Clock} = spawn("echo") { val r = receive(); Clock.sleep(1.millis); send(r, 1) }
            fun me(): Ref[Int] / {Actors, Clock} = spawn("me") { long() }
            fun full(): Ref[Ref[Int]] / {Actors, Clock} = { val a = spawn("full", mailbox = Bounded(1)) { long() }; send(a, me()); a }
            // In an actor, as only they can receive.
            fun alone[e](body: () -> Int / {Actor[Int], Actors, Clock | e}): Int / {Fiber, Actors, Clock | e} = Runtime.live.run { body() }
            fun waits(): List[(String, () -> Int / $row)] = ${table(if (live) waits + liveWaits else waits, "")}
            fun ends(): List[(String, (() -> Int / $row) -> Unit / $row)] = ${table(if (live) ends + liveEnds else ends, "body -> ")}
            fun cleanups(): List[(String, () -> Unit / $row)] = ${table(if (live) cleanups + liveCleanups else cleanups, "")}
            fun work(wait: () -> Int / $row, cleanup: () -> Unit / $row): Int / $row =
              try {
                try { note("in"); wait(); note("late"); 1 } finally { note("a"); cleanup(); note("b") }
              } finally { note("c") }
            fun cell(end: (() -> Int / $row) -> Unit / $row, wait: () -> Int / $row, cleanup: () -> Unit / $row): List[String] / {Fiber, Actors, Supervision, Clock, Metrics${if (live) ", Blocking, HttpServer, Shutdown" else ""}} = {
              var log = []
              handle {
                handle (recover({ end({ work(wait, cleanup) }); 0 }) { _ -> 0 }) with Quit { quit() -> 0 }
                note("end")
                Clock.sleep(30.millis)
              } with Log {
                note(s) -> { log = log.append(s); resume(()) }
                drop(s) -> { log = log.filter { x -> x != s }; resume(()) }
                seen(s) -> resume(log.any { x -> x == s })
              }
              log
            }
            fun check(end: String, wait: String, cleanup: String, log: List[String]): Unit / {Console} = {
              val done = if cleanup == "fail" { ["a", "c", "end"] } else { ["a", "b", "c", "end"] }
              val ok = ["in"].concat(done)
              val begun = log.any { x -> x == "in" }
              if log != ok${if (live) " && begun" else ""} { println("${'$'}{end} / ${'$'}{wait} / ${'$'}{cleanup}: ${'$'}{log}") }
            }
            $main
        """
    }

    private fun run(source: String, seconds: Long) {
        val bytes = ByteArrayOutputStream()
        val out = PrintStream(bytes, true)
        val module = Korvai.load("test.krv", source)
        val (steps, said) = { bytes.toString().lines().partition { it.startsWith(STEP) } }.let { read ->
            val program = FutureTask {
                // What a `finally` block fails with that nobody waits for goes to the other stream.
                program(module, Host(out, PrintStream(ByteArrayOutputStream()))).runMain()
            }
            val thread = Thread.ofPlatform().daemon().name("test-program").start(program)
            try {
                program.get(seconds, TimeUnit.SECONDS)
            } catch (e: ExecutionException) {
                out.println((e.cause as? Exit)?.let { Natives.describe(it) } ?: e.cause.toString())
            } catch (_: TimeoutException) {
                val at = threads()
                thread.interrupt()
                thread.join(10_000)
                // To the log, as an executable shows only the beginning of what a test fails with.
                println("not done after $seconds seconds, in ${read().first.lastOrNull()}, ${if (thread.isAlive) "and still running 10 seconds after it was cancelled" else "but it could be cancelled"}\n$at")
                out.println("not done after $seconds seconds, in ${read().first.lastOrNull()}; the log has all threads")
            }
            read()
        }
        assertEquals("done\n", said.let { l -> if (l.size > 60) l.take(60) + "and ${l.size - 60} more" else l }.joinToString("\n"), steps.lastOrNull())
    }

    /**
     * How many seconds the cases of one test can take. The interpreter needs 40 for them, in an executable more, and some machines of GitHub
     * take 1.7 times as long as others. It is less than a test can take there, so that a hang is seen here, where all threads are known.
     */
    private val LONGEST = 250L

    /** Where all threads are that are not virtual, those at the same place together. */
    private fun threads() = Thread.getAllStackTraces().entries.groupBy({ (t, at) -> "${t.state}\n" + at.take(25).joinToString("\n") { "    $it" } }, { it.key.name })
        .entries.joinToString("\n") { (at, names) -> "${names.size} threads, ${names.take(8).joinToString()}: $at" }

    /** With every second wait from [first] on. In two tests, as each has [LONGEST], and there are more cases with each version. */
    private fun everySecond(first: Int) = run(
        source(
            false,
            """
            fun main() = {
              // Each run is on one thread, so several of them can go on at once.
              par(ends()) { x -> val (end, by) = x; waits().forEach { y -> val (wait, w) = y; cleanups().forEach { z ->
                val (cleanup, c) = z
                [1, 2, 3, 4, 5, 6].forEach { seed -> check(end, wait, cleanup, Runtime.deterministic(seed).run { cell(by, w, c) }) }
              } } }
              println("done")
            }
            """,
            waits.entries.filterIndexed { i, _ -> i % 2 == first }.associate { it.toPair() },
        ),
        LONGEST,
    )

    @Test
    fun `every end of every wait runs every finally block`() = everySecond(0)

    @Test
    fun `every end of every other wait runs every finally block`() = everySecond(1)

    /** Many at once, so that threads get into each other's way. A body whose time was up before it began does not count. */
    @Test
    fun `every end of every wait runs every finally block on the live runtime`() = run(
        source(
            true,
            """
            fun main() = {
              val alone = ${(liveWaits + liveEnds + liveCleanups).keys.joinToString(", ", "[", "]") { "\"$it\"" }}
              waits().forEach { y -> val (wait, w) = y
                println("$STEP${'$'}{wait}")
                // All of these at once would hold millions of calls, more than there is memory for.
                val atMost = if wait == "a deep call" { 6 } else { 1000 }
                par(ends(), { x -> val (end, by) = x; par(cleanups()) { z -> val (cleanup, c) = z; val apart = [end, wait, cleanup].filter { s -> alone.contains(s) }.size < 2; if apart { check(end, wait, cleanup, cell(by, w, c)) } } }, atMost = atMost)
              }
              println("done")
            }
            """,
        ),
        LONGEST,
    )
}

package weft

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively

abstract class WeftTest {
    /** Runs a program and returns what it printed. */
    protected fun run(source: String, input: List<String> = emptyList()): String = run(source, input) { _, _ -> }

    protected fun run(source: String, input: List<String>, check: (String, String) -> Unit): String {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val lines = input.iterator()
        val module = Weft.load("test.weft", source)
        val host = Host(PrintStream(out), PrintStream(err)) { if (lines.hasNext()) lines.next() else null }
        assertTimeoutPreemptively(Duration.ofSeconds(20)) { Weft.interpreter(module, host).runMain(module) }
        check(out.toString(), err.toString())
        return out.toString().trimEnd()
    }

    protected fun main(body: String, decls: String = "") = run("$decls\nfun main(): Unit = {\n$body\n}")

    protected fun panic(body: String, decls: String = "") = assertFailsWith<Panic> { main(body, decls) }.msg

    protected fun errors(source: String) =
        assertFailsWith<CompileErrors> { Weft.load("test.weft", source) }.errors.map { "${it.pos.line}:${it.pos.col} ${it.msg}" }

    protected val recover = """
        fun recover(body, onErr) = handle body() with Fail { fail(err) -> onErr(err) }
    """
}

class SyntaxTest : WeftTest() {
    @Test
    fun `core syntax from the spec`() = assertEquals(
        "hi, weft\n12.0\n[2, 4, 6]\n(1, \"a\")",
        run(
            """
            val greeting = "hi, "
            fun greet(name: String): Unit / {Console} =
              Console.println(greeting + name)
            type Shape =
              | Circle(radius: Double)
              | Rect(w: Double, h: Double)
            fun area(s: Shape): Double = match s {
              Circle(r)  -> 3.14159 * r * r
              Rect(w, h) -> w * h
            }
            fun main(): Unit / {Console} = {
              greet("weft")
              println(area(Rect(3.0, 4.0)).toString)
              val xs = [1, 2, 3].map { x -> x * 2 }
              println(xs.toString)
              println((1, "a").toString)
            }
            """,
        ),
    )

    @Test
    fun `braces after = are a block and in an argument are a function`() =
        assertEquals("3\n4", main("val a = { val b = 1; b + 2 }\nprintln(a.toString)\nprintln(twice({ 2 }).toString)", "fun twice(f) = f() + f()"))

    @Test
    fun `a new line ends a statement but not inside parentheses`() =
        assertEquals("(1, 2)\n3", main("val f = 1\n(f, 2)\nprintln((f, 2).toString)\nprintln((1\n + 2).toString)"))

    @Test
    fun `named arguments and defaults`() =
        assertEquals("P(1, 3)\nP(1, 2)", main("println(P(x = 1, y = 3).toString)\nprintln(P(1).toString)", "record P(x: Int, y: Int = x + 1)"))

    @Test
    fun `functions can be called as methods`() = assertEquals("7", main("println(3.plus(4).toString)", "fun plus(a, b) = a + b"))

    @Test
    fun `there are no implicit conversions`() = assertEquals("cannot apply '+' to String and Int", panic("println(\"n = \" + 1)"))

    @Test
    fun `match failure is a panic`() = assertEquals("no pattern matches 3", panic("match 3 { 1 -> () }"))

    @Test
    fun `all name errors are reported at once`() = assertEquals(
        listOf(
            "2:3 unknown name 'foo'", "3:3 cannot assign to 'x': it is not a local var",
            "4:10 effect Console has no operation 'print'",
        ),
        errors("fun main() = {\n  foo()\n  x = 1\n  Console.print(1)\n}"),
    )

    @Test
    fun `a val cannot be assigned`() =
        assertEquals(listOf("3:3 cannot assign to 'x': it is a val"), errors("fun main() = {\n  val x = 1\n  x = 2\n}"))

    @Test
    fun `handlers must cover the effect`() = assertEquals(
        listOf("2:3 handler for S is missing put"),
        errors("fun f(b) =\n  handle b() with S { get() -> resume(1) }\neffect S { get(): Int; put(n: Int): Unit }"),
    )

    @Test
    fun `resume is only for clauses`() =
        assertEquals(listOf("1:14 'resume' can only be used in a handler clause"), errors("fun main() = resume(1)"))

    @Test
    fun `operations shared by two effects need a qualifier`() = assertEquals(
        listOf("3:14 'get' is ambiguous: write A.get or B.get"),
        errors("effect A { get(): Int }\neffect B { get(): Int }\nfun main() = get()"),
    )

    @Test
    fun `the parser rejects try without finally`() = assertContains(errors("fun main() = try { 1 }")[0], "Fail handler")
}

class HandlerTest : WeftTest() {
    private val state = """
        effect State[S] { get(): S; put(s: S): Unit }
        fun runState[S, A, e](init: S, body: () -> A / {State[S] | e}): (A, S) / e = {
          var s = init
          handle body() with State[S] {
            get()    -> resume(s)
            put(n)   -> { s = n; resume(()) }
            return a -> (a, s)
          }
        }
        fun count(n) = if State.get() < n { State.put(State.get() + 1); count(n) }
    """

    @Test
    fun `deep handlers and the return clause`() = assertEquals("((), 50)", main("println(runState(0) { count(50) }.toString)", state))

    @Test
    fun `long resumed and recursive loops do not grow the stack`() =
        assertEquals("((), 100000)\ntrue", main("println(runState(0) { count(100000) }.toString)\nprintln(even(300000).toString)", "$state\nfun even(n) = if n == 0 { true } else { odd(n - 1) }\nfun odd(n) = if n == 0 { false } else { even(n - 1) }"))

    @Test
    fun `runaway recursion is a panic`() = assertEquals("stack overflow", panic("f(0)", "fun f(n) = 1 + f(n + 1)"))

    @Test
    fun `code after resume runs once the body is done`() = assertEquals(
        "body 1\nbody 2\nafter 2\nafter 1\n[1, 2]",
        main(
            """
            val r = handle { yieldTo(1); println("body 1"); yieldTo(2); println("body 2"); [] } with Gen {
              yieldTo(x) -> { val rest = resume(()); println("after " + x.toString); [x].concat(rest) }
            }
            println(r.toString)
            """,
            "effect Gen { yieldTo(x: Int): Unit }\nfun concat(a, b) = b.fold(a) { acc, x -> acc.append(x) }",
        ),
    )

    @Test
    fun `abort runs finally blocks innermost first, after the clause`() = assertEquals(
        "clause\ninner\nouter\nrecovered x",
        main(
            """
            println(recover({
              try { try { fail("x") } finally { println("inner") } } finally { println("outer") }
            }) { e -> { println("clause"); "recovered " + e } })
            """,
            recover,
        ),
    )

    @Test
    fun `a finally block can use the handler that is being aborted`() = assertEquals(
        "saved 7\nstopped",
        main(
            """
            println(handle { try { stop() } finally { save(7) } } with Ctl {
              stop() -> "stopped"
              save(n) -> { println("saved " + n.toString); resume(()) }
            })
            """,
            "effect Ctl { stop(): Nothing; save(n: Int): Unit }",
        ),
    )

    @Test
    fun `a clause performs effects in the handlers outside its own`() = assertEquals(
        "outer(inner(x))",
        main(
            """
            handle {
              handle { println(tag("x")) } with Tag { tag(s) -> resume(tag("inner(" + s + ")")) }
            } with Tag { tag(s) -> resume("outer(" + s + ")") }
            """,
            "effect Tag { tag(s: String): String }",
        ),
    )

    @Test
    fun `resume is one-shot`() = assertEquals(
        "resume was called twice",
        panic("handle { ask1() } with Ask { ask1() -> { resume(1); resume(2) } }", "effect Ask { ask1(): Int }"),
    )

    @Test
    fun `resume cannot be used after its clause`() = assertEquals(
        "resume was called after its handler clause returned",
        panic("val k = handle { ask1() } with Ask { ask1() -> { x -> resume(x) } }\nk(1)", "effect Ask { ask1(): Int }"),
    )

    @Test
    fun `panics are not failures`() = assertEquals("division by zero", panic("recover({ 1 / 0 }) { _ -> 0 }", recover))

    @Test
    fun `an unhandled user effect is a panic`() =
        assertEquals("no handler for effect Ask (performing 'ask1')", panic("ask1()", "effect Ask { ask1(): Int }"))

    @Test
    fun `failure in a clause of a direct handler ends its handle expression`() = assertEquals(
        "cleanup\ncaught no",
        main(
            """
            println(recover({
              handle { try { lookup("k") } finally { println("cleanup") } } with Db {
                lookup(k) -> if k == "ok" { resume(1) } else { fail("no") }
              }
            }) { e -> "caught " + e })
            """,
            "effect Db { lookup(k: String): Int }\n$recover",
        ),
    )

    @Test
    fun `standard input`() {
        assertEquals("a|b|", run("fun main() = println(readLine() + \"|\" + readLine() + \"|\" + readLine())", listOf("a", "b")))
    }
}

class FiberTest : WeftTest() {
    @Test
    fun `par joins in order`() = assertEquals(
        "[3, 2, 1]", main("println(par([3, 2, 1]) { n -> { Clock.sleep((n * 10).millis); n } }.toString)"),
    )

    @Test
    fun `a scope waits for tasks nobody joined`() =
        assertEquals("task\ndone", main("scope { fork { Clock.sleep(30.millis); println(\"task\") } }\nprintln(\"done\")"))

    @Test
    fun `a failing task cancels its siblings and the scope body, and the scope re-raises`() = assertEquals(
        "sibling cleanup\nbody cleanup\ncaught bad".lines().toSet(),
        main(
            """
            println(recover({ scope {
              fork { try { Clock.sleep(1.minute) } finally { println("sibling cleanup") } }
              fork { Clock.sleep(20.millis); fail("bad") }
              try { receive() } finally { println("body cleanup") }
            } }) { e -> "caught " + e })
            """,
            recover,
        ).lines().also { assertEquals("caught bad", it.last()) }.toSet(),
    )

    @Test
    fun `cancellation cannot be recovered, and joining a cancelled task fails`() = assertEquals(
        "Cancelled",
        main(
            """
            println(recover({ scope {
              val t = fork { recover({ Clock.sleep(1.minute); "slept" }) { _ -> "swallowed" } }
              cancel(t)
              join(t)
            } }) { e -> e.toString })
            """,
            recover,
        ),
    )

    @Test
    fun `finally blocks can block while cancelled`() = assertEquals(
        "flushed\nend",
        main("scope {\n val t = fork { try { Clock.sleep(1.minute) } finally { Clock.sleep(10.millis); println(\"flushed\") } }\n Clock.sleep(20.millis)\n cancel(t)\n}\nprintln(\"end\")"),
    )

    @Test
    fun `tasks cannot escape their scope`() =
        assertEquals("this Task has escaped the scope that created it", panic("val t = scope { fork { 1 } }\njoin(t)"))

    @Test
    fun `fork needs a scope`() = assertEquals("fork can only be used inside a scope", panic("fork { 1 }"))

    @Test
    fun `handler state shared by fibers does not race`() = assertEquals(
        "2000",
        main(
            """
            var n = 0
            handle { par([1, 2, 3, 4]) { _ -> many(500) } } with Tick { tick() -> { n = n + 1; resume(()) } }
            println(n.toString)
            """,
            "effect Tick { tick(): Unit }\nfun many(k) = if k > 0 { tick(); many(k - 1) }",
        ),
    )

    @Test
    fun `a blocking clause does not hold up other fibers`() = assertEquals(
        "fast\nslow",
        main(
            """
            handle { scope {
              fork { slow(); println("slow") }
              Clock.sleep(20.millis)
              fast()
              println("fast")
            } } with Io { slow() -> resume(Clock.sleep(300.millis)); fast() -> resume(()) }
            """,
            "effect Io { slow(): Unit; fast(): Unit }",
        ),
    )
}

class ActorTest : WeftTest() {
    private val counter = """
        type Msg = Inc(by: Int) | Get(replyTo: Ref[Int]) | Stop
        fun counter(n) = match receive() {
          Inc(k) if k < 0 -> fail("negative")
          Inc(k) -> counter(n + k)
          Get(r) -> { send(r, n); counter(n) }
          Stop -> ()
        }
        fun get(c) = ask(c, { r -> Get(r) }, 5.seconds)
        fun child(sup, name) = ask(sup, { r -> LookupChild(name, r) }, 5.seconds)
    """

    @Test
    fun `messages arrive in order`() = assertEquals(
        "3", main("val c = spawn(\"c\") { counter(0) }\nsend(c, Inc(1)); send(c, Inc(2))\nprintln(get(c).toString)", counter),
    )

    @Test
    fun `ask times out`() = assertEquals(
        "Timeout", main("val c = spawn(\"c\") { receive() ; receive() }\nprintln(recover({ ask(c, { r -> Get(r) }, 20.millis) }) { e -> e.toString })", counter + recover),
    )

    @Test
    fun `receiveWithin gives None on timeout`() = assertEquals("None", main("println(receiveWithin(10.millis).toString)"))

    @Test
    fun `watch reports how an actor ended, even if it already had`() = assertEquals(
        "Down(Ref(a), Normal)\nDown(Ref(a), Normal)\nDown(Ref(b), Failed(\"negative\"))",
        main(
            """
            val a = spawn("a") { counter(0) }
            watch(a); send(a, Stop); println(receive().toString)
            watch(a); println(receive().toString)
            val b = spawn("b") { counter(0) }
            watch(b); send(b, Inc(-1)); println(receive().toString)
            """,
            counter,
        ),
    )

    @Test
    fun `a crash nobody watches is reported`() {
        run("fun main() = { spawn(\"x\") { fail(\"oops\") }; Clock.sleep(50.millis) }", emptyList()) { _, err ->
            assertEquals("actor 'x' crashed: uncaught failure: \"oops\"", err.trim())
        }
    }

    @Test
    fun `actors stop with their owner, last started first`() = assertEquals(
        "end\nb\na",
        main("spawn(\"a\") { idle(\"a\") }; spawn(\"b\") { idle(\"b\") }\nClock.sleep(50.millis)\nprintln(\"end\")", "fun idle(n) = try { receive() } finally { println(n) }"),
    )

    @Test
    fun `a forked fiber cannot receive`() = assertContains(panic("scope { fork { receive() } }"), "a forked fiber cannot receive")

    @Test
    fun `one for one restarts only the failed child and keeps its queue`() = assertEquals(
        "2 5",
        main(
            """
            val sup = spawn("sup") { supervise(OneForOne(3, 10.seconds), [ChildSpec("a", { counter(0) }), ChildSpec("b", { counter(0) })]) }
            val a = child(sup, "a")
            val b = child(sup, "b")
            send(b, Inc(5)); send(a, Inc(1)); send(a, Inc(-1)); send(a, Inc(2))
            println(get(a).toString + " " + get(b).toString)
            """,
            counter,
        ),
    )

    @Test
    fun `one for all and rest for one restart the right siblings`() {
        fun program(strategy: String) = main(
            """
            val sup = spawn("sup") { supervise($strategy(3, 10.seconds), ["a", "b", "c"].map { n -> ChildSpec(n, { counter(0) }) }) }
            val refs = ["a", "b", "c"].map { n -> child(sup, n) }
            refs.forEach { r -> { send(r, Inc(1)); get(r) } }
            val b = child(sup, "b")
            watch(refs.reverse.find { _ -> true }.unwrap())
            send(b, Inc(-1))
            receive()
            println(refs.map { r -> get(r) }.toString)
            """,
            "$counter\nfun unwrap(o) = match o { Some(x) -> x; None -> fail(\"none\") }",
        )
        assertEquals("[0, 0, 0]", program("OneForAll"))
        assertEquals("[1, 0, 0]", program("RestForOne"))
    }

    @Test
    fun `too many restarts make the supervisor give up`() = assertEquals(
        "Down(Ref(sup), Failed(SupervisorGaveUp(\"a\", Failed(\"negative\"))))",
        main(
            """
            val sup = spawn("sup") { supervise(OneForOne(2, 10.seconds), [ChildSpec("a", { counter(0) })]) }
            watch(sup)
            val a = child(sup, "a")
            send(a, Inc(-1)); send(a, Inc(-1)); send(a, Inc(-1))
            println(receive().toString)
            """,
            counter,
        ),
    )

    @Test
    fun `decide can stop a child`() = assertEquals(
        "Down(Ref(a), Failed(\"negative\"))",
        main(
            """
            val sup = spawn("sup") { supervise(OneForOne(2, 10.seconds), [ChildSpec("a", { counter(0) }, decide = { _ -> Stop })]) }
            val a = child(sup, "a")
            watch(a); send(a, Inc(-1))
            println(receive().toString)
            """,
            counter.replace("| Stop", "| Quit").replace("Stop -> ()", "Quit -> ()"),
        ),
    )
}

class ExamplesTest : WeftTest() {
    private fun example(name: String) = File("examples/$name.weft").readText()

    @Test
    fun counter() = assertEquals("2", run(example("counter")))

    @Test
    fun state() = assertEquals("counted to 1000\nrecovered from boom", run(example("state")))

    @Test
    fun chat() {
        val lines = run(example("chat")).lines()
        for (l in listOf("[ada] ada: hello", "[ada] *: bob joined", "[ada] bob: hi ada", "[bob] bob: hi ada", "[ada] *: bob left", "[ada] ada: bye"))
            assertContains(lines, l)
    }

    @Test
    fun `test blocks`() {
        for (name in listOf("counter", "state")) {
            val m = Weft.load(name, example(name))
            assertEquals(1, m.tests.size)
            m.tests.forEach(Weft.interpreter(m)::runTest)
        }
    }
}

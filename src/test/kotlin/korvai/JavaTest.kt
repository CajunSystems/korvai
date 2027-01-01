package korvai

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import org.junit.jupiter.api.io.TempDir

/** Calls of Java. */
class JavaTest : KorvaiTest() {
    private val builder = """
        extern type Sb = "java.lang.StringBuilder"
        extern "java.lang.StringBuilder" {
          fun sb(): Sb / {Java} = "new"
          fun append(s: Sb, x: String): Sb / {Java}
          fun appendInt(s: Sb, x: Int): Sb / {Java} = "append"
          fun setLength(s: Sb, n: Int): () / {Java}
          fun done(s: Sb): String / {Java} = "toString"
        }
    """.trimIndent() + "\n"

    /** The errors of a function of [owner], after what [types] declares. */
    private fun error(owner: String, function: String, types: String = ""): String =
        assertFailsWith<CompileErrors> { Korvai.load("test.krv", "$types\nextern \"$owner\" {\n  $function\n}") }.errors.joinToString("\n") { it.msg }

    private fun bound(owner: String, function: String, types: String = ""): String =
        ((Korvai.load("test.krv", "$types\nextern \"$owner\" {\n  $function\n}").decls.last() as FunDecl).java!!.call).run { member + descriptor }

    // ---- Bytes ----

    @Test
    fun `bytes go to Java and back as copies`() {
        val java = """
            extern "java.util.Base64" { fun encoder(): Encoder / {Java} = "getEncoder" }
            extern type Encoder = "java.util.Base64.Encoder"
            extern "java.util.Base64.Encoder" { fun encode(e: Encoder, b: Bytes): String / {Java} = "encodeToString" }
            extern "java.lang.String" { fun bytesOf(s: String): Bytes / {Java} = "getBytes" }
            extern "java.util.Arrays" {
              fun fill(b: Bytes, n: Int): () / {Blocking}
              fun all(xs: List[Bytes]): List[Bytes] / {Blocking} = "asList"
              fun hash(b: Bytes): Int / {Blocking} = "hashCode"
            }
        """.trimIndent()
        assertEquals(
            "aGk= Bytes(68 69) Bytes(68 69) [Bytes(01), Bytes()] true",
            run("$java\nfun main() = { val b = \"hi\".toBytes; fill(b, 0); println(\"${'$'}{encoder().encode(b)} ${'$'}{bytesOf(\"hi\")} ${'$'}{b} ${'$'}{all([[1].toBytes, \"\".toBytes])} ${'$'}{hash(b) == hash(bytesOf(\"hi\"))}\") }"),
        )
        // Other arrays are no Bytes, and a program can still call an array its own type.
        assertContains(error("java.lang.String", "fun chars(s: String): Bytes / {Java} = \"toCharArray\""), "gives char[], which cannot be the Bytes that 'chars' gives")
        assertEquals("getBytes()[B", bound("java.lang.String", "fun b(s: String): Bytes / {Java} = \"getBytes\"", "extern type Bytes = \"byte[]\""))
    }

    // ---- Examples ----

    @Test
    fun `the links example, with files and a server`() {
        val asked = ConcurrentHashMap<String, Int>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val over = CountDownLatch(1)
        val threads = Executors.newCachedThreadPool()
        server.executor = threads
        server.createContext("/") { x ->
            if (x.requestURI.path == "/slow") return@createContext over.await()
            val times = asked.merge(x.requestURI.path, 1, Int::plus)!!
            x.sendResponseHeaders(if (x.requestURI.path == "/gone") 404 else if (x.requestURI.path == "/restarts" && times == 1) 503 else 200, -1)
            x.close()
        }
        server.start()
        val file = File.createTempFile("links", ".txt")
        val example = File("examples/links.krv").readText()
        // The server never answers /slow, so this only ends if the time limit ends the request.
        val source = example.replace("args()", "[\"${file.invariantSeparatorsPath}\"]").replace("10.seconds", "2.seconds")
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            file.writeText("$url/ok\n\n$url/gone\n$url/restarts\n$url/slow\nno link\n")
            val m = Korvai.load("links", example)
            m.tests.forEach(program(m)::runTest)
            val lines = run(source).lines()
            assertEquals(listOf("$url/gone: 404", "$url/slow: it took longer than its timeLimit", "3 of 5 links do not work"), lines.filter { !it.startsWith("no link: ") })
            assertEquals(4, lines.size)
            assertEquals(mapOf("/ok" to 1, "/gone" to 1, "/restarts" to 2), asked.toMap())
        } finally {
            over.countDown()
            server.stop(0)
            threads.shutdown()
            file.delete()
        }
        assertEquals("${file.invariantSeparatorsPath}: it is not there, or its folder is not", assertFailsWith<Failure> { run(source) }.let { (it.error as DataV)[0] })
        assertEquals("usage: korvai run links.krv <file>", assertFailsWith<Failure> { run(example) }.let { (it.error as DataV)[0] })
    }

    // ---- Calls ----

    @Test
    fun `methods, static methods, constructors and static fields`() = assertEquals(
        "a3\n4\n9223372036854775807",
        main(
            "println(sb().append(\"a\").appendInt(3).done())\nprintln(max(3, 4).toString)\nprintln(big().toString)",
            builder + "extern \"java.lang.Math\" { fun max(a: Int, b: Int): Int / {Java} }\nextern \"java.lang.Long\" { fun big(): Int / {Java} = \"MAX_VALUE\" }",
        ),
    )

    @Test
    fun `values of every type go in and out`() = assertEquals(
        "9.5\n0.0\ntrue\nABC\n2s\nNone\nSome(2s)\n[1, 2]\n1-02\n[Some(\"x\")]\n[None, None]\na",
        main(
            """
            println(abs(-9.5).toString)
            println(rint(-0.2).toString)
            println(isEmpty("").toString)
            println(upper("abc"))
            println(twice(1.second, 2).toString)
            val t = tree(emptyMap().put("b", 2.seconds).put("a", 1.second))
            println(t.get("z").toString)
            println(t.get("b").toString)
            println(copyOf([1, 2]).toString)
            println(format("%d-%02d", [1, 2]))
            println(copies(1, Some("x")).toString)
            println(copies(2, None).toString)
            println(t.firstKey())
            """,
            """
            extern type Tree = "java.util.TreeMap"
            extern "java.lang.Math" { fun abs(x: Double): Double / {Java}; fun rint(x: Double): Double / {Java} }
            extern "java.lang.String" {
              fun isEmpty(s: String): Boolean / {Java}
              fun upper(s: String): String / {Java} = "toUpperCase"
              fun format(f: String, xs: List[Int]): String / {Java}
            }
            extern "java.time.Duration" { fun twice(d: Duration, n: Int): Duration / {Java} = "multipliedBy" }
            extern "java.util.TreeMap" {
              fun tree(m: Map[String, Duration]): Tree / {Java} = "new"
              fun get(t: Tree, k: String): Option[Duration] / {Java}
              fun firstKey(t: Tree): String / {Java}
            }
            extern "java.util.List" { fun copyOf(xs: List[Int]): List[Int] / {Java} }
            extern "java.util.Collections" { fun copies(n: Int, x: Option[String]): List[Option[String]] / {Java} = "nCopies" }
            """,
        ),
    )

    @Test
    fun `varargs can be left out`() = assertEquals(
        "a a/b/c",
        main(
            "println(path(\"a\").text() + \" \" + path(\"a\", [\"b\", \"c\"]).text())",
            """
            extern type Path = "java.nio.file.Path"
            extern "java.nio.file.Path" {
              fun path(first: String, more: List[String]): Path / {Java} = "of"
              fun text(p: Path): String / {Java} = "toString"
            }
            """,
        ),
    )

    @Test
    fun `objects are the same only if they are one object, and print their class`() = assertEquals(
        "true false <java.lang.StringBuilder>",
        main("val a = sb()\nprintln((a == a.append(\"x\")).toString + \" \" + (a == sb()).toString + \" \" + a.toString)", builder),
    )

    @Test
    fun `functions of Java are values`() =
        assertEquals("[1, 2, 2]", main("println([1, 3, 5].map(bits).toString)", "extern \"java.lang.Long\" { fun bits(n: Int): Int / {Java} = \"bitCount\" }"))

    @Test
    fun `an exception is a failure if the function says so`() = assertEquals(
        "JavaError([\"java.lang.NumberFormatException\", \"java.lang.IllegalArgumentException\", \"java.lang.RuntimeException\", " +
            "\"java.lang.Exception\", \"java.lang.Throwable\"], \"For input string: \\\"x\\\"\")",
        main("println(recover({ parse(\"x\").toString }) { e -> e.toString })", "extern \"java.lang.Long\" { fun parse(s: String): Int / {Java, Fail[JavaError]} = \"parseLong\" }"),
    )

    @Test
    fun `other exceptions are panics that show where in Java they come from`() {
        val e = assertFailsWith<Panic> { main("sb().setLength(-1)", builder) }
        assertEquals("'setLength' failed, as java.lang.StringBuilder.setLength threw java.lang.StringIndexOutOfBoundsException: String index out of range: -1", e.msg)
        assertContains(Natives.describe(e), "\n  at java.base/java.lang.StringBuilder.setLength(")
        assertEquals(emptyList(), e.trace.filter { "korvai" in it || "java.lang.invoke" in it })
    }

    @Test
    fun `an Error is a panic even in a function that can fail`() = assertContains(
        panic(
            "println(recover({ copies(\"0123456789\", 2147483647) }) { e -> e.toString })",
            "extern \"java.lang.String\" { fun copies(s: String, n: Int): String / {Java, Fail[JavaError]} = \"repeat\" }",
        ),
        "threw java.lang.OutOfMemoryError",
    )

    @Test
    fun `null needs an Option`() {
        val env = "extern \"java.lang.System\" { fun env(n: String): Option[String] / {Java} = \"getenv\"\n fun hard(n: String): String / {Java} = \"getenv\" }"
        assertEquals("None", main("println(env(\"KORVAI_NOT_SET\").toString)", env))
        assertEquals("'hard' got null from java.lang.System.getenv, and does not declare an Option there", panic("println(hard(\"KORVAI_NOT_SET\"))", env))
    }

    @Test
    fun `what the types of Java do not promise is checked at the call`() {
        val lie = "extern \"java.util.List\" { fun lie(xs: List[Int]): List[String] / {Java} = \"copyOf\" }"
        assertEquals("[]", main("println(lie([]).toString)", lie))
        assertEquals("'lie' got an object of java.lang.Long from java.util.List.copyOf, and declares String there", panic("println(lie([1]).toString)", lie))
    }

    @Test
    fun `numbers have to fit`() {
        val bits = "extern \"java.lang.Integer\" { fun bits(n: Int): Int / {Java} = \"bitCount\" }"
        assertEquals("32", main("println(bits(-1).toString)", bits))
        assertEquals("'bits' got 2147483648 for 'n', which is not in the range of Java's int", panic("println(bits(2147483648).toString)", bits))
    }

    /** A number often comes from somebody else, and for whoever calls Java it makes no difference which side finds that it is too large. */
    @Test
    fun `a number that does not fit is a failure for a function that can fail`() {
        val java = """
            extern type Wait = "java.util.concurrent.TimeUnit"
            extern "java.lang.Integer" { fun bits(n: Int): Int / {Java, Fail[JavaError]} = "bitCount" }
            extern "java.lang.Thread" { fun pause(ms: Int, nanos: Int): Unit / {Blocking, Fail[JavaError]} = "sleep" }
            extern "java.time.Duration" { fun days(n: Int): Duration / {Java, Fail[JavaError]} = "ofDays" }
        """.trimIndent().lines().drop(1).joinToString("\n")
        fun message(call: String) = main("println(recover({ try { $call } finally { println(\"end\") } }) { e: JavaError -> \"${'$'}{e.kinds.get(0)} ${'$'}{e.message}\" })", java)
        assertEquals("end\n32", message("bits(-1).toString"))
        assertEquals("end\nSome(\"java.lang.ArithmeticException\") 'bits' got 2147483648 for 'n', which is not in the range of Java's int", message("bits(2147483648).toString"))
        assertEquals("end\nSome(\"java.lang.ArithmeticException\") 'pause' got -2147483649 for 'nanos', which is not in the range of Java's int", message("pause(1, -2147483649).toString"))
        assertEquals("end\nSome(\"java.lang.ArithmeticException\") 'days' got a Duration of PT4800000H from java.time.Duration.ofDays, which is too long", message("days(200000).toString"))
        assertContains(panic("Runtime.deterministic(1).run { recover({ bits(2147483648); () }) { _: JavaError -> () } }", java), "a deterministic run cannot call Java")
    }

    @Test
    fun `nothing in a deterministic run calls Java, but a handler around it can`() {
        val max = "extern \"java.lang.Math\" { fun max(a: Int, b: Int): Int / {Java} }\neffect Max { of(a: Int, b: Int): Int }"
        assertEquals(
            "a deterministic run cannot call Java, as 'max' does; put it behind an effect of your own, and handle that",
            panic("println(Runtime.deterministic(1).run { max(1, 2) }.toString)", max),
        )
        assertEquals("2", main("println(handle Runtime.deterministic(1).run { of(1, 2) } with Max { of(a, b) -> resume(max(a, b)) }.toString)", max))
        assertEquals("[2]", main("println(handle Runtime.deterministic(1).run { par([1]) { n -> of(n, 2) } } with Max { of(a, b) -> { val r = resume(max(a, b)); r } }.toString)", max))
        assertContains(panic("println(Runtime.deterministic(1).run { par([1]) { n -> max(n, 2) } }.toString)", max), "cannot call Java")
    }

    @Test
    fun `an object of Java does not get to another node`() = assertEquals(
        "an object of the Java class java.lang.StringBuilder cannot be sent to another node",
        assertFailsWith<Panic> {
            main(
                "val s = sb()\nprintln(Runtime.deterministic(1).cluster([\"a\", \"b\"]) { me -> {\n  val n = actorName[Sb](\"x\")\n" +
                    "  if me.name == \"a\" { register(n) { r -> s }; receive(); () } else { Clock.sleep(1.second); match lookup(n) { Found(r) -> send(r, s); _ -> () } }\n} }.toString)",
                builder,
            )
        }.msg.substringAfter("crashed: "),
    )

    @Test
    fun `a built program calls Java`(@TempDir dir: File) {
        val jar = File(dir, "app.jar")
        buildJar(Korvai.load("test.krv", builder + "fun main() = println(sb().append(\"built\").done())"), Korvai.prelude, jar, "app")
        val p = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, "-jar", jar.path).redirectErrorStream(true).start()
        assertEquals("built", p.inputStream.readBytes().decodeToString().lines().filter { !it.startsWith("Picked up") }.joinToString("\n").trim())
        assertEquals(0, p.waitFor())
    }

    @Test
    fun `the classes that a call looks up by name are known`() {
        // A map from objects to arrays: the X of the key has no class, and the A of the value has one.
        val call = JavaCall("f\nSTATIC\na.B\nf\n(Ljava/util/Map;)Ljava/util/List;\n\nLXjava.net.URI,\nMXAjava.lang.String,= pA")
        assertEquals(listOf("java.util.Map", "java.util.List", "java.net.URI", "java.lang.String"), call.classes)
        assertEquals(emptyList(), JavaCall("f\nSTATIC\na.B\nf\n(I)V\n\nU\nI n").classes)
    }

    @Test
    fun `where an inherited member comes from is known`() {
        fun holders(owner: String, function: String) =
            (Korvai.load("test.krv", "extern type T = \"$owner\"\nextern \"$owner\" {\n  $function\n}").decls.last() as FunDecl).java!!.call.run { assertEquals(owner, this.owner); holders }
        assertContains(holders("java.util.ArrayList", "fun toString(t: T): String / {Blocking}"), "java.util.AbstractCollection")
        assertContains(holders("java.util.TreeMap", "fun getOrDefault(t: T, k: String, d: Int): Int / {Java}"), "java.util.Map")
        assertContains(holders("java.util.GregorianCalendar", "fun march(): Int / {Blocking} = \"MARCH\""), "java.util.Calendar")
        assertEquals(listOf("java.util.ArrayList"), holders("java.util.ArrayList", "fun list(): T / {Java} = \"new\""))
    }

    @Test
    fun `a member is looked up in all that may have it`() {
        // As in a native executable, which does not find in the first class what an interface gives it. Object has neither.
        fun call(kind: JavaKind, holder: String, member: String, descriptor: String, args: Array<out Any?>) =
            JavaCall("f\n$kind\njava.lang.Object,$holder\n$member\n$descriptor\n\n=").handle().invokeWithArguments(args as Any)
        assertEquals(1, call(JavaKind.METHOD, "java.util.Map", "getOrDefault", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", arrayOf(mapOf("a" to 1), "a", 2)))
        assertEquals(2, call(JavaKind.FIELD, "java.util.Calendar", "MARCH", "I", arrayOf<Any?>()))
        assertEquals(3, call(JavaKind.STATIC, "java.lang.Math", "abs", "(I)I", arrayOf<Any?>(-3)))
        val e = assertFailsWith<NoSuchMethodException> { call(JavaKind.STATIC, "java.lang.Math", "nope", "(I)I", arrayOf<Any?>(-3)) }
        assertContains(e.message!!, "java.lang.Object.nope")
    }

    // ---- Blocking ----

    private val blocking = """
        extern "java.lang.Thread" {
          fun nap(d: Duration): () / {Blocking, Fail[JavaError]} = "sleep"
        }
        extern type Permits = "java.util.concurrent.Semaphore"
        extern "java.util.concurrent.Semaphore" {
          fun permits(n: Int): Permits / {Blocking} = "new"
          fun acquire(p: Permits): () / {Blocking, Fail[JavaError]}
          fun acquireAnyway(p: Permits): () / {Blocking} = "acquireUninterruptibly"
          fun release(p: Permits): () / {Blocking}
        }
        effect Count { up(): Int }
        fun counting[A, e](body: () -> A / {Count | e}): A / e = {
          var n = 0
          handle body() with Count { up() -> { n = n + 1; resume(n) } }
        }
        fun orSay[e](body: () -> () / {Blocking, Fail[JavaError] | e}): () / {Blocking, Console | e} = recover(body) { e -> println("caught ${'$'}{e.message}") }
    """.trimIndent() + "\n"

    @Test
    fun `cancelling interrupts a call, which nothing in the fiber catches`() = assertEquals(
        "None\nNone\n1\n2\nfailed: x\ntrue",
        main(
            """
            val start = Clock.now()
            println(timeout(20.millis) { orSay { nap(1.minute) } }.toString)
            // The same where the call is inside a handler that another fiber can use.
            counting { scope {
              fork { up(); () }
              println(timeout(20.millis) { orSay { nap(1.minute) } }.toString)
            } }
            println(race([{ orSay { nap(1.minute) }; 0 }, { orSay { nap(1.millis) }; 1 }]).toString)
            println(counting { up(); up() }.toString)
            println(recover({ scope { fork { orSay { nap(1.minute) } }; fork { Clock.sleep(10.millis); fail("x") }; "no" } }) { e: String -> "failed: ${'$'}{e}" })
            println((Clock.now() - start < 30.seconds).toString)
            """,
            blocking,
        ),
    )

    @Test
    fun `an actor that is stopped in a call ends`() = assertEquals(
        "stopping\ncleaned up\nstopped",
        main(
            """
            val ready = permits(0)
            scope {
              spawn("a") { try { orSay { release(ready); nap(1.minute) } } finally { println("cleaned up") } }
              orSay { acquire(ready) }
              println("stopping")
            }
            println("stopped")
            """,
            blocking,
        ),
    )

    @Test
    fun `a call that ignores interrupts is waited for, and later ones do not see the interrupt`() = assertEquals(
        "released\nin finally\nNone\ndone",
        main(
            """
            val p = permits(0)
            scope {
              fork { Clock.sleep(100.millis); println("released"); release(p) }
              println(timeout(10.millis) {
                try { acquireAnyway(p); println("not cancelled") } finally { orSay { nap(1.millis); println("in finally") } }
              }.toString)
              orSay { nap(1.millis); println("done") }
            }
            """,
            blocking,
        ),
    )

    @Test
    fun `a fiber in a call serves its handlers`() {
        // Each would wait forever if it did not.
        val others = "fork { println(up().toString); release(p) }; orSay { acquire(p) }"
        assertEquals("1\nend", main("val p = permits(0)\ncounting { scope { $others } }\nprintln(\"end\")", blocking))
        assertEquals("1\nend", main("val p = permits(0)\ncounting { recover({ scope { $others }; fail(1) }) { _ -> () } }\nprintln(\"end\")", blocking))
        val after = "effect Slow { slow(): Int }\nfun slowly[A, e](body: () -> A / {Slow | e}): A / e = handle body() with Slow { slow() -> { val r = resume(5); r } }\n"
        assertEquals("5\nend", main("val p = permits(0)\nslowly { scope { fork { println(slow().toString); release(p) }; orSay { acquire(p) } } }\nprintln(\"end\")", blocking + after))
        // A handler around the one whose body is forked, and a clause that blocks.
        assertEquals(
            "1\n5\nend",
            main(
                "val p = permits(0)\nval q = permits(0)\ncounting { scope { fork { acquireAnyway(q); println(up().toString); release(p) }\n" +
                    "println((handle slow() with Slow { slow() -> { release(q); acquireAnyway(p); val r = resume(5); r } }).toString) } }\nprintln(\"end\")",
                blocking + after,
            ),
        )
    }

    @Test
    fun `only where no other fiber can need a handler does a call block the worker`() = assertEquals(
        // Those that pause at every operation do so there too.
        (!java.lang.Boolean.getBoolean("korvai.rt.pauses")).let { "alone $it\nwith an actor $it\nin recover $it\nin a handler false\nend" },
        main(
            """
            println("alone ${'$'}{counting { stays(200) }}")
            scope {
              val a = spawn("a") { receive[()]() }
              println("with an actor ${'$'}{stays(200)}")
              println("in recover ${'$'}{recover({ if stays(200) { true } else { fail("no") } }) { _ -> false }}")
              counting { scope {
                spawn("b") { receive[()](); up(); () }
                println("in a handler ${'$'}{stays(200)}")
              } }
            }
            println("end")
            """,
            blocking + """
            extern type Thread = "java.lang.Thread"
            extern "java.lang.Thread" { fun thread(): Thread / {Blocking} = "currentThread"; fun getName(t: Thread): String / {Blocking} }
            fun stays(n: Int): Boolean / {Blocking} = n > 0 && (getName(thread()) != "korvai-call" || stays(n - 1))
            """.trimIndent() + "\n",
        ),
    )

    @Test
    fun `an actor's handlers and those of a function that resumes elsewhere are served too`() = assertEquals(
        "1\n2\nend",
        main(
            """
            val p = permits(0)
            counting { scope {
              spawn("a") { println(up().toString); release(p) }
              orSay { acquire(p) }
              // This handler's body has a thread of its own, as a function resumes it.
              handle { println(up().toString); go() } with Go { go() -> later { resume(()) } }
            } }
            println("end")
            """,
            blocking + "effect Go { go(): () }\nfun later[A, e](f: () -> A / e): A / e = f()\n",
        ),
    )

    @Test
    fun `what a call on another thread throws arrives as usual`() {
        val shared = { body: String -> "counting { scope { fork { up(); () }; $body } }" }
        val parse = "extern \"java.lang.Long\" { fun parse(s: String): Int / {Java, Fail[JavaError]} = \"parseLong\"\n fun parseOrPanic(s: String): Int / {Java} = \"parseLong\" }\n"
        assertEquals("For input string: \"x\"", main(shared("println(recover({ parse(\"x\").toString }) { e -> e.message })"), blocking + parse))
        val e = assertFailsWith<Panic> { main(shared("println(parseOrPanic(\"x\").toString)"), blocking + parse) }
        assertContains(e.msg, "'parseOrPanic' failed, as java.lang.Long.parseLong threw java.lang.NumberFormatException")
        assertContains(e.trace.first(), "NumberFormatException.forInputString")
        assertContains(e.trace.last(), "java.lang.Long.parseLong")
    }

    @Test
    fun `short calls and long ones inside a shared handler`() = assertEquals(
        "500\n500\n3\nend",
        main(
            """
            val n = counter(0)
            val p = permits(0)
            counting { scope {
              fork { up(); () }
              repeat(500, { add(n); () })
              println(value(n).toString)
              repeat(500, { release(p) })
              println(free(p).toString)
              println(max(2, 3).toString)
            } }
            println("end")
            """,
            blocking + """
            extern type Counter = "java.util.concurrent.atomic.AtomicLong"
            extern "java.util.concurrent.atomic.AtomicLong" {
              fun counter(n: Int): Counter / {Java} = "new"
              fun add(c: Counter): Int / {Java} = "incrementAndGet"
              fun value(c: Counter): Int / {Java} = "get"
            }
            extern "java.util.concurrent.Semaphore" { fun free(p: Permits): Int / {Blocking} = "availablePermits" }
            extern "java.lang.Math" { fun max(a: Int, b: Int): Int / {Java} }
            fun repeat[e](n: Int, f: () -> () / e): () / e = if n == 0 { () } else { f(); repeat(n - 1, f) }
            """.trimIndent() + "\n",
        ),
    )

    @Test
    fun `a fiber that calls Java over and over serves its handlers in between`() {
        // Another fiber needs the handler before it can end the loop.
        val types = blocking + """
            extern type Flag = "java.util.concurrent.atomic.AtomicBoolean"
            extern "java.util.concurrent.atomic.AtomicBoolean" {
              fun flag(on: Boolean): Flag / {Java} = "new"
              fun isOn(f: Flag): Boolean / {Java} = "get"
              fun turn(f: Flag, on: Boolean): () / {Java} = "set"
            }
            extern "java.util.concurrent.Semaphore" { fun free(p: Permits): Int / {Blocking} = "availablePermits" }
            fun spin[e](done: () -> Boolean / e): () / e = if done() { () } else { spin(done) }
        """.trimIndent() + "\n"
        assertEquals("1\nend", main("val f = flag(false)\ncounting { scope { fork { println(up().toString); turn(f, true) }; spin { isOn(f) } } }\nprintln(\"end\")", types))
        assertEquals("1\nend", main("val p = permits(0)\ncounting { scope { fork { println(up().toString); release(p) }; spin { free(p) == 1 } } }\nprintln(\"end\")", types))
    }

    // ---- Java or Blocking ----

    @Test
    fun `only what is known not to block can have the effect Java`() {
        val sleep = "fun sleep(d: Duration): () / {%s, Fail[JavaError]}"
        assertEquals("java.lang.Thread.sleep may block, so 'sleep' needs Blocking in its row and not Java", error("java.lang.Thread", sleep.format("Java")))
        assertEquals("sleep(Ljava/time/Duration;)V", bound("java.lang.Thread", sleep.format("Blocking")))
        // All that blocks in the classes that do not otherwise.
        for ((owner, function) in listOf(
            "java.lang.StringBuilder" to "fun wait(t: T): () / {Java, Fail[JavaError]}",
            "java.lang.System" to "fun gc(): () / {Java}",
            "java.util.Arrays" to "fun parallelSort(xs: List[String]): () / {Java}",
            "java.math.BigInteger" to "fun parallelMultiply(a: T, b: T): T / {Java}",
            "java.io.File" to "fun separator(): String / {Java}",
            "java.util.UUID" to "fun randomUUID(): T / {Java}",
            "java.nio.file.Path" to "fun toRealPath(t: T, o: List[O]): T / {Java, Fail[JavaError]}",
            "java.util.ArrayList" to "fun toString(t: T): String / {Java}",
            "java.net.URL" to "fun hashCode(t: T): Int / {Java}",
        )) assertContains(error(owner, function, "extern type T = \"$owner\"\nextern type O = \"java.nio.file.LinkOption\""), "may block")
        assertEquals("'max' has both Java and Blocking in its row", error("java.lang.Math", "fun max(a: Int, b: Int): Int / {Java, Blocking}"))
        assertEquals("max(JJ)J", bound("java.lang.Math", "fun max(a: Int, b: Int): Int / {Blocking}"))
    }

    @Test
    fun `the classes that do not block are there`() {
        for (c in QuickJava.classes) Class.forName(c, false, ClassLoader.getPlatformClassLoader())
    }

    @Test
    fun `an object of an unknown class may block, also inside others`() {
        fun quick(kind: JavaKind, vararg args: Any?) = QuickJava.isQuickOn(kind, arrayOf(*args))
        fun java(v: Any) = JavaV(v, "")
        val odd = java(object : java.util.Random() {})
        assertTrue(quick(JavaKind.METHOD, java(java.util.Random()), 1L))
        assertFalse(quick(JavaKind.METHOD, odd, 1L))
        assertFalse(quick(JavaKind.METHOD, java(java.security.SecureRandom())))
        assertTrue(quick(JavaKind.STATIC, java(StringBuilder()), "x", java(java.time.Instant.EPOCH), java(ByteArray(1)), java(java.nio.file.Path.of("a")), java(Charsets.UTF_8)))
        // Its hashCode asks the network.
        val url = java(java.net.URI("http://localhost").toURL())
        assertTrue(quick(JavaKind.METHOD, java(HashSet<Any>()), 1L))
        assertFalse(quick(JavaKind.METHOD, java(HashSet<Any>()), url))
        assertFalse(quick(JavaKind.METHOD, java(HashSet<Any>()), java(arrayListOf(url.value))))
        assertFalse(quick(JavaKind.STATIC, persistentListOf(1L, url)))
        assertFalse(quick(JavaKind.STATIC, persistentMapOf("a" to url)))
    }

    @Test
    fun `a program can be without calls that block`() {
        val nap = "extern \"java.lang.Thread\" { fun nap(d: Duration): () / {Blocking, Fail[JavaError]} = \"sleep\" }\nextern \"java.lang.Math\" { fun max(a: Int, b: Int): Int / {Java} }\n"
        val main = "fun main() = { println(max(1, 2).toString); recover({ nap(1.millis) }) { e -> () } }"
        assertContains(
            assertFailsWith<CompileErrors> { Korvai.load("test.krv", nap + main, setOf("Blocking")) }.errors.single().msg, "Blocking",
        )
        Korvai.load("test.krv", nap + "fun main() = println(max(1, 2).toString)", setOf("Blocking"))
        assertContains(errors(nap + "fun main() = handle recover({ nap(1.millis) }) { e -> () } with Blocking { }").single(), "Blocking cannot be handled")
        assertEquals("a deterministic run cannot call Java, as 'nap' does; put it behind an effect of your own, and handle that", panic("Runtime.deterministic(1).run { recover({ nap(1.millis) }) { e -> () } }", nap))
    }

    @Test
    fun `the example in the documentation works`() {
        val example = File("docs/java.md").readText().substringAfter("```korvai\n").substringBefore("```").removePrefix("// http.krv\n")
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { x -> x.sendResponseHeaders(200, 2); x.responseBody.use { it.write("hi".toByteArray()) } }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/"
            assertEquals(
                "200 hi\njava.lang.IllegalArgumentException",
                main("withHttp({ [\"$url\", \"no url\"].forEach { u -> match get(u) { Got(p) -> println(p.status.toString + \" \" + p.text); Broken(e) -> println(e.kinds.get(0).toString.substringOf()) } } })".replace("e.kinds.get(0).toString.substringOf()", "e.kinds.fold(\"\") { a, k -> if a == \"\" { k } else { a } }"), example),
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `others go on while calls block`() {
        // More of them than there are threads for fibers.
        val n = 4 * Runtime.getRuntime().availableProcessors()
        assertEquals(
            "went on\nend",
            main(
                """
                val p = permits(0)
                scope {
                  [${(1..n).joinToString()}].forEach { _ -> { fork { orSay { acquire(p) } }; () } }
                  ticks(20)
                  println("went on")
                  [${(1..n).joinToString()}].forEach { _ -> release(p) }
                }
                println("end")
                """,
                blocking + "fun ticks(n: Int): () / {Clock} = if n > 0 { Clock.sleep(1.millis); ticks(n - 1) }",
            ),
        )
    }

    // ---- Which method ----

    @Test
    fun `the widest method that fits is the one`() {
        assertEquals("max(JJ)J", bound("java.lang.Math", "fun max(a: Int, b: Int): Int / {Java}"))
        assertEquals("max(DD)D", bound("java.lang.Math", "fun max(a: Double, b: Double): Double / {Java}"))
        assertEquals("valueOf(J)Ljava/lang/String;", bound("java.lang.String", "fun valueOf(a: Int): String / {Java}"))
        assertEquals("append(Ljava/lang/String;)Ljava/lang/StringBuilder;", bound("java.lang.StringBuilder", "fun append(s: Sb, x: String): Sb / {Java}", "extern type Sb = \"java.lang.StringBuilder\""))
        assertEquals("join(Ljava/lang/CharSequence;Ljava/lang/Iterable;)Ljava/lang/String;", bound("java.lang.String", "fun join(s: String, xs: List[String]): String / {Java}"))
        assertEquals("of([Ljava/lang/Object;)Ljava/util/List;", bound("java.util.List", "fun of(xs: List[String]): List[String] / {Java}"))
    }

    @Test
    fun `inherited methods and nested classes are found`() {
        assertEquals("hashCode()I", bound("java.nio.file.Path", "fun hashCode(p: P): Int / {Java}", "extern type P = \"java.nio.file.Path\""))
        // The class that has this one is not public.
        assertEquals("length()I", bound("java.lang.StringBuilder", "fun length(p: P): Int / {Java}", "extern type P = \"java.lang.StringBuilder\""))
        assertEquals("getKey()Ljava/lang/Object;", bound("java.util.Map.Entry", "fun getKey(p: P): Int / {Blocking}", "extern type P = \"java.util.Map.Entry\""))
    }

    @Test
    fun `an object can be given where Java wants one of a class that it extends`() = assertEquals(
        "exists(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z",
        bound("java.nio.file.Files", "fun exists(p: P, o: List[O]): Boolean / {Blocking}", "extern type P = \"java.nio.file.Path\"\nextern type O = \"java.nio.file.LinkOption\""),
    )

    // ---- Errors ----

    @Test
    fun `classes have to be there and public`() {
        fun type(name: String) = errors("extern type T = \"$name\"")
        assertEquals(listOf("1:17 the JDK has no class java.net.Url"), type("java.net.Url"))
        assertEquals(listOf("1:17 the class java.lang.AbstractStringBuilder is not public"), type("java.lang.AbstractStringBuilder"))
        assertEquals(listOf("1:17 the class jdk.internal.vm.Continuation is not public"), type("jdk.internal.vm.Continuation"))
        assertEquals(listOf("1:17 the JDK has no class korvai.Natives"), type("korvai.Natives"))
        assertEquals(listOf("1:17 the JDK has no class "), type(""))
        assertEquals("the JDK has no class java.net.Url", error("java.net.Url", "fun f(): Int / {Java}"))
        // A list that may stand for varargs is not missed as well.
        val calls = "extern \"java.nio.file.Pathh\" { fun of(s: String, more: List[String]): String / {Java} }\nfun f(): String / {Java} = of(\"a\")"
        assertEquals(listOf("1:32 the JDK has no class java.nio.file.Pathh"), errors(calls))
        assertEquals(listOf("1:17 the JDK has no class java.net.Url"), errors("extern type T = \"java.net.Url\"\n${calls.replace("Pathh", "Path")}"))
    }

    @Test
    fun `methods have to be there and fit`() {
        assertEquals("java.lang.Math has no public method 'maxx'", error("java.lang.Math", "fun maxx(a: Int): Int / {Java}"))
        assertEquals("java.lang.Math has no public method 'PIE', and no static field of that name", error("java.lang.Math", "fun pie(): Double / {Java} = \"PIE\""))
        assertEquals("no method 'max' of java.lang.Math takes (Int)", error("java.lang.Math", "fun max(a: Int): Int / {Java}"))
        assertEquals("no method 'max' of java.lang.Math takes (Int, Double)", error("java.lang.Math", "fun max(a: Int, b: Double): Int / {Java}"))
        assertEquals("java.lang.Math has no public constructor", error("java.lang.Math", "fun new(): Int / {Java}"))
        assertEquals("java.io.InputStream is abstract, so it has no objects of its own", error("java.io.InputStream", "fun new(): S / {Java}", "extern type S = \"java.io.InputStream\""))
        assertEquals("java.lang.Math.max gives long, which cannot be the String that 'max' gives", error("java.lang.Math", "fun max(a: Int, b: Int): String / {Java}"))
        assertEquals("java.lang.System.gc gives nothing, which cannot be the Int that 'gc' gives", error("java.lang.System", "fun gc(): Int / {Blocking}"))
        assertEquals(
            "'text' could be two methods of java.lang.Integer: static String toString(int) and String toString()",
            error("java.lang.Integer", "fun text(n: Int): String / {Java} = \"toString\""),
        )
    }

    @Test
    fun `functions and data cannot be given to Java`() {
        assertEquals("'f' has the type () -> Unit, which cannot be given to Java", error("java.lang.Thread", "fun startVirtualThread(f: () -> ()): T / {Java}", "extern type T = \"java.lang.Thread\""))
        assertEquals("'p' has the type P, which cannot be given to Java", error("java.lang.String", "fun valueOf(p: P): String / {Java}", "record P(x: Int)"))
    }

    @Test
    fun `the row says that it calls Java and can fail`() {
        assertEquals("'max' calls Java, which its row does not say", error("java.lang.Math", "fun max(a: Int, b: Int): Int"))
        assertEquals("a function of Java cannot perform Console", error("java.lang.Math", "fun max(a: Int, b: Int): Int / {Java, Console}"))
        assertEquals("a function of Java fails with a JavaError and nothing else", error("java.lang.Math", "fun max(a: Int, b: Int): Int / {Java, Fail[String]}"))
        assertEquals(
            "java.lang.Thread.sleep can throw java.lang.InterruptedException, which 'sleep' does not say",
            error("java.lang.Thread", "fun sleep(d: Duration): () / {Java}"),
        )
    }

    @Test
    fun `the effect Java stays in the rows`() {
        val max = "extern \"java.lang.Math\" { fun max(a: Int, b: Int): Int / {Java} }\n"
        assertContains(errors(max + "fun f(a: Int): Int / {} = 1 + max(a, 2)").single(), "Java")
        assertContains(errors(max + "val m: Int = max(1, 2)").single(), "Java")
        assertContains(errors(max + "fun main() = handle println(max(1, 2).toString) with Java { }").single(), "Java cannot be handled")
        assertContains(
            assertFailsWith<CompileErrors> { Korvai.load("test.krv", max + "fun main() = println(max(1, 2).toString)", setOf("Java")) }.errors.single().msg, "Java",
        )
        assertEquals(
            listOf("'main' performs Java:\n  test.krv:2:22: 'main' calls max, which is java.lang.Math.max"),
            Korvai.why("test.krv", max + "fun main() = println(max(1, 2).toString)", "Java"),
        )
    }

    @Test
    fun `what cannot be declared`() {
        assertContains(errors("extern type T").single(), "only the prelude can declare extern names")
        assertContains(errors("extern type T[A] = \"java.util.List\"").single(), "cannot have type parameters")
        assertContains(errors("pub extern \"java.util.List\" { }").single(), "a class has no 'pub'")
        assertContains(errors("extern \"java.util.List\" { fun f(x): Int / {Java} }").single(), "'x' needs a type")
        assertContains(errors("extern \"java.util.List\" { val x: Int }").single(), "expected 'fun'")
    }
}

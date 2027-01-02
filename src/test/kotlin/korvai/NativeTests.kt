package korvai

import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.opentest4j.TestAbortedException
import korvai.rt.CodecTest
import korvai.rt.HttpReaderTest
import korvai.rt.NodeTest
import korvai.rt.RuntimeActorTest
import korvai.rt.RuntimeFiberTest
import korvai.rt.RuntimeRaceTest
import korvai.rt.RuntimeSchedulerTest
import korvai.rt.RuntimeSimTest
import korvai.rt.RuntimeStressTest
import kotlin.system.exitProcess
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** What `./gradlew nativeKorvai` made. */
const val NATIVE_KORVAI = "build/native/korvai"

/**
 * Tests that load bytecode, which no executable can. [NativeBuild] compares the engines in its own way, and a jar is the
 * same whether a JVM or an executable made it.
 */
private val NEED_A_JVM = setOf(
    "both engines run the same schedules", "random programs do the same on both engines", "a schedule is the same run on both engines", "all that the classes in a jar refer to is there",
    "data of a compiled program survives the trip, and a field of the wrong type is noticed",
)

/** The test classes that [main] runs, as an executable cannot look for them. [NativeListTest] notices one that is not here. */
private val NATIVE = listOf(
    SyntaxTest::class, HandlerTest::class, CompilerTest::class, SharedHandlerTest::class, FiberTest::class, RaceTest::class,
    ActorTest::class, CheckerTest::class, SimulationTest::class, LifetimeTest::class, JdkTest::class, GenTest::class,
    CodecTest::class, NodeTest::class, ClusterTest::class, StormTest::class, ShutdownTest::class, MetricsTest::class, ModuleTest::class, ExamplesTest::class, MailboxTest::class, LiveClusterTest::class,
    ClusterProcessTest::class, FormatTest::class, ShrinkTest::class, DataTest::class, FilesTest::class, PowerCutTest::class, ShowTest::class, EnvTest::class, ExitTest::class, OptionTest::class, HabitsTest::class, AgentsTest::class, TomlTest::class, ProjectTest::class, GitTest::class, MavenTest::class, NewProjectTest::class, ParTest::class, TupleParamsTest::class, HttpTest::class, HttpServerTest::class, HttpTogetherTest::class, HttpResilienceTest::class, HttpReaderTest::class, JsonTest::class, GenericJsonTest::class, JsonConstructorsTest::class, ToRecordTest::class, RuleTest::class, FormTest::class, ErrorTest::class, InvalidTest::class, ErrorSetsTest::class, PassingErrorsTest::class, OwnHandlersTest::class, DateTest::class, PauseTest::class, EndingHandlersTest::class, CancellationTest::class, WithTest::class, ContinuationsTest::class,
    RuntimeFiberTest::class, RuntimeRaceTest::class, RuntimeActorTest::class, RuntimeSchedulerTest::class, RuntimeSimTest::class,
    RuntimeStressTest::class, RandomHandlersTest::class, SharedTurnsTest::class, MutationTest::class, InferredRowTest::class, NativeBuild::class,
)

/** Test classes that no executable can run, each with the reason. For single tests there is [NEED_A_JVM]. */
private val NOT_NATIVE = mapOf(
    NativeListTest::class to "looks for class files, which an executable does not have",
    JavaTest::class to "runs programs that call Java, whose classes an executable cannot load; NativeBuild checks and builds some",
    LibrariesTest::class to "the same",
    JavaApiTest::class to "compiles programs of Java; NativeBuild makes a library too",
    JdkSymbolsTest::class to "compares with the classes of the JVM that it runs on",
)

/** How many seconds a test can take. Building an executable takes longest, 150 on a slow machine, so no test builds two. */
private const val LIMIT = 300L

/** Builds an executable of a program, with an executable compiler. Needs GraalVM, so only [main] runs it. */
class NativeBuild {
    private fun execute(vararg command: String, input: String = ""): String {
        val p = ProcessBuilder(*command).redirectErrorStream(true).start()
        p.outputStream.use { it.write(input.toByteArray()) }
        // Java says so if it takes options from the environment.
        return p.inputStream.readBytes().decodeToString().lines().filter { !it.startsWith("Picked up") }.joinToString("\n").trimEnd() + " " + p.waitFor()
    }

    @Test
    fun `a program is an executable of its own`(dir: File) {
        val source = File(dir, "app.krv")
        source.writeText(
            """
            import util.lib.{Gen, twice}
            fun gen(n: Int): Unit / {Gen} = if n > 0 { yield(n); gen(n - 1) }
            fun deep(n: Int): Int = if n < 0 { deep(n) + 1 } else { 1 + deep(n + 1) }
            type M = Go(r: Ref[Int]) | Boom
            fun w(n: Int): Unit / {Actor[M], Actors, Clock, Random, Fail[String]} = match receive() {
              Go(r) -> { Clock.sleep(Random.nextInt(50).millis); send(r, n); w(n + 1) }
              Boom -> fail("boom")
            }
            fun scenario() = {
              val c = spawn("w") { w(0) }
              val xs = par([1, 2, 3, 4]) { i -> {
                if i == 3 { send(c, Boom) }
                (i, recover({ ask(c, { r -> Go(r) }, 90.millis) }) { _ -> -1 }, Clock.now())
              } }
              (xs, Random.nextInt(1000))
            }
            fun schedules(): String = [1, 2, 3, 4, 5].map({ n -> Runtime.deterministic(n).run { scenario() } }).toString
            fun main() = {
              println("h${"\u00e9"} " + readLine().toString + " " + twice(21).toString)
              println(handle { gen(10000); 0 } with Gen { yield(n) -> { val r = resume(()); r + n } }.toString)
              println(handle { gen(100); 0 } with Gen { yield(n) -> { val k = ({ resume(()) }); k() + n } }.toString)
              println(par([1, 2, 3]) { n -> Clock.sleep(1.millis); n * 2 }.toString)
              println(schedules())
              println(Runtime.deterministic(1).cluster(["a", "b"]) { me -> nodes().size }.toString)
              println(recover({ fail("caught") }) { e: String -> e })
              println(recover({ httpGet("http://localhost:1/").text }) { e -> e.message })
              deep(0)
            }
            """.trimIndent(),
        )
        File(dir, "util").mkdir()
        File(dir, "util/lib.krv").writeText("pub effect Gen { yield(n: Int): Unit }\npub val two: Int = 2\npub fun twice(n: Int): Int = n * two")
        val app = File(dir, "app").path
        val built = execute(NATIVE_KORVAI, "build", "--native", "-o", app, source.path)
        assertEquals("built $app 0", built.lines().last(), built)
        val out = execute(app, input = "\u20ac\n")
        val (schedules, others) = out.lines().filter { it != "actor 'w' crashed: uncaught failure: \"boom\"" }.partition { it.startsWith("[([") }
        assertEquals(1, schedules.size, out)
        assertEquals("h\u00e9 Some(\"\u20ac\") 42\n50005000\n5050\n[2, 4, 6]\n[Some(2), Some(2)]\ncaught\nhttp://localhost:1/: no connection\nkorvai: stack overflow 1", others.joinToString("\n").replace(Regex(" \\(at .*\\)"), ""))
        // The two engines agree here as well, schedules included.
        assertEquals(out.substringBefore("korvai:"), execute(NATIVE_KORVAI, "run", source.path, input = "\u20ac\n").substringBefore("korvai:"))
        assertEquals("korvai: this program takes no arguments, but got --nonsense 1", execute(app, "--nonsense"))
    }

    @Test
    fun `an executable gets its arguments, and ends with a code`(dir: File) {
        val source = File(dir, "asks.krv")
        source.writeText(
            """
            fun main() = match args() {
              ["end"] -> exit("no such file", 3)
              all -> println("${'$'}{all} ${'$'}{env("KORVAI_NOT_SET")} ${'$'}{env("PATH") == None}")
            }
            """.trimIndent(),
        )
        val asks = File(dir, "asks").path
        assertEquals(" 0", execute(NATIVE_KORVAI, "build", "--native", "-o", asks, source.path).takeLast(2))
        for (command in listOf(listOf(asks), listOf(NATIVE_KORVAI, "run", source.path))) {
            assertEquals("[\"a b\", \"--node\", \"\u00e9\"] None false 0", execute(*command.toTypedArray(), "a b", "--node", "\u00e9"))
            assertEquals("no such file 3", execute(*command.toTypedArray(), "end"))
        }
        assertEquals("[\"--node\", \"x\"] None false 0", execute(asks, "--", "--node", "x"))
        assertEquals("korvai: --node needs a value 1", execute(asks, "--node"))
    }

    private val java = listOf("JAVA_HOME", "GRAALVM_HOME").firstNotNullOf(System::getenv) + "/bin/java"

    @Test
    fun `a program that calls Java is checked, tested and built, but not run`(dir: File) {
        val source = File(dir, "app.krv")
        source.writeText(
            """
            extern type URI = "java.net.URI"
            extern "java.net.URI" {
              fun uri(s: String): URI / {Java, Fail[JavaError]} = "new"
              fun host(u: URI): Option[String] / {Java} = "getHost"
            }
            extern "java.lang.String" { fun join(by: String, parts: List[String]): String / {Java} }
            extern "java.lang.StringBuilder" {
              fun builder(s: String): Builder / {Java} = "new"
              fun reverse(b: Builder): Builder / {Java}
              fun text(b: Builder): String / {Java} = "toString"
            }
            extern type Builder = "java.lang.StringBuilder"
            fun main() = {
              println(recover({ host(uri("http://korvai.example/x")).toString }) { e -> e.message })
              println(recover({ host(uri("a b")).toString }) { e -> e.kinds.first().toString })
              println(join("+", ["a", "b"]) + " " + builder("abc").reverse().text())
            }
            test "without Java" { assert(1 + 1 == 2) }
            test "with Java" { assert(join("+", ["a", "b"]) == "a+b") }
            """.trimIndent(),
        )
        val unable = "'join' calls Java, and a native korvai cannot load classes"
        val tested = execute(NATIVE_KORVAI, "test", source.path)
        assertEquals(true, "ok    without Java\nFAIL  with Java" in tested && unable in tested && tested.endsWith("1 passed, 1 failed 1"), tested)
        val run = execute(NATIVE_KORVAI, "run", source.path)
        assertEquals("korvai: 'uri' calls Java, and a native korvai cannot load classes; build the program with korvai build, or run it with a korvai that runs on a JVM 1", run)
        val app = File(dir, "app.jar").path
        assertEquals("built $app 0", execute(NATIVE_KORVAI, "build", "-o", app, source.path))
        assertEquals("Some(\"korvai.example\")\nSome(\"java.net.URISyntaxException\")\na+b cba 0", execute(java, "-jar", app))

        source.writeText("extern type U = \"java.net.Uri\"\nextern type V = \"java.net.URI\"\nfun main() = ()")
        val wrong = execute(NATIVE_KORVAI, "check", source.path)
        assertEquals(true, "the JDK has no class java.net.Uri" in wrong && "java.net.URI" !in wrong.lines().first() && wrong.endsWith(" 1"), wrong)
    }

    @Test
    fun `a library for Java is built`(dir: File) {
        val source = File(dir, "shop.krv").also { it.writeText("pub fun total(ns: List[Int]): Int = ns.fold(0, { a, b -> a + b })") }
        val jar = File(dir, "shop.jar").path
        assertEquals("built $jar\n  com.acme.Shop: total 0", execute(NATIVE_KORVAI, "build", "--library", "--package", "com.acme", "-o", jar, source.path))
        val main = File(dir, "Main.java").also { it.writeText("void main() { System.out.println(com.acme.Shop.total(java.util.List.of(1L, 2L))); }") }
        assertEquals("3 0", execute(java, "-cp", jar, main.path))
    }

    @Test
    fun `without a JDK there is one error, for all that calls Java`(dir: File) {
        val source = File(dir, "app.krv")
        source.writeText(
            """
            extern "java.lang.Math" { fun max(a: Int, b: Int): Int / {Java} }
            extern "java.nio.file.Path" { fun of(s: String, more: List[String]): String / {Java} }
            fun f(): String / {Java} = of("a")
            """.trimIndent(),
        )
        // Without anything in the environment.
        val out = execute("/usr/bin/env", "-i", NATIVE_KORVAI, "check", source.path)
        assertEquals(listOf("${source.path}:1:27: error: a native korvai looks up the classes of Java in a JDK 25 or later, and there is none"), out.lines().filter { " error: " in it }, out)
    }

    @Test
    fun `a program with a library is checked and built`(dir: File) {
        val h2 = System.getProperty("korvai.h2")
        val stock = "examples/stock.krv"
        assertEquals(" 0", execute(NATIVE_KORVAI, "check", "--class-path", h2, stock))
        assertEquals("ok    says when there is none left\n1 passed, 0 failed 0", execute(NATIVE_KORVAI, "test", stock))
        assertEquals(true, "connect" in execute(NATIVE_KORVAI, "why", "--class-path", h2, "Blocking", stock))
        val app = File(dir, "app").path
        val jar = File(dir, "app.jar").path
        assertEquals("built $jar and ${dir.path}/app-libs, which it needs next to it 0", execute(NATIVE_KORVAI, "build", "--class-path", h2, "-o", jar, stock))
        val built = execute(NATIVE_KORVAI, "build", "--class-path", h2, "--native", "-o", app, stock)
        assertEquals("built $app 0", built.lines().last(), built)
        for (command in listOf(listOf(java, "-jar", jar), listOf(app))) {
            val out = execute(*command.toTypedArray())
            assertEquals(listOf(2, 1), listOf(" gets tea", ", no tea left").map { end -> out.removeSuffix(" 0").lines().count { it.endsWith(end) } }, out)
        }
    }
}

/** Without this, a test class that nobody added to [NATIVE] would never run in an executable, and nothing would say so. */
class NativeListTest {
    @Test
    fun `every test class runs natively or has a reason not to`() {
        val root = File(NativeListTest::class.java.protectionDomain.codeSource.location.toURI())
        val forgotten = root.walk().filter { it.extension == "class" }
            .map { Class.forName(it.relativeTo(root).path.removeSuffix(".class").replace(File.separatorChar, '.'), false, javaClass.classLoader) }
            .filter { c -> !Modifier.isAbstract(c.modifiers) && c.methods.any { it.isAnnotationPresent(Test::class.java) } }
            .filter { it.kotlin !in NATIVE && it.kotlin !in NOT_NATIVE }
        assertEquals("", forgotten.map { it.simpleName }.sorted().joinToString(), "add these to NATIVE, or to NOT_NATIVE with the reason")
    }

    @Test
    fun `nothing needs what only JUnit gives`() {
        val given = NATIVE.flatMap { c -> c.java.declaredFields.filter { it.isAnnotationPresent(TempDir::class.java) } }
        assertEquals("", given.joinToString { "${it.declaringClass.simpleName}.${it.name}" }, "main gives a folder only to a parameter, so make one and delete it in an @AfterTest")
    }
}

/**
 * Runs the tests inside of a native executable, where there is no JUnit: `./gradlew nativeTest`. An argument picks the
 * classes that have it in their names, or the tests if it has a space.
 */
fun main(args: Array<String>) {
    val (tests, names) = args.partition { ' ' in it }
    val classes = NATIVE.map { it.java }.filter { c -> names.isEmpty() || names.any { it in c.simpleName } }
    var passed = 0
    var failed = 0
    var skipped = 0
    for (c in classes) {
        val methods = c.methods.sortedBy { it.name }
        check(methods.any { it.isAnnotationPresent(Test::class.java) }) { "the executable has no tests of ${c.name}: is its package in -H:Preserve in build.gradle.kts?" }
        for (m in methods.filter { it.isAnnotationPresent(Test::class.java) && it.name !in NEED_A_JVM && (tests.isEmpty() || tests.any { t -> t in it.name }) }) {
            val test = c.getConstructor().newInstance()
            val dir = Files.createTempDirectory("korvai-test").toFile()
            val run = FutureTask { m.invoke(test, *m.parameterTypes.map { dir }.toTypedArray()) }
            val thread = Thread.ofPlatform().daemon().start(run)
            try {
                run.get(LIMIT, TimeUnit.SECONDS)
                passed++
            } catch (e: TimeoutException) {
                failed++
                println("FAIL  ${c.simpleName}: ${m.name}\nnot done after $LIMIT seconds, at\n${thread.stackTrace.take(12).joinToString("\n")}")
            } catch (e: ExecutionException) {
                val why = (e.cause as? InvocationTargetException)?.targetException ?: e.cause!!
                if (why is TestAbortedException) {
                    skipped++
                    println("skipped  ${c.simpleName}: ${m.name}: ${why.message}")
                } else {
                    failed++
                    println("FAIL  ${c.simpleName}: ${m.name}\n${why.stackTraceToString().lines().take(30).joinToString("\n").take(3000)}")
                }
            } finally {
                methods.filter { it.isAnnotationPresent(AfterTest::class.java) }.forEach { it.invoke(test) }
                dir.deleteRecursively()
            }
        }
    }
    println("$passed passed, $failed failed, $skipped skipped")
    exitProcess(if (failed == 0) 0 else 1)
}

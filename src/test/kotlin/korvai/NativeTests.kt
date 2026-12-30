package korvai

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
    "both engines run the same schedules", "a schedule is the same run on both engines", "all that the classes in a jar refer to is there",
    "data of a compiled program survives the trip, and a field of the wrong type is noticed",
)

/** The test classes that [main] runs, as an executable cannot look for them. [NativeListTest] notices one that is not here. */
private val NATIVE = listOf(
    SyntaxTest::class, HandlerTest::class, CompilerTest::class, SharedHandlerTest::class, FiberTest::class, RaceTest::class,
    ActorTest::class, CheckerTest::class, SimulationTest::class, LifetimeTest::class, JdkTest::class, GenTest::class,
    CodecTest::class, NodeTest::class, ClusterTest::class, ModuleTest::class, ExamplesTest::class, MailboxTest::class, LiveClusterTest::class,
    ClusterProcessTest::class, FormatTest::class, ShrinkTest::class, DataTest::class, PauseTest::class,
    RuntimeFiberTest::class, RuntimeRaceTest::class, RuntimeActorTest::class, RuntimeSchedulerTest::class, RuntimeSimTest::class,
    RuntimeStressTest::class, RandomHandlersTest::class, MutationTest::class, NativeBuild::class,
)

/** Test classes that no executable can run, each with the reason. For single tests there is [NEED_A_JVM]. */
private val NOT_NATIVE = mapOf(
    NativeListTest::class to "looks for class files, which an executable does not have",
    JavaTest::class to "checks declarations against the class files of the JDK, which a native korvai cannot read yet",
    LibrariesTest::class to "the same, and an executable cannot load the classes of libraries",
)

/** How many seconds a test can take. Building an executable takes longest. */
private const val LIMIT = 300L

/** Builds an executable of a program, with an executable compiler. Needs GraalVM, so only [main] runs it. */
class NativeBuild {
    private fun execute(vararg command: String, input: String = ""): String {
        val p = ProcessBuilder(*command).redirectErrorStream(true).start()
        p.outputStream.use { it.write(input.toByteArray()) }
        return p.inputStream.readBytes().decodeToString().trimEnd() + " " + p.waitFor()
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
              println("h${"\u00e9"} " + readLine() + " " + twice(21).toString)
              println(handle { gen(10000); 0 } with Gen { yield(n) -> { val r = resume(()); r + n } }.toString)
              println(handle { gen(100); 0 } with Gen { yield(n) -> { val k = ({ resume(()) }); k() + n } }.toString)
              println(par([1, 2, 3]) { n -> Clock.sleep(1.millis); n * 2 }.toString)
              println(schedules())
              println(Runtime.deterministic(1).cluster(["a", "b"]) { me -> nodes().size }.toString)
              println(recover({ fail("caught") }) { e: String -> e })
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
        assertEquals("h\u00e9 \u20ac 42\n50005000\n5050\n[2, 4, 6]\n[Some(2), Some(2)]\ncaught\nkorvai: stack overflow 1", others.joinToString("\n").replace(Regex(" \\(at .*\\)"), ""))
        // The two engines agree here as well, schedules included.
        assertEquals(out.substringBefore("korvai:"), execute(NATIVE_KORVAI, "run", source.path, input = "\u20ac\n").substringBefore("korvai:"))
        assertEquals("korvai: unknown option --nonsense 1", execute(app, "--nonsense"))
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

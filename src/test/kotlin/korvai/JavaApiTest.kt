package korvai

import java.io.File
import java.util.jar.JarFile
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/** What `korvai build --library` makes, called by programs of Java that are compiled and run here. */
class JavaApiTest {
    @TempDir
    lateinit var dir: File

    private val programs = mapOf(
        "shop" to """
            import util.stock.{count}
            extern type URI = "java.net.URI"
            extern type Bytes = "byte[]"
            extern "java.net.URI" { fun host(u: URI): Option[String] / {Java} = "getHost" }
            extern "java.lang.String" { fun bytes(s: String): Bytes / {Java} = "getBytes" }
            pub type Oops = NotThere(name: String) | Other
            val base: Int = count(39)
            pub fun total(prices: List[Int], factor: Double): Double = prices.fold(0, { a, b -> a + b }).toDouble * factor
            pub fun greet(name: String, title: Option[String]): String = match title {
              Some(t) -> t + " " + name
              None -> name
            }
            pub fun hostOf(u: URI): Option[String] / {Java} = host(u)
            pub fun raw(s: String): Bytes / {Java} = bytes(s)
            pub fun index(words: List[String]): Map[String, List[Int]] = words.fold(emptyMap(), { m, w -> m.put(w, [w.size, base]) })
            pub fun flags(m: Map[String, Option[Boolean]]): List[Option[Boolean]] = m.values
            pub fun many(a: Int, b: Double, c: Boolean, d: Duration, e: Int): Boolean = a + e == 4 && b == 2.0 && c && d == 5.seconds
            pub fun find(name: String): Int / {Fail[Oops]} = fail(NotThere(name))
            pub fun divide(n: Int): Int = 10 / n
            pub fun slow(d: Duration): Duration / {Clock, Fiber} = {
              par([1, 2]) { _ -> Clock.sleep(d) }
              d
            }
            pub fun hi(): Unit / {Console} = println("hi")
            pub fun started(): String / {Env} = "${'$'}{args()} ${'$'}{env("KORVAI_NOT_SET")} ${'$'}{env("PATH") == None}"
            type M = Add(n: Int) | Get(to: Ref[Int])
            fun sum(n: Int): Int / {Actor[M], Actors} = match receive() {
              Add(k) -> sum(n + k)
              Get(to) -> {
                send(to, n)
                sum(n)
              }
            }
            pub fun actors(ns: List[Int]): Int / {Actors, Fail[AskError]} = {
              val s = spawn("sum") { sum(0) }
              ns.forEach { n -> send(s, Add(n)) }
              ask(s, { r -> Get(r) }, 5.seconds)
            }
            fun hidden(): Int = 1
        """.trimIndent(),
        "util/stock" to "pub fun count(n: Int): Int = n + 1\npub fun twice(b: Bytes, more: List[Bytes]): Option[Bytes] = Some(more.fold(b.concat(b), { a, m -> a.concat(m) }))",
    )

    private fun load(name: String, sources: Map<String, String> = programs, libraries: Libraries = Libraries.NONE) =
        Korvai.load("$name.krv", sources.getValue(name), libraries = libraries) { path -> path.joinToString("/").let { p -> sources[p]?.let { "$p.krv" to it } } }

    private fun build(name: String, pack: String?, sources: Map<String, String> = programs, libraries: Libraries = Libraries.NONE): File {
        val module = load(name, sources, libraries)
        val api = JavaApi(module, Korvai.prelude, name, pack)
        return File(dir, "$name.jar").also { buildLibrary(module, Korvai.prelude, it, api) }
    }

    private fun compile(source: String, vararg jars: File): File {
        val file = File(dir, "src/app/Main.java").also { it.parentFile.mkdirs() }
        file.writeText("package app;\n$source")
        val out = File(dir, "out").also { it.mkdirs() }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-nowarn", "-d", out.path, "-cp", jars.joinToString(File.pathSeparator), file.path))
        return out
    }

    /** What the class `app.Main` in [source] prints. */
    private fun run(source: String, vararg jars: File, options: List<String> = emptyList()): String {
        val path = listOf(compile(source, *jars)) + jars
        val p = ProcessBuilder(listOf(File(System.getProperty("java.home"), "bin/java").path) + options + listOf("-cp", path.joinToString(File.pathSeparator), "app.Main")).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().decodeToString().lines().filter { !it.startsWith("Picked up") }.joinToString("\n").trim()
        assertEquals(0, p.waitFor(), out)
        return out
    }

    private fun main(body: String, more: String = "") = """
        import com.acme.*;
        import java.time.Duration;
        import java.util.*;
        import java.util.concurrent.*;
        import korvai.library.*;
        public class Main {
          $more
          static void fails(Runnable r) {
            try { r.run(); System.out.println("no exception"); } catch (Throwable e) { System.out.println(e); }
          }
          public static void main(String[] args) throws Exception { $body }
        }
    """.trimIndent()

    @Test
    fun `values go in and out as their types in Java`() = assertEquals(
        """
        9.0 Ann Dr Ann x.y null 3
        {b=[1, 40], aaa=[3, 40]} [null, true] true
        hi
        [] None false
        [1, -1, 1, -1, 5]
        PT0.01S 5 10
        """.trimIndent(),
        run(
            main(
                """
                double t = Shop.total(List.of(1L, 2L, 3L), 1.5);
                String host = Shop.hostOf(java.net.URI.create("http://x.y/z"));
                System.out.println(t + " " + Shop.greet("Ann", null) + " " + Shop.greet("Ann", "Dr") + " " + host + " " + Shop.hostOf(java.net.URI.create("a")) + " " + Shop.raw("abc").length);
                Map<String, List<Long>> index = Shop.index(List.of("b", "aaa"));
                var flags = new TreeMap<String, Boolean>();
                flags.put("a", null);
                flags.put("b", true);
                List<Boolean> values = Shop.flags(flags);
                System.out.println(index + " " + values + " " + Shop.many(1, 2, true, Duration.ofSeconds(5), 3));
                Shop.hi();
                System.out.println(Shop.started());
                long n = com.acme.util.Stock.count(4);
                byte[] twice = com.acme.util.Stock.twice(new byte[] {1, -1}, List.of(new byte[] {5}));
                System.out.println(Arrays.toString(twice));
                System.out.println(Shop.slow(Duration.ofMillis(10)) + " " + n + " " + Shop.actors(List.of(1L, 2L, 3L, 4L)));
                """,
            ),
            build("shop", "com.acme"),
        ),
    )

    @Test
    fun `whatever goes wrong is an exception of Java`() = assertEquals(
        """
        korvai.library.KorvaiFailure: NotThere("tea")
        korvai.library.KorvaiPanic: division by zero (at shop.krv:19:34)
        java.lang.NullPointerException: argument 1 of com.acme.Shop.greet: null, where the declaration has no Option
        java.lang.NullPointerException: argument 1 of com.acme.Shop.total: null, where the declaration has no Option
        java.lang.IllegalArgumentException: argument 1 of com.acme.Shop.slow: the Duration is too long
        true
        java.util.concurrent.CancellationException: the thread was interrupted true
        5
        """.trimIndent(),
        run(
            main(
                """
                fails(() -> Shop.find("tea"));
                fails(() -> Shop.divide(0));
                fails(() -> Shop.greet(null, null));
                fails(() -> Shop.total(Arrays.asList(1L, null), 1));
                fails(() -> Shop.slow(Duration.ofDays(200_000)));
                try { Shop.total((List) List.of("x"), 1); } catch (IllegalArgumentException e) { System.out.println(e.getMessage().startsWith("argument 1 of com.acme.Shop.total has something of another type in it: ")); }
                Thread self = Thread.currentThread();
                Thread.startVirtualThread(() -> { try { Thread.sleep(300); } catch (InterruptedException e) { } self.interrupt(); });
                try { Shop.slow(Duration.ofMinutes(5)); } catch (CancellationException e) { System.out.println(e + " " + Thread.interrupted()); }
                System.out.println(Shop.divide(2));
                """,
            ),
            build("shop", "com.acme"),
        ),
    )

    @Test
    fun `a program can have several, sees nothing of what is in them, and be called back`() {
        // The program itself has the class that the library calls, so the jar that it was built with is only for the types.
        val types = File(dir, "types.jar")
        val stub = compile("public class Main { public static long back(long n) { return 0; } }")
        java.util.jar.JarOutputStream(types.outputStream()).use { j ->
            j.putNextEntry(java.util.zip.ZipEntry("app/Main.class"))
            j.write(File(stub, "app/Main.class").readBytes())
        }
        val other = """
            extern "app.Main" { fun back(n: Int): Int / {Blocking} }
            pub fun twice(n: Int): Int / {Blocking} = back(n) * 2
            pub fun plus(n: Int): Int = n + 3
        """.trimIndent()
        val jars = arrayOf(build("shop", "com.acme"), build("other", "com.acme", mapOf("other" to other), Libraries(listOf(types))))
        assertEquals("app/Main.class", JarFile(File(dir, "other-libs/types.jar")).use { it.entries().nextElement().name })
        assertEquals("other-libs/types.jar", JarFile(jars[1]).use { it.manifest.mainAttributes.getValue("Class-Path") })
        assertEquals(
            "58 5\n25320\nhidden hidden hidden",
            run(
                main(
                    """
                    System.out.println(Other.twice(3) + " " + Shop.divide(2));
                    try (var all = Executors.newVirtualThreadPerTaskExecutor()) {
                      var calls = new ArrayList<Future<Long>>();
                      for (int i = 0; i < 2000; i++) { int n = i % 3; calls.add(all.submit(() -> Other.twice(n))); }
                      long sum = 0;
                      for (var c : calls) sum += c.get();
                      System.out.println(sum);
                    }
                    String found = "";
                    for (String c : List.of("kotlin.Unit", "korvai.Panic", "korvai.app.${"$"}main")) try { Class.forName(c); found += c + " "; } catch (ClassNotFoundException e) { found += "hidden "; }
                    System.out.println(found);
                    """,
                    "public static long back(long n) { return n == 0 ? 1 : Other.plus(Other.twice(n - 1)); }",
                ),
                *jars,
            ),
        )
    }

    /** The only worker is in the outer call then. */
    @Test
    fun `what a collection of the caller compares with can call back`() {
        val source = """
            extern type Tree = "java.util.TreeMap"
            extern "java.util.TreeMap" { fun containsKey(t: Tree, key: String): Boolean / {Java} }
            pub fun has(t: Tree, key: String): Boolean / {Java} = containsKey(t, key)
            pub fun compare(a: String, b: String): Int = if a < b { -1 } else if a == b { 0 } else { 1 }
        """.trimIndent()
        val calls = "var t = new TreeMap<String, String>((a, b) -> (int) Tree.compare(a, b)); t.put(\"a\", \"b\"); System.out.println(Tree.has(t, \"a\") + \" \" + Tree.has(t, \"c\"));"
        assertEquals("true false", run(main(calls), build("tree", "com.acme", mapOf("tree" to source)), options = listOf("-XX:ActiveProcessorCount=1")))
    }

    @Test
    fun `a top-level val that panics does so at every call`() = assertEquals(
        List(2) { "korvai.library.KorvaiPanic: division by zero (at bad.krv:1:16)" }.joinToString("\n"),
        run(main("fails(() -> Bad.f()); fails(() -> Bad.f());"), build("bad", "com.acme", mapOf("bad" to "val v: Int = 1 / (1 - 1)\npub fun f(): Int = v"))),
    )

    /** They have the names, and most of them the parameters, of methods that every class inherits. Some of those are final. */
    @Test
    fun `functions can be called like the methods of Object`() {
        val source = """
            pub fun toString(): String = "text"
            pub fun hashCode(): Int = 1
            pub fun getClass(): String = "class"
            pub fun notify(): Unit = ()
            pub fun notifyAll(): Unit = ()
            pub fun wait(): Unit = ()
            pub fun equals(a: String): Boolean = a == "a"
        """.trimIndent()
        val calls = "Obj.notify(); Obj.notifyAll(); Obj.wait(); System.out.println(Obj.toString() + Obj.hashCode() + Obj.getClass() + Obj.equals(\"a\"));"
        assertEquals("text1classtrue", run(main(calls), build("obj", "com.acme", mapOf("obj" to source))))
    }

    /** They end soon after the exception, not before it. */
    @Test
    fun `a library that cannot start leaves no threads behind`() {
        val threads = "Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith(\"korvai\")).count()"
        val calls = "for (int i = 0; i < 5; i++) try { Bad.f(); } catch (KorvaiPanic e) { } long end = System.nanoTime() + 10_000_000_000L; " +
            "while ($threads > 0 && System.nanoTime() < end) Thread.sleep(10); System.out.println($threads);"
        assertEquals("0", run(main(calls), build("bad", "com.acme", mapOf("bad" to "val v: Int = 1 / (1 - 1)\npub fun f(): Int = v"))))
    }

    private fun api(source: String, name: String = "lib", pack: String? = null) = JavaApi(load(name, mapOf(name to source)), Korvai.prelude, name, pack)

    @Test
    fun `it says which functions Java cannot call`() {
        val api = api(
            """
            effect Shelf { take(): Int }
            pub record Cart(n: Int)
            extern "java.lang.Math" { pub fun abs(n: Int): Int / {Java} }
            pub fun new(x: Int): Int = x
            pub fun id[A](x: A): A = x
            pub fun put(n: Int, c: Cart): Int = 1
            pub fun get(): Cart = Cart(1)
            pub fun pair(): (Int, Int) = (1, 2)
            pub fun two(x: Option[Option[Int]]): Int = 1
            pub fun units(): List[Unit] = []
            pub fun each(f: (Int) -> Int): Int = f(1)
            pub fun shelf(): Int / {Shelf} = take()
            pub fun here(): String / {Cluster} = node().name
            pub fun ok(x: Option[Int]): Option[Double] / {Console, Clock, Random, Fiber, Fail[Cart], Mutation} = None
            fun hidden(c: Cart): Int = 1
            """.trimIndent(),
        )
        assertEquals(listOf("lib.Lib" to listOf("ok")), api.names)
        assertEquals(
            """
            abs: it is a function of Java already
            new: 'new' is a keyword of Java
            id: it has type parameters
            put: 'c' has the type Cart, which Java does not have
            get: its result has the type Cart, which Java does not have
            pair: its result has the type (Int, Int), which Java does not have
            two: 'x' has the type Option[Option[Int]], which Java does not have
            units: its result has the type List[Unit], which Java does not have
            each: 'f' has the type (Int) -> Int, which Java does not have
            shelf: nothing handles its effect Shelf
            here: nothing handles its effect Cluster
            """.trimIndent(),
            api.missing.joinToString("\n") { (d, why) -> "${d.name}: $why" },
        )
    }

    @Test
    fun `names have to be ones of Java`() {
        val f = "pub fun f(): Int = 1"
        fun names(name: String, pack: String? = null) = api(f, name, pack).names.map { it.first }
        fun problem(name: String, pack: String? = null) = assertFailsWith<NoLibrary> { api(f, name, pack) }.message!!
        assertEquals(listOf("myshop.MyShop"), names("my-shop"))
        assertEquals(listOf("a.b.MyShop2"), names("my_shop2", "a.b"))
        assertContains(problem("new"), "'new' cannot be a package of Java; name another with --package")
        assertEquals(listOf("a.New"), names("new", "a"))
        assertContains(problem("2048", "a"), "2048.krv cannot be a class of Java")
        for (p in listOf("", "a..b", "a.int", "a-b", "a/b")) assertContains(problem("x", p), "'$p' cannot be a package of Java")
        assertContains(problem("x", "java.util"), "only Java itself")
    }

    @Test
    fun `the same program makes the same jar`() {
        val first = build("shop", null).readBytes()
        assertTrue(first.contentEquals(build("shop", null).readBytes()))
    }
}

package korvai

import java.io.File
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FormatTest {
    private fun format(source: String) = Format.format("test.krv", source)

    /** Checks what [messy] becomes, and that this stays as it is. */
    private fun assertLayout(expected: String, messy: String) {
        assertEquals(expected.trimIndent() + "\n", format(messy.trimIndent()))
        assertEquals(expected.trimIndent() + "\n", format(expected.trimIndent()))
    }

    private val files = File("examples").listFiles()!!.filter { it.extension == "krv" } + File("src/main/resources/korvai/prelude.krv")

    @Test
    fun `the examples and the prelude are in the standard layout`() {
        assertTrue(files.size > 5)
        for (f in files) assertEquals(f.readText(), Format.format(f.path, f.readText()), "run korvai fmt ${f.path}")
    }

    @Test
    fun `indentation and blank lines do not depend on what was there`() {
        val random = Random(1)
        for (f in files) {
            val messy = f.readLines().joinToString("\r\n", "\n\n") { l ->
                if (l.isEmpty()) "\n \t\n" else listOf("", "\t", "       ").random(random) + l.trim() + listOf("", "  ").random(random)
            }
            assertEquals(f.readText(), Format.format(f.path, messy), f.path)
        }
    }

    @Test
    fun `cases with a type`() = assertLayout(
        """
        fun f(p: Problem[Any]): Int = match p.error {
          x: BuiltinError if g(x) -> 1
          _: EmailError -> 2
        }
        """,
        """
        fun f(p: Problem[Any]): Int = match p.error {
        x :BuiltinError if g(x)->1
           _:EmailError -> 2
        }
        """,
    )

    @Test
    fun `a function with cases`() = assertLayout(
        """
        fun f(): Int / {Fail[A | List[B] | Invalid[C]], Files} = recover({ g() }) {
          x: Bad[Int] -> 1
          y: List[Bad[Int]] -> 1
          _: String -> 2
          _ -> 3
        }
        """,
        """
        fun f(): Int / {Fail[ A|List[ B ]  |Invalid[C] ],Files} = recover({ g() }) {
        x :Bad[ Int ]->1
           y: List[Bad[Int]] -> 1
             _:String -> 2
          _->3
        }
        """,
    )

    @Test
    fun `several with parts`() = assertLayout(
        """
        fun a(): Int =
          handle {
            val x = f()
            g(x)
          }
          with x: A               -> 1
          with yy: Invalid[Order] -> { log("a"); 2 }
          with Log { log(s) -> resume(()) }
        fun b() = {
          val r = handle f()
          with x: A ->
            long(1,
              2)
          with x: B -> {
            two()
            3
          }
          with _ -> 4
          r
        }
        fun c() = match x {
          1 -> handle f() with x: A -> 1 with x: B -> 2
          22 -> 3
        }
        """,
        """
        fun a(): Int =
          handle {
               val x = f()
           g(x)
           }
              with x: A    ->   1
          with yy: Invalid[ Order ]->{ log("a");2 }
            with Log{ log(s)->resume(()) }
        fun b() = {
          val r = handle f()
            with x: A ->
              long(1,
                2)
            with x: B ->{
             two()
             3
             }
            with _->4
          r
        }
        fun c() = match x {
          1 -> handle f() with x :A->1 with x: B -> 2
          22 -> 3
        }
        """,
    )

    @Test
    fun `spaces are where they belong`() = assertLayout(
        """
        import a.{b, C}
        type T = A | B(x: Int, y: (Int) -> Int / {Console | e})
        effect Log[E] { put(s: String): Unit / {} }
        fun f[A, e](x: Int = -1, g: () -> A / e): Unit / e = g()
        fun h(b) = {
          val a = -1 - (-2) - 3; c = !b && !(a < 2)
          val t = (1, "x${'$'}{ a+1 }", [{ 1 }, { x: Int -> -x }], emptyList[Int]())
          match a { -1 -> f(x = 2); Some(_) if b -> { } }
          match t { [] -> 1; [a, [_, ..], ..rest] -> 2 }
          handle { 1 } with Fail[E] { fail(e) -> 0; return r -> r }
        }
        """,
        """
        import  a . { b ,C }
        type T=A|B( x:Int ,y : (Int)->Int/{ Console|e } )
        effect Log [E]{put ( s:String ) :Unit/{ }}
        fun f [ A,e ]( x:Int=- 1,g:( )->A/e ):Unit/e=g ( )
        fun h(b)={
        val a=- 1-( - 2 )-3 ;c=! b&&! ( a<2 )
        val t=( 1,"x${'$'}{ a+1 }",[ {1},{x:Int->- x} ],emptyList [Int] ( ) )
        match a{- 1->f ( x=2 );Some( _ )if b->{}}
        match t{[ ]->1;[ a,[_,.. ],.. rest ]->2}
        handle{1}with Fail [ E ]{fail( e )->0;return r->r}
        }
        """,
    )

    @Test
    fun `declarations of Java`() = assertLayout(
        """
        pub extern type Path = "java.nio.file.Path"
        extern "java.nio.file.Files" {
          // As a comment.
          fun readString(p: Path): String / {Java, Fail[JavaError]}
          pub fun lines(p: Path): List[String]
            / {Java, Fail[JavaError]} = "readAllLines"
        }
        extern "java.lang.Math" { fun abs(x: Int): Int / {Java} }
        """,
        """
        pub extern type Path="java.nio.file.Path"
          extern   "java.nio.file.Files"{
        // As a comment.
        fun readString( p:Path ):String/{ Java,Fail[JavaError] }
              pub fun lines(p: Path): List [String]
        / {Java, Fail[JavaError]}="readAllLines"
          }
        extern "java.lang.Math"{fun abs(x:Int):Int/{Java}}
        """,
    )

    @Test
    fun `names for JSON`() = assertLayout(
        """
        type Event by "kind" =
          | Started as "started"
          | Moved(x as "the x": Int, y: Int = 1) as "moved"
          | Other(json: Json) as _
        record User(id as "user-id": Int)
        """,
        """
        type Event   by "kind"=
        | Started   as "started"
            | Moved( x  as "the x":Int,y:Int=1 )as "moved"
          | Other(json:Json)   as _
        record User(id as   "user-id" :Int)
        """,
    )

    @Test
    fun `rules of records`() = assertLayout(
        """
        pub value Email(text: String) where text.contains("@") else No
        pub record Stay(from: Int, to: Int)
          where from < to else Ends
          // Not for long.
          where to - from <= 30 &&
            from > 1
            else "x"
          where from != 7

        record Next(where: Int)
        fun where() = 1
        """,
        """
        pub value   Email( text : String )where text.contains("@")  else No
        pub record Stay(from: Int, to: Int)
        where from<to else Ends
             // Not for long.
        where to-from <= 30 &&
        from > 1
         else "x"
              where from != 7

          record Next(where: Int)
          fun where() = 1
        """,
    )

    @Test
    fun `lines that go on are further in`() = assertLayout(
        """
        fun f(a: Int)
            : Int / {Console} =
          a
            .g
        fun h() = {
          val l = xs.map { x -> {
            x
          } }
            .filter { x ->
              val y = x
              y
            }
          val m = 1 +
            2 *
            3
          foo(l, { x ->
            x
          }, b =
              m,
            c
          )
          if m { 1 }
          else { 2 }
          -1
        }
        """,
        """
        fun f(a: Int)
        : Int / {Console} =
        a
        .g
        fun h() = {
        val l = xs.map { x -> {
        x
        } }
        .filter { x ->
        val y = x
        y
        }
        val m = 1 +
        2 *
        3
        foo(l, { x ->
        x
        }, b =
        m,
        c
        )
        if m { 1 }
        else { 2 }
        -1
        }
        """,
    )

    @Test
    fun `comments stay, and are in columns at the end of lines`() = assertLayout(
        """
        // top
        type T =
          | A     // one
          | Bcd   // two

        fun f() = {
          // first
          1   // alone

          // last
        }
        // end
        """,
        """
          // top
        type T =
         | A // one
         | Bcd      // two


        fun f() = {

            // first
          1 // alone

        // last

        }
        // end
        """,
    )

    @Test
    fun `arrows are in a column if one of them was moved`() = assertLayout(
        """
        fun f(x) = match x {
          1    -> 1
          -100 -> {
            2
          }
          20 -> 3
          3 -> 4
        }
        """,
        """
        fun f(x) = match x {
          1  -> 1
          -100 -> {
            2
          }
          20 -> 3
          3 -> 4
        }
        """,
    )

    @Test
    fun `a head with a function in braces gets parentheses`() = assertLayout(
        """
        fun f(xs) = {
          match (xs.find { x -> x > 1 }) {
            Some(x) -> x   // found
            None    -> 0
          }
          if (ok && any(xs) { x ->
            x > 1   // large
          }) { 1 } else if (a(xs) { x -> x }.b { y -> y }) { 2 } else { 3 }
          match (xs.find { x -> if (any(x) { y -> y }) { true } else { false } }) { n if any(n) { x -> x } -> 1; _ -> 2 }
          if (match (xs.find { x -> x }) { Some(_) -> true; None -> false }) { 1 }
          match a { x -> [x] }.map { x -> x }
        }
        """,
        """
        fun f(xs) = {
          match xs.find { x -> x > 1 } {
            Some(x) -> x // found
            None    -> 0
          }
          if ok && any(xs) { x ->
          x > 1 // large
          } { 1 } else if a(xs) { x -> x }.b { y -> y } { 2 } else { 3 }
          match xs.find { x -> if any(x) { y -> y } { true } else { false } } { n if any(n) { x -> x } -> 1; _ -> 2 }
          if (match xs.find { x -> x } { Some(_) -> true; None -> false }) { 1 }
          match a { x -> [x] }.map { x -> x }
        }
        """,
    )

    @Test
    fun `what a type parameter has`() = assertLayout("fun f[A: Json, B, e](x: A): B / e = g(x)", "fun f[ A :Json,B , e ](x: A): B/e = g(x)")

    @Test
    fun `what is not a program is not touched`() {
        assertEquals("expected a parameter name but found '='", assertFailsWith<KorvaiError> { format("fun f( = 1") }.msg)
        assertEquals("", format(""))
        assertEquals("// only this\n", format("\n\n // only this  \n\n"))
    }

    @Test
    fun `a file is replaced as a whole or not at all`() {
        val dir = Files.createTempDirectory("korvai-fmt").toFile()
        try {
            val f = File(dir, "a.krv")
            f.writeText("old")
            val rights = PosixFilePermissions.fromString("rw-r-----")
            Files.setPosixFilePermissions(f.toPath(), rights)
            val link = Files.createSymbolicLink(File(dir, "link.krv").toPath(), f.toPath())
            replace(link.toFile(), "new")
            assertEquals("new", f.readText())
            assertTrue(Files.isSymbolicLink(link))
            assertEquals(rights, Files.getPosixFilePermissions(f.toPath()))
            // What cannot be written, as if the disk were full, leaves the old text and nothing else.
            assertFailsWith<IOException> { replace(f, "\ud800") }
            assertEquals("new", f.readText())
            assertEquals(setOf("a.krv", "link.krv"), dir.list()!!.toSet())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `only UTF-8 is read`() {
        val f = File.createTempFile("korvai", ".krv")
        try {
            f.writeText("// é 日本")
            assertEquals("// é 日本", readStrictly(f))
            f.writeBytes("// caf\u00e9".toByteArray(Charsets.ISO_8859_1))
            assertFailsWith<CharacterCodingException> { readStrictly(f) }
        } finally {
            f.delete()
        }
    }
}

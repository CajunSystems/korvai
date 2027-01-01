package korvai

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag

/** What checks the form of a text: `matches`, `isEmail` and the like. */
class FormTest : KorvaiTest() {
    private fun matches(pattern: String, text: String) = TextPattern.of(pattern).matches(text)

    /** Korvai code for a string with [s] in it. */
    private fun quoted(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$").replace("\n", "\\n") + "\""

    private fun check(name: String, good: List<String>, bad: List<String>) = assertEquals(
        (good.map { "true" } + bad.map { "false" }).joinToString("\n"),
        main((good + bad).joinToString("\n") { "println(${quoted(it)}.$name.toString)" }),
    )

    // ---- Patterns ----

    @Test @Tag(RANDOM)
    fun `patterns match as those of Java`() {
        var random = Random(0)
        val atoms = listOf("a", "b", "c", ".", "[ab]", "[^a]", "[a-c]", "\\d", "\\w", "\\S", "1", "-", "[\\d-]", "\\.")
        fun part(depth: Int): String = when (random.nextInt(if (depth == 0) 3 else 6)) {
            0, 1, 2 -> atoms.random(random)
            3 -> "(${part(depth - 1)}|${part(depth - 1)})"
            4 -> "(${part(depth - 1)}${part(depth - 1)})" + listOf("*", "+", "?", "{2}", "{0,2}", "{1,}", "{0}").random(random)
            else -> part(depth - 1) + part(depth - 1)
        }
        var good = 0
        forSeeds(3000) { seed ->
            random = Random(seed)
            val pattern = part(3)
            val java = java.util.regex.Pattern.compile(pattern)
            repeat(20) {
                val text = String(CharArray(random.nextInt(7)) { "abc1-.\n".random(random) })
                val expected = java.matcher(text).matches()
                if (expected) good++
                assertEquals(expected, matches(pattern, text), "seed $seed: ${brief(pattern, true)} and ${brief(text, true)}")
            }
        }
        assertTrue(SECONDS != null || good > 3000, "only $good matched")
    }

    @Test
    fun `characters, sets and edges`() {
        for ((pattern, text) in listOf(
            "" to "", "()" to "", "a|" to "", "(|a)b" to "b", "(a*)*" to "aaa", "((a?)+)*b" to "ab", "." to "😀", "[😀-😂]" to "😁", "é+" to "éé",
            "\\[\\]\\{\\}\\\\\\^\\$" to "[]{}\\^$", "[\\]\\-a]+" to "-]a", "[a-]+" to "a-", "[-a]+" to "a-", "\\n\\t\\r" to "\n\t\r", "]}" to "]}", "a{2,3}" to "aaa", "(?:ab)+" to "abab", "[.*+?]+" to "+.*?",
        )) assertTrue(matches(pattern, text), "$pattern and $text")
        for ((pattern, text) in listOf("" to "a", "a" to "", "a" to "ab", "b" to "ab", "." to "\n", "\\d" to "٣", "\\w" to "é", "a{2,3}" to "aaaa", "[^a]" to "", "A" to "a")) {
            assertTrue(!matches(pattern, text), "$pattern and $text")
        }
    }

    @Test
    fun `no text takes long`() {
        val start = System.nanoTime()
        val text = "a".repeat(100_000) + "!"
        for (pattern in listOf("(a+)+", "(a|a)*", "(a*)*b", "([a-z]+)*", "(a|aa)+", "(.*)(.*)(.*)x")) assertTrue(!matches(pattern, text), pattern)
        val seconds = (System.nanoTime() - start) / 1_000_000_000
        assertTrue(seconds < 20, "it took $seconds s")
    }

    @Test
    fun `patterns that make no sense`() {
        for ((pattern, message) in mapOf(
            "(a" to "it has a ( without a )", "a)" to "it has a ) without a (", "[a" to "it has a [ without a ]", "[]" to "it has a set with nothing in it",
            "*a" to "it has * with nothing before it", "a|+" to "it has + with nothing before it", "a**" to "it has * after something that is repeated already", "a+?" to "it has ? after",
            "a{" to "after { comes how often", "a{x}" to "after { comes how often", "a{,3}" to "after { comes how often", "a{3,2}" to "{3,2} is the wrong way round", "[z-a]" to "z-a is the wrong way round",
            "^a" to "it has ^, which is not needed", "a$" to "it has $, which is not needed", "a\\" to "it ends with a \\", "\\b" to "there is no \\b", "(a)\\1" to "there is no \\1",
            "(?=a)" to "it has (?, but groups", "(a{1000}){1000}" to "it is too large", "((((){9999}){9999}){9999}){9999}" to "it is too large", "(".repeat(5000) to "too many groups",
        )) assertTrue(assertFailsWith<BadPattern>(pattern.take(40)) { TextPattern.of(pattern) }.message!!.contains(message), pattern.take(40))
    }

    @Test
    fun `a pattern in the program is checked with it`() {
        for (call in listOf("\"a\".matches(\"(a\")", "\"a\".matches(pattern = \"(a\")", "[\"a\"].map { s -> s.matches(\"(a\") }")) {
            val e = errors("fun main() = {\n  val x = $call\n}").single()
            assertTrue(e.endsWith(" this pattern makes no sense: it has a ( without a )"), e)
        }
        assertEquals("true", main("val p = \"a+\"\nprintln(\"aa\".matches(p).toString)"))
        assertEquals("the pattern \"(a\" makes no sense: it has a ( without a )", panic("val p = \"(\" + \"a\"\nprintln(\"aa\".matches(p).toString)"))
        assertEquals("[true, true, false, false, false]", main("println([\"[a-z]+\", \"\", \"(a\", \"a{2,1}\", \"a**\"].map({ p -> p.isPattern }).toString)"))
    }

    // ---- Ready-made ones ----

    @Test
    fun `email addresses`() = check(
        "isEmail",
        listOf("a@b.c", "ann.smith+news@mail.example.com", "a@localhost", "o'neil@x-y.org", "a@${"b".repeat(63)}.c"),
        listOf("", "a", "@", "a@", "@b", "a b@c.d", "a@b@c", "a@-b.c", "a@b-.c", "a@b..c", "a@.b", "a@b.c\n", "é@b.c", "a@${"b".repeat(64)}.c", "a".repeat(250) + "@b.cd"),
    )

    @Test
    fun urls() = check(
        "isUrl",
        listOf("http://a.b", "https://example.com:8080/x?y=1#z", "HTTPS://EXAMPLE.com", "http://127.0.0.1", "http://[::1]/"),
        listOf("", "example.com", "ftp://a.b", "http://", "http:///x", "http://a b", "mailto:a@b.c", "javascript:alert(1)", "http://a:99999", " http://a.b", "/x"),
    )

    @Test
    fun uuids() = check(
        "isUuid",
        listOf("123e4567-e89b-12d3-a456-426614174000", "123E4567-E89B-12D3-A456-426614174000"),
        listOf("", "123e4567e89b12d3a456426614174000", "123e4567-e89b-12d3-a456-42661417400", "g23e4567-e89b-12d3-a456-426614174000", "{123e4567-e89b-12d3-a456-426614174000}"),
    )

    @Test
    fun `lower and upper case`() = assertEquals("title é\nTITLE É\nSS", main("println(\"TITLE É\".toLower)\nprintln(\"title é\".toUpper)\nprintln(\"ß\".toUpper)"))

    @Test
    fun `as rules`() = assertEquals(
        "ok\nemail: NotAnEmail\nsku: does not meet text.matches(\"[A-Z]{2}-\\\\d{4}\")",
        main(
            """
            val good = "{\"email\": \"a@b.c\", \"sku\": \"AB-1234\"}"
            println(told { good.parseJson[Order] })
            println(told { good.replace("@", "").replace("AB", "ab").parseJson[Order] })
            """,
            """
            value Email(text: String) where text.isEmail else NotAnEmail
            type EmailError = NotAnEmail
            value Sku(text: String) where text.matches("[A-Z]{2}-\\d{4}")
            record Order(email: Email, sku: Sku)
            fun told(body: () -> Order / {Fail[Invalid[Any]]}): String = recover({
              body()
              "ok"
            }) { e -> e.message }
            """,
        ),
    )

    @Test
    fun `constants that do not match do not compile`() = assertEquals(
        "3:22 this Email is not valid: NotAnEmail",
        errors("value Email(text: String) where text.isEmail else NotAnEmail\ntype EmailError = NotAnEmail\nfun main() = println(Email(\"a\").text)").single(),
    )
}

package korvai

import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag

/** `Date`, `Time` and `Instant`. */
class DateTest : KorvaiTest() {
    private val told = "fun told[A, e](body: () -> A / {Fail[Invalid[Any]] | e}): String / e = recover({ body().toString }) { e -> e.message }\n"

    private fun lines(vararg s: String) = s.joinToString("\n")
    private fun prints(vararg es: String, decls: String = "") = main(es.joinToString("\n") { "println(told { $it })" }, told + decls)

    private fun oneError(expression: String) = errors("fun main() = {\n  val x = $expression\n}").single().substringAfter(" ")

    // ---- Making and printing ----

    @Test
    fun `printed as in ISO 8601, wherever they are`() = assertEquals(
        lines(
            "2026-02-03", "0001-12-31", "[2026-02-03]", "Some((2026-02-03, 14:05:00))", "14:05:09", "00:00:00", "14:05:00.120", "14:05:00.000000001",
            "1970-01-01T00:00:00Z", "1970-01-01T00:00:01.500Z", "1969-12-31T23:59:59.999Z", "Stay(2026-02-03)",
        ),
        prints(
            "Date(2026, 2, 3)", "Date(1, 12, 31)", "[Date(2026, 2, 3)]", "Some((Date(2026, 2, 3), Time(14, 5)))", "Time(14, 5, 9)", "Time(0, 0)", "Time(14, 5, nano = 120000000)", "Time(14, 5, 0, 1)",
            "Instant(0)", "Instant(1, 500000000)", "Instant(-1, 999000000)", "Stay(Date(2026, 2, 3))", decls = "record Stay(from: Date)",
        ),
    )

    @Test
    fun `days and times that there are not`() {
        assertEquals("this Date is not valid: expected a day that exists, found 2026-2-30", oneError("Date(2026, 2, 30)"))
        assertEquals("this Time is not valid: expected a time that exists, found 24:0:0", oneError("Time(24, 0)"))
        for (d in listOf("2025, 2, 29", "1900, 2, 29", "2026, 0, 1", "2026, 13, 1", "2026, 1, 0", "2026, 4, 31", "10000, 1, 1", "-1, 1, 1")) assertTrue("a day that exists" in oneError("Date($d)"), d)
        for (t in listOf("-1, 0", "0, 60", "0, 0, 60", "0, 0, 0, 1000000000", "0, 0, 0, -1")) assertTrue("a time that exists" in oneError("Time($t)"), t)
        assertEquals(
            lines("2024-02-29", "2000-02-29", "expected a day that exists, found 2026-2-29", "expected a day that exists, found 2026-2-31", "2026-01-28", "expected a time that exists, found 24:0:0"),
            main(
                """
                val two = 2
                println(told { Date(2024, two, 29) })
                println(told { Date(2000, two, 29) })
                println(told { Date(2026, two, 29) })
                val d = Date(2026, 1, 31)
                println(told { d.copy(month = two) })
                println(told { d.copy(day = two * 14) })
                println(told { Time(two * 12, 0) })
                """,
                told,
            ),
        )
    }

    @Test
    fun `types of the program with the same names`() = assertEquals(
        "Date(3) Instant(4) Monday false\n{\"at\":3}",
        main(
            "println(\"\${Date(3)} \${Instant(4)} \${Monday} \${Date(1) == Date(2)}\")\nprintln(Date(3).toJson.toText)",
            "record Date(at: Int)\nrecord Instant(at: Int)\ntype Day = Monday | Tuesday",
        ),
    )

    @Test
    fun `fields and patterns`() = assertEquals(
        "2026 14 5s\nJanuary",
        main("val d = Date(2026, 1, 3)\nprintln(\"\${d.year} \${Time(14, 5).hour} \${Instant(5).sinceEpoch}\")\nprintln(match d { Date(_, 1, _) -> \"January\"; _ -> \"later\" })"),
    )

    // ---- Texts ----

    @Test
    fun `read from texts`() {
        fun check(method: String, good: List<Pair<String, String>>, bad: List<String>) = assertEquals(
            (good.map { "Some(${it.second})" } + bad.map { "None" }).joinToString("\n"),
            main((good.map { it.first } + bad).joinToString("\n") { "println(\"$it\".$method.toString)" }),
        )
        check(
            "toDate", listOf("2026-12-30" to "2026-12-30", "0000-01-01" to "0000-01-01", "2024-02-29" to "2024-02-29"),
            listOf("", "2026-02-30", "2026-1-1", "26-01-01", "2026-12-30 ", " 2026-12-30", "2026/12/30", "+2026-12-30", "12026-12-30", "2026-12-30T00:00", "２026-12-30"),
        )
        check(
            "toTime", listOf("14:05" to "14:05:00", "14:05:09" to "14:05:09", "00:00:00.5" to "00:00:00.500", "23:59:59.999999999" to "23:59:59.999999999"),
            listOf("", "24:00", "14", "1:05", "14:60", "14:05:60", "14:05:09.", "14:05:09.1234567890", "14:05Z", "2 PM"),
        )
        check(
            "toInstant",
            listOf(
                "2026-12-30T14:05:00Z" to "2026-12-30T14:05:00Z", "2026-12-30T14:05:00+02:00" to "2026-12-30T12:05:00Z", "2026-12-30t23:05:00.25-05:30" to "2026-12-31T04:35:00.250Z",
                "2026-12-30T14:05z" to "2026-12-30T14:05:00Z", "1969-12-31T23:59:59.9Z" to "1969-12-31T23:59:59.900Z",
                "9999-12-31T00:00:00Z" to "9999-12-31T00:00:00Z", "0001-01-01T00:00:00Z" to "0001-01-01T00:00:00Z",
            ),
            listOf("", "2026-12-30", "2026-12-30T14:05:00", "2026-02-30T14:05:00Z", "2026-12-30 14:05:00Z", "2026-12-30T14:05:00+2", "2026-12-30T14:05:00Z[UTC]", "9999-12-31T23:59:59-00:01", "0000-01-01T00:00:00+00:01"),
        )
    }

    @Test @Tag(RANDOM)
    fun `patterns of dates agree with those of Java`() {
        forSeeds(3000) { seed ->
            val random = Random(seed)
            val d = LocalDate.of(random.nextInt(0, 10_000), random.nextInt(1, 13), random.nextInt(1, 29))
            val signs = List(2) { listOf("/", ".", "-", " ", "", ", ").random(random) }
            val parts = listOf("yyyy", listOf("MM", "M").random(random), listOf("dd", "d").random(random)).shuffled(random)
            val pattern = parts[0] + signs[0] + parts[1] + signs[1] + parts[2]
            val ours = try { DatePattern.of(pattern, true) } catch (_: BadPattern) { null }
            // Only where it is not clear where a number ends does it make no sense.
            assertEquals(listOf(0, 1).none { parts[it].length == 1 && signs[it] == "" }, ours != null, pattern)
            if (ours == null) return@forSeeds
            val text = d.format(DateTimeFormatter.ofPattern(pattern.replace("yyyy", "uuuu")))
            assertEquals(text, ours.write(d), pattern)
            assertEquals(Triple(d.year.toLong(), d.monthValue.toLong(), d.dayOfMonth.toLong()), assertNotNull(ours.read(text), "$pattern $text"))
            assertNull(ours.read(text + "1".repeat(3)))
            assertNull(ours.read(text.dropLast(4)))
        }
    }

    @Test
    fun `other forms of dates`() {
        assertEquals(
            lines("Some(2026-12-30)", "Some(2026-02-03)", "Some(2026-02-03)", "None", "None", "Some(2026-12-30)", "02/03/2026", "3.2.2026", "2026", "20260203"),
            main(
                """
                println("12/30/2026".toDate("MM/dd/yyyy").toString)
                println("2/3/2026".toDate("M/d/yyyy").toString)
                println("02/03/2026".toDate("M/d/yyyy").toString)
                println("2/3/2026".toDate("MM/dd/yyyy").toString)
                println("30/12/2026".toDate("MM/dd/yyyy").toString)
                println("20261230".toDate(pattern = "yyyyMMdd").toString)
                val d = Date(2026, 2, 3)
                for_(["MM/dd/yyyy", "d.M.yyyy", "yyyy", "yyyyMMdd"]) { p -> println(d.format(p)) }
                """,
                "fun for_[A, e](xs: List[A], f: (A) -> Unit / e): Unit / e = xs.forEach(f)",
            ),
        )
        val no = "this pattern makes no sense: "
        val date = "Date(2026, 1, 1)"
        for ((call, message) in listOf(
            "\"\".toDate(\"mm/dd/yyyy\")" to "mm is not the month; that is MM", "\"\".toDate(\"MMM d, yyyy\")" to "there is no MMM, only yyyy, MM, M, dd and d", "\"\".toDate(\"MM/yyyy\")" to "it has no day",
            "\"\".toDate(\"dd/MM/yyyy dd\")" to "it has the day 2 times", "\"\".toDate(\"\")" to "it has no year", "$date.format(\"YYYY\")" to "there is no YYYY, only yyyy, MM, M, dd and d",
            "$date.format(\"Mdd\")" to "after M comes another number, so nobody knows where it ends; write MM",
        )) assertEquals(no + message, oneError(call))
        assertEquals("the pattern \"yy\" makes no sense: there is no yy, only yyyy, MM, M, dd and d", panic("val p = \"y\" + \"y\"\nprintln(Date(2026, 1, 1).format(p))"))
        assertEquals("[true, true, false, false, false, false]", main("println([\"MM/dd/yyyy\", \"yyyy-M-d\", \"yyyy\", \"yy-MM-dd\", \"yyyy-mm-dd\", \"\"].map({ p -> p.isDatePattern }).toString)"))
    }

    // ---- Order and arithmetic ----

    @Test
    fun `the earlier one is less`() = assertEquals(
        lines(
            "true false true true false", "[2025-12-31, 2026-01-31, 2026-02-01]", "[09:59:59, 10:00:00, 10:00:00.000000001]",
            "[1969-12-31T23:59:59Z, 1970-01-01T00:00:00Z]", "[(2026-01-01, 1), (2026-01-01, 2)]", "[2026-02-01, 2026-01-01]", "true",
        ),
        main(
            """
            val a = Date(2026, 1, 31)
            val b = Date(2026, 2, 1)
            println("${'$'}{a < b} ${'$'}{a > b} ${'$'}{a <= a} ${'$'}{a >= a} ${'$'}{a == b}")
            println([b, a, Date(2025, 12, 31)].sort.toString)
            println([Time(10, 0, 0, 1), Time(9, 59, 59), Time(10, 0)].sort.toString)
            println([Instant(0), Instant(-1)].sort.toString)
            println([(Date(2026, 1, 1), 2), (Date(2026, 1, 1), 1)].sort.toString)
            println([Date(2026, 1, 1), Date(2026, 2, 1)].sortBy { d -> -(d.month) }.toString)
            println((Clock.now() > Instant(0)).toString)
            """,
        ),
    )

    @Test
    fun `what has no order still has none`() {
        assertEquals("'<' does not work on Stay", errors("record Stay(from: Date)\nfun main() = {\n  val x = Stay(Date(2026, 1, 1)) < Stay(Date(2026, 1, 2))\n}").single().substringAfter(" "))
        assertEquals("'<' does not work on Weekday", oneError("Monday < Tuesday"))
        assertEquals("'+' does not work on Date", oneError("Date(2026, 1, 1) + Date(2026, 1, 1)"))
        assertEquals("'-' does not work on Time", oneError("Time(1, 1) - Time(1, 0)"))
        // One of the program.
        assertEquals("'<' does not work on Date", errors("record Date(x: Int)\nfun main() = {\n  val x = Date(1) < Date(2)\n}").single().substringAfter(" "))
    }

    @Test
    fun `days, months and years`() = assertEquals(
        lines("2026-02-03", "2025-12-31", "2026-02-28", "2024-02-29", "2025-11-30", "2027-01-31", "2025-02-28", "365", "-31", "0", "Saturday", "Monday", "[Monday, Tuesday, Wednesday, Thursday, Friday, Saturday, Sunday]"),
        main(
            """
            val d = Date(2026, 1, 31)
            println(d.plusDays(3).toString)
            println(d.plusDays(-31).toString)
            println(d.plusMonths(1).toString)
            println(Date(2024, 1, 31).plusMonths(1).toString)
            println(d.plusMonths(-2).toString)
            println(d.plusYears(1).toString)
            println(Date(2024, 2, 29).plusYears(1).toString)
            println(d.daysUntil(Date(2027, 1, 31)).toString)
            println(d.daysUntil(Date(2025, 12, 31)).toString)
            println(d.daysUntil(d).toString)
            println(d.weekday.toString)
            println(Date(2024, 1, 1).weekday.toString)
            println([0, 1, 2, 3, 4, 5, 6].map { n -> Date(2024, 1, 1).plusDays(n).weekday }.toString)
            """,
        ),
    )

    @Test
    fun `what would be past an end is that end`() {
        val days = listOf("plusDays(1)", "plusYears(1)", "plusMonths(1)", "plusMonths(9223372036854775807)", "plusDays(9223372036854775807)", "plusYears(9223372036854775807)")
        assertEquals(List(days.size) { "9999-12-31" }.joinToString("\n"), main(days.joinToString("\n") { "println(Date(9999, 12, 31).$it.toString)" }))
        assertEquals(List(days.size) { "0000-01-01" }.joinToString("\n"), main(days.joinToString("\n") { "println(Date(0, 1, 1).${it.replace("(", "(-")}.toString)" }))
        assertEquals(
            lines(
                "9999-12-31T00:00:00Z true", "9999-12-31T23:59:59.999999999Z", "0000-01-01T00:00:00Z", "9999-12-31T23:59:59.999999999Z", "0000-01-01T00:00:00Z",
                "9999-12-31 0000-01-01", "9223372036854775807ns", "-9223372036854775808ns", "9223372036854775807ns", "9999-12-31T01:00:00Z", "3600s",
                "Some(9999-12-31T23:59:59Z) None None",
            ),
            main(
                """
                val never = Date(9999, 12, 31).at(Time(0, 0), "UTC")
                val first = Date(0, 1, 1).at(Time(0, 0), "UTC")
                println("${'$'}{never} ${'$'}{never > Clock.now()}")
                println(Date(9999, 12, 31).at(Time(23, 0), "America/New_York").toString)
                println(Date(0, 1, 1).at(Time(0, 0), "Asia/Tokyo").toString)
                println((never + 100.hours).toString)
                println((first - 1.second).toString)
                println("${'$'}{(never + 23.hours).toDate("Asia/Tokyo")} ${'$'}{first.toDate("America/New_York")}")
                println((never - first).toString)
                println((first - never).toString)
                println(never.sinceEpoch.toString)
                println((never + 1.hour).toString)
                println((never + 1.hour - never).toString)
                println("${'$'}{"9999-12-31T23:59:59Z".toInstant} ${'$'}{"9999-12-31T23:59:59-01:00".toInstant} ${'$'}{"0000-01-01T00:00:00+01:00".toInstant}")
                """,
            ),
        )
        for (x in listOf("-62167219201", "253402300800", "0, 1000000000", "0, -1")) assertTrue("an instant from the year 0 to 9999" in oneError("Instant($x)"), x)
    }

    @Test
    fun `far instants are as far apart as Java says`() {
        val random = Random(7)
        val ends = listOf(-62167219200, 253402300799, 0L, 9_000_000_000, 9_223_372_036, 9_223_372_037, -9_223_372_037)
        val cases = List(80) { List(2) { (if (random.nextBoolean()) ends.random(random) else random.nextLong(-62167219200, 253402300800)) to random.nextLong(0, 1_000_000_000) } }
        val exact = cases.map { (a, b) -> (java.math.BigInteger.valueOf(a.first - b.first) * java.math.BigInteger.valueOf(1_000_000_000) + java.math.BigInteger.valueOf(a.second - b.second)) }
        assertEquals(
            exact.joinToString("\n") { it.coerceIn(java.math.BigInteger.valueOf(Long.MIN_VALUE), java.math.BigInteger.valueOf(Long.MAX_VALUE)).toLong().let { n -> "true ${n / 1_000_000}" } },
            main(
                cases.joinToString("\n") { (a, b) -> "show(Instant(${a.first}, ${a.second}), Instant(${b.first}, ${b.second}))" },
                // Where it is not the longest one, adding it gives the first one back.
                "fun show(a: Instant, b: Instant) = { val d = a - b; println(\"\${b + d == a || d.toHours.toString.replace(\"-\", \"\") == \"2562047\"} \${d.toMillis}\") }",
            ),
        )
    }

    @Test
    fun `instants and durations`() {
        assertEquals(
            lines("1970-01-01T02:00:00Z", "1969-12-31T23:59:00Z", "3600s", "-3600s", "2 1970-01-01T00:00:03Z"),
            main(
                """
                val i = Instant(0)
                println((i + 2.hours).toString)
                println((i - 1.minute).toString)
                println((i + 1.hour - i).toString)
                println((i - (i + 1.hour)).toString)
                println("${'$'}{(7300.seconds).toHours} ${'$'}{later(i)}")
                """,
                "fun later(i: Instant) = i + 1.second + 2.seconds + since(i)\nfun since(i: Instant) = i - Instant(0)",
            ),
        )
        assertEquals("'+' takes an Instant and a Duration, but found Instant and Int", oneError("Instant(0) + 3"))
        assertEquals("'+' takes an Instant and a Duration, but found Instant and Instant", oneError("Instant(0) + Instant(0)"))
        assertEquals("'-' takes an Instant and a Duration or another Instant, but found Instant and Int", oneError("Instant(0) - 3"))
        assertTrue("Duration and Instant" in oneError("2.seconds + Instant(0)"))
        assertTrue("'*'" in oneError("Instant(0) * 2"))
    }

    // ---- Zones ----

    @Test
    fun zones() {
        assertEquals(
            lines(
                "2026-12-31 04:05:00", "2026-12-30 14:05:00", "2026-12-30 21:05:00", "2026-12-30T13:05:00Z", "true",
                // Clocks in Paris skip from 2 to 3 on March 29, and have the time from 2 to 3 twice on October 25.
                "2026-03-29T01:30:00Z 03:30:00", "2026-10-25T00:30:00Z", "[true, true, true, false, false]",
            ),
            main(
                """
                val i = Date(2026, 12, 30).at(Time(19, 5), "UTC")
                fun_(i, "Asia/Tokyo")
                fun_(i, "America/New_York")
                fun_(i, "+02:00")
                val paris = Date(2026, 12, 30).at(Time(14, 5), "Europe/Paris")
                println(paris.toString)
                println((paris.toDate("Europe/Paris").at(paris.toTime("Europe/Paris"), "Europe/Paris") == paris).toString)
                val skipped = Date(2026, 3, 29).at(Time(2, 30), "Europe/Paris")
                println("${'$'}{skipped} ${'$'}{skipped.toTime("Europe/Paris")}")
                println(Date(2026, 10, 25).at(Time(2, 30), "Europe/Paris").toString)
                println(["Europe/Paris", "UTC", "+02:00", "Paris", ""].map { z -> z.isTimeZone }.toString)
                """,
                "fun fun_(i: Instant, zone: String) = println(\"\${i.toDate(zone)} \${i.toTime(zone)}\")",
            ),
        )
        for (e in listOf("Clock.now().toDate(\"Paris\")", "Clock.now().toTime(\"Paris\")", "Date(2026, 1, 1).at(Time(0, 0), zone = \"Paris\")")) assertEquals("there is no time zone \"Paris\"", oneError(e))
        assertEquals("there is no time zone \"Paris\"", panic("val z = \"Par\" + \"is\"\nprintln(Clock.now().toDate(z).toString)"))
    }

    @Test
    fun `zones agree with Java`() {
        val random = Random(5)
        val cases = List(60) { Triple(random.nextLong(-5_000_000_000, 9_000_000_000), listOf("Asia/Kolkata", "America/Sao_Paulo", "Europe/London", "Pacific/Apia").random(random), it) }
        assertEquals(
            cases.joinToString("\n") { (s, z) ->
                val t = java.time.Instant.ofEpochSecond(s).atZone(ZoneId.of(z))
                "${t.toLocalDate()} ${t.toLocalTime().format(DateTimeFormatter.ISO_LOCAL_TIME)} ${t.dayOfWeek.name.lowercase()}"
            },
            main(cases.joinToString("\n") { (s, z) -> "show(Instant($s), \"$z\")" }, "fun show(i: Instant, z: String) = println(\"\${i.toDate(z)} \${i.toTime(z)} \${i.toDate(z).weekday.toString.toLower}\")"),
        )
        assertEquals("09:00:00", LocalTime.of(9, 0).format(DateTimeFormatter.ISO_LOCAL_TIME))
    }

    // ---- JSON ----

    private val stay = """
        record Stay(from: Date, to: Date, checkIn: Option[Time] = None, booked: List[Instant] = [])
          where from < to else EndsFirst
        type StayError = EndsFirst
    """

    @Test
    fun `in JSON they are texts`() {
        val json = "{\"from\":\"2026-12-30\",\"to\":\"2027-01-02\",\"checkIn\":\"14:05:00\",\"booked\":[\"2026-01-01T00:00:00Z\"]}"
        assertEquals(
            json + "\ntrue",
            main("println(told { twice(${literal(json)}.parseJson[Stay]) })", told + stay + "fun twice(s: Stay): String / {Fail[Invalid[Any]]} = \"\${s.toJson.toText}\\n\${s.toJson.to[Stay] == s}\""),
        )
    }

    @Test
    fun `wrong ones in JSON`() = assertEquals(
        lines(
            "from: expected a date such as 2026-12-30, found \"2026-02-30\"", "to: expected a date such as 2026-12-30, found 3",
            "checkIn: expected a time such as 14:05:00, found \"2 PM\"", "booked[1]: expected a time with its offset, such as 2026-12-30T14:05:00Z, found \"2026-01-01T00:00:00\"",
            "EndsFirst",
        ),
        prints(
            literal("{\"from\":\"2026-02-30\",\"to\":3,\"checkIn\":\"2 PM\",\"booked\":[\"2026-01-01T00:00:00Z\",\"2026-01-01T00:00:00\"]}") + ".parseJson[Stay]",
            literal("{\"from\":\"2026-02-03\",\"to\":\"2026-02-03\",\"booked\":[]}") + ".parseJson[Stay]", decls = stay,
        ),
    )

    private fun literal(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    // ---- The clock ----

    @Test
    fun `a clock of its own`() = assertEquals(
        "2026-12-30 2026-12-30T00:00:05Z",
        main(
            "val at = Date(2026, 12, 30).at(Time(0, 0), \"UTC\")\nprintln(handle today() with Clock { now() -> resume(at + 5.seconds); sleep(_) -> resume(()) })",
            "fun today(): String / {Clock} = \"\${Clock.now().toDate(\"UTC\")} \${Clock.now()}\"",
        ),
    )
}

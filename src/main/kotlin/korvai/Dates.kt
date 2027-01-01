package korvai

import java.time.DateTimeException
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.time.Instant as JavaInstant

/** The prelude's `Date`, `Time` and `Instant`, over those of the JDK. */
class Dates(private val library: Library) {
    // What would be before the first or after the last one is that one, as for durations. All years with four digits are there.
    private fun date(d: LocalDate) = made(d.coerceIn(FIRST, LAST))

    private fun made(d: LocalDate) = library.data("Date", d.year.toLong(), d.monthValue.toLong(), d.dayOfMonth.toLong())
    private fun made(t: LocalTime) = library.data("Time", t.hour.toLong(), t.minute.toLong(), t.second.toLong(), t.nano.toLong())
    private fun made(i: JavaInstant) = library.data("Instant", i.epochSecond, i.nano.toLong())

    /** [by] is limited to what is more than all days that there are, as Java has an end too. */
    private fun moved(a: Array<Any?>, pos: Pos, to: LocalDate.(Long) -> LocalDate) = date(java(a[0]).to(int(a[1], pos).coerceIn(-ALL_DAYS, ALL_DAYS)))

    private fun zone(name: String, pos: Pos) = zone(name) ?: throw Panic(noZone(name), pos)

    /** [text] as the prelude's type [type], in the form of ISO 8601, or null. */
    fun read(type: String, text: String): DataV? = try {
        when (type) {
            "Date" -> read(text, ISO)
            "Time" -> if (TIME.matches(text)) made(LocalTime.parse(text)) else null
            else -> if (INSTANT.matches(text)) OffsetDateTime.parse(text).toInstant().takeIf { it.epochSecond in SECONDS }?.let(::made) else null
        }
    } catch (_: DateTimeException) {
        null
    }

    private fun read(text: String, pattern: DatePattern): DataV? =
        pattern.read(text)?.let { (y, m, d) -> if (isDate(y, m, d)) library.data("Date", y, m, d) else null }

    private fun pattern(text: String, reads: Boolean, pos: Pos) = try {
        DatePattern.of(text, reads)
    } catch (e: BadPattern) {
        throw Panic("the pattern ${brief(text, true)} makes no sense: ${e.message}", pos)
    }

    fun natives(): Map<String, Simple> = mapOf(
        "isDay" to Simple { a, pos -> isDate(int(a[0], pos), int(a[1], pos), int(a[2], pos)) },
        "String.toDate" to Simple { a, pos -> library.option(read(string(a[0], pos), pattern(string(a[1], pos), true, pos))) },
        "String.isDatePattern" to Simple { a, pos ->
            try {
                DatePattern.of(string(a[0], pos), true)
                true
            } catch (_: BadPattern) {
                false
            }
        },
        "String.toTime" to Simple { a, pos -> library.option(read("Time", string(a[0], pos))) },
        "String.toInstant" to Simple { a, pos -> library.option(read("Instant", string(a[0], pos))) },
        "String.isTimeZone" to Simple { a, pos -> zone(string(a[0], pos)) != null },
        "Date.format" to Simple { a, pos -> pattern(string(a[1], pos), false, pos).write(java(a[0])) },
        "Date.plusDays" to Simple { a, pos -> moved(a, pos, LocalDate::plusDays) },
        "Date.plusMonths" to Simple { a, pos -> moved(a, pos, LocalDate::plusMonths) },
        "Date.plusYears" to Simple { a, pos -> moved(a, pos, LocalDate::plusYears) },
        "Date.daysUntil" to Simple { a, _ -> ChronoUnit.DAYS.between(java(a[0]), java(a[1])) },
        "Date.weekday" to Simple { a, _ -> library.data(java(a[0]).dayOfWeek.name.let { it[0] + it.drop(1).lowercase() }) },
        "Date.at" to Simple { a, pos ->
            made(LocalDateTime.of(java(a[0]), time(a[1])).atZone(zone(string(a[2], pos), pos)).toInstant().coerceIn(START, END))
        },
        "Instant.sinceEpoch" to Simple { a, _ -> between(a[0] as DataV, made(JavaInstant.EPOCH)) },
        "Instant.toDate" to Simple { a, pos -> date(local(a[0], string(a[1], pos), pos).toLocalDate()) },
        "Instant.toTime" to Simple { a, pos -> made(local(a[0], string(a[1], pos), pos).toLocalTime()) },
    )

    private fun local(instant: Any?, zone: String, pos: Pos) = LocalDateTime.ofInstant(moment(instant), zone(zone, pos))

    companion object {
        private const val SECOND = 1_000_000_000L
        private const val NEAR = 9_000_000_000L
        private val YEARS = 0..9999
        private val FIRST = LocalDate.of(YEARS.first, 1, 1)
        private val LAST = LocalDate.of(YEARS.last, 12, 31)
        private const val ALL_DAYS = 4_000_000L
        private val START = FIRST.atStartOfDay().toInstant(ZoneOffset.UTC)
        private val END = LAST.atTime(LocalTime.MAX).toInstant(ZoneOffset.UTC)

        /** The same as in the rule of the prelude. */
        private val SECONDS = START.epochSecond..END.epochSecond
        private val ISO = DatePattern.of("yyyy-MM-dd", true)

        // The JDK would also take years of nine digits, and a time zone after the offset.
        private val TIME = TextPattern.of("\\d{2}:\\d{2}(:\\d{2}(\\.\\d{1,9})?)?")
        private val INSTANT = TextPattern.of("\\d{4}-\\d{2}-\\d{2}[Tt]\\d{2}:\\d{2}(:\\d{2}(\\.\\d{1,9})?)?([Zz]|[+-]\\d{2}:\\d{2})")

        fun noZone(name: String) = "there is no time zone ${brief(name, true)}"

        fun zone(name: String): ZoneId? = try {
            ZoneId.of(name)
        } catch (_: DateTimeException) {
            null
        }

        private fun isDate(y: Long, m: Long, d: Long) =
            y in YEARS && m in 1..12 && d in 1..YearMonth.of(y.toInt(), m.toInt()).lengthOfMonth()

        private fun DataV.int(i: Int) = (this[i] as Long).toInt()
        private fun java(d: Any?) = (d as DataV).let { LocalDate.of(it.int(0), it.int(1), it.int(2)) }
        private fun time(t: Any?) = (t as DataV).let { LocalTime.of(it.int(0), it.int(1), it.int(2), it.int(3)) }
        private fun moment(i: Any?) = (i as DataV).let { JavaInstant.ofEpochSecond(it[0] as Long, it[1] as Long) }

        /** False for a date or a time that breaks its rule, as one from another node can. */
        fun exists(v: DataV) = when (v.ctor.type) {
            "prelude.Date" -> isDate(v[0] as Long, v[1] as Long, v[2] as Long)
            "prelude.Time" -> v[0] as Long in 0..23 && v[1] as Long in 0..59 && v[2] as Long in 0..59 && v[3] as Long in 0..999_999_999
            "prelude.Instant" -> v[0] as Long in SECONDS && v[1] as Long in 0..999_999_999
            else -> true
        }

        /** What ISO 8601 has for [v], or null if that is none of these three types. A program can have types of its own with these names. */
        fun text(v: DataV): String? = when (v.ctor.type) {
            "prelude.Date" -> ISO.write(java(v))
            // The JDK leaves out seconds that are 0, and then a column of times has two forms.
            "prelude.Time" -> time(v).let { t -> t.toString().let { if (t.second == 0 && t.nano == 0) "$it:00" else it } }
            "prelude.Instant" -> moment(v).toString()
            else -> null
        }

        /** [i] and [nanos] later. */
        fun later(i: DataV, nanos: Long): DataV =
            moment(i).plusNanos(nanos).coerceIn(START, END).let { i.ctor.make(arrayOf(it.epochSecond, it.nano.toLong())) }

        /** From [r] to [l]. */
        fun between(l: DataV, r: DataV): DurationV {
            val seconds = l[0] as Long - r[0] as Long
            val nanos = l[1] as Long - r[1] as Long
            // Far from the ends, so that this cannot get past them.
            if (seconds in -NEAR..NEAR) return DurationV(seconds * SECOND + nanos)
            return try {
                DurationV(Duration.ofSeconds(seconds, nanos).toNanos())
            } catch (_: ArithmeticException) {
                DurationV(if (seconds < 0) Long.MIN_VALUE else Long.MAX_VALUE)
            }
        }
    }
}

/** A form of dates such as `MM/dd/yyyy`. It has numbers only, as the names of months and days need a language. */
class DatePattern private constructor(source: String, reads: Boolean) {
    /** One of [FIELDS], or text. */
    private val parts = ArrayList<String>()

    init {
        var i = 0
        while (i < source.length) {
            val c = source[i]
            var end = i + 1
            if (c.isLetter()) while (end < source.length && source[end] == c) end++
            val part = source.substring(i, end)
            if (c.isLetter() && part !in FIELDS) throw BadPattern(
                if (part == "mm" || part == "m") "$part is not the month; that is MM" else "there is no $part, only yyyy, MM, M, dd and d",
            )
            if (part in FIELDS && parts.lastOrNull().let { it == "M" || it == "d" }) throw BadPattern("after ${parts.last()} comes another number, so nobody knows where it ends; write ${parts.last().repeat(2)}")
            parts += part
            i = end
        }
        if (reads) for (f in "yMd") {
            val n = parts.count { it in FIELDS && it[0] == f }
            val name = if (f == 'y') "year" else if (f == 'M') "month" else "day"
            if (n != 1) throw BadPattern(if (n == 0) "it has no $name" else "it has the $name $n times")
        }
    }

    fun write(d: LocalDate): String = parts.joinToString("") { p ->
        when (p) {
            "yyyy" -> d.year.toString().padStart(4, '0')
            "MM", "M" -> d.monthValue.toString().padStart(p.length, '0')
            "dd", "d" -> d.dayOfMonth.toString().padStart(p.length, '0')
            else -> p
        }
    }

    /** Year, month and day, which may be no day that there is, or null if [text] has another form. */
    fun read(text: String): Triple<Long, Long, Long>? {
        val found = LongArray(3)
        var at = 0
        for (p in parts) {
            if (p !in FIELDS) {
                if (!text.startsWith(p, at)) return null
                at += p.length
                continue
            }
            val start = at
            while (at < text.length && at < start + maxOf(p.length, 2) && text[at] in '0'..'9') at++
            if (at < start + p.length) return null
            found["yMd".indexOf(p[0])] = text.substring(start, at).toLong()
        }
        return if (at == text.length) Triple(found[0], found[1], found[2]) else null
    }

    companion object {
        private val FIELDS = setOf("yyyy", "MM", "M", "dd", "d")

        /** Throws a [BadPattern] if [source] makes no sense, or has not all that is needed to read a date. */
        fun of(source: String, reads: Boolean) = DatePattern(source, reads)
    }
}

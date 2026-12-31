package korvai

import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.Instant as JavaInstant

/** The prelude's `Date`, `Time` and `Instant`, over those of the JDK. */
class Dates(private val library: Library) {
    private fun date(d: LocalDate, pos: Pos): DataV =
        if (d.year in YEARS) made(d) else throw Panic("date out of range: years go from ${YEARS.first} to ${YEARS.last}", pos)

    private fun made(d: LocalDate) = library.data("Date", d.year.toLong(), d.monthValue.toLong(), d.dayOfMonth.toLong())
    private fun made(t: LocalTime) = library.data("Time", t.hour.toLong(), t.minute.toLong(), t.second.toLong(), t.nano.toLong())
    private fun made(i: JavaInstant) = library.data("Instant", DurationV(Math.addExact(Math.multiplyExact(i.epochSecond, SECOND), i.nano.toLong())))

    private fun moved(pos: Pos, to: () -> LocalDate) = try {
        date(to(), pos)
    } catch (_: DateTimeException) {
        throw Panic("date out of range", pos)
    } catch (_: ArithmeticException) {
        throw Panic("date out of range", pos)
    }

    private fun zone(name: String, pos: Pos) = zone(name) ?: throw Panic(noZone(name), pos)

    /** [text] as the prelude's type [type], in the form of ISO 8601, or null. */
    fun read(type: String, text: String): DataV? = try {
        when (type) {
            "Date" -> read(text, ISO)
            "Time" -> if (TIME.matches(text)) made(LocalTime.parse(text)) else null
            else -> if (INSTANT.matches(text)) made(OffsetDateTime.parse(text).toInstant()) else null
        }
    } catch (_: DateTimeException) {
        null
    } catch (_: ArithmeticException) {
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
        "String.toTime" to Simple { a, pos -> library.option(read("Time", string(a[0], pos))) },
        "String.toInstant" to Simple { a, pos -> library.option(read("Instant", string(a[0], pos))) },
        "String.isTimeZone" to Simple { a, pos -> zone(string(a[0], pos)) != null },
        "Date.format" to Simple { a, pos -> pattern(string(a[1], pos), false, pos).write(java(a[0])) },
        "Date.plusDays" to Simple { a, pos -> moved(pos) { java(a[0]).plusDays(int(a[1], pos)) } },
        "Date.plusMonths" to Simple { a, pos -> moved(pos) { java(a[0]).plusMonths(int(a[1], pos)) } },
        "Date.plusYears" to Simple { a, pos -> moved(pos) { java(a[0]).plusYears(int(a[1], pos)) } },
        "Date.daysUntil" to Simple { a, _ -> ChronoUnit.DAYS.between(java(a[0]), java(a[1])) },
        "Date.weekday" to Simple { a, _ -> library.data(java(a[0]).dayOfWeek.name.let { it[0] + it.drop(1).lowercase() }) },
        "Date.at" to Simple { a, pos ->
            try {
                made(LocalDateTime.of(java(a[0]), time(a[1])).atZone(zone(string(a[2], pos), pos)).toInstant())
            } catch (_: ArithmeticException) {
                throw Panic(FAR, pos)
            }
        },
        "Instant.toDate" to Simple { a, pos -> date(local(a[0], string(a[1], pos), pos).toLocalDate(), pos) },
        "Instant.toTime" to Simple { a, pos -> made(local(a[0], string(a[1], pos), pos).toLocalTime()) },
    )

    private fun local(instant: Any?, zone: String, pos: Pos) = LocalDateTime.ofInstant(moment(instant), zone(zone, pos))

    companion object {
        private const val SECOND = 1_000_000_000L
        const val FAR = "instant out of range: they go from 1677 to 2262"
        private val YEARS = 0..9999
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
        private fun moment(i: Any?) = ((i as DataV)[0] as DurationV).nanos.let { JavaInstant.ofEpochSecond(Math.floorDiv(it, SECOND), Math.floorMod(it, SECOND)) }

        /** False for a date or a time that breaks its rule, as one from another node can. */
        fun exists(v: DataV) = when (v.ctor.type) {
            "prelude.Date" -> isDate(v[0] as Long, v[1] as Long, v[2] as Long)
            "prelude.Time" -> v[0] as Long in 0..23 && v[1] as Long in 0..59 && v[2] as Long in 0..59 && v[3] as Long in 0..999_999_999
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
        fun later(i: DataV, nanos: Long, pos: Pos): DataV = try {
            i.ctor.make(arrayOf(DurationV(Math.addExact((i[0] as DurationV).nanos, nanos))))
        } catch (_: ArithmeticException) {
            throw Panic(FAR, pos)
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

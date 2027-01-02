package korvai

import java.util.concurrent.ConcurrentHashMap
import korvai.rt.Fn
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toPersistentList

/** [s] as a JSON string. */
internal fun json(s: String) = buildString { quote(s) }

private fun StringBuilder.quote(s: String) {
    append('"')
    for ((i, c) in s.withIndex()) when {
        c == '"' || c == '\\' -> append('\\').append(c)
        c == '\n' -> append("\\n")
        // Half of a character would be lost on the way to bytes.
        c < ' ' || c.isHighSurrogate() && !(i + 1 < s.length && s[i + 1].isLowSurrogate()) || c.isLowSurrogate() && !(i > 0 && s[i - 1].isHighSurrogate()) ->
            append("\\u%04x".format(c.code))
        else -> append(c)
    }
    append('"')
}

/** A text that is not JSON, or not the JSON that was expected. Each of [problems] is where it is and a `RuleError`. */
class JsonProblems(val problems: List<Pair<String, Any?>>) : RuntimeException(null, null, false, false)

/** In the text of a [JsonShape] for what can fail, the name of the type comes after this. The [JsonShape] itself is no part of a program. */
const val OF = ";="

/** In place of its name, for the constructor that takes what has none of the other names. */
const val REST = "*"

/** In names for JSON, which can have any character, those that mean something in the text of a [JsonShape]. There each is a `%` and its number in here. */
const val SPECIAL = "%,:;*"

internal fun decoded(name: String) = if ('%' !in name) name else Regex("%(.)").replace(name) { SPECIAL[it.groupValues[1].toInt()].toString() }

/** Text, values of the prelude's type `Json`, and values of the types that a [JsonShape] describes. [constructor] finds one by its type and name. */
class Jsons(private val library: Library, private val constructor: (String, String) -> Ctor?) {
    private val nothing = library.data("JsonNull")

    // ---- Text ----

    fun parse(text: String): DataV = Reader(text).all()

    fun text(json: DataV, pos: Pos): String = StringBuilder().also { write(json, it, 0, pos) }.toString()

    private fun write(json: DataV, out: StringBuilder, depth: Int, pos: Pos) {
        if (depth > MAX_DEPTH) throw tooDeep(pos)
        when (json.ctor.name) {
            "JsonNull" -> out.append("null")
            "JsonText" -> out.quote(json[0] as String)
            "JsonDouble" -> (json[0] as Double).let { if (it.isFinite()) out.append(it) else throw Panic("JSON has no number for $it", pos) }
            "JsonList" -> {
                out.append('[')
                list(json[0]).forEachIndexed { i, x ->
                    if (i > 0) out.append(',')
                    write(x as DataV, out, depth + 1, pos)
                }
                out.append(']')
            }
            "JsonObject" -> {
                out.append('{')
                var first = true
                for ((k, x) in map(json[0])) {
                    if (!first) out.append(',')
                    first = false
                    out.quote(k as String)
                    out.append(':')
                    write(x as DataV, out, depth + 1, pos)
                }
                out.append('}')
            }
            else -> out.append(json[0])
        }
    }

    /** By RFC 8259, and nothing more than that, but for a mark at the start that some editors leave there. */
    private inner class Reader(private val text: String) {
        private var i = if (text.startsWith('\uFEFF')) 1 else 0

        fun all(): DataV {
            val v = value(0)
            blank()
            if (i < text.length) fail("expected the end, found ${next()}")
            return v
        }

        private fun fail(message: String, at: Int = i): Nothing {
            val before = text.substring(0, at)
            throw JsonProblems(listOf("line ${before.count { it == '\n' } + 1}, column ${at - before.lastIndexOf('\n')}" to library.data("Unreadable", message)))
        }

        private fun next() = if (i == text.length) "the end of the text" else "'${text.substring(i, text.offsetByCodePoints(i, 1))}'"

        private fun blank() {
            while (i < text.length && (text[i] == ' ' || text[i] == '\n' || text[i] == '\r' || text[i] == '\t')) i++
        }

        private fun has(c: Char): Boolean {
            blank()
            return (i < text.length && text[i] == c).also { if (it) i++ }
        }

        private fun expect(c: Char, or: String = "") {
            if (!has(c)) fail("expected '$c'$or, found ${next()}")
        }

        private fun value(depth: Int): DataV {
            blank()
            if (depth > MAX_DEPTH) fail(DEEP)
            val c = if (i < text.length) text[i] else ' '
            return when {
                c == '{' -> obj(depth)
                c == '[' -> array(depth)
                c == '"' -> library.data("JsonText", string())
                c == '-' || c in '0'..'9' -> number()
                word("null") -> nothing
                word("true") -> library.data("JsonBool", true)
                word("false") -> library.data("JsonBool", false)
                else -> fail("expected a value, found ${next()}")
            }
        }

        private fun word(w: String) = text.startsWith(w, i).also { if (it) i += w.length }

        private fun array(depth: Int): DataV {
            i++
            val items = ArrayList<Any?>()
            if (!has(']')) {
                do items += value(depth + 1) while (has(','))
                expect(']', " or ','")
            }
            return library.data("JsonList", items.toPersistentList())
        }

        private fun obj(depth: Int): DataV {
            i++
            val fields = persistentMapOf<Any?, Any?>().builder()
            if (!has('}')) {
                do {
                    blank()
                    if (i == text.length || text[i] != '"') fail("expected a name in quotes, found ${next()}")
                    val name = string()
                    expect(':')
                    fields[name] = value(depth + 1)
                } while (has(','))
                expect('}', " or ','")
            }
            return library.data("JsonObject", fields.build())
        }

        private fun string(): String {
            val start = i++
            val out = StringBuilder()
            while (true) {
                if (i == text.length) fail("this string has no end", start)
                val c = text[i]
                when {
                    c == '"' -> return out.toString().also { i++ }
                    c < ' ' -> fail("a string cannot have ${if (c == '\n') "a line break" else "the character \\u%04x".format(c.code)} in it; write it as an escape")
                    c != '\\' -> { out.append(c); i++ }
                    else -> escape(out)
                }
            }
        }

        private fun escape(out: StringBuilder) {
            val c = text.getOrNull(i + 1)
            val at = "\"\\/bfnrt".indexOf(c ?: ' ')
            if (at >= 0) {
                out.append("\"\\/\b\u000C\n\r\t"[at])
                i += 2
                return
            }
            val digits = if (c == 'u' && i + 6 <= text.length) text.substring(i + 2, i + 6) else ""
            if (digits.length != 4 || digits.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) fail("this is no escape that JSON has")
            out.append(digits.toInt(16).toChar())
            i += 6
        }

        private fun number(): DataV {
            val start = i
            fun digits() {
                val from = i
                while (i < text.length && text[i] in '0'..'9') i++
                if (i == from) fail("expected a digit, found ${next()}")
            }
            if (text[i] == '-') i++
            val first = i
            digits()
            if (text[first] == '0' && i > first + 1) fail("a number cannot start with 0", first)
            val whole = i
            if (i < text.length && text[i] == '.') { i++; digits() }
            if (i < text.length && text[i] in "eE") {
                i++
                if (i < text.length && text[i] in "+-") i++
                digits()
            }
            val s = text.substring(start, i)
            if (i == whole) s.toLongOrNull()?.let { return library.data("JsonInt", it) }
            val d = s.toDouble()
            if (d.isInfinite()) fail("this number is too large", start)
            return library.data("JsonDouble", oneZero(d))
        }
    }

    // ---- Values ----

    private sealed interface Shape
    private enum class Plain(val shown: String) : Shape { INT("Int"), DOUBLE("Double"), STRING("String"), BOOLEAN("Boolean"), JSON("Json") }
    /** One of the prelude's types that are a text in JSON. */
    private enum class Dated(val type: String, val shown: String) : Shape { DATE("Date", "a date such as 2026-12-30"), TIME("Time", "a time such as 14:05:00"), INSTANT("Instant", "a time with its offset, such as 2026-12-30T14:05:00Z") }
    private class ListOf(val item: Shape) : Shape
    private class MapOf(val value: Shape) : Shape
    private class OptionOf(val value: Shape) : Shape
    /** What the [Description.gaps] have under this number. */
    private class Gap(val number: Int) : Shape
    private class Record(val ctor: Ctor, val isValue: Boolean, val check: Int?) : Shape {
        lateinit var names: List<String>
        lateinit var fields: List<Shape>
    }
    /** One of several constructors, which is in the field [tag]. If not [isObject], those without fields are only their names. */
    private class OneOf(val tag: String, val isObject: Boolean) : Shape {
        lateinit var ctors: Map<String, Record>
        /** For JSON whose name is none of these. */
        var rest: Ctor? = null
        private val names by lazy { HashMap<Ctor, String>().also { for ((name, c) in ctors) it[c.ctor] = name } }

        fun name(c: Ctor) = names.getValue(c)

        val expected by lazy {
            val shown = ctors.keys.take(if (ctors.size > MAX_NAMES) MAX_NAMES - 1 else MAX_NAMES)
            val last = if (shown.size < ctors.size) "one of ${ctors.size - shown.size} more" else shown.lastOrNull() ?: "another name"
            (if (shown.size < ctors.size) shown else shown.dropLast(1)).joinToString(", ").let { if (it == "") last else "$it or $last" }
        }
    }

    /**
     * How a type is in JSON: the [text] of its [JsonShape], the functions that check the types with rules in it, and if it is used in a
     * function with `[A: Json]`, what that got for the type parameters in there. Then [pieces] are those of its name, as [Described] has
     * them. The text is the same in each call and only the [gaps] differ, so few shapes are kept, however large such types get.
     */
    class Description(internal val text: String, internal val checks: List<*>, pieces: List<*> = emptyList<Any>(), gaps: List<*> = emptyList<Any>()) : Opaque {
        internal val gaps = gaps.map(::description)
        private val pieces = pieces.ifEmpty { listOf(text.substringAfter(OF)) }

        /** What the type is called in an `Invalid`. This can be deep, as a function can call itself with a `List[A]` many times. */
        val name get() = buildString {
            val todo = ArrayList<Pair<Any?, Description>>()
            fun add(d: Description) = d.pieces.asReversed().forEach { todo += it to d }
            add(this@Description)
            while (todo.isNotEmpty()) todo.removeLast().let { (piece, d) -> if (piece is Long) add(d.gaps[piece.toInt()]) else append(piece) }
        }
        override val shown get() = "<JSON>"
        override val typeName get() = "a description of JSON"
    }

    /** By their texts, which are all constants of the program. */
    private val shapes = ConcurrentHashMap<String, Shape>()

    private fun shape(d: Description) = shape(d.text)

    /** Makes sense of what [JsonShape.of] gives. */
    private fun shape(text: String): Shape = shapes[text] ?: run {
        val parts = text.substringBefore(OF).split(';').map { it.split(',') }
        val records = parts.drop(1).map { (type, name, kind) ->
            if (kind == "u" || kind == "U") OneOf(decoded(name), kind == "U")
            else Record(constructor(type, name)!!, kind[0] == 'v', kind.drop(1).toIntOrNull())
        }
        fun shape(code: String): Shape = when (code[0]) {
            'i' -> Plain.INT
            'd' -> Plain.DOUBLE
            's' -> Plain.STRING
            'b' -> Plain.BOOLEAN
            'j' -> Plain.JSON
            'D' -> Dated.DATE
            'T' -> Dated.TIME
            'I' -> Dated.INSTANT
            'l' -> ListOf(shape(code.drop(1)))
            'm' -> MapOf(shape(code.drop(1)))
            'o' -> OptionOf(shape(code.drop(1)))
            '?' -> Gap(code.substring(1, code.length - 1).toInt())
            else -> records[code.substring(1, code.length - 1).toInt()]
        }
        for ((r, p) in records.zip(parts.drop(1))) {
            val fields = p.drop(3).map { it.split(':') }
            when (r) {
                is Record -> {
                    r.names = fields.map { decoded(it[0]) }
                    r.fields = fields.map { shape(it[1]) }
                }
                is OneOf -> {
                    val (rest, known) = fields.partition { it[0] == REST }
                    r.ctors = known.associate { decoded(it[0]) to shape(it[1]) as Record }
                    r.rest = rest.firstOrNull()?.let { (shape(it[1]) as Record).ctor }
                }
                else -> error("unreachable")
            }
        }
        shape(parts[0][0]).also { shapes[text] = it }
    }

    /** Makes the value that [json] stands for, but does not know yet whether that is good if there are types with rules in it. */
    fun read(json: DataV, shape: Description): Reading = read(json, shape, Reading(false))

    /** The same for a record that is made from texts, whose [JsonShape.ofTexts] is [shape]. */
    fun readTexts(texts: Map<*, *>, shape: Description): Reading = read(obj(texts.map { (k, v) -> k to library.data("JsonText", v) }), shape, Reading(true))

    private fun read(json: DataV, shape: Description, to: Reading): Reading = to.also {
        try {
            it.start(read(json, shape(shape), shape, null, 0, it))
        } catch (e: Enough) {
            // What comes after this many problems does not matter, but the rules before them do.
        }
    }

    /** There are [MAX_PROBLEMS] already. */
    private object Enough : RuntimeException(null, null, false, false) {
        private fun readResolve(): Any = Enough
    }

    /** Finds out what is wrong with a value. Problems are in the order of the JSON, so they wait until the rules before them have been asked. */
    class Reading(internal val fromTexts: Boolean) {
        /** A record whose rules are still to be asked. [from] is the first of the [steps] that are about something in it. */
        private class Ask(val check: Fn, val record: DataV, val at: Place?, val from: Int)

        /** Of type [Ask], or a problem. */
        private val steps = ArrayList<Any>()

        /** How many problems there were before each step. */
        private val before = ArrayList<Int>()
        private val problems = ArrayList<Pair<String, Any?>>()
        internal var found = 0
            private set
        private var value: Any? = null
        private var ask: Ask? = null

        val step get() = steps.size
        val check get() = ask!!.check
        val record get() = ask!!.record
        val isDone get() = steps.none { it is Ask }

        internal fun start(v: Any?) {
            value = v
        }

        internal fun wrong(at: Place?, error: DataV) {
            steps += at?.toString().orEmpty() to error
            if (++found == MAX_PROBLEMS) throw Enough
        }

        internal fun ask(check: Fn, record: DataV, at: Place?, from: Int) {
            steps += Ask(check, record, at, from)
        }

        /** Goes on to the next record to ask about. One with a problem inside is not asked, as its rules count on what is in there. */
        fun next(): Boolean {
            while (before.size < steps.size && problems.size < MAX_PROBLEMS) {
                before += problems.size
                when (val s = steps[before.size - 1]) {
                    is Ask -> if (before[s.from] == problems.size) {
                        ask = s
                        return true
                    }
                    else -> @Suppress("UNCHECKED_CAST") problems.add(s as Pair<String, Any?>)
                }
            }
            return false
        }

        /** The record that was asked last breaks a rule. */
        fun problem(error: Any?) {
            if (problems.size < MAX_PROBLEMS) problems += ask!!.at?.toString().orEmpty() to error
        }

        /** Throws [JsonProblems] if there are any. */
        fun value(): Any? {
            while (next()) error("there are rules that nobody has asked")
            if (problems.isNotEmpty()) throw JsonProblems(problems)
            return value
        }
    }

    /** Where a value is, innermost first. */
    internal class Place(val around: Place?, val step: Any) {
        override fun toString() = generateSequence(this) { it.around }.toList().asReversed().joinToString("") {
            val s = it.step
            if (s is Int) "[$s]" else if (NAME.matches(s as String)) ".$s" else "[${json(s)}]"
        }.removePrefix(".")
    }

    /** Goes on after a problem, to find the others too. What it gives then is of no use. */
    private fun read(json: DataV, shape: Shape, of: Description, at: Place?, depth: Int, to: Reading): Any? {
        if (shape is Gap) return of.gaps[shape.number].let { read(json, shape(it), it, at, depth, to) }
        val kind = json.ctor.name
        val from = to.step
        fun problem(error: DataV, where: Place? = at): Any? {
            to.wrong(where, error)
            return null
        }
        fun wrong(expected: String) = problem(library.data("Expected", expected, found(json)))
        if (depth > MAX_DEPTH) return problem(library.data("Unreadable", DEEP))
        if (to.fromTexts && kind == "JsonText") {
            val text = json[0] as String
            when (shape) {
                Plain.INT -> return whole(text) ?: wrong("Int")
                Plain.DOUBLE -> return decimal(text) ?: wrong("Double")
                Plain.BOOLEAN -> return text.toBooleanStrictOrNull() ?: wrong("true or false")
                // What somebody left out is an empty cell or field.
                is OptionOf -> if (text == "") return library.none
                else -> {}
            }
        }
        return when (shape) {
            is Gap -> error("unreachable")
            Plain.JSON -> json
            Plain.INT -> if (kind == "JsonInt") json[0] else wrong("Int")
            Plain.DOUBLE -> if (kind == "JsonInt") (json[0] as Long).toDouble() else if (kind == "JsonDouble") json[0] else wrong("Double")
            Plain.STRING -> if (kind == "JsonText") json[0] else wrong("String")
            Plain.BOOLEAN -> if (kind == "JsonBool") json[0] else wrong("Boolean")
            is Dated -> (if (kind == "JsonText") library.dates.read(shape.type, json[0] as String) else null) ?: wrong(shape.shown)
            is ListOf -> if (kind != "JsonList") wrong("a list")
            else list(json[0]).mapIndexed { i, x -> read(x as DataV, shape.item, of, Place(at, i), depth + 1, to) }.toPersistentList()
            is MapOf -> if (kind != "JsonObject") wrong("an object") else {
                val all = persistentMapOf<Any?, Any?>().builder()
                for ((k, x) in map(json[0])) all[k] = read(x as DataV, shape.value, of, Place(at, k as String), depth + 1, to)
                all.build()
            }
            is OneOf -> {
                val isName = kind == "JsonText"
                val tag = if (isName) json else if (kind == "JsonObject") map(json[0])[shape.tag] as DataV? else return wrong(shape.expected)
                val place = if (isName) at else Place(at, shape.tag)
                if (tag == null) return problem(library.data("MissingField"), place)
                val name = if (tag.ctor.name == "JsonText") tag[0] as String else null
                val c = shape.ctors[name]
                val rest = shape.rest
                if (c != null) read(if (isName) obj(emptyList()) else json, c, of, at, depth, to)
                else if (name != null && rest != null) DataV(rest, arrayOf(json))
                else problem(library.data("Expected", shape.expected, found(tag)), place)
            }
            is OptionOf -> if (kind == "JsonNull") library.none else library.some(read(json, shape.value, of, at, depth, to))
            is Record -> if (shape.isValue) made(shape, to) { arrayOf(read(json, shape.fields[0], of, at, depth + 1, to)) }?.also { shape.check?.let { c -> to.ask(of.checks[c] as Fn, it, at, from) } }
            else if (kind != "JsonObject") wrong("an object for ${shape.ctor.name}") else {
                val fields: PersistentMap<Any?, Any?> = map(json[0])
                made(shape, to) { Array(shape.names.size) { i ->
                    val name = shape.names[i]
                    val s = shape.fields[i]
                    val x = fields[name] as DataV?
                    if (x != null) read(x, s, of, Place(at, name), depth + 1, to)
                    else if (isOption(s, of)) library.none
                    else problem(library.data("MissingField"), Place(at, name))
                } }?.also { shape.check?.let { c -> to.ask(of.checks[c] as Fn, it, at, from) } }
            }
        }
    }

    /** Whether a field of this can be missing. */
    private fun isOption(shape: Shape, of: Description): Boolean =
        if (shape is Gap) of.gaps[shape.number].let { isOption(shape(it), it) } else shape is OptionOf

    /** Null if there is a problem in its [fields], as one that has an `Int` cannot be made without it. */
    private inline fun made(shape: Record, to: Reading, fields: () -> Array<Any?>): DataV? {
        val before = to.found
        val values = fields()
        return if (to.found == before) DataV(shape.ctor, values) else null
    }

    private fun found(json: DataV) = when (json.ctor.name) {
        "JsonNull" -> "null"
        "JsonList" -> "a list"
        "JsonObject" -> "an object"
        "JsonText" -> json(json[0] as String).let { if (it.length <= MAX_SHOWN) it else it.take(MAX_SHOWN) + "..." }
        else -> json[0].toString()
    }

    /** The JSON for [v]. */
    fun json(v: Any?, shape: Description, pos: Pos): DataV = json(v, shape(shape), shape, 0, pos)

    private fun json(v: Any?, shape: Shape, of: Description, depth: Int, pos: Pos): DataV {
        if (shape is Gap) return of.gaps[shape.number].let { json(v, shape(it), it, depth, pos) }
        if (depth > MAX_DEPTH) throw tooDeep(pos)
        return when (shape) {
            is Gap -> error("unreachable")
            Plain.JSON -> v as DataV
            Plain.INT -> library.data("JsonInt", v)
            Plain.DOUBLE -> library.data("JsonDouble", v)
            Plain.STRING -> library.data("JsonText", v)
            Plain.BOOLEAN -> library.data("JsonBool", v)
            is Dated -> library.data("JsonText", Dates.text(v as DataV))
            is ListOf -> library.data("JsonList", list(v).map { json(it, shape.item, of, depth + 1, pos) }.toPersistentList())
            is MapOf -> obj(map(v).entries.map { (k, x) -> k to json(x, shape.value, of, depth + 1, pos) })
            is OptionOf -> (v as DataV).let { if (it.size == 0) nothing else json(it[0], shape.value, of, depth, pos) }
            is Record -> if (shape.isValue) json((v as DataV)[0], shape.fields[0], of, depth + 1, pos) else obj(fields(v as DataV, shape, of, depth, pos))
            is OneOf -> {
                val c = (v as DataV).ctor
                if (c == shape.rest) return (v[0] as DataV).also { rest(it, c, shape, pos) }
                val name = library.data("JsonText", shape.name(c))
                if (v.size == 0 && !shape.isObject) name else obj(listOf(shape.tag to name) + fields(v, shape.ctors.getValue(shape.name(c)), of, depth, pos))
            }
        }
    }

    /** Panics if [json] would not be read as [c] again, which takes only names that are not known. */
    private fun rest(json: DataV, c: Ctor, shape: OneOf, pos: Pos) {
        val name = if (json.ctor.name == "JsonObject") map(json[0])[shape.tag] as DataV? else json
        if (name?.ctor?.name != "JsonText") throw Panic("${c.name} can only be written with a name, as a text or in the field ${json(shape.tag)} of an object", pos)
        shape.ctors[name[0]]?.let { throw Panic("${c.name} with the name ${json(name[0] as String)} would be read as ${it.ctor.name}", pos) }
    }

    private fun fields(v: DataV, shape: Record, of: Description, depth: Int, pos: Pos): List<Pair<String, DataV>> = shape.names.indices.mapNotNull { i ->
        val s = shape.fields[i]
        if (isOption(s, of) && (v[i] as DataV).size == 0) null else shape.names[i] to json(v[i], s, of, depth + 1, pos)
    }

    private fun obj(fields: List<Pair<Any?, DataV>>): DataV =
        library.data("JsonObject", persistentMapOf<Any?, Any?>().builder().also { b -> fields.forEach { (k, x) -> b[k] = x } }.build())

    private fun tooDeep(pos: Pos) = Panic("this is $DEEP", pos)

    companion object {
        /** What one of the arguments with a [Description] is. If it is only a text, nothing in it has checks. */
        fun description(x: Any?): Description = x as? Description ?: Description(x as String, emptyList<Fn>())

        /** So that nobody can send a text that uses up the stack. */
        const val MAX_DEPTH = 1_000
        const val DEEP = "nested too deeply for JSON"
        const val MAX_SHOWN = 50
        const val MAX_PROBLEMS = 20

        /** How many constructors a problem names. */
        private const val MAX_NAMES = 10
        val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
    }
}

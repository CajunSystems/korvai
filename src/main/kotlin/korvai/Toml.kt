package korvai

/** What a [Toml] file has, with where it is. */
sealed class TomlValue {
    abstract val pos: Pos
    abstract val kind: String

    /** Where it ends in the text, whose lines end with one character each. A table with a header of its own has no such place. */
    internal var end = -1

    class Text(val text: String, override val pos: Pos) : TomlValue() { override val kind get() = "a text" }
    class Bool(val on: Boolean, override val pos: Pos) : TomlValue() { override val kind get() = "$on" }
    class Items(val items: List<TomlValue>, override val pos: Pos) : TomlValue() { override val kind get() = "a list" }

    class Table(override var pos: Pos) : TomlValue() {
        /** In the order of the file, each with where its name is. */
        val entries = LinkedHashMap<String, Pair<Pos, TomlValue>>()

        internal var made = Made.ON_THE_WAY
        override val kind get() = "a table"
    }
}

/** How a table got into the file, which says what can still be added to it. */
internal enum class Made {
    /** As the first part of `[libraries.csv]`. It can still get a header of its own. */
    ON_THE_WAY,
    /** With a header, and complete when the next one comes, but for tables inside. */
    HEADER,
    /** As the first part of `csv.folder = `. It gets more that way from the same table only. */
    DOTS,
    /** As `{ }`, where all of it is. */
    BRACES,
}

/**
 * Reads the part of TOML that a manifest needs: tables, also as `{ }`, lists, texts on one line, `true` and `false`. All else, such as numbers and
 * dates, is an error that says so, and never read as something different. What it takes means the same to every other reader of TOML.
 */
class Toml private constructor(private val file: String, text: String) {
    private val src = text.removePrefix("\uFEFF").replace("\r\n", "\n")
    private var i = 0
    private var line = 1
    private var start = 0

    private val pos get() = Pos(file, line, i - start + 1)
    private val c get() = src.getOrElse(i) { END }

    private fun fail(msg: String, fix: String? = null, at: Pos = pos): Nothing = throw KorvaiError(at, msg, fix)
    private fun found() = when (c) { END -> "the end of the file"; '\n' -> "the end of the line"; in '\u0001'..'\u001F' -> "a control character"; else -> "'${Character.toString(src.codePointAt(i))}'" }

    private fun next(): Char = c.also {
        i++
        if (it == '\n') {
            line++
            start = i
        }
    }

    private fun accept(x: Char) = (c == x && i < src.length).also { if (it) next() }
    private fun expect(x: Char, after: String) { if (!accept(x)) fail("expected '$x' after $after, but found ${found()}") }
    private fun blanks() { while (c == ' ' || c == '\t') next() }

    /** Also line ends and comments, where they mean nothing. */
    private fun gap() {
        while (true) {
            blanks()
            if (c == '#') comment() else if (c != '\n') return else next()
        }
    }

    private fun comment() {
        while (c != '\n' && i < src.length) {
            if (c.isISOControl() && c != '\t') fail("there is a control character in this comment")
            next()
        }
    }

    private fun endOfLine(after: String) {
        blanks()
        if (c == '#') comment()
        if (i < src.length && c != '\n') fail("expected the end of the line after $after, but found ${found()}")
    }

    private fun read(): TomlValue.Table {
        val root = TomlValue.Table(pos)
        var table = root
        while (true) {
            gap()
            if (i >= src.length) return root
            if (c == '[') {
                val at = pos
                next()
                if (c == '[') fail("a manifest has no lists of tables", "use one [ ]", at)
                blanks()
                val path = path("[")
                expect(']', "the name of a table")
                endOfLine("the name of a table")
                table = path.fold(root) { t, (name, p) -> inside(t, name, p).also { if (it.made == Made.BRACES) complete(name, it, p) } }
                if (table.made != Made.ON_THE_WAY) fail("[${path.joinToString(".") { it.first }}] is here twice", "put all of it in one place", at)
                table.made = Made.HEADER
                table.pos = at
            } else entry(table, "a value")
            if (i < src.length) next()
        }
    }

    /** The table [name] of [t], which is made if it is not there. */
    private fun inside(t: TomlValue.Table, name: String, at: Pos): TomlValue.Table {
        val (_, old) = t.entries.getOrPut(name) { at to TomlValue.Table(at) }
        return old as? TomlValue.Table ?: fail("'$name' has a value already, at line ${t.entries.getValue(name).first.line}, so nothing can be in it", at = at)
    }

    private fun complete(name: String, t: TomlValue.Table, at: Pos): Nothing = fail("'$name' is complete already, at line ${t.pos.line}", "put all of it in one place", at)

    private fun entry(table: TomlValue.Table, what: String) {
        val path = path(what)
        if (c != '=') fail("expected '=' after '${path.last().first}', but found ${found()}")
        next()
        blanks()
        val value = value()
        val to = path.dropLast(1).fold(table) { t, (name, p) -> 
            val new = name !in t.entries
            inside(t, name, p).also { if (new) it.made = Made.DOTS else if (it.made != Made.DOTS) complete(name, it, p) }
        }
        val (name, at) = path.last()
        to.entries.put(name, at to value)?.let { fail("'$name' is here twice, first at line ${it.first.line}", "take one of them out", at) }
        if (what == "a value") endOfLine("the value of '$name'")
    }

    /** Names with dots between them. */
    private fun path(after: String): List<Pair<String, Pos>> {
        val out = ArrayList<Pair<String, Pos>>()
        do {
            blanks()
            val at = pos
            val name = when {
                c == '"' || c == '\'' -> text()
                isBare(c) -> buildString { while (isBare(c)) append(next()) }
                else -> fail(if (after == "[") "expected the name of a table, but found ${found()}" else "expected a name, but found ${found()}")
            }
            out += name to at
            blanks()
        } while (accept('.'))
        return out
    }

    private fun isBare(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-'

    private fun value(): TomlValue = read(pos).also { it.end = i }

    private fun read(at: Pos): TomlValue {
        return when {
            c == '"' || c == '\'' -> TomlValue.Text(text(), at)
            accept('[') -> {
                val items = ArrayList<TomlValue>()
                gap()
                while (!accept(']')) {
                    items += value()
                    gap()
                    if (!accept(',') && c != ']') fail("expected ',' or ']' in this list, but found ${found()}")
                    gap()
                }
                TomlValue.Items(items, at)
            }
            accept('{') -> {
                val table = TomlValue.Table(at)
                blanks()
                if (!accept('}')) do {
                    blanks()
                    if (c == '}') fail("there is no value after this ','", "take the ',' out")
                    entry(table, "a part")
                    blanks()
                    if (c == '\n') fail("what starts with '{' has to end on the same line", "write it as a table of its own, such as [libraries.name]")
                    if (c != ',' && c != '}') fail("expected ',' or '}' here, but found ${found()}")
                } while (next() == ',')
                table.made = Made.BRACES
                table
            }
            else -> {
                val word = src.substring(i).takeWhile { isBare(it) || it == '.' || it == '+' || it == ':' }
                if (word == "true" || word == "false") return TomlValue.Bool(word == "true", at).also { i += word.length }
                if (word.isEmpty()) fail("expected a value, but found ${found()}")
                fail("'$word' is not a text, a list, a table, true or false", "put it in quotes: \"$word\"")
            }
        }
    }

    private fun text(): String {
        val at = pos
        val quote = next()
        if (c == quote && src.getOrNull(i + 1) == quote) fail("a manifest has no texts over several lines", "use one $quote", at)
        return buildString {
            while (!accept(quote)) {
                if (c == '\n' || i >= src.length) fail("this text has no end", "add a $quote", at)
                if (c.isISOControl() && c != '\t') fail("there is a control character in this text", "write it as \\u%04X".format(c.code).takeIf { quote == '"' })
                if (c != '\\' || quote == '\'') append(next()) else escape(this)
            }
        }
    }

    private fun escape(out: StringBuilder) {
        val at = pos
        next()
        if (c == '\n' || i >= src.length) fail("this text has no end", at = at)
        val x = next()
        val plain = "btnfr\"\\".indexOf(x)
        if (plain >= 0) out.append("\b\t\n\u000C\r\"\\"[plain])
        else if (x == 'u' || x == 'U') {
            val hex = src.substring(i).take(if (x == 'u') 4 else 8)
            val code = hex.takeIf { h -> h.length == (if (x == 'u') 4 else 8) && h.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } }?.toLongOrNull(16)
            if (code == null || code > 0x10FFFF || code in 0xD800..0xDFFF) fail("this is no character: \\$x$hex".substringBefore('\n'), at = at)
            out.appendCodePoint(code.toInt())
            i += hex.length
        } else fail("there is no '\\$x' in a text", "write \\\\ for a backslash, or put the text in ' '", at)
    }

    companion object {
        private const val END = '\u0000'

        /** Throws a [KorvaiError] for the first thing that is wrong. */
        fun read(file: String, text: String): TomlValue.Table = Toml(file, text).read()
    }
}

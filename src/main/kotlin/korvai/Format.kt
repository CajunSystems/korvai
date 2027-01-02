package korvai

/**
 * Lays out source code for `korvai fmt`. Where lines break is up to the author; this decides on the indentation, the
 * spaces in a line, blank lines, and the columns of `->` and of comments at the end of lines.
 *
 * It works on tokens, and since these stay the same, so does the program. [format] makes sure of that. Only parentheses are
 * added: around the head of an `if` or `match` with a function in braces, where a reader takes the first `{` for the body.
 */
object Format {
    private const val STEP = 2
    private const val COMMENT_GAP = 3

    private enum class Kind { TOP, GROUP, TYPE_ARGS, ROW, IMPORT, BLOCK, ARMS, EFFECT }

    /** What a bracket encloses, or the whole file. Its lines are at [base], and its end is at [outer]. */
    private class Frame(val kind: Kind, val outer: Int, val base: Int) {
        /** Where the statement or item starts that is being laid out. What follows its `=` or `->` on a new line is further in. */
        var item = base
            private set

        /** Where the first `with` of a `handle` is. The next ones are there too, however far in the one before them ends. */
        private var with: Int? = null

        fun begin() {
            item = base
            with = null
        }

        fun further() { item += STEP }

        fun with() { with?.let { item = it } ?: run { with = item } }

        /** Whether this is in a rule of a record that has a line of its own. */
        var rule = false

        /** What the next `{` in here is, if a word before it has said so. */
        var next: Kind? = null

        /** For the lines in here that begin with `with`, as [Line.arms]. */
        val parts = Any()

        /** Whether a `->` would end the parameters of the lambda that this may be. */
        var params = kind == Kind.BLOCK
    }

    /** One line. If it is a case of [arms], or a `with` like one, [arrow] is where its `->` is in [text], and [wide] whether it was moved to the right. */
    private class Line(val indent: Int, var text: String, val comment: String?, val arms: Any?, val arrow: Int, val wide: Boolean)

    /** Gives [source] in the standard layout. Throws a [KorvaiError] if it cannot be parsed. */
    fun format(file: String, source: String): String {
        val lexer = Lexer(file, source)
        val tokens = lexer.lex().let { read ->
            val parser = Parser(read)
            parser.imports()
            parser.program()
            inParentheses(read, parser.openHeads)
        }
        val out = lay(tokens, lexer.comments)
        val again = Lexer(file, out)
        val same = essence(again.lex()) == essence(tokens) && again.comments.map { it.text } == lexer.comments.map { it.text }
        if (!same) throw Panic("the layout of $file would change the program; this is a bug in korvai fmt, and the file is left as it was", null)
        return out
    }

    /** Puts each of the [heads] in parentheses, which are from a place in [tokens] to the one after their end. */
    private fun inParentheses(tokens: List<Token>, heads: Map<Int, Int>): List<Token> {
        if (heads.isEmpty()) return tokens
        val ends = heads.values.toSet()
        return tokens.flatMapIndexed { i, t ->
            buildList {
                if (i in ends) tokens[i - 1].pos.let { add(Token(T.SYMBOL, ")", it.copy(col = it.col + tokens[i - 1].text.length), false)) }
                if (i in heads) {
                    add(Token(T.SYMBOL, "(", t.pos, t.newlineBefore))
                    add(Token(t.type, t.text, t.pos, false, t.value))
                } else add(t)
            }
        }
    }

    /** What the parser sees. A line break before the first token means nothing. */
    private fun essence(tokens: List<Token>) = tokens.mapIndexed { i, t -> Triple(t.type, t.text, i > 0 && t.newlineBefore) }

    private fun lay(tokens: List<Token>, comments: List<Comment>): String {
        val code = tokens.filter { it.type != T.EOF }.groupBy { it.pos.line }
        val notes = comments.associateBy { it.pos.line }
        val lines = ArrayList<Line?>() // null is a blank line
        val waiting = ArrayList<Line?>() // comments, which are indented like the code after them
        val layout = Layout()
        var last = 0
        for (n in (code.keys + notes.keys).sorted()) {
            val row = code[n]
            val blank = last != 0 && n > last + 1 && !(waiting.isEmpty() && layout.opened) && !(row != null && isClose(row[0]))
            last = n
            if (blank) waiting += null
            if (row == null) {
                waiting += Line(0, "", notes.getValue(n).text, null, -1, false)
                continue
            }
            val inside = layout.inside
            val line = layout.line(row, notes[n]?.text)
            val at = if (isClose(row[0])) inside else line.indent
            waiting.mapTo(lines) { it?.run { Line(at, text, comment, null, -1, false) } }
            waiting.clear()
            lines += line
        }
        lines += waiting
        align(lines)
        return lines.joinToString("") { it?.text.orEmpty() + "\n" }
    }

    private fun isClose(t: Token) = t.type == T.SYMBOL && t.text in setOf(")", "]", "}")
    private fun isOpen(t: Token) = t.type == T.SYMBOL && t.text in setOf("(", "[", "{")

    /** Whether an operator after [t] would stand between two operands. */
    private fun endsOperand(t: Token) = when (t.type) {
        T.SYMBOL -> isClose(t)
        T.KEYWORD -> t.text == "true" || t.text == "false"
        else -> true
    }

    /** Goes over the tokens and keeps track of the brackets around them. */
    private class Layout {
        private val frames = ArrayList<Frame>().also { it += Frame(Kind.TOP, 0, 0) }
        private var prev: Token? = null

        /** Whether [prev] is a sign, as in `-1` or `!done`. */
        private var sign = false

        /** Whether [prev] is the `->` after the parameters of a lambda. */
        private var afterParams = false

        /** Whether nothing came yet in the innermost bracket. */
        val opened get() = prev?.let(::isOpen) ?: true

        /** The indentation of what is in the innermost bracket. */
        val inside get() = frames.last().base

        fun line(row: List<Token>, comment: String?): Line {
            val starts = startsItem(row[0])
            val indent = indent(row, starts)
            val frame = frames.last()
            // The `with` parts of a `handle` that are for errors look like cases.
            val arms: Any? = if (starts) frame.takeIf { it.kind == Kind.ARMS } else frame.parts.takeIf { row[0].text == "with" && row[0].type == T.KEYWORD && row.getOrNull(1)?.type == T.LOWER }
            val text = StringBuilder(" ".repeat(indent))
            var arrow = -1
            var wide = false
            for ((i, t) in row.withIndex()) {
                if (i > 0) {
                    if (arrow < 0 && t.text == "->" && t.type == T.SYMBOL && frames.last() === frame && arms != null) {
                        arrow = text.length + 1
                        wide = t.pos.col - row[i - 1].pos.col - row[i - 1].text.length > 1
                    }
                    if (spaced(t)) text.append(' ')
                }
                text.append(t.text)
                take(t, indent)
            }
            return Line(indent, text.toString(), comment, arms.takeIf { arrow >= 0 }, arrow, wide)
        }

        private fun startsItem(t: Token): Boolean {
            val p = prev ?: return true
            if (afterParams || isOpen(p)) return true
            if (p.type == T.SYMBOL && (p.text == "," || p.text == ";")) return true
            if (!t.newlineBefore || p.type == T.SYMBOL && !isClose(p) || isRule(t)) return false
            if (p.type == T.KEYWORD && !endsOperand(p)) return false
            return t.type != T.SYMBOL && t.text !in CONTINUING || t.type == T.SYMBOL && t.text in setOf("(", "[", "{", "-", "!")
        }

        private fun isRule(t: Token) = t.type == T.LOWER && t.text == "where" && frames.last().kind == Kind.TOP

        private fun indent(row: List<Token>, starts: Boolean): Int {
            val closing = row.takeWhile(::isClose).size
            if (closing > 0) return frames[frames.size - closing].outer
            val f = frames.last()
            val t = row[0]
            if (starts) {
                f.begin()
                f.rule = false
            } else if (isRule(t)) f.rule = true
            if (starts) Unit
            else if (f.rule && !isRule(t)) return f.item + 2 * STEP
            else if (prev!!.type == T.SYMBOL && prev!!.text in setOf("=", "->")) f.further()
            else if (t.type == T.KEYWORD && t.text == "with") f.with()
            else if (t.type == T.KEYWORD && t.text in CONTINUING || t.type == T.SYMBOL && t.text == "|") Unit
            // The result type of a function stands out from the body that follows.
            else if (f.kind == Kind.TOP && t.type == T.SYMBOL && t.text in setOf(":", "/")) return f.item + 2 * STEP
            else return f.item + STEP
            return f.item
        }

        /** Whether there is a space between the last token and [t] on the same line. */
        private fun spaced(t: Token): Boolean {
            val p = prev!!
            val kind = frames.last().kind
            if (sign) return false
            if (p.type == T.SYMBOL) when (p.text) {
                "(", "[", ".", ".." -> return false
                "{" -> return kind != Kind.ROW && kind != Kind.IMPORT
            }
            if (t.type == T.SYMBOL) when (t.text) {
                ")", "]", ",", ";", ":", "." -> return false
                "}" -> return kind != Kind.ROW && kind != Kind.IMPORT
                "(", "[" -> return !endsOperand(p)
            }
            return true
        }

        /** Moves on past [t], which is in a line with this [indent]. */
        private fun take(t: Token, indent: Int) {
            val p = prev
            val f = frames.last()
            sign = false
            afterParams = false
            // For an error, as in `with x: A -> { ... }`.
            if (p?.type == T.KEYWORD && p.text == "with" && t.type == T.LOWER) f.next = null
            if (t.type == T.KEYWORD) {
                f.params = false
                when (t.text) {
                    "match", "with" -> f.next = Kind.ARMS
                    "effect" -> f.next = Kind.EFFECT
                }
            }
            if (t.type == T.SYMBOL) when (t.text) {
                "(" -> frames += Frame(Kind.GROUP, indent, indent + STEP)
                "[" -> frames += Frame(if (p != null && !t.newlineBefore && endsOperand(p)) Kind.TYPE_ARGS else Kind.GROUP, indent, indent + STEP)
                "{" -> {
                    val before = if (p?.type == T.SYMBOL) p.text else null
                    val kind = when {
                        before == "." -> Kind.IMPORT
                        before == "/" || f.kind == Kind.TYPE_ARGS -> Kind.ROW
                        else -> f.next.also { f.next = null } ?: Kind.BLOCK
                    }
                    frames += Frame(kind, indent, indent + STEP)
                }
                ")", "]", "}" -> frames.removeLast()
                "," -> f.begin()
                ";" -> {
                    f.begin()
                    f.params = false
                }
                "=" -> f.params = false
                "->" -> afterParams = f.params
                "!" -> sign = true
                "-" -> sign = p == null || t.newlineBefore || !endsOperand(p)
            }
            prev = t
        }
    }

    /** What can begin a line without beginning a statement. */
    private val CONTINUING = setOf("else", "finally", "with")

    /** Calls [use] with all the lines that follow each other and belong together. */
    private fun runs(lines: List<Line?>, together: (Line, Line) -> Boolean, use: (List<Line>) -> Unit) {
        val run = ArrayList<Line>()
        for (l in lines + null) {
            if (run.isNotEmpty() && (l == null || !together(run.last(), l))) {
                use(run)
                run.clear()
            }
            if (l != null) run += l
        }
    }

    /** Puts comments in columns, too. Cases on lines that follow each other have their arrows in one column if the author has moved any of them. */
    private fun align(lines: List<Line?>) {
        runs(lines, { a, b -> a.arms != null && a.arms === b.arms }) { run ->
            if (run.any { it.wide }) {
                val column = run.maxOf { it.arrow }
                run.forEach { it.text = it.text.substring(0, it.arrow) + " ".repeat(column - it.arrow) + it.text.substring(it.arrow) }
            }
        }
        runs(lines, { a, b -> a.text.isNotEmpty() && b.text.isNotEmpty() && a.comment != null && b.comment != null && a.indent == b.indent }) { run ->
            val column = run.maxOf { it.text.length } + COMMENT_GAP
            run.forEach { l -> if (l.comment != null) l.text = (if (l.text.isEmpty()) " ".repeat(l.indent) else l.text.padEnd(column)) + l.comment }
        }
    }
}

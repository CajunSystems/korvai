package korvai

/** A position in a source file; line and column are 1-based. */
data class Pos(val file: String, val line: Int, val col: Int) {
    override fun toString() = "$file:$line:$col"
}

/**
 * A problem found before the program runs, and how it could be [fix]ed, if that is known. With [mutation], all that is wrong is that a row does not have `Mutation`.
 * One that [isWarning] is never thrown.
 */
class KorvaiError(val pos: Pos, val msg: String, val fix: String? = null, val mutation: Boolean = false, val isWarning: Boolean = false) :
    Exception("$pos: ${if (isWarning) "warning" else "error"}: $msg")

/** A TEMPLATE is a string with `${ }` in it. Its value is a list of its parts: Strings, and [Token] lists that end in `}`. */
enum class T { INT, DOUBLE, STRING, TEMPLATE, LOWER, UPPER, KEYWORD, SYMBOL, EOF }

/**
 * [newlineBefore] is true when a line break that can end a statement precedes the token. Line breaks
 * inside `(...)` and `[...]` never can, so it is false there.
 */
class Token(val type: T, val text: String, val pos: Pos, val newlineBefore: Boolean, val value: Any? = null) {
    fun describe() = if (type == T.EOF) "end of file" else "'$text'"
}

/** A `//` comment, without white space at its end. */
class Comment(val pos: Pos, val text: String)

val KEYWORDS = setOf(
    "fun", "val", "var", "type", "record", "effect", "handle", "with", "match", "return",
    "if", "else", "true", "false", "test", "property", "try", "finally", "pub", "extern", "import",
)

private val SYMBOLS = listOf(
    "->", "==", "!=", "<=", ">=", "&&", "||", "..",
    "(", ")", "[", "]", "{", "}", ",", ";", ":", ".", "=", "<", ">", "+", "-", "*", "/", "%", "|", "!",
)

class Lexer(private val file: String, private val src: String) {
    private var i = 0
    private var line = 1
    private var lineStart = 0
    private var out = ArrayList<Token>()
    private val brackets = ArrayDeque<Char>()

    /** What [lex] left out, in order. */
    val comments = ArrayList<Comment>()

    fun lex(): List<Token> = tokens(null)

    /** The tokens up to the end of the file or, for what follows the `${` at [inside], up to and with its `}`. */
    private fun tokens(inside: Pos?): List<Token> {
        val outer = brackets.size
        var newline = false
        while (true) {
            newline = skipBlank() || newline
            if (inside != null && (newline || i >= src.length)) throw unclosed(inside)
            val pos = here()
            val sig = newline && (brackets.isEmpty() || brackets.last() == '{')
            newline = false
            if (i >= src.length) {
                out += Token(T.EOF, "", pos, true)
                return out
            }
            val c = src[i]
            when {
                c.isDigit() -> number(pos, sig)
                c == '"' -> string(pos, sig, inside)
                c.isLetter() || c == '_' -> {
                    val s = i
                    while (i < src.length && (src[i].isLetterOrDigit() || src[i] == '_')) i++
                    val word = src.substring(s, i)
                    val type = when {
                        word in KEYWORDS -> T.KEYWORD
                        word[0].isUpperCase() -> T.UPPER
                        else -> T.LOWER
                    }
                    out += Token(type, word, pos, sig)
                }
                src.startsWith("/*", i) -> throw KorvaiError(pos, "a comment starts with //", Habits.BLOCK_COMMENT)
                else -> {
                    val sym = SYMBOLS.firstOrNull { src.startsWith(it, i) }
                        ?: throw KorvaiError(pos, "unexpected character '$c'", Habits.symbol(c))
                    i += sym.length
                    if (sym == "}" && inside != null && brackets.size <= outer) {
                        out += Token(T.SYMBOL, sym, pos, false)
                        out += Token(T.EOF, "", pos, true)
                        return out
                    }
                    if (sym in "([{") brackets.addLast(sym[0])
                    else if (sym in ")]}") brackets.removeLastOrNull()
                    out += Token(T.SYMBOL, sym, pos, sig)
                }
            }
        }
    }

    private fun here() = Pos(file, line, i - lineStart + 1)

    private fun skipBlank(): Boolean {
        var newline = false
        while (i < src.length) {
            val c = src[i]
            if (c == '\n') {
                newline = true
                i++
                line++
                lineStart = i
            } else if (c.isWhitespace()) i++
            else if (src.startsWith("//", i)) {
                val pos = here()
                val s = i
                while (i < src.length && src[i] != '\n') i++
                comments += Comment(pos, src.substring(s, i).trimEnd())
            }
            else break
        }
        return newline
    }

    private fun digits() {
        while (i < src.length && (src[i].isDigit() || src[i] == '_')) i++
    }

    private fun number(pos: Pos, nl: Boolean) {
        val s = i
        digits()
        // `1.second` is a method call, so a fraction needs a digit after the dot.
        val isDouble = i + 1 < src.length && src[i] == '.' && src[i + 1].isDigit()
        if (isDouble) {
            i++
            digits()
        }
        val text = src.substring(s, i)
        val clean = text.replace("_", "")
        out += if (isDouble) Token(T.DOUBLE, text, pos, nl, clean.toDouble())
        else Token(T.INT, text, pos, nl, clean.toLongOrNull() ?: throw KorvaiError(pos, "integer literal out of range"))
    }

    /** Without its `}`, what follows a `${` goes on into the quote that should have ended the string. */
    private fun unclosed(at: Pos) =
        KorvaiError(at, "this '\${' has no '}' on the same line", "add the '}', or write \\\${ if it is meant as text")

    /** For a string in the `${ }` of another, [inside] is where that starts. */
    private fun string(pos: Pos, nl: Boolean, inside: Pos?) {
        val s = i++
        var sb = StringBuilder()
        val parts = ArrayList<Any>()
        while (true) {
            if (i >= src.length || src[i] == '\n') throw if (inside == null) KorvaiError(pos, "unterminated string") else unclosed(inside)
            if (src.startsWith("\${", i)) {
                val at = here()
                i += 2
                parts += sb.toString()
                sb = StringBuilder()
                val around = out
                out = ArrayList()
                parts.add(tokens(at))
                out = around
                continue
            }
            val c = src[i++]
            if (c == '"') break
            if (c != '\\') {
                sb.append(c)
                continue
            }
            if (i >= src.length) throw if (inside == null) KorvaiError(pos, "unterminated string") else unclosed(inside)
            sb.append(
                when (val e = src[i++]) {
                    'n' -> '\n'
                    't' -> '\t'
                    'r' -> '\r'
                    '"', '\\', '$' -> e
                    else -> throw KorvaiError(pos, "unknown escape '\\$e'")
                },
            )
        }
        val text = src.substring(s, i)
        out += if (parts.isEmpty()) Token(T.STRING, text, pos, nl, sb.toString()) else Token(T.TEMPLATE, text, pos, nl, parts + sb.toString())
    }
}

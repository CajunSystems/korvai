package korvai

/** A position in a source file; line and column are 1-based. */
data class Pos(val file: String, val line: Int, val col: Int) {
    override fun toString() = "$file:$line:$col"
}

/** A problem found before the program runs, and how it could be [fix]ed, if that is known. */
class KorvaiError(val pos: Pos, val msg: String, val fix: String? = null) : Exception("$pos: error: $msg")

enum class T { INT, DOUBLE, STRING, LOWER, UPPER, KEYWORD, SYMBOL, EOF }

/**
 * [newlineBefore] is true when a line break that can end a statement precedes the token. Line breaks
 * inside `(...)` and `[...]` never can, so it is false there.
 */
class Token(val type: T, val text: String, val pos: Pos, val newlineBefore: Boolean, val value: Any? = null) {
    fun describe() = if (type == T.EOF) "end of file" else "'$text'"
}

val KEYWORDS = setOf(
    "fun", "val", "var", "type", "record", "effect", "handle", "with", "match", "return",
    "if", "else", "true", "false", "test", "property", "try", "finally", "pub", "extern", "import",
)

private val SYMBOLS = listOf(
    "->", "==", "!=", "<=", ">=", "&&", "||",
    "(", ")", "[", "]", "{", "}", ",", ";", ":", ".", "=", "<", ">", "+", "-", "*", "/", "%", "|", "!",
)

class Lexer(private val file: String, private val src: String) {
    private var i = 0
    private var line = 1
    private var lineStart = 0
    private val out = ArrayList<Token>()
    private val brackets = ArrayDeque<Char>()

    fun lex(): List<Token> {
        var newline = false
        while (true) {
            newline = skipBlank() || newline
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
                c == '"' -> string(pos, sig)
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
                else -> {
                    val sym = SYMBOLS.firstOrNull { src.startsWith(it, i) }
                        ?: throw KorvaiError(pos, "unexpected character '$c'")
                    i += sym.length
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
            else if (src.startsWith("//", i)) while (i < src.length && src[i] != '\n') i++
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

    private fun string(pos: Pos, nl: Boolean) {
        val s = i++
        val sb = StringBuilder()
        while (true) {
            if (i >= src.length || src[i] == '\n') throw KorvaiError(pos, "unterminated string")
            val c = src[i++]
            if (c == '"') break
            if (c != '\\') {
                sb.append(c)
                continue
            }
            if (i >= src.length) throw KorvaiError(pos, "unterminated string")
            sb.append(
                when (val e = src[i++]) {
                    'n' -> '\n'
                    't' -> '\t'
                    'r' -> '\r'
                    '"', '\\' -> e
                    else -> throw KorvaiError(pos, "unknown escape '\\$e'")
                },
            )
        }
        out += Token(T.STRING, src.substring(s, i), pos, nl, sb.toString())
    }
}

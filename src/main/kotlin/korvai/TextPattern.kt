package korvai

import java.util.concurrent.ConcurrentHashMap

/** What is wrong with a pattern. */
class BadPattern(message: String) : Exception(message)

/**
 * A pattern for `String.matches`. The engine of the JDK tries one way after another, which can take hours for a text that somebody
 * has chosen well. This one follows all ways at once and reads each character once, so it takes no longer than the length of the
 * text times that of the pattern. What cannot be done so is left out: references to groups, and looking ahead or back.
 */
class TextPattern private constructor(source: String) {
    /** Follows [next], and [other] too if there is one. A state with [takes] needs a character for that. */
    private class State(val takes: ((Int) -> Boolean)?) {
        var next = 0
        var other = -1
    }

    private val states = ArrayList<State>()
    private val start: Int

    /** Counts parts while building, as repeating what is empty makes no states and could go on for ever. */
    private var built = 0

    init {
        // Built from its end, so that each part knows what comes after it. The first state is the end.
        states += State(null)
        start = build(Parser(source).all(), 0)
    }

    fun matches(text: String): Boolean {
        var now = Ways()
        var then = Ways()
        now.add(start)
        var at = 0
        while (at < text.length) {
            if (now.size == 0) return false
            val c = text.codePointAt(at)
            at += Character.charCount(c)
            then.clear()
            for (i in 0 until now.size) states[now.list[i]].let { if (it.takes?.invoke(c) == true) then.add(it.next) }
            now = then.also { then = now }
        }
        return 0 in now
    }

    /** The states that some way through the pattern is in. */
    private inner class Ways {
        val list = IntArray(states.size)
        private val has = BooleanArray(states.size)
        private val todo = IntArray(states.size * 2 + 1)
        var size = 0

        operator fun contains(s: Int) = has[s]

        fun clear() {
            for (i in 0 until size) has[list[i]] = false
            size = 0
        }

        fun add(first: Int) {
            var n = 0
            todo[n++] = first
            while (n > 0) {
                val s = todo[--n]
                if (has[s]) continue
                has[s] = true
                list[size++] = s
                val state = states[s]
                if (state.takes != null || s == 0) continue
                if (state.other >= 0) todo[n++] = state.other
                todo[n++] = state.next
            }
        }
    }

    private fun state(takes: ((Int) -> Boolean)?, next: Int, other: Int = -1): Int {
        if (states.size >= MAX_STATES) throw BadPattern("it is too large")
        states += State(takes).also {
            it.next = next
            it.other = other
        }
        return states.size - 1
    }

    private fun build(p: Part, after: Int): Int {
        if (++built > MAX_STATES) throw BadPattern("it is too large")
        return parts(p, after)
    }

    private fun parts(p: Part, after: Int): Int = when (p) {
        is One -> state(p.takes, after)
        is All -> p.parts.foldRight(after) { part, next -> build(part, next) }
        is Any -> p.parts.map { build(it, after) }.reduceRight { a, b -> state(null, a, b) }
        is Many -> {
            var next = after
            if (p.max == null) {
                next = state(null, after)
                val loop = states[next]
                loop.other = build(p.part, next)
            } else repeat(p.max - p.min) { next = state(null, build(p.part, next), after) }
            repeat(p.min) { next = build(p.part, next) }
            next
        }
    }

    private sealed interface Part
    private class One(val takes: (Int) -> Boolean) : Part
    private class All(val parts: List<Part>) : Part
    private class Any(val parts: List<Part>) : Part
    private class Many(val part: Part, val min: Int, val max: Int?) : Part

    private class Parser(private val s: String) {
        private var at = 0
        private var depth = 0

        private fun more() = at < s.length
        private fun peek(what: String) = s.startsWith(what, at)
        private fun take(what: String) = peek(what).also { if (it) at += what.length }
        private fun char() = s.codePointAt(at).also { at += Character.charCount(it) }

        fun all(): Part = either().also { if (more()) throw BadPattern("it has a ) without a (") }

        private fun either(): Part {
            val parts = ArrayList<Part>()
            do parts += sequence() while (take("|"))
            return parts.singleOrNull() ?: Any(parts)
        }

        private fun sequence(): Part {
            val parts = ArrayList<Part>()
            while (more() && !peek("|") && !peek(")")) parts += repeated()
            return parts.singleOrNull() ?: All(parts)
        }

        private fun repeated(): Part {
            val part = single()
            val many = when {
                take("*") -> Many(part, 0, null)
                take("+") -> Many(part, 1, null)
                take("?") -> Many(part, 0, 1)
                take("{") -> count(part)
                else -> return part
            }
            if (more() && s[at] in "*+?{") throw BadPattern("it has ${s[at]} after something that is repeated already; use a group for that")
            return many
        }

        private fun count(part: Part): Part {
            val end = s.indexOf('}', at)
            val m = COUNT.matchEntire(if (end < 0) "" else s.substring(at, end)) ?: throw BadPattern("after { comes how often, as in {3}, {2,5} or {2,}; for the character write \\{")
            at = end + 1
            val min = m.groupValues[1].toInt()
            val max = if (m.groupValues[2] == "") min else m.groupValues[3].takeIf { it != "" }?.toInt()
            if (max != null && max < min) throw BadPattern("{$min,$max} is the wrong way round")
            return Many(part, min, max)
        }

        private fun single(): Part {
            if (take("(")) {
                if (!take("?:") && peek("?")) throw BadPattern("it has (?, but groups can only be ( ) or (?: )")
                // Each one is a call here.
                if (++depth > MAX_DEPTH) throw BadPattern("it has too many groups in each other")
                val inside = either()
                depth--
                if (!take(")")) throw BadPattern("it has a ( without a )")
                return inside
            }
            if (take("[")) return One(set())
            if (take(".")) return One { it != '\n'.code }
            if (take("\\")) return One(escaped())
            val c = char()
            if (c == '^'.code || c == '$'.code) throw BadPattern("it has ${c.toChar()}, which is not needed, as all of the text has to match; for the character write \\${c.toChar()}")
            if (c < 128 && c.toChar() in "*+?{") throw BadPattern("it has ${c.toChar()} with nothing before it to repeat; for the character write \\${c.toChar()}")
            return One { it == c }
        }

        private fun set(): (Int) -> Boolean {
            val not = take("^")
            val parts = ArrayList<(Int) -> Boolean>()
            while (!take("]")) {
                if (!more()) throw BadPattern("it has a [ without a ]")
                if (peek("\\") && at + 1 < s.length && s[at + 1] in "dwsDWS") {
                    at++
                    parts += escaped()
                    continue
                }
                val from = member()
                if (peek("-") && !peek("-]") && at + 1 < s.length) {
                    at++
                    val to = member()
                    if (to < from) throw BadPattern("${Character.toString(from)}-${Character.toString(to)} is the wrong way round")
                    parts += { it in from..to }
                } else parts += { it == from }
            }
            if (parts.isEmpty()) throw BadPattern("it has a set with nothing in it; for the characters write \\[ and \\]")
            return { c -> parts.any { it(c) } != not }
        }

        private fun member(): Int = if (take("\\")) literal() else char()

        private fun escaped(): (Int) -> Boolean {
            val c = if (more()) s[at] else ' '
            val takes: (Int) -> Boolean = when (c.lowercaseChar()) {
                'd' -> { x -> x in '0'.code..'9'.code }
                'w' -> { x -> x in '0'.code..'9'.code || x in 'a'.code..'z'.code || x in 'A'.code..'Z'.code || x == '_'.code }
                's' -> { x -> x == ' '.code || x in 9..13 }
                else -> literal().let { l -> return { it == l } }
            }
            at++
            return if (c.isUpperCase()) { x -> !takes(x) } else takes
        }

        private fun literal(): Int {
            if (!more()) throw BadPattern("it ends with a \\")
            val c = char()
            return when {
                c == 'n'.code -> '\n'.code
                c == 't'.code -> '\t'.code
                c == 'r'.code -> '\r'.code
                c < 128 && !Character.isLetterOrDigit(c) -> c
                else -> throw BadPattern("there is no \\${Character.toString(c)}")
            }
        }
    }

    companion object {
        private const val MAX_STATES = 10_000
        private const val MAX_DEPTH = 100
        private const val MAX_KEPT = 200
        private val COUNT = Regex("([0-9]{1,4})(,([0-9]{1,4})?)?")

        /** Most programs have few of them, and use them often. */
        private val kept = ConcurrentHashMap<String, TextPattern>()

        /** Throws a [BadPattern] if [source] makes no sense. */
        fun of(source: String): TextPattern = kept[source] ?: TextPattern(source).also {
            if (kept.size >= MAX_KEPT) kept.clear()
            kept[source] = it
        }
    }
}

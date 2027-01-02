package korvai

/** What people and agents write out of habit from other languages, and what to write in Korvai. An error that one of these leads to has it as its fix. */
internal object Habits {
    private const val LOOP = "there are no loops: write xs.forEach { x -> ... }, or fold, or a function that calls itself"
    private const val FUNCTION = "write a function value as { x -> x + 1 }"
    private const val TYPE = "write record for data with fields, type for one of several forms, or effect for what can be replaced"

    /** Names that nothing in Korvai has, where a value is expected. A program can still have its own. */
    val VALUES = mapOf(
        "for" to LOOP, "while" to LOOP, "fn" to FUNCTION, "lambda" to FUNCTION, "function" to FUNCTION,
        "null" to "write None, and Some(x) for a value that is there", "nil" to "write None, and Some(x) for a value that is there",
        "throw" to "write fail(...)", "raise" to "write fail(...)",
    )

    /** The same, where a declaration is expected. */
    val DECLARATIONS = mapOf(
        "class" to TYPE, "interface" to TYPE, "trait" to TYPE, "struct" to TYPE, "object" to TYPE, "enum" to TYPE, "data" to TYPE,
        "fn" to "write fun", "func" to "write fun", "def" to "write fun", "function" to "write fun",
        "let" to "write val", "const" to "write val",
    )

    const val BLOCK_COMMENT = "write // at the start of each line"
    const val RETURN = "leave it out: the last expression of a block is its value"
    const val ARROW = "write -> and not =>, as in { x -> x + 1 }"
    const val REST = "write [x, ..rest] for the first item and the rest"
    const val SPREAD = "to change fields of a record write p.copy(x = 1), and to join lists xs.concat(ys)"
    const val CHANGE = "only a var can be changed; for a record with another value in a field, write p.copy(x = 1)"
    const val TUPLE = "take it apart with a pattern, as in val (a, b) = pair, or { (a, b) -> ... }"

    const val PARAMS = "leave out the parentheses around the parameters, as in { a: Int, b: String -> ... }"
    const val TUPLE_TYPES = "leave out the types, which are known here, as in { (a, b) -> ... }"

    /** What no token begins with. */
    fun symbol(c: Char): String? = when (c) {
        '?' -> "there is no null: write Option[Int] as the type, and x.orElse { 0 } for a value in place of None"
        '#' -> "write // for a comment"
        '\'' -> "write text in double quotes"
        else -> null
    }

    /** Methods of other languages: the one that a value may have here, and how to write it. */
    val METHODS: Map<String, Pair<String, String>> = buildMap {
        for (n in listOf("sortWith", "sortByDescending", "sortedBy", "sortedWith")) put(n, "sortBy" to "write sortBy { x -> ... }, which gives what to sort by; for the largest number first, -x")
        put("sorted", "sort" to "write sort")
        for (n in listOf("getOrElse", "getOrDefault", "unwrapOr", "unwrap_or", "orDefault")) put(n, "orElse" to "write orElse { ... }, whose block only runs for None")
        for (n in listOf("day", "days")) put(n, "hours" to "write 24.hours for one, or date.plusDays(1)")
        for (n in listOf("length", "len")) put(n, "size" to "write size")
    }
}

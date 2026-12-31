package korvai

/**
 * What JSON a type of the program stands for. The checker knows the types, and at run time values are read by the text of this:
 * a [code] for the type itself, and after each `;` one of the [records] that codes refer to by number: its type and constructor, whether it is a value or a record and which of
 * the [checks] it has, and its fields. For what can fail, the name of the type comes last, after [NAME].
 */
class JsonShape(private val prelude: Module, private val fields: (CtorDecl) -> List<Ty>, private val vars: (CtorDecl) -> List<Rigid>) {
    /** Why a type has no JSON, and what to do about it. */
    class Problem(val what: String, val fix: String?) : Exception()

    private val numbers = HashMap<String, Int>()
    private val records = ArrayList<String>()

    /** What checks the types with rules in there. */
    val checks = ArrayList<FunDecl>()

    /** With how many different arguments each type is used. */
    private val kinds = HashMap<TypeDecl, Int>()

    /** Throws a [Problem] if [t] or something in it has no JSON. */
    fun of(t: Ty): String = (listOf(code(t)) + records).joinToString(";")

    private fun code(t: Ty): String = when (val p = prune(t)) {
        is TFun -> throw Problem("a function", null)
        is TTuple -> throw Problem("a tuple", "use a record, whose fields have names")
        is TCon -> if (prelude.types[p.decl.name] === p.decl) builtin(p) else record(p)
        is Rigid -> throw Problem("${p.name}, which can be anything", "call this where the type is known, and pass on the Json")
        else -> throw Problem("something of unknown type", "write the type, as in parseJson[Order]")
    }

    private fun builtin(t: TCon): String = when (t.decl.name) {
        "Int" -> "i"
        "Double" -> "d"
        "String" -> "s"
        "Boolean" -> "b"
        "Json" -> "j"
        "Date" -> "D"
        "Time" -> "T"
        "Instant" -> "I"
        "List" -> "l" + code(t.args[0])
        "Map" -> {
            if ((prune(t.args[0]) as? TCon)?.decl !== prelude.types["String"]) throw Problem("a Map whose keys are not Strings", "use a Map with String keys, or a list of records")
            "m" + code(t.args[1])
        }
        "Option" -> code(t.args[0]).let { if (it[0] == 'o') throw Problem("an Option in an Option, but JSON has only one null", "use one Option") else "o$it" }
        "Duration" -> throw Problem("a Duration", "use an Int, such as the milliseconds that toMillis gives")
        "Bytes" -> throw Problem("Bytes", "use a String or a List[Int]")
        else -> if (t.decl.ctors.singleOrNull()?.isRecord == true) record(t) else throw Problem(article(t.decl.name), null)
    }

    private fun record(t: TCon): String {
        val c = t.decl.ctors.singleOrNull()?.takeIf { it.isRecord } ?: throw Problem(
            "${t.decl.name}, which is not a record", if (t.decl.ctors.isEmpty()) null else "use a field of type Json for it, and match on that",
        )
        val key = name(t)
        numbers[key]?.let { return "r$it." }
        if (kinds.merge(t.decl, 1, Int::plus)!! > MAX_KINDS) throw Problem("${t.decl.name} with ever larger types", null)
        val number = records.size
        numbers[key] = number
        records += ""   // its own fields may have it
        val map = vars(c).zip(t.args).toMap()
        val check = c.check?.let { f -> checks.indexOf(f).let { if (it >= 0) it else checks.size.also { checks += f } } }
        records[number] = (listOf(t.decl.id, c.name, (if (c.isValue) "v" else "r") + (check ?: "")) + c.params.zip(fields(c)) { p, ft ->
            val inside = try {
                code(subst(ft, map))
            } catch (e: Problem) {
                throw if (" (in " in e.what) e else Problem("${e.what} (in ${c.name}.${p.name})", e.fix)
            }
            if (c.isValue && inside[0] == 'o') throw Problem("${c.name}, a value that is an Option", "use a record, or an Option of a value")
            "${key(p.name)}:$inside"
        }).joinToString(",")
        return "r$number."
    }

    /** Tells types apart that have the same name in different modules. */
    private fun name(t: Ty): String = when (val p = prune(t)) {
        is TCon -> p.decl.id + p.args.joinToString(",", "[", "]", transform = ::name)
        is TTuple -> p.items.joinToString(",", "(", ")", transform = ::name)
        else -> TypePrinter().show(p)
    }

    private fun article(name: String) = (if (name[0] in "AEIOU") "an " else "a ") + name

    companion object {
        const val NAME = ";="
        fun nameOf(shape: String) = shape.substringAfter(NAME)

        /** Only a type that has itself with other arguments gets there. */
        private const val MAX_KINDS = 50

        /** What JSON calls the field [name]. A keyword cannot be the name of a field, so `type_` stands for `type`. */
        fun key(name: String) = name.removeSuffix("_").let { if (it in KEYWORDS) it else name }
    }
}

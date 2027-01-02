package korvai

/**
 * What JSON a type of the program stands for. The checker knows the types, and at run time values are read by the text of this:
 * a [code] for the type itself, and after each `;` one of the [records] that codes refer to by number: its type and constructor, whether it is a value or a record and which of
 * the [checks] it has, and its fields. A type with constructors is one of these too: in place of its constructor is the field that says which one it is,
 * and in place of its fields are the constructors, each of which is like a record. For what can fail, the name of the type comes last, after [OF].
 */
class JsonShape(private val prelude: Module, private val fields: (CtorDecl) -> List<Ty>, private val vars: (CtorDecl) -> List<Rigid>) {
    /** Why a type has no JSON, and what to do about it. */
    class Problem(val what: String, val fix: String?) : Exception()

    private val numbers = HashMap<String, Int>()
    private val records = ArrayList<String>()

    /** What checks the types with rules in there. */
    val checks = ArrayList<FunDecl>()

    /** The type parameters in there. What has one is a template: `?0.` stands for the description of the first of these, and so on. */
    val gaps = ArrayList<Rigid>()

    private fun hasJson(p: Rigid) = Constraint.JSON in p.has.orEmpty()

    /** With how many different arguments each type is used. */
    private val kinds = HashMap<TypeDecl, Int>()

    /** Throws a [Problem] if [t] or something in it has no JSON. */
    fun of(t: Ty): String = (listOf(code(t)) + records).joinToString(";")

    /** The same for a record that is made from one text for each field. Throws a [Problem] if [t] is something else. */
    fun ofTexts(t: Ty): String {
        (prune(t) as? Rigid)?.takeIf(::hasJson)?.let { throw Problem("${it.name}, which need not be a record", "call this where the type is known, and pass on the record") }
        val shape = of(t)
        if (shape[0] != 'r' || kind(0) != 'r') throw Problem("no record with fields", "make a record that has a field for each text")
        for (f in fieldsOf(0)) {
            var code = f.substringAfter(':').removePrefix("o")
            while (code[0] == 'r' && kind(number(code)) == 'v') code = fieldsOf(number(code)).single().substringAfter(':')
            // A name is one text, and so is whatever else the constructor for the rest gets.
            if (code[0] == 'r' && kind(number(code)).lowercaseChar() == 'u' && fieldsOf(number(code)).all { c -> c.startsWith("$REST:") || fieldsOf(number(c.substringAfter(':'))).isEmpty() }) continue
            if (code[0] == '?') throw Problem("a field that need not be one text (in ${(prune(t) as TCon).decl.name}.${decoded(f.substringBefore(':'))})", "call this where the type is known")
            if (code[0] in "lmjr") throw Problem(
                "a field that needs more than one text (in ${(prune(t) as TCon).decl.name}.${decoded(f.substringBefore(':'))})",
                "each field has to be an Int, a Double, a String, a Boolean, a Date, a Time, an Instant, a type whose constructors have no fields, a value of one of these, or an Option",
            )
        }
        return shape
    }

    private fun number(code: String) = code.substring(1, code.length - 1).toInt()

    /** `v` for a value, `r` for a record or a constructor, `u` for a type with constructors, and `U` if each of them is an object. */
    private fun kind(record: Int) = records[record].split(',')[2][0]
    private fun fieldsOf(record: Int) = records[record].split(',').drop(3)

    private fun code(t: Ty): String = when (val p = prune(t)) {
        is TFun -> throw Problem("a function", null)
        is TTuple -> throw Problem("a tuple", "use a record, whose fields have names")
        is TCon -> if (prelude.types[p.decl.name] === p.decl) builtin(p) else record(p)
        // A gap, for what whoever calls the function knows about it.
        is Rigid -> if (hasJson(p)) "?${gaps.indexOf(p).let { if (it >= 0) it else gaps.size.also { gaps += p } }}." else throw Problem(
            "${p.name}, which can be anything", if (p.has == null) "call this where the type is known, and pass on the Json" else "write [${p.name}: Json] where the function declares ${p.name}",
        )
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
        "Option" -> code(t.args[0]).let { if (it[0] == '?') throw Problem("an Option of ${TypePrinter().show(t.args[0])}, which can be an Option itself, but JSON has only one null", "use a List, or call this where the type is known") else if (it[0] == 'o') throw Problem("an Option in an Option, but JSON has only one null", "use one Option") else "o$it" }
        "Duration" -> throw Problem("a Duration", "use an Int, such as the milliseconds that toMillis gives")
        "Bytes" -> throw Problem("Bytes", "use a String or a List[Int]")
        else -> if (t.decl.ctors.isNotEmpty()) record(t) else throw Problem(article(t.decl.name), null)
    }

    private fun record(t: TCon): String {
        if (t.decl.ctors.isEmpty()) throw Problem("${t.decl.name}, which has no constructors", null)
        val key = name(t)
        numbers[key]?.let { return "r$it." }
        if (kinds.merge(t.decl, 1, Int::plus)!! > MAX_KINDS) throw Problem("${t.decl.name} with ever larger types", null)
        val number = records.size
        numbers[key] = number
        records += ""   // its own fields may have it
        records[number] = t.decl.ctors[0].let { if (it.isRecord) described(t, it) else constructors(t) }
        return "r$number."
    }

    private fun constructors(t: TCon): String {
        val tag = tag(t.decl)
        return (listOf(t.decl.id, encoded(tag), if (t.decl.tag == null) "u" else "U") + t.decl.ctors.map { c ->
            c.params.firstOrNull { key(it) == tag }?.let {
                throw Problem("${c.name}, whose field ${it.name} is ${json(tag)} in JSON, which says what constructor it is", "write another name for it, as in ${it.name} as \"kind\"")
            }
            val number = records.size
            records += ""
            records[number] = described(t, c)
            if (c.isRest && !records[number].endsWith(":j")) throw Problem("${c.name}, whose field is no Json of Korvai", null)
            (if (c.isRest) REST else encoded(key(c))) + ":r$number."
        }).joinToString(",")
    }

    /** What [records] have for [c], which is one of the constructors of [t]. */
    private fun described(t: TCon, c: CtorDecl): String {
        val map = vars(c).zip(t.args).toMap()
        val check = c.check?.let { f -> checks.indexOf(f).let { if (it >= 0) it else checks.size.also { checks += f } } }
        return (listOf(t.decl.id, c.name, (if (c.isValue) "v" else "r") + (check ?: "")) + c.params.zip(fields(c)) { p, ft ->
            val inside = try {
                code(subst(ft, map))
            } catch (e: Problem) {
                throw if (" (in " in e.what) e else Problem("${e.what} (in ${c.name}.${p.name})", e.fix)
            }
            if (c.isValue && inside[0] == '?') throw Problem("${c.name}, a value whose field can be an Option", "use a record, or call this where the type is known")
            if (c.isValue && inside[0] == 'o') throw Problem("${c.name}, a value that is an Option", "use a record, or an Option of a value")
            "${encoded(key(p))}:$inside"
        }).joinToString(",")
    }

    /** Tells types apart that have the same name in different modules. */
    private fun name(t: Ty): String = when (val p = prune(t)) {
        is TCon -> p.decl.id + p.args.joinToString(",", "[", "]", transform = ::name)
        is TTuple -> p.items.joinToString(",", "(", ")", transform = ::name)
        else -> TypePrinter().show(p)
    }

    private fun article(name: String) = (if (name[0] in "AEIOU") "an " else "a ") + name

    companion object {
        /** Only a type that has itself with other arguments gets there. */
        private const val MAX_KINDS = 50

        private fun encoded(name: String) = name.map { if (it in SPECIAL) "%" + SPECIAL.indexOf(it) else "$it" }.joinToString("")

        /** The field that says which constructor of [t] some JSON is for. */
        fun tag(t: TypeDecl) = t.tag ?: "type"
        fun key(c: CtorDecl) = c.json ?: c.name
        fun key(field: Param) = field.json ?: key(field.name)

        /** What JSON calls the field [name]. A keyword cannot be the name of a field, so `type_` stands for `type`. */
        private fun key(name: String) = name.removeSuffix("_").let { if (it in KEYWORDS) it else name }
    }
}

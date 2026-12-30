package korvai

/**
 * Checks the rules of records that a program makes from constants alone, such as `Email("a@b.c")`, so that these cannot fail when it
 * runs. A rule is pure, so it can as well be asked here.
 */
object Constants {
    /** So that a rule without an end does not keep the compiler. */
    private const val MAX_STEPS = 5_000_000L

    fun check(module: Module, prelude: Module): List<KorvaiError> {
        if (module.constants.isEmpty()) return emptyList()
        fun unknown(call: Call, e: Exit) =
            KorvaiError(call.pos, "the rules of ${ctor(call).name} cannot be checked here: ${if (e is Panic) e.msg else "they need a val that fails"}")
        val program = try {
            Interpreter(module, prelude, Host(), Budget(MAX_STEPS, needed(module, prelude)))
        } catch (e: Exit) {
            return module.constants.map { unknown(it, e) }
        }
        return module.constants.mapNotNull { call ->
            try {
                program.broken(call, ctor(call).check!!).takeIf { it.isNotEmpty() }
                    ?.let { KorvaiError(call.pos, "this ${ctor(call).name} is not valid: ${it.joinToString("; ")}") }
            } catch (e: Exit) {
                unknown(call, e)
            }
        }
    }

    private fun ctor(call: Call) = ((call.fn as Name).target as DeclTarget).decl as CtorDecl

    /** The vals that the constants need, as the others may take long. */
    private fun needed(main: Module, prelude: Module): Set<Decl> {
        val uses = HashMap<Decl, Set<Decl>>()
        for (m in inOrder(main, prelude)) uses += m.uses
        val seen = HashSet<Decl>()
        val todo = ArrayList<Decl>()
        for (call in main.constants) todo += ctor(call).check!!
        while (todo.isNotEmpty()) todo.removeLast().let { if (seen.add(it)) todo += uses[it].orEmpty() }
        return seen.filterTo(HashSet()) { it is ValDecl }
    }
}

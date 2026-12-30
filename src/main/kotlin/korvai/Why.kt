package korvai

/**
 * What the [Checker] notes down for `korvai why`: which code calls what, and with which effects. From that, [Why] finds
 * the calls through which an effect gets into a row.
 */
class Trace {
    /** By [Decl]. Lambdas are found through the code that they are in. */
    val places = HashMap<Decl, Place>()

    /** The calls of `Runtime.live.run`, whose bodies have effects that are in no row outside. */
    val runs = ArrayList<Pair<Pos, Span>>()

    /** The file that was asked about, once its types are checked. */
    var main: Module? = null

    /** What a function, lambda, test or val does, in the order in which it was checked. */
    class Place(val name: String) {
        val items = ArrayList<Item>()
        fun since(start: Int) = Span(this, start, items.size)
        fun all() = Span(this, 0, items.size)
    }

    /** What was noted while checking one expression, such as the value of a local variable. */
    class Span(val place: Place, private val from: Int, private val to: Int) {
        val items get() = place.items.subList(from, to)
    }

    sealed interface Item

    /** A lambda stands here. */
    class Inner(val place: Place) : Item

    /** A name is used as a value: that of a declaration or operation, or of a local that has one of [values]. */
    class Use(val name: String, val target: Any?, val values: List<Span>) : Item

    /**
     * A call. [row] is what it performs, of which [effects] were known at the time, and [handled] does not get out of
     * this place. [target] is null if what it calls is a value. [parts] has the arguments, and that value. The use of a `var` from
     * outside is one too, whose [target] is its [VarLabel].
     */
    class Step(
        val what: String, val pos: Pos, val target: Any?, private val row: Ty, private val handled: Set<Any>, val parts: Span,
    ) : Item {
        private val effects = keys()
        private fun keys() = labels(row).first.map { it.key }.toSet()

        /** With [late], also if it was only found out later, which can be since something else around it performs [e]. */
        fun performs(e: EffectDecl, late: Boolean): Boolean {
            fun has(keys: Set<Any>) = keys.any { it !in handled && (it === e || it is VarLabel && e.isMutation) }
            return has(effects) || late && has(keys())
        }
    }
}

/** Finds out where the program [main] performs [effect], from what is in [trace]. */
class Why(private val trace: Trace, private val main: Module, private val prelude: Module, private val effect: EffectDecl) {
    /** One call on the way. [passes] is what performs the effect if it is something passed to the call. */
    private class Hop(val owner: String, val step: Trace.Step, val passes: String?, val end: End?)
    private enum class End { VAR, OPERATION, PRELUDE, JAVA, RULE, TYPE }

    /** Where a call may lead: into a [place], or to an [end]. */
    private class Way(val place: Trace.Place?, val end: End?, val passes: String?)

    /** The ways into the effect from [from], or from all that `--deny` looks at. */
    fun explain(from: String?): List<String> {
        if (from != null) {
            val d = main.decls.firstOrNull { it is FunDecl && it.name == from } ?: throw Panic("the file has no function '$from'", null)
            return listOf(explain(d) ?: "'$from' does not perform ${effect.name}")
        }
        val funs = main.decls.filterIsInstance<FunDecl>().filter { it.ruled == null }
        val roots = funs.filter { it.name == "main" }.ifEmpty { funs } + main.tests + inOrder(main, prelude).filter { it !== prelude }.flatMap { m -> m.decls.filter(::isEntry) }
        return (roots.mapNotNull(::explain) + trace.runs.mapNotNull(::explainRun)).ifEmpty { listOf("nothing performs ${effect.name}, or the program handles it") }
    }

    private fun isEntry(d: Decl) = d is ValDecl && (((d.value as? Call)?.fn as? Name)?.target as? DeclTarget)?.decl === prelude.values["entry"]

    /** The effects that `Runtime.live.run` gives to its body. */
    private val given = prelude.methods["RuntimeStack.run"]!!.params[1].let { (it.type as FunType).row?.effects.orEmpty().map { e -> e.name } }

    private fun explainRun(run: Pair<Pos, Trace.Span>): String? {
        if (effect.name !in given || effect !== prelude.effects[effect.name]) return null
        val starts = ways(run.second).mapNotNull { it.place }
        val path = search(starts, late = false) ?: search(starts, late = true) ?: return null
        return "Runtime.live.run at ${run.first} performs ${effect.name}:\n" + show(path)
    }

    private fun explain(d: Decl): String? {
        val place = trace.places[d] ?: return null
        val name = if (d is TestDecl) "test \"${d.name}\"" else if (d is ValDecl) "entry '${d.name}'" else "'${d.name}'"
        val starts = if (d is ValDecl) ways(place.all()).mapNotNull { it.place } else listOf(place)
        val path = search(starts, late = false) ?: search(starts, late = true)
            ?: return if (d is FunDecl && has(d)) "$name has ${effect.name} in its row, but nothing in it performs it" else null
        return "$name performs ${effect.name}:\n" + show(path)
    }

    private fun show(path: List<Hop>) = path.joinToString("\n") { h ->
        val call = "  ${h.step.pos}: ${h.owner} ${if (h.end == End.VAR) "uses" else "calls"} ${h.step.what}" + h.passes?.let { " with $it" }.orEmpty()
        call + when (h.end) {
            End.PRELUDE -> ", which performs it in the prelude"
            End.JAVA -> ", which is ${(h.step.target as? FunDecl)?.java?.call?.name ?: "a function of Java"}"
            End.RULE -> ", which fails if a rule of ${(h.step.target as? FunDecl)?.ruled?.name ?: "it"} is broken"
            End.TYPE -> if (h.step.target == null) ", which performs it by its type" else ", which performs it through a function that it is given"
            else -> ""
        }
    }

    /** The shortest way. One that ends at what performs the effect is better than one that ends at a mere type. */
    private fun search(starts: List<Trace.Place>, late: Boolean): List<Hop>? {
        val before = HashMap<Trace.Place, Pair<Trace.Place, Hop>?>()
        starts.forEach { before[it] = null }
        val queue = ArrayDeque(starts)
        var byType: List<Hop>? = null
        fun path(place: Trace.Place, last: Hop) =
            (generateSequence(before[place]) { before[it.first] }.map { it.second }.toList().reversed() + last)
        while (queue.isNotEmpty()) {
            val place = queue.removeFirst()
            for (step in place.items) if (step is Trace.Step && step.performs(effect, late)) for (w in ways(step)) {
                val hop = Hop(place.name, step, w.passes, w.end)
                when {
                    w.end == End.TYPE -> if (byType == null) byType = path(place, hop)
                    w.end != null -> return path(place, hop)
                    w.place!! !in before -> {
                        before[w.place] = place to hop
                        queue += w.place
                    }
                }
            }
        }
        return byType
    }

    private fun has(d: FunDecl) = labels(d.signature.row).first.any { it.key === effect }

    private fun ways(step: Trace.Step): List<Way> {
        val called = declared(step.target, null)
        if (called != null) return listOf(called)
        val passed = ways(step.parts)
        // What is called is itself among the parts then, so that nothing has to be passed.
        val ways = if (step.target == null) passed.map { Way(it.place, it.end, null) } else passed
        return ways + Way(null, End.TYPE, null)
    }

    /** Where [target] leads if it performs the effect by itself, and not because of what it is given. */
    private fun declared(target: Any?, passes: String?): Way? = when {
        target is VarLabel -> Way(null, End.VAR, passes).takeIf { effect.isMutation }
        target is OpDecl -> Way(null, End.OPERATION, passes).takeIf { target.effect === effect || target.row?.effects.orEmpty().any { it.name == effect.name } }
        target !is FunDecl || !has(target) -> null
        target.ruled != null -> Way(null, End.RULE, passes)
        else -> trace.places[target]?.let { Way(it, null, passes) } ?: Way(null, if (target.java == null) End.PRELUDE else End.JAVA, passes)
    }

    /** The functions that the value of an expression can hold. */
    private fun ways(span: Trace.Span, seen: MutableSet<Any> = HashSet()): List<Way> = span.items.toList().flatMap { i ->
        when (i) {
            is Trace.Inner -> listOf(Way(i.place, null, "a function"))
            is Trace.Use -> declared(i.target, "'${i.name}'")?.let(::listOf) ?: run {
                val value = (i.target as? ValDecl)?.takeIf(seen::add)?.let { trace.places[it] }?.all()
                (i.values.filter(seen::add) + listOfNotNull(value)).flatMap { ways(it, seen) }
            }
            // It can give a function that it makes.
            is Trace.Step -> (i.target as? FunDecl)?.let { trace.places[it] }?.takeIf(seen::add)?.let { p -> p.items.filterIsInstance<Trace.Inner>().map { Way(it.place, null, "a function") } }.orEmpty()
        }
    }
}

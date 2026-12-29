package korvai

import java.lang.constant.ClassDesc
import java.lang.constant.MethodTypeDesc
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.time.Duration
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf

/** What a [JavaCall] calls. */
enum class JavaKind { STATIC, METHOD, NEW, FIELD }

/**
 * Calls a method of Java for a function that is declared in `extern "a.b.C" { ... }`. [JavaBinder] finds out which
 * method that is and how to convert what goes in and out, and writes it down in [encoded], which compiled code keeps
 * as a constant.
 *
 * What to do with a value is a [plan] of one letter for its type, and after it the plans for the values in it:
 *
 * | To Java | | From Java | |
 * | --- | --- | --- | --- |
 * | `J`, `I`, `S`, `B` | An Int as a long, int, short or byte | `N` | A number without a fraction |
 * | `F` | A Double as a float | `D` | A double or float |
 * | `=` | The same object | `Z`, `S`, `U` | A boolean, a String, nothing |
 * | `T` | A Duration | `T` | The same |
 * | `O` | An Option | `O` | The same |
 * | `L`, `M` | A List or Map | `L`, `M` | The same, where an array is a List too |
 * | `A`, a class and `,` | A List as an array of that class | | |
 * | `X` | An object of Java | `X`, a class and `,` | An object of that class |
 */
class JavaCall(val encoded: String) : Native {
    private val parts = encoded.split('\n')
    private val function = parts[0]
    val kind = JavaKind.valueOf(parts[1])
    val owner = parts[2].substringBefore(',')
    /** [owner], and the classes and interfaces that it may get the member from. native-image wants to know the one that has it. */
    val holders get() = parts[2].split(',')
    val member = parts[3]
    val descriptor = parts[4]
    /** For [Class.forName], except that arrays end in `[]`. */
    val parameterTypes get() = if (kind == JavaKind.FIELD) emptyList() else MethodTypeDesc.ofDescriptor(descriptor).parameterList().map(::nameOf)
    /** All others that it looks up by name, in the same form. */
    val classes get() = MethodTypeDesc.ofDescriptor(if (kind == JavaKind.FIELD) "()$descriptor" else descriptor).let { it.parameterList() + it.returnType() }.filter { !it.isPrimitive }.map(::nameOf) +
        // An object that goes to Java has an X too, but without a class.
        (RESULTS.findAll(parts[6]) + parts.drop(7).flatMap(ARRAYS::findAll)).map { m -> m.groupValues[1].let { nameOf(ClassDesc.ofDescriptor(if (it.startsWith("[")) it.replace('.', '/') else "L${it.replace('.', '/')};")) } }
    private val fails = "fails" in parts[5]

    /** It has the effect `Blocking`, and not `Java`. Only the runtime `korvai.rt` makes a difference. */
    val blocks = "blocks" in parts[5]

    /** For messages. */
    val name = shown(owner) + if (kind == JavaKind.NEW) "" else ".$member"

    /**
     * It is over at once whatever it is given, and runs no code but the JDK's own. So there is nothing to interrupt, and
     * nobody who could be kept waiting. An object can still be of a class that extends [owner], see [isInstantOn].
     */
    internal val isInstant = (owner in INSTANT || owner == "java.lang.System" && member in CLOCKS) &&
        (kind == JavaKind.FIELD || MethodTypeDesc.ofDescriptor(descriptor).parameterList().all { it.isPrimitive || it.descriptorString() == "Ljava/lang/String;" })

    /** Whether [isInstant] holds for a call with these arguments. A class that extends [owner] may do anything in its methods. */
    internal fun isInstantOn(given: Array<Any?>) = isInstant && (kind != JavaKind.METHOD || given[0]?.javaClass?.name == owner)

    private fun interface Conversion {
        fun convert(v: Any?, option: (Any?) -> Any?, at: Pos): Any?
    }

    private class Ready(val handle: MethodHandle, val params: List<Conversion>, val result: Conversion)

    @Volatile
    private var ready: Ready? = null

    /** Where classes come from, if not from where this one does. Every run of a program has the same. */
    @Volatile
    private var libraries: LibraryLoader? = null

    private fun ready(libraries: LibraryLoader?): Ready = ready ?: run {
        this.libraries = libraries
        Ready(handle(), parts.drop(7).map { toJava(Plan(it.substringBefore(' ')), it.substringAfter(' ')) }, fromJava(Plan(parts[6]))).also { ready = it }
    }

    private fun load(name: String): Class<*> = Class.forName(name, false, libraries ?: JavaCall::class.java.classLoader)

    /** The member as a function of an array of all arguments. */
    internal fun handle(): MethodHandle {
        val fixed = find().asFixedArity()
        return fixed.asType(fixed.type().generic()).asSpreader(Array<Any?>::class.java, fixed.type().parameterCount())
    }

    /** Java finds it in [owner]. A native executable does not look in the interfaces of a class, so this goes on to the other [holders]. */
    private fun find(): MethodHandle {
        val lookup = libraries?.lookup ?: MethodHandles.lookup()
        val type = MethodType.fromMethodDescriptorString(if (kind == JavaKind.FIELD) "()$descriptor" else descriptor, libraries ?: JavaCall::class.java.classLoader)
        var first: ReflectiveOperationException? = null
        for (holder in holders) try {
            val c = load(holder)
            return when (kind) {
                JavaKind.FIELD -> lookup.findStaticGetter(c, member, type.returnType())
                JavaKind.NEW -> lookup.findConstructor(c, type)
                JavaKind.STATIC -> lookup.findStatic(c, member, type)
                JavaKind.METHOD -> lookup.findVirtual(c, member, type)
            }
        } catch (e: ReflectiveOperationException) {
            first = first ?: e
        }
        throw first!!
    }

    override fun invoke(ctx: Ctx, args: Array<Any?>, pos: Pos): Any? {
        if (ctx.simulated) throw Panic(refusal, pos)
        ctx.token.check()
        val option = ctx.natives::option
        val given = given(args, ctx.natives.libraries, option, pos)
        return try {
            // What is converted can be Java's own kind of list, so that is part of the call.
            if (isInstantOn(given)) {
                ctx.worker.serve()
                ctx.token.check()
                call(given, option, pos)
            } else ctx.token.foreign(ctx.worker) { callBlocking(given, option, pos) }
        } catch (e: Throwable) {
            val (kinds, message) = failure(e, pos)
            ctx.natives.failWith(kinds, message, ctx, pos)
        }
    }

    // ---- For both runtimes ----

    val refusal get() = "a deterministic run cannot call Java, as '$function' does; put it behind an effect of your own, and handle that"

    /** What Java gets for [args]. [libraries] has the classes that are not the JDK's, and [option] makes an `Option` of what can be null. */
    fun given(args: Array<Any?>, libraries: LibraryLoader?, option: (Any?) -> Any?, pos: Pos): Array<Any?> {
        val r = try {
            ready(libraries)
        } catch (e: ReflectiveOperationException) {
            throw Panic("'$function' cannot call $name, which this version of Java or of the library does not have: $e", pos)
        } catch (e: TypeNotPresentException) {
            throw Panic("'$function' cannot call $name, as there is no class ${e.typeName()}", pos)
        } catch (e: LinkageError) {
            throw Panic("'$function' cannot call $name: $e", pos)
        }
        return Array(args.size) { r.params[it].convert(args[it], option, pos) }
    }

    /** Calls it. After [given], and maybe in another thread. */
    fun call(given: Array<Any?>, option: (Any?) -> Any?, pos: Pos): Any? {
        val r = ready!!
        val result: Any? = r.handle.invokeExact(given)
        return r.result.convert(result, option, pos)
    }

    /** The same for a call that is not one of [QuickJava]. The thread has to be one that only this program uses. */
    fun callBlocking(given: Array<Any?>, option: (Any?) -> Any?, pos: Pos): Any? {
        // Libraries look here for others that add to them.
        libraries?.let { Thread.currentThread().contextClassLoader = it }
        return call(given, option, pos)
    }

    /** The fields of the `JavaError` for [e], which [call] threw, or throws what else it stands for. */
    fun failure(e: Throwable, pos: Pos): Pair<List<String>, String> {
        if (e is Exit || e is StackOverflowError) throw e
        if (e !is Exception || !fails) throw Panic("'$function' failed, as $name threw $e", pos, trace(e))
        return generateSequence<Class<*>>(e.javaClass) { it.superclass }.map { it.name }.toList() - "java.lang.Object" to e.message.orEmpty()
    }

    // ---- Conversions ----

    /** Reads a plan letter by letter. */
    private class Plan(val text: String) {
        private var at = 0
        fun next() = text[at++]
        fun name() = text.substring(at, text.indexOf(',', at)).also { at += it.length + 1 }
    }

    private fun toJava(plan: Plan, param: String): Conversion = when (val c = plan.next()) {
        'J', '=' -> Conversion { v, _, _ -> v }
        'I' -> number(param, "int", Int.MIN_VALUE, Int.MAX_VALUE) { it.toInt() }
        'S' -> number(param, "short", Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()) { it.toShort() }
        'B' -> number(param, "byte", Byte.MIN_VALUE.toInt(), Byte.MAX_VALUE.toInt()) { it.toByte() }
        'F' -> Conversion { v, _, _ -> (v as Double).toFloat() }
        'T' -> Conversion { v, _, _ -> Duration.ofNanos((v as DurationV).nanos) }
        'X' -> Conversion { v, _, _ -> (v as JavaV).value }
        'O' -> toJava(plan, param).let { some -> Conversion { v, option, at -> (v as DataV).let { if (it.size == 0) null else some.convert(it[0], option, at) } } }
        'L' -> toJava(plan, param).let { item -> Conversion { v, option, at -> (v as PersistentList<*>).mapTo(ArrayList(v.size)) { item.convert(it, option, at) } } }
        'A' -> {
            val type = load(plan.name())
            val item = toJava(plan, param)
            Conversion { v, option, at ->
                v as PersistentList<*>
                @Suppress("UNCHECKED_CAST") val out = java.lang.reflect.Array.newInstance(type, v.size) as Array<Any?>
                v.forEachIndexed { i, x -> out[i] = item.convert(x, option, at) }
                out
            }
        }
        'M' -> {
            val key = toJava(plan, param)
            val value = toJava(plan, param)
            Conversion { v, option, at -> (v as PersistentMap<*, *>).entries.associateTo(LinkedHashMap()) { key.convert(it.key, option, at) to value.convert(it.value, option, at) } }
        }
        else -> error("no plan '$c'")
    }

    private fun number(param: String, type: String, min: Int, max: Int, make: (Long) -> Any) = Conversion { v, _, at ->
        if (v as Long !in min.toLong()..max.toLong()) throw Panic("'$function' got $v for '$param', which is not in the range of Java's $type", at)
        make(v)
    }

    /** Checks what it is given, since the generic types of Java promise nothing. */
    private fun fromJava(plan: Plan): Conversion = when (val c = plan.next()) {
        'U' -> Conversion { _, _, _ -> Unit }
        'N' -> result("Int") { v, _, _ -> if (v is Long || v is Int || v is Short || v is Byte) (v as Number).toLong() else null }
        'D' -> result("Double") { v, _, _ -> if (v is Double || v is Float) oneZero((v as Number).toDouble()) else null }
        'Z' -> result("Boolean") { v, _, _ -> v as? Boolean }
        'S' -> result("String") { v, _, _ -> v as? String }
        'T' -> result("Duration") { v, _, at ->
            try {
                (v as? Duration)?.let { DurationV(it.toNanos()) }
            } catch (_: ArithmeticException) {
                throw Panic("'$function' got a Duration of $v from $name, which is too long", at)
            }
        }
        'X' -> {
            val type = plan.name()
            val c = load(type)
            val name = shown(type)
            result("an object of $name") { v, _, _ -> if (c.isInstance(v)) JavaV(v, name) else null }
        }
        'O' -> fromJava(plan).let { some -> Conversion { v, option, at -> option(v?.let { some.convert(it, option, at) }) } }
        'L' -> fromJava(plan).let { item ->
            result("a List") { v, option, at ->
                val items = if (v is Array<*>) v.asList() else v as? Iterable<*>
                items?.let { persistentListOf<Any?>().builder().also { all -> it.forEach { x -> all.add(item.convert(x, option, at)) } }.build() }
            }
        }
        'M' -> {
            val key = fromJava(plan)
            val value = fromJava(plan)
            result("a Map") { v, option, at -> (v as? Map<*, *>)?.let { persistentMapOf<Any?, Any?>().builder().also { all -> it.forEach { (k, x) -> all[key.convert(k, option, at)] = value.convert(x, option, at) } }.build() } }
        }
        else -> error("no plan '$c'")
    }

    private fun result(wanted: String, make: (Any, (Any?) -> Any?, Pos) -> Any?) = Conversion { v, option, at ->
        if (v == null) throw Panic("'$function' got null from $name, and does not declare an Option there", at)
        make(v, option, at) ?: throw Panic("'$function' got an object of ${v.javaClass.typeName} from $name, and declares $wanted there", at)
    }

    companion object {
        /** The name of a class, as in a program: `a.B.C` for `a.B$C`, and `byte[]` for `[B`. */
        fun shown(name: String): String = when {
            !name.startsWith("[") -> name.replace('$', '.')
            name[1] == 'L' -> shown(name.substring(2, name.length - 1)) + "[]"
            else -> (PRIMITIVES[name[1]] ?: shown(name.substring(1))) + "[]"
        }

        private fun nameOf(d: ClassDesc): String = when {
            d.isArray -> nameOf(d.componentType()) + "[]"
            d.isPrimitive -> PRIMITIVES.getValue(d.descriptorString()[0])
            else -> d.descriptorString().removeSurrounding("L", ";").replace('/', '.')
        }

        /** See [isInstant]. Not those that hold objects, whose `toString` can run anything. */
        private val INSTANT = setOf("java.lang.Math", "java.lang.StrictMath") +
            listOf("AtomicBoolean", "AtomicInteger", "AtomicIntegerArray", "AtomicLong", "AtomicLongArray", "DoubleAdder", "LongAdder").map { "java.util.concurrent.atomic.$it" }
        private val CLOCKS = setOf("nanoTime", "currentTimeMillis")

        /** The names in the plan of a result, and in that of a parameter. */
        private val RESULTS = Regex("X([^,]*),")
        private val ARRAYS = Regex("A([^,]*),")

        val PRIMITIVES = mapOf(
            'J' to "long", 'I' to "int", 'S' to "short", 'B' to "byte", 'C' to "char", 'D' to "double", 'F' to "float", 'Z' to "boolean", 'V' to "void",
        )

        /** Where [e] and what caused it come from, up to the call from here. */
        private fun trace(e: Throwable): List<String> {
            val out = ArrayList<String>()
            for ((i, t) in generateSequence(e) { it.cause }.take(MAX_CAUSES).withIndex()) {
                if (i > 0) out += "caused by $t"
                val frames = t.stackTrace.takeWhile { f -> CALLERS.none(f.className::startsWith) }
                frames.take(MAX_FRAMES).mapTo(out) { "at $it" }
                if (frames.size > MAX_FRAMES) out += "... ${frames.size - MAX_FRAMES} more"
            }
            return out
        }

        /** What stands between the method and the program, on the JVM and in a native executable. */
        private val CALLERS = listOf("korvai.", "java.lang.invoke.", "com.oracle.svm.")

        private const val MAX_CAUSES = 5
        private const val MAX_FRAMES = 20
    }
}

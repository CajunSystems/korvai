package korvai

import java.io.File
import java.lang.classfile.Attributes
import java.lang.classfile.ClassFile
import java.lang.classfile.ClassModel
import java.lang.classfile.MethodModel
import java.lang.classfile.MethodSignature
import java.lang.classfile.Signature
import java.lang.constant.ClassDesc
import java.lang.reflect.AccessFlag
import java.util.jar.JarFile
import java.util.zip.ZipFile

/** A type in the signature of a Java method. [name] is that of the class without generics, as [Class.forName] takes it. */
private sealed class JType {
    abstract val name: String

    /** `int` and the like, and `void`. */
    class Prim(val letter: Char) : JType() {
        override val name get() = JavaCall.PRIMITIVES.getValue(letter)
    }

    /** If this [isVar], it stands for a type parameter, and [name] is what is left of that at run time. */
    class Ref(override val name: String, val args: List<JType> = emptyList(), val isVar: Boolean = false) : JType()
    class Arr(val item: JType) : JType() {
        override val name: String get() = "[" + when (item) {
            is Prim -> item.letter.toString()
            is Arr -> item.name
            is Ref -> "L${item.name};"
        }
    }

    /** Whether nothing is known of a value, so that only the call will tell. */
    val unknown get() = this is Ref && (isVar || name == OBJECT)
}

private const val OBJECT = "java.lang.Object"

/** The classes of the JDK and of [jars], read from their class files. None of their code runs. */
internal class JavaClasses(jars: List<File>, jdk: Jdk? = null) {
    class Info(val name: String, val model: ClassModel, /** Whether other modules can use its package. */ val isExported: Boolean) {
        val isInterface = model.flags().has(AccessFlag.INTERFACE)
        val isAbstract = model.flags().has(AccessFlag.ABSTRACT)
        val supers = listOfNotNull(model.superclass().orElse(null)).map { it.asInternalName().replace('/', '.') }
        val interfaces = model.interfaces().map { it.asInternalName().replace('/', '.') }
    }

    // As the JVM reads them, which can hold other classes for newer versions of it.
    private val jars by lazy { jars.map { JarFile(it, false, ZipFile.OPEN_READ, java.lang.Runtime.version()) } }
    // Only programs that use Java need one.
    private val jdk by lazy { jdk ?: Jdk.find() }
    private val known = HashMap<String, Info?>()
    val isJdkOnly = jars.isEmpty()

    /** The class with this name, where `$` stands before that of a nested class. */
    fun get(name: String): Info? = known.getOrPut(name) {
        val path = name.replace('.', '/') + ".class"
        val pack = name.substringBeforeLast('.', "")
        jdk.read(pack, path)?.let { return@getOrPut Info(name, ClassFile.of().parse(it), jdk.isExported(pack)) }
        jars.firstNotNullOfOrNull { jar -> jar.getJarEntry(path)?.let { e -> Info(name, ClassFile.of().parse(jar.getInputStream(e).use { it.readBytes() }), true) } }
    }

    fun isPublic(c: Info): Boolean {
        if (!c.isExported) return false
        val self = c.name.replace('.', '/')
        val nested = c.model.findAttribute(Attributes.innerClasses()).orElse(null)?.classes()?.firstOrNull { it.innerClass().asInternalName() == self }
            ?: return c.model.flags().has(AccessFlag.PUBLIC)
        val outer = nested.outerClass().orElse(null)?.asInternalName()?.replace('/', '.')?.let(::get) ?: return false
        return nested.has(AccessFlag.PUBLIC) && isPublic(outer)
    }

    /** Whether a value of class [a] is one of [b]. */
    fun isA(a: String, b: String): Boolean {
        if (a == b || b == OBJECT) return true
        if (a.startsWith("[")) return if (b.startsWith("[")) item(a)?.let { x -> item(b)?.let { isA(x, it) } } == true else b in setOf("java.lang.Cloneable", "java.io.Serializable")
        val c = get(a) ?: return false
        return (c.supers + c.interfaces).any { isA(it, b) }
    }

    /** What is in arrays of the class [a], unless that is `int` or the like. */
    private fun item(a: String) = a.substring(1).let { if (it.startsWith("[")) it else if (it.startsWith("L")) it.substring(1, it.length - 1) else null }
}

/** Why a declaration does not fit the class that it is about. */
internal open class JavaMismatch(val msg: String, val fix: String? = null) : Exception(msg)

/** The same for all declarations, as there is nothing to look classes up in. */
internal class NoJdk(msg: String, fix: String) : JavaMismatch(msg, fix)

/** Finds what the declarations of `extern` types and functions mean in Java. Works for the module that has the [prelude]. */
internal class JavaBinder(private val prelude: Module, private val classes: JavaClasses) {
    /** A method or constructor. */
    private inner class Method(val owner: JavaClasses.Info, val model: MethodModel, val kind: JavaKind) {
        val name: String = model.methodName().stringValue()
        val isVarargs = model.flags().has(AccessFlag.VARARGS)
        val throws = model.findAttribute(Attributes.exceptions()).orElse(null)?.exceptions()?.map { it.asInternalName().replace('/', '.') }.orEmpty()
        val declared: List<JType>
        val result: JType

        init {
            val erased = model.methodTypeSymbol()
            val generic = model.findAttribute(Attributes.signature()).orElse(null)?.asMethodSignature()
            // They differ for constructors that take more than what the source says.
            val fits = generic != null && generic.arguments().size == erased.parameterCount()
            declared = erased.parameterList().mapIndexed { i, d -> if (fits) type(generic!!.arguments()[i], d) else type(d) }
            result = when (kind) {
                JavaKind.NEW -> JType.Ref(owner.name)
                else -> if (generic != null) type(generic.result(), erased.returnType()) else type(erased.returnType())
            }
        }

        /** With the object that it is a method of. */
        val params = if (kind == JavaKind.METHOD) listOf(JType.Ref(owner.name)) + declared else declared

        override fun toString(): String {
            val ps = declared.mapIndexed { i, t -> shown(t).let { if (isVarargs && i == declared.size - 1) it.removeSuffix("[]") + "..." else it } }.joinToString(", ", "(", ")")
            return when (kind) {
                JavaKind.NEW -> "new ${JavaCall.shown(owner.name)}$ps"
                JavaKind.STATIC -> "static ${shown(result)} $name$ps"
                else -> "${shown(result)} $name$ps"
            }
        }
    }

    // ---- Classes ----

    /** The name of the class that [written] means, as [Class.forName] takes it. */
    fun classOf(written: String): String {
        if (written.endsWith("[]")) {
            val item = written.removeSuffix("[]")
            val letter = JavaCall.PRIMITIVES.entries.firstOrNull { it.value == item && it.key != 'V' }?.key
            return "[" + (letter ?: classOf(item).let { if (it.startsWith("[")) it else "L$it;" })
        }
        return find(written).name
    }

    private fun find(written: String): JavaClasses.Info {
        // The last names can be those of nested classes.
        val parts = written.split('.')
        val c = (parts.size downTo 1).firstNotNullOfOrNull { n -> classes.get(parts.take(n).joinToString(".") + parts.drop(n).joinToString("") { "$$it" }) }
            ?: throw JavaMismatch(
                if (classes.isJdkOnly) "the JDK has no class $written" else "neither the JDK nor the class path has a class $written",
                if (parts.size == 1) "write it with its package, as in java.net.URI" else if (classes.isJdkOnly && parts[0] != "java") "if it is from a library, name its jar with --class-path" else null,
            )
        if (!classes.isPublic(c)) throw JavaMismatch("the class $written is not public")
        return c
    }

    // ---- Functions ----

    /** Finds what [d] stands for, whose type is [type]. */
    fun bind(d: FunDecl, type: TFun): JavaCall {
        val java = d.java!!
        val owner = find(java.owner.name)
        val fails = checkRow(d, type)
        val signature = "(" + type.params.joinToString(", ") { TypePrinter().show(it) } + ")"
        val name = java.member
        val all = if (name == "new") constructors(owner) else methods(owner, name)
        val shownOwner = JavaCall.shown(owner.name)
        val target = "$shownOwner.$name"

        val fitting = all.filter { m -> plans(m, type.params) != null }
        val m = choose(fitting.filter { it.kind != JavaKind.METHOD }, type) to choose(fitting.filter { it.kind == JavaKind.METHOD }, type)
        if (m.first != null && m.second != null)
            throw JavaMismatch("'${d.name}' could be two methods of $shownOwner: ${m.first} and ${m.second}")
        val found = m.first ?: m.second
        if (found == null) {
            if (type.params.isEmpty() && name != "new") field(owner, name)?.let { t ->
                checkQuick(d, type, JavaKind.FIELD, owner, name, descriptor(t))
                return call(d, JavaKind.FIELD, owner, name, descriptor(t), fails, result(d, type, t, target), emptyList(), blocks(type))
            }
            if (all.isEmpty()) throw JavaMismatch(if (name == "new") "$shownOwner has no public constructor" else "$shownOwner has no public method '$name'" + if (type.params.isEmpty()) ", and no static field of that name" else "")
            val odd = type.params.withIndex().firstOrNull { (_, t) -> !canPass(t) }
            throw JavaMismatch(
                if (odd != null) "'${d.params[odd.index].name}' has the type ${TypePrinter().show(odd.value)}, which cannot be given to Java"
                else (if (name == "new") "no constructor of $shownOwner" else "no method '$name' of $shownOwner") + " takes $signature",
                "it has " + all.take(MAX_SHOWN).joinToString("; ") + if (all.size > MAX_SHOWN) "; and ${all.size - MAX_SHOWN} more" else "",
            )
        }
        if (found.kind == JavaKind.NEW && owner.isAbstract) throw JavaMismatch("$shownOwner is abstract, so it has no objects of its own")
        val checked = found.throws.firstOrNull { !classes.isA(it, "java.lang.RuntimeException") && !classes.isA(it, "java.lang.Error") }
        if (checked != null && !fails) throw JavaMismatch("$target can throw ${JavaCall.shown(checked)}, which '${d.name}' does not say", "add Fail[JavaError] to its row")
        val descriptor = found.model.methodType().stringValue()
        checkQuick(d, type, found.kind, owner, name, descriptor)
        val plan = if (found.kind == JavaKind.NEW && isJava(type.result) == null) null else result(d, type, found.result, target)
        if (plan == null) throw JavaMismatch("'new' gives a $shownOwner, but '${d.name}' gives ${TypePrinter().show(type.result)}", "declare extern type T = \"$shownOwner\" and let it give a T")
        // One that stands for the varargs can be left out.
        if (found.isVarargs && isList(type.params.last())) d.params.last().let { p -> if (p.default == null) p.default = ListExpr(emptyList(), p.pos) }
        val params = plans(found, type.params)!!.zip(d.params) { plan, p -> "$plan ${p.name}" }
        return call(d, found.kind, owner, if (name == "new") "<init>" else name, descriptor, fails, plan, params, blocks(type))
    }

    private fun call(d: FunDecl, kind: JavaKind, owner: JavaClasses.Info, member: String, descriptor: String, fails: Boolean, result: String, params: List<String>, blocks: Boolean) =
        JavaCall((listOf(d.name, kind.name, holders(owner, kind, member, descriptor), member, descriptor, listOfNotNull("fails".takeIf { fails }, "blocks".takeIf { blocks }).joinToString(" "), result) + params).joinToString("\n"))

    private fun checkQuick(d: FunDecl, type: TFun, kind: JavaKind, owner: JavaClasses.Info, member: String, descriptor: String) {
        if (!blocks(type) && !QuickJava.isQuick(kind, owner.name, member, descriptor)) throw JavaMismatch(
            "${JavaCall.shown(owner.name)}.$member may block, so '${d.name}' needs Blocking in its row and not Java",
            "Java is only for what never waits, such as the methods of Math, String, collections and java.time",
        )
    }

    private fun blocks(type: TFun) = labels(type.row).first.any { it.key === prelude.effects["Blocking"] }

    /** Whether it has `Fail[JavaError]`. It must have `Java` or `Blocking` too, and nothing else. */
    private fun checkRow(d: FunDecl, type: TFun): Boolean {
        val (ls, tail) = labels(type.row)
        val calls = ls.count { it.key === prelude.effects["Java"] || it.key === prelude.effects["Blocking"] }
        if (calls == 0) throw JavaMismatch("'${d.name}' calls Java, which its row does not say", "add Blocking to it, as in / {Blocking}, or Java if it never waits for anything")
        if (calls > 1) throw JavaMismatch("'${d.name}' has both Java and Blocking in its row", "leave out Java, unless it never waits for anything")
        for (l in ls) when {
            l.key === prelude.effects["Java"] || l.key === prelude.effects["Blocking"] -> Unit
            l.key === prelude.effects["Fail"] -> if ((prune(l.args[0]) as? TCon)?.decl !== prelude.types["JavaError"]) throw JavaMismatch("a function of Java fails with a JavaError and nothing else", "write Fail[JavaError], and use mapFail where it is called")
            else -> throw JavaMismatch("a function of Java cannot perform ${l.name}")
        }
        if (tail !== REmpty) throw JavaMismatch("a function of Java cannot perform other effects")
        return ls.size > 1
    }

    private fun result(d: FunDecl, type: TFun, t: JType, target: String): String = fromJava(type.result, t) ?: throw JavaMismatch(
        "$target gives ${if (t is JType.Prim && t.letter == 'V') "nothing" else shown(t)}, which cannot be the ${TypePrinter().show(type.result)} that '${d.name}' gives",
        if (t is JType.Prim) (NATURAL[t.letter])?.let { "let it give $it" } else null,
    )

    /** The one that takes as much as each of the others, if several fit. */
    private fun choose(ms: List<Method>, type: TFun): Method? {
        if (ms.size < 2) return ms.firstOrNull()
        return ms.firstOrNull { m -> ms.all { o -> m.params.zip(o.params).all { (p, q) -> atLeast(p, q) } } }
            ?: throw JavaMismatch("${ms.size} methods take (${type.params.joinToString(", ") { TypePrinter().show(it) }}), and none of them is the best: ${ms.joinToString("; ")}")
    }

    /** Whether [p] is as good as [q] for a value that fits both: a type that holds more of its values, or the one closer to it. */
    private fun atLeast(p: JType, q: JType): Boolean {
        for (order in WIDEST) {
            val i = order.indexOf(p.name)
            val j = order.indexOf(q.name)
            if (i >= 0 || j >= 0) return i >= 0 && (j < 0 || i <= j)
        }
        // Those that take a list as it is come before arrays, as in String.join.
        fun isList(t: JType) = t.name != OBJECT && t is JType.Ref && classes.isA("java.util.List", t.name)
        return isList(p) && q is JType.Arr || classes.isA(p.name, q.name)
    }

    // ---- Members ----

    private fun isPublic(m: MethodModel) = m.flags().has(AccessFlag.PUBLIC) && !m.flags().has(AccessFlag.SYNTHETIC)

    private fun constructors(c: JavaClasses.Info) = c.model.methods().filter { it.methodName().equalsString("<init>") && isPublic(it) }.map { Method(c, it, JavaKind.NEW) }

    /** With those that [c] gets from its superclasses and interfaces, of which static ones only come from classes. */
    private fun methods(c: JavaClasses.Info, name: String): List<Method> {
        val out = LinkedHashMap<String, Method>()
        val seen = HashSet<String>()
        fun visit(k: JavaClasses.Info) {
            if (!seen.add(k.name)) return
            for (m in k.model.methods()) if (m.methodName().equalsString(name) && isPublic(m)) {
                val static = m.flags().has(AccessFlag.STATIC)
                if (static && k.isInterface && k !== c) continue
                // Java finds it through c, even if the class that has it is not public.
                out.getOrPut(m.methodType().stringValue().substringBefore(')')) { Method(c, m, if (static) JavaKind.STATIC else JavaKind.METHOD) }
            }
            (k.supers + k.interfaces).forEach { n -> classes.get(n)?.let(::visit) }
        }
        visit(c)
        return out.values.toList()
    }

    /** [c], and all above it where the member is public, with commas between them. */
    private fun holders(c: JavaClasses.Info, kind: JavaKind, member: String, descriptor: String): String {
        val out = linkedSetOf(c.name)
        val seen = HashSet<String>()
        fun visit(k: JavaClasses.Info) {
            if (!seen.add(k.name)) return
            val has = if (kind == JavaKind.FIELD) k.model.fields().any { it.fieldName().equalsString(member) && it.fieldType().equalsString(descriptor) && it.flags().has(AccessFlag.PUBLIC) }
            else k.model.methods().any { it.methodName().equalsString(member) && it.methodType().equalsString(descriptor) && isPublic(it) }
            if (has) out += k.name
            (k.supers + k.interfaces).forEach { n -> classes.get(n)?.let(::visit) }
        }
        if (kind != JavaKind.NEW) visit(c)
        return out.joinToString(",")
    }

    /** The type of the public static field [name]. */
    private fun field(c: JavaClasses.Info, name: String): JType? {
        val f = c.model.fields().firstOrNull { it.fieldName().equalsString(name) && it.flags().has(AccessFlag.PUBLIC) && it.flags().has(AccessFlag.STATIC) }
        if (f == null) return (c.supers + c.interfaces).firstNotNullOfOrNull { n -> classes.get(n)?.let { field(it, name) } }
        return f.findAttribute(Attributes.signature()).orElse(null)?.let { type(it.asTypeSignature(), f.fieldTypeSymbol()) } ?: type(f.fieldTypeSymbol())
    }

    // ---- Types of Java ----

    private fun type(d: ClassDesc): JType = when {
        d.isPrimitive -> JType.Prim(d.descriptorString()[0])
        d.isArray -> JType.Arr(type(d.componentType()))
        else -> JType.Ref(d.descriptorString().removeSurrounding("L", ";").replace('/', '.'))
    }

    /** [s], of which [erased] is left at run time, if that is known. */
    private fun type(s: Signature, erased: ClassDesc?): JType = when (s) {
        is Signature.BaseTypeSig -> JType.Prim(s.baseType())
        is Signature.ArrayTypeSig -> JType.Arr(type(s.componentSignature(), erased?.componentType()))
        is Signature.TypeVarSig -> JType.Ref(erased?.let { type(it).name } ?: OBJECT, isVar = true)
        is Signature.ClassTypeSig -> JType.Ref(
            type(s.classDesc()).name,
            s.typeArgs().map { a -> if (a is Signature.TypeArg.Bounded) type(a.boundType(), null) else JType.Ref(OBJECT) },
        )
    }

    private fun descriptor(t: JType) = when (t) {
        is JType.Prim -> t.letter.toString()
        is JType.Arr -> t.name.replace('.', '/')
        is JType.Ref -> "L${t.name.replace('.', '/')};"
    }

    private fun shown(t: JType) = JavaCall.shown(t.name).let { n -> if (n.startsWith("java.lang.") && n.indexOf('.', 10) < 0) n.substring(10) else n }

    // ---- How values are converted ----

    /** The class of Java that [t] stands for, or null if it is another type. */
    private fun isJava(t: Ty): String? = (prune(t) as? TCon)?.decl?.java?.let { classOf(it.name) }
    private fun isCon(t: TCon, name: String) = t.decl === prelude.types[name]

    private fun isList(t: Ty) = (prune(t) as? TCon)?.let { isCon(it, "List") } == true
    private fun canPass(t: Ty) = toJava(t, JType.Ref(OBJECT)) != null

    private fun plans(m: Method, ts: List<Ty>): List<String>? =
        if (m.params.size != ts.size) null else m.params.zip(ts) { j, t -> toJava(t, j) ?: return null }

    /** How a value of type [t] becomes one of [j], as a plan for [JavaCall], or null if it cannot. */
    private fun toJava(t: Ty, j: JType): String? {
        val p = prune(t) as? TCon ?: return null
        fun takes(natural: String) = j !is JType.Prim && classes.isA(natural, j.name)
        return when {
            isCon(p, "Int") -> INTS[j.name]?.toString() ?: "J".takeIf { takes("java.lang.Long") }
            isCon(p, "Double") -> when {
                j.name == "float" || j.name == "java.lang.Float" -> "F"
                else -> "=".takeIf { j.name == "double" || takes("java.lang.Double") }
            }
            isCon(p, "Boolean") -> "=".takeIf { j.name == "boolean" || takes("java.lang.Boolean") }
            isCon(p, "String") -> "=".takeIf { takes("java.lang.String") }
            isCon(p, "Duration") -> "T".takeIf { takes("java.time.Duration") }
            isCon(p, "Bytes") -> "Y".takeIf { takes("[B") }
            isCon(p, "Option") -> if (j is JType.Prim) null else toJava(p.args[0], j)?.takeIf { it[0] != 'O' }?.let { "O$it" }
            isCon(p, "List") -> when {
                j is JType.Arr -> if (j.item is JType.Prim) null else toJava(p.args[0], j.item)?.let { "A${j.item.name},$it" }
                takes("java.util.List") -> toJava(p.args[0], (j as JType.Ref).args.singleOrNull() ?: JType.Ref(OBJECT))?.let { "L$it" }
                else -> null
            }
            isCon(p, "Map") -> if (!takes("java.util.Map")) null else {
                val (k, v) = (j as JType.Ref).args.takeIf { it.size == 2 } ?: List(2) { JType.Ref(OBJECT) }
                toJava(p.args[0], k)?.let { a -> toJava(p.args[1], v)?.let { "M$a$it" } }
            }
            else -> isJava(p)?.let { c -> "X".takeIf { takes(c) } }
        }
    }

    /** The other way round. If nothing is known of [j], this trusts [t], and the call checks it. */
    private fun fromJava(t: Ty, j: JType): String? {
        val p = prune(t) as? TCon ?: return null
        fun gives(vararg names: String) = j.unknown || j.name in names
        return when {
            isCon(p, "Unit") -> "U".takeIf { j.name == "void" }
            j.name == "void" -> null
            isCon(p, "Int") -> "N".takeIf { j.unknown || j.name in INTS }
            isCon(p, "Double") -> "D".takeIf { gives("double", "float", "java.lang.Double", "java.lang.Float") }
            isCon(p, "Boolean") -> "Z".takeIf { gives("boolean", "java.lang.Boolean") }
            isCon(p, "String") -> "S".takeIf { gives("java.lang.String") }
            isCon(p, "Duration") -> "T".takeIf { gives("java.time.Duration") }
            isCon(p, "Bytes") -> "Y".takeIf { gives("[B") }
            isCon(p, "Option") -> if (j is JType.Prim) null else fromJava(p.args[0], j)?.takeIf { it[0] != 'O' }?.let { "O$it" }
            isCon(p, "List") -> when {
                j is JType.Arr -> if (j.item is JType.Prim) null else fromJava(p.args[0], j.item)
                j is JType.Ref && (j.unknown || j.name == "java.lang.Iterable" || classes.isA(j.name, "java.util.Collection")) ->
                    fromJava(p.args[0], j.args.singleOrNull() ?: JType.Ref(OBJECT))
                else -> null
            }?.let { "L$it" }
            isCon(p, "Map") -> if (j !is JType.Ref || !j.unknown && !classes.isA(j.name, "java.util.Map")) null else {
                val (k, v) = j.args.takeIf { it.size == 2 } ?: List(2) { JType.Ref(OBJECT) }
                fromJava(p.args[0], k)?.let { a -> fromJava(p.args[1], v)?.let { "M$a$it" } }
            }
            else -> isJava(p)?.let { c -> "X$c,".takeIf { j !is JType.Prim && (j.unknown || classes.isA(j.name, c)) } }
        }
    }

    private companion object {
        const val MAX_SHOWN = 5

        val INTS = mapOf(
            "long" to 'J', "int" to 'I', "short" to 'S', "byte" to 'B',
            "java.lang.Long" to 'J', "java.lang.Integer" to 'I', "java.lang.Short" to 'S', "java.lang.Byte" to 'B',
        )

        /** Of types that a value of Korvai fits, the first is the best. */
        val WIDEST = listOf(INTS.keys.toList(), listOf("double", "float", "java.lang.Double", "java.lang.Float"), listOf("boolean", "java.lang.Boolean"))

        val NATURAL = mapOf('J' to "Int", 'I' to "Int", 'S' to "Int", 'B' to "Int", 'D' to "Double", 'F' to "Double", 'Z' to "Boolean", 'V' to "Unit")
    }
}

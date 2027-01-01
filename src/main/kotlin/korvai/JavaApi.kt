package korvai

import java.lang.classfile.ClassFile
import java.lang.classfile.ClassFile.ACC_FINAL
import java.lang.classfile.ClassFile.ACC_PRIVATE
import java.lang.classfile.ClassFile.ACC_PUBLIC
import java.lang.classfile.ClassFile.ACC_STATIC
import java.lang.classfile.ClassFile.ACC_SYNTHETIC
import java.lang.classfile.MethodSignature
import java.lang.classfile.TypeKind
import java.lang.classfile.attribute.MethodParameterInfo
import java.lang.classfile.attribute.MethodParametersAttribute
import java.lang.classfile.attribute.SignatureAttribute
import java.lang.classfile.attribute.SourceFileAttribute
import java.lang.constant.ClassDesc
import java.lang.constant.ConstantDesc
import java.lang.constant.ConstantDescs
import java.lang.constant.MethodTypeDesc
import java.util.Optional

/** Why there can be no Java classes for a program, whatever its functions are. */
internal class NoLibrary(msg: String) : Exception(msg)

/**
 * The classes through which Java calls the program [main], which was in a file called [name]: one in the package [pack] for each of its modules, with a
 * static method for each `pub` function whose types Java has too, and whose effects have default handlers. They hand
 * everything on to a `korvai.library.Library`, whose files are in [folder].
 */
internal class JavaApi(main: Module, private val prelude: Module, name: String, pack: String?) {
    /** A type in Java, with its [descriptor], its [signature] if it is generic, and its [shape] for [Shape]. */
    private class Type(val descriptor: ClassDesc, val signature: String, val shape: String)

    private class Method(val d: FunDecl, val result: Type, val params: List<Type>)
    private class JavaClass(val name: String, val module: Module, val methods: List<Method>)

    /** The functions that are left out, and why. */
    val missing = ArrayList<Pair<FunDecl, String>>()

    /** Two libraries can have the same package, so what is not for users has this in its name. */
    private val id = name.filter(Character::isJavaIdentifierPart)
    private val pack = pack ?: id.lowercase()
    private val binder = JavaBinder(prelude, main.libraries.classes)
    private val classes: List<JavaClass>
    val folder = "META-INF/korvai/${this.pack}.$id/"

    init {
        if (!this.pack.split('.').all(::isName)) throw NoLibrary("'${this.pack}' cannot be a package of Java; name another with --package")
        if (this.pack.substringBefore('.') == "java") throw NoLibrary("only Java itself has packages that start with java; name another with --package")
        classes = (inOrder(main, prelude) - prelude).filter { !it.foreign }.mapNotNull { m ->
            val methods = m.decls.filterIsInstance<FunDecl>().filter { it.isPub }.mapNotNull { d ->
                try {
                    method(d)
                } catch (e: JavaMismatch) {
                    missing += d to e.msg
                    null
                }
            }
            if (methods.isEmpty()) null else JavaClass(nameOf(m.name.ifEmpty { name }, m), m, methods)
        }
        classes.groupBy { it.name.lowercase() }.values.firstOrNull { it.size > 1 }?.let { (a, b) ->
            throw NoLibrary("the modules in ${a.module.decls[0].pos.file} and ${b.module.decls[0].pos.file} would both be the class ${a.name}; rename one of the files")
        }
        for (c in classes) c.module.exports = c.methods.map { it.d }
    }

    /** The names of the classes, each with those of its methods. */
    val names get() = classes.map { c -> c.name to c.methods.map { it.d.name } }

    private fun isName(s: String) = s.isNotEmpty() && Character.isJavaIdentifierStart(s[0]) && s.all(Character::isJavaIdentifierPart) && s !in KEYWORDS

    private fun nameOf(module: String, m: Module): String {
        val path = module.split('.')
        val simple = path.last().split(Regex("[^\\p{L}\\p{Nd}]+")).joinToString("") { it.replaceFirstChar(Char::uppercaseChar) }
        val folders = path.dropLast(1)
        (folders + simple).firstOrNull { !isName(it) }?.let { throw NoLibrary("${m.decls[0].pos.file} cannot be a class of Java, as '$it' cannot be a name there; rename it") }
        return (listOf(pack) + folders + simple).joinToString(".")
    }

    // ---- What Java can call ----

    private fun method(d: FunDecl): Method {
        fun no(why: String): Nothing = throw JavaMismatch(why)
        if (d.body == null) no("it is a function of Java already")
        if (d.name in KEYWORDS) no("'${d.name}' is a keyword of Java")
        if (d.typeParams.isNotEmpty()) no("it has type parameters")
        val type = d.signature
        for (l in labels(type.row).first) if (l.key !in prelude.effects.values || l.name in NO_DEFAULT) no("nothing handles its effect ${l.name}")
        val params = type.params.zip(d.params) { t, p -> type(t) ?: no("'${p.name}' has the type ${TypePrinter().show(t)}, which Java does not have") }
        if (params.sumOf { if (it.shape in "JD") 2 else 1 as Int } > MAX_SLOTS) no("it has more parameters than Java allows")
        val result = if (isCon(type.result, "Unit")) Type(ConstantDescs.CD_void, "V", "U")
        else type(type.result) ?: no("its result has the type ${TypePrinter().show(type.result)}, which Java does not have")
        return Method(d, result, params)
    }

    private fun isCon(t: Ty, name: String) = (prune(t) as? TCon)?.decl === prelude.types[name]

    /** Null if Java has no such type. */
    private fun type(t: Ty): Type? {
        val p = prune(t) as? TCon ?: return null
        PRIMITIVES.entries.firstOrNull { isCon(p, it.key) }?.let { return it.value }
        return item(p, optional = false)
    }

    /** The same where only objects can be, as in a list. Then an Int is a `Long`. */
    private fun item(t: Ty, optional: Boolean = true): Type? {
        val p = prune(t) as? TCon ?: return null
        fun of(java: String, shape: String, items: List<Type> = emptyList()) = ClassDesc.of(java).let { c ->
            Type(c, c.descriptorString().removeSuffix(";") + (if (items.isEmpty()) "" else items.joinToString("", "<", ">") { it.signature }) + ";", shape + items.joinToString("") { it.shape })
        }
        return when {
            isCon(p, "Int") -> of("java.lang.Long", "J")
            isCon(p, "Double") -> of("java.lang.Double", "D")
            isCon(p, "Boolean") -> of("java.lang.Boolean", "Z")
            isCon(p, "String") -> of("java.lang.String", "S")
            isCon(p, "Duration") -> of("java.time.Duration", "T")
            isCon(p, "Bytes") -> Type(ConstantDescs.CD_byte.arrayType(), "[B", "Y")
            isCon(p, "Option") -> item(p.args[0])?.takeIf { it.shape[0] != 'O' }?.let { Type(it.descriptor, it.signature, "O" + it.shape) }
            isCon(p, "List") -> item(p.args[0])?.let { of("java.util.List", "L", listOf(it)) }
            isCon(p, "Map") -> item(p.args[0])?.let { k -> item(p.args[1])?.let { v -> of("java.util.Map", "M", listOf(k, v)) } }
            p.decl.java != null -> binder.classOf(p.decl.java.name).let { c ->
                val d = ClassDesc.ofDescriptor(if (c.startsWith("[")) c.replace('.', '/') else "L${c.replace('.', '/')};")
                Type(d, d.descriptorString(), "X$c,")
            }
            else -> null
        }
    }

    // ---- The classes ----

    /** What [Embedded] reads. */
    fun exports(): String = classes.flatMap { c ->
        c.methods.mapIndexed { i, m ->
            val at = m.d.pos
            (listOf(CompiledModule.className(c.module.name), i, "${c.name}.${m.d.name}", c.module.place(at.file), at.line, at.col, m.result.shape) + m.params.map { it.shape }).joinToString("\t")
        }
    }.joinToString("\n")

    /** All class files, by the paths that they have in the jar. */
    fun files(): Map<String, ByteArray> = classes.associate { it.name.replace('.', '/') + ".class" to file(it) } + (holder.path to ClassFile.of().build(holder) { cb ->
        // All of the classes share one.
        cb.withFlags(ACC_PUBLIC or ACC_FINAL or ACC_SYNTHETIC)
        cb.withField("library", LIBRARY, ACC_PUBLIC or ACC_STATIC or ACC_FINAL)
        cb.withMethodBody("<clinit>", MethodTypeDesc.of(ConstantDescs.CD_void), ACC_STATIC) { b ->
            b.new_(LIBRARY).dup().loadConstant(holder as ConstantDesc).loadConstant(folder as Any as ConstantDesc)
            b.invokespecial(LIBRARY, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Class, ConstantDescs.CD_String))
            b.putstatic(holder, "library", LIBRARY).return_()
        }
    })

    private val holder = ClassDesc.of("${this.pack}.\$$id")
    private val ClassDesc.path get() = descriptorString().removeSurrounding("L", ";") + ".class"

    private fun file(c: JavaClass) = ClassFile.of().build(ClassDesc.of(c.name)) { cb ->
        cb.withFlags(ACC_PUBLIC or ACC_FINAL)
        cb.with(SourceFileAttribute.of(c.module.decls[0].pos.file.replace('\\', '/').substringAfterLast('/')))
        cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void), ACC_PRIVATE) {
            it.aload(0).invokespecial(ConstantDescs.CD_Object, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void)).return_()
        }
        for (m in c.methods) cb.withMethod(m.d.name, MethodTypeDesc.of(m.result.descriptor, m.params.map { it.descriptor }), ACC_PUBLIC or ACC_STATIC) { mb ->
            mb.with(SignatureAttribute.of(MethodSignature.parseFrom(m.params.joinToString("", "(", ")") { it.signature } + m.result.signature)))
            mb.with(MethodParametersAttribute.of(m.d.params.map { MethodParameterInfo.ofParameter(Optional.of(it.name), 0) }))
            mb.withCode { b ->
                b.getstatic(holder, "library", LIBRARY).loadConstant("${c.name}.${m.d.name}" as Any as ConstantDesc)
                b.loadConstant(m.params.size).anewarray(ConstantDescs.CD_Object)
                m.params.forEachIndexed { i, p ->
                    b.dup().loadConstant(i).loadLocal(TypeKind.from(p.descriptor), b.parameterSlot(i))
                    BOXES[p.descriptor]?.let { box -> b.invokestatic(box, "valueOf", MethodTypeDesc.of(box, p.descriptor)) }
                    b.aastore()
                }
                b.invokevirtual(LIBRARY, "call", MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_String, ConstantDescs.CD_Object.arrayType()))
                val r = m.result.descriptor
                if (r == ConstantDescs.CD_void) b.pop().return_() else {
                    val box = BOXES[r]
                    b.checkcast(box ?: r)
                    if (box != null) b.invokevirtual(box, r.displayName() + "Value", MethodTypeDesc.of(r))
                    b.return_(TypeKind.from(r))
                }
            }
        }
    }

    private companion object {
        val LIBRARY: ClassDesc = ClassDesc.of("korvai.library.Library")
        val BOXES = mapOf(
            ConstantDescs.CD_long to ConstantDescs.CD_Long, ConstantDescs.CD_double to ConstantDescs.CD_Double, ConstantDescs.CD_boolean to ConstantDescs.CD_Boolean,
        )
        val PRIMITIVES = mapOf("Int" to Type(ConstantDescs.CD_long, "J", "J"), "Double" to Type(ConstantDescs.CD_double, "D", "D"), "Boolean" to Type(ConstantDescs.CD_boolean, "Z", "Z"))

        const val MAX_SLOTS = 255
        val KEYWORDS = setOf(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const", "continue", "default", "do", "double", "else", "enum",
            "extends", "false", "final", "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int", "interface", "long", "native", "new",
            "null", "package", "private", "protected", "public", "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this", "throw",
            "throws", "transient", "true", "try", "void", "volatile", "while", "_",
        )
    }
}

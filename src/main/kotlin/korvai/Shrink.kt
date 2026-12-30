package korvai

import java.lang.classfile.Attributes
import java.lang.classfile.ClassFile
import java.lang.classfile.ClassModel
import java.lang.classfile.ClassTransform
import java.lang.classfile.CodeElement
import java.lang.classfile.MethodModel
import java.lang.classfile.Opcode
import java.lang.classfile.instruction.ConstantInstruction
import java.lang.classfile.instruction.ExceptionCatch
import java.lang.classfile.instruction.FieldInstruction
import java.lang.classfile.instruction.InvokeDynamicInstruction
import java.lang.classfile.instruction.InvokeInstruction
import java.lang.classfile.instruction.NewMultiArrayInstruction
import java.lang.classfile.instruction.NewObjectInstruction
import java.lang.classfile.instruction.NewReferenceArrayInstruction
import java.lang.classfile.instruction.TypeCheckInstruction
import java.lang.constant.ClassDesc
import java.lang.constant.DirectMethodHandleDesc
import java.lang.constant.DynamicConstantDesc
import java.lang.constant.MethodTypeDesc
import java.lang.reflect.AccessFlag

/** Whose static functions can go one by one: Kotlin keeps all of them for a purpose, such as arrays, in a few classes. */
internal val LIBRARIES = listOf("kotlin/", "kotlinx/")

/**
 * Takes the classes out of [entries], the files of a jar, that the classes [roots] do not need, and from those of the
 * libraries the static functions. What is looked up by name while a program runs has to be in [roots], or be a class
 * that a string constant names. The [whole] libraries stay as they are.
 */
internal fun shrink(entries: MutableMap<String, ByteArray>, roots: List<String>, whole: List<String> = emptyList()) = Shrinker(entries, LIBRARIES - whole.toSet()).run {
    (roots + entries.keys.filter { p -> whole.any(p::startsWith) && p.endsWith(".class") }.map { it.removeSuffix(".class") }).forEach(::needClass)
    finish()
}

private class Shrinker(private val entries: MutableMap<String, ByteArray>, private val libraries: List<String>) {
    private val file = ClassFile.of()
    private val models = HashMap<String, ClassModel>()

    /** The static functions that are called somewhere, by name and type: what class has them is not always the one that a call names. */
    private val called = HashSet<String>()

    /** Static functions of classes that are needed, which nothing has called yet. */
    private val idle = HashMap<String, MutableList<MethodModel>>()
    private val queue = ArrayDeque<MethodModel>()

    fun finish() {
        while (queue.isNotEmpty()) queue.removeFirst().let(::follow)
        val unused = idle.values.flatten().groupBy { it.parent().get().thisClass().asInternalName() }
        for (path in entries.keys.filter { it.endsWith(".class") }) {
            val name = path.removeSuffix(".class")
            val model = models[name]
            if (model == null) entries -= path
            else unused[name]?.toSet()?.let { gone -> entries[path] = file.transformClass(model, ClassTransform.dropping { it in gone }) }
        }
    }

    fun needClass(name: String) {
        if (name in models) return
        val c = file.parse(entries["$name.class"] ?: return)
        models[name] = c
        c.superclass().ifPresent { needClass(it.asInternalName()) }
        c.interfaces().forEach { needClass(it.asInternalName()) }
        // Private members can only be used from a class nearby if this is there.
        c.findAttribute(Attributes.nestHost()).ifPresent { needClass(it.nestHost().asInternalName()) }
        c.fields().forEach { need(it.fieldTypeSymbol()) }
        for (m in c.methods()) {
            val key = key(m.methodName().stringValue(), m.methodType().stringValue())
            if (canGo(name, m) && key !in called) idle.getOrPut(key, ::ArrayList) += m else queue += m
        }
    }

    /** `values` and `valueOf` are also looked up by the JDK, for enums. */
    private fun canGo(owner: String, m: MethodModel) = libraries.any(owner::startsWith) && m.flags().has(AccessFlag.STATIC) &&
        m.methodName().stringValue() !in setOf("<clinit>", "values", "valueOf")

    private fun key(name: String, type: String) = name + type

    private fun call(name: String, type: String) {
        val key = key(name, type)
        if (called.add(key)) idle.remove(key)?.let(queue::addAll)
    }

    private fun follow(m: MethodModel) {
        need(m.methodTypeSymbol())
        m.code().ifPresent { it.forEach(::follow) }
    }

    private fun follow(e: CodeElement) {
        when (e) {
            is InvokeInstruction -> {
                needClass(e.owner().asSymbol())
                need(e.typeSymbol())
                if (e.opcode() == Opcode.INVOKESTATIC) call(e.name().stringValue(), e.type().stringValue())
            }
            is InvokeDynamicInstruction -> {
                need(e.typeSymbol())
                need(e.bootstrapMethod())
                e.bootstrapArgs().forEach(::need)
            }
            is FieldInstruction -> {
                needClass(e.owner().asSymbol())
                need(e.typeSymbol())
            }
            is ConstantInstruction -> need(e.constantValue())
            is NewObjectInstruction -> needClass(e.className().asSymbol())
            is NewReferenceArrayInstruction -> needClass(e.componentType().asSymbol())
            is NewMultiArrayInstruction -> needClass(e.arrayType().asSymbol())
            is TypeCheckInstruction -> needClass(e.type().asSymbol())
            is ExceptionCatch -> e.catchType().ifPresent { needClass(it.asSymbol()) }
            else -> Unit
        }
    }

    private fun needClass(c: ClassDesc) {
        if (c.isArray) needClass(c.componentType()) else if (c.isClassOrInterface) needClass(c.descriptorString().removeSurrounding("L", ";"))
    }

    private fun need(c: Any?) {
        when (c) {
            is ClassDesc -> needClass(c)
            is MethodTypeDesc -> {
                needClass(c.returnType())
                c.parameterList().forEach(::needClass)
            }
            is DirectMethodHandleDesc -> {
                needClass(c.owner())
                if (c.kind() == DirectMethodHandleDesc.Kind.STATIC || c.kind() == DirectMethodHandleDesc.Kind.INTERFACE_STATIC) call(c.methodName(), c.lookupDescriptor())
                need(c.invocationType())
            }
            is DynamicConstantDesc<*> -> {
                need(c.constantType())
                need(c.bootstrapMethod())
                c.bootstrapArgsList().forEach(::need)
            }
            is String -> needClass(c.replace('.', '/'))
            else -> Unit
        }
    }
}

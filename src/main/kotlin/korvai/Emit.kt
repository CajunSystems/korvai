package korvai

import java.lang.classfile.ClassFile
import java.lang.classfile.ClassHierarchyResolver
import java.lang.classfile.ClassFile.ACC_FINAL
import java.lang.classfile.ClassFile.ACC_PUBLIC
import java.lang.classfile.ClassFile.ACC_STATIC
import java.lang.classfile.CodeBuilder
import java.lang.classfile.Label
import java.lang.classfile.TypeKind
import java.lang.classfile.attribute.SourceFileAttribute
import java.lang.classfile.instruction.SwitchCase
import java.lang.constant.ClassDesc
import java.lang.constant.ConstantDesc
import java.lang.constant.ConstantDescs
import java.lang.constant.DirectMethodHandleDesc
import java.lang.constant.DynamicCallSiteDesc
import java.lang.constant.DynamicConstantDesc
import java.lang.constant.MethodHandleDesc
import java.lang.constant.MethodTypeDesc

/** One module as a JVM class: a static method per function, and static fields for what its declarations stand for. */
class CompiledModule(module: Module) {
    val className = className(module.name)
    val bytes: ByteArray

    /** The classes of the module's constructors, by name. */
    val data: Map<String, ByteArray>

    /** Those of the frames of its functions. */
    private val frames: Map<String, ByteArray>

    /** All of its classes, by name. */
    val classes get() = data + frames + (className to bytes)

    init {
        val emit = Emit(module, module.lowered)
        bytes = try {
            emit.emit()
        } catch (e: IllegalArgumentException) {
            throw CompileErrors(listOf(KorvaiError(emit.at ?: throw e, "this is too large to compile: ${e.message}", "split it into smaller functions, or the file into modules")))
        }
        data = emit.data()
        frames = emit.frames()
    }

    companion object {
        /** `$` keeps the names of these classes apart from those of modules. */
        fun className(module: String) = if (module.isEmpty()) "korvai.app.\$main" else "korvai.app." + module
    }
}

/** The JDK's String and Integer are constants of class files, which Kotlin's view of them does not show. */
private val Any.constant get() = this as ConstantDesc
private fun CodeBuilder.string(s: String) = loadConstant(s.constant)

private fun type(name: String) = ClassDesc.of(name)
private fun method(result: ClassDesc, vararg params: ClassDesc) = MethodTypeDesc.of(result, *params)

private val OBJECT = ConstantDescs.CD_Object
private val OBJECTS = OBJECT.arrayType()
private val STRING = ConstantDescs.CD_String
private val LONG = ConstantDescs.CD_long
private val DOUBLE = ConstantDescs.CD_double
private val BOOLEAN = ConstantDescs.CD_boolean
private val INT = ConstantDescs.CD_int
private val VOID = ConstantDescs.CD_void
private val UNIT = type("kotlin.Unit")
private val POS = type("korvai.Pos")
private val CELL = type("korvai.Cell")
private val CTOR = type("korvai.Ctor")
private val DATA = type("korvai.DataV")
private val NO_FIELD = type("java.lang.IndexOutOfBoundsException")
private val MAKER = type("korvai.Maker")
private val TUPLE = type("korvai.TupleV")
private val EFFECT = type("korvai.EffectTag")
private val OP = type("korvai.Op")
private val CLAUSE = type("korvai.ClauseDef")
private val HANDLER = type("korvai.HandlerDef")
private val PROGRAM = type("korvai.ProgramKt")
private val VALUES = type("korvai.ValuesKt")
private val OPERATORS = type("korvai.Operators")
private val FRAME = type("korvai.rt.Frame")
private val CODE = type("korvai.rt.Code")
private val LISTS = type("korvai.rt.Lists")
private val SUFFIX = type("korvai.Suffix")
private val OPERATIONS = type("korvai.rt.Operations")
private val HANDLERS = type("korvai.rt.Handler")
private val CTX = type("korvai.rt.Ctx")
private val FN = type("korvai.rt.Fn")
private val NATIVE = type("korvai.rt.Native")
private val TAIL_CALL = type("korvai.rt.TailCall")
private val NATIVES = type("korvai.Natives")

/**
 * What the values that can meet where branches join are. The JDK would read their class files to find out, and a native
 * executable has none.
 */
private val HIERARCHY = ClassHierarchyResolver.of(
    listOf(FN, NATIVE, MAKER),
    listOf(UNIT, POS, CELL, CTOR, DATA, TUPLE, EFFECT, OP, CLAUSE, HANDLER, NATIVES, CTX, TAIL_CALL).associateWith { OBJECT },
).orElse { c ->
    // On the stack, whatever is in the package of the program is data, or a frame that is never joined with anything else.
    if (c.descriptorString().startsWith("Lkorvai/app/")) ClassHierarchyResolver.ClassHierarchyInfo.ofClass(DATA) else null
}.orElse(ClassHierarchyResolver.defaultResolver())

private val Kind.desc get() = when (this) {
    Kind.INT -> LONG
    Kind.DOUBLE -> DOUBLE
    Kind.BOOL -> BOOLEAN
    Kind.REF -> OBJECT
}
private val Kind.jvm get() = when (this) {
    Kind.INT -> TypeKind.LONG
    Kind.DOUBLE -> TypeKind.DOUBLE
    Kind.BOOL -> TypeKind.INT
    Kind.REF -> TypeKind.REFERENCE
}
private val Local.desc get() = if (inCell) CELL else kind.desc

/** A lambda with more parameters than this gets them in an array, as [FnN]. */
private const val MAX_PARAMS = 3
private val IrFun.takesArray get() = isLambda && params.size > MAX_PARAMS

/** The JVM takes 255 slots of parameters, and the context and three more are needed. Beyond that, captures are in an array. */
private const val MAX_CAPTURED = 240
private val IrFun.packs get() = captures.sumOf { if (!it.inCell && (it.kind == Kind.INT || it.kind == Kind.DOUBLE)) 2 else 1 as Int } > MAX_CAPTURED
private val IrFun.captureDescs get() = if (packs) listOf(OBJECTS) else captures.map { it.desc }
private val CtorDecl.kinds get() = paramTypes.map(::kind)

private class Emit(private val module: Module, private val lower: Lower) {
    private val IrFun.desc get() = MethodTypeDesc.of(
        if (bounces) OBJECT else result.desc, captureDescs + CTX + if (takesArray) listOf(OBJECTS) else params.map { it.desc },
    )

    private val self = type(CompiledModule.className(module.name))
    private val lambdaFactory: DirectMethodHandleDesc = ConstantDescs.ofCallsiteBootstrap(
        type("java.lang.invoke.LambdaMetafactory"), "metafactory", ConstantDescs.CD_CallSite,
        ConstantDescs.CD_MethodType, ConstantDescs.CD_MethodHandle, ConstantDescs.CD_MethodType,
    )
    private val posConstant = ConstantDescs.ofConstantBootstrap(PROGRAM, "pos", POS, STRING, INT, INT)
    private val javaConstant = ConstantDescs.ofConstantBootstrap(PROGRAM, "java", NATIVE, STRING)
    private val nativeConstant = ConstantDescs.ofConstantBootstrap(PROGRAM, "native", NATIVE)

    private fun owner(module: String) = type(CompiledModule.className(module))
    private fun dataClass(module: String, c: CtorDecl) = type(CompiledModule.className(module) + "$" + c.name)
    private fun handlerField(h: IHandle) = "handler\$${lower.handlers.indexOf(h)}"

    /** What is being emitted. */
    var at = module.decls.firstOrNull()?.pos
        private set

    fun emit(): ByteArray = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(HIERARCHY)).build(self) { cb ->
        cb.withFlags(ACC_PUBLIC or ACC_FINAL)
        module.decls.firstOrNull()?.let { cb.with(SourceFileAttribute.of(it.pos.file.substringAfterLast('/'))) }
        val constant = ACC_PUBLIC or ACC_STATIC or ACC_FINAL
        for (d in module.decls) when (d) {
            is TypeDecl -> d.ctors.forEach {
                cb.withField(field(it), CTOR, constant)
                if (it.params.isEmpty()) cb.withField(only(it), DATA, constant)
            }
            is EffectDecl -> {
                cb.withField(field(d), EFFECT, constant)
                d.ops.forEach { cb.withField(field(it), OP, constant) }
            }
            is ValDecl -> cb.withField(field(d), OBJECT, ACC_PUBLIC or ACC_STATIC)
            else -> Unit
        }
        lower.handlers.forEach { cb.withField(handlerField(it), HANDLER, constant) }
        cb.withMethodBody("<clinit>", method(VOID), ACC_STATIC) { constants(it) }
        cb.withMethodBody("\$init", method(VOID, NATIVES), ACC_PUBLIC or ACC_STATIC) { vals(it) }
        cb.withMethodBody("\$tests", method(FN.arrayType()), ACC_PUBLIC or ACC_STATIC) { b ->
            val body = Body(b, null)
            body.array(FN, lower.tests.size) { body.lambda(lower.tests[it]) }
            b.areturn()
        }
        (module.values["main"] as? FunDecl)?.let { d ->
            cb.withMethodBody("\$main", method(VOID, NATIVES), ACC_PUBLIC or ACC_STATIC) { b ->
                b.aload(b.parameterSlot(0))
                Body(b, null).lambda(lower.value(lower.functions.first { it.name == d.name && !it.isLambda }))
                Body(b, null).pos(d.pos)
                b.invokevirtual(NATIVES, "main", method(VOID, FN, POS)).return_()
            }
        }
        if (module.exports.isNotEmpty()) cb.withMethodBody("\$exports", method(FN.arrayType()), ACC_PUBLIC or ACC_STATIC) { b ->
            val body = Body(b, null)
            body.array(FN, module.exports.size) { i -> body.lambda(lower.value(module.exports[i])) }
            b.areturn()
        }
        cb.withMethodBody("\$constructors", method(CTOR.arrayType()), ACC_PUBLIC or ACC_STATIC) { b ->
            val ctors = module.ctors.values.toList()
            Body(b, null).array(CTOR, ctors.size) { b.getstatic(self, field(ctors[it]), CTOR) }
            b.areturn()
        }
        cb.withMethodBody("\$make", method(DATA, INT, OBJECTS), ACC_PUBLIC or ACC_STATIC) { make(it) }
        // Emitting a function can add bridges, so this goes on until there are no new ones.
        var i = 0
        while (i < lower.functions.size) lower.functions[i++].let { f ->
            at = f.pos
            val pauses = if (f.pausable) Pauses(f) else null
            cb.withMethodBody(f.name, f.desc, ACC_PUBLIC or ACC_STATIC) { Body(it, f, pauses).function() }
            // One that pauses only in tail calls has nothing to go on with.
            if (pauses != null && pauses.sites.isNotEmpty()) {
                cb.withMethodBody(pauses.resume, method(OBJECT, CTX, pauses.frame, OBJECT), ACC_PUBLIC or ACC_STATIC) { Body(it, f, pauses, resumes = true).resumed() }
                frames[pauses.frame.descriptorString().removeSurrounding("L", ";").replace('/', '.')] = frame(pauses)
            }
        }
    }

    // ---- Frames ----

    private val frames = LinkedHashMap<String, ByteArray>()
    fun frames(): Map<String, ByteArray> = frames

    /** Where [f], which can pause, does so. Its body has been changed to do it with nothing on the stack. */
    private inner class Pauses(f: IrFun) {
        val resume = f.name + "\$resume"
        val frame = type(CompiledModule.className(f.owner) + "\$frame\$" + f.name)
        val live: Liveness
        val sites = ArrayList<Site>()
        private val numbers = java.util.IdentityHashMap<Any, Int>()

        init {
            f.body = Spill(f).spilled()
            live = Liveness(f)
            if (live.isDeep) number(f) { Site(live.start.toList(), null, f.pos) }
        }

        /** The number of the site at [e], which is an [Ir], or the function for its start. Its code can be emitted more than once. */
        fun number(e: Any, site: () -> Site): Int = numbers.getOrPut(e) {
            sites += site()
            sites.size - 1
        }

        /** How many fields for objects a frame has. */
        val refs get() = FrameClass(sites).fields.getValue(Kind.REF)
    }

    private fun frame(p: Pauses) = ClassFile.of().build(p.frame) { cb ->
        cb.withFlags(ACC_PUBLIC or ACC_FINAL).withSuperclass(FRAME)
        cb.withField("label", INT, ACC_PUBLIC)
        for ((k, n) in FrameClass(p.sites).fields) repeat(n) { cb.withField(FrameClass.field(k, it), k.desc, ACC_PUBLIC) }
        cb.withMethodBody("<init>", method(VOID), ACC_PUBLIC) { it.aload(0).invokespecial(FRAME, "<init>", method(VOID)).return_() }
        cb.withMethodBody("resume", method(OBJECT, CTX, OBJECT), ACC_PUBLIC) {
            it.aload(1).aload(0).aload(2).invokestatic(self, p.resume, method(OBJECT, CTX, p.frame, OBJECT)).areturn()
        }
        cb.withMethodBody("pos", method(POS), ACC_PUBLIC) { b ->
            val none = b.newLabel()
            val cases = p.sites.indices.map { SwitchCase.of(it, b.newLabel()) }
            b.aload(0).getfield(p.frame, "label", INT).tableswitch(none, cases)
            p.sites.forEachIndexed { i, s ->
                b.labelBinding(cases[i].target())
                Body(b, null).pos(s.pos)
                b.areturn()
            }
            b.labelBinding(none).aconst_null().areturn()
        }
    }

    // `$` cannot occur in a Korvai name, so these cannot clash.
    private fun field(c: CtorDecl) = "ctor$" + c.name
    /** Holds the value of a constructor without parameters, as one is enough. */
    private fun only(c: CtorDecl) = "only$" + c.name
    private fun field(e: EffectDecl) = "effect$" + e.name
    private fun field(o: OpDecl) = "op$" + o.effect.name + "$" + o.name
    private fun field(v: ValDecl) = "val$" + v.name

    private val ctors = module.decls.filterIsInstance<TypeDecl>().flatMap { it.ctors }

    /** See [Maker]. */
    private fun make(b: CodeBuilder) {
        val none = b.newLabel()
        val cases = ctors.mapIndexed { i, c -> SwitchCase.of(i, b.newLabel()) to c }
        b.iload(b.parameterSlot(0)).lookupswitch(none, cases.map { it.first })
        for ((case, c) in cases) {
            b.labelBinding(case.target())
            if (c.params.isEmpty()) b.getstatic(self, only(c), DATA) else {
                val type = dataClass(module.name, c)
                b.new_(type).dup()
                c.kinds.forEachIndexed { i, k ->
                    b.aload(b.parameterSlot(1)).loadConstant(i).aaload()
                    Body(b, null).convert(Kind.REF, k)
                }
                b.invokespecial(type, "<init>", MethodTypeDesc.of(VOID, c.kinds.map { it.desc }))
            }
            b.areturn()
        }
        b.labelBinding(none)
        b.aconst_null().areturn()
    }

    fun data(): Map<String, ByteArray> = ctors.associate { c ->
        val type = dataClass(module.name, c)
        type.descriptorString().removeSurrounding("L", ";").replace('/', '.') to ClassFile.of().build(type) { cb ->
            cb.withFlags(ACC_PUBLIC or ACC_FINAL).withSuperclass(DATA)
            val kinds = c.kinds
            kinds.forEachIndexed { i, k -> cb.withField("f$i", k.desc, ACC_PUBLIC or ACC_FINAL) }
            cb.withMethodBody("<init>", MethodTypeDesc.of(VOID, kinds.map { it.desc }), ACC_PUBLIC) { b ->
                b.aload(0).invokespecial(DATA, "<init>", method(VOID))
                kinds.forEachIndexed { i, k -> b.aload(0).loadLocal(k.jvm, b.parameterSlot(i)).putfield(type, "f$i", k.desc) }
                b.return_()
            }
            cb.withMethodBody("getCtor", method(CTOR), ACC_PUBLIC) { it.getstatic(self, field(c), CTOR).areturn() }
            cb.withMethodBody("get", method(OBJECT, INT), ACC_PUBLIC) { b ->
                val none = b.newLabel()
                val cases = kinds.indices.map { SwitchCase.of(it, b.newLabel()) }
                b.iload(1).lookupswitch(none, cases)
                kinds.forEachIndexed { i, k ->
                    b.labelBinding(cases[i].target()).aload(0).getfield(type, "f$i", k.desc)
                    Body(b, null).convert(k, Kind.REF)
                    b.areturn()
                }
                b.labelBinding(none)
                b.new_(NO_FIELD).dup().iload(1).invokespecial(NO_FIELD, "<init>", method(VOID, INT)).athrow()
            }
        }
    }

    private fun constants(b: CodeBuilder) {
        val body = Body(b, null)
        val made = ctors.withIndex().associate { it.value to it.index }
        val maker = b.allocateLocal(TypeKind.REFERENCE)
        b.invokedynamic(
            DynamicCallSiteDesc.of(
                lambdaFactory, "make", method(MAKER), method(DATA, INT, OBJECTS),
                MethodHandleDesc.ofMethod(DirectMethodHandleDesc.Kind.STATIC, self, "\$make", method(DATA, INT, OBJECTS)), method(DATA, INT, OBJECTS),
            ),
        ).astore(maker)
        for (d in module.decls) when (d) {
            is TypeDecl -> for (c in d.ctors) {
                b.new_(CTOR).dup().string(c.name).loadConstant(c.params.size).string(d.id).string(d.shape).aload(maker).loadConstant(made.getValue(c)).loadConstant(if (c.tag.isError) 1 else 0)
                b.invokespecial(CTOR, "<init>", method(VOID, STRING, INT, STRING, STRING, MAKER, INT, BOOLEAN)).putstatic(self, field(c), CTOR)
                if (c.params.isEmpty()) dataClass(module.name, c).let { b.new_(it).dup().invokespecial(it, "<init>", method(VOID)).putstatic(self, only(c), DATA) }
            }
            is EffectDecl -> {
                b.new_(EFFECT).dup().string(d.name).loadConstant(if (d.tag.builtin) 1 else 0)
                b.invokespecial(EFFECT, "<init>", method(VOID, STRING, BOOLEAN)).putstatic(self, field(d), EFFECT)
                d.ops.forEachIndexed { i, op ->
                    b.new_(OP).dup().getstatic(self, field(d), EFFECT).string(op.name).loadConstant(i)
                    b.invokespecial(OP, "<init>", method(VOID, EFFECT, STRING, INT)).putstatic(self, field(op), OP)
                }
            }
            else -> Unit
        }
        for (h in lower.handlers) {
            val def = h.def
            b.new_(HANDLER).dup().getstatic(owner(h.owner), field(h.effect), EFFECT)
            b.loadConstant(if (def.serial) 1 else 0)
            body.array(CLAUSE, def.clauses.size) { i ->
                val c = def.clauses[i]
                b.new_(CLAUSE).dup().getstatic(owner(h.owner), field(h.effect.ops[i]), OP)
                b.loadConstant(if (c.tailResumptive) 1 else 0).loadConstant(if (c.simple) 1 else 0)
                body.pos(c.pos)
                b.invokespecial(CLAUSE, "<init>", method(VOID, OP, BOOLEAN, BOOLEAN, POS))
            }
            if (h.def.only == null) b.aconst_null() else b.string(h.def.only)
            body.array(STRING, def.changes.size) { b.string(def.changes[it]) }
            b.invokespecial(HANDLER, "<init>", method(VOID, EFFECT, BOOLEAN, CLAUSE.arrayType(), STRING, STRING.arrayType())).putstatic(self, handlerField(h), HANDLER)
        }
        b.return_()
    }

    /** Evaluates the top-level `val`s in order. */
    private fun vals(b: CodeBuilder) {
        for ((d, value) in lower.vals) {
            b.aload(b.parameterSlot(0))
            if (value == null) b.string(d.name).invokevirtual(NATIVES, "externVal", method(OBJECT, STRING))
            else {
                Body(b, null).lambda(value)
                Body(b, null).pos(d.pos)
                b.invokevirtual(NATIVES, "root", method(OBJECT, FN, POS))
            }
            b.putstatic(self, field(d), OBJECT)
        }
        b.return_()
    }

    /**
     * Emits the code of [fn], or of one of the class's own methods if there is none. One that can pause, at [pauses], has its code
     * twice: to start, and if it [resumes], to go on after a pause.
     */
    private inner class Body(private val b: CodeBuilder, private val fn: IrFun?, private val pauses: Pauses? = null, private val resumes: Boolean = false) {
        private val slots = HashMap<Local, Int>()
        private val captured = fn?.captureDescs?.size ?: 0
        private val ctx = if (fn == null) -1 else if (resumes) 0 else b.parameterSlot(captured)
        private val start = b.newLabel()

        fun function() {
            if (fn!!.packs) fn.captures.forEachIndexed { i, l ->
                b.aload(b.parameterSlot(0)).loadConstant(i).aaload()
                if (l.inCell) b.checkcast(CELL).astore(slot(l)) else {
                    convert(Kind.REF, l.kind)
                    b.storeLocal(l.kind.jvm, slot(l))
                }
            } else fn.captures.forEachIndexed { i, l -> slots[l] = b.parameterSlot(i) }
            if (fn.takesArray) fn.params.forEachIndexed { i, l ->
                define(l) { b.aload(b.parameterSlot(captured + 1)).loadConstant(i).aaload() }
            } else fn.params.forEachIndexed { i, l -> slots[l] = b.parameterSlot(captured + 1 + i) }
            if (pauses?.live?.isDeep == true) {
                val go = b.newLabel()
                b.aload(ctx).invokevirtual(CTX, "tooDeep", method(BOOLEAN)).ifeq(go)
                pause(pauses.number(fn) { error("this comes first") })
                b.labelBinding(go)
            }
            b.labelBinding(start)
            b.lineNumber(fn.pos.line)
            tail(fn.body)
        }

        // ---- Pauses ----

        /** Where the code goes on after each site, with only the result of the call on the stack. */
        private val joins = if (resumes) pauses!!.sites.map { if (it.result == null) start else b.newLabel() } else emptyList()

        /** The code that goes on after a pause: gets the variables from the frame, and jumps to where that was. */
        fun resumed() {
            val none = b.newLabel()
            val cases = joins.indices.map { SwitchCase.of(it, b.newLabel()) }
            b.aload(1).getfield(pauses!!.frame, "label", INT).tableswitch(none, cases)
            pauses.sites.forEachIndexed { i, site ->
                b.labelBinding(cases[i].target())
                for ((l, field) in FrameClass.places(site)) {
                    b.aload(1).getfield(pauses.frame, field, l.stored.desc)
                    if (l.inCell) b.checkcast(CELL)
                    b.storeLocal(l.stored.jvm, slot(l))
                }
                if (site.result != null) {
                    b.aload(2)
                    convert(Kind.REF, site.result)
                }
                b.goto_(joins[i])
            }
            b.labelBinding(none).aconst_null().athrow()
            b.labelBinding(start)
            tail(fn!!.body)
        }

        /** Leaves this function, with a frame that goes on at site number [i]. After a pause that is the frame it had, as nobody else has it. */
        private fun pause(i: Int) {
            val site = pauses!!.sites[i]
            val frame = pauses.frame
            b.aload(ctx)
            if (resumes) b.aload(1) else b.new_(frame).dup().invokespecial(frame, "<init>", method(VOID))
            b.dup().loadConstant(i).putfield(frame, "label", INT)
            val places = FrameClass.places(site)
            for ((l, field) in places) b.dup().loadLocal(l.stored.jvm, slot(l)).putfield(frame, field, l.stored.desc)
            // What it held for another site must not be kept alive.
            if (resumes) for (n in places.count { it.first.stored == Kind.REF } until pauses.refs) b.dup().aconst_null().putfield(frame, FrameClass.field(Kind.REF, n), OBJECT)
            b.invokevirtual(CTX, "push", method(VOID, FRAME))
            leave()
        }

        /** Returns something, as the fiber pauses. */
        private fun leave() {
            when (returns) {
                Kind.INT -> b.lconst_0()
                Kind.DOUBLE -> b.dconst_0()
                Kind.BOOL -> b.iconst_0()
                Kind.REF -> b.aconst_null()
            }
            result()
        }

        private fun ifUnwinding(block: () -> Unit) {
            val no = b.newLabel()
            b.aload(ctx).getfield(CTX, "unwinding", BOOLEAN).ifeq(no)
            block()
            b.labelBinding(no)
        }

        private fun deeper(by: Int) = b.aload(ctx).dup().getfield(CTX, "depth", INT).loadConstant(by).iadd().putfield(CTX, "depth", INT)

        /** Emitted by [tail] as the last thing that the function does, so if it pauses there is nothing left here to go on with. */
        private var last: Ir? = null
        private fun isSite(e: Ir) = pauses != null && fn!!.pausesAt(e) && e !== last

        /** Whether the call [e] takes stack that has to be counted. The runtime's own functions count what they call. */
        private fun counts(e: Ir) = isSite(e) && (e is ICall || e is ICallValue)

        /** After the call [e] of something that may have left the stack. What it gave is held as [kind], and nothing else is on the stack if it is a site. */
        private fun called(e: Ir, kind: Kind, pos: Pos) {
            if (isSite(e)) {
                val i = pauses!!.number(e) { Site(pauses.live.after.getValue(e).toList(), kind, pos) }
                ifUnwinding {
                    convert(kind, null)
                    pause(i)
                }
                if (counts(e)) deeper(-1)
                if (resumes) b.labelBinding(joins[i])
            } else if (pauses != null && fn!!.pausesAt(e)) {
                // The caller finds out by itself.
                if (returns != Kind.REF) ifUnwinding {
                    convert(kind, null)
                    leave()
                }
            } else settle(kind)
        }

        /** After a call that cannot pause by its type: it can only have left a stack that was too deep. */
        private fun settle(kind: Kind) = ifUnwinding {
            convert(kind, null)
            b.aload(ctx).invokevirtual(CTX, "finish", method(OBJECT))
            convert(Kind.REF, kind)
        }

        // ---- Constants and conversions ----

        fun pos(p: Pos) {
            b.loadConstant(DynamicConstantDesc.ofNamed<Any>(posConstant, "pos", POS, module.place(p.file).constant, p.line.constant, p.col.constant))
        }

        fun array(type: ClassDesc, size: Int, item: (Int) -> Unit) {
            b.loadConstant(size).anewarray(type)
            for (i in 0 until size) {
                b.dup().loadConstant(i)
                item(i)
                b.aastore()
            }
        }

        private fun objects(items: List<Ir>) = array(OBJECT, items.size) { emit(items[it], Kind.REF) }
        private fun unit() = b.getstatic(UNIT, "INSTANCE", UNIT)

        /** Turns the value on the stack, held as [from], into one held as [to], or drops it if that is null. */
        fun convert(from: Kind, to: Kind?) {
            if (from == to) return
            when (to) {
                null -> if (from == Kind.INT || from == Kind.DOUBLE) b.pop2() else b.pop()
                Kind.REF -> when (from) {
                    Kind.INT -> b.invokestatic(ConstantDescs.CD_Long, "valueOf", method(ConstantDescs.CD_Long, LONG))
                    Kind.DOUBLE -> b.invokestatic(ConstantDescs.CD_Double, "valueOf", method(ConstantDescs.CD_Double, DOUBLE))
                    else -> b.invokestatic(ConstantDescs.CD_Boolean, "valueOf", method(ConstantDescs.CD_Boolean, BOOLEAN))
                }
                Kind.INT -> b.checkcast(ConstantDescs.CD_Long).invokevirtual(ConstantDescs.CD_Long, "longValue", method(LONG))
                Kind.DOUBLE -> b.checkcast(ConstantDescs.CD_Double).invokevirtual(ConstantDescs.CD_Double, "doubleValue", method(DOUBLE))
                Kind.BOOL -> b.checkcast(ConstantDescs.CD_Boolean).invokevirtual(ConstantDescs.CD_Boolean, "booleanValue", method(BOOLEAN))
            }
        }

        // ---- Variables ----

        private fun slot(l: Local) = slots.getOrPut(l) { b.allocateLocal(if (l.inCell) TypeKind.REFERENCE else l.kind.jvm) }

        private fun load(l: Local, want: Kind?) {
            if (l.inCell) {
                b.aload(slot(l)).getfield(CELL, "value", OBJECT)
                convert(Kind.REF, want)
            } else {
                b.loadLocal(l.kind.jvm, slot(l))
                convert(l.kind, want)
            }
        }

        /** Gives [l] its first value, which [value] pushes in the given kind. */
        private fun define(l: Local, value: (Kind) -> Unit) {
            if (l.inCell) {
                // The value comes first, as nothing may be on the stack where it pauses.
                value(Kind.REF)
                b.new_(CELL).dup_x1().swap().invokespecial(CELL, "<init>", method(VOID, OBJECT)).astore(slot(l))
            } else {
                value(l.kind)
                b.storeLocal(l.kind.jvm, slot(l))
            }
        }

        private fun stmt(s: IrStmt) {
            when (s) {
                is IDo -> emit(s.value, null)
                is ILet -> define(s.local) { emit(s.value, it) }
                is IAssign -> if (s.local.inCell) {
                    emit(s.value, Kind.REF)
                    b.aload(slot(s.local)).swap().putfield(CELL, "value", OBJECT)
                } else {
                    emit(s.value, s.local.kind)
                    b.storeLocal(s.local.kind.jvm, slot(s.local))
                }
                is IDestructure -> {
                    val fail = b.newLabel()
                    val done = b.newLabel()
                    steps(s.steps, fail)
                    b.goto_(done)
                    b.labelBinding(fail)
                    noMatch(s.value, s.pos)
                    b.labelBinding(done)
                }
            }
        }

        // ---- Tail positions ----

        private val returns = if (fn == null || fn.bounces || resumes) Kind.REF else fn.result

        private fun result() = b.return_(if (returns == Kind.BOOL) TypeKind.INT else returns.jvm)

        /** Emits [e] as the last thing this function does. */
        private fun tail(e: Ir) {
            when (e) {
                is IBlock -> {
                    e.stmts.forEach(::stmt)
                    tail(e.result)
                }
                is IIf -> {
                    val no = b.newLabel()
                    condition(e.cond, no)
                    tail(e.then)
                    b.labelBinding(no)
                    tail(e.otherwise)
                }
                is IMatch -> arms(e) { tail(it) }
                is ICall -> when {
                    e.fn === fn -> again(e.args)
                    // A call that could come back here gives up its frame first.
                    e.fn in fn!!.mutual -> tailCall(e.pos, e.args) { lambda(lower.value(e.fn)) }
                    else -> {
                        last = e
                        invoke(e)
                        val kind = if (e.fn.bounces) Kind.REF else e.fn.result
                        if (e.fn.pausable) {
                            if (!fn.pausesAt(e)) settle(kind)
                            else if (kind == Kind.REF && returns != Kind.REF) ifUnwinding {
                                convert(kind, null)
                                leave()
                            }
                        }
                        convert(kind, returns)
                        result()
                    }
                }
                is ICallValue -> tailCall(e.pos, e.args) { emit(e.fn, Kind.REF) }
                else -> {
                    last = e
                    emit(e, returns)
                    result()
                }
            }
        }

        private fun tailCall(at: Pos, args: List<Ir>, target: () -> Unit) {
            target()
            b.checkcast(FN)
            objects(args)
            pos(at)
            b.invokestatic(CODE, "tailCall", method(TAIL_CALL, FN, OBJECTS, POS)).areturn()
        }

        /** A function's tail call of itself is a loop. */
        private fun again(args: List<Ir>) {
            val ps = fn!!.params
            val changed = args.indices.filter { (args[it] as? IGet)?.local !== ps[it] }
            changed.forEach { emit(args[it], ps[it].kind) }
            changed.asReversed().forEach { b.storeLocal(ps[it].kind.jvm, slot(ps[it])) }
            b.goto_(start)
        }

        // ---- Expressions ----

        /** Emits code that leaves the value of [e] on the stack, held as [want], or nothing if that is null. */
        private fun emit(e: Ir, want: Kind?) {
            when (e) {
                is IConst -> constant(e.value, want)
                is IGet -> load(e.local, want)
                is IGlobal -> {
                    b.getstatic(owner(e.owner), field(e.decl), OBJECT).string(e.decl.name)
                    pos(e.decl.pos)
                    b.invokestatic(PROGRAM, "defined", method(OBJECT, OBJECT, STRING, POS))
                    convert(Kind.REF, want)
                }
                is IBlock -> {
                    e.stmts.forEach(::stmt)
                    emit(e.result, want)
                }
                is IIf -> {
                    val no = b.newLabel()
                    val end = b.newLabel()
                    condition(e.cond, no)
                    emit(e.then, want)
                    b.goto_(end)
                    b.labelBinding(no)
                    emit(e.otherwise, want)
                    b.labelBinding(end)
                }
                is IMatch -> {
                    val end = b.newLabel()
                    arms(e) {
                        emit(it, want)
                        b.goto_(end)
                    }
                    b.labelBinding(end)
                }
                is IListOf -> {
                    objects(e.items)
                    b.invokestatic(VALUES, "listOf", method(OBJECT, OBJECTS))
                    convert(Kind.REF, want)
                }
                is IConcat -> {
                    array(FN, e.parts.size) { lambda(e.parts[it]) }
                    b.aload(ctx)
                    pos(e.pos)
                    b.invokestatic(LISTS, "concat", method(OBJECT, FN.arrayType(), CTX, POS))
                    called(e, Kind.REF, e.pos)
                    convert(Kind.REF, want)
                }
                is ITupleOf -> {
                    b.new_(TUPLE).dup()
                    objects(e.items)
                    b.invokespecial(TUPLE, "<init>", method(VOID, OBJECTS))
                    convert(Kind.REF, want)
                }
                is ICall -> {
                    invoke(e)
                    if (e.fn.bounces) force()
                    val kind = if (e.fn.bounces) Kind.REF else e.fn.result
                    if (e.fn.pausable || e.fn.bounces) called(e, kind, e.pos)
                    convert(kind, want)
                }
                is ICallValue -> {
                    enter(e)
                    force()
                    called(e, Kind.REF, e.pos)
                    convert(Kind.REF, want)
                }
                is ICallNative -> native(DynamicConstantDesc.ofNamed(nativeConstant, e.name.replace('.', '-'), NATIVE), e, e.args, e.pos, want)
                is ICallJava -> native(DynamicConstantDesc.ofNamed(javaConstant, "java", NATIVE, e.call.encoded.constant), e, e.args, e.pos, want)
                is INew -> {
                    if (e.args.isEmpty()) b.getstatic(owner(e.owner), only(e.ctor), DATA)
                    else {
                        val type = dataClass(e.owner, e.ctor)
                        val kinds = e.ctor.kinds
                        b.new_(type).dup()
                        e.args.forEachIndexed { i, a -> emit(a, kinds[i]) }
                        b.invokespecial(type, "<init>", MethodTypeDesc.of(VOID, kinds.map { it.desc }))
                    }
                    convert(Kind.REF, want)
                }
                is IField -> {
                    emit(e.value, Kind.REF)
                    field(e.ctor, e.owner, e.index, want)
                }
                is IActorName -> {
                    emit(e.name, Kind.REF)
                    b.string(e.type).invokestatic(PROGRAM, "actorName", method(OBJECT, OBJECT, STRING))
                    convert(Kind.REF, want)
                }
                is ILambda -> {
                    lambda(e)
                    convert(Kind.REF, want)
                }
                is IPerform -> {
                    b.lineNumber(e.pos.line)
                    val effect = e.op.effect
                    b.aload(ctx)
                    if (effect.tag.builtin) {
                        e.args.forEach { emit(it, Kind.REF) }
                        pos(e.pos)
                        b.invokestatic(OPERATIONS, if (effect.name == "Gen") "gen" + e.op.name.replaceFirstChar(Char::uppercase) else e.op.name, MethodTypeDesc.of(OBJECT, listOf(CTX) + e.args.map { OBJECT } + POS))
                    } else {
                        b.getstatic(owner(e.owner), field(e.op), OP)
                        if (e.args.size > 1) objects(e.args) else e.args.forEach { emit(it, Kind.REF) }
                        pos(e.pos)
                        val args = if (e.args.size > 1) listOf(OBJECTS) else e.args.map { OBJECT }
                        b.invokestatic(HANDLERS, "perform", MethodTypeDesc.of(OBJECT, listOf(CTX, OP) + args + POS))
                    }
                    if (fn!!.pausesAt(e)) called(e, Kind.REF, e.pos)
                    convert(Kind.REF, want)
                }
                is IHandle -> {
                    b.getstatic(self, handlerField(e), HANDLER)
                    lambda(e.body)
                    array(FN, e.clauses.size) { lambda(e.clauses[it]) }
                    if (e.ret == null) b.aconst_null() else lambda(e.ret)
                    b.aload(ctx)
                    pos(e.pos)
                    b.invokestatic(HANDLERS, "handle", method(OBJECT, HANDLER, FN, FN.arrayType(), FN, CTX, POS))
                    if (e !== last) force()
                    called(e, Kind.REF, e.pos)
                    convert(Kind.REF, want)
                }
                is ITryFinally -> {
                    lambda(e.body)
                    lambda(e.cleanup)
                    b.aload(ctx)
                    pos(e.pos)
                    b.invokestatic(OPERATIONS, "tryFinally", method(OBJECT, FN, FN, CTX, POS))
                    called(e, Kind.REF, e.pos)
                    convert(Kind.REF, want)
                }
                is IBinary -> if (e.op in ARITHMETIC) convert(arithmetic(e), want) else truth(e, want)
                is IUnary -> when (e.kind) {
                    Kind.BOOL -> truth(e, want)
                    Kind.INT -> {
                        emit(e.operand, Kind.INT)
                        b.lneg()
                        convert(Kind.INT, want)
                    }
                    Kind.DOUBLE -> {
                        emit(e.operand, Kind.DOUBLE)
                        b.dneg()
                        oneZero()
                        convert(Kind.DOUBLE, want)
                    }
                    Kind.REF -> {
                        emit(e.operand, Kind.REF)
                        b.invokestatic(OPERATORS, "negate", method(OBJECT, OBJECT))
                        convert(Kind.REF, want)
                    }
                }
            }
        }

        /** Replaces a value of [c] on the stack with its field number [i]. */
        private fun field(c: CtorDecl, owner: String, i: Int, want: Kind?) {
            val kind = kind(c.paramTypes[i])
            val type = dataClass(owner, c)
            b.checkcast(type).getfield(type, "f$i", kind.desc)
            convert(kind, want)
        }

        private fun native(f: DynamicConstantDesc<Any>, e: Ir, args: List<Ir>, at: Pos, want: Kind?) {
            b.loadConstant(f).aload(ctx)
            objects(args)
            pos(at)
            b.invokeinterface(NATIVE, "invoke", method(OBJECT, CTX, OBJECTS, POS))
            if (e is ICallNative && e.pauses || e is ICallJava && fn?.pausesAt(e) == true) called(e, Kind.REF, at)
            convert(Kind.REF, want)
        }

        private fun constant(v: Any, want: Kind?) {
            if (want == null) return
            val kind = when (v) {
                is Long -> Kind.INT.also { b.loadConstant(v) }
                is Double -> Kind.DOUBLE.also { b.loadConstant(v) }
                is Boolean -> Kind.BOOL.also { b.loadConstant(if (v) 1 else 0) }
                is String -> Kind.REF.also {
                    // A constant can have up to 65,535 bytes, and a character takes up to three.
                    v.chunked(MAX_STRING).ifEmpty { listOf("") }.forEachIndexed { i, part ->
                        b.string(part)
                        if (i > 0) b.invokevirtual(STRING, "concat", method(STRING, STRING))
                    }
                }
                else -> Kind.REF.also { unit() }
            }
            convert(kind, want)
        }

        private fun force() {
            b.aload(ctx).invokestatic(CODE, "force", method(OBJECT, OBJECT, CTX))
        }

        private fun invoke(e: ICall) {
            b.aload(ctx)
            e.args.forEachIndexed { i, a -> emit(a, e.fn.params[i].kind) }
            b.lineNumber(e.pos.line)
            if (counts(e)) deeper(1)
            b.invokestatic(owner(e.fn.owner), e.fn.name, e.fn.desc)
        }

        private fun enter(e: ICallValue) {
            emit(e.fn, Kind.REF)
            b.checkcast(FN).aload(ctx)
            val n = e.args.size
            if (n > MAX_PARAMS) objects(e.args) else e.args.forEach { emit(it, Kind.REF) }
            pos(e.pos)
            b.lineNumber(e.pos.line)
            if (counts(e)) deeper(1)
            if (n > MAX_PARAMS) b.invokeinterface(FN, "enter", method(OBJECT, CTX, OBJECTS, POS))
            else b.invokeinterface(FN, "enter$n", MethodTypeDesc.of(OBJECT, listOf(CTX) + List(n) { OBJECT } + POS))
        }

        fun lambda(e: ILambda) {
            val f = e.fn
            if (f.packs) array(OBJECT, e.captured.size) { i -> e.captured[i].let { if (it.inCell) b.aload(slot(it)) else load(it, Kind.REF) } }
            else e.captured.forEach { b.loadLocal(if (it.inCell) TypeKind.REFERENCE else it.kind.jvm, slot(it)) }
            val n = f.params.size
            // One with many parameters gets them in an array.
            val type = type(if (n > MAX_PARAMS) "korvai.rt.FnN" else "korvai.rt.Fn$n")
            val sam = if (n > MAX_PARAMS) method(OBJECT, CTX, OBJECTS) else MethodTypeDesc.of(OBJECT, listOf(CTX) + List(n) { OBJECT })
            b.invokedynamic(
                DynamicCallSiteDesc.of(
                    lambdaFactory, "run", MethodTypeDesc.of(type, f.captureDescs), sam,
                    MethodHandleDesc.ofMethod(DirectMethodHandleDesc.Kind.STATIC, owner(f.owner), f.name, f.desc), sam,
                ),
            )
        }

        // ---- Matching ----

        private fun arms(e: IMatch, body: (Ir) -> Unit) {
            var open = true
            for (arm in e.arms) {
                if (!open) break // nothing gets past a pattern that matches everything
                val next = b.newLabel()
                steps(arm.steps, next)
                if (arm.guard != null) condition(arm.guard, next)
                body(arm.body)
                b.labelBinding(next)
                open = arm.guard != null || arm.steps.any { it is TestCtor || it is TestType || it is TestLit || it is TestList }
            }
            if (open) noMatch(e.subject, e.pos) else b.aconst_null().athrow()
        }

        private fun noMatch(v: Local, at: Pos) {
            load(v, Kind.REF)
            pos(at)
            b.invokestatic(OPERATORS, "noMatch", method(type("korvai.Panic"), OBJECT, POS)).athrow()
        }

        private fun steps(steps: List<Step>, fail: Label) {
            for (s in steps) when (s) {
                is TestCtor -> {
                    load(s.value, Kind.REF)
                    b.instanceOf(dataClass(s.owner, s.ctor)).ifeq(fail)
                }
                is TestType -> {
                    load(s.value, Kind.REF)
                    b.string(s.type).invokestatic(OPERATORS, "isOf", method(BOOLEAN, OBJECT, STRING)).ifeq(fail)
                }
                is TestLit -> equal(s.value.kind, { load(s.value, it) }, { constant(s.literal, it) }, fail)
                is TestList -> {
                    load(s.value, Kind.REF)
                    b.loadConstant(s.size).loadConstant(if (s.more) 1 else 0).invokestatic(SUFFIX, "fits", method(BOOLEAN, OBJECT, INT, BOOLEAN)).ifeq(fail)
                }
                is TakeItem -> define(s.into) { want ->
                    load(s.from, Kind.REF)
                    b.loadConstant(s.index).invokestatic(SUFFIX, "item", method(OBJECT, OBJECT, INT))
                    convert(Kind.REF, want)
                }
                is TakeRest -> define(s.into) { want ->
                    load(s.from, Kind.REF)
                    b.loadConstant(s.count).invokestatic(SUFFIX, "drop", method(OBJECT, OBJECT, INT))
                    convert(Kind.REF, want)
                }
                is Rename -> define(s.into) { load(s.from, it) }
                is Take -> define(s.into) { want ->
                    load(s.from, Kind.REF)
                    if (s.ctor == null) {
                        b.checkcast(TUPLE).getfield(TUPLE, "items", OBJECTS).loadConstant(s.index).aaload()
                        convert(Kind.REF, want)
                    } else field(s.ctor, s.owner, s.index, want)
                }
            }
        }

        // ---- Operators ----

        /** Goes on if [e] is true and jumps to [no] if not. */
        private fun condition(e: Ir, no: Label) {
            when {
                e is IBinary && e.op == "&&" -> {
                    condition(e.left, no)
                    condition(e.right, no)
                }
                e is IBinary && e.op == "||" -> {
                    val second = b.newLabel()
                    val yes = b.newLabel()
                    condition(e.left, second)
                    b.goto_(yes)
                    b.labelBinding(second)
                    condition(e.right, no)
                    b.labelBinding(yes)
                }
                e is IBinary && e.op !in ARITHMETIC -> compare(e, no)
                e is IUnary && e.kind == Kind.BOOL -> {
                    val yes = b.newLabel()
                    condition(e.operand, yes)
                    b.goto_(no)
                    b.labelBinding(yes)
                }
                else -> {
                    emit(e, Kind.BOOL)
                    b.ifeq(no)
                }
            }
        }

        private fun truth(e: Ir, want: Kind?) {
            val no = b.newLabel()
            val end = b.newLabel()
            condition(e, no)
            b.loadConstant(1).goto_(end)
            b.labelBinding(no)
            b.loadConstant(0).labelBinding(end)
            convert(Kind.BOOL, want)
        }

        private fun equal(kind: Kind, left: (Kind) -> Unit, right: (Kind) -> Unit, no: Label) {
            left(kind)
            right(kind)
            when (kind) {
                Kind.INT -> b.lcmp().ifne(no)
                Kind.BOOL -> b.if_icmpne(no)
                // As for objects, so that a Double equals itself wherever it is held.
                Kind.DOUBLE -> b.invokestatic(ConstantDescs.CD_Double, "compare", method(INT, DOUBLE, DOUBLE)).ifne(no)
                Kind.REF -> b.invokestatic(type("java.util.Objects"), "equals", method(BOOLEAN, OBJECT, OBJECT)).ifeq(no)
            }
        }

        private fun compare(e: IBinary, no: Label) {
            if (e.op == "==") return equal(e.kind, { emit(e.left, it) }, { emit(e.right, it) }, no)
            if (e.op == "!=") {
                val yes = b.newLabel()
                equal(e.kind, { emit(e.left, it) }, { emit(e.right, it) }, yes)
                b.goto_(no)
                b.labelBinding(yes)
                return
            }
            emit(e.left, e.kind)
            emit(e.right, e.kind)
            when (e.kind) {
                Kind.INT -> b.lcmp()
                // The variant that makes a comparison with NaN false.
                Kind.DOUBLE -> if (e.op[0] == '<') b.dcmpg() else b.dcmpl()
                else -> b.invokestatic(OPERATORS, "compare", method(INT, OBJECT, OBJECT))
            }
            when (e.op) {
                "<" -> b.ifge(no)
                ">" -> b.ifle(no)
                "<=" -> b.ifgt(no)
                else -> b.iflt(no)
            }
        }

        /** See [korvai.oneZero]. */
        private fun oneZero() = b.loadConstant(0.0).dadd()

        private fun arithmetic(e: IBinary): Kind {
            if (e.kind == Kind.REF) b.string(e.op)
            emit(e.left, e.kind)
            emit(e.right, e.kind)
            when (e.kind) {
                Kind.INT -> when (e.op) {
                    "+" -> b.ladd()
                    "-" -> b.lsub()
                    "*" -> b.lmul()
                    else -> {
                        pos(e.pos)
                        b.invokestatic(OPERATORS, if (e.op == "/") "divide" else "remainder", method(LONG, LONG, LONG, POS))
                    }
                }
                Kind.DOUBLE -> when (e.op) {
                    "+" -> b.dadd()
                    "-" -> b.dsub()
                    "*" -> b.dmul().also { oneZero() }
                    "/" -> b.ddiv().also { oneZero() }
                    else -> b.drem().also { oneZero() }
                }
                else -> {
                    pos(e.pos)
                    b.invokestatic(OPERATORS, "binary", method(OBJECT, STRING, OBJECT, OBJECT, POS))
                }
            }
            return e.kind
        }
    }

    private companion object {
        const val MAX_STRING = 20_000
    }
}

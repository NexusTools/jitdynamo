package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private class ClassCoverageHooks : DynamoRuntimeHooks {
    override fun dynamicBinary(opcode: com.nexustools.jitdynamo.ir.DynamoOpcode, left: Any?, right: Any?): Any? = null
    override fun dynamicCompare(opcode: com.nexustools.jitdynamo.ir.DynamoOpcode, left: Any?, right: Any?): Any? = null
    override fun dynamicUnary(opcode: com.nexustools.jitdynamo.ir.DynamoOpcode, value: Any?): Any? = null
    override fun dynamicConcat(left: Any?, right: Any?): Any? = "$left$right"
    override fun isTruthy(value: Any?): Boolean = value != null && value != false
    override fun typeOf(value: Any?): String = "object"
    override fun instanceOf(value: Any?, target: Any?, typeName: String?): Boolean = false
    override fun cast(value: Any?, targetType: DynamoType): Any? = value
    override fun getProperty(target: Any?, name: String): Any? = null
    override fun setProperty(target: Any?, name: String, value: Any?) = Unit
    override fun deleteProperty(target: Any?, name: String): Boolean = false
    override fun getIndex(target: Any?, index: Any?): Any? = null
    override fun setIndex(target: Any?, index: Any?, value: Any?) = Unit
    override fun deleteIndex(target: Any?, index: Any?): Boolean = false
    override fun getStatic(ownerAndMember: String): Any? = null
    override fun setStatic(ownerAndMember: String, value: Any?) = Unit
    override fun callDirect(functionName: String, args: Array<Any?>): Any? = null
    override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? = null
    override fun callDynamic(callee: Any?, receiver: Any?, args: Array<Any?>): Any? = null
    override fun construct(callee: Any?, args: Array<Any?>): Any? = null
    override fun newObject(className: String?): Any = Any()
    override fun newArray(elements: Array<Any?>): Any = elements
    override fun newInstance(className: String, args: Array<Any?>): Any = Any()
    override fun createClosure(
        function: DynamoFunctionDecl,
        captures: Array<Any?>,
        executor: (Array<Any?>) -> Any?
    ): Any = executor
    override fun allocCell(initialValue: Any?): Any = initialValue ?: Any()
    override fun loadCell(cell: Any?): Any? = cell
    override fun storeCell(cell: Any?, value: Any?) = Unit
    override fun loadEnv(name: String): Any? = null
    override fun storeEnv(name: String, value: Any?) = Unit
    override fun defineEnv(name: String, value: Any?) = Unit
    override fun wrapException(throwable: Throwable): Any? = throwable
    override fun toThrowable(value: Any?): Throwable = value as? Throwable ?: RuntimeException(value.toString())
    override fun matchesExceptionType(exceptionValue: Any?, catchTypeFqn: String?): Boolean = true
    override fun awaitValue(value: Any?): Any? = value
}

class JvmClassAndStackMapCoverageTest {
    private fun engine(): JvmDynamoEngine =
        JvmDynamoEngine(DynamoTieringPolicy(allowInterpreterFallback = false, forceTier = DynamoExecutionTier.JVM_BYTECODE))

    @Test
    fun testClassHierarchyInterfaceDefaultsEnumsConstantsAndModuleHolderCollisions() {
        val hooks = ClassCoverageHooks()

        // Interface with constants (Bool/Byte/Short/Int/Long/Float/Double/String), default method, static method
        val defaultIfaceFn = DynamoIrBuilder(
            id = "BaseIface.defaultMul",
            name = "defaultMul",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val x = allocReg(DynamoType.I64)
            val two = allocReg(DynamoType.I64)
            val out = allocReg(DynamoType.I64)
            loadParam(x, 0)
            constI64(two, 2L)
            mulI64(out, x, two)
            ret(out)
        }.build()

        val staticIfaceFn = DynamoIrBuilder(
            id = "BaseIface.ifaceStatic",
            name = "ifaceStatic",
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val out = allocReg(DynamoType.I64)
            constI64(out, 77L)
            ret(out)
        }.build()

        val baseIface = DynamoInterfaceDecl(
            name = "BaseIface",
            packageName = "com.example.hier",
            constants = mapOf(
                "C_BOOL" to true,
                "C_BYTE" to 2.toByte(),
                "C_SHORT" to 3.toShort(),
                "C_INT" to 4,
                "C_LONG" to 5L,
                "C_FLOAT" to 1.5f,
                "C_DOUBLE" to 2.5,
                "C_STR" to "ok"
            ),
            methods = listOf(
                DynamoMethodDecl("defaultMul", function = defaultIfaceFn),
                DynamoMethodDecl("ifaceStatic", modifiers = setOf(DynamoModifier.STATIC), function = staticIfaceFn)
            )
        )

        // Abstract BaseClass(a: Bool, b: I64, c: F64, d: Str) with constructor body + abstract method + inherited field
        val baseCtor = DynamoConstructorDecl(
            visibility = DynamoVisibility.PUBLIC,
            function = DynamoIrBuilder(
                id = "BaseClass.<init>",
                name = "<init>",
                params = listOf(
                    DynamoParamDecl("a", DynamoType.Bool),
                    DynamoParamDecl("b", DynamoType.I64),
                    DynamoParamDecl("c", DynamoType.F64),
                    DynamoParamDecl("d", DynamoType.Str)
                ),
                returnType = DynamoType.Void
            ).apply {
                createBlock("entry")
                retVoid()
            }.build(),
            superArgCount = 0
        )

        val baseComputeFn = DynamoIrBuilder(
            id = "BaseClass.baseCompute",
            name = "baseCompute",
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val self = allocReg(DynamoType.Dynamic)
            val baseVal = allocReg(DynamoType.I64)
            loadThis(self)
            getField(baseVal, self, "inheritedVal")
            ret(baseVal)
        }.build()

        val baseClass = DynamoClassDecl(
            name = "BaseClass",
            packageName = "com.example.hier",
            modifiers = setOf(DynamoModifier.ABSTRACT),
            fields = listOf(
                DynamoFieldDecl("inheritedVal", DynamoType.I64, DynamoVisibility.PROTECTED, initialValue = 33L, hasExplicitInitializer = true)
            ),
            constructors = listOf(baseCtor),
            methods = listOf(
                DynamoMethodDecl(
                    name = "abstractStep",
                    modifiers = setOf(DynamoModifier.ABSTRACT),
                    function = DynamoIrBuilder(
                        id = "BaseClass.abstractStep",
                        name = "abstractStep",
                        returnType = DynamoType.I64
                    ).apply {
                        createBlock("entry")
                        val r = allocReg(DynamoType.I64)
                        constI64(r, 0L)
                        ret(r)
                    }.build()
                ),
                DynamoMethodDecl("baseCompute", DynamoVisibility.PUBLIC, function = baseComputeFn)
            )
        )

        // SubClass calling super.<init>(a, b, c, d) with superArgCount = 4 + default-ctor class + nested function in constructor
        val subInnerFn = DynamoIrBuilder(
            id = "subInner",
            name = "subInner",
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.I64)
            constI64(r, 9L)
            ret(r)
        }.build()

        val subCtor = DynamoConstructorDecl(
            visibility = DynamoVisibility.PUBLIC,
            function = DynamoIrBuilder(
                id = "SubClass.<init>",
                name = "<init>",
                params = listOf(
                    DynamoParamDecl("a", DynamoType.Bool),
                    DynamoParamDecl("b", DynamoType.I64),
                    DynamoParamDecl("c", DynamoType.F64),
                    DynamoParamDecl("d", DynamoType.Str)
                ),
                returnType = DynamoType.Void
            ).apply {
                createBlock("entry")
                retVoid()
            }.build().copy(nestedFunctions = listOf(subInnerFn)),
            superArgCount = 4
        )

        val subAbstractImplFn = DynamoIrBuilder(
            id = "SubClass.abstractStep",
            name = "abstractStep",
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val self = allocReg(DynamoType.Dynamic)
            val baseRes = allocReg(DynamoType.I64)
            val two = allocReg(DynamoType.I64)
            val out = allocReg(DynamoType.I64)
            loadThis(self)
            callVirtual(baseRes, self, "baseCompute")
            constI64(two, 2L)
            addI64(out, baseRes, two)
            ret(out)
        }.build()

        val subClass = DynamoClassDecl(
            name = "SubClass",
            packageName = "com.example.hier",
            superClass = "com.example.hier.BaseClass",
            interfaces = listOf("com.example.hier.BaseIface"),
            modifiers = setOf(DynamoModifier.FINAL),
            fields = listOf(
                DynamoFieldDecl("subField", DynamoType.I32, DynamoVisibility.PRIVATE, setOf(DynamoModifier.READONLY), initialValue = 11, hasExplicitInitializer = true)
            ),
            staticFields = listOf(
                DynamoFieldDecl("statField", DynamoType.I64, DynamoVisibility.INTERNAL, setOf(DynamoModifier.STATIC), initialValue = 88L, hasExplicitInitializer = true)
            ),
            constants = mapOf("CONST_STR" to "hi", "CONST_OBJ" to Any()),
            constructors = listOf(subCtor),
            methods = listOf(DynamoMethodDecl("abstractStep", DynamoVisibility.PUBLIC, setOf(DynamoModifier.FINAL), function = subAbstractImplFn))
        )

        // Default-constructor class (constructors empty, has instance field init)
        val defaultCtorClass = DynamoClassDecl(
            name = "DefaultHolder",
            packageName = "com.example.hier",
            fields = listOf(DynamoFieldDecl("x", DynamoType.I64, initialValue = 55L, hasExplicitInitializer = true))
        )

        // Unit enum, I64-backed enum, F64-backed enum, Str-backed enum with static method + constants
        val unitEnum = DynamoEnumDecl(
            name = "UnitMode",
            packageName = "com.example.hier",
            entries = listOf(DynamoEnumEntryDecl("FAST"), DynamoEnumEntryDecl("SAFE"))
        )
        val longEnum = DynamoEnumDecl(
            name = "LongCode",
            packageName = "com.example.hier",
            backingType = DynamoType.I64,
            entries = listOf(DynamoEnumEntryDecl("OK", 200L)),
            constants = mapOf("CODE_OBJ" to Any()),
            staticMethods = listOf(
                DynamoMethodDecl(
                    name = "defaultCode",
                    modifiers = setOf(DynamoModifier.STATIC),
                    function = DynamoIrBuilder("LongCode.defaultCode", "defaultCode", returnType = DynamoType.I64).apply {
                        createBlock("entry")
                        val r = allocReg(DynamoType.I64)
                        constI64(r, 200L)
                        ret(r)
                    }.build()
                )
            )
        )
        val doubleEnum = DynamoEnumDecl(
            name = "Scale",
            packageName = "com.example.hier",
            backingType = DynamoType.F64,
            entries = listOf(DynamoEnumEntryDecl("HALF", 0.5))
        )
        val strEnum = DynamoEnumDecl(
            name = "Tag",
            packageName = "com.example.hier",
            backingType = DynamoType.Str,
            entries = listOf(DynamoEnumEntryDecl("ALPHA", "a"))
        )

        // Module name intentionally collides with "SubClass" to exercise $Module suffix + topLevelInit + duplicate fn names
        val topInit = DynamoIrBuilder("topInit", "topInit", returnType = DynamoType.I64).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.I64)
            constI64(r, 123L)
            ret(r)
        }.build()
        val dupFn1 = DynamoIrBuilder("dup1", "dupName", returnType = DynamoType.I64).apply {
            createBlock("entry"); val r = allocReg(DynamoType.I64); constI64(r, 1L); ret(r)
        }.build()
        val dupFn2 = DynamoIrBuilder("dup2", "dupName", returnType = DynamoType.I64).apply {
            createBlock("entry"); val r = allocReg(DynamoType.I64); constI64(r, 2L); ret(r)
        }.build()

        val module = DynamoModule(
            name = "SubClass",
            packageName = "com.example.hier",
            sourceFile = "Hier.dyn",
            interfaces = listOf(baseIface),
            classes = listOf(baseClass, subClass, defaultCtorClass),
            enums = listOf(unitEnum, longEnum, doubleEnum, strEnum),
            functions = listOf(dupFn1, dupFn2),
            topLevelInit = topInit,
            constants = mapOf("MOD_INT" to 7, "MOD_OBJ" to Any())
        )

        val compiled = engine().compileModule(module, hooks)
        assertEquals(123L, compiled.executeTopLevelInit())
        assertEquals(1L, compiled.invokeFunction("dup1"))
        assertEquals(2L, compiled.invokeFunction("dup2"))

        val ifaceCls = compiled.loadedClasses.getValue("com.example.hier.BaseIface")
        assertEquals(77L, ifaceCls.getMethod("ifaceStatic").invoke(null))

        val subCls = compiled.loadedClasses.getValue("com.example.hier.SubClass")
        val subInst = subCls.getConstructor(
            Boolean::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Double::class.javaPrimitiveType,
            String::class.java
        ).newInstance(true, 1L, 2.0, "s")
        assertEquals(35L, subCls.getMethod("abstractStep").invoke(subInst))
        assertEquals(20L, ifaceCls.getMethod("defaultMul", Long::class.javaPrimitiveType).invoke(subInst, 10L))

        val defCls = compiled.loadedClasses.getValue("com.example.hier.DefaultHolder")
        val defInst = defCls.getConstructor().newInstance()
        assertEquals(55L, defCls.getField("x").getLong(defInst))

        val unitCls = compiled.loadedClasses.getValue("com.example.hier.UnitMode")
        assertEquals(2, (unitCls.getMethod("values").invoke(null) as Array<*>).size)

        val longEnumCls = compiled.loadedClasses.getValue("com.example.hier.LongCode")
        val okConst = longEnumCls.getMethod("valueOf", String::class.java).invoke(null, "OK")
        assertEquals(200L, longEnumCls.getMethod("getValue").invoke(okConst))
        assertEquals(200L, longEnumCls.getMethod("defaultCode").invoke(null))

        val doubleEnumCls = compiled.loadedClasses.getValue("com.example.hier.Scale")
        val halfConst = doubleEnumCls.getMethod("valueOf", String::class.java).invoke(null, "HALF")
        assertEquals(0.5, doubleEnumCls.getMethod("getValue").invoke(halfConst))

        val strEnumCls = compiled.loadedClasses.getValue("com.example.hier.Tag")
        val alphaConst = strEnumCls.getMethod("valueOf", String::class.java).invoke(null, "ALPHA")
        assertEquals("a", strEnumCls.getMethod("getValue").invoke(alphaConst))

        // Direct JvmClassFileWriter helper calls
        val writer = JvmClassFileWriter()
        assertTrue(writer.writeInterface(baseIface).isNotEmpty())
        assertTrue(writer.writeClass(defaultCtorClass).isNotEmpty())
        assertTrue(writer.writeEnum(unitEnum).isNotEmpty())
    }

    @Test
    fun testStackMapAllFrameVariantsWideLocalsLdcWArraysStackOpsAndMerges() {
        val ownerInternal = "com/example/verify/StackMapMatrix"
        val cp = JvmConstantPoolBuilder()
        val methods = ArrayList<JvmClassFileWriter.MethodSpec>()

        fun emitStatic(name: String, desc: String, build: JvmMethodCodeEmitter.() -> Unit) {
            val emitter = JvmMethodCodeEmitter(ownerInternal, name, desc, true, cp)
            emitter.build()
            methods.add(
                JvmClassFileWriter.MethodSpec(
                    JvmClassFileWriter.ACC_PUBLIC or JvmClassFileWriter.ACC_STATIC,
                    name,
                    desc,
                    emitter.buildCodeAttributeBytes()
                )
            )
        }

        // 1. StackMap frame variants: append_frame (k=3), chop_frame (k=3),
        //    same_locals_1_stack_item_frame, same_locals_1_stack_item_frame_extended, same_frame_extended
        emitStatic("frameVariants", "(Z)I") {
            val chop3 = newLabel()
            val append3 = newLabel()
            val pushA = newLabel()
            val pushB = newLabel()
            val joinShort = newLabel()
            val pushExtA = newLabel()
            val pushExtB = newLabel()
            val joinExt = newLabel()
            val sameExtTarget = newLabel()

            // slot 0 = Z (Integer)
            emitIload(0)
            emitIfeq(chop3)
            emitIconst(1); emitIstore(1)
            emitIconst(2); emitIstore(2)
            emitIconst(3); emitIstore(3)
            emitGoto(append3)

            // append3: prevLocals=[I], curLocals=[I, I, I, I] -> append_frame k=3
            mark(append3)
            emitIload(1)
            emitIfne(pushA)
            emitIconst(10)
            emitGoto(joinShort)
            mark(pushA)
            emitIconst(20)
            // joinShort: same_locals_1_stack_item_frame (offsetDelta <= 63)
            mark(joinShort)
            emitIstore(1)

            // pushExt: same_locals_1_stack_item_frame_extended (offsetDelta > 63)
            emitIload(1)
            emitIfne(pushExtA)
            emitIconst(11)
            emitGoto(joinExt)
            mark(pushExtA)
            emitIconst(22)
            repeat(70) { emitNop() }
            mark(joinExt)
            emitIstore(1)

            // same_frame_extended (offsetDelta > 63)
            emitIload(1)
            emitIfne(pushExtB)
            emitGoto(sameExtTarget)
            mark(pushExtB)
            repeat(70) { emitNop() }
            mark(sameExtTarget)
            emitIload(1)
            emitOp(0xAC) // ireturn

            // chop3: prevLocals=[I, I, I, I], curLocals=[I] -> chop_frame k=3
            mark(chop3)
            emitIconst(99)
            emitOp(0xAC)
        }

        // 2. Stack ops (dup_x1, dup_x2 forms 1 & 2, dup2 forms 1 & 2, dup2_x1 forms 1 & 2,
        //    dup2_x2 forms 1..4, swap, pop, pop2) + float ops + conversions + iinc + monitor + if_icmp*
        emitStatic("stackFloatConvMonitor", "(II)F") {
            // dup_x1
            emitIconst(1); emitIconst(2); emitOp(0x5A); emitOp(0x57); emitOp(0x57); emitOp(0x57)
            // dup_x2 Form 1 (3 cat-1)
            emitIconst(1); emitIconst(2); emitIconst(3); emitOp(0x5B); emitOp(0x57); emitOp(0x57); emitOp(0x57); emitOp(0x57)
            // dup_x2 Form 2 (cat-1 over cat-2)
            emitLconst(1L); emitIconst(2); emitOp(0x5B); emitOp(0x57); emitOp(0x58); emitOp(0x57)
            // dup2 Form 1 (2 cat-1)
            emitIconst(1); emitIconst(2); emitOp(0x5C); emitOp(0x58); emitOp(0x58)
            // dup2_x1 Form 1 (3 cat-1)
            emitIconst(1); emitIconst(2); emitIconst(3); emitOp(0x5D); emitOp(0x58); emitOp(0x57); emitOp(0x58)
            // dup2_x1 Form 2 (cat-2 over cat-1)
            emitIconst(1); emitLconst(2L); emitOp(0x5D); emitOp(0x58); emitOp(0x57); emitOp(0x58)
            // dup2_x2 Form 1 (4 cat-1)
            emitIconst(1); emitIconst(2); emitIconst(3); emitIconst(4); emitOp(0x5E); emitOp(0x58); emitOp(0x58); emitOp(0x58)
            // dup2_x2 Form 2 (cat-2 over 2 cat-1)
            emitIconst(1); emitIconst(2); emitLconst(3L); emitOp(0x5E); emitOp(0x58); emitOp(0x58); emitOp(0x58)
            // dup2_x2 Form 3 (2 cat-1 over cat-2)
            emitLconst(1L); emitIconst(2); emitIconst(3); emitOp(0x5E); emitOp(0x58); emitOp(0x58); emitOp(0x58)
            // dup2_x2 Form 4 (cat-2 over cat-2)
            emitLconst(0L); emitLconst(1L); emitOp(0x5E); emitOp(0x58); emitOp(0x58); emitOp(0x58)
            // swap
            emitIconst(1); emitIconst(2); emitOp(0x5F); emitOp(0x57); emitOp(0x57)

            // iinc on local 0
            emitOp(0x84); emitOp(0); emitOp(3)

            // if_icmp* (0x9F..0xA4)
            val nextCmp = newLabel()
            emitIload(0); emitIload(1); emitJump(0xA1, nextCmp) // if_icmplt
            mark(nextCmp)

            // float arithmetic + fcmpl/fcmpg + conversions (i2f, i2d, l2f, f2i, f2l, f2d, d2f, i2b, i2c, i2s)
            emitFconst(1.0f); emitFconst(2.0f); emitOp(0x62) // fadd -> 3.0f
            emitFconst(0.5f); emitOp(0x66) // fsub -> 2.5f
            emitFconst(2.0f); emitOp(0x6A) // fmul -> 5.0f
            emitFconst(2.0f); emitOp(0x6E) // fdiv -> 2.5f
            emitFconst(2.0f); emitOp(0x72) // frem -> 0.5f
            emitOp(0x76) // fneg -> -0.5f
            emitFstore(2)
            emitFload(2); emitFconst(0.0f); emitOp(0x95); emitOp(0x57) // fcmpl
            emitFload(2); emitFconst(0.0f); emitOp(0x96); emitOp(0x57) // fcmpg

            emitIconst(5); emitOp(0x86); emitOp(0x8B) // i2f -> f2i
            emitOp(0x87); emitOp(0x90) // i2d -> d2f
            emitOp(0x8C); emitOp(0x89) // f2l -> l2f
            emitOp(0x8D); emitOp(0x90) // f2d -> d2f
            emitOp(0x57)
            emitIconst(300); emitOp(0x91); emitOp(0x92); emitOp(0x93); emitOp(0x57) // i2b/i2c/i2s

            // monitorenter / monitorexit
            emitNew(JvmTypeDescriptor.OBJECT_INTERNAL)
            emitOp(0x59) // dup
            emitInvokeSpecial(JvmTypeDescriptor.OBJECT_INTERNAL, "<init>", "()V")
            emitOp(0x59)
            emitOp(0xC2) // monitorenter
            emitOp(0xC3) // monitorexit

            // goto_w (0xC8)
            val endLbl = newLabel()
            val gwPc = currentPc
            emitOp(0xC8)
            // write 4-byte offset using a temporary branch or emit after marking
            // Wait: use emitFload(2) after jump target — compute exact 4-byte delta (5 bytes)
            val delta = 5
            emitOp((delta ushr 24) and 0xFF)
            emitOp((delta ushr 16) and 0xFF)
            emitOp((delta ushr 8) and 0xFF)
            emitOp(delta and 0xFF)
            mark(endLbl)
            emitFload(2)
            emitOp(0xAE) // freturn
        }

        // 3. All array opcodes (newarray 4..11, anewarray, arraylength, *aload, *astore, instanceof)
        emitStatic("arrayMatrix", "()I") {
            val atypes = intArrayOf(4, 5, 6, 7, 8, 9, 10, 11)
            val storeOps = intArrayOf(0x54, 0x55, 0x51, 0x52, 0x54, 0x56, 0x4F, 0x50)
            val loadOps = intArrayOf(0x33, 0x34, 0x30, 0x31, 0x33, 0x35, 0x2E, 0x2F)
            for (i in atypes.indices) {
                emitIconst(2)
                emitOp(0xBC); emitOp(atypes[i]) // newarray
                emitOp(0x59); emitOp(0xBE); emitOp(0x57) // arraylength
                emitOp(0x59); emitIconst(0)
                when (atypes[i]) {
                    6 -> emitFconst(1.0f)
                    7 -> emitDconst(1.0)
                    11 -> emitLconst(1L)
                    else -> emitIconst(1)
                }
                emitOp(storeOps[i])
                emitIconst(0)
                emitOp(loadOps[i])
                if (atypes[i] == 7 || atypes[i] == 11) emitOp(0x58) else emitOp(0x57)
            }

            // anewarray + nested array "[I" + instanceof
            emitIconst(1); emitAnewarray("java/lang/String")
            emitOp(0x59); emitIconst(0); emitLdcString("hi"); emitOp(0x53)
            emitOp(0x59); emitInstanceof("[Ljava/lang/String;"); emitOp(0x57)
            emitIconst(0); emitOp(0x32); emitOp(0x57) // aaload -> String

            emitIconst(1); emitAnewarray("[I")
            emitIconst(0); emitOp(0x32); emitOp(0x57) // aaload -> [I

            // Unreachable-at-runtime branch testing Null aaload verification
            val skipNull = newLabel()
            emitIconst(0); emitIfeq(skipNull)
            emitAconstNull(); emitIconst(0); emitOp(0x32); emitOp(0x57)
            mark(skipNull)

            emitIconst(8)
            emitOp(0xAC)
        }

        // 4. Object merges (Null+Obj, Obj+Null, IllegalArgumentException+IllegalStateException -> RuntimeException,
        //    String+Runnable -> Object, [I+[String -> Object, Long/Double slot invalidation) + ldc Class/MethodType/MethodHandle
        emitStatic("mergesAndLdcConstants", "(I)Ljava/lang/Object;") {
            val bNull1 = newLabel(); val bObj1 = newLabel(); val join1 = newLabel()
            val bEx1 = newLabel(); val bEx2 = newLabel(); val joinEx = newLabel()
            val bIf1 = newLabel(); val bIf2 = newLabel(); val joinIf = newLabel()
            val bArr1 = newLabel(); val bArr2 = newLabel(); val joinArr = newLabel()

            // ldc MethodType & MethodHandle
            val mtIdx = cp.addMethodType("()V")
            val mIdx = cp.addMethodref("java/lang/Object", "<init>", "()V")
            val mhIdx = cp.addMethodHandle(JvmConstantPoolBuilder.RefKind.NEW_INVOKE_SPECIAL, mIdx)
            emitLdc(mtIdx); emitOp(0x57)
            emitLdc(mhIdx); emitOp(0x57)

            // Long overwritten at slot 2 by Int (slot invalidation), and slot 2+1 overwritten
            emitLconst(99L); emitLstore(2)
            emitIconst(1); emitIstore(3) // invalidates long at slot 2
            emitIconst(1); emitIstore(2)
            emitLconst(55L); emitLstore(2) // slot 2 becomes Long again

            // Null + Object and Object + Null
            emitIload(0); emitIfeq(bNull1)
            emitLdcString("s"); emitGoto(join1)
            mark(bNull1); emitAconstNull()
            mark(join1); emitAstore(5)

            emitIload(0); emitIfeq(bObj1)
            emitAconstNull(); emitGoto(joinEx) // reuse local 5 check below
            mark(bObj1); emitLdcString("t")
            mark(joinEx); emitAstore(5)

            // Common superclass: IllegalArgumentException vs IllegalStateException -> RuntimeException
            emitIload(0); emitIfeq(bEx1)
            emitNew("java/lang/IllegalArgumentException"); emitOp(0x59)
            emitInvokeSpecial("java/lang/IllegalArgumentException", "<init>", "()V")
            emitGoto(joinIf)
            mark(bEx1)
            emitNew("java/lang/IllegalStateException"); emitOp(0x59)
            emitInvokeSpecial("java/lang/IllegalStateException", "<init>", "()V")
            mark(joinIf)
            emitAstore(6)

            // Interface + Class -> Object
            emitIload(0); emitIfeq(bIf1)
            emitLdcString("str"); emitGoto(joinArr)
            mark(bIf1)
            emitNew("java/lang/Thread"); emitOp(0x59)
            emitInvokeSpecial("java/lang/Thread", "<init>", "()V")
            emitCheckcast("java/lang/Runnable")
            mark(joinArr)
            emitAstore(7)

            // Array + Array -> Object
            emitIload(0); emitIfeq(bArr1)
            emitIconst(1); emitOp(0xBC); emitOp(10); emitGoto(bArr2)
            mark(bArr1)
            emitIconst(1); emitAnewarray("java/lang/String")
            mark(bArr2)
            emitAstore(8)

            emitAload(6)
            emitOp(0xB0)
        }

        // 5. Wide local slots (>= 256) and ldc_w (> 255 CP entries)
        emitStatic("wideLocalsAndLdcW", "()I") {
            // Add >260 strings so subsequent ldc uses ldc_w (0x13)
            for (i in 0 until 265) {
                cp.addString("pad_const_$i")
            }
            emitLdcString("after_265_ldc_w")
            emitOp(0x57)

            emitIconst(11); emitIstore(260)
            emitLconst(22L); emitLstore(262)
            emitFconst(1.5f); emitFstore(264)
            emitDconst(2.5); emitDstore(266)
            emitLdcString("wideObj"); emitAstore(268)

            // wide iinc on slot 260
            emitOp(0xC4); emitOp(0x84)
            emitOp((260 ushr 8) and 0xFF); emitOp(260 and 0xFF)
            emitOp(0); emitOp(4)

            emitLload(262); emitOp(0x58)
            emitFload(264); emitOp(0x57)
            emitDload(266); emitOp(0x58)
            emitAload(268); emitOp(0x57)
            emitIload(260)
            emitOp(0xAC)
        }

        val bytes = JvmClassFileWriter().assembleClassFile(
            constantPool = cp,
            accessFlags = JvmClassFileWriter.ACC_PUBLIC or JvmClassFileWriter.ACC_SUPER,
            thisInternalName = ownerInternal,
            superInternalName = JvmTypeDescriptor.OBJECT_INTERNAL,
            interfaces = emptyList(),
            fields = emptyList(),
            methods = methods,
            sourceFile = "StackMapMatrix.java"
        )
        val cls = DynamoClassLoader().defineAll(mapOf("com.example.verify.StackMapMatrix" to bytes)).values.first()

        assertEquals(22, cls.getMethod("frameVariants", Boolean::class.javaPrimitiveType).invoke(null, true))
        assertEquals(99, cls.getMethod("frameVariants", Boolean::class.javaPrimitiveType).invoke(null, false))
        assertEquals(-0.5f, cls.getMethod("stackFloatConvMonitor", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(null, 1, 2))
        assertEquals(8, cls.getMethod("arrayMatrix").invoke(null))
        assertNotNull(cls.getMethod("mergesAndLdcConstants", Int::class.javaPrimitiveType).invoke(null, 0))
        assertNotNull(cls.getMethod("mergesAndLdcConstants", Int::class.javaPrimitiveType).invoke(null, 1))
        assertEquals(15, cls.getMethod("wideLocalsAndLdcW").invoke(null))

        // Direct JvmStackMapFrameGenerator empty-code check
        val emptyGen = JvmStackMapFrameGenerator(ownerInternal, "empty", "()V", true, JvmConstantPoolBuilder())
        val emptyAnalysis = emptyGen.analyze(ByteArray(0), emptyList(), 0)
        assertEquals(0, emptyAnalysis.maxStack)
        assertEquals(0, emptyAnalysis.encodeStackMapTable(JvmConstantPoolBuilder()).size)
    }
}

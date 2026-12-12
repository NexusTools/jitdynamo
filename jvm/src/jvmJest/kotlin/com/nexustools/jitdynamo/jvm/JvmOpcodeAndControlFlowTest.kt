package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.jitdynamo.spi.DynamoValueCodec
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import kotlin.math.pow

private open class BasePlainBean {
    var inheritedFlag: Boolean = false
    var byteVal: Byte = 0
    var shortVal: Short = 0
    var charVal: Char = 'A'
}

private class PlainBean(var label: String) : BasePlainBean() {
    var intVal: Int = 10
    var longVal: Long = 20L
    var floatVal: Float = 1.5f
    var doubleVal: Double = 2.5
}

private class CoverageShape(
    override val dynamoShapeId: Int,
    private val map: Map<String, Int>,
    private val values: Array<Any?>
) : DynamoShapeObject {
    override fun readDynamoSlot(slot: Int): Any? = values[slot]
    override fun writeDynamoSlot(slot: Int, value: Any?) { values[slot] = value }
    override fun resolveDynamoSlot(name: String): Int = map[name] ?: -1
}

private class CoverageCell(var value: Any?)
private class CoverageClosure(val executor: (Array<Any?>) -> Any?)
private class CoverageTag(val name: String)

private class FullOpcodeHooks(
    private val onBackEdge: (() -> Unit)? = null
) : DynamoRuntimeHooks {
    override fun onLoopBackEdge() {
        onBackEdge?.invoke()
    }
    val env = HashMap<String, Any?>()
    val statics = HashMap<String, Any?>()
    var lastMethodCall: String? = null

    override fun dynamicBinary(opcode: DynamoOpcode, left: Any?, right: Any?): Any? {
        if (opcode == DynamoOpcode.DYN_POW) {
            return DynamoValueCodec.toDouble(left).pow(DynamoValueCodec.toDouble(right))
        }
        val a = DynamoValueCodec.toLong(left)
        val b = DynamoValueCodec.toLong(right)
        return when (opcode) {
            DynamoOpcode.DYN_ADD -> a + b
            DynamoOpcode.DYN_SUB -> a - b
            DynamoOpcode.DYN_MUL -> a * b
            DynamoOpcode.DYN_DIV -> a / b
            DynamoOpcode.DYN_MOD -> a % b
            DynamoOpcode.DYN_BIT_AND -> a and b
            DynamoOpcode.DYN_BIT_OR -> a or b
            DynamoOpcode.DYN_BIT_XOR -> a xor b
            DynamoOpcode.DYN_SHL -> a shl b.toInt()
            DynamoOpcode.DYN_SHR -> a shr b.toInt()
            DynamoOpcode.DYN_USHR -> a ushr b.toInt()
            else -> throw IllegalArgumentException("Unsupported binary: $opcode")
        }
    }

    override fun dynamicCompare(opcode: DynamoOpcode, left: Any?, right: Any?): Any? = when (opcode) {
        DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_STRICT_EQ -> left == right
        DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_NE -> left != right
        DynamoOpcode.DYN_LT -> DynamoValueCodec.toDouble(left) < DynamoValueCodec.toDouble(right)
        DynamoOpcode.DYN_LE -> DynamoValueCodec.toDouble(left) <= DynamoValueCodec.toDouble(right)
        DynamoOpcode.DYN_GT -> DynamoValueCodec.toDouble(left) > DynamoValueCodec.toDouble(right)
        DynamoOpcode.DYN_GE -> DynamoValueCodec.toDouble(left) >= DynamoValueCodec.toDouble(right)
        DynamoOpcode.DYN_SPACESHIP -> DynamoValueCodec.toDouble(left).compareTo(DynamoValueCodec.toDouble(right)).toLong()
        else -> throw IllegalArgumentException("Unsupported compare: $opcode")
    }

    override fun dynamicUnary(opcode: DynamoOpcode, value: Any?): Any? = when (opcode) {
        DynamoOpcode.DYN_NEG -> -DynamoValueCodec.toLong(value)
        DynamoOpcode.DYN_POS -> +DynamoValueCodec.toLong(value)
        DynamoOpcode.DYN_BIT_NOT -> DynamoValueCodec.toLong(value).inv()
        DynamoOpcode.DYN_NOT -> !isTruthy(value)
        else -> throw IllegalArgumentException("Unsupported unary: $opcode")
    }

    override fun dynamicConcat(left: Any?, right: Any?): Any? = "${left ?: "null"}${right ?: "null"}"
    override fun isTruthy(value: Any?): Boolean = DynamoValueCodec.toBoolean(value)
    override fun typeOf(value: Any?): String = when (value) {
        null -> "null"
        is String -> "string"
        is Long, is Int, is Double -> "number"
        is Boolean -> "boolean"
        else -> "object"
    }
    override fun instanceOf(value: Any?, target: Any?, typeName: String?): Boolean =
        value is CoverageTag && value.name == typeName
    override fun cast(value: Any?, targetType: DynamoType): Any? = DynamoValueCodec.coerceToType(value, targetType)

    @Suppress("UNCHECKED_CAST")
    override fun getProperty(target: Any?, name: String): Any? = (target as? Map<String, Any?>)?.get(name)

    @Suppress("UNCHECKED_CAST")
    override fun setProperty(target: Any?, name: String, value: Any?) {
        (target as? MutableMap<String, Any?>)?.set(name, value)
    }

    @Suppress("UNCHECKED_CAST")
    override fun deleteProperty(target: Any?, name: String): Boolean =
        (target as? MutableMap<String, Any?>)?.remove(name) != null

    @Suppress("UNCHECKED_CAST")
    override fun getIndex(target: Any?, index: Any?): Any? =
        (target as MutableList<Any?>)[DynamoValueCodec.toInt(index)]

    @Suppress("UNCHECKED_CAST")
    override fun setIndex(target: Any?, index: Any?, value: Any?) {
        (target as MutableList<Any?>)[DynamoValueCodec.toInt(index)] = value
    }

    @Suppress("UNCHECKED_CAST")
    override fun deleteIndex(target: Any?, index: Any?): Boolean {
        val list = target as MutableList<Any?>
        val idx = DynamoValueCodec.toInt(index)
        return if (idx in list.indices) {
            list[idx] = null
            true
        } else {
            false
        }
    }

    override fun getStatic(ownerAndMember: String): Any? = statics[ownerAndMember]
    override fun setStatic(ownerAndMember: String, value: Any?) { statics[ownerAndMember] = value }
    override fun callDirect(functionName: String, args: Array<Any?>): Any? =
        "host:$functionName:${args.joinToString(",")}"
    override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? {
        lastMethodCall = "$methodName:${args.size}"
        return "method:$methodName:${args.firstOrNull()}"
    }
    override fun callDynamic(callee: Any?, receiver: Any?, args: Array<Any?>): Any? = when (callee) {
        is CoverageClosure -> callee.executor(args)
        else -> "dyn:$callee:${receiver != null}:${args.size}"
    }
    override fun construct(callee: Any?, args: Array<Any?>): Any? = "constructed:$callee:${args.size}"
    override fun newObject(className: String?): Any = linkedMapOf<String, Any?>("__class" to className)
    override fun newArray(elements: Array<Any?>): Any = elements.toMutableList()
    override fun newInstance(className: String, args: Array<Any?>): Any = CoverageTag(className)
    override fun createClosure(function: DynamoFunctionDecl, captures: Array<Any?>, executor: (Array<Any?>) -> Any?): Any =
        CoverageClosure(executor)
    override fun allocCell(initialValue: Any?): Any = CoverageCell(initialValue)
    override fun loadCell(cell: Any?): Any? = (cell as CoverageCell).value
    override fun storeCell(cell: Any?, value: Any?) { (cell as CoverageCell).value = value }
    override fun loadEnv(name: String): Any? = env[name]
    override fun storeEnv(name: String, value: Any?) { env[name] = value }
    override fun defineEnv(name: String, value: Any?) { env[name] = value }
    override fun wrapException(throwable: Throwable): Any? = throwable
    override fun toThrowable(value: Any?): Throwable = value as? Throwable ?: RuntimeException(value.toString())
    override fun matchesExceptionType(exceptionValue: Any?, catchTypeFqn: String?): Boolean = true
    override fun awaitValue(value: Any?): Any? = "awaited:$value"
}

@JestSuite
val jvmOpcodeAndControlFlowSuite = jestSuite("JvmOpcodeAndControlFlowTest") {
    fun engine(): JvmDynamoEngine =
        JvmDynamoEngine(
            policy = DynamoTieringPolicy(allowInterpreterFallback = false, forceTier = DynamoExecutionTier.JVM_BYTECODE),
            optimizationLevel = DynamoOptimizationLevel.O0
        )

    it("testAllTypedArithmeticBitwiseConversionsBranchesAndSwitchVariants") {
        val hooks = FullOpcodeHooks()

        val mathFn = DynamoIrBuilder(
            id = "typedKitchenSink",
            name = "typedKitchenSink",
            params = listOf(DynamoParamDecl("seed", DynamoType.I32)),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            nop()
            val rSeed = allocReg(DynamoType.I32)
            val r32Small = allocReg(DynamoType.I32)
            val r32Mid = allocReg(DynamoType.I32)
            val r32Big = allocReg(DynamoType.I32)
            val r64A = allocReg(DynamoType.I64)
            val r64B = allocReg(DynamoType.I64)
            val r64C = allocReg(DynamoType.I64)
            val rF0 = allocReg(DynamoType.F64)
            val rF1 = allocReg(DynamoType.F64)
            val rFNegZero = allocReg(DynamoType.F64)
            val rF2 = allocReg(DynamoType.F64)
            val rFNan = allocReg(DynamoType.F64)
            val rBool = allocReg(DynamoType.Bool)
            val rDyn = allocReg(DynamoType.Dynamic)
            val rStr = allocReg(DynamoType.Str)
            val rArr = allocReg(DynamoType.ArrayOf(DynamoType.I64))

            loadParam(rSeed, 0)
            loadParam(r32Small, 99) // out of bounds param -> zero
            constI32(r32Small, -1)
            constI32(r32Small, 42)
            constI32(r32Mid, 1200)
            constI32(r32Big, 100_000)
            convI32ToI64(r64A, rSeed)
            convI32ToI64(r64B, r32Small)
            addI64(r64A, r64A, r64B)

            constI64(r64B, 0L)
            constI64(r64B, 1L)
            constI64(r64B, 7L)
            divI64(r64C, r64A, r64B)
            remI64(r64C, r64A, r64B)
            negI64(r64C, r64C)
            andI64(r64C, r64A, r64B)
            orI64(r64C, r64C, r64B)
            xorI64(r64C, r64C, r64B)
            constI64(r64B, 2L)
            shlI64(r64C, r64C, r64B)
            shrI64(r64C, r64C, r64B)
            ushrI64(r64C, r64C, r64B)

            for (pred in DynamoCmpPredicate.entries) {
                cmpI64(rBool, r64C, r64B, pred)
            }

            constF64(rF0, 0.0)
            constF64(rF1, 1.0)
            constF64(rFNegZero, -0.0)
            constF64(rF2, 5.5)
            divF64(rFNan, rF0, rF0) // NaN
            remF64(rF2, rF2, rF1)
            negF64(rF2, rF2)
            for (pred in DynamoCmpPredicate.entries) {
                cmpF64(rBool, rFNan, rF1, pred)
            }

            convI64ToF64(rF2, r64C)
            convF64ToI64(r64C, rF2)
            convI64ToI32(r32Small, r64C)

            constBool(rBool, true)
            move(r32Mid, rBool)
            move(rBool, r32Mid)
            move(r64B, rBool)
            move(rF2, rBool)
            move(rBool, r64B)
            move(rBool, rF2)
            move(r32Small, rF2)
            move(rF2, r32Small)
            move(rDyn, r32Small)
            move(rDyn, rBool)
            move(rDyn, rF2)
            move(r32Small, rDyn)
            move(rBool, rDyn)
            move(rF2, rDyn)

            box(rDyn, r64C, typeArg = null)
            box(rDyn, r64C, typeArg = DynamoType.I64)
            unbox(r64B, rDyn, DynamoType.I64)

            constNull(r32Small)
            constNull(r64B)
            constNull(rF2)
            constNull(rStr)
            constNull(rDyn)
            move(rArr, rDyn)

            ret(r64C)
        }.build()

        // Covers BRANCH_IF_TRUE / BRANCH_IF_FALSE on Bool, I32, I64, F64 (0.0, NaN, 2.0), Dynamic
        val branchFn = DynamoIrBuilder(
            id = "branchAllTypes",
            name = "branchAllTypes",
            params = listOf(DynamoParamDecl("x", DynamoType.F64)),
            returnType = DynamoType.I64
        ).apply {
            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")
            val b3 = createBlock("b3")
            val b4 = createBlock("b4")
            val bFail = createBlock("bFail")

            val x = allocReg(DynamoType.F64)
            val i32 = allocReg(DynamoType.I32)
            val i64 = allocReg(DynamoType.I64)
            val dyn = allocReg(DynamoType.Dynamic)
            val res = allocReg(DynamoType.I64)

            switchToBlock(b0)
            loadParam(x, 0)
            branchIfFalse(x, bFail, b1)

            switchToBlock(b1)
            constI32(i32, 1)
            branchIfTrue(i32, b2, bFail)

            switchToBlock(b2)
            constI64(i64, 1L)
            branchIfTrue(i64, b3, bFail)

            switchToBlock(b3)
            constStr(dyn, "non-empty")
            branchIfTrue(dyn, b4, bFail)

            switchToBlock(b4)
            constI64(res, 1L)
            ret(res)

            switchToBlock(bFail)
            constI64(res, 0L)
            ret(res)
        }.build()

        // Covers SWITCH_TABLE with empty keys and >32-bit 64-bit switch keys
        val emptySwitchFn = DynamoIrBuilder(
            id = "emptySwitch",
            name = "emptySwitch",
            params = listOf(DynamoParamDecl("k", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val b0 = createBlock("b0")
            val bDef = createBlock("bDef")
            val k = allocReg(DynamoType.I64)
            val out = allocReg(DynamoType.I64)
            switchToBlock(b0)
            loadParam(k, 0)
            switchTable(k, LongArray(0), IntArray(0), bDef)
            switchToBlock(bDef)
            constI64(out, 77L)
            ret(out)
        }.build()

        val wideKeySwitchFn = DynamoIrBuilder(
            id = "wideKeySwitch",
            name = "wideKeySwitch",
            params = listOf(DynamoParamDecl("k", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val b0 = createBlock("b0")
            val bHit = createBlock("bHit")
            val bDef = createBlock("bDef")
            val k = allocReg(DynamoType.I64)
            val out = allocReg(DynamoType.I64)
            switchToBlock(b0)
            loadParam(k, 0)
            switchTable(k, longArrayOf(5_000_000_000L, 5_000_000_000L), intArrayOf(bHit, bDef), bDef)
            switchToBlock(bHit)
            constI64(out, 1001L)
            ret(out)
            switchToBlock(bDef)
            constI64(out, -1L)
            ret(out)
        }.build()

        // Covers RETURN_VOID for Void, Dynamic, I64, F64, I32 and RETURN for Void
        val retVoidDynFn = DynamoIrBuilder("retVoidDyn", "retVoidDyn", returnType = DynamoType.Dynamic).apply {
            createBlock("entry"); retVoid()
        }.build()
        val retVoidI64Fn = DynamoIrBuilder("retVoidI64", "retVoidI64", returnType = DynamoType.I64).apply {
            createBlock("entry"); retVoid()
        }.build()
        val retVoidF64Fn = DynamoIrBuilder("retVoidF64", "retVoidF64", returnType = DynamoType.F64).apply {
            createBlock("entry"); retVoid()
        }.build()
        val retVoidI32Fn = DynamoIrBuilder("retVoidI32", "retVoidI32", returnType = DynamoType.I32).apply {
            createBlock("entry"); retVoid()
        }.build()
        val retValOnVoidFn = DynamoIrBuilder("retValOnVoid", "retValOnVoid", returnType = DynamoType.Void).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.I64)
            constI64(r, 1L)
            ret(r)
        }.build()

        // Static LOAD_THIS with receiver passed via invokeFunction
        val staticThisFn = DynamoIrBuilder("staticThis", "staticThis", returnType = DynamoType.Dynamic).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.Dynamic)
            loadThis(r)
            ret(r)
        }.build()

        val module = DynamoModule(
            name = "TypedCoverageMod",
            packageName = "com.example.cov",
            functions = listOf(
                mathFn, branchFn, emptySwitchFn, wideKeySwitchFn,
                retVoidDynFn, retVoidI64Fn, retVoidF64Fn, retVoidI32Fn, retValOnVoidFn, staticThisFn
            )
        )
        val compiled = engine().compileModule(module, hooks)

        expect(compiled.invokeFunction("typedKitchenSink", arrayOf(100)) is Long).toBe(true)
        expect(compiled.invokeFunction("branchAllTypes", arrayOf(2.0))).toBe(1L)
        expect(compiled.invokeFunction("branchAllTypes", arrayOf(0.0))).toBe(0L)
        expect(compiled.invokeFunction("branchAllTypes", arrayOf(Double.NaN))).toBe(0L)
        expect(compiled.invokeFunction("emptySwitch", arrayOf(0L))).toBe(77L)
        expect(compiled.invokeFunction("wideKeySwitch", arrayOf(5_000_000_000L))).toBe(1001L)
        expect(compiled.invokeFunction("wideKeySwitch", arrayOf(1L))).toBe(-1L)

        expect(compiled.invokeFunction("retVoidDyn")).toBe(Unit)
        expect(compiled.invokeFunction("retVoidI64")).toBe(0L)
        expect(compiled.invokeFunction("retVoidF64")).toBe(0.0)
        expect(compiled.invokeFunction("retVoidI32")).toBe(0)
        expect(compiled.invokeFunction("retValOnVoid")).toBe(Unit)
        expect(compiled.invokeFunction("staticThis", emptyArray(), null)).toBeNull()
        expect(compiled.invokeFunction("staticThis", emptyArray(), "recv-obj")).toBe("recv-obj")
    }

    it("testAllDynamicOpcodesHooksCellsEnvsCallsAndArrays") {
        val hooks = FullOpcodeHooks()

        val targetVoidFn = DynamoIrBuilder(
            id = "voidTarget",
            name = "voidTarget",
            params = listOf(DynamoParamDecl("a", DynamoType.I64), DynamoParamDecl("b", DynamoType.I64)),
            returnType = DynamoType.Void
        ).apply {
            createBlock("entry")
            retVoid()
        }.build()

        val simpleBeanClass = DynamoClassDecl(
            name = "SimpleBox",
            packageName = "com.example.dynops",
            constructors = listOf(
                DynamoConstructorDecl(
                    visibility = DynamoVisibility.PUBLIC,
                    function = DynamoIrBuilder(
                        id = "SimpleBox.<init>",
                        name = "<init>",
                        params = listOf(DynamoParamDecl("v", DynamoType.I64)),
                        returnType = DynamoType.Void
                    ).apply {
                        createBlock("entry")
                        val self = allocReg(DynamoType.Dynamic)
                        val v = allocReg(DynamoType.I64)
                        loadThis(self)
                        loadParam(v, 0)
                        setField(self, "v", v)
                        retVoid()
                    }.build()
                )
            ),
            fields = listOf(com.nexustools.jitdynamo.ir.DynamoFieldDecl("v", DynamoType.I64, DynamoVisibility.PUBLIC))
        )

        val dynFn = DynamoIrBuilder(
            id = "dynOpsAll",
            name = "dynOpsAll",
            returnType = DynamoType.Dynamic
        ).apply {
            createBlock("entry")
            val a = allocReg(DynamoType.Dynamic)
            val b = allocReg(DynamoType.Dynamic)
            val tmp = allocReg(DynamoType.Dynamic)
            val bFlag = allocReg(DynamoType.Bool)
            val s = allocReg(DynamoType.Str)
            val obj = allocReg(DynamoType.Dynamic)
            val arr = allocReg(DynamoType.Dynamic)
            val idx0 = allocReg(DynamoType.I32)
            val cell = allocReg(DynamoType.Dynamic)
            val res = allocReg(DynamoType.Dynamic)

            constI64(a, 10L)
            constI64(b, 3L)

            for (op in listOf(
                DynamoOpcode.DYN_ADD, DynamoOpcode.DYN_SUB, DynamoOpcode.DYN_MUL, DynamoOpcode.DYN_DIV,
                DynamoOpcode.DYN_MOD, DynamoOpcode.DYN_POW, DynamoOpcode.DYN_BIT_AND, DynamoOpcode.DYN_BIT_OR,
                DynamoOpcode.DYN_BIT_XOR, DynamoOpcode.DYN_SHL, DynamoOpcode.DYN_SHR, DynamoOpcode.DYN_USHR,
                DynamoOpcode.DYN_CONCAT, DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_EQ,
                DynamoOpcode.DYN_STRICT_NE, DynamoOpcode.DYN_LT, DynamoOpcode.DYN_LE, DynamoOpcode.DYN_GT,
                DynamoOpcode.DYN_GE, DynamoOpcode.DYN_SPACESHIP
            )) {
                dynBinary(op, tmp, a, b)
            }
            for (op in listOf(DynamoOpcode.DYN_NEG, DynamoOpcode.DYN_POS, DynamoOpcode.DYN_BIT_NOT, DynamoOpcode.DYN_NOT)) {
                dynUnary(op, tmp, a)
            }
            dynUnary(DynamoOpcode.DYN_TO_BOOL, bFlag, a)
            dynUnary(DynamoOpcode.DYN_TYPEOF, s, a)
            newInstance(tmp, "CustomTag", IntArray(0))
            dynInstanceOf(bFlag, tmp, targetReg = -1, typeName = "CustomTag")
            dynInstanceOf(bFlag, tmp, targetReg = a, typeName = null)
            dynCast(tmp, a, DynamoType.I64)

            newObject(obj, className = "Anon")
            newObject(tmp, className = null)
            setField(obj, "k", a)
            getField(tmp, obj, "k")
            deleteProp(bFlag, obj, "k")

            newArray(arr, intArrayOf(a, b))
            constI32(idx0, 0)
            getIndex(tmp, arr, idx0)
            setIndex(arr, idx0, b)
            deleteIndex(bFlag, arr, idx0)

            setStatic("Ext.STAT", a)
            getStatic(tmp, "Ext.STAT")

            // Direct calls: module Void target with fewer args + unused dst and non-unused dst, plus host fallback
            callDirect(-1, "voidTarget", intArrayOf(a))
            callDirect(tmp, "voidTarget", intArrayOf(a))
            callDirect(tmp, "hostFn", intArrayOf(a, b))

            // Dynamic newInstance on module class (via hooks/support) + construct + callDynamic + callVirtual fallback
            construct(tmp, a, intArrayOf(b))
            callDynamic(tmp, a, intArrayOf(b), receiverReg = -1)
            callDynamic(tmp, a, intArrayOf(b), receiverReg = obj)
            callVirtual(tmp, obj, "doStuff", intArrayOf(b))

            // Cells, env, await
            allocCell(cell, -1)
            allocCell(cell, a)
            storeCell(cell, b)
            loadCell(tmp, cell)
            defineEnv("g", b)
            storeEnv("g", a)
            loadEnv(tmp, "g")
            awaitValue(res, tmp)
            ret(res)
        }.build()

        // Generator exercising LOAD_PARAM, LOAD_ENV/STORE_ENV (both non-byRef and byRef), YIELD with dst, RETURN_VOID, hasNext/next
        val genParamFn = DynamoIrBuilder(
            id = "genWithParams",
            name = "genWithParams",
            params = listOf(DynamoParamDecl("start", DynamoType.I64)),
            returnType = DynamoType.Dynamic,
            isGenerator = true,
            captureNames = listOf("capVal"),
            captureIsByRef = booleanArrayOf(false)
        ).apply {
            createBlock("entry")
            val p = allocReg(DynamoType.I64)
            val oob = allocReg(DynamoType.I64)
            val envReg = allocReg(DynamoType.Dynamic)
            val sent = allocReg(DynamoType.Dynamic)
            val sum = allocReg(DynamoType.Dynamic)
            loadParam(p, 0)
            loadParam(oob, 99)
            storeEnv("capVal", p)
            loadEnv(envReg, "capVal")
            loadEnv(envReg, "missingGlobal")
            defineEnv("genEnv", p)
            yieldValue(sent, p)
            dynBinary(DynamoOpcode.DYN_ADD, sum, sent, p)
            yieldValue(sent, sum)
            retVoid()
        }.build()

        val module = DynamoModule(
            name = "DynCoverageMod",
            packageName = "com.example.dynops",
            classes = listOf(simpleBeanClass),
            functions = listOf(targetVoidFn, dynFn, genParamFn)
        )
        val compiled = engine().compileModule(module, hooks)
        expect(compiled.invokeFunction("dynOpsAll")).toBe("awaited:10")

        // Exercise JvmDynamoRuntimeSupport.newInstance directly on module class with arg coercion
        val holderClass = compiled.loadedClasses.values.first()
        val createdBean = JvmDynamoRuntimeSupport.newInstance(holderClass, hooks, "com.example.dynops.SimpleBox", arrayOf("42"))
        expect(JvmDynamoRuntimeSupport.getFieldOrProperty(hooks, createdBean, "v")).toBe(42L)

        // Exercise JvmGenerator hasNext / next / step(sentValue) / NoSuchElementException
        val gen1 = compiled.invokeFunction("genWithParams", arrayOf(5L)) as JvmGenerator
        expect(gen1.hasNext()).toBe(true)
        expect(gen1.hasNext()).toBe(true) // idempotent lookahead
        expect(gen1.next()).toBe(5L)
        val step2 = gen1.step(10L)
        expect(step2.done).toBe(false)
        expect(step2.value).toBe(15L)
        val step3 = gen1.step()
        expect(step3.done).toBe(true)
        expect(step3.value).toBe(Unit)
        expect(gen1.hasNext()).toBe(false)
        expect { gen1.next() }.toThrow(NoSuchElementException::class)
        expect(gen1.step().value).toBe(Unit)

        // Iterate via hasNext/next through to end
        val gen2 = compiled.invokeFunction("genWithParams", arrayOf(7L)) as JvmGenerator
        val collected = ArrayList<Any?>()
        while (gen2.hasNext()) {
            collected.add(gen2.next())
        }
        expect(collected.size).toBe(2)
        expect(gen2.finalValue).toBe(Unit)
    }

    it("testBootstrapOverloadsFallbacksAndReflectivePlainBeanFields") {
        val hooks = FullOpcodeHooks()
        val bean = PlainBean("initial")

        // Reflective getFieldOrProperty / setFieldOrProperty across all primitive/boxed/inherited fields + hook fallback
        expect(JvmDynamoRuntimeSupport.getFieldOrProperty(hooks, bean, "label")).toBe("initial")
        JvmDynamoRuntimeSupport.setFieldOrProperty(hooks, bean, "label", "updated")
        JvmDynamoRuntimeSupport.setFieldOrProperty(hooks, bean, "inheritedFlag", 1)
        JvmDynamoRuntimeSupport.setFieldOrProperty(hooks, bean, "byteVal", 5)
        JvmDynamoRuntimeSupport.setFieldOrProperty(hooks, bean, "shortVal", 6)
        JvmDynamoRuntimeSupport.setFieldOrProperty(hooks, bean, "charVal", 66)
        JvmDynamoRuntimeSupport.setFieldOrProperty(hooks, bean, "intVal", "12")
        JvmDynamoRuntimeSupport.setFieldOrProperty(hooks, bean, "longVal", 34)
        JvmDynamoRuntimeSupport.setFieldOrProperty(hooks, bean, "floatVal", 3.5)
        JvmDynamoRuntimeSupport.setFieldOrProperty(hooks, bean, "doubleVal", 4.5f)
        expect(bean.label).toBe("updated")
        expect(bean.inheritedFlag).toBe(true)
        expect(bean.byteVal).toBe(5.toByte())
        expect(bean.shortVal).toBe(6.toShort())
        expect(bean.charVal).toBe('B')
        expect(bean.intVal).toBe(12)
        expect(bean.longVal).toBe(34L)
        expect(bean.floatVal).toBe(3.5f)
        expect(bean.doubleVal).toBe(4.5)

        val mapTarget = mutableMapOf<String, Any?>("x" to 99)
        expect(JvmDynamoRuntimeSupport.getFieldOrProperty(hooks, mapTarget, "x")).toBe(99)
        JvmDynamoRuntimeSupport.setFieldOrProperty(hooks, mapTarget, "y", 100)
        expect(mapTarget["y"]).toBe(100)
        expect(JvmDynamoRuntimeSupport.getFieldOrProperty(hooks, bean, "nonexistent")).toBeNull()
        JvmDynamoRuntimeSupport.setFieldOrProperty(hooks, null, "x", 1)

        // Emit a class calling 3-arg and 4-arg bootstrapGetProp/SetProp/CallMethod/DynOp overloads directly
        val ownerInternal = "com/example/bsm/StandaloneIcSite"
        val cp = JvmConstantPoolBuilder()
        val methods = ArrayList<JvmClassFileWriter.MethodSpec>()

        fun emitIndyMethod(name: String, desc: String, build: JvmMethodCodeEmitter.() -> Unit) {
            val emitter = JvmMethodCodeEmitter(ownerInternal, name, desc, true, cp)
            emitter.build()
            methods.add(JvmClassFileWriter.MethodSpec(JvmClassFileWriter.ACC_PUBLIC or JvmClassFileWriter.ACC_STATIC, name, desc, emitter.buildCodeAttributeBytes()))
        }

        emitIndyMethod("get3", "(Ljava/lang/Object;)Ljava/lang/Object;") {
            emitAload(0)
            emitInvokeDynamic(
                JvmDynamoBootstrapMethods.INTERNAL_NAME,
                "bootstrapGetProp",
                "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
                emptyList(),
                "p",
                "(Ljava/lang/Object;)Ljava/lang/Object;"
            )
            emitOp(0xB0)
        }
        emitIndyMethod("get4", "(Ljava/lang/Object;)Ljava/lang/Object;") {
            emitAload(0)
            emitInvokeDynamic(
                JvmDynamoBootstrapMethods.INTERNAL_NAME,
                "bootstrapGetProp",
                "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;)Ljava/lang/invoke/CallSite;",
                listOf("p"),
                "getProp",
                "(Ljava/lang/Object;)Ljava/lang/Object;"
            )
            emitOp(0xB0)
        }
        emitIndyMethod("set3", "(Ljava/lang/Object;Ljava/lang/Object;)V") {
            emitAload(0); emitAload(1)
            emitInvokeDynamic(
                JvmDynamoBootstrapMethods.INTERNAL_NAME,
                "bootstrapSetProp",
                "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
                emptyList(),
                "p",
                "(Ljava/lang/Object;Ljava/lang/Object;)V"
            )
            emitOp(0xB1)
        }
        emitIndyMethod("set4", "(Ljava/lang/Object;Ljava/lang/Object;)V") {
            emitAload(0); emitAload(1)
            emitInvokeDynamic(
                JvmDynamoBootstrapMethods.INTERNAL_NAME,
                "bootstrapSetProp",
                "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;)Ljava/lang/invoke/CallSite;",
                listOf("p"),
                "setProp",
                "(Ljava/lang/Object;Ljava/lang/Object;)V"
            )
            emitOp(0xB1)
        }
        emitIndyMethod("call3", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;") {
            emitAload(0); emitAload(1)
            emitInvokeDynamic(
                JvmDynamoBootstrapMethods.INTERNAL_NAME,
                "bootstrapCallMethod",
                "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
                emptyList(),
                "m",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;"
            )
            emitOp(0xB0)
        }
        emitIndyMethod("call4", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;") {
            emitAload(0); emitAload(1)
            emitInvokeDynamic(
                JvmDynamoBootstrapMethods.INTERNAL_NAME,
                "bootstrapCallMethod",
                "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;)Ljava/lang/invoke/CallSite;",
                listOf("m"),
                "callM",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;"
            )
            emitOp(0xB0)
        }
        emitIndyMethod("dyn3", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;") {
            emitAload(0); emitAload(1)
            emitInvokeDynamic(
                JvmDynamoBootstrapMethods.INTERNAL_NAME,
                "bootstrapDynOp",
                "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
                emptyList(),
                "DYN_ADD",
                "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
            )
            emitOp(0xB0)
        }

        val bytes = JvmClassFileWriter().assembleClassFile(
            constantPool = cp,
            accessFlags = JvmClassFileWriter.ACC_PUBLIC or JvmClassFileWriter.ACC_SUPER,
            thisInternalName = ownerInternal,
            superInternalName = JvmTypeDescriptor.OBJECT_INTERNAL,
            interfaces = emptyList(),
            fields = emptyList(),
            methods = methods,
            sourceFile = "StandaloneIcSite.java"
        )
        val cls = DynamoClassLoader().defineAll(mapOf("com.example.bsm.StandaloneIcSite" to bytes)).values.first()

        JvmHooksContext.withHooks(hooks) {
            val nonShape = mutableMapOf<String, Any?>("p" to "mapVal")
            val missingSlotShape = CoverageShape(99, emptyMap(), emptyArray())
            val nullMethodShape = CoverageShape(100, mapOf("m" to 0, "p" to 0), arrayOf(null))

            expect(cls.getMethod("get3", Any::class.java).invoke(null, nonShape)).toBe("mapVal")
            expect(cls.getMethod("get4", Any::class.java).invoke(null, missingSlotShape)).toBeNull()

            cls.getMethod("set3", Any::class.java, Any::class.java).invoke(null, nonShape, "mapUpdated")
            expect(nonShape["p"]).toBe("mapUpdated")
            cls.getMethod("set4", Any::class.java, Any::class.java).invoke(null, missingSlotShape, "ignored")

            expect(cls.getMethod("call3", Any::class.java, Array<Any?>::class.java).invoke(null, nonShape, arrayOf<Any?>("arg1"))).toBe("method:m:arg1")
            expect(cls.getMethod("call4", Any::class.java, Array<Any?>::class.java).invoke(null, nullMethodShape, arrayOf<Any?>("arg1"))).toBe("method:m:arg1")
            // Second call hits fastCallMethod with null member -> hooks.callMethod fallback!
            expect(cls.getMethod("call4", Any::class.java, Array<Any?>::class.java).invoke(null, nullMethodShape, arrayOf<Any?>("arg2"))).toBe("method:m:arg2")

            expect(cls.getMethod("dyn3", Any::class.java, Any::class.java).invoke(null, 10L, 5L)).toBe(15L)
        }
    }

    it("emits throttled onLoopBackEdge checks in JVM bytecode and propagates loop budget interruptions cleanly") {
        var backEdgeCallbacks = 0
        val loopHooks = FullOpcodeHooks {
            backEdgeCallbacks++
            if (backEdgeCallbacks >= 3) {
                throw IllegalStateException("loop-budget-aborted:$backEdgeCallbacks")
            }
        }
        val spinFn = DynamoIrBuilder(
            id = "spinForever",
            name = "spinForever",
            returnType = DynamoType.I64
        ).apply {
            val entry = createBlock("entry")
            val loopHead = createBlock("loopHead")
            val exit = createBlock("exit")
            val rCond = allocReg(DynamoType.Bool)
            val rRet = allocReg(DynamoType.I64)

            switchToBlock(entry)
            constBool(rCond, true)
            jump(loopHead)

            switchToBlock(loopHead)
            branchIfTrue(rCond, loopHead, exit)

            switchToBlock(exit)
            constI64(rRet, 0L)
            ret(rRet)
        }.build()

        val module = DynamoModule(
            name = "LoopBackEdgeAbortMod",
            packageName = "com.example.loopabort",
            functions = listOf(spinFn)
        )
        val compiled = engine().compileModule(module, loopHooks)
        var thrown: Throwable? = null
        try {
            compiled.invokeFunction("spinForever")
        } catch (t: Throwable) {
            thrown = t
        }
        expect(thrown?.message.orEmpty()).toContain("loop-budget-aborted:3")
        expect(backEdgeCallbacks).toEqual(3)
        expect(compiled.stats.jvmInvocations > 0L).toBe(true)
        expect(compiled.stats.interpreterInvocations).toEqual(0L)
    }
}

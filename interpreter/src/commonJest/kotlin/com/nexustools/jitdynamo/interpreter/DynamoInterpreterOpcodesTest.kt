package com.nexustools.jitdynamo.interpreter

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoValueCodec
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import kotlin.math.pow

private class OpcodeShape(
    override val dynamoShapeId: Int,
    private val map: Map<String, Int>,
    private val slots: Array<Any?>
) : DynamoShapeObject {
    override fun readDynamoSlot(slot: Int): Any? = slots[slot]
    override fun writeDynamoSlot(slot: Int, value: Any?) {
        slots[slot] = value
    }
    override fun resolveDynamoSlot(name: String): Int = map[name] ?: -1
}

private class OpcodeCell(var value: Any?)

private class OpcodeHooks : DynamoRuntimeHooks {
    val env = HashMap<String, Any?>()
    val statics = HashMap<String, Any?>()
    var lastDirectVoidArg: Any? = null
    var lastReceiver: Any? = null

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
            else -> throw IllegalArgumentException("Unsupported: $opcode")
        }
    }

    override fun dynamicCompare(opcode: DynamoOpcode, left: Any?, right: Any?): Any? = when (opcode) {
        DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_STRICT_EQ -> left == right
        DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_NE -> left != right
        DynamoOpcode.DYN_LT -> DynamoValueCodec.toDouble(left) < DynamoValueCodec.toDouble(right)
        DynamoOpcode.DYN_LE -> DynamoValueCodec.toDouble(left) <= DynamoValueCodec.toDouble(right)
        DynamoOpcode.DYN_GT -> DynamoValueCodec.toDouble(left) > DynamoValueCodec.toDouble(right)
        DynamoOpcode.DYN_GE -> DynamoValueCodec.toDouble(left) >= DynamoValueCodec.toDouble(right)
        DynamoOpcode.DYN_SPACESHIP -> DynamoValueCodec.toDouble(left).compareTo(DynamoValueCodec.toDouble(right))
        else -> throw IllegalArgumentException("Unsupported: $opcode")
    }

    override fun dynamicUnary(opcode: DynamoOpcode, value: Any?): Any? = when (opcode) {
        DynamoOpcode.DYN_NEG -> -DynamoValueCodec.toLong(value)
        DynamoOpcode.DYN_POS -> +DynamoValueCodec.toLong(value)
        DynamoOpcode.DYN_BIT_NOT -> DynamoValueCodec.toLong(value).inv()
        DynamoOpcode.DYN_NOT -> !isTruthy(value)
        else -> throw IllegalArgumentException("Unsupported: $opcode")
    }

    override fun dynamicConcat(left: Any?, right: Any?): Any? =
        "${DynamoValueCodec.toStringValue(left)}${DynamoValueCodec.toStringValue(right)}"

    override fun isTruthy(value: Any?): Boolean = DynamoValueCodec.toBoolean(value)

    override fun typeOf(value: Any?): String = when (value) {
        null -> "null"
        is Boolean -> "boolean"
        is Number -> "number"
        is String -> "string"
        else -> "object"
    }

    override fun instanceOf(value: Any?, target: Any?, typeName: String?): Boolean =
        (typeName == "String" && value is String) || (target == "MapTag" && value is Map<*, *>)

    override fun cast(value: Any?, targetType: DynamoType): Any? = DynamoValueCodec.coerceToType(value, targetType)

    override fun getProperty(target: Any?, name: String): Any? = when (target) {
        is OpcodeShape -> target.resolveDynamoSlot(name).let { if (it >= 0) target.readDynamoSlot(it) else null }
        is Map<*, *> -> target[name]
        else -> null
    }

    override fun setProperty(target: Any?, name: String, value: Any?) {
        @Suppress("UNCHECKED_CAST")
        if (target is MutableMap<*, *>) (target as MutableMap<String, Any?>)[name] = value
    }

    override fun deleteProperty(target: Any?, name: String): Boolean {
        if (target is MutableMap<*, *>) return target.remove(name) != null
        return false
    }

    override fun getIndex(target: Any?, index: Any?): Any? {
        @Suppress("UNCHECKED_CAST")
        return (target as MutableList<Any?>)[DynamoValueCodec.toInt(index)]
    }

    override fun setIndex(target: Any?, index: Any?, value: Any?) {
        @Suppress("UNCHECKED_CAST")
        (target as MutableList<Any?>)[DynamoValueCodec.toInt(index)] = value
    }

    override fun deleteIndex(target: Any?, index: Any?): Boolean {
        @Suppress("UNCHECKED_CAST")
        val list = target as MutableList<Any?>
        val idx = DynamoValueCodec.toInt(index)
        if (idx in list.indices) {
            list[idx] = null
            return true
        }
        return false
    }

    override fun getStatic(ownerAndMember: String): Any? = statics[ownerAndMember]

    override fun setStatic(ownerAndMember: String, value: Any?) {
        statics[ownerAndMember] = value
    }

    override fun callDirect(functionName: String, args: Array<Any?>): Any? = when (functionName) {
        "host_add" -> DynamoValueCodec.toLong(args[0]) + DynamoValueCodec.toLong(args[1])
        "host_record" -> {
            lastDirectVoidArg = args.firstOrNull()
            Unit
        }
        else -> throw UnsupportedOperationException("Unknown direct fn $functionName")
    }

    override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? {
        lastReceiver = receiver
        if (methodName == "tag" && receiver is Map<*, *>) {
            return "map:${receiver["k"]}"
        }
        if (methodName == "fallback" && receiver is OpcodeShape) {
            return "shape-fallback:${receiver.dynamoShapeId}"
        }
        return "method:$methodName:${args.size}"
    }

    override fun callDynamic(callee: Any?, receiver: Any?, args: Array<Any?>): Any? {
        lastReceiver = receiver
        @Suppress("UNCHECKED_CAST")
        return (callee as (Array<Any?>) -> Any?)(args)
    }

    override fun construct(callee: Any?, args: Array<Any?>): Any? = callDynamic(callee, null, args)
    override fun newObject(className: String?): Any = LinkedHashMap<String, Any?>().apply {
        if (className != null) put("__class", className)
    }
    override fun newArray(elements: Array<Any?>): Any = elements.toMutableList()
    override fun newInstance(className: String, args: Array<Any?>): Any = "$className(${args.joinToString()})"
    override fun createClosure(function: DynamoFunctionDecl, captures: Array<Any?>, executor: (Array<Any?>) -> Any?): Any = executor
    override fun allocCell(initialValue: Any?): Any = OpcodeCell(initialValue)
    override fun loadCell(cell: Any?): Any? = (cell as OpcodeCell).value
    override fun storeCell(cell: Any?, value: Any?) {
        (cell as OpcodeCell).value = value
    }
    override fun loadEnv(name: String): Any? = env[name]
    override fun storeEnv(name: String, value: Any?) {
        env[name] = value
    }
    override fun defineEnv(name: String, value: Any?) {
        env[name] = value
    }
    override fun wrapException(throwable: Throwable): Any? = throwable
    override fun toThrowable(value: Any?): Throwable = value as? Throwable ?: DynamoException(value)
    override fun matchesExceptionType(exceptionValue: Any?, catchTypeFqn: String?): Boolean = true
    override fun awaitValue(value: Any?): Any? = "awaited:$value"
}

@JestSuite
val dynamoInterpreterOpcodesTestSuite = jestSuite("DynamoInterpreterOpcodesTest") {
    val verifier = DynamoIrVerifier()
    fun emptyIntArray(): IntArray = IntArray(0)

    it("executesTypedNumericBitwiseComparisonConversionAndBoxOpcodes") {
        val builder = DynamoIrBuilder("typed_all", returnType = DynamoType.Dynamic)
        val rI32 = builder.allocReg(DynamoType.I32)
        val rI64 = builder.allocReg(DynamoType.I64)
        val rI64b = builder.allocReg(DynamoType.I64)
        val rI64Copy = builder.allocReg(DynamoType.I64)
        val rF64a = builder.allocReg(DynamoType.F64)
        val rF64b = builder.allocReg(DynamoType.F64)
        val rF64Copy = builder.allocReg(DynamoType.F64)
        val rBool = builder.allocReg(DynamoType.Bool)
        val rDyn = builder.allocReg(DynamoType.Dynamic)
        val rDyn2 = builder.allocReg(DynamoType.Dynamic)
        val rOut = builder.allocReg(DynamoType.Dynamic)

        builder.nop()
        builder.constI32(rI32, 15)
        builder.constI32(rDyn, 15) // CONST_I32 into Dynamic
        builder.convI32ToI64(rI64, rI32)
        builder.constI64(rI64b, 4L)
        builder.subI64(rI64, rI64, rI64b) // 11
        builder.remI64(rI64, rI64, rI64b) // 3
        builder.negI64(rI64, rI64) // -3
        builder.andI64(rI64, rI64, rI64b) // 4
        builder.orI64(rI64, rI64, rI64b) // 4
        builder.xorI64(rI64, rI64, rI64b) // 0
        builder.constI64(rI64b, 2L)
        builder.constI64(rI64, -8L)
        builder.shlI64(rI64, rI64, rI64b) // -32
        builder.shrI64(rI64, rI64, rI64b) // -8
        builder.move(rI64Copy, rI64)
        builder.convI64ToI32(rI32, rI64Copy)
        builder.convI64ToF64(rF64a, rI64Copy) // -8.0

        builder.constF64(rF64b, 3.0)
        builder.addF64(rF64a, rF64a, rF64b) // -5.0
        builder.subF64(rF64a, rF64a, rF64b) // -8.0
        builder.remF64(rF64a, rF64a, rF64b) // -2.0
        builder.move(rF64Copy, rF64a)

        // All 6 CMP_I64 and CMP_F64 predicates
        for (pred in DynamoCmpPredicate.entries) {
            builder.cmpI64(rBool, rI64Copy, rI64b, pred)
            builder.cmpF64(rBool, rF64Copy, rF64b, pred)
        }

        // Mixed register coercions + BOX/UNBOX
        builder.constBool(rDyn, true) // CONST_BOOL into Dynamic
        builder.box(rDyn2, rI32, DynamoType.I32)
        builder.box(rOut, rDyn2, null)
        builder.unbox(rI64, rDyn2, DynamoType.I64)
        builder.move(rDyn, rOut)
        // Cross-type writes/reads (I64 <-> F64 <-> Dynamic)
        builder.addI64(rDyn, rF64Copy, rI64)
        builder.addF64(rDyn2, rI64, rF64Copy)
        builder.ret(rDyn2)

        val fn = builder.build()
        verifier.verify(fn)
        val res = DynamoInterpreter(OpcodeHooks()).execute(fn)
        expect(res).toBe(-10.0)
    }

    it("executesAllDynamicObjectArrayCellEnvCallAndAwaitOpcodes") {
        val builder = DynamoIrBuilder(
            "dyn_all",
            params = listOf(DynamoParamDecl("a"), DynamoParamDecl("opt")),
            returnType = DynamoType.Dynamic
        )
        val rA = builder.allocReg(DynamoType.Dynamic)
        val rOpt = builder.allocReg(DynamoType.Dynamic)
        val rThis = builder.allocReg(DynamoType.Dynamic)
        val rObj = builder.allocReg(DynamoType.Dynamic)
        val rArr = builder.allocReg(DynamoType.Dynamic)
        val rCell = builder.allocReg(DynamoType.Dynamic)
        val rTmp = builder.allocReg(DynamoType.Dynamic)
        val rTmp2 = builder.allocReg(DynamoType.Dynamic)
        val rIdx = builder.allocReg(DynamoType.I64)
        val rBool = builder.allocReg(DynamoType.Bool)
        val rNull = builder.allocReg(DynamoType.Dynamic)

        val b0 = builder.createBlock("b0")
        val bF64Branch = builder.createBlock("f64branch")
        val bExit = builder.createBlock("exit")

        builder.switchToBlock(b0)
        builder.loadParam(rA, 0)
        builder.loadParam(rOpt, 1) // omitted -> null
        builder.loadThis(rThis)
        builder.constNull(rNull)

        // All dynamic binary ops
        builder.constI64(rTmp, 6L)
        builder.constI64(rTmp2, 2L)
        builder.dynBinary(DynamoOpcode.DYN_ADD, rTmp, rTmp, rTmp2) // 8
        builder.dynBinary(DynamoOpcode.DYN_SUB, rTmp, rTmp, rTmp2) // 6
        builder.dynBinary(DynamoOpcode.DYN_MUL, rTmp, rTmp, rTmp2) // 12
        builder.dynBinary(DynamoOpcode.DYN_DIV, rTmp, rTmp, rTmp2) // 6
        builder.dynBinary(DynamoOpcode.DYN_MOD, rTmp, rTmp, rTmp2) // 0
        builder.dynBinary(DynamoOpcode.DYN_POW, rTmp, rTmp2, rTmp2) // 4.0
        builder.dynBinary(DynamoOpcode.DYN_BIT_AND, rTmp, rA, rTmp2)
        builder.dynBinary(DynamoOpcode.DYN_BIT_OR, rTmp, rA, rTmp2)
        builder.dynBinary(DynamoOpcode.DYN_BIT_XOR, rTmp, rA, rTmp2)
        builder.dynBinary(DynamoOpcode.DYN_SHL, rTmp, rTmp2, rTmp2)
        builder.dynBinary(DynamoOpcode.DYN_SHR, rTmp, rTmp, rTmp2)
        builder.dynBinary(DynamoOpcode.DYN_USHR, rTmp, rTmp, rTmp2)

        // Concat & comparisons & unary & typeof/toBool/instanceof/cast
        builder.dynBinary(DynamoOpcode.DYN_CONCAT, rTmp, rThis, rOpt)
        for (cmpOp in listOf(
            DynamoOpcode.DYN_EQ,
            DynamoOpcode.DYN_NE,
            DynamoOpcode.DYN_STRICT_EQ,
            DynamoOpcode.DYN_STRICT_NE,
            DynamoOpcode.DYN_LT,
            DynamoOpcode.DYN_LE,
            DynamoOpcode.DYN_GT,
            DynamoOpcode.DYN_GE,
            DynamoOpcode.DYN_SPACESHIP
        )) {
            builder.dynBinary(cmpOp, rTmp, rA, rTmp2)
        }
        builder.dynUnary(DynamoOpcode.DYN_NEG, rTmp, rTmp2)
        builder.dynUnary(DynamoOpcode.DYN_POS, rTmp, rTmp)
        builder.dynUnary(DynamoOpcode.DYN_BIT_NOT, rTmp, rTmp2)
        builder.dynUnary(DynamoOpcode.DYN_NOT, rTmp, rNull)
        builder.dynUnary(DynamoOpcode.DYN_TO_BOOL, rBool, rTmp)
        builder.dynUnary(DynamoOpcode.DYN_TYPEOF, rTmp, rThis)
        builder.dynInstanceOf(rBool, rThis, typeName = "String")
        builder.dynCast(rTmp, rA, DynamoType.I64)

        // Objects, arrays, fields, indices, statics
        builder.newObject(rObj, "Box")
        builder.setField(rObj, "k", rThis)
        builder.getField(rTmp, rObj, "k")
        builder.constStr(rTmp2, "MapTag")
        builder.dynInstanceOf(rBool, rObj, targetReg = rTmp2)
        builder.callVirtual(rTmp, rObj, "tag")
        builder.deleteProp(rBool, rObj, "k")

        builder.newArray(rArr, intArrayOf(rA, rTmp2))
        builder.constI64(rIdx, 0L)
        builder.setIndex(rArr, rIdx, rThis)
        builder.getIndex(rTmp, rArr, rIdx)
        builder.deleteIndex(rBool, rArr, rIdx)

        builder.setStatic("Mod.S", rThis)
        builder.getStatic(rTmp, "Mod.S")

        // Direct hook call (with dst and void dst=-1), construct, cells, env, await
        builder.callDirect(rTmp, "host_add", intArrayOf(rA, rA))
        builder.callDirect(-1, "host_record", intArrayOf(rTmp))
        builder.allocCell(rCell)
        builder.storeCell(rCell, rTmp)
        builder.loadCell(rTmp2, rCell)
        builder.defineEnv("g_x", rTmp2)
        builder.storeEnv("g_x", rTmp2)
        builder.loadEnv(rTmp, "g_x")
        builder.awaitValue(rTmp, rTmp)

        val rCtor = builder.allocReg(DynamoType.Dynamic)
        builder.loadParam(rCtor, 2)
        builder.construct(rTmp, rCtor, intArrayOf(rTmp))
        builder.callDynamic(rTmp, rCtor, intArrayOf(rTmp), receiverReg = rThis)

        // Evaluate F64 and Dynamic branch conditions
        val rFCond = builder.allocReg(DynamoType.F64)
        builder.constF64(rFCond, 1.0)
        builder.branchIfTrue(rFCond, bF64Branch, bExit)

        builder.switchToBlock(bF64Branch)
        builder.branchIfTrue(rOpt, bExit, bExit) // Dynamic null -> false

        builder.switchToBlock(bExit)
        builder.ret(rTmp)

        val fn = builder.build()
        verifier.verify(fn)

        val hooks = OpcodeHooks()
        val ctorFn: (Array<Any?>) -> Any? = { args -> "constructed:${args[0]}" }
        val result = DynamoInterpreter(hooks).execute(fn, arrayOf(5L, null, ctorFn), receiver = "myThis")
        expect(result).toBe("constructed:constructed:awaited:10")
        expect(hooks.lastDirectVoidArg).toBe(10L)
        expect(hooks.lastReceiver).toBe("myThis")
    }

    it("exercisesCallMethodIcFallbackMegamorphicAndNonByRefCaptures") {
        val hooks = OpcodeHooks()
        val interpreter = DynamoInterpreter(hooks)

        // 1. CALL_METHOD_IC across non-shape object, missing-slot shape object, and megamorphic transition
        val icBuilder = DynamoIrBuilder(
            "call_ic_paths",
            params = listOf(DynamoParamDecl("target")),
            returnType = DynamoType.Dynamic
        )
        val rT = icBuilder.allocReg(DynamoType.Dynamic)
        val rRes = icBuilder.allocReg(DynamoType.Dynamic)
        val slot = icBuilder.allocIcSlot("fallback")
        icBuilder.loadParam(rT, 0)
        icBuilder.callMethodIc(rRes, rT, "fallback", emptyIntArray(), slot)
        icBuilder.ret(rRes)

        val compiledIc = interpreter.compileFunction(icBuilder.build())
        // Non-shape target -> hooks.callMethod
        expect(compiledIc.invoke(arrayOf("plain"))).toBe("method:fallback:0")
        // Shape target without "fallback" slot -> resolveDynamoSlot == -1 -> hooks.callMethod
        val noMethodShape = OpcodeShape(1, emptyMap(), emptyArray())
        expect(compiledIc.invoke(arrayOf(noMethodShape))).toBe("shape-fallback:1")
        // Force MEGAMORPHIC and call again
        val methodCallable: (Array<Any?>) -> Any? = { "from-slot" }
        for (sid in 2..6) {
            val s = OpcodeShape(sid, mapOf("fallback" to 0), arrayOf(methodCallable))
            compiledIc.invoke(arrayOf(s))
        }
        expect(compiledIc.icSlots[0].state).toBe(DynamoPolymorphicIC.State.MEGAMORPHIC)
        expect(compiledIc.invoke(arrayOf(noMethodShape))).toBe("shape-fallback:1")

        // 2. Non-by-ref capture LOAD_ENV / STORE_ENV and RETURN_VOID
        val inner = DynamoIrBuilder(
            "inner_non_byref",
            returnType = DynamoType.I64,
            captureNames = listOf("cap"),
            captureIsByRef = booleanArrayOf(false)
        ).apply {
            val rV = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            loadEnv(rV, "cap")
            constI64(rOne, 1L)
            addI64(rV, rV, rOne)
            storeEnv("cap", rV)
            loadEnv(rV, "cap")
            ret(rV)
        }.build()

        val outer = DynamoIrBuilder("outer_non_byref", returnType = DynamoType.I64).apply {
            val rInit = allocReg(DynamoType.I64)
            val rCls = allocReg(DynamoType.Dynamic)
            val rRes = allocReg(DynamoType.I64)
            constI64(rInit, 7L)
            makeClosure(rCls, "inner_non_byref", intArrayOf(rInit))
            callDynamic(rRes, rCls)
            ret(rRes)
            addNestedFunction(inner)
        }.build()
        expect(interpreter.execute(outer)).toBe(8L)

        val voidFn = DynamoIrBuilder("void_fn", returnType = DynamoType.Void).apply {
            retVoid()
        }.build()
        expect(interpreter.execute(voidFn)).toBe(Unit)
    }
}

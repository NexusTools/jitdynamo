package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.jitdynamo.spi.DynamoValueCodec
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import kotlin.math.pow

private class NativeTestShapeObject(
    override val dynamoShapeId: Int,
    private val slotByName: MutableMap<String, Int>,
    private val slotValues: MutableList<Any?>
) : DynamoShapeObject {
    var resolveCalls: Int = 0

    override fun readDynamoSlot(slot: Int): Any? = slotValues[slot]

    override fun writeDynamoSlot(slot: Int, value: Any?) {
        slotValues[slot] = value
    }

    override fun resolveDynamoSlot(name: String): Int {
        resolveCalls++
        return slotByName[name] ?: -1
    }
}

private class NativeTestCell(var value: Any?)

private class NativeTestClosure(
    val fn: DynamoFunctionDecl,
    val captures: Array<Any?>,
    val executor: (Array<Any?>) -> Any?
)

private class NativeTestGuestError(val typeName: String, val messageText: String)

private class NativeTestRuntimeHooks : DynamoRuntimeHooks {
    val env = HashMap<String, Any?>()
    val statics = HashMap<String, Any?>()

    override fun dynamicBinary(opcode: DynamoOpcode, left: Any?, right: Any?): Any? {
        return if (left is Double || right is Double || opcode == DynamoOpcode.DYN_POW) {
            val a = DynamoValueCodec.toDouble(left)
            val b = DynamoValueCodec.toDouble(right)
            when (opcode) {
                DynamoOpcode.DYN_ADD -> a + b
                DynamoOpcode.DYN_SUB -> a - b
                DynamoOpcode.DYN_MUL -> a * b
                DynamoOpcode.DYN_DIV -> a / b
                DynamoOpcode.DYN_MOD -> a % b
                DynamoOpcode.DYN_POW -> a.pow(b)
                else -> throw IllegalArgumentException("Unsupported fp binary opcode: $opcode")
            }
        } else {
            val a = DynamoValueCodec.toLong(left)
            val b = DynamoValueCodec.toLong(right)
            when (opcode) {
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
                else -> throw IllegalArgumentException("Unsupported int binary opcode: $opcode")
            }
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
        else -> throw IllegalArgumentException("Unsupported compare opcode: $opcode")
    }

    override fun dynamicUnary(opcode: DynamoOpcode, value: Any?): Any? = when (opcode) {
        DynamoOpcode.DYN_NEG -> if (value is Double) -value else -DynamoValueCodec.toLong(value)
        DynamoOpcode.DYN_POS -> if (value is Double) value else DynamoValueCodec.toLong(value)
        DynamoOpcode.DYN_BIT_NOT -> DynamoValueCodec.toLong(value).inv()
        DynamoOpcode.DYN_NOT -> !isTruthy(value)
        else -> throw IllegalArgumentException("Unsupported unary opcode: $opcode")
    }

    override fun dynamicConcat(left: Any?, right: Any?): Any? =
        "${DynamoValueCodec.toStringValue(left)}${DynamoValueCodec.toStringValue(right)}"

    override fun isTruthy(value: Any?): Boolean = DynamoValueCodec.toBoolean(value)

    override fun typeOf(value: Any?): String = when (value) {
        null -> "null"
        is Boolean -> "boolean"
        is Int, is Long, is Double -> "number"
        is String -> "string"
        is NativeTestClosure -> "function"
        else -> "object"
    }

    override fun instanceOf(value: Any?, target: Any?, typeName: String?): Boolean =
        value is NativeTestGuestError && value.typeName == typeName

    override fun cast(value: Any?, targetType: DynamoType): Any? =
        DynamoValueCodec.coerceToType(value, targetType)

    override fun getProperty(target: Any?, name: String): Any? = when (target) {
        is DynamoShapeObject -> {
            val slot = target.resolveDynamoSlot(name)
            if (slot >= 0) target.readDynamoSlot(slot) else null
        }
        is Map<*, *> -> target[name]
        else -> null
    }

    override fun setProperty(target: Any?, name: String, value: Any?) {
        when (target) {
            is DynamoShapeObject -> {
                val slot = target.resolveDynamoSlot(name)
                if (slot >= 0) target.writeDynamoSlot(slot, value)
            }
            is MutableMap<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                (target as MutableMap<String, Any?>)[name] = value
            }
        }
    }

    override fun deleteProperty(target: Any?, name: String): Boolean =
        if (target is MutableMap<*, *>) target.remove(name) != null else false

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
        "host_boom" -> throw IllegalStateException("host failure: ${args.firstOrNull()}")
        "host_add" -> DynamoValueCodec.toLong(args[0]) + DynamoValueCodec.toLong(args[1])
        else -> throw UnsupportedOperationException("No host function '$functionName'")
    }

    override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? {
        val member = getProperty(receiver, methodName)
        return if (member != null) callDynamic(member, receiver, args) else null
    }

    override fun callDynamic(callee: Any?, receiver: Any?, args: Array<Any?>): Any? = when (callee) {
        is NativeTestClosure -> callee.executor(args)
        is Function1<*, *> -> {
            @Suppress("UNCHECKED_CAST")
            (callee as (Array<Any?>) -> Any?)(args)
        }
        else -> throw IllegalStateException("Not callable: $callee")
    }

    override fun construct(callee: Any?, args: Array<Any?>): Any? = callDynamic(callee, null, args)

    override fun newObject(className: String?): Any = LinkedHashMap<String, Any?>()

    override fun newArray(elements: Array<Any?>): Any = elements.toMutableList()

    override fun newInstance(className: String, args: Array<Any?>): Any =
        NativeTestGuestError(className, args.firstOrNull()?.toString() ?: className)

    override fun createClosure(
        function: DynamoFunctionDecl,
        captures: Array<Any?>,
        executor: (Array<Any?>) -> Any?
    ): Any = NativeTestClosure(function, captures, executor)

    override fun allocCell(initialValue: Any?): Any = NativeTestCell(initialValue)

    override fun loadCell(cell: Any?): Any? = (cell as NativeTestCell).value

    override fun storeCell(cell: Any?, value: Any?) {
        (cell as NativeTestCell).value = value
    }

    override fun loadEnv(name: String): Any? = env[name]

    override fun storeEnv(name: String, value: Any?) {
        env[name] = value
    }

    override fun defineEnv(name: String, value: Any?) {
        env[name] = value
    }

    override fun wrapException(throwable: Throwable): Any? =
        if (throwable is DynamoException) throwable.payload else NativeTestGuestError("HostError", throwable.message ?: "error")

    override fun toThrowable(value: Any?): Throwable =
        value as? Throwable ?: DynamoException(value)

    override fun matchesExceptionType(exceptionValue: Any?, catchTypeFqn: String?): Boolean {
        if (catchTypeFqn == null) return true
        return exceptionValue is NativeTestGuestError && exceptionValue.typeName == catchTypeFqn
    }

    override fun awaitValue(value: Any?): Any? = value
}

@JestSuite
val nativeJitRealExecutionTestSuite = jestSuite("NativeJitRealExecutionTest") {
    fun strictNativePolicy() = DynamoTieringPolicy(
        invocationThreshold = 0,
        loopBackEdgeThreshold = 0,
        allowInterpreterFallback = false,
        forceTier = DynamoExecutionTier.NATIVE_JIT
    )

    it("executesLoopAndIfElseInStrictNativeJit") {
        // sumEven(n): sum of even integers in 1..n using loop + if/else
        val fn = DynamoIrBuilder(
            id = "sum_even",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val rN = allocReg(DynamoType.I64)
            val rI = allocReg(DynamoType.I64)
            val rSum = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rTwo = allocReg(DynamoType.I64)
            val rRem = allocReg(DynamoType.I64)
            val rZero = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val rIsEven = allocReg(DynamoType.Bool)

            val entry = createBlock("entry")
            val header = createBlock("header")
            val checkEven = createBlock("check_even")
            val addEven = createBlock("add_even")
            val step = createBlock("step")
            val exit = createBlock("exit")

            switchToBlock(entry)
            loadParam(rN, 0)
            constI64(rI, 1L)
            constI64(rSum, 0L)
            constI64(rOne, 1L)
            constI64(rTwo, 2L)
            constI64(rZero, 0L)
            jump(header)

            switchToBlock(header)
            cmpI64(rCond, rI, rN, DynamoCmpPredicate.LE)
            branchIfFalse(rCond, exit, checkEven)

            switchToBlock(checkEven)
            remI64(rRem, rI, rTwo)
            cmpI64(rIsEven, rRem, rZero, DynamoCmpPredicate.EQ)
            branchIfTrue(rIsEven, addEven, step)

            switchToBlock(addEven)
            addI64(rSum, rSum, rI)
            jump(step)

            switchToBlock(step)
            addI64(rI, rI, rOne)
            jump(header)

            switchToBlock(exit)
            ret(rSum)
        }.build()

        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            val compiled = engine.compileFunction(fn, NativeTestRuntimeHooks())
            expect(compiled.tier).toBe(DynamoExecutionTier.NATIVE_JIT)
            expect(compiled.invoke(arrayOf(100L))).toBe(2550L)
            expect(compiled.invoke(arrayOf(1L))).toBe(0L)
            expect(engine.stats.nativeInvocations > 0L).toBe(true)
            expect(engine.stats.interpreterInvocations).toBe(0L)
        }
    }

    it("executesRecursionViaCallDirectThroughNativeTrampoline") {
        val fib = DynamoIrBuilder(
            id = "fib",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val rN = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rTwo = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val rN1 = allocReg(DynamoType.I64)
            val rN2 = allocReg(DynamoType.I64)
            val rF1 = allocReg(DynamoType.I64)
            val rF2 = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)

            val entry = createBlock("entry")
            val base = createBlock("base")
            val recurse = createBlock("recurse")

            switchToBlock(entry)
            loadParam(rN, 0)
            constI64(rOne, 1L)
            constI64(rTwo, 2L)
            cmpI64(rCond, rN, rOne, DynamoCmpPredicate.LE)
            branchIfTrue(rCond, base, recurse)

            switchToBlock(base)
            ret(rN)

            switchToBlock(recurse)
            subI64(rN1, rN, rOne)
            subI64(rN2, rN, rTwo)
            callDirect(rF1, "fib", intArrayOf(rN1))
            callDirect(rF2, "fib", intArrayOf(rN2))
            addI64(rOut, rF1, rF2)
            ret(rOut)
        }.build()

        val module = DynamoModule(name = "FibModule", functions = listOf(fib))
        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            val compiledMod = engine.compileModule(module, NativeTestRuntimeHooks())
            val res = compiledMod.invokeFunction("fib", arrayOf(10L))
            expect(res).toBe(55L)
            expect(engine.stats.nativeInvocations >= 100L).toBe(true)
            expect(engine.stats.interpreterInvocations).toBe(0L)
        }
    }

    it("executes64BitIntAndFloatingPointArithmeticConversionsAndComparisons") {
        val intFn = DynamoIrBuilder(
            id = "int_ops",
            params = listOf(DynamoParamDecl("a", DynamoType.I64), DynamoParamDecl("b", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val rA = allocReg(DynamoType.I64)
            val rB = allocReg(DynamoType.I64)
            val rC = allocReg(DynamoType.I64)
            val rD = allocReg(DynamoType.I64)
            val rShift = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rA, 0)
            loadParam(rB, 1)
            constI64(rShift, 2L)
            mulI64(rC, rA, rB)
            divI64(rC, rC, rB)
            negI64(rD, rC)
            negI64(rD, rD)
            shlI64(rD, rD, rShift)
            shrI64(rD, rD, rShift)
            xorI64(rC, rD, rB)
            orI64(rC, rC, rB)
            andI64(rC, rC, rA)
            ret(rC)
        }.build()

        val fpFn = DynamoIrBuilder(
            id = "fp_ops",
            params = listOf(
                DynamoParamDecl("x", DynamoType.F64),
                DynamoParamDecl("y", DynamoType.F64),
                DynamoParamDecl("k", DynamoType.I64)
            ),
            returnType = DynamoType.F64
        ).apply {
            val rX = allocReg(DynamoType.F64)
            val rY = allocReg(DynamoType.F64)
            val rK = allocReg(DynamoType.I64)
            val rKf = allocReg(DynamoType.F64)
            val rTmp = allocReg(DynamoType.F64)
            val rRem = allocReg(DynamoType.F64)
            val rCmp = allocReg(DynamoType.Bool)
            val entry = createBlock("entry")
            val thenBlk = createBlock("thenBlk")
            val elseBlk = createBlock("elseBlk")

            switchToBlock(entry)
            loadParam(rX, 0)
            loadParam(rY, 1)
            loadParam(rK, 2)
            convI64ToF64(rKf, rK)
            addF64(rTmp, rX, rY)
            mulF64(rTmp, rTmp, rKf)
            divF64(rTmp, rTmp, rY)
            negF64(rTmp, rTmp)
            negF64(rTmp, rTmp)
            remF64(rRem, rTmp, rKf)
            cmpF64(rCmp, rRem, rY, DynamoCmpPredicate.LT)
            branchIfTrue(rCmp, thenBlk, elseBlk)

            switchToBlock(thenBlk)
            addF64(rTmp, rTmp, rRem)
            ret(rTmp)

            switchToBlock(elseBlk)
            subF64(rTmp, rTmp, rRem)
            ret(rTmp)
        }.build()

        val nanCmpFn = DynamoIrBuilder(
            id = "nan_lt",
            params = listOf(DynamoParamDecl("a", DynamoType.F64), DynamoParamDecl("b", DynamoType.F64)),
            returnType = DynamoType.Bool
        ).apply {
            val rA = allocReg(DynamoType.F64)
            val rB = allocReg(DynamoType.F64)
            val rOut = allocReg(DynamoType.Bool)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rA, 0)
            loadParam(rB, 1)
            cmpF64(rOut, rA, rB, DynamoCmpPredicate.LT)
            ret(rOut)
        }.build()

        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            val hooks = NativeTestRuntimeHooks()
            val mod = engine.compileModule(DynamoModule("ArithMod", functions = listOf(intFn, fpFn, nanCmpFn)), hooks)

            val intRes = mod.invokeFunction("int_ops", arrayOf(1234567890123L, 7L))
            expect(intRes).toBe(((1234567890123L xor 7L) or 7L) and 1234567890123L)

            // x=5.5, y=2.5, k=4 -> tmp = ((5.5+2.5)*4)/2.5 = 12.8; rem = 12.8 % 4.0 = 0.8 < 2.5 -> 12.8 + 0.8 = 13.6
            val fpRes = mod.invokeFunction("fp_ops", arrayOf(5.5, 2.5, 4L)) as Double
            expect(fpRes).toBeCloseTo(13.6, 8)

            expect(mod.invokeFunction("nan_lt", arrayOf(Double.NaN, 1.0))).toBe(false)
            expect(mod.invokeFunction("nan_lt", arrayOf(1.0, 2.0))).toBe(true)
            expect(engine.stats.nativeInvocations >= 4L).toBe(true)
            expect(engine.stats.interpreterInvocations).toBe(0L)
        }
    }

    it("executesSwitchTableWith64BitAndNegativeKeys") {
        val fn = DynamoIrBuilder(
            id = "switch_test",
            params = listOf(DynamoParamDecl("k", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val rK = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            val cNeg = createBlock("c_neg")
            val cBig = createBlock("c_big")
            val cOne = createBlock("c_one")
            val cDef = createBlock("c_def")

            switchToBlock(entry)
            loadParam(rK, 0)
            switchTable(
                rK,
                longArrayOf(-5L, 1L, 0x0000_0005_0000_0001L),
                intArrayOf(cNeg, cOne, cBig),
                cDef
            )

            switchToBlock(cNeg)
            constI64(rOut, 100L)
            ret(rOut)

            switchToBlock(cOne)
            constI64(rOut, 200L)
            ret(rOut)

            switchToBlock(cBig)
            constI64(rOut, 300L)
            ret(rOut)

            switchToBlock(cDef)
            constI64(rOut, 999L)
            ret(rOut)
        }.build()

        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            val compiled = engine.compileFunction(fn, NativeTestRuntimeHooks())
            expect(compiled.invoke(arrayOf(-5L))).toBe(100L)
            expect(compiled.invoke(arrayOf(1L))).toBe(200L)
            expect(compiled.invoke(arrayOf(0x0000_0005_0000_0001L))).toBe(300L)
            expect(compiled.invoke(arrayOf(42L))).toBe(999L)
            expect(engine.stats.nativeInvocations).toBe(4L)
            expect(engine.stats.interpreterInvocations).toBe(0L)
        }
    }

    it("exercises4WayPolymorphicIcHitsAndMissesInNativeJit") {
        val fn = DynamoIrBuilder(
            id = "read_and_write_ic",
            params = listOf(DynamoParamDecl("obj", DynamoType.Dynamic), DynamoParamDecl("nextVal", DynamoType.I64)),
            returnType = DynamoType.Dynamic
        ).apply {
            val rObj = allocReg(DynamoType.Dynamic)
            val rNext = allocReg(DynamoType.I64)
            val rOld = allocReg(DynamoType.Dynamic)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rObj, 0)
            loadParam(rNext, 1)
            getPropIc(rOld, rObj, "x")
            setPropIc(rObj, "x", rNext)
            ret(rOld)
        }.build()

        val s1 = NativeTestShapeObject(1, mutableMapOf("x" to 0), mutableListOf(10L))
        val s2 = NativeTestShapeObject(2, mutableMapOf("a" to 0, "x" to 1), mutableListOf(0L, 20L))
        val s3 = NativeTestShapeObject(3, mutableMapOf("a" to 0, "b" to 1, "x" to 2), mutableListOf(0L, 0L, 30L))
        val s4 = NativeTestShapeObject(4, mutableMapOf("a" to 0, "b" to 1, "c" to 2, "x" to 3), mutableListOf(0L, 0L, 0L, 40L))
        val s5 = NativeTestShapeObject(5, mutableMapOf("x" to 0), mutableListOf(50L))

        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            val compiled = engine.compileFunction(fn, NativeTestRuntimeHooks())
            val getIc = compiled.icSlots[0]
            val setIc = compiled.icSlots[1]

            // Shape 1 miss -> MONOMORPHIC, then hit
            expect(compiled.invoke(arrayOf(s1, 11L))).toBe(10L)
            expect(getIc.state).toBe(DynamoPolymorphicIC.State.MONOMORPHIC)
            expect(compiled.invoke(arrayOf(s1, 12L))).toBe(11L)
            expect(getIc.hitCount >= 1L).toBe(true)
            expect(setIc.hitCount >= 1L).toBe(true)

            // Shapes 2, 3, 4 -> POLYMORPHIC (4 entries)
            expect(compiled.invoke(arrayOf(s2, 21L))).toBe(20L)
            expect(compiled.invoke(arrayOf(s3, 31L))).toBe(30L)
            expect(compiled.invoke(arrayOf(s4, 41L))).toBe(40L)
            expect(getIc.state).toBe(DynamoPolymorphicIC.State.POLYMORPHIC)
            expect(getIc.entryCount).toBe(4)

            // Hit on cached shape 3
            expect(compiled.invoke(arrayOf(s3, 32L))).toBe(31L)
            expect(s3.readDynamoSlot(2)).toBe(32L)

            // 5th distinct shape -> MEGAMORPHIC
            expect(compiled.invoke(arrayOf(s5, 51L))).toBe(50L)
            expect(getIc.state).toBe(DynamoPolymorphicIC.State.MEGAMORPHIC)
            expect(setIc.state).toBe(DynamoPolymorphicIC.State.MEGAMORPHIC)

            expect(engine.stats.icHits > 0L).toBe(true)
            expect(engine.stats.icMisses > 0L).toBe(true)
            expect(engine.stats.nativeInvocations > 0L).toBe(true)
            expect(engine.stats.interpreterInvocations).toBe(0L)
        }
    }

    it("executesClosuresAndByRefMutableCellsInNativeJit") {
        val counterInc = DynamoIrBuilder(
            id = "counter_inc",
            params = listOf(DynamoParamDecl("delta", DynamoType.I64)),
            returnType = DynamoType.I64,
            captureNames = listOf("countCell"),
            captureIsByRef = booleanArrayOf(true)
        ).apply {
            val rDelta = allocReg(DynamoType.I64)
            val rCur = allocReg(DynamoType.Dynamic)
            val rCurI = allocReg(DynamoType.I64)
            val rNext = allocReg(DynamoType.I64)
            val entry = createBlock("entry")

            switchToBlock(entry)
            loadParam(rDelta, 0)
            loadEnv(rCur, "countCell")
            unbox(rCurI, rCur, DynamoType.I64)
            addI64(rNext, rCurI, rDelta)
            storeEnv("countCell", rNext)
            ret(rNext)
        }.build()

        val makeCounter = DynamoIrBuilder(
            id = "make_counter",
            params = listOf(DynamoParamDecl("start", DynamoType.I64)),
            returnType = DynamoType.Dynamic
        ).apply {
            val rStart = allocReg(DynamoType.I64)
            val rCell = allocReg(DynamoType.Dynamic)
            val rClosure = allocReg(DynamoType.Dynamic)
            val rIncRes = allocReg(DynamoType.Dynamic)
            val rOne = allocReg(DynamoType.I64)
            val rFour = allocReg(DynamoType.I64)
            val rSum = allocReg(DynamoType.Dynamic)
            val entry = createBlock("entry")

            switchToBlock(entry)
            loadParam(rStart, 0)
            allocCell(rCell, rStart)
            makeClosure(rClosure, "counter_inc", intArrayOf(rCell))
            constI64(rOne, 1L)
            constI64(rFour, 4L)
            callDynamic(rIncRes, rClosure, intArrayOf(rOne))
            callDynamic(rSum, rClosure, intArrayOf(rFour))
            ret(rSum)
            addNestedFunction(counterInc)
        }.build()

        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            val compiled = engine.compileFunction(makeCounter, NativeTestRuntimeHooks())
            val res = compiled.invoke(arrayOf(10L))
            // 10 + 1 = 11, then 11 + 4 = 15
            expect(res).toBe(15L)
            expect(engine.stats.nativeInvocations).toBe(3L) // make_counter + 2 closure calls
            expect(engine.stats.interpreterInvocations).toBe(0L)
        }
    }

    it("unwindsTryRegionsOnGuestThrowHostExceptionAndDivZeroInNativeJit") {
        // 1. Explicit guest throw caught by catchTypeFqn, preserving live register across try/catch
        val tryCatchFn = DynamoIrBuilder(
            id = "try_catch_guest",
            params = listOf(DynamoParamDecl("mode", DynamoType.I64)),
            returnType = DynamoType.Dynamic
        ).apply {
            val rMode = allocReg(DynamoType.I64)
            val rLive = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rZero = allocReg(DynamoType.I64)
            val rTwo = allocReg(DynamoType.I64)
            val rCond1 = allocReg(DynamoType.Bool)
            val rCond2 = allocReg(DynamoType.Bool)
            val rErr = allocReg(DynamoType.Dynamic)
            val rErrMsg = allocReg(DynamoType.Str)
            val rCaught = allocReg(DynamoType.Dynamic)
            val rLiveBox = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.Dynamic)

            val entry = createBlock("entry")
            val tryThrowGuest = createBlock("try_throw_guest")
            val checkHost = createBlock("check_host")
            val tryHostBoom = createBlock("try_host_boom")
            val tryDivZero = createBlock("try_div_zero")
            val catchGuest = createBlock("catch_guest")
            val catchAny = createBlock("catch_any")

            switchToBlock(entry)
            loadParam(rMode, 0)
            constI64(rLive, 40L)
            addI64(rLive, rLive, rMode)
            constI64(rOne, 1L)
            constI64(rZero, 0L)
            constI64(rTwo, 2L)
            cmpI64(rCond1, rMode, rOne, DynamoCmpPredicate.EQ)
            branchIfTrue(rCond1, tryThrowGuest, checkHost)

            switchToBlock(tryThrowGuest)
            constStr(rErrMsg, "boom")
            newInstance(rErr, "CustomError", intArrayOf(rErrMsg))
            throwEx(rErr)

            switchToBlock(checkHost)
            cmpI64(rCond2, rMode, rTwo, DynamoCmpPredicate.EQ)
            branchIfTrue(rCond2, tryHostBoom, tryDivZero)

            switchToBlock(tryHostBoom)
            callDirect(rOut, "host_boom", intArrayOf(rMode))
            ret(rOut)

            switchToBlock(tryDivZero)
            divI64(rLive, rLive, rZero)
            ret(rLive)

            switchToBlock(catchGuest)
            catchException(rCaught)
            constStr(rErrMsg, "guest:")
            dynBinary(DynamoOpcode.DYN_ADD, rLiveBox, rLive, rOne)
            dynBinary(DynamoOpcode.DYN_CONCAT, rOut, rErrMsg, rLiveBox)
            ret(rOut)

            switchToBlock(catchAny)
            catchException(rCaught)
            constStr(rErrMsg, "any:")
            dynBinary(DynamoOpcode.DYN_CONCAT, rOut, rErrMsg, rLive)
            ret(rOut)

            addTryRegion(
                tryStartBlock = tryThrowGuest,
                tryEndBlock = tryDivZero,
                catchBlock = catchGuest,
                catchTypeFqn = "CustomError"
            )
            addTryRegion(
                tryStartBlock = tryThrowGuest,
                tryEndBlock = tryDivZero,
                catchBlock = catchAny,
                catchTypeFqn = null
            )
        }.build()

        // 2. Uncaught throw propagates out of native execution to Kotlin caller
        val uncaughtFn = DynamoIrBuilder(
            id = "uncaught_throw",
            returnType = DynamoType.Void
        ).apply {
            val rMsg = allocReg(DynamoType.Str)
            val rErr = allocReg(DynamoType.Dynamic)
            val entry = createBlock("entry")
            switchToBlock(entry)
            constStr(rMsg, "fatal")
            newInstance(rErr, "FatalError", intArrayOf(rMsg))
            throwEx(rErr)
        }.build()

        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            val hooks = NativeTestRuntimeHooks()
            val mod = engine.compileModule(DynamoModule("TryMod", functions = listOf(tryCatchFn, uncaughtFn)), hooks)

            expect(mod.invokeFunction("try_catch_guest", arrayOf(1L))).toBe("guest:42")
            expect(mod.invokeFunction("try_catch_guest", arrayOf(2L))).toBe("any:42")
            expect(mod.invokeFunction("try_catch_guest", arrayOf(3L))).toBe("any:43")

            var ex: DynamoException? = null
            try {
                mod.invokeFunction("uncaught_throw")
            } catch (e: DynamoException) {
                ex = e
            }
            expect(ex).toBeNotNull()
            val payload = ex!!.payload as NativeTestGuestError
            expect(payload.typeName).toBe("FatalError")
            expect(payload.messageText).toBe("fatal")

            expect(engine.stats.exceptionsThrown >= 4L).toBe(true)
            expect(engine.stats.nativeInvocations).toBe(4L)
            expect(engine.stats.interpreterInvocations).toBe(0L)
        }
    }

    it("promotesFromTier0ToTier1WhenThresholdCrossedAndFailsFastWithoutFallback") {
        val addFn = DynamoIrBuilder(
            id = "add_two",
            params = listOf(DynamoParamDecl("a", DynamoType.I64), DynamoParamDecl("b", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val rA = allocReg(DynamoType.I64)
            val rB = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rA, 0)
            loadParam(rB, 1)
            addI64(rOut, rA, rB)
            ret(rOut)
        }.build()

        val tieredPolicy = DynamoTieringPolicy(
            invocationThreshold = 3,
            loopBackEdgeThreshold = 512,
            allowInterpreterFallback = false
        )
        NativeJitEngine(policy = tieredPolicy).use { engine ->
            val compiled = engine.compileFunction(addFn, NativeTestRuntimeHooks())
            expect(compiled.tier).toBe(DynamoExecutionTier.INTERPRETER)

            expect(compiled.invoke(arrayOf(4L, 6L))).toBe(10L)
            expect(compiled.invoke(arrayOf(5L, 6L))).toBe(11L)
            expect(engine.stats.interpreterInvocations).toBe(2L)
            expect(engine.stats.nativeInvocations).toBe(0L)

            // 3rd call crosses threshold -> promotes to Tier 1 Native JIT
            expect(compiled.invoke(arrayOf(6L, 6L))).toBe(12L)
            expect(compiled.tier).toBe(DynamoExecutionTier.NATIVE_JIT)
            expect(engine.stats.tierPromotions).toBe(1L)

            // 4th call runs directly on Tier 1 Native JIT
            expect(compiled.invoke(arrayOf(7L, 8L))).toBe(15L)
            expect(engine.stats.nativeInvocations).toBe(1L)
        }

        // Generator with allowInterpreterFallback = false MUST throw DynamoException, never interpret
        val genFn = DynamoIrBuilder(
            id = "bad_gen",
            isGenerator = true,
            returnType = DynamoType.Dynamic
        ).apply {
            val rV = allocReg(DynamoType.I64)
            val rD = allocReg(DynamoType.Dynamic)
            val entry = createBlock("entry")
            switchToBlock(entry)
            constI64(rV, 1L)
            yieldValue(rD, rV)
            retVoid()
        }.build()

        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            expect {
                engine.compileFunction(genFn, NativeTestRuntimeHooks())
            }.toThrow(DynamoException::class)
            expect(engine.stats.interpreterInvocations).toBe(0L)
            expect(engine.stats.nativeInvocations > 0L).toBe(false)
        }
    }
}

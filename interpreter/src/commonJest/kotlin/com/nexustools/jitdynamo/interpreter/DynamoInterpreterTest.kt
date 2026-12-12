package com.nexustools.jitdynamo.interpreter

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoException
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

private class TestShapeInstance(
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

private class TestCell(var value: Any?)

private class TestClosure(
    val fn: DynamoFunctionDecl,
    val captures: Array<Any?>,
    val executor: (Array<Any?>) -> Any?
)

private class TestGuestError(val typeName: String, val messageText: String)

private class TestRuntimeHooks : DynamoRuntimeHooks {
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
        is TestClosure -> "function"
        else -> "object"
    }

    override fun instanceOf(value: Any?, target: Any?, typeName: String?): Boolean =
        value is TestGuestError && value.typeName == typeName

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

    override fun deleteProperty(target: Any?, name: String): Boolean {
        if (target is MutableMap<*, *>) {
            return target.remove(name) != null
        }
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

    override fun callDirect(functionName: String, args: Array<Any?>): Any? =
        throw UnsupportedOperationException("No host function '$functionName'")

    override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? {
        val member = getProperty(receiver, methodName)
        return if (member != null) callDynamic(member, receiver, args) else null
    }

    override fun callDynamic(callee: Any?, receiver: Any?, args: Array<Any?>): Any? = when (callee) {
        is TestClosure -> callee.executor(args)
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
        TestGuestError(className, args.firstOrNull()?.toString() ?: className)

    override fun createClosure(
        function: DynamoFunctionDecl,
        captures: Array<Any?>,
        executor: (Array<Any?>) -> Any?
    ): Any = TestClosure(function, captures, executor)

    override fun allocCell(initialValue: Any?): Any = TestCell(initialValue)

    override fun loadCell(cell: Any?): Any? = (cell as TestCell).value

    override fun storeCell(cell: Any?, value: Any?) {
        (cell as TestCell).value = value
    }

    override fun loadEnv(name: String): Any? = env[name]

    override fun storeEnv(name: String, value: Any?) {
        env[name] = value
    }

    override fun defineEnv(name: String, value: Any?) {
        env[name] = value
    }

    override fun wrapException(throwable: Throwable): Any? =
        if (throwable is DynamoException) throwable.payload else TestGuestError("HostError", throwable.message ?: "error")

    override fun toThrowable(value: Any?): Throwable =
        value as? Throwable ?: DynamoException(value)

    override fun matchesExceptionType(exceptionValue: Any?, catchTypeFqn: String?): Boolean {
        if (catchTypeFqn == null) return true
        return exceptionValue is TestGuestError && exceptionValue.typeName == catchTypeFqn
    }

    override fun awaitValue(value: Any?): Any? = value
}

@JestSuite
val dynamoInterpreterTestSuite = jestSuite("DynamoInterpreterTest") {
    val verifier = DynamoIrVerifier()

    it("executesLoopBranchesAndTracksBackEdgePromotion") {
        val builder = DynamoIrBuilder(
            "sum_1_to_n",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.I64
        )
        val rN = builder.allocReg(DynamoType.I64)
        val rI = builder.allocReg(DynamoType.I64)
        val rSum = builder.allocReg(DynamoType.I64)
        val rOne = builder.allocReg(DynamoType.I64)
        val rCond = builder.allocReg(DynamoType.Bool)

        val entry = builder.createBlock("entry")
        val header = builder.createBlock("header")
        val body = builder.createBlock("body")
        val exit = builder.createBlock("exit")

        builder.switchToBlock(entry)
        builder.loadParam(rN, 0)
        builder.constI64(rI, 1L)
        builder.constI64(rSum, 0L)
        builder.constI64(rOne, 1L)
        builder.jump(header)

        builder.switchToBlock(header)
        builder.cmpI64(rCond, rI, rN, DynamoCmpPredicate.LE)
        builder.branchIfFalse(rCond, exit, body)

        builder.switchToBlock(body)
        builder.addI64(rSum, rSum, rI)
        builder.addI64(rI, rI, rOne)
        builder.jump(header)

        builder.switchToBlock(exit)
        builder.ret(rSum)

        val fn = builder.build()
        verifier.verify(fn)

        val promoted = ArrayList<String>()
        val interpreter = DynamoInterpreter(
            hooks = TestRuntimeHooks(),
            tieringPolicy = DynamoTieringPolicy(invocationThreshold = 100, loopBackEdgeThreshold = 50),
            onTierPromotionRequested = { promoted.add(it.id) }
        )
        val compiled = interpreter.compileFunction(fn)
        val result = compiled.invoke(arrayOf(100L))
        expect(result).toBe(5050L)
        expect(compiled.backEdgeCount).toBe(100L)
        expect(interpreter.stats.loopBackEdges).toBe(100L)
        expect(promoted).toEqual(listOf("sum_1_to_n"))
    }

    it("executesSwitchTableAndRecursiveCallWithInvocationThreshold") {
        val swBuilder = DynamoIrBuilder(
            "switch_fn",
            params = listOf(DynamoParamDecl("k", DynamoType.I64)),
            returnType = DynamoType.I64
        )
        val rK = swBuilder.allocReg(DynamoType.I64)
        val rOut = swBuilder.allocReg(DynamoType.I64)
        val b0 = swBuilder.createBlock("entry")
        val b10 = swBuilder.createBlock("case10")
        val b20 = swBuilder.createBlock("case20")
        val bDef = swBuilder.createBlock("default")

        swBuilder.switchToBlock(b0)
        swBuilder.loadParam(rK, 0)
        swBuilder.switchTable(rK, longArrayOf(10L, 20L), intArrayOf(b10, b20), bDef)

        swBuilder.switchToBlock(b10)
        swBuilder.constI64(rOut, 100L)
        swBuilder.ret(rOut)

        swBuilder.switchToBlock(b20)
        swBuilder.constI64(rOut, 200L)
        swBuilder.ret(rOut)

        swBuilder.switchToBlock(bDef)
        swBuilder.constI64(rOut, -1L)
        swBuilder.ret(rOut)

        val swFn = swBuilder.build()
        verifier.verify(swFn)

        val fibBuilder = DynamoIrBuilder(
            "fib",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.I64
        )
        val fN = fibBuilder.allocReg(DynamoType.I64)
        val fTwo = fibBuilder.allocReg(DynamoType.I64)
        val fOne = fibBuilder.allocReg(DynamoType.I64)
        val fCond = fibBuilder.allocReg(DynamoType.Bool)
        val fN1 = fibBuilder.allocReg(DynamoType.I64)
        val fN2 = fibBuilder.allocReg(DynamoType.I64)
        val fR1 = fibBuilder.allocReg(DynamoType.I64)
        val fR2 = fibBuilder.allocReg(DynamoType.I64)
        val fSum = fibBuilder.allocReg(DynamoType.I64)

        val fEntry = fibBuilder.createBlock("entry")
        val fBase = fibBuilder.createBlock("base")
        val fRec = fibBuilder.createBlock("rec")

        fibBuilder.switchToBlock(fEntry)
        fibBuilder.loadParam(fN, 0)
        fibBuilder.constI64(fTwo, 2L)
        fibBuilder.cmpI64(fCond, fN, fTwo, DynamoCmpPredicate.LT)
        fibBuilder.branchIfTrue(fCond, fBase, fRec)

        fibBuilder.switchToBlock(fBase)
        fibBuilder.ret(fN)

        fibBuilder.switchToBlock(fRec)
        fibBuilder.constI64(fOne, 1L)
        fibBuilder.subI64(fN1, fN, fOne)
        fibBuilder.subI64(fN2, fN, fTwo)
        fibBuilder.callDirect(fR1, "fib", intArrayOf(fN1))
        fibBuilder.callDirect(fR2, "fib", intArrayOf(fN2))
        fibBuilder.addI64(fSum, fR1, fR2)
        fibBuilder.ret(fSum)

        val fibFn = fibBuilder.build()
        verifier.verify(fibFn)

        val module = DynamoModule(name = "test_mod", functions = listOf(swFn, fibFn))
        val promotions = ArrayList<String>()
        val interpreter = DynamoInterpreter(
            hooks = TestRuntimeHooks(),
            tieringPolicy = DynamoTieringPolicy(invocationThreshold = 10, loopBackEdgeThreshold = 512),
            onTierPromotionRequested = { promotions.add(it.id) }
        )
        val compiledMod = interpreter.compileModule(module)

        expect(compiledMod.invokeFunction("switch_fn", arrayOf(10L))).toBe(100L)
        expect(compiledMod.invokeFunction("switch_fn", arrayOf(20L))).toBe(200L)
        expect(compiledMod.invokeFunction("switch_fn", arrayOf(99L))).toBe(-1L)

        expect(compiledMod.invokeFunction("fib", arrayOf(10L))).toBe(55L)
        expect(compiledMod.getFunction("fib")!!.invocationCount > 10L).toBe(true)
        expect("fib" in promotions).toBe(true)
    }

    it("executesFloatingPointAnd64BitBitwiseArithmetic") {
        val builder = DynamoIrBuilder("arith64_fp", returnType = DynamoType.Dynamic)
        val rNeg = builder.allocReg(DynamoType.I64)
        val rShift = builder.allocReg(DynamoType.I64)
        val rUshr = builder.allocReg(DynamoType.I64)
        val rF1 = builder.allocReg(DynamoType.F64)
        val rF2 = builder.allocReg(DynamoType.F64)
        val rFRes = builder.allocReg(DynamoType.F64)
        val rCmp = builder.allocReg(DynamoType.Bool)
        val rConv = builder.allocReg(DynamoType.I64)
        val rFinal = builder.allocReg(DynamoType.I64)

        builder.constI64(rNeg, -16L)
        builder.constI64(rShift, 2L)
        builder.ushrI64(rUshr, rNeg, rShift) // (-16L ushr 2) == 4611686018427387900L
        builder.constF64(rF1, 10.5)
        builder.constF64(rF2, 2.0)
        builder.divF64(rFRes, rF1, rF2) // 5.25
        builder.mulF64(rFRes, rFRes, rF2) // 10.5
        builder.negF64(rFRes, rFRes) // -10.5
        builder.cmpF64(rCmp, rFRes, rF1, DynamoCmpPredicate.LT) // true
        builder.convF64ToI64(rConv, rFRes) // -10L
        builder.addI64(rFinal, rUshr, rConv)
        builder.ret(rFinal)

        val fn = builder.build()
        verifier.verify(fn)

        val interpreter = DynamoInterpreter(TestRuntimeHooks())
        val expected = (-16L ushr 2) + (-10L)
        expect(interpreter.execute(fn)).toBe(expected)
    }

    it("handlesTryCatchRegionsNestedExceptionsAndUncaughtThrows") {
        val builder = DynamoIrBuilder(
            "try_catch_fn",
            params = listOf(DynamoParamDecl("mode", DynamoType.I64)),
            returnType = DynamoType.I64
        )
        val rMode = builder.allocReg(DynamoType.I64)
        val rZero = builder.allocReg(DynamoType.I64)
        val rTen = builder.allocReg(DynamoType.I64)
        val rCond = builder.allocReg(DynamoType.Bool)
        val rErr = builder.allocReg(DynamoType.Dynamic)
        val rOut = builder.allocReg(DynamoType.I64)

        val entry = builder.createBlock("entry")
        val tryThrowCustom = builder.createBlock("try_throw_custom")
        val tryDivZero = builder.createBlock("try_div_zero")
        val catchCustom = builder.createBlock("catch_custom")
        val catchAll = builder.createBlock("catch_all")

        builder.switchToBlock(entry)
        builder.loadParam(rMode, 0)
        builder.constI64(rZero, 0L)
        builder.constI64(rTen, 10L)
        builder.cmpI64(rCond, rMode, rZero, DynamoCmpPredicate.EQ)
        builder.branchIfTrue(rCond, tryThrowCustom, tryDivZero)

        builder.switchToBlock(tryThrowCustom)
        builder.newInstance(rErr, "CustomError")
        builder.throwEx(rErr)

        builder.switchToBlock(tryDivZero)
        builder.divI64(rOut, rTen, rZero) // throws ArithmeticException
        builder.ret(rOut)

        builder.switchToBlock(catchCustom)
        builder.catchException(rErr)
        builder.constI64(rOut, 111L)
        builder.ret(rOut)

        builder.switchToBlock(catchAll)
        builder.catchException(rErr)
        builder.constI64(rOut, 222L)
        builder.ret(rOut)

        builder.addTryRegion(tryThrowCustom, tryDivZero, catchCustom, catchReg = rErr, catchTypeFqn = "CustomError")
        builder.addTryRegion(tryThrowCustom, tryDivZero, catchAll, catchReg = rErr, catchTypeFqn = null)

        val fn = builder.build()
        verifier.verify(fn)

        val interpreter = DynamoInterpreter(TestRuntimeHooks())
        expect(interpreter.execute(fn, arrayOf(0L))).toBe(111L)
        expect(interpreter.execute(fn, arrayOf(1L))).toBe(222L)
        expect(interpreter.stats.exceptionsThrown).toBe(2L)

        // Uncaught exception propagates
        val uncaught = DynamoIrBuilder("uncaught", returnType = DynamoType.Void).apply {
            val rMsg = allocReg(DynamoType.Str)
            constStr(rMsg, "boom")
            throwEx(rMsg)
        }.build()
        verifier.verify(uncaught)
        expect {
            interpreter.execute(uncaught)
        }.toThrow(DynamoException::class)
    }

    it("executesClosuresWithByRefMutableCells") {
        // Outer function creates a mutable cell initialized to 10, returns closure that increments cell by arg and returns new value.
        val closureBuilder = DynamoIrBuilder(
            "inc_closure",
            params = listOf(DynamoParamDecl("delta", DynamoType.I64)),
            returnType = DynamoType.I64,
            captureNames = listOf("count"),
            captureIsByRef = booleanArrayOf(true)
        )
        val cDelta = closureBuilder.allocReg(DynamoType.I64)
        val cCur = closureBuilder.allocReg(DynamoType.I64)
        val cNext = closureBuilder.allocReg(DynamoType.I64)
        closureBuilder.loadParam(cDelta, 0)
        closureBuilder.loadEnv(cCur, "count")
        closureBuilder.addI64(cNext, cCur, cDelta)
        closureBuilder.storeEnv("count", cNext)
        closureBuilder.ret(cNext)
        val closureDecl = closureBuilder.build()

        val outerBuilder = DynamoIrBuilder("make_counter", returnType = DynamoType.Dynamic)
        val rInit = outerBuilder.allocReg(DynamoType.I64)
        val rCell = outerBuilder.allocReg(DynamoType.ByRef(DynamoType.I64))
        val rClosure = outerBuilder.allocReg(DynamoType.Dynamic)
        val rFive = outerBuilder.allocReg(DynamoType.I64)
        val rRes1 = outerBuilder.allocReg(DynamoType.I64)
        val rRes2 = outerBuilder.allocReg(DynamoType.I64)
        val rTotal = outerBuilder.allocReg(DynamoType.I64)

        outerBuilder.constI64(rInit, 10L)
        outerBuilder.allocCell(rCell, rInit)
        outerBuilder.makeClosure(rClosure, "inc_closure", intArrayOf(rCell))
        outerBuilder.constI64(rFive, 5L)
        outerBuilder.callDynamic(rRes1, rClosure, intArrayOf(rFive)) // 15
        outerBuilder.callDynamic(rRes2, rClosure, intArrayOf(rFive)) // 20
        outerBuilder.addI64(rTotal, rRes1, rRes2) // 35
        outerBuilder.ret(rTotal)
        outerBuilder.addNestedFunction(closureDecl)

        val outerFn = outerBuilder.build()
        verifier.verify(outerFn)

        val interpreter = DynamoInterpreter(TestRuntimeHooks())
        expect(interpreter.execute(outerFn)).toBe(35L)
    }

    it("updatesPolymorphicIcSlotsAndSkipsResolveOnHits") {
        val builder = DynamoIrBuilder(
            "read_and_write_ic",
            params = listOf(DynamoParamDecl("obj", DynamoType.Dynamic)),
            returnType = DynamoType.I64
        )
        val rObj = builder.allocReg(DynamoType.Dynamic)
        val rVal = builder.allocReg(DynamoType.I64)
        val rTen = builder.allocReg(DynamoType.I64)
        val rSum = builder.allocReg(DynamoType.I64)
        val rRes = builder.allocReg(DynamoType.I64)

        val getSlot = builder.allocIcSlot("x")
        val setSlot = builder.allocIcSlot("x")
        val callSlot = builder.allocIcSlot("doubleIt")

        builder.loadParam(rObj, 0)
        builder.getPropIc(rVal, rObj, "x", getSlot)
        builder.constI64(rTen, 10L)
        builder.addI64(rSum, rVal, rTen)
        builder.setPropIc(rObj, "x", rSum, setSlot)
        builder.callMethodIc(rRes, rObj, "doubleIt", intArrayOf(rSum), callSlot)
        builder.ret(rRes)

        val fn = builder.build()
        verifier.verify(fn)

        val interpreter = DynamoInterpreter(TestRuntimeHooks())
        val compiled = interpreter.compileFunction(fn)

        val methodFn: (Array<Any?>) -> Any? = { args -> DynamoValueCodec.toLong(args[0]) * 2L }
        val shapeObj = TestShapeInstance(
            dynamoShapeId = 7,
            slotByName = mutableMapOf("x" to 0, "doubleIt" to 1),
            slotValues = mutableListOf(5L, methodFn)
        )

        // Call 1: 3 misses (1 per IC slot), resolves 3 times
        expect(compiled.invoke(arrayOf(shapeObj))).toBe(30L)
        expect(shapeObj.resolveCalls).toBe(3)
        expect(interpreter.stats.icMisses).toBe(3L)
        expect(interpreter.stats.icHits).toBe(0L)
        expect(compiled.icSlots[0].state).toBe(DynamoPolymorphicIC.State.MONOMORPHIC)

        // Call 2: 3 hits, zero additional resolveDynamoSlot calls!
        expect(compiled.invoke(arrayOf(shapeObj))).toBe(50L)
        expect(shapeObj.resolveCalls).toBe(3)
        expect(interpreter.stats.icHits).toBe(3L)
    }

    it("executesResumableGeneratorWithYieldAndSentValues") {
        val builder = DynamoIrBuilder(
            "gen_fn",
            returnType = DynamoType.Dynamic,
            isGenerator = true
        )
        val rOne = builder.allocReg(DynamoType.I64)
        val rSent = builder.allocReg(DynamoType.I64)
        val rTwo = builder.allocReg(DynamoType.I64)
        val rSum = builder.allocReg(DynamoType.I64)
        val rUnused = builder.allocReg(DynamoType.Dynamic)

        builder.constI64(rOne, 1L)
        builder.yieldValue(rSent, rOne)
        builder.constI64(rTwo, 2L)
        builder.addI64(rSum, rSent, rTwo)
        builder.yieldValue(rUnused, rSum)
        builder.ret(rSum)

        val fn = builder.build()
        verifier.verify(fn)

        val interpreter = DynamoInterpreter(TestRuntimeHooks())
        val gen = interpreter.execute(fn) as DynamoGenerator

        val step1 = gen.step()
        expect(step1.done).toBe(false)
        expect(step1.value).toBe(1L)

        val step2 = gen.step(sentValue = 40L)
        expect(step2.done).toBe(false)
        expect(step2.value).toBe(42L)

        val step3 = gen.step()
        expect(step3.done).toBe(true)
        expect(step3.value).toBe(42L)
        expect(gen.isDone).toBe(true)
    }
}

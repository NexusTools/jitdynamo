package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoMemoryFlags
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.ErfApproximation
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import kotlin.math.abs

private fun extractConstantPoolUtf8s(classBytes: ByteArray): Set<String> {
    val dis = DataInputStream(ByteArrayInputStream(classBytes))
    check(dis.readInt() == 0xCAFEBABE.toInt())
    dis.readUnsignedShort()
    dis.readUnsignedShort()
    val cpCount = dis.readUnsignedShort()
    val utf8s = HashSet<String>()
    var i = 1
    while (i < cpCount) {
        when (val tag = dis.readUnsignedByte()) {
            1 -> utf8s.add(dis.readUTF())
            3, 4 -> dis.readInt()
            5, 6 -> {
                dis.readLong()
                i++
            }
            7, 8, 16, 19, 20 -> dis.readUnsignedShort()
            9, 10, 11, 12, 17, 18 -> {
                dis.readUnsignedShort()
                dis.readUnsignedShort()
            }
            15 -> {
                dis.readUnsignedByte()
                dis.readUnsignedShort()
            }
            else -> error("Unknown constant pool tag $tag")
        }
        i++
    }
    return utf8s
}

@JestSuite
val jvmNumericKernelAndOpcodesSuite = jestSuite("JvmNumericKernelAndOpcodesTest") {
    val verifier = DynamoIrVerifier()

    fun engine(level: DynamoOptimizationLevel = DynamoOptimizationLevel.O3): JvmDynamoEngine =
        JvmDynamoEngine(
            policy = DynamoTieringPolicy(
                allowInterpreterFallback = false,
                forceTier = DynamoExecutionTier.JVM_BYTECODE
            ),
            optimizationLevel = level
        )

    it("executesI32BitcastAndSelectOpcodesWithInterpreterParityAtO0AndO3") {
        val fn = DynamoIrBuilder(
            id = "i32_bitcast_select",
            name = "i32BitcastSelect",
            params = listOf(DynamoParamDecl("a", DynamoType.I32), DynamoParamDecl("b", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            val rA = allocReg(DynamoType.I32)
            val rB = allocReg(DynamoType.I32)
            val rAdd = allocReg(DynamoType.I32)
            val rSub = allocReg(DynamoType.I32)
            val rMul = allocReg(DynamoType.I32)
            val rDiv = allocReg(DynamoType.I32)
            val rRem = allocReg(DynamoType.I32)
            val rNeg = allocReg(DynamoType.I32)
            val rAnd = allocReg(DynamoType.I32)
            val rOr = allocReg(DynamoType.I32)
            val rXor = allocReg(DynamoType.I32)
            val rShl = allocReg(DynamoType.I32)
            val rShr = allocReg(DynamoType.I32)
            val rUshr = allocReg(DynamoType.I32)
            val rShift1 = allocReg(DynamoType.I32)
            val rCond = allocReg(DynamoType.Bool)
            val rSelI32 = allocReg(DynamoType.I32)
            val rF64 = allocReg(DynamoType.F64)
            val rBits = allocReg(DynamoType.I64)
            val rBackF64 = allocReg(DynamoType.F64)
            val rSelF64 = allocReg(DynamoType.F64)
            val rSelI64 = allocReg(DynamoType.I64)
            val rZero64 = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I32)

            loadParam(rA, 0)
            loadParam(rB, 1)
            constI32(rShift1, 1)
            addI32(rAdd, rA, rB)
            subI32(rSub, rAdd, rB)
            mulI32(rMul, rSub, rB)
            divI32(rDiv, rMul, rB)
            remI32(rRem, rA, rB)
            negI32(rNeg, rRem)
            andI32(rAnd, rAdd, rB)
            orI32(rOr, rAnd, rNeg)
            xorI32(rXor, rOr, rDiv)
            shlI32(rShl, rXor, rShift1)
            shrI32(rShr, rShl, rShift1)
            ushrI32(rUshr, rShr, rShift1)
            cmpI32(rCond, rA, rB, DynamoCmpPredicate.GT)
            selectI32(rSelI32, rUshr, rDiv, rCond)

            convI32ToF64(rF64, rSelI32)
            f64ToBitsI64(rBits, rF64)
            constI64(rZero64, 0L)
            selectI64(rSelI64, rBits, rZero64, rCond)
            i64BitsToF64(rBackF64, rSelI64)
            selectF64(rSelF64, rBackF64, rF64, rCond)
            convF64ToI32(rOut, rSelF64)
            ret(rOut)
        }.build()

        val cmpFn = DynamoIrBuilder(
            id = "cmp_i32_all",
            name = "cmpI32All",
            params = listOf(DynamoParamDecl("a", DynamoType.I32), DynamoParamDecl("b", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            val rA = allocReg(DynamoType.I32)
            val rB = allocReg(DynamoType.I32)
            val rC = allocReg(DynamoType.Bool)
            val rOne = allocReg(DynamoType.I32)
            val rZero = allocReg(DynamoType.I32)
            val rAcc = allocReg(DynamoType.I32)
            val rBit = allocReg(DynamoType.I32)
            loadParam(rA, 0)
            loadParam(rB, 1)
            constI32(rOne, 1)
            constI32(rZero, 0)
            constI32(rAcc, 0)
            for ((idx, pred) in DynamoCmpPredicate.entries.withIndex()) {
                cmpI32(rC, rA, rB, pred)
                selectI32(rBit, rOne, rZero, rC)
                val rShift = allocReg(DynamoType.I32)
                constI32(rShift, idx)
                shlI32(rBit, rBit, rShift)
                orI32(rAcc, rAcc, rBit)
            }
            ret(rAcc)
        }.build()

        val module = DynamoModule("I32Mod", "com.example.i32", functions = listOf(fn, cmpFn))
        verifier.verifyModule(module)

        val interp = DynamoInterpreter(DynamoDefaultRuntimeHooks(), optimizationLevel = DynamoOptimizationLevel.O3)
        val interpMod = interp.compileModule(module)
        val jvmO0 = engine(DynamoOptimizationLevel.O0).compileModule(module, DynamoDefaultRuntimeHooks())
        val jvmO3 = engine(DynamoOptimizationLevel.O3).compileModule(module, DynamoDefaultRuntimeHooks())
        try {
            for (args in listOf(arrayOf<Any?>(17, 5), arrayOf<Any?>(3, 5), arrayOf<Any?>(-9, 4), arrayOf<Any?>(7, 7))) {
                val expected = interpMod.invokeFunction("i32BitcastSelect", args)
                expect(jvmO0.invokeFunction("i32BitcastSelect", args)).toBe(expected)
                expect(jvmO3.invokeFunction("i32BitcastSelect", args)).toBe(expected)

                val expectedCmp = interpMod.invokeFunction("cmpI32All", args)
                expect(jvmO0.invokeFunction("cmpI32All", args)).toBe(expectedCmp)
                expect(jvmO3.invokeFunction("cmpI32All", args)).toBe(expectedCmp)
            }
            expect(jvmO3.stats.jvmInvocations > 0L).toBe(true)
            expect(jvmO3.stats.interpreterInvocations).toBe(0L)
        } finally {
            interpMod.close()
            jvmO0.close()
            jvmO3.close()
        }
    }

    it("executesHardwareAndTranscendentalFpMathAndBitExactErf") {
        val mathFn = DynamoIrBuilder(
            id = "fp_math_suite",
            name = "fpMathSuite",
            params = listOf(DynamoParamDecl("x", DynamoType.F64), DynamoParamDecl("y", DynamoType.F64)),
            returnType = DynamoType.F64
        ).apply {
            val rX = allocReg(DynamoType.F64)
            val rY = allocReg(DynamoType.F64)
            val rT = allocReg(DynamoType.F64)
            val rAcc = allocReg(DynamoType.F64)

            loadParam(rX, 0)
            loadParam(rY, 1)
            sqrtF64(rAcc, rX)
            absF64(rT, rY)
            minF64(rAcc, rAcc, rT)
            maxF64(rAcc, rAcc, rX)
            floorF64(rT, rAcc)
            ceilF64(rAcc, rT)
            truncF64(rT, rAcc)
            copysignF64(rAcc, rT, rY)
            fmaF64(rT, rX, rY, rAcc)
            expF64(rAcc, rX)
            expm1F64(rT, rX)
            addF64(rAcc, rAcc, rT)
            logF64(rT, rX)
            addF64(rAcc, rAcc, rT)
            log1pF64(rT, rX)
            addF64(rAcc, rAcc, rT)
            powF64(rT, rX, rY)
            addF64(rAcc, rAcc, rT)
            sinF64(rT, rX)
            addF64(rAcc, rAcc, rT)
            cosF64(rT, rX)
            addF64(rAcc, rAcc, rT)
            tanhF64(rT, rX)
            addF64(rAcc, rAcc, rT)
            sinhF64(rT, rX)
            addF64(rAcc, rAcc, rT)
            coshF64(rT, rX)
            addF64(rAcc, rAcc, rT)
            atan2F64(rT, rY, rX)
            addF64(rAcc, rAcc, rT)
            erfF64(rT, rX)
            addF64(rAcc, rAcc, rT)
            hypotF64(rT, rX, rY)
            addF64(rAcc, rAcc, rT)
            ret(rAcc)
        }.build()

        val erfOnlyFn = DynamoIrBuilder(
            id = "erf_bits",
            name = "erfBits",
            params = listOf(DynamoParamDecl("x", DynamoType.F64)),
            returnType = DynamoType.I64
        ).apply {
            val rX = allocReg(DynamoType.F64)
            val rE = allocReg(DynamoType.F64)
            val rB = allocReg(DynamoType.I64)
            loadParam(rX, 0)
            erfF64(rE, rX)
            f64ToBitsI64(rB, rE)
            ret(rB)
        }.build()

        val truncFn = DynamoIrBuilder(
            id = "trunc_bits",
            name = "truncBits",
            params = listOf(DynamoParamDecl("x", DynamoType.F64)),
            returnType = DynamoType.I64
        ).apply {
            val rX = allocReg(DynamoType.F64)
            val rT = allocReg(DynamoType.F64)
            val rB = allocReg(DynamoType.I64)
            loadParam(rX, 0)
            truncF64(rT, rX)
            f64ToBitsI64(rB, rT)
            ret(rB)
        }.build()

        val module = DynamoModule("MathMod", "com.example.math", functions = listOf(mathFn, erfOnlyFn, truncFn))
        verifier.verifyModule(module)

        val interp = DynamoInterpreter(DynamoDefaultRuntimeHooks(), optimizationLevel = DynamoOptimizationLevel.O0)
        val interpMod = interp.compileModule(module)
        val jvmO0 = engine(DynamoOptimizationLevel.O0).compileModule(module, DynamoDefaultRuntimeHooks())
        val jvmO3 = engine(DynamoOptimizationLevel.O3).compileModule(module, DynamoDefaultRuntimeHooks())
        try {
            val iRes = interpMod.invokeFunction("fpMathSuite", arrayOf(1.25, -0.5)) as Double
            val jResO0 = jvmO0.invokeFunction("fpMathSuite", arrayOf(1.25, -0.5)) as Double
            val jResO3 = jvmO3.invokeFunction("fpMathSuite", arrayOf(1.25, -0.5)) as Double
            expect(abs(iRes - jResO0) < 1e-12).toBe(true)
            expect(abs(iRes - jResO3) < 1e-12).toBe(true)

            for (sample in doubleArrayOf(0.0, -0.0, 1e-18, 0.5, 1.0, 2.5, 4.5, 8.0, -1.75, Double.NaN, Double.POSITIVE_INFINITY)) {
                val expectedBits = ErfApproximation.erf(sample).toRawBits()
                expect(jvmO3.invokeFunction("erfBits", arrayOf(sample))).toBe(expectedBits)
            }
            expect(jvmO3.invokeFunction("truncBits", arrayOf(-1.9))).toBe((-1.0).toRawBits())
            expect(jvmO3.invokeFunction("truncBits", arrayOf(-0.5))).toBe((-0.0).toRawBits())
            expect(jvmO3.invokeFunction("truncBits", arrayOf(2.9))).toBe((2.0).toRawBits())
            expect(jvmO3.stats.jvmInvocations > 0L).toBe(true)
            expect(jvmO3.stats.interpreterInvocations).toBe(0L)
        } finally {
            interpMod.close()
            jvmO0.close()
            jvmO3.close()
        }
    }

    it("preservesPrimitiveArrayDescriptorsAndExecutesUnboxedArrayAndVarHandleByteMemory") {
        val typedArrFn = DynamoIrBuilder(
            id = "typed_arrays",
            name = "typedArrays",
            params = listOf(
                DynamoParamDecl("dArr", DynamoType.ArrayOf(DynamoType.F64)),
                DynamoParamDecl("iArr", DynamoType.ArrayOf(DynamoType.I32)),
                DynamoParamDecl("lArr", DynamoType.ArrayOf(DynamoType.I64)),
                DynamoParamDecl("bArr", DynamoType.ArrayOf(DynamoType.U8))
            ),
            returnType = DynamoType.F64
        ).apply {
            val rD = allocReg(DynamoType.ArrayOf(DynamoType.F64))
            val rI = allocReg(DynamoType.ArrayOf(DynamoType.I32))
            val rL = allocReg(DynamoType.ArrayOf(DynamoType.I64))
            val rB = allocReg(DynamoType.ArrayOf(DynamoType.U8))
            val rIdx0 = allocReg(DynamoType.I32)
            val rIdx1 = allocReg(DynamoType.I32)
            val rOff8 = allocReg(DynamoType.I32)
            val rNewI = allocReg(DynamoType.ArrayOf(DynamoType.I32))
            val rDv = allocReg(DynamoType.F64)
            val rIv = allocReg(DynamoType.I32)
            val rLv = allocReg(DynamoType.I64)
            val rBv = allocReg(DynamoType.U8)
            val rLenD = allocReg(DynamoType.I64)
            val rTmpF = allocReg(DynamoType.F64)
            val rAcc = allocReg(DynamoType.F64)

            loadParam(rD, 0)
            loadParam(rI, 1)
            loadParam(rL, 2)
            loadParam(rB, 3)
            constI32(rIdx0, 0)
            constI32(rIdx1, 1)
            constI32(rOff8, 8)

            newArray(rNewI, intArrayOf(rIdx1, rIdx0))
            setIndex(rNewI, rIdx1, rIdx1)
            getIndex(rIv, rNewI, rIdx1)

            getIndex(rDv, rD, rIdx0)
            setIndex(rD, rIdx1, rDv)

            getIndex(rIv, rI, rIdx0)
            setIndex(rI, rIdx1, rIv)

            getIndex(rLv, rL, rIdx0)
            setIndex(rL, rIdx1, rLv)

            getIndex(rBv, rB, rIdx0)
            setIndex(rB, rIdx1, rBv)

            // Also test VarHandle LE byte-array view reads/writes & MEM_LEN
            memStoreF64(rIdx0, rDv, baseReg = rB)
            memLoadF64(rTmpF, rIdx0, baseReg = rB)
            memStoreI32(rOff8, rIv, baseReg = rB)
            memLoadI32(rIv, rOff8, baseReg = rB)
            memLen(rLenD, baseReg = rD, byteScale = 8)

            convI32ToF64(rAcc, rIv)
            addF64(rAcc, rAcc, rTmpF)
            convI64ToF64(rTmpF, rLv)
            addF64(rAcc, rAcc, rTmpF)
            convI32ToF64(rTmpF, rBv)
            addF64(rAcc, rAcc, rTmpF)
            convI64ToF64(rTmpF, rLenD)
            addF64(rAcc, rAcc, rTmpF)
            ret(rAcc)
        }.build()

        val module = DynamoModule("TypedArrMod", "com.example.arr", functions = listOf(typedArrFn))
        verifier.verifyModule(module)

        val compiled = engine().compileModule(module, DynamoDefaultRuntimeHooks())
        try {
            val binding = (compiled.getFunction("typedArrays") as JvmCompiledFunction).binding
            expect(binding.descriptor).toBe("([D[I[J[B)D")

            val dArr = doubleArrayOf(2.5, 0.0)
            val iArr = intArrayOf(10, 0)
            val lArr = longArrayOf(20L, 0L)
            val bArr = ByteArray(16).apply { this[0] = (-1).toByte() } // 0xFF = 255 unsigned

            // Note memStoreF64 overwrites bArr[0..7] with 2.5, after getIndex(rBv, rB, 0) already read 255!
            val out = compiled.invokeFunction("typedArrays", arrayOf(dArr, iArr, lArr, bArr)) as Double
            expect(out).toBe(10.0 + 2.5 + 20.0 + 255.0 + 2.0)
            expect(dArr[1]).toBe(2.5)
            expect(iArr[1]).toBe(10)
            expect(lArr[1]).toBe(20L)
            expect(compiled.stats.jvmInvocations > 0L).toBe(true)
            expect(compiled.stats.interpreterInvocations).toBe(0L)
        } finally {
            compiled.close()
        }
    }

    it("executesResolveNumericKernelWithLinearArenaParityAndElidesNoThrowLoopChecks") {
        val saxpyFn = DynamoIrBuilder(
            id = "saxpy_sum",
            name = "saxpy_sum",
            params = listOf(
                DynamoParamDecl("count", DynamoType.I32),
                DynamoParamDecl("offset", DynamoType.I32),
                DynamoParamDecl("scale", DynamoType.F64)
            ),
            returnType = DynamoType.I32
        ).apply {
            val rCount = allocReg(DynamoType.I32)
            val rOffset = allocReg(DynamoType.I32)
            val rScale = allocReg(DynamoType.F64)
            val rLen = allocReg(DynamoType.I32)
            val rI = allocReg(DynamoType.I32)
            val rOne = allocReg(DynamoType.I32)
            val rCond = allocReg(DynamoType.Bool)
            val rByteOff = allocReg(DynamoType.I32)
            val rEight = allocReg(DynamoType.I32)
            val rVal = allocReg(DynamoType.F64)
            val rScaled = allocReg(DynamoType.F64)
            val rSum = allocReg(DynamoType.F64)
            val rOut = allocReg(DynamoType.I32)

            val bEntry = createBlock("entry")
            val bLoop = createBlock("loop")
            val bBody = createBlock("body")
            val bExit = createBlock("exit")

            switchToBlock(bEntry)
            loadParam(rCount, 0)
            loadParam(rOffset, 1)
            loadParam(rScale, 2)
            memLen(rLen)
            constI32(rI, 0)
            constI32(rOne, 1)
            constI32(rEight, 8)
            constF64(rSum, 0.0)
            jump(bLoop)

            switchToBlock(bLoop)
            cmpI32(rCond, rI, rCount, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, bBody, bExit)

            switchToBlock(bBody)
            mulI32(rByteOff, rI, rEight)
            addI32(rByteOff, rByteOff, rOffset)
            memLoadF64(rVal, rByteOff)
            mulF64(rScaled, rVal, rScale)
            memStoreF64(rByteOff, rScaled)
            addF64(rSum, rSum, rScaled)
            addI32(rI, rI, rOne)
            jump(bLoop)

            switchToBlock(bExit)
            convF64ToI32(rOut, rSum)
            addI32(rOut, rOut, rLen)
            ret(rOut)
        }.build()

        val memOpsFn = DynamoIrBuilder(
            id = "mem_ops_kernel",
            name = "mem_ops_kernel",
            params = listOf(DynamoParamDecl("n", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            val rN = allocReg(DynamoType.I32)
            val r0 = allocReg(DynamoType.I32)
            val r4 = allocReg(DynamoType.I32)
            val r8 = allocReg(DynamoType.I32)
            val r16 = allocReg(DynamoType.I32)
            val rValByte = allocReg(DynamoType.I32)
            val rU8 = allocReg(DynamoType.I32)
            val rI64 = allocReg(DynamoType.I64)
            val rLoadedI32 = allocReg(DynamoType.I32)
            val rLoadedI64 = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I32)

            loadParam(rN, 0)
            constI32(r0, 0)
            constI32(r4, 4)
            constI32(r8, 8)
            constI32(r16, 16)
            constI32(rValByte, 0x5A)
            memFill(r0, r4, valueReg = rValByte)
            memCopy(r4, r0, r4)
            memLoadU8(rU8, r4)
            memStoreU8(r8, rN)
            memLoadI32(rLoadedI32, r4)
            convI32ToI64(rI64, rLoadedI32)
            memStoreI64(r16, rI64)
            memLoadI64(rLoadedI64, r16)
            convI64ToI32(rOut, rLoadedI64)
            addI32(rOut, rOut, rU8)
            ret(rOut)
        }.build()

        val explicitArenaFn = DynamoIrBuilder(
            id = "explicit_arena_kernel",
            name = "explicit_arena_kernel",
            params = listOf(
                DynamoParamDecl("arena", DynamoType.Ref("com.nexustools.jitdynamo.spi.DynamoLinearArena")),
                DynamoParamDecl("idx", DynamoType.I32),
                DynamoParamDecl("unused", DynamoType.I32),
                DynamoParamDecl("v", DynamoType.F64)
            ),
            returnType = DynamoType.I32
        ).apply {
            val rA = allocReg(DynamoType.Ref("com.nexustools.jitdynamo.spi.DynamoLinearArena"))
            val rIdx = allocReg(DynamoType.I32)
            val rV = allocReg(DynamoType.F64)
            val rRead = allocReg(DynamoType.F64)
            val rOut = allocReg(DynamoType.I32)
            loadParam(rA, 0)
            loadParam(rIdx, 1)
            loadParam(rV, 3)
            memStoreF64(rIdx, rV, baseReg = rA, byteScale = DynamoMemoryFlags.encode(byteScale = 8).let { 8 })
            memLoadF64(rRead, rIdx, baseReg = rA, byteScale = 8)
            convF64ToI32(rOut, rRead)
            ret(rOut)
        }.build()

        val rawArrayFn = DynamoIrBuilder(
            id = "raw_array_mem",
            name = "raw_array_mem",
            params = listOf(DynamoParamDecl("arr", DynamoType.Dynamic), DynamoParamDecl("idx", DynamoType.I32)),
            returnType = DynamoType.F64
        ).apply {
            val rArr = allocReg(DynamoType.Dynamic)
            val rIdx = allocReg(DynamoType.I32)
            val rVal = allocReg(DynamoType.F64)
            val rTwo = allocReg(DynamoType.F64)
            val rRes = allocReg(DynamoType.F64)
            loadParam(rArr, 0)
            loadParam(rIdx, 1)
            memLoadF64(rVal, rIdx, baseReg = rArr)
            constF64(rTwo, 2.0)
            mulF64(rRes, rVal, rTwo)
            memStoreF64(rIdx, rRes, baseReg = rArr)
            ret(rRes)
        }.build()

        val module = DynamoModule(
            name = "NumericKernelMod",
            packageName = "com.example.kernel",
            functions = listOf(saxpyFn, memOpsFn, explicitArenaFn, rawArrayFn),
            exports = listOf("saxpy_sum", "mem_ops_kernel", "explicit_arena_kernel", "raw_array_mem")
        )
        verifier.verifyModule(module)

        val interp = DynamoInterpreter(DynamoDefaultRuntimeHooks(), optimizationLevel = DynamoOptimizationLevel.O3)
        val interpMod = interp.compileModule(module)
        val jvmMod = engine(DynamoOptimizationLevel.O3).compileModule(module, DynamoDefaultRuntimeHooks())
        try {
            // Verify onLoopBackEdge was elided in no-throw numeric module compiled with default hooks
            val allUtf8s = jvmMod.classBytes.values.flatMap { extractConstantPoolUtf8s(it) }.toSet()
            expect("onLoopBackEdge" in allUtf8s).toBe(false)

            val interpSaxpy = interpMod.resolveNumericKernel("saxpy_sum")!!
            val jvmSaxpy = jvmMod.resolveNumericKernel("saxpy_sum")!!
            expect(jvmSaxpy.name).toBe("saxpy_sum")
            expect(jvmMod.resolveNumericKernel("missing_kernel")).toBeNull()

            DynamoLinearArena(64).use { arenaA ->
                DynamoLinearArena(64).use { arenaB ->
                    val seed = doubleArrayOf(1.0, 2.0, 3.0, 4.0)
                    arenaA.copyFromDoubleArray(seed)
                    arenaB.copyFromDoubleArray(seed)

                    val iRet = interpSaxpy.invokeArena(arenaA, iArg0 = 4, iArg1 = 0, fArg0 = 2.0)
                    val jRet = jvmSaxpy.invokeArena(arenaB, iArg0 = 4, iArg1 = 0, fArg0 = 2.0)
                    expect(jRet).toBe(84)
                    expect(jRet).toBe(iRet)
                    expect(arenaB.readF64At(2)).toBe(6.0)
                    expect(arenaB.readF64At(3)).toBe(8.0)
                }
            }

            val jvmMemOps = jvmMod.resolveNumericKernel("mem_ops_kernel")!!
            DynamoLinearArena(32).use { arena ->
                val res = jvmMemOps.invokeArena(arena, iArg0 = 7)
                expect(res).toBe(0x5A5A5A5A + 0x5A)
                expect(arena.readU8(8)).toBe(7)
            }

            val jvmExplicit = jvmMod.resolveNumericKernel("explicit_arena_kernel")!!
            DynamoLinearArena(32).use { arena ->
                val res = jvmExplicit.invokeArena(arena, iArg0 = 2, iArg1 = 0, fArg0 = 42.5)
                expect(res).toBe(42)
                expect(arena.readF64At(2)).toBe(42.5)
            }

            val arr = doubleArrayOf(3.5, 4.5)
            val arrOut = jvmMod.invokeFunction("raw_array_mem", arrayOf(arr, 1))
            expect(arrOut).toBe(9.0)
            expect(arr[1]).toBe(9.0)

            expect(jvmMod.stats.jvmInvocations > 0L).toBe(true)
            expect(jvmMod.stats.interpreterInvocations).toBe(0L)

            jvmMod.close()
            DynamoLinearArena(16).use { arena ->
                expect { jvmSaxpy.invokeArena(arena, 1, 0, 1.0) }.toThrow(DynamoException::class)
            }
        } finally {
            interpMod.close()
            jvmMod.close()
        }
    }
}

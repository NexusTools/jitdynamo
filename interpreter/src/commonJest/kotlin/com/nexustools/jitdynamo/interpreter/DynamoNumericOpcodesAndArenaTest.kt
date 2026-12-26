package com.nexustools.jitdynamo.interpreter

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import kotlin.math.abs

@JestSuite
val dynamoNumericOpcodesAndArenaSuite = jestSuite("DynamoNumericOpcodesAndArenaTest") {
    val verifier = DynamoIrVerifier()

    it("executesAllI32BitcastAndSelectOpcodesAtO0AndO3") {
        val fn = DynamoIrBuilder(
            id = "i32_bitcast_select",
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
        verifier.verify(fn)

        val interpO0 = DynamoInterpreter(DynamoDefaultRuntimeHooks(), optimizationLevel = DynamoOptimizationLevel.O0)
        val interpO3 = DynamoInterpreter(DynamoDefaultRuntimeHooks(), optimizationLevel = DynamoOptimizationLevel.O3)
        expect(interpO0.execute(fn, arrayOf(17, 5))).toBe(interpO3.execute(fn, arrayOf(17, 5)))
        expect(interpO0.execute(fn, arrayOf(3, 5))).toBe(interpO3.execute(fn, arrayOf(3, 5)))
    }

    it("executesHardwareAndTranscendentalFpMathAndPreservesIeee754EdgeCases") {
        val mathFn = DynamoIrBuilder(
            id = "fp_math_suite",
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
        verifier.verify(mathFn)

        val interpO0 = DynamoInterpreter(DynamoDefaultRuntimeHooks(), optimizationLevel = DynamoOptimizationLevel.O0)
        val interpO3 = DynamoInterpreter(DynamoDefaultRuntimeHooks(), optimizationLevel = DynamoOptimizationLevel.O3)
        val resO0 = interpO0.execute(mathFn, arrayOf(1.25, -0.5)) as Double
        val resO3 = interpO3.execute(mathFn, arrayOf(1.25, -0.5)) as Double
        expect(abs(resO0 - resO3) < 1e-12).toBe(true)

        // Verify -0.0, NaN, and Inf bit preservation through O3 pipeline
        val negZeroFn = DynamoIrBuilder(
            id = "neg_zero_fn",
            params = listOf(DynamoParamDecl("x", DynamoType.F64)),
            returnType = DynamoType.I64
        ).apply {
            val rX = allocReg(DynamoType.F64)
            val rZ = allocReg(DynamoType.F64)
            val rMul = allocReg(DynamoType.F64)
            val rBits = allocReg(DynamoType.I64)
            loadParam(rX, 0)
            constF64(rZ, 0.0)
            mulF64(rMul, rX, rZ)
            f64ToBitsI64(rBits, rMul)
            ret(rBits)
        }.build()
        expect(interpO3.execute(negZeroFn, arrayOf(-1.0))).toBe((-0.0).toRawBits())
        val nanBits = interpO3.execute(negZeroFn, arrayOf(Double.POSITIVE_INFINITY)) as Long
        expect(Double.fromBits(nanBits).isNaN()).toBe(true)
    }

    it("executesMemoryOpcodesWithNumericKernelAndRawArrays") {
        // Numeric kernel operating on implicit active DynamoLinearArena
        val kernelFn = DynamoIrBuilder(
            id = "saxpy_sum",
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

        // Kernel operating on MEM_COPY / MEM_FILL / MEM_LOAD_U8 / MEM_STORE_U8 / MEM_LOAD_I32 / MEM_STORE_I64
        val memOpsFn = DynamoIrBuilder(
            id = "mem_ops_kernel",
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

        // Raw DoubleArray register load/store
        val arrayFn = DynamoIrBuilder(
            id = "raw_array_mem",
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
            name = "numeric_kernels",
            functions = listOf(kernelFn, memOpsFn, arrayFn),
            exports = listOf("saxpy_sum", "mem_ops_kernel", "raw_array_mem")
        )
        verifier.verifyModule(module)

        val interp = DynamoInterpreter(DynamoDefaultRuntimeHooks(), optimizationLevel = DynamoOptimizationLevel.O3)
        val compiled = interp.compileModule(module)
        try {
            val saxpyKernel = compiled.resolveNumericKernel("saxpy_sum")!!
            expect(saxpyKernel.name).toBe("saxpy_sum")
            expect(compiled.resolveNumericKernel("missing_kernel")).toBeNull()

            DynamoLinearArena(64).use { arena ->
                arena.copyFromDoubleArray(doubleArrayOf(1.0, 2.0, 3.0, 4.0))
                val ret = saxpyKernel.invokeArena(arena, iArg0 = 4, iArg1 = 0, fArg0 = 2.0)
                // sum = (2 + 4 + 6 + 8) = 20, byteLength = 64 -> 84
                expect(ret).toBe(84)
                expect(arena.readF64At(2)).toBe(6.0)
                expect(arena.readF64At(3)).toBe(8.0)
            }

            val memOpsKernel = compiled.resolveNumericKernel("mem_ops_kernel")!!
            DynamoLinearArena(32).use { arena ->
                val res = memOpsKernel.invokeArena(arena, iArg0 = 7)
                // 0x5A5A5A5A + 0x5A
                expect(res).toBe(0x5A5A5A5A + 0x5A)
                expect(arena.readU8(8)).toBe(7)
            }

            val arr = doubleArrayOf(3.5, 4.5)
            val arrOut = compiled.invokeFunction("raw_array_mem", arrayOf(arr, 1))
            expect(arrOut).toBe(9.0)
            expect(arr[1]).toBe(9.0)
        } finally {
            compiled.close()
        }
    }
}

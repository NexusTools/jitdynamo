package com.nexustools.jitdynamo.aot.kotlin

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val kotlinNumericAndMemoryEmitterSuite = jestSuite("KotlinNumericAndMemoryEmitterTest") {
    val verifier = DynamoIrVerifier()

    it("mapsPrimitiveArraysToUnboxedKotlinArraysAndEmitsTypedArrayOps") {
        expect(KotlinTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.F64))).toBe("DoubleArray")
        expect(KotlinTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.I32))).toBe("IntArray")
        expect(KotlinTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.I64))).toBe("LongArray")
        expect(KotlinTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.F32))).toBe("FloatArray")
        expect(KotlinTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.I8))).toBe("ByteArray")
        expect(KotlinTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.U8))).toBe("ByteArray")
        expect(KotlinTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.F64)).contains("Array<Double>")).toBe(false)

        val arrFn = DynamoIrBuilder(
            id = "prim_arr_ops",
            name = "primArrOps",
            params = listOf(
                DynamoParamDecl("dArr", DynamoType.ArrayOf(DynamoType.F64)),
                DynamoParamDecl("bArr", DynamoType.ArrayOf(DynamoType.U8))
            ),
            returnType = DynamoType.F64
        ).apply {
            val rD = allocReg(DynamoType.ArrayOf(DynamoType.F64))
            val rB = allocReg(DynamoType.ArrayOf(DynamoType.U8))
            val rNewD = allocReg(DynamoType.ArrayOf(DynamoType.F64))
            val r0 = allocReg(DynamoType.I32)
            val rOne = allocReg(DynamoType.F64)
            val rLoadedD = allocReg(DynamoType.F64)
            val rLoadedU8 = allocReg(DynamoType.U8)
            val rOut = allocReg(DynamoType.F64)
            loadParam(rD, 0)
            loadParam(rB, 1)
            constI32(r0, 0)
            constF64(rOne, 1.5)
            newArray(rNewD, intArrayOf(rOne))
            getIndex(rLoadedD, rD, r0)
            setIndex(rNewD, r0, rLoadedD)
            getIndex(rLoadedU8, rB, r0)
            setIndex(rB, r0, rLoadedU8)
            memLoadF64(rOut, r0, baseReg = rD)
            memStoreF64(r0, rOne, baseReg = rD)
            ret(rOut)
        }.build()

        val module = DynamoModule("PrimArrMod", "com.example.ktnum", functions = listOf(arrFn))
        verifier.verifyModule(module)

        val emitted = KotlinSourceEmitter(optimizationLevel = DynamoOptimizationLevel.O0).emitModule(module)
        val src = emitted.getValue("com/example/ktnum/PrimArrModModule.kt")
        expect(src).toContain("fun primArrOps(dArr: DoubleArray, bArr: ByteArray): Double")
        expect(src).toContain("doubleArrayOf(")
        expect(src).toContain(".toUByte()")
        expect(src.contains("Array<Double>")).toBe(false)
        expect(src.contains("__hooks")).toBe(false)
    }

    it("emitsCleanKmpKotlinForI32BitcastsSelectMathAndMemoryOpcodes") {
        val numericFn = DynamoIrBuilder(
            id = "num_ops",
            name = "numOps",
            params = listOf(
                DynamoParamDecl("a", DynamoType.I32),
                DynamoParamDecl("b", DynamoType.I32),
                DynamoParamDecl("x", DynamoType.F64),
                DynamoParamDecl("y", DynamoType.F64)
            ),
            returnType = DynamoType.F64
        ).apply {
            val rA = allocReg(DynamoType.I32)
            val rB = allocReg(DynamoType.I32)
            val rX = allocReg(DynamoType.F64)
            val rY = allocReg(DynamoType.F64)
            val rI = allocReg(DynamoType.I32)
            val rCond = allocReg(DynamoType.Bool)
            val rSelI = allocReg(DynamoType.I32)
            val rSelL = allocReg(DynamoType.I64)
            val rSelF = allocReg(DynamoType.F64)
            val rBits = allocReg(DynamoType.I64)
            val rZ64 = allocReg(DynamoType.I64)
            val rF = allocReg(DynamoType.F64)
            val rT = allocReg(DynamoType.F64)

            loadParam(rA, 0)
            loadParam(rB, 1)
            loadParam(rX, 2)
            loadParam(rY, 3)

            addI32(rI, rA, rB)
            subI32(rI, rI, rB)
            mulI32(rI, rI, rB)
            divI32(rI, rI, rB)
            remI32(rI, rI, rB)
            negI32(rI, rI)
            andI32(rI, rI, rA)
            orI32(rI, rI, rB)
            xorI32(rI, rI, rA)
            shlI32(rI, rI, rB)
            shrI32(rI, rI, rB)
            ushrI32(rI, rI, rB)
            cmpI32(rCond, rA, rB, DynamoCmpPredicate.LT)
            selectI32(rSelI, rI, rB, rCond)

            convI32ToF64(rF, rSelI)
            convF64ToI32(rI, rF)
            f64ToBitsI64(rBits, rX)
            constI64(rZ64, 0L)
            selectI64(rSelL, rBits, rZ64, rCond)
            i64BitsToF64(rT, rSelL)
            selectF64(rSelF, rT, rY, rCond)

            sqrtF64(rT, rSelF)
            absF64(rT, rT)
            minF64(rT, rT, rX)
            maxF64(rT, rT, rY)
            floorF64(rT, rT)
            ceilF64(rT, rT)
            truncF64(rT, rT)
            copysignF64(rT, rT, rY)
            fmaF64(rT, rX, rY, rT)
            expF64(rT, rT)
            expm1F64(rT, rT)
            logF64(rT, rT)
            log1pF64(rT, rT)
            powF64(rT, rT, rY)
            sinF64(rT, rT)
            cosF64(rT, rT)
            tanhF64(rT, rT)
            sinhF64(rT, rT)
            coshF64(rT, rT)
            atan2F64(rT, rY, rX)
            erfF64(rT, rT)
            hypotF64(rT, rT, rY)
            ret(rT)
        }.build()

        val arenaFn = DynamoIrBuilder(
            id = "arena_kernel",
            name = "arenaKernel",
            params = listOf(DynamoParamDecl("n", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            val rN = allocReg(DynamoType.I32)
            val r0 = allocReg(DynamoType.I32)
            val r4 = allocReg(DynamoType.I32)
            val rLen = allocReg(DynamoType.I32)
            val rV = allocReg(DynamoType.I32)
            val rF = allocReg(DynamoType.F64)
            loadParam(rN, 0)
            constI32(r0, 0)
            constI32(r4, 4)
            memLen(rLen)
            memFill(r0, r4, immFillByte = 0x2A)
            memCopy(r4, r0, r4)
            memLoadU8(rV, r4)
            memStoreU8(r0, rN)
            memLoadI32(rV, r4)
            memStoreI32(r4, rV)
            convI32ToF64(rF, rV)
            memStoreF64(r0, rF)
            memLoadF64(rF, r0)
            convF64ToI32(rV, rF)
            addI32(rV, rV, rLen)
            ret(rV)
        }.build()

        val module = DynamoModule("MathArenaMod", "com.example.ktmath", functions = listOf(numericFn, arenaFn))
        verifier.verifyModule(module)

        val emitted = KotlinSourceEmitter(optimizationLevel = DynamoOptimizationLevel.O0).emitModule(module)
        val src = emitted.getValue("com/example/ktmath/MathArenaModModule.kt")

        expect(src).toContain("import kotlin.math.pow")
        expect(src).toContain(".toRawBits()")
        expect(src).toContain("Double.fromBits(")
        expect(src).toContain("kotlin.math.sqrt(")
        expect(src).toContain("kotlin.math.truncate(")
        expect(src).toContain("com.nexustools.jitdynamo.ir.DynamoFma.fma(")
        expect(src).toContain("com.nexustools.jitdynamo.ir.ErfApproximation.erf(")
        expect(src).toContain(".pow(")
        expect(src).toContain("kotlin.math.hypot(")
        expect(src).toContain("setDynamoArena(")
        expect(src).toContain("__requireDynamoArena().fillBytes(")
        expect(src).toContain("__requireDynamoArena().copyRange(")
        expect(src).toContain("__requireDynamoArena().readF64(")
        expect(src).toContain("__requireDynamoArena().writeF64(")
        expect(src.contains("java.lang.Math")).toBe(false)
        expect(src.contains("java.lang.Double")).toBe(false)
        expect(src.contains("__hooks")).toBe(false)
    }
}

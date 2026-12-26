package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val androidArm64AbiCodegenTestSuite = jestSuite("AndroidArm64AbiCodegenTest") {
    fun read32LE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    fun assertNoX18InAArch64Code(code: ByteArray) {
        expect(code.size % 4).toBe(0)
        for (off in code.indices step 4) {
            val insn = read32LE(code, off)
            // Unconditional B / BL: 0x14000000 / 0x94000000
            if ((insn and 0x7C000000) == 0x14000000) continue
            // B.cond: 0x54000000
            if ((insn and 0xFF000010.toInt()) == 0x54000000) continue
            // DMB / barriers: 0xD503301F
            if ((insn and 0xFFFFF01F.toInt()) == 0xD503301F.toInt()) continue
            // RET / BR / BLR: Rn in 9..5
            if ((insn and 0xFE1FFC1F.toInt()) == 0xD61F0000.toInt()) {
                val rn = (insn ushr 5) and 0x1F
                expect(rn == 18).toBe(false)
                continue
            }
            // CBZ / CBNZ: Rt in 4..0
            if ((insn and 0x7E000000) == 0x34000000) {
                val rt = insn and 0x1F
                expect(rt == 18).toBe(false)
                continue
            }
            // MOVZ / MOVK / MOVN: Rd in 4..0
            if ((insn and 0x1F800000) == 0x12800000) {
                val rd = insn and 0x1F
                expect(rd == 18).toBe(false)
                continue
            }
            // ADD / SUB imm: Rd in 4..0, Rn in 9..5
            if ((insn and 0x1F000000) == 0x11000000) {
                val rd = insn and 0x1F
                val rn = (insn ushr 5) and 0x1F
                expect(rd == 18 || rn == 18).toBe(false)
                continue
            }
            // STP / LDP: Rn in 9..5; if GPR (bit 26 == 0) also Rt1 in 4..0, Rt2 in 14..10
            if ((insn and 0x3A000000) == 0x28000000) {
                val rn = (insn ushr 5) and 0x1F
                expect(rn == 18).toBe(false)
                if ((insn and 0x04000000) == 0) {
                    val rt1 = insn and 0x1F
                    val rt2 = (insn ushr 10) and 0x1F
                    expect(rt1 == 18 || rt2 == 18).toBe(false)
                }
                continue
            }
            // LDR / STR unsigned imm (0x39000000 mask 0x3B000000) or indexed (0x38200800 mask 0x3B200C00)
            if ((insn and 0x3B000000) == 0x39000000) {
                val rn = (insn ushr 5) and 0x1F
                expect(rn == 18).toBe(false)
                if ((insn and 0x04000000) == 0) {
                    val rt = insn and 0x1F
                    expect(rt == 18).toBe(false)
                }
                continue
            }
            if ((insn and 0x3B200C00) == 0x38200800) {
                val rn = (insn ushr 5) and 0x1F
                val rm = (insn ushr 16) and 0x1F
                expect(rn == 18 || rm == 18).toBe(false)
                if ((insn and 0x04000000) == 0) {
                    val rt = insn and 0x1F
                    expect(rt == 18).toBe(false)
                }
                continue
            }
            // LDAR: 0xC8DFFC00
            if ((insn and 0xBFFFFC00.toInt()) == 0x88DFFC00.toInt()) {
                val rt = insn and 0x1F
                val rn = (insn ushr 5) and 0x1F
                expect(rt == 18 || rn == 18).toBe(false)
                continue
            }
            // DP reg / CSEL / MUL / SDIV / MSUB / SXTW (bit 27 == 0, bit 25 == 1, bit 26 == 0)
            if ((insn and 0x0E000000) == 0x0A000000) {
                val rd = insn and 0x1F
                val rn = (insn ushr 5) and 0x1F
                val rm = (insn ushr 16) and 0x1F
                expect(rd == 18 || rn == 18 || rm == 18).toBe(false)
                continue
            }
            // FP <-> GPR moves (FMOV / SCVTF / FCVTZS): bit 28..24 = 1E, bit 21 = 1
            if ((insn and 0x5F200000) == 0x1E200000) {
                val rd = insn and 0x1F
                val rn = (insn ushr 5) and 0x1F
                val sfOrOpcode = (insn ushr 16) and 0x1F
                // Only check GPR operand side depending on direction:
                if (sfOrOpcode == 0x06 || sfOrOpcode == 0x02) {
                    // FMOV Xd, Dn or FCVTZS Xd, Dn -> Rd is GPR
                    expect(rd == 18).toBe(false)
                } else if (sfOrOpcode == 0x07 || sfOrOpcode == 0x02 || sfOrOpcode == 0x03) {
                    // FMOV Dd, Xn or SCVTF Dd, Xn -> Rn is GPR
                    expect(rn == 18).toBe(false)
                }
            }
        }
    }

    it("neverTouchesReservedX18UnderAndroidArm64AbiAcrossHighPressureLoopsCallsAndArenaOps") {
        expect(NativeCallingConvention.AndroidArm64Abi.platformRegX18Reserved).toBe(true)
        expect(NativeArchitecture.androidAbiFor(NativeArchitecture.AArch64)).toBe(NativeCallingConvention.AndroidArm64Abi)
        expect(AArch64Register.X18 !in NativeCallingConvention.AndroidArm64Abi.callerSavedGprs).toBe(true)
        expect(AArch64Register.X18 !in NativeCallingConvention.AndroidArm64Abi.calleeSavedGprs).toBe(true)

        val leafCallee = DynamoIrBuilder(
            id = "arm64_leaf",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64,
            effects = DynamoFunctionEffects(isNeverInline = true)
        ).apply {
            val rX = allocReg(DynamoType.I64)
            val live = IntArray(18) { allocReg(DynamoType.I64) }
            val rSum = allocReg(DynamoType.I64)
            switchToBlock(createBlock("entry"))
            loadParam(rX, 0)
            for (i in live.indices) {
                constI64(live[i], (i + 1).toLong())
                addI64(live[i], live[i], rX)
            }
            constI64(rSum, 0L)
            for (r in live) addI64(rSum, rSum, r)
            ret(rSum)
        }.build()

        val caller = DynamoIrBuilder(
            id = "arm64_caller",
            params = listOf(DynamoParamDecl("n", DynamoType.I64), DynamoParamDecl("dyn", DynamoType.Dynamic)),
            returnType = DynamoType.F64
        ).apply {
            val rN = allocReg(DynamoType.I64)
            val rDyn = allocReg(DynamoType.Dynamic)
            val rI = allocReg(DynamoType.I64)
            val rZero = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val rCall = allocReg(DynamoType.I64)
            val rLoad = allocReg(DynamoType.F64)
            val rExp = allocReg(DynamoType.F64)
            val rAcc = allocReg(DynamoType.F64)
            val rDynRes = allocReg(DynamoType.Dynamic)
            val ints = IntArray(12) { allocReg(DynamoType.I64) }

            val entry = createBlock("entry")
            val loop = createBlock("loop")
            val exit = createBlock("exit")

            switchToBlock(entry)
            loadParam(rN, 0)
            loadParam(rDyn, 1)
            constI64(rZero, 0L)
            constI64(rOne, 1L)
            constF64(rAcc, 0.0)
            for (i in ints.indices) constI64(ints[i], i.toLong())
            move(rI, rZero)
            cmpI64(rCond, rI, rN, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, loop, exit)

            switchToBlock(loop)
            memLoadF64(rLoad, rI, byteScale = 8)
            expF64(rExp, rLoad)
            callDirect(rCall, "arm64_leaf", intArrayOf(rI))
            dynBinary(DynamoOpcode.DYN_ADD, rDynRes, rDyn, rDyn)
            addF64(rAcc, rAcc, rExp)
            for (r in ints) addI64(rCall, rCall, r)
            memStoreF64(rI, rAcc, byteScale = 8)
            addI64(rI, rI, rOne)
            cmpI64(rCond, rI, rN, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, loop, exit)

            switchToBlock(exit)
            ret(rAcc)
        }.build()

        val mod = DynamoModule("AndroidArm64Mod", functions = listOf(leafCallee, caller))
        val units = NativeIrCompiler(
            abi = NativeCallingConvention.AndroidArm64Abi,
            optimizationLevel = DynamoOptimizationLevel.O0
        ).compileModule(mod)

        expect(units.size).toBe(2)
        for (unit in units) {
            expect(unit.architecture).toBe(NativeArchitecture.AArch64)
            expect(unit.machineCode.isNotEmpty()).toBe(true)
            assertNoX18InAArch64Code(unit.machineCode)
        }
    }
}

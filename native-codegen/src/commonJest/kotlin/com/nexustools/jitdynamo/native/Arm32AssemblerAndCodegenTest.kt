package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val arm32AssemblerAndCodegenTestSuite = jestSuite("Arm32AssemblerAndCodegenTest") {
    fun wordsToLeBytes(vararg words: Long): ByteArray {
        val out = ByteArray(words.size * 4)
        for (i in words.indices) {
            val w = words[i].toInt()
            out[i * 4] = (w and 0xFF).toByte()
            out[i * 4 + 1] = ((w ushr 8) and 0xFF).toByte()
            out[i * 4 + 2] = ((w ushr 16) and 0xFF).toByte()
            out[i * 4 + 3] = ((w ushr 24) and 0xFF).toByte()
        }
        return out
    }

    fun read32LE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    fun assertNoR9AccessInArm32Code(code: ByteArray) {
        expect(code.size % 4).toBe(0)
        for (off in code.indices step 4) {
            val insn = read32LE(code, off)
            if (insn == 0xF57FF05B.toInt()) continue // DMB ISH
            val topNibble = (insn ushr 28) and 0xF
            expect(topNibble != 0xF).toBe(true)
            val opGroup = (insn ushr 25) and 0x7
            when (opGroup) {
                0x5 -> Unit // B / BL: no GPR fields
                0x4 -> {
                    // STM/LDM (PUSH/POP)
                    val rn = (insn ushr 16) and 0xF
                    val regMask = insn and 0xFFFF
                    expect(rn == 9).toBe(false)
                    expect((regMask and (1 shl 9)) != 0).toBe(false)
                }
                0x6 -> {
                    // VFP VLDR / VSTR / VPUSH / VPOP / VMOV GPR-pair (Rn / Rt1,Rt2 are GPRs)
                    val cp = (insn ushr 8) and 0xF
                    if (cp == 10 || cp == 11) {
                        val isVmovPair = (insn and 0x0FE00F10) == 0x0C400B10 || (insn and 0x0FE00F10) == 0x0C500B10
                        if (isVmovPair) {
                            val rt2 = (insn ushr 16) and 0xF
                            val rt1 = (insn ushr 12) and 0xF
                            expect(rt1 == 9 || rt2 == 9).toBe(false)
                        } else {
                            val rn = (insn ushr 16) and 0xF
                            expect(rn == 9).toBe(false)
                        }
                    }
                }
                0x7 -> {
                    // Coprocessor / VFP DP (bit 4 == 0: Vn is VFP reg) vs VFP transfer (bit 4 == 1: Rt is GPR unless APSR/FPSCR)
                    val cp = (insn ushr 8) and 0xF
                    val isRegTransfer = (insn and 0x0F000010) == 0x0E000010
                    if ((cp == 10 || cp == 11) && isRegTransfer && insn != 0x0EF1FA10) {
                        val rt = (insn ushr 12) and 0xF
                        expect(rt == 9).toBe(false)
                    }
                }
                0x2 -> {
                    // Load/Store Word/Byte immediate: Rn (base) and Rt (target); bits[11:0] is imm12
                    val rn = (insn ushr 16) and 0xF
                    val rt = (insn ushr 12) and 0xF
                    expect(rn == 9 || rt == 9).toBe(false)
                }
                0x3 -> {
                    // Media (SXTB/UXTB/SXTH, bit 4 == 1) vs Load/Store Word/Byte register (bit 4 == 0)
                    val rdOrRt = (insn ushr 12) and 0xF
                    val rm = insn and 0xF
                    if ((insn and 0x10) != 0) {
                        expect(rdOrRt == 9 || rm == 9).toBe(false)
                    } else {
                        val rn = (insn ushr 16) and 0xF
                        expect(rn == 9 || rdOrRt == 9 || rm == 9).toBe(false)
                    }
                }
                0x1 -> {
                    // Data-processing immediate + MOVW / MOVT (bits[27:25] == 001; bits[11:0] is immediate, never Rm)
                    val isMovwt = (insn and 0x0FB00000) == 0x03000000
                    if (isMovwt) {
                        val rd = (insn ushr 12) and 0xF
                        expect(rd == 9).toBe(false)
                    } else {
                        val rn = (insn ushr 16) and 0xF
                        val rd = (insn ushr 12) and 0xF
                        expect(rn == 9 || rd == 9).toBe(false)
                    }
                }
                0x0 -> {
                    // DP reg / MUL / MLA / UMULL / CLZ / BX / BLX / extra load-store
                    val isBranchReg = (insn and 0x0FFFFFF0) == 0x012FFF10 || (insn and 0x0FFFFFF0) == 0x012FFF30
                    val isClz = (insn and 0x0FFF0FF0) == 0x016F0F10
                    val isMul = (insn and 0x0FC000F0) == 0x00000090
                    val isMla = (insn and 0x0FC000F0) == 0x00200090
                    val isUmull = (insn and 0x0F8000F0) == 0x00800090
                    val isExtraLoadStore = (insn and 0x00000090) == 0x00000090 && ((insn ushr 5) and 0x3) != 0
                    if (isBranchReg) {
                        val rm = insn and 0xF
                        expect(rm == 9).toBe(false)
                    } else if (isClz) {
                        val rd = (insn ushr 12) and 0xF
                        val rm = insn and 0xF
                        expect(rd == 9 || rm == 9).toBe(false)
                    } else if (isMul || isMla || isUmull) {
                        val f1 = (insn ushr 16) and 0xF
                        val f2 = (insn ushr 12) and 0xF
                        val f3 = (insn ushr 8) and 0xF
                        val f4 = insn and 0xF
                        expect(f1 == 9 || f2 == 9 || f3 == 9 || f4 == 9).toBe(false)
                    } else if (isExtraLoadStore) {
                        val rn = (insn ushr 16) and 0xF
                        val rt = (insn ushr 12) and 0xF
                        expect(rn == 9 || rt == 9).toBe(false)
                        if ((insn and (1 shl 22)) == 0) {
                            val rm = insn and 0xF
                            expect(rm == 9).toBe(false)
                        }
                    } else {
                        val rn = (insn ushr 16) and 0xF
                        val rd = (insn ushr 12) and 0xF
                        val rm = insn and 0xF
                        expect(rn == 9 || rd == 9 || rm == 9).toBe(false)
                    }
                }
            }
        }
    }

    it("encodesArmv7AluMemoryBranchAndVfpv3InstructionsAccurately") {
        val asm = Arm32Assembler()
        val loop = asm.createLabel("loop")
        val done = asm.createLabel("done")

        asm.push(listOf(Arm32Register.R4, Arm32Register.R10, Arm32Register.R11, Arm32Register.LR))
        asm.movReg(Arm32Register.R10, Arm32Register.R0)
        asm.movImm32(Arm32Register.R2, 0x12345678)
        asm.addReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R1, setFlags = true)
        asm.adcReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R2)
        asm.subReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R1, setFlags = true)
        asm.sbcReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R2)
        asm.mul(Arm32Register.R3, Arm32Register.R0, Arm32Register.R1)
        asm.umull(Arm32Register.R0, Arm32Register.R1, Arm32Register.R2, Arm32Register.R3)
        asm.clz(Arm32Register.R4, Arm32Register.R0)
        asm.ldrImm(Arm32Register.R0, Arm32Register.R10, 16)
        asm.strImm(Arm32Register.R1, Arm32Register.R10, 20)

        asm.bind(loop)
        asm.cmpImm(Arm32Register.R0, 0)
        asm.b(done, Arm32Condition.EQ)
        asm.subImm(Arm32Register.R0, Arm32Register.R0, 1)
        asm.b(loop)
        asm.bind(done)

        asm.vpushF64(Arm32FpRegister.D8, 2)
        asm.vaddF64(Arm32FpRegister.D0, Arm32FpRegister.D1, Arm32FpRegister.D2)
        asm.vsubF64(Arm32FpRegister.D0, Arm32FpRegister.D0, Arm32FpRegister.D1)
        asm.vmulF64(Arm32FpRegister.D0, Arm32FpRegister.D0, Arm32FpRegister.D2)
        asm.vdivF64(Arm32FpRegister.D0, Arm32FpRegister.D0, Arm32FpRegister.D1)
        asm.vsqrtF64(Arm32FpRegister.D0, Arm32FpRegister.D0)
        asm.vabsF64(Arm32FpRegister.D0, Arm32FpRegister.D0)
        asm.vnegF64(Arm32FpRegister.D0, Arm32FpRegister.D0)
        asm.vcmpF64(Arm32FpRegister.D0, Arm32FpRegister.D1)
        asm.vmrsApsrNzcv()
        asm.vmovF64ToGprPair(Arm32Register.R0, Arm32Register.R1, Arm32FpRegister.D0)
        asm.vmovGprPairToF64(Arm32FpRegister.D0, Arm32Register.R0, Arm32Register.R1)
        asm.vpopF64(Arm32FpRegister.D8, 2)
        asm.pop(listOf(Arm32Register.R4, Arm32Register.R10, Arm32Register.R11, Arm32Register.PC))

        val bytes = asm.toByteArray()
        val expected = wordsToLeBytes(
            0xE92D4C10L, // push {r4, r10, r11, lr}
            0xE1A0A000L, // mov r10, r0
            0xE3052678L, // movw r2, #0x5678
            0xE3412234L, // movt r2, #0x1234
            0xE0900001L, // adds r0, r0, r1
            0xE0A11002L, // adc r1, r1, r2
            0xE0500001L, // subs r0, r0, r1
            0xE0C11002L, // sbc r1, r1, r2
            0xE0030190L, // mul r3, r0, r1
            0xE0810392L, // umull r0, r1, r2, r3
            0xE16F4F10L, // clz r4, r0
            0xE59A0010L, // ldr r0, [r10, #16]
            0xE58A1014L, // str r1, [r10, #20]
            0xE3500000L, // loop: cmp r0, #0
            0x0A000001L, // beq done (+1 word from PC+8)
            0xE2400001L, // sub r0, r0, #1
            0xEAFFFFFBL, // b loop (-5 words from PC+8)
            0xED2D8B04L, // vpush {d8, d9}
            0xEE310B02L, // vadd.f64 d0, d1, d2
            0xEE300B41L, // vsub.f64 d0, d0, d1
            0xEE200B02L, // vmul.f64 d0, d0, d2
            0xEE800B01L, // vdiv.f64 d0, d0, d1
            0xEEB10BC0L, // vsqrt.f64 d0, d0
            0xEEB00BC0L, // vabs.f64 d0, d0
            0xEEB10B40L, // vneg.f64 d0, d0
            0xEEB40B41L, // vcmp.f64 d0, d1
            0xEEF1FA10L, // vmrs APSR_nzcv, fpscr
            0xEC510B10L, // vmov r0, r1, d0
            0xEC410B10L, // vmov d0, r0, r1
            0xECBD8B04L, // vpop {d8, d9}
            0xE8BD8C10L  // pop {r4, r10, r11, pc}
        )
        expect(bytes).toEqual(expected)
    }

    it("resolvesAndroidAbiMappingsAndCompilesLoopSwitchArenaAndLibmWithoutTouchingR9") {
        expect(NativeArchitecture.fromAndroidAbi("armeabi-v7a")).toBe(NativeArchitecture.Arm32)
        expect(NativeArchitecture.fromAndroidAbi("arm64-v8a")).toBe(NativeArchitecture.AArch64)
        expect(NativeArchitecture.fromAndroidAbi("x86")).toBe(NativeArchitecture.X86)
        expect(NativeArchitecture.fromAndroidAbi("x86_64")).toBe(NativeArchitecture.X86_64)
        expect(NativeArchitecture.fromAndroidAbi("mips")).toBeNull()
        expect(NativeArchitecture.androidAbiFor(NativeArchitecture.Arm32)).toBe(NativeCallingConvention.AndroidArm32Abi)
        expect(NativeCallingConvention.AndroidArm32Abi.platformRegR9Reserved).toBe(true)
        expect(NativeCallingConvention.AndroidArm32Abi.stackAlignmentBytes).toBe(8)

        val helper = DynamoIrBuilder(
            id = "arm32_helper",
            params = listOf(DynamoParamDecl("v", DynamoType.F64)),
            returnType = DynamoType.F64,
            effects = DynamoFunctionEffects(isNeverInline = true)
        ).apply {
            val rV = allocReg(DynamoType.F64)
            val rExp = allocReg(DynamoType.F64)
            val rSqrt = allocReg(DynamoType.F64)
            switchToBlock(createBlock("entry"))
            loadParam(rV, 0)
            expF64(rExp, rV)
            sqrtF64(rSqrt, rExp)
            ret(rSqrt)
        }.build()

        val mainFn = DynamoIrBuilder(
            id = "arm32_kernel",
            params = listOf(DynamoParamDecl("n", DynamoType.I32), DynamoParamDecl("mode", DynamoType.I32)),
            returnType = DynamoType.F64
        ).apply {
            val rN = allocReg(DynamoType.I32)
            val rMode = allocReg(DynamoType.I32)
            val rI = allocReg(DynamoType.I32)
            val rZero = allocReg(DynamoType.I32)
            val rOne = allocReg(DynamoType.I32)
            val rCond = allocReg(DynamoType.Bool)
            val rIdx64 = allocReg(DynamoType.I64)
            val rVal = allocReg(DynamoType.F64)
            val rAcc = allocReg(DynamoType.F64)
            val rCall = allocReg(DynamoType.F64)

            val entry = createBlock("entry")
            val case0 = createBlock("case0")
            val case1 = createBlock("case1")
            val loopHdr = createBlock("loop_hdr")
            val loopBody = createBlock("loop_body")
            val exitBlk = createBlock("exit")

            switchToBlock(entry)
            loadParam(rN, 0)
            loadParam(rMode, 1)
            constI32(rZero, 0)
            constI32(rOne, 1)
            constF64(rAcc, 0.0)
            switchTable(rMode, longArrayOf(0L, 1L), intArrayOf(case0, case1), case1)

            switchToBlock(case0)
            constF64(rAcc, 1.5)
            jump(loopHdr)

            switchToBlock(case1)
            constF64(rAcc, 2.5)
            jump(loopHdr)

            switchToBlock(loopHdr)
            move(rI, rZero)
            cmpI32(rCond, rI, rN, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, loopBody, exitBlk)

            switchToBlock(loopBody)
            convI32ToI64(rIdx64, rI)
            memLoadF64(rVal, rIdx64, byteScale = 8)
            callDirect(rCall, "arm32_helper", intArrayOf(rVal))
            addF64(rAcc, rAcc, rCall)
            memStoreF64(rIdx64, rAcc, byteScale = 8)
            addI32(rI, rI, rOne)
            cmpI32(rCond, rI, rN, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, loopBody, exitBlk)

            switchToBlock(exitBlk)
            ret(rAcc)
        }.build()

        val mod = DynamoModule("Arm32CodegenMod", functions = listOf(helper, mainFn))
        val units = NativeIrCompiler(
            abi = NativeCallingConvention.AndroidArm32Abi,
            optimizationLevel = DynamoOptimizationLevel.O0
        ).compileModule(mod)

        expect(units.size).toBe(2)
        for (unit in units) {
            expect(unit.architecture).toBe(NativeArchitecture.Arm32)
            expect(unit.machineCode.isNotEmpty()).toBe(true)
            assertNoR9AccessInArm32Code(unit.machineCode)
            // Prologue PUSH must save R10 (pinnedContextReg) and R11/LR, never R9
            val firstWord = read32LE(unit.machineCode, 0)
            expect((firstWord and 0xFFFF0000.toInt()) == 0xE92D0000.toInt()).toBe(true)
            expect((firstWord and (1 shl 10)) != 0).toBe(true)
            expect((firstWord and (1 shl 9)) != 0).toBe(false)
        }
    }
}

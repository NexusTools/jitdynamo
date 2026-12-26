package com.nexustools.jitdynamo.native

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val aArch64AssemblerTestSuite = jestSuite("AArch64AssemblerTest") {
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

    it("encodesPrologueEpilogueAndMovImm64") {
        val asm = AArch64Assembler()
        asm.stpPreIndex(AArch64Register.X29, AArch64Register.X30, AArch64Register.SP, -16)
        asm.movSp(AArch64Register.X29, AArch64Register.SP)
        asm.movReg(AArch64Register.X0, AArch64Register.X1)
        asm.movImm64(AArch64Register.X2, 0L)
        asm.movImm64(AArch64Register.X3, 0x123456789ABCDEF0L)
        asm.ldpPostIndex(AArch64Register.X29, AArch64Register.X30, AArch64Register.SP, 16)
        asm.ret()

        val expected = wordsToLeBytes(
            0xA9BF7BFD, // stp x29, x30, [sp, #-16]!
            0x910003FD, // mov x29, sp
            0xAA0103E0, // mov x0, x1
            0xD2800002, // movz x2, #0
            0xD29BDE03, // movz x3, #0xdef0
            0xF2B35783, // movk x3, #0x9abc, lsl #16
            0xF2CACF03, // movk x3, #0x5678, lsl #32
            0xF2E24683, // movk x3, #0x1234, lsl #48
            0xA8C17BFD, // ldp x29, x30, [sp], #16
            0xD65F03C0  // ret
        )
        expect(asm.toByteArray()).toEqual(expected)
    }

    it("rejectsSpInMovImm64AndMovReg") {
        val asm = AArch64Assembler()
        expect {
            asm.movImm64(AArch64Register.SP, 42L)
        }.toThrow(IllegalArgumentException::class)
        expect {
            asm.movReg(AArch64Register.SP, AArch64Register.X0)
        }.toThrow(IllegalArgumentException::class)
    }

    it("encodesIntegerAluMemoryAndCmpCset") {
        val asm = AArch64Assembler()
        asm.subImm(AArch64Register.SP, AArch64Register.SP, 32)
        asm.strImm(AArch64Register.X0, AArch64Register.SP, 8)
        asm.ldrImm(AArch64Register.X1, AArch64Register.SP, 8)
        asm.addReg(AArch64Register.X2, AArch64Register.X0, AArch64Register.X1)
        asm.subReg(AArch64Register.X3, AArch64Register.X2, AArch64Register.X1)
        asm.mul(AArch64Register.X4, AArch64Register.X2, AArch64Register.X3)
        asm.sdiv(AArch64Register.X5, AArch64Register.X4, AArch64Register.X1)
        asm.msub(AArch64Register.X6, AArch64Register.X5, AArch64Register.X1, AArch64Register.X4)
        asm.neg(AArch64Register.X7, AArch64Register.X6)
        asm.andReg(AArch64Register.X8, AArch64Register.X0, AArch64Register.X1)
        asm.orrReg(AArch64Register.X9, AArch64Register.X0, AArch64Register.X1)
        asm.eorReg(AArch64Register.X10, AArch64Register.X0, AArch64Register.X1)
        asm.lslv(AArch64Register.X11, AArch64Register.X0, AArch64Register.X1)
        asm.lsrv(AArch64Register.X12, AArch64Register.X0, AArch64Register.X1)
        asm.asrv(AArch64Register.X13, AArch64Register.X0, AArch64Register.X1)
        asm.cmpReg(AArch64Register.X0, AArch64Register.X1)
        asm.cmpImm(AArch64Register.X0, 10)
        asm.cset(AArch64Register.X0, AArch64Condition.EQ)
        asm.addImm(AArch64Register.SP, AArch64Register.SP, 32)

        val expected = wordsToLeBytes(
            0xD10083FF, // sub sp, sp, #32
            0xF90007E0, // str x0, [sp, #8]
            0xF94007E1, // ldr x1, [sp, #8]
            0x8B010002, // add x2, x0, x1
            0xCB010043, // sub x3, x2, x1
            0x9B037C44, // mul x4, x2, x3
            0x9AC10C85, // sdiv x5, x4, x1
            0x9B0190A6, // msub x6, x5, x1, x4
            0xCB0603E7, // neg x7, x6
            0x8A010008, // and x8, x0, x1
            0xAA010009, // orr x9, x0, x1
            0xCA01000A, // eor x10, x0, x1
            0x9AC1200B, // lsl x11, x0, x1
            0x9AC1240C, // lsr x12, x0, x1
            0x9AC1280D, // asr x13, x0, x1
            0xEB01001F, // cmp x0, x1
            0xF100281F, // cmp x0, #10
            0x9A9F17E0, // cset x0, eq
            0x910083FF  // add sp, sp, #32
        )
        expect(asm.toByteArray()).toEqual(expected)
    }

    it("encodesFloatingPointAndBranchRelocations") {
        val asm = AArch64Assembler()
        val loop = asm.createLabel("loop")
        val done = asm.createLabel("done")

        asm.fmovFromGpr(AArch64FpRegister.D0, AArch64Register.X0) // 0
        asm.fmovFromGpr(AArch64FpRegister.D1, AArch64Register.X1) // 4
        asm.fadd(AArch64FpRegister.D2, AArch64FpRegister.D0, AArch64FpRegister.D1) // 8
        asm.fcmp(AArch64FpRegister.D2, AArch64FpRegister.D0)       // 12
        asm.fmovToGpr(AArch64Register.X2, AArch64FpRegister.D2)   // 16
        asm.bind(loop)                                            // 20
        asm.cbz(AArch64Register.X0, done)                         // 20 -> target 40 (+20 = +5 insns)
        asm.bCond(AArch64Condition.LT, done)                      // 24 -> target 40 (+16 = +4 insns)
        asm.cbnz(AArch64Register.X1, loop)                        // 28 -> target 20 (-8 = -2 insns)
        asm.blr(AArch64Register.X8)                               // 32
        asm.b(loop)                                               // 36 -> target 20 (-16 = -4 insns)
        asm.bind(done)                                            // 40
        asm.nop()                                                 // 40
        asm.ret()                                                 // 44

        val expected = wordsToLeBytes(
            0x9E670000, // fmov d0, x0
            0x9E670021, // fmov d1, x1
            0x1E612802, // fadd d2, d0, d1
            0x1E602040, // fcmp d2, d0
            0x9E660042, // fmov x2, d2
            0xB40000A0, // cbz x0, +20 (imm19 = 5 -> 5 << 5 = 0xA0)
            0x5400008B, // b.lt +16 (imm19 = 4 -> 4 << 5 = 0x80, cond=0xB)
            0xB5FFFFC1, // cbnz x1, -8 (imm19 = -2 = 0x7FFFE -> <<5 = 0xFFFFC0, rt=1)
            0xD63F0100, // blr x8
            0x17FFFFFC, // b -16 (imm26 = -4 = 0x3FFFFFC)
            0xD503201F, // nop
            0xD65F03C0  // ret
        )
        expect(asm.toByteArray()).toEqual(expected)
    }

    it("throwsOnUnresolvedBranchLabel") {
        val asm = AArch64Assembler()
        val missing = asm.createLabel("missing")
        asm.bCond(AArch64Condition.NE, missing)
        expect {
            asm.toByteArray()
        }.toThrow(IllegalStateException::class)
    }

    it("encodesWave2NarrowSignExtendsByteMaskAndF32Converts") {
        val asm = AArch64Assembler()
        asm.sxtb(AArch64Register.X0, AArch64Register.X1)
        asm.sxth(AArch64Register.X2, AArch64Register.X3)
        asm.sxtw(AArch64Register.X4, AArch64Register.X5)
        asm.andImmByteMask(AArch64Register.X6, AArch64Register.X7)
        asm.fcvtDToS(AArch64FpRegister.D0, AArch64FpRegister.D1)
        asm.fcvtSToD(AArch64FpRegister.D0, AArch64FpRegister.D0)

        val expected = wordsToLeBytes(
            0x93401C20, // sxtb x0, w1
            0x93403C62, // sxth x2, w3
            0x93407CA4, // sxtw x4, w5
            0x92401CE6, // and x6, x7, #0xff
            0x1E624020, // fcvt s0, d1
            0x1E22C000  // fcvt d0, s0
        )
        expect(asm.toByteArray()).toEqual(expected)
    }
}

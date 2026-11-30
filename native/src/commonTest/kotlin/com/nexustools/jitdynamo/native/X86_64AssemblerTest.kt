package com.nexustools.jitdynamo.native

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class X86_64AssemblerTest {

    private fun bytesOf(vararg values: Int): ByteArray =
        ByteArray(values.size) { values[it].toByte() }

    @Test
    fun encodesPrologueEpilogueAndMoves() {
        val asm = X86_64Assembler()
        asm.push(X86_64Register.RBP)
        asm.push(X86_64Register.R12)
        asm.movRegReg(X86_64Register.RBP, X86_64Register.RSP)
        asm.movImm32(X86_64Register.RAX, 42)
        asm.movImm32(X86_64Register.R10, 7)
        asm.movImm64(X86_64Register.RAX, 0x1122334455667788L)
        asm.pop(X86_64Register.R12)
        asm.pop(X86_64Register.RBP)
        asm.ret()

        val expected = bytesOf(
            0x55,
            0x41, 0x54,
            0x48, 0x89, 0xE5,
            0xB8, 0x2A, 0x00, 0x00, 0x00,
            0x41, 0xBA, 0x07, 0x00, 0x00, 0x00,
            0x48, 0xB8, 0x88, 0x77, 0x66, 0x55, 0x44, 0x33, 0x22, 0x11,
            0x41, 0x5C,
            0x5D,
            0xC3
        )
        assertContentEquals(expected, asm.toByteArray())
    }

    @Test
    fun encodesMemoryEdgeCasesRbpRspR12R13AndIndexed() {
        val asm = X86_64Assembler()
        // [rbp - 8]
        asm.movLoadDisp(X86_64Register.RAX, X86_64Register.RBP, -8)
        // [rsp + 32] -> SIB 0x24
        asm.movStoreDisp(X86_64Register.RSP, 32, X86_64Register.RCX)
        // [r12 + 16] -> REX.W|REX.B = 0x49, ModRM = 0x44, SIB = 0x24
        asm.movLoadDisp(X86_64Register.RAX, X86_64Register.R12, 16)
        // [rbp + 0] -> must use mod=1 disp8=0 (not RIP-relative)
        asm.movLoadDisp(X86_64Register.RAX, X86_64Register.RBP, 0)
        // [r13 + 0] -> must use mod=1 disp8=0 with REX.B
        asm.movLoadDisp(X86_64Register.RAX, X86_64Register.R13, 0)
        // [rsp + 0] -> mod=0 SIB 0x24
        asm.movLoadDisp(X86_64Register.RAX, X86_64Register.RSP, 0)
        // [rax + rcx*8]
        asm.movLoadIndexed(X86_64Register.RDX, X86_64Register.RAX, X86_64Register.RCX)
        // [r12 + r13*8 + 8]
        asm.movStoreIndexed(X86_64Register.R12, X86_64Register.R13, X86_64Register.R8, 8)
        // lea rax, [rbp - 16]
        asm.leaDisp(X86_64Register.RAX, X86_64Register.RBP, -16)

        val expected = bytesOf(
            0x48, 0x8B, 0x45, 0xF8,
            0x48, 0x89, 0x4C, 0x24, 0x20,
            0x49, 0x8B, 0x44, 0x24, 0x10,
            0x48, 0x8B, 0x45, 0x00,
            0x49, 0x8B, 0x45, 0x00,
            0x48, 0x8B, 0x04, 0x24,
            0x48, 0x8B, 0x14, 0xC8,
            0x4F, 0x89, 0x44, 0xEC, 0x08,
            0x48, 0x8D, 0x45, 0xF0
        )
        assertContentEquals(expected, asm.toByteArray())
    }

    @Test
    fun encodesArithmeticLogicShiftsAndSetcc() {
        val asm = X86_64Assembler()
        asm.addRegReg(X86_64Register.RAX, X86_64Register.RCX)
        asm.addRegImm32(X86_64Register.RSP, 32)
        asm.subRegReg(X86_64Register.RAX, X86_64Register.RDX)
        asm.subRegImm32(X86_64Register.RAX, 0x12345678)
        asm.imulRegReg(X86_64Register.RAX, X86_64Register.R8)
        asm.cqo()
        asm.idivReg(X86_64Register.RCX)
        asm.negReg(X86_64Register.RAX)
        asm.andRegReg(X86_64Register.RAX, X86_64Register.RBX)
        asm.orRegReg(X86_64Register.RAX, X86_64Register.RCX)
        asm.xorRegReg(X86_64Register.RAX, X86_64Register.RAX)
        asm.shlCl(X86_64Register.RAX)
        asm.shrCl(X86_64Register.RAX)
        asm.sarCl(X86_64Register.R9)
        asm.cmpRegReg(X86_64Register.RAX, X86_64Register.RCX)
        asm.cmpRegImm32(X86_64Register.RAX, 10)
        asm.testRegReg(X86_64Register.RAX, X86_64Register.RAX)
        asm.setcc(X86_64Condition.E, X86_64Register.RAX)
        asm.setcc(X86_64Condition.L, X86_64Register.RDI)
        asm.movzxByteToReg(X86_64Register.RAX, X86_64Register.RDI)

        val expected = bytesOf(
            0x48, 0x01, 0xC8,
            0x48, 0x83, 0xC4, 0x20,
            0x48, 0x29, 0xD0,
            0x48, 0x81, 0xE8, 0x78, 0x56, 0x34, 0x12,
            0x49, 0x0F, 0xAF, 0xC0,
            0x48, 0x99,
            0x48, 0xF7, 0xF9,
            0x48, 0xF7, 0xD8,
            0x48, 0x21, 0xD8,
            0x48, 0x09, 0xC8,
            0x48, 0x31, 0xC0,
            0x48, 0xD3, 0xE0,
            0x48, 0xD3, 0xE8,
            0x49, 0xD3, 0xF9,
            0x48, 0x39, 0xC8,
            0x48, 0x83, 0xF8, 0x0A,
            0x48, 0x85, 0xC0,
            0x0F, 0x94, 0xC0,
            0x40, 0x0F, 0x9C, 0xC7,
            0x48, 0x0F, 0xB6, 0xC7
        )
        assertContentEquals(expected, asm.toByteArray())
    }

    @Test
    fun encodesSse2Instructions() {
        val asm = X86_64Assembler()
        asm.movsdRegReg(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM1)
        asm.movsdLoadDisp(X86_64XmmRegister.XMM0, X86_64Register.RBP, -8)
        asm.movsdStoreDisp(X86_64Register.RSP, 16, X86_64XmmRegister.XMM8)
        asm.movqGprToXmm(X86_64XmmRegister.XMM0, X86_64Register.RAX)
        asm.movqXmmToGpr(X86_64Register.RAX, X86_64XmmRegister.XMM0)
        asm.addsd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM1)
        asm.subsd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM1)
        asm.mulsd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM1)
        asm.divsd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM1)
        asm.ucomisd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM1)
        asm.cvtsi2sd(X86_64XmmRegister.XMM0, X86_64Register.RAX)
        asm.cvttsd2si(X86_64Register.RAX, X86_64XmmRegister.XMM0)

        val expected = bytesOf(
            0xF2, 0x0F, 0x10, 0xC1,
            0xF2, 0x0F, 0x10, 0x45, 0xF8,
            0xF2, 0x44, 0x0F, 0x11, 0x44, 0x24, 0x10,
            0x66, 0x48, 0x0F, 0x6E, 0xC0,
            0x66, 0x48, 0x0F, 0x7E, 0xC0,
            0xF2, 0x0F, 0x58, 0xC1,
            0xF2, 0x0F, 0x5C, 0xC1,
            0xF2, 0x0F, 0x59, 0xC1,
            0xF2, 0x0F, 0x5E, 0xC1,
            0x66, 0x0F, 0x2E, 0xC1,
            0xF2, 0x48, 0x0F, 0x2A, 0xC0,
            0xF2, 0x48, 0x0F, 0x2C, 0xC0
        )
        assertContentEquals(expected, asm.toByteArray())
    }

    @Test
    fun encodesCallRegAndForwardBackwardRelocations() {
        val asm = X86_64Assembler()
        val loop = asm.createLabel("loop")
        val done = asm.createLabel("done")

        asm.bind(loop)                               // 0
        asm.cmpRegImm32(X86_64Register.RCX, 0)       // 4 bytes (0..3)
        asm.jcc(X86_64Condition.E, done)             // 6 bytes (4..9), end=10
        asm.callReg(X86_64Register.RAX)              // 2 bytes (10..11)
        asm.callReg(X86_64Register.R12)              // 3 bytes (12..14)
        asm.nop()                                    // 1 byte (15)
        asm.jmp(loop)                                // 5 bytes (16..20), end=21, target=0 -> -21 (0xFFFFFFEB)
        asm.bind(done)                               // 21 -> jcc disp = 21 - 10 = 11 (0x0B)
        asm.ret()                                    // 21

        val expected = bytesOf(
            0x48, 0x83, 0xF9, 0x00,
            0x0F, 0x84, 0x0B, 0x00, 0x00, 0x00,
            0xFF, 0xD0,
            0x41, 0xFF, 0xD4,
            0x90,
            0xE9, 0xEB, 0xFF, 0xFF, 0xFF,
            0xC3
        )
        assertContentEquals(expected, asm.toByteArray())
        assertEquals(22, expected.size)
    }

    @Test
    fun throwsOnUnresolvedLabel() {
        val asm = X86_64Assembler()
        val missing = asm.createLabel("missing")
        asm.jmp(missing)
        assertFailsWith<IllegalStateException> {
            asm.toByteArray()
        }
    }

    @Test
    fun encodesWave2NarrowSignExtendsF32ConvertsAndMemoryImmOps() {
        val asm = X86_64Assembler()
        asm.movsxByteToReg(X86_64Register.RAX, X86_64Register.RSI)
        asm.movsxWordToReg(X86_64Register.R8, X86_64Register.RCX)
        asm.movsxd(X86_64Register.RAX, X86_64Register.RAX)
        asm.andRegImm32(X86_64Register.RAX, 0xFF)
        asm.cvtsd2ss(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM1)
        asm.cvtss2sd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM0)
        asm.movStoreImm32Disp(X86_64Register.R12, 32, 7)
        asm.incMemDisp(X86_64Register.RCX, 0)

        val expected = bytesOf(
            0x48, 0x0F, 0xBE, 0xC6,
            0x4C, 0x0F, 0xBF, 0xC1,
            0x48, 0x63, 0xC0,
            0x48, 0x81, 0xE0, 0xFF, 0x00, 0x00, 0x00,
            0xF2, 0x0F, 0x5A, 0xC1,
            0xF3, 0x0F, 0x5A, 0xC0,
            0x49, 0xC7, 0x44, 0x24, 0x20, 0x07, 0x00, 0x00, 0x00,
            0x48, 0xFF, 0x01
        )
        assertContentEquals(expected, asm.toByteArray())
    }
}

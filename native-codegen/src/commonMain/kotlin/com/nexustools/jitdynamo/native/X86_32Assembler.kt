package com.nexustools.jitdynamo.native

/**
 * Pure-Kotlin IA-32 (32-bit x86 + SSE2) machine-code assembler emitting ModR/M, SIB,
 * displacement, immediate, scalar SSE2 double, and PC-relative branch encodings into [NativeCodeBuffer].
 */
internal class X86_32Assembler(val buffer: NativeCodeBuffer = NativeCodeBuffer()) {

    fun createLabel(name: String? = null): NativeLabel = buffer.createLabel(name)

    fun bind(label: NativeLabel) {
        buffer.bind(label)
    }

    fun toByteArray(): ByteArray = buffer.toByteArray()

    fun push(reg: X86_32Register) {
        buffer.emit8(0x50 + reg.code)
    }

    fun pop(reg: X86_32Register) {
        buffer.emit8(0x58 + reg.code)
    }

    fun movRegReg(dst: X86_32Register, src: X86_32Register) {
        buffer.emit8(0x89)
        emitModRm(3, src.code, dst.code)
    }

    fun movImm32(dst: X86_32Register, imm: Int) {
        buffer.emit8(0xB8 + dst.code)
        buffer.emit32LE(imm)
    }

    fun movLoadDisp(dst: X86_32Register, base: X86_32Register, disp: Int = 0) {
        buffer.emit8(0x8B)
        emitModRmDisp(dst.code, base, disp)
    }

    fun movStoreDisp(base: X86_32Register, disp: Int, src: X86_32Register) {
        buffer.emit8(0x89)
        emitModRmDisp(src.code, base, disp)
    }

    fun movStoreImm32Disp(base: X86_32Register, disp: Int, imm: Int) {
        buffer.emit8(0xC7)
        emitModRmDisp(0, base, disp)
        buffer.emit32LE(imm)
    }

    fun movLoadIndexed(
        dst: X86_32Register,
        base: X86_32Register,
        index: X86_32Register,
        disp: Int = 0,
        scaleShift: Int = 2
    ) {
        require(index != X86_32Register.ESP) { "ESP cannot be used as SIB index register" }
        require(scaleShift in 0..3) { "SIB scaleShift must be 0..3 (was $scaleShift)" }
        buffer.emit8(0x8B)
        emitModRmIndexed(dst.code, base, index, scaleShift, disp)
    }

    fun movStoreIndexed(
        base: X86_32Register,
        index: X86_32Register,
        src: X86_32Register,
        disp: Int = 0,
        scaleShift: Int = 2
    ) {
        require(index != X86_32Register.ESP) { "ESP cannot be used as SIB index register" }
        require(scaleShift in 0..3) { "SIB scaleShift must be 0..3 (was $scaleShift)" }
        buffer.emit8(0x89)
        emitModRmIndexed(src.code, base, index, scaleShift, disp)
    }

    fun movLoadByteIndexed(
        dst: X86_32Register,
        base: X86_32Register,
        index: X86_32Register,
        disp: Int = 0,
        scaleShift: Int = 0
    ) {
        require(index != X86_32Register.ESP) { "ESP cannot be used as SIB index register" }
        require(scaleShift in 0..3) { "SIB scaleShift must be 0..3 (was $scaleShift)" }
        buffer.emit8(0x0F)
        buffer.emit8(0xB6)
        emitModRmIndexed(dst.code, base, index, scaleShift, disp)
    }

    fun movStoreByteIndexed(
        base: X86_32Register,
        index: X86_32Register,
        src: X86_32Register,
        disp: Int = 0,
        scaleShift: Int = 0
    ) {
        require(src.hasLowByteEncoding) { "IA-32 8-bit store requires EAX/ECX/EDX/EBX (was $src)" }
        require(index != X86_32Register.ESP) { "ESP cannot be used as SIB index register" }
        require(scaleShift in 0..3) { "SIB scaleShift must be 0..3 (was $scaleShift)" }
        buffer.emit8(0x88)
        emitModRmIndexed(src.code, base, index, scaleShift, disp)
    }

    fun leaDisp(dst: X86_32Register, base: X86_32Register, disp: Int) {
        buffer.emit8(0x8D)
        emitModRmDisp(dst.code, base, disp)
    }

    fun addRegReg(dst: X86_32Register, src: X86_32Register) {
        buffer.emit8(0x01)
        emitModRm(3, src.code, dst.code)
    }

    fun adcRegReg(dst: X86_32Register, src: X86_32Register) {
        buffer.emit8(0x11)
        emitModRm(3, src.code, dst.code)
    }

    fun addRegImm32(dst: X86_32Register, imm: Int) {
        if (imm in Byte.MIN_VALUE..Byte.MAX_VALUE) {
            buffer.emit8(0x83)
            emitModRm(3, 0, dst.code)
            buffer.emit8(imm)
        } else {
            buffer.emit8(0x81)
            emitModRm(3, 0, dst.code)
            buffer.emit32LE(imm)
        }
    }

    fun adcRegImm32(dst: X86_32Register, imm: Int) {
        if (imm in Byte.MIN_VALUE..Byte.MAX_VALUE) {
            buffer.emit8(0x83)
            emitModRm(3, 2, dst.code)
            buffer.emit8(imm)
        } else {
            buffer.emit8(0x81)
            emitModRm(3, 2, dst.code)
            buffer.emit32LE(imm)
        }
    }

    fun subRegReg(dst: X86_32Register, src: X86_32Register) {
        buffer.emit8(0x29)
        emitModRm(3, src.code, dst.code)
    }

    fun sbbRegReg(dst: X86_32Register, src: X86_32Register) {
        buffer.emit8(0x19)
        emitModRm(3, src.code, dst.code)
    }

    fun subRegImm32(dst: X86_32Register, imm: Int) {
        if (imm in Byte.MIN_VALUE..Byte.MAX_VALUE) {
            buffer.emit8(0x83)
            emitModRm(3, 5, dst.code)
            buffer.emit8(imm)
        } else {
            buffer.emit8(0x81)
            emitModRm(3, 5, dst.code)
            buffer.emit32LE(imm)
        }
    }

    fun sbbRegImm32(dst: X86_32Register, imm: Int) {
        if (imm in Byte.MIN_VALUE..Byte.MAX_VALUE) {
            buffer.emit8(0x83)
            emitModRm(3, 3, dst.code)
            buffer.emit8(imm)
        } else {
            buffer.emit8(0x81)
            emitModRm(3, 3, dst.code)
            buffer.emit32LE(imm)
        }
    }

    fun imulRegReg(dst: X86_32Register, src: X86_32Register) {
        buffer.emit8(0x0F)
        buffer.emit8(0xAF)
        emitModRm(3, dst.code, src.code)
    }

    fun mulUnsignedEax(src: X86_32Register) {
        buffer.emit8(0xF7)
        emitModRm(3, 4, src.code)
    }

    fun cdq() {
        buffer.emit8(0x99)
    }

    fun idivReg(divisor: X86_32Register) {
        buffer.emit8(0xF7)
        emitModRm(3, 7, divisor.code)
    }

    fun negReg(dst: X86_32Register) {
        buffer.emit8(0xF7)
        emitModRm(3, 3, dst.code)
    }

    fun notReg(dst: X86_32Register) {
        buffer.emit8(0xF7)
        emitModRm(3, 2, dst.code)
    }

    fun andRegReg(dst: X86_32Register, src: X86_32Register) {
        buffer.emit8(0x21)
        emitModRm(3, src.code, dst.code)
    }

    fun andRegImm32(dst: X86_32Register, imm: Int) {
        if (imm in Byte.MIN_VALUE..Byte.MAX_VALUE) {
            buffer.emit8(0x83)
            emitModRm(3, 4, dst.code)
            buffer.emit8(imm)
        } else {
            buffer.emit8(0x81)
            emitModRm(3, 4, dst.code)
            buffer.emit32LE(imm)
        }
    }

    fun orRegReg(dst: X86_32Register, src: X86_32Register) {
        buffer.emit8(0x09)
        emitModRm(3, src.code, dst.code)
    }

    fun orRegImm32(dst: X86_32Register, imm: Int) {
        if (imm in Byte.MIN_VALUE..Byte.MAX_VALUE) {
            buffer.emit8(0x83)
            emitModRm(3, 1, dst.code)
            buffer.emit8(imm)
        } else {
            buffer.emit8(0x81)
            emitModRm(3, 1, dst.code)
            buffer.emit32LE(imm)
        }
    }

    fun xorRegReg(dst: X86_32Register, src: X86_32Register) {
        buffer.emit8(0x31)
        emitModRm(3, src.code, dst.code)
    }

    fun xorRegImm32(dst: X86_32Register, imm: Int) {
        if (imm in Byte.MIN_VALUE..Byte.MAX_VALUE) {
            buffer.emit8(0x83)
            emitModRm(3, 6, dst.code)
            buffer.emit8(imm)
        } else {
            buffer.emit8(0x81)
            emitModRm(3, 6, dst.code)
            buffer.emit32LE(imm)
        }
    }

    fun shlCl(dst: X86_32Register) {
        buffer.emit8(0xD3)
        emitModRm(3, 4, dst.code)
    }

    fun shrCl(dst: X86_32Register) {
        buffer.emit8(0xD3)
        emitModRm(3, 5, dst.code)
    }

    fun sarCl(dst: X86_32Register) {
        buffer.emit8(0xD3)
        emitModRm(3, 7, dst.code)
    }

    fun shlImm(dst: X86_32Register, imm8: Int) {
        buffer.emit8(0xC1)
        emitModRm(3, 4, dst.code)
        buffer.emit8(imm8 and 0x1F)
    }

    fun shrImm(dst: X86_32Register, imm8: Int) {
        buffer.emit8(0xC1)
        emitModRm(3, 5, dst.code)
        buffer.emit8(imm8 and 0x1F)
    }

    fun sarImm(dst: X86_32Register, imm8: Int) {
        buffer.emit8(0xC1)
        emitModRm(3, 7, dst.code)
        buffer.emit8(imm8 and 0x1F)
    }

    fun shldCl(dst: X86_32Register, src: X86_32Register) {
        buffer.emit8(0x0F)
        buffer.emit8(0xA5)
        emitModRm(3, src.code, dst.code)
    }

    fun shrdCl(dst: X86_32Register, src: X86_32Register) {
        buffer.emit8(0x0F)
        buffer.emit8(0xAD)
        emitModRm(3, src.code, dst.code)
    }

    fun cmpRegReg(lhs: X86_32Register, rhs: X86_32Register) {
        buffer.emit8(0x39)
        emitModRm(3, rhs.code, lhs.code)
    }

    fun cmpRegImm32(lhs: X86_32Register, imm: Int) {
        if (imm in Byte.MIN_VALUE..Byte.MAX_VALUE) {
            buffer.emit8(0x83)
            emitModRm(3, 7, lhs.code)
            buffer.emit8(imm)
        } else {
            buffer.emit8(0x81)
            emitModRm(3, 7, lhs.code)
            buffer.emit32LE(imm)
        }
    }

    fun testRegReg(lhs: X86_32Register, rhs: X86_32Register) {
        buffer.emit8(0x85)
        emitModRm(3, rhs.code, lhs.code)
    }

    fun setcc(cond: X86_32Condition, dst: X86_32Register) {
        require(dst.hasLowByteEncoding) { "IA-32 setcc requires EAX/ECX/EDX/EBX (was $dst)" }
        buffer.emit8(0x0F)
        buffer.emit8(0x90 + cond.code)
        emitModRm(3, 0, dst.code)
    }

    fun movzxByteToReg(dst: X86_32Register, src: X86_32Register) {
        require(src.hasLowByteEncoding) { "IA-32 movzx byte src requires EAX/ECX/EDX/EBX (was $src)" }
        buffer.emit8(0x0F)
        buffer.emit8(0xB6)
        emitModRm(3, dst.code, src.code)
    }

    fun movsxByteToReg(dst: X86_32Register, src: X86_32Register) {
        require(src.hasLowByteEncoding) { "IA-32 movsx byte src requires EAX/ECX/EDX/EBX (was $src)" }
        buffer.emit8(0x0F)
        buffer.emit8(0xBE)
        emitModRm(3, dst.code, src.code)
    }

    fun movsxWordToReg(dst: X86_32Register, src: X86_32Register) {
        buffer.emit8(0x0F)
        buffer.emit8(0xBF)
        emitModRm(3, dst.code, src.code)
    }

    fun jmp(label: NativeLabel) {
        buffer.emit8(0xE9)
        val patchOffset = buffer.size
        buffer.emit32LE(0)
        buffer.addRelocation(patchOffset, label, NativeCodeBuffer.RelocationKind.X86Rel32)
    }

    fun jcc(cond: X86_32Condition, label: NativeLabel) {
        buffer.emit8(0x0F)
        buffer.emit8(0x80 + cond.code)
        val patchOffset = buffer.size
        buffer.emit32LE(0)
        buffer.addRelocation(patchOffset, label, NativeCodeBuffer.RelocationKind.X86Rel32)
    }

    fun callReg(reg: X86_32Register) {
        buffer.emit8(0xFF)
        emitModRm(3, 2, reg.code)
    }

    fun ret() {
        buffer.emit8(0xC3)
    }

    // ---- SSE2 scalar double (XMM0..XMM7) ----

    fun movsdRegReg(dst: X86_32XmmRegister, src: X86_32XmmRegister) {
        buffer.emit8(0xF2)
        buffer.emit8(0x0F)
        buffer.emit8(0x10)
        emitModRm(3, dst.code, src.code)
    }

    fun movsdLoadDisp(dst: X86_32XmmRegister, base: X86_32Register, disp: Int = 0) {
        buffer.emit8(0xF2)
        buffer.emit8(0x0F)
        buffer.emit8(0x10)
        emitModRmDisp(dst.code, base, disp)
    }

    fun movsdStoreDisp(base: X86_32Register, disp: Int, src: X86_32XmmRegister) {
        buffer.emit8(0xF2)
        buffer.emit8(0x0F)
        buffer.emit8(0x11)
        emitModRmDisp(src.code, base, disp)
    }

    fun movsdLoadIndexed(
        dst: X86_32XmmRegister,
        base: X86_32Register,
        index: X86_32Register,
        disp: Int = 0,
        scaleShift: Int = 3
    ) {
        require(index != X86_32Register.ESP) { "ESP cannot be used as SIB index register" }
        require(scaleShift in 0..3) { "SIB scaleShift must be 0..3 (was $scaleShift)" }
        buffer.emit8(0xF2)
        buffer.emit8(0x0F)
        buffer.emit8(0x10)
        emitModRmIndexed(dst.code, base, index, scaleShift, disp)
    }

    fun movsdStoreIndexed(
        base: X86_32Register,
        index: X86_32Register,
        src: X86_32XmmRegister,
        disp: Int = 0,
        scaleShift: Int = 3
    ) {
        require(index != X86_32Register.ESP) { "ESP cannot be used as SIB index register" }
        require(scaleShift in 0..3) { "SIB scaleShift must be 0..3 (was $scaleShift)" }
        buffer.emit8(0xF2)
        buffer.emit8(0x0F)
        buffer.emit8(0x11)
        emitModRmIndexed(src.code, base, index, scaleShift, disp)
    }

    fun addsd(dst: X86_32XmmRegister, src: X86_32XmmRegister) {
        emitSseSd(0x58, dst, src)
    }

    fun subsd(dst: X86_32XmmRegister, src: X86_32XmmRegister) {
        emitSseSd(0x5C, dst, src)
    }

    fun mulsd(dst: X86_32XmmRegister, src: X86_32XmmRegister) {
        emitSseSd(0x59, dst, src)
    }

    fun divsd(dst: X86_32XmmRegister, src: X86_32XmmRegister) {
        emitSseSd(0x5E, dst, src)
    }

    fun sqrtsd(dst: X86_32XmmRegister, src: X86_32XmmRegister) {
        emitSseSd(0x51, dst, src)
    }

    fun minsd(dst: X86_32XmmRegister, src: X86_32XmmRegister) {
        emitSseSd(0x5D, dst, src)
    }

    fun maxsd(dst: X86_32XmmRegister, src: X86_32XmmRegister) {
        emitSseSd(0x5F, dst, src)
    }

    fun ucomisd(lhs: X86_32XmmRegister, rhs: X86_32XmmRegister) {
        buffer.emit8(0x66)
        buffer.emit8(0x0F)
        buffer.emit8(0x2E)
        emitModRm(3, lhs.code, rhs.code)
    }

    fun cvtsi2sd(dstXmm: X86_32XmmRegister, srcGpr: X86_32Register) {
        buffer.emit8(0xF2)
        buffer.emit8(0x0F)
        buffer.emit8(0x2A)
        emitModRm(3, dstXmm.code, srcGpr.code)
    }

    fun cvttsd2si(dstGpr: X86_32Register, srcXmm: X86_32XmmRegister) {
        buffer.emit8(0xF2)
        buffer.emit8(0x0F)
        buffer.emit8(0x2C)
        emitModRm(3, dstGpr.code, srcXmm.code)
    }

    fun cvtsd2ss(dstXmm: X86_32XmmRegister, srcXmm: X86_32XmmRegister) {
        emitSseSd(0x5A, dstXmm, srcXmm)
    }

    fun cvtss2sd(dstXmm: X86_32XmmRegister, srcXmm: X86_32XmmRegister) {
        buffer.emit8(0xF3)
        buffer.emit8(0x0F)
        buffer.emit8(0x5A)
        emitModRm(3, dstXmm.code, srcXmm.code)
    }

    fun andpd(dst: X86_32XmmRegister, src: X86_32XmmRegister) {
        emitSsePd(0x54, dst, src)
    }

    fun orpd(dst: X86_32XmmRegister, src: X86_32XmmRegister) {
        emitSsePd(0x56, dst, src)
    }

    fun xorpd(dst: X86_32XmmRegister, src: X86_32XmmRegister) {
        emitSsePd(0x57, dst, src)
    }

    fun movqLoadDisp(dstXmm: X86_32XmmRegister, base: X86_32Register, disp: Int = 0) {
        buffer.emit8(0xF3)
        buffer.emit8(0x0F)
        buffer.emit8(0x7E)
        emitModRmDisp(dstXmm.code, base, disp)
    }

    fun movqStoreDisp(base: X86_32Register, disp: Int, srcXmm: X86_32XmmRegister) {
        buffer.emit8(0x66)
        buffer.emit8(0x0F)
        buffer.emit8(0xD6)
        emitModRmDisp(srcXmm.code, base, disp)
    }

    fun movdGprToXmm(dstXmm: X86_32XmmRegister, srcGpr: X86_32Register) {
        buffer.emit8(0x66)
        buffer.emit8(0x0F)
        buffer.emit8(0x6E)
        emitModRm(3, dstXmm.code, srcGpr.code)
    }

    fun movdXmmToGpr(dstGpr: X86_32Register, srcXmm: X86_32XmmRegister) {
        buffer.emit8(0x66)
        buffer.emit8(0x0F)
        buffer.emit8(0x7E)
        emitModRm(3, srcXmm.code, dstGpr.code)
    }

    /**
     * Stores x87 ST(0) as IEEE-754 64-bit double to `[base + disp]` and pops x87 stack.
     * Used solely to marshal C-ABI IA-32 `libm` `double` return values into SSE2 XMM registers.
     */
    fun fstpF64Disp(base: X86_32Register, disp: Int = 0) {
        buffer.emit8(0xDD)
        emitModRmDisp(3, base, disp)
    }

    private fun emitSseSd(opcode: Int, dst: X86_32XmmRegister, src: X86_32XmmRegister) {
        buffer.emit8(0xF2)
        buffer.emit8(0x0F)
        buffer.emit8(opcode)
        emitModRm(3, dst.code, src.code)
    }

    private fun emitSsePd(opcode: Int, dst: X86_32XmmRegister, src: X86_32XmmRegister) {
        buffer.emit8(0x66)
        buffer.emit8(0x0F)
        buffer.emit8(opcode)
        emitModRm(3, dst.code, src.code)
    }

    private fun emitModRm(mod: Int, regField: Int, rmField: Int) {
        buffer.emit8(((mod and 0x3) shl 6) or ((regField and 0x7) shl 3) or (rmField and 0x7))
    }

    private fun emitSib(scaleShift: Int, indexField: Int, baseField: Int) {
        buffer.emit8(((scaleShift and 0x3) shl 6) or ((indexField and 0x7) shl 3) or (baseField and 0x7))
    }

    private fun emitModRmDisp(regField: Int, base: X86_32Register, disp: Int) {
        val baseLow = base.code
        val needsSib = baseLow == 4 // ESP
        val mustForceDisp8 = baseLow == 5 && disp == 0 // EBP with mod=00 means disp32 absolute

        val mod = when {
            disp == 0 && !mustForceDisp8 -> 0
            disp in Byte.MIN_VALUE..Byte.MAX_VALUE -> 1
            else -> 2
        }

        emitModRm(mod, regField, if (needsSib) 4 else baseLow)
        if (needsSib) {
            emitSib(0, 4, baseLow)
        }
        when (mod) {
            1 -> buffer.emit8(disp)
            2 -> buffer.emit32LE(disp)
        }
    }

    private fun emitModRmIndexed(
        regField: Int,
        base: X86_32Register,
        index: X86_32Register,
        scaleShift: Int,
        disp: Int
    ) {
        val baseLow = base.code
        val mustForceDisp8 = baseLow == 5 && disp == 0
        val mod = when {
            disp == 0 && !mustForceDisp8 -> 0
            disp in Byte.MIN_VALUE..Byte.MAX_VALUE -> 1
            else -> 2
        }
        emitModRm(mod, regField, 4) // rm = 4 selects SIB
        emitSib(scaleShift, index.code, baseLow)
        when (mod) {
            1 -> buffer.emit8(disp)
            2 -> buffer.emit32LE(disp)
        }
    }
}

package com.nexustools.jitdynamo.native

/**
 * Pure-Kotlin x86_64 machine-code assembler emitting real REX, ModR/M, SIB, displacement,
 * immediate, and PC-relative branch encodings into a [NativeCodeBuffer].
 */
internal class X86_64Assembler(val buffer: NativeCodeBuffer = NativeCodeBuffer()) {

    fun createLabel(name: String? = null): NativeLabel = buffer.createLabel(name)

    fun bind(label: NativeLabel) {
        buffer.bind(label)
    }

    fun toByteArray(): ByteArray = buffer.toByteArray()

    fun push(reg: X86_64Register) {
        emitOptionalRex(w = 0, r = 0, x = 0, b = reg.extBit)
        buffer.emit8(0x50 + reg.low3)
    }

    fun pop(reg: X86_64Register) {
        emitOptionalRex(w = 0, r = 0, x = 0, b = reg.extBit)
        buffer.emit8(0x58 + reg.low3)
    }

    fun movRegReg(dst: X86_64Register, src: X86_64Register) {
        emitRex(w = 1, r = src.extBit, x = 0, b = dst.extBit)
        buffer.emit8(0x89)
        emitModRm(3, src.low3, dst.low3)
    }

    fun movImm64(dst: X86_64Register, imm: Long) {
        emitRex(w = 1, r = 0, x = 0, b = dst.extBit)
        buffer.emit8(0xB8 + dst.low3)
        buffer.emit64LE(imm)
    }

    fun movImm32(dst: X86_64Register, imm: Int) {
        emitOptionalRex(w = 0, r = 0, x = 0, b = dst.extBit)
        buffer.emit8(0xB8 + dst.low3)
        buffer.emit32LE(imm)
    }

    fun movLoadDisp(dst: X86_64Register, base: X86_64Register, disp: Int = 0) {
        emitRex(w = 1, r = dst.extBit, x = 0, b = base.extBit)
        buffer.emit8(0x8B)
        emitModRmDisp(dst.low3, base, disp)
    }

    fun movStoreDisp(base: X86_64Register, disp: Int, src: X86_64Register) {
        emitRex(w = 1, r = src.extBit, x = 0, b = base.extBit)
        buffer.emit8(0x89)
        emitModRmDisp(src.low3, base, disp)
    }

    fun movStoreImm32Disp(base: X86_64Register, disp: Int, imm: Int) {
        emitRex(w = 1, r = 0, x = 0, b = base.extBit)
        buffer.emit8(0xC7)
        emitModRmDisp(0, base, disp)
        buffer.emit32LE(imm)
    }

    fun incMemDisp(base: X86_64Register, disp: Int = 0) {
        emitRex(w = 1, r = 0, x = 0, b = base.extBit)
        buffer.emit8(0xFF)
        emitModRmDisp(0, base, disp)
    }

    fun movLoadIndexed(
        dst: X86_64Register,
        base: X86_64Register,
        index: X86_64Register,
        disp: Int = 0,
        scaleShift: Int = 3
    ) {
        require(index != X86_64Register.RSP) { "RSP cannot be used as SIB index register" }
        require(scaleShift in 0..3) { "SIB scaleShift must be 0..3 (was $scaleShift)" }
        emitRex(w = 1, r = dst.extBit, x = index.extBit, b = base.extBit)
        buffer.emit8(0x8B)
        emitModRmIndexed(dst.low3, base, index, scaleShift = scaleShift, disp = disp)
    }

    fun movStoreIndexed(
        base: X86_64Register,
        index: X86_64Register,
        src: X86_64Register,
        disp: Int = 0,
        scaleShift: Int = 3
    ) {
        require(index != X86_64Register.RSP) { "RSP cannot be used as SIB index register" }
        require(scaleShift in 0..3) { "SIB scaleShift must be 0..3 (was $scaleShift)" }
        emitRex(w = 1, r = src.extBit, x = index.extBit, b = base.extBit)
        buffer.emit8(0x89)
        emitModRmIndexed(src.low3, base, index, scaleShift = scaleShift, disp = disp)
    }

    fun movI32LoadIndexed(
        dst: X86_64Register,
        base: X86_64Register,
        index: X86_64Register,
        disp: Int = 0,
        scaleShift: Int = 2
    ) {
        require(index != X86_64Register.RSP) { "RSP cannot be used as SIB index register" }
        require(scaleShift in 0..3) { "SIB scaleShift must be 0..3 (was $scaleShift)" }
        emitOptionalRex(w = 0, r = dst.extBit, x = index.extBit, b = base.extBit)
        buffer.emit8(0x8B)
        emitModRmIndexed(dst.low3, base, index, scaleShift = scaleShift, disp = disp)
    }

    fun movsxdLoadIndexed(
        dst: X86_64Register,
        base: X86_64Register,
        index: X86_64Register,
        disp: Int = 0,
        scaleShift: Int = 2
    ) {
        require(index != X86_64Register.RSP) { "RSP cannot be used as SIB index register" }
        require(scaleShift in 0..3) { "SIB scaleShift must be 0..3 (was $scaleShift)" }
        emitRex(w = 1, r = dst.extBit, x = index.extBit, b = base.extBit)
        buffer.emit8(0x63)
        emitModRmIndexed(dst.low3, base, index, scaleShift = scaleShift, disp = disp)
    }

    fun movI32StoreIndexed(
        base: X86_64Register,
        index: X86_64Register,
        src: X86_64Register,
        disp: Int = 0,
        scaleShift: Int = 2
    ) {
        require(index != X86_64Register.RSP) { "RSP cannot be used as SIB index register" }
        require(scaleShift in 0..3) { "SIB scaleShift must be 0..3 (was $scaleShift)" }
        emitOptionalRex(w = 0, r = src.extBit, x = index.extBit, b = base.extBit)
        buffer.emit8(0x89)
        emitModRmIndexed(src.low3, base, index, scaleShift = scaleShift, disp = disp)
    }

    fun movzxU8LoadIndexed(
        dst: X86_64Register,
        base: X86_64Register,
        index: X86_64Register,
        disp: Int = 0
    ) {
        require(index != X86_64Register.RSP) { "RSP cannot be used as SIB index register" }
        emitOptionalRex(w = 0, r = dst.extBit, x = index.extBit, b = base.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0xB6)
        emitModRmIndexed(dst.low3, base, index, scaleShift = 0, disp = disp)
    }

    fun movU8StoreIndexed(
        base: X86_64Register,
        index: X86_64Register,
        src: X86_64Register,
        disp: Int = 0
    ) {
        require(index != X86_64Register.RSP) { "RSP cannot be used as SIB index register" }
        if (src.code >= 4 || index.extBit != 0 || base.extBit != 0) {
            emitRex(w = 0, r = src.extBit, x = index.extBit, b = base.extBit)
        }
        buffer.emit8(0x88)
        emitModRmIndexed(src.low3, base, index, scaleShift = 0, disp = disp)
    }

    fun leaDisp(dst: X86_64Register, base: X86_64Register, disp: Int = 0) {
        emitRex(w = 1, r = dst.extBit, x = 0, b = base.extBit)
        buffer.emit8(0x8D)
        emitModRmDisp(dst.low3, base, disp)
    }

    fun addRegReg(dst: X86_64Register, src: X86_64Register) {
        emitAluRegReg(0x01, dst, src)
    }

    fun addRegImm32(dst: X86_64Register, imm: Int) {
        emitAluRegImm32(subOpcode = 0, dst = dst, imm = imm)
    }

    fun subRegReg(dst: X86_64Register, src: X86_64Register) {
        emitAluRegReg(0x29, dst, src)
    }

    fun subRegImm32(dst: X86_64Register, imm: Int) {
        emitAluRegImm32(subOpcode = 5, dst = dst, imm = imm)
    }

    fun imulRegReg(dst: X86_64Register, src: X86_64Register) {
        emitRex(w = 1, r = dst.extBit, x = 0, b = src.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0xAF)
        emitModRm(3, dst.low3, src.low3)
    }

    fun cqo() {
        emitRex(w = 1, r = 0, x = 0, b = 0)
        buffer.emit8(0x99)
    }

    fun idivReg(divisor: X86_64Register) {
        emitRex(w = 1, r = 0, x = 0, b = divisor.extBit)
        buffer.emit8(0xF7)
        emitModRm(3, 7, divisor.low3)
    }

    fun negReg(reg: X86_64Register) {
        emitRex(w = 1, r = 0, x = 0, b = reg.extBit)
        buffer.emit8(0xF7)
        emitModRm(3, 3, reg.low3)
    }

    fun andRegReg(dst: X86_64Register, src: X86_64Register) {
        emitAluRegReg(0x21, dst, src)
    }

    fun andRegImm32(dst: X86_64Register, imm: Int) {
        emitAluRegImm32(subOpcode = 4, dst = dst, imm = imm)
    }

    fun orRegReg(dst: X86_64Register, src: X86_64Register) {
        emitAluRegReg(0x09, dst, src)
    }

    fun xorRegReg(dst: X86_64Register, src: X86_64Register) {
        emitAluRegReg(0x31, dst, src)
    }

    fun shlCl(reg: X86_64Register) {
        emitShiftCl(subOpcode = 4, reg = reg)
    }

    fun shrCl(reg: X86_64Register) {
        emitShiftCl(subOpcode = 5, reg = reg)
    }

    fun sarCl(reg: X86_64Register) {
        emitShiftCl(subOpcode = 7, reg = reg)
    }

    fun shlRegImm8(reg: X86_64Register, imm: Int) {
        emitShiftImm8(subOpcode = 4, reg = reg, imm = imm, w = 1)
    }

    fun shrRegImm8(reg: X86_64Register, imm: Int) {
        emitShiftImm8(subOpcode = 5, reg = reg, imm = imm, w = 1)
    }

    fun imulRegImm32(dst: X86_64Register, src: X86_64Register, imm: Int) {
        emitRex(w = 1, r = dst.extBit, x = 0, b = src.extBit)
        if (imm in -128..127) {
            buffer.emit8(0x6B)
            emitModRm(3, dst.low3, src.low3)
            buffer.emit8(imm)
        } else {
            buffer.emit8(0x69)
            emitModRm(3, dst.low3, src.low3)
            buffer.emit32LE(imm)
        }
    }

    fun add32(dst: X86_64Register, src: X86_64Register) {
        emitAlu32RegReg(0x01, dst, src)
    }

    fun sub32(dst: X86_64Register, src: X86_64Register) {
        emitAlu32RegReg(0x29, dst, src)
    }

    fun imul32(dst: X86_64Register, src: X86_64Register) {
        emitOptionalRex(w = 0, r = dst.extBit, x = 0, b = src.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0xAF)
        emitModRm(3, dst.low3, src.low3)
    }

    fun cdq() {
        buffer.emit8(0x99)
    }

    fun idiv32(divisor: X86_64Register) {
        emitOptionalRex(w = 0, r = 0, x = 0, b = divisor.extBit)
        buffer.emit8(0xF7)
        emitModRm(3, 7, divisor.low3)
    }

    fun neg32(reg: X86_64Register) {
        emitOptionalRex(w = 0, r = 0, x = 0, b = reg.extBit)
        buffer.emit8(0xF7)
        emitModRm(3, 3, reg.low3)
    }

    fun and32(dst: X86_64Register, src: X86_64Register) {
        emitAlu32RegReg(0x21, dst, src)
    }

    fun or32(dst: X86_64Register, src: X86_64Register) {
        emitAlu32RegReg(0x09, dst, src)
    }

    fun xor32(dst: X86_64Register, src: X86_64Register) {
        emitAlu32RegReg(0x31, dst, src)
    }

    fun shl32(reg: X86_64Register) {
        emitShiftCl32(subOpcode = 4, reg = reg)
    }

    fun shr32(reg: X86_64Register) {
        emitShiftCl32(subOpcode = 5, reg = reg)
    }

    fun sar32(reg: X86_64Register) {
        emitShiftCl32(subOpcode = 7, reg = reg)
    }

    fun cmp32(lhs: X86_64Register, rhs: X86_64Register) {
        emitAlu32RegReg(0x39, lhs, rhs)
    }

    fun cmp32Imm(lhs: X86_64Register, imm: Int) {
        emitOptionalRex(w = 0, r = 0, x = 0, b = lhs.extBit)
        if (imm in -128..127) {
            buffer.emit8(0x83)
            emitModRm(3, 7, lhs.low3)
            buffer.emit8(imm)
        } else {
            buffer.emit8(0x81)
            emitModRm(3, 7, lhs.low3)
            buffer.emit32LE(imm)
        }
    }

    fun test32(lhs: X86_64Register, rhs: X86_64Register) {
        emitAlu32RegReg(0x85, lhs, rhs)
    }

    fun cmovcc(cond: X86_64Condition, dst: X86_64Register, src: X86_64Register) {
        emitRex(w = 1, r = dst.extBit, x = 0, b = src.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0x40 + cond.code)
        emitModRm(3, dst.low3, src.low3)
    }

    fun cmovcc32(cond: X86_64Condition, dst: X86_64Register, src: X86_64Register) {
        emitOptionalRex(w = 0, r = dst.extBit, x = 0, b = src.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0x40 + cond.code)
        emitModRm(3, dst.low3, src.low3)
    }

    fun cmpRegReg(lhs: X86_64Register, rhs: X86_64Register) {
        emitAluRegReg(0x39, lhs, rhs)
    }

    fun cmpRegImm32(lhs: X86_64Register, imm: Int) {
        emitAluRegImm32(subOpcode = 7, dst = lhs, imm = imm)
    }

    fun testRegReg(lhs: X86_64Register, rhs: X86_64Register) {
        emitAluRegReg(0x85, lhs, rhs)
    }

    fun setcc(cond: X86_64Condition, dst: X86_64Register) {
        // SPL/BPL/SIL/DIL require an explicit REX prefix so ModRM doesn't select AH/CH/DH/BH.
        if (dst.code >= 4) {
            emitRex(w = 0, r = 0, x = 0, b = dst.extBit)
        }
        buffer.emit8(0x0F)
        buffer.emit8(0x90 + cond.code)
        emitModRm(3, 0, dst.low3)
    }

    fun movzxByteToReg(dst: X86_64Register, src: X86_64Register) {
        emitRex(w = 1, r = dst.extBit, x = 0, b = src.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0xB6)
        emitModRm(3, dst.low3, src.low3)
    }

    fun movsxByteToReg(dst: X86_64Register, src: X86_64Register) {
        emitRex(w = 1, r = dst.extBit, x = 0, b = src.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0xBE)
        emitModRm(3, dst.low3, src.low3)
    }

    fun movsxWordToReg(dst: X86_64Register, src: X86_64Register) {
        emitRex(w = 1, r = dst.extBit, x = 0, b = src.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0xBF)
        emitModRm(3, dst.low3, src.low3)
    }

    fun movsxd(dst: X86_64Register, src: X86_64Register) {
        emitRex(w = 1, r = dst.extBit, x = 0, b = src.extBit)
        buffer.emit8(0x63)
        emitModRm(3, dst.low3, src.low3)
    }

    fun movsdRegReg(dst: X86_64XmmRegister, src: X86_64XmmRegister) {
        buffer.emit8(0xF2)
        emitOptionalRex(w = 0, r = dst.extBit, x = 0, b = src.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0x10)
        emitModRm(3, dst.low3, src.low3)
    }

    fun movsdLoadDisp(dst: X86_64XmmRegister, base: X86_64Register, disp: Int = 0) {
        buffer.emit8(0xF2)
        emitOptionalRex(w = 0, r = dst.extBit, x = 0, b = base.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0x10)
        emitModRmDisp(dst.low3, base, disp)
    }

    fun movsdStoreDisp(base: X86_64Register, disp: Int, src: X86_64XmmRegister) {
        buffer.emit8(0xF2)
        emitOptionalRex(w = 0, r = src.extBit, x = 0, b = base.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0x11)
        emitModRmDisp(src.low3, base, disp)
    }

    fun movsdLoadIndexed(
        dst: X86_64XmmRegister,
        base: X86_64Register,
        index: X86_64Register,
        disp: Int = 0,
        scaleShift: Int = 3
    ) {
        require(index != X86_64Register.RSP) { "RSP cannot be used as SIB index register" }
        require(scaleShift in 0..3) { "SIB scaleShift must be 0..3 (was $scaleShift)" }
        buffer.emit8(0xF2)
        emitOptionalRex(w = 0, r = dst.extBit, x = index.extBit, b = base.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0x10)
        emitModRmIndexed(dst.low3, base, index, scaleShift = scaleShift, disp = disp)
    }

    fun movsdStoreIndexed(
        base: X86_64Register,
        index: X86_64Register,
        src: X86_64XmmRegister,
        disp: Int = 0,
        scaleShift: Int = 3
    ) {
        require(index != X86_64Register.RSP) { "RSP cannot be used as SIB index register" }
        require(scaleShift in 0..3) { "SIB scaleShift must be 0..3 (was $scaleShift)" }
        buffer.emit8(0xF2)
        emitOptionalRex(w = 0, r = src.extBit, x = index.extBit, b = base.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0x11)
        emitModRmIndexed(src.low3, base, index, scaleShift = scaleShift, disp = disp)
    }

    fun movqGprToXmm(dst: X86_64XmmRegister, src: X86_64Register) {
        buffer.emit8(0x66)
        emitRex(w = 1, r = dst.extBit, x = 0, b = src.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0x6E)
        emitModRm(3, dst.low3, src.low3)
    }

    fun movqXmmToGpr(dst: X86_64Register, src: X86_64XmmRegister) {
        buffer.emit8(0x66)
        emitRex(w = 1, r = src.extBit, x = 0, b = dst.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0x7E)
        emitModRm(3, src.low3, dst.low3)
    }

    fun addsd(dst: X86_64XmmRegister, src: X86_64XmmRegister) {
        emitSseSdOp(0x58, dst, src)
    }

    fun subsd(dst: X86_64XmmRegister, src: X86_64XmmRegister) {
        emitSseSdOp(0x5C, dst, src)
    }

    fun mulsd(dst: X86_64XmmRegister, src: X86_64XmmRegister) {
        emitSseSdOp(0x59, dst, src)
    }

    fun divsd(dst: X86_64XmmRegister, src: X86_64XmmRegister) {
        emitSseSdOp(0x5E, dst, src)
    }

    fun sqrtsd(dst: X86_64XmmRegister, src: X86_64XmmRegister) {
        emitSseSdOp(0x51, dst, src)
    }

    fun minsd(dst: X86_64XmmRegister, src: X86_64XmmRegister) {
        emitSseSdOp(0x5D, dst, src)
    }

    fun maxsd(dst: X86_64XmmRegister, src: X86_64XmmRegister) {
        emitSseSdOp(0x5F, dst, src)
    }

    fun roundsd(dst: X86_64XmmRegister, src: X86_64XmmRegister, mode: Int) {
        buffer.emit8(0x66)
        emitOptionalRex(w = 0, r = dst.extBit, x = 0, b = src.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0x3A)
        buffer.emit8(0x0B)
        emitModRm(3, dst.low3, src.low3)
        buffer.emit8(mode and 0xFF)
    }

    fun andpd(dst: X86_64XmmRegister, src: X86_64XmmRegister) {
        emitSsePdOp(0x54, dst, src)
    }

    fun andnpd(dst: X86_64XmmRegister, src: X86_64XmmRegister) {
        emitSsePdOp(0x55, dst, src)
    }

    fun orpd(dst: X86_64XmmRegister, src: X86_64XmmRegister) {
        emitSsePdOp(0x56, dst, src)
    }

    fun xorpd(dst: X86_64XmmRegister, src: X86_64XmmRegister) {
        emitSsePdOp(0x57, dst, src)
    }

    fun andpdLoadDisp(dst: X86_64XmmRegister, base: X86_64Register, disp: Int = 0) {
        emitSsePdDisp(0x54, dst, base, disp)
    }

    fun xorpdLoadDisp(dst: X86_64XmmRegister, base: X86_64Register, disp: Int = 0) {
        emitSsePdDisp(0x57, dst, base, disp)
    }

    fun andpdLoadRip(dst: X86_64XmmRegister, label: NativeLabel) {
        emitSsePdRip(0x54, dst, label)
    }

    fun xorpdLoadRip(dst: X86_64XmmRegister, label: NativeLabel) {
        emitSsePdRip(0x57, dst, label)
    }

    fun cvtsi2sd32(dst: X86_64XmmRegister, src: X86_64Register) {
        buffer.emit8(0xF2)
        emitOptionalRex(w = 0, r = dst.extBit, x = 0, b = src.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0x2A)
        emitModRm(3, dst.low3, src.low3)
    }

    fun cvttsd2si32(dst: X86_64Register, src: X86_64XmmRegister) {
        buffer.emit8(0xF2)
        emitOptionalRex(w = 0, r = dst.extBit, x = 0, b = src.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0x2C)
        emitModRm(3, dst.low3, src.low3)
    }

    fun ucomisd(lhs: X86_64XmmRegister, rhs: X86_64XmmRegister) {
        buffer.emit8(0x66)
        emitOptionalRex(w = 0, r = lhs.extBit, x = 0, b = rhs.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0x2E)
        emitModRm(3, lhs.low3, rhs.low3)
    }

    fun cvtsi2sd(dst: X86_64XmmRegister, src: X86_64Register) {
        buffer.emit8(0xF2)
        emitRex(w = 1, r = dst.extBit, x = 0, b = src.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0x2A)
        emitModRm(3, dst.low3, src.low3)
    }

    fun cvttsd2si(dst: X86_64Register, src: X86_64XmmRegister) {
        buffer.emit8(0xF2)
        emitRex(w = 1, r = dst.extBit, x = 0, b = src.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0x2C)
        emitModRm(3, dst.low3, src.low3)
    }

    fun cvtsd2ss(dst: X86_64XmmRegister, src: X86_64XmmRegister) {
        emitSseSdOp(0x5A, dst, src)
    }

    fun cvtss2sd(dst: X86_64XmmRegister, src: X86_64XmmRegister) {
        buffer.emit8(0xF3)
        emitOptionalRex(w = 0, r = dst.extBit, x = 0, b = src.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(0x5A)
        emitModRm(3, dst.low3, src.low3)
    }

    fun jmp(label: NativeLabel) {
        buffer.emit8(0xE9)
        val patchOffset = buffer.size
        buffer.emit32LE(0)
        buffer.addRelocation(patchOffset, label, NativeCodeBuffer.RelocationKind.X86Rel32)
    }

    fun jcc(cond: X86_64Condition, label: NativeLabel) {
        buffer.emit8(0x0F)
        buffer.emit8(0x80 + cond.code)
        val patchOffset = buffer.size
        buffer.emit32LE(0)
        buffer.addRelocation(patchOffset, label, NativeCodeBuffer.RelocationKind.X86Rel32)
    }

    fun callReg(reg: X86_64Register) {
        emitOptionalRex(w = 0, r = 0, x = 0, b = reg.extBit)
        buffer.emit8(0xFF)
        emitModRm(3, 2, reg.low3)
    }

    fun ret() {
        buffer.emit8(0xC3)
    }

    fun nop() {
        buffer.emit8(0x90)
    }

    private fun emitAluRegReg(opcode: Int, dst: X86_64Register, src: X86_64Register) {
        emitRex(w = 1, r = src.extBit, x = 0, b = dst.extBit)
        buffer.emit8(opcode)
        emitModRm(3, src.low3, dst.low3)
    }

    private fun emitAlu32RegReg(opcode: Int, dst: X86_64Register, src: X86_64Register) {
        emitOptionalRex(w = 0, r = src.extBit, x = 0, b = dst.extBit)
        buffer.emit8(opcode)
        emitModRm(3, src.low3, dst.low3)
    }

    private fun emitAluRegImm32(subOpcode: Int, dst: X86_64Register, imm: Int) {
        emitRex(w = 1, r = 0, x = 0, b = dst.extBit)
        if (imm in -128..127) {
            buffer.emit8(0x83)
            emitModRm(3, subOpcode, dst.low3)
            buffer.emit8(imm)
        } else {
            buffer.emit8(0x81)
            emitModRm(3, subOpcode, dst.low3)
            buffer.emit32LE(imm)
        }
    }

    private fun emitShiftCl(subOpcode: Int, reg: X86_64Register) {
        emitRex(w = 1, r = 0, x = 0, b = reg.extBit)
        buffer.emit8(0xD3)
        emitModRm(3, subOpcode, reg.low3)
    }

    private fun emitShiftCl32(subOpcode: Int, reg: X86_64Register) {
        emitOptionalRex(w = 0, r = 0, x = 0, b = reg.extBit)
        buffer.emit8(0xD3)
        emitModRm(3, subOpcode, reg.low3)
    }

    private fun emitShiftImm8(subOpcode: Int, reg: X86_64Register, imm: Int, w: Int) {
        if (w != 0) {
            emitRex(w = 1, r = 0, x = 0, b = reg.extBit)
        } else {
            emitOptionalRex(w = 0, r = 0, x = 0, b = reg.extBit)
        }
        buffer.emit8(0xC1)
        emitModRm(3, subOpcode, reg.low3)
        buffer.emit8(imm and 0x3F)
    }

    private fun emitSseSdOp(opcode2: Int, dst: X86_64XmmRegister, src: X86_64XmmRegister) {
        buffer.emit8(0xF2)
        emitOptionalRex(w = 0, r = dst.extBit, x = 0, b = src.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(opcode2)
        emitModRm(3, dst.low3, src.low3)
    }

    private fun emitSsePdOp(opcode2: Int, dst: X86_64XmmRegister, src: X86_64XmmRegister) {
        buffer.emit8(0x66)
        emitOptionalRex(w = 0, r = dst.extBit, x = 0, b = src.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(opcode2)
        emitModRm(3, dst.low3, src.low3)
    }

    private fun emitSsePdDisp(opcode2: Int, dst: X86_64XmmRegister, base: X86_64Register, disp: Int) {
        buffer.emit8(0x66)
        emitOptionalRex(w = 0, r = dst.extBit, x = 0, b = base.extBit)
        buffer.emit8(0x0F)
        buffer.emit8(opcode2)
        emitModRmDisp(dst.low3, base, disp)
    }

    private fun emitSsePdRip(opcode2: Int, dst: X86_64XmmRegister, label: NativeLabel) {
        buffer.emit8(0x66)
        emitOptionalRex(w = 0, r = dst.extBit, x = 0, b = 0)
        buffer.emit8(0x0F)
        buffer.emit8(opcode2)
        emitModRm(0, dst.low3, 5)
        val patchOffset = buffer.size
        buffer.emit32LE(0)
        buffer.addRelocation(patchOffset, label, NativeCodeBuffer.RelocationKind.X86Rel32)
    }

    private fun emitModRmDisp(regLow3: Int, base: X86_64Register, disp: Int) {
        // RBP/R13 (low3 == 5) with mod=0 encodes RIP-relative addressing, so disp=0 must use mod=1 + disp8(0).
        val mod = when {
            disp == 0 && base.low3 != 5 -> 0
            disp in -128..127 -> 1
            else -> 2
        }
        emitModRm(mod, regLow3, base.low3)
        // RSP/R12 (low3 == 4) requires a SIB byte (0x24 = scale 1, no index, base RSP/R12).
        if (base.low3 == 4) {
            buffer.emit8(0x24)
        }
        when (mod) {
            1 -> buffer.emit8(disp)
            2 -> buffer.emit32LE(disp)
        }
    }

    private fun emitModRmIndexed(
        regLow3: Int,
        base: X86_64Register,
        index: X86_64Register,
        scaleShift: Int,
        disp: Int
    ) {
        // SIB with base low3 == 5 and mod=0 encodes disp32-without-base, so RBP/R13 base with disp=0 uses mod=1.
        val mod = when {
            disp == 0 && base.low3 != 5 -> 0
            disp in -128..127 -> 1
            else -> 2
        }
        emitModRm(mod, regLow3, 4)
        emitSib(scaleShift, index.low3, base.low3)
        when (mod) {
            1 -> buffer.emit8(disp)
            2 -> buffer.emit32LE(disp)
        }
    }

    private fun emitRex(w: Int, r: Int, x: Int, b: Int) {
        val rex = 0x40 or ((w and 1) shl 3) or ((r and 1) shl 2) or ((x and 1) shl 1) or (b and 1)
        buffer.emit8(rex)
    }

    private fun emitOptionalRex(w: Int, r: Int, x: Int, b: Int) {
        if ((w or r or x or b) != 0) {
            emitRex(w, r, x, b)
        }
    }

    private fun emitModRm(mod: Int, reg: Int, rm: Int) {
        buffer.emit8(((mod and 3) shl 6) or ((reg and 7) shl 3) or (rm and 7))
    }

    private fun emitSib(scale: Int, index: Int, base: Int) {
        buffer.emit8(((scale and 3) shl 6) or ((index and 7) shl 3) or (base and 7))
    }
}

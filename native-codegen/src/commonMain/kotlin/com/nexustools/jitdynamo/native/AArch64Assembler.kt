package com.nexustools.jitdynamo.native

/**
 * Pure-Kotlin AArch64 (ARM64) machine-code assembler emitting 32-bit little-endian instructions
 * and PC-relative branch relocations into a [NativeCodeBuffer].
 */
internal class AArch64Assembler(val buffer: NativeCodeBuffer = NativeCodeBuffer()) {

    fun createLabel(name: String? = null): NativeLabel = buffer.createLabel(name)

    fun bind(label: NativeLabel) {
        buffer.bind(label)
    }

    fun toByteArray(): ByteArray = buffer.toByteArray()

    fun stpPreIndex(
        rt1: AArch64Register,
        rt2: AArch64Register,
        base: AArch64Register,
        offsetBytes: Int
    ) {
        requireNotSp(rt1, "stpPreIndex rt1")
        requireNotSp(rt2, "stpPreIndex rt2")
        requireNotXzr(base, "stpPreIndex base")
        require(offsetBytes % 8 == 0) { "STP offset must be 8-byte aligned: $offsetBytes" }
        val imm7 = offsetBytes / 8
        require(imm7 in -64..63) { "STP offset out of 7-bit signed scaled range: $offsetBytes" }
        val insn = 0xA9800000.toInt() or
            ((imm7 and 0x7F) shl 15) or
            (rt2.code shl 10) or
            (base.code shl 5) or
            rt1.code
        buffer.emit32LE(insn)
    }

    fun ldpPostIndex(
        rt1: AArch64Register,
        rt2: AArch64Register,
        base: AArch64Register,
        offsetBytes: Int
    ) {
        requireNotSp(rt1, "ldpPostIndex rt1")
        requireNotSp(rt2, "ldpPostIndex rt2")
        requireNotXzr(base, "ldpPostIndex base")
        require(offsetBytes % 8 == 0) { "LDP offset must be 8-byte aligned: $offsetBytes" }
        val imm7 = offsetBytes / 8
        require(imm7 in -64..63) { "LDP offset out of 7-bit signed scaled range: $offsetBytes" }
        val insn = 0xA8C00000.toInt() or
            ((imm7 and 0x7F) shl 15) or
            (rt2.code shl 10) or
            (base.code shl 5) or
            rt1.code
        buffer.emit32LE(insn)
    }

    fun movReg(dst: AArch64Register, src: AArch64Register) {
        requireNotSp(dst, "movReg dst")
        requireNotSp(src, "movReg src")
        val insn = 0xAA0003E0.toInt() or (src.code shl 16) or dst.code
        buffer.emit32LE(insn)
    }

    fun movSp(dst: AArch64Register, src: AArch64Register) {
        requireNotXzr(dst, "movSp dst")
        requireNotXzr(src, "movSp src")
        val insn = 0x91000000.toInt() or (src.code shl 5) or dst.code
        buffer.emit32LE(insn)
    }

    fun movImm64(dst: AArch64Register, imm: Long) {
        requireNotSp(dst, "movImm64 dst")
        if (imm == 0L) {
            emitMovz(dst, imm16 = 0, hw = 0)
            return
        }
        var emittedFirst = false
        for (hw in 0..3) {
            val chunk = ((imm ushr (hw * 16)) and 0xFFFFL).toInt()
            if (chunk != 0) {
                if (!emittedFirst) {
                    emitMovz(dst, chunk, hw)
                    emittedFirst = true
                } else {
                    emitMovk(dst, chunk, hw)
                }
            }
        }
    }

    fun ldrImm(dst: AArch64Register, base: AArch64Register, offsetBytes: Int = 0) {
        requireNotSp(dst, "ldrImm dst")
        requireNotXzr(base, "ldrImm base")
        val imm12 = encodeUnsignedScaledOffset8(offsetBytes, "ldrImm")
        val insn = 0xF9400000.toInt() or (imm12 shl 10) or (base.code shl 5) or dst.code
        buffer.emit32LE(insn)
    }

    fun ldar(dst: AArch64Register, base: AArch64Register) {
        requireNotSp(dst, "ldar dst")
        requireNotXzr(base, "ldar base")
        val insn = 0xC8DFFC00.toInt() or (base.code shl 5) or dst.code
        buffer.emit32LE(insn)
    }

    fun strImm(src: AArch64Register, base: AArch64Register, offsetBytes: Int = 0) {
        requireNotSp(src, "strImm src")
        requireNotXzr(base, "strImm base")
        val imm12 = encodeUnsignedScaledOffset8(offsetBytes, "strImm")
        val insn = 0xF9000000.toInt() or (imm12 shl 10) or (base.code shl 5) or src.code
        buffer.emit32LE(insn)
    }

    fun ldrIndexed(
        dst: AArch64Register,
        base: AArch64Register,
        index: AArch64Register,
        scaledBy8: Boolean = true
    ) {
        requireNotSp(dst, "ldrIndexed dst")
        requireNotXzr(base, "ldrIndexed base")
        requireNotSp(index, "ldrIndexed index")
        val baseOp = if (scaledBy8) 0xF8607800.toInt() else 0xF8606800.toInt()
        buffer.emit32LE(baseOp or (index.code shl 16) or (base.code shl 5) or dst.code)
    }

    fun strIndexed(
        src: AArch64Register,
        base: AArch64Register,
        index: AArch64Register,
        scaledBy8: Boolean = true
    ) {
        requireNotSp(src, "strIndexed src")
        requireNotXzr(base, "strIndexed base")
        requireNotSp(index, "strIndexed index")
        val baseOp = if (scaledBy8) 0xF8207800.toInt() else 0xF8206800.toInt()
        buffer.emit32LE(baseOp or (index.code shl 16) or (base.code shl 5) or src.code)
    }

    fun ldrI32Indexed(
        dst: AArch64Register,
        base: AArch64Register,
        index: AArch64Register,
        scaledBy4: Boolean = true
    ) {
        requireNotSp(dst, "ldrI32Indexed dst")
        requireNotXzr(base, "ldrI32Indexed base")
        requireNotSp(index, "ldrI32Indexed index")
        val baseOp = if (scaledBy4) 0xB8607800.toInt() else 0xB8606800.toInt()
        buffer.emit32LE(baseOp or (index.code shl 16) or (base.code shl 5) or dst.code)
    }

    fun ldrswIndexed(
        dst: AArch64Register,
        base: AArch64Register,
        index: AArch64Register,
        scaledBy4: Boolean = true
    ) {
        requireNotSp(dst, "ldrswIndexed dst")
        requireNotXzr(base, "ldrswIndexed base")
        requireNotSp(index, "ldrswIndexed index")
        val baseOp = if (scaledBy4) 0xB8A07800.toInt() else 0xB8A06800.toInt()
        buffer.emit32LE(baseOp or (index.code shl 16) or (base.code shl 5) or dst.code)
    }

    fun strI32Indexed(
        src: AArch64Register,
        base: AArch64Register,
        index: AArch64Register,
        scaledBy4: Boolean = true
    ) {
        requireNotSp(src, "strI32Indexed src")
        requireNotXzr(base, "strI32Indexed base")
        requireNotSp(index, "strI32Indexed index")
        val baseOp = if (scaledBy4) 0xB8207800.toInt() else 0xB8206800.toInt()
        buffer.emit32LE(baseOp or (index.code shl 16) or (base.code shl 5) or src.code)
    }

    fun ldrbIndexed(dst: AArch64Register, base: AArch64Register, index: AArch64Register) {
        requireNotSp(dst, "ldrbIndexed dst")
        requireNotXzr(base, "ldrbIndexed base")
        requireNotSp(index, "ldrbIndexed index")
        buffer.emit32LE(0x38606800 or (index.code shl 16) or (base.code shl 5) or dst.code)
    }

    fun strbIndexed(src: AArch64Register, base: AArch64Register, index: AArch64Register) {
        requireNotSp(src, "strbIndexed src")
        requireNotXzr(base, "strbIndexed base")
        requireNotSp(index, "strbIndexed index")
        buffer.emit32LE(0x38206800 or (index.code shl 16) or (base.code shl 5) or src.code)
    }

    fun addReg(dst: AArch64Register, lhs: AArch64Register, rhs: AArch64Register) {
        emitDataProcReg3(0x8B000000.toInt(), dst, lhs, rhs)
    }

    fun addImm(dst: AArch64Register, lhs: AArch64Register, imm: Int) {
        requireNotXzr(dst, "addImm dst")
        requireNotXzr(lhs, "addImm lhs")
        val (sh, imm12) = encodeImm12(imm, "addImm")
        val insn = 0x91000000.toInt() or (sh shl 22) or (imm12 shl 10) or (lhs.code shl 5) or dst.code
        buffer.emit32LE(insn)
    }

    fun subReg(dst: AArch64Register, lhs: AArch64Register, rhs: AArch64Register) {
        emitDataProcReg3(0xCB000000.toInt(), dst, lhs, rhs)
    }

    fun subImm(dst: AArch64Register, lhs: AArch64Register, imm: Int) {
        requireNotXzr(dst, "subImm dst")
        requireNotXzr(lhs, "subImm lhs")
        val (sh, imm12) = encodeImm12(imm, "subImm")
        val insn = 0xD1000000.toInt() or (sh shl 22) or (imm12 shl 10) or (lhs.code shl 5) or dst.code
        buffer.emit32LE(insn)
    }

    fun mul(dst: AArch64Register, lhs: AArch64Register, rhs: AArch64Register) {
        emitDataProcReg3(0x9B007C00.toInt(), dst, lhs, rhs)
    }

    fun sdiv(dst: AArch64Register, lhs: AArch64Register, rhs: AArch64Register) {
        emitDataProcReg3(0x9AC00C00.toInt(), dst, lhs, rhs)
    }

    fun msub(dst: AArch64Register, lhs: AArch64Register, rhs: AArch64Register, acc: AArch64Register) {
        requireNotSp(dst, "msub dst")
        requireNotSp(lhs, "msub lhs")
        requireNotSp(rhs, "msub rhs")
        requireNotSp(acc, "msub acc")
        val insn = 0x9B008000.toInt() or
            (rhs.code shl 16) or
            (acc.code shl 10) or
            (lhs.code shl 5) or
            dst.code
        buffer.emit32LE(insn)
    }

    fun neg(dst: AArch64Register, src: AArch64Register) {
        requireNotSp(dst, "neg dst")
        requireNotSp(src, "neg src")
        val insn = 0xCB0003E0.toInt() or (src.code shl 16) or dst.code
        buffer.emit32LE(insn)
    }

    fun andReg(dst: AArch64Register, lhs: AArch64Register, rhs: AArch64Register) {
        emitDataProcReg3(0x8A000000.toInt(), dst, lhs, rhs)
    }

    fun andImmByteMask(dst: AArch64Register, src: AArch64Register) {
        requireNotXzr(dst, "andImmByteMask dst")
        requireNotSp(src, "andImmByteMask src")
        buffer.emit32LE(0x92401C00.toInt() or (src.code shl 5) or dst.code)
    }

    fun sxtb(dst: AArch64Register, src: AArch64Register) {
        requireNotSp(dst, "sxtb dst")
        requireNotSp(src, "sxtb src")
        buffer.emit32LE(0x93401C00.toInt() or (src.code shl 5) or dst.code)
    }

    fun sxth(dst: AArch64Register, src: AArch64Register) {
        requireNotSp(dst, "sxth dst")
        requireNotSp(src, "sxth src")
        buffer.emit32LE(0x93403C00.toInt() or (src.code shl 5) or dst.code)
    }

    fun sxtw(dst: AArch64Register, src: AArch64Register) {
        requireNotSp(dst, "sxtw dst")
        requireNotSp(src, "sxtw src")
        buffer.emit32LE(0x93407C00.toInt() or (src.code shl 5) or dst.code)
    }

    fun orrReg(dst: AArch64Register, lhs: AArch64Register, rhs: AArch64Register) {
        emitDataProcReg3(0xAA000000.toInt(), dst, lhs, rhs)
    }

    fun eorReg(dst: AArch64Register, lhs: AArch64Register, rhs: AArch64Register) {
        emitDataProcReg3(0xCA000000.toInt(), dst, lhs, rhs)
    }

    fun lslv(dst: AArch64Register, lhs: AArch64Register, shiftReg: AArch64Register) {
        emitDataProcReg3(0x9AC02000.toInt(), dst, lhs, shiftReg)
    }

    fun lsrv(dst: AArch64Register, lhs: AArch64Register, shiftReg: AArch64Register) {
        emitDataProcReg3(0x9AC02400.toInt(), dst, lhs, shiftReg)
    }

    fun asrv(dst: AArch64Register, lhs: AArch64Register, shiftReg: AArch64Register) {
        emitDataProcReg3(0x9AC02800.toInt(), dst, lhs, shiftReg)
    }

    fun cmpReg(lhs: AArch64Register, rhs: AArch64Register) {
        requireNotSp(lhs, "cmpReg lhs")
        requireNotSp(rhs, "cmpReg rhs")
        val insn = 0xEB00001F.toInt() or (rhs.code shl 16) or (lhs.code shl 5)
        buffer.emit32LE(insn)
    }

    fun cmpImm(lhs: AArch64Register, imm: Int) {
        requireNotXzr(lhs, "cmpImm lhs")
        val (sh, imm12) = encodeImm12(imm, "cmpImm")
        val insn = 0xF100001F.toInt() or (sh shl 22) or (imm12 shl 10) or (lhs.code shl 5)
        buffer.emit32LE(insn)
    }

    fun cset(dst: AArch64Register, cond: AArch64Condition) {
        requireNotSp(dst, "cset dst")
        val insn = 0x9A9F07E0.toInt() or (cond.invert().code shl 12) or dst.code
        buffer.emit32LE(insn)
    }

    fun csel(
        dst: AArch64Register,
        trueSrc: AArch64Register,
        falseSrc: AArch64Register,
        cond: AArch64Condition
    ) {
        requireNotSp(dst, "csel dst")
        requireNotSp(trueSrc, "csel trueSrc")
        requireNotSp(falseSrc, "csel falseSrc")
        val insn = 0x9A800000.toInt() or
            (falseSrc.code shl 16) or
            (cond.code shl 12) or
            (trueSrc.code shl 5) or
            dst.code
        buffer.emit32LE(insn)
    }

    fun lslImm(dst: AArch64Register, src: AArch64Register, shift: Int) {
        requireNotSp(dst, "lslImm dst")
        requireNotSp(src, "lslImm src")
        require(shift in 0..63) { "lslImm shift out of range (0..63): $shift" }
        if (shift == 0) {
            if (dst != src) movReg(dst, src)
            return
        }
        val immr = (64 - shift) and 63
        val imms = 63 - shift
        val insn = 0xD3400000.toInt() or (immr shl 16) or (imms shl 10) or (src.code shl 5) or dst.code
        buffer.emit32LE(insn)
    }

    fun lsrImm(dst: AArch64Register, src: AArch64Register, shift: Int) {
        requireNotSp(dst, "lsrImm dst")
        requireNotSp(src, "lsrImm src")
        require(shift in 0..63) { "lsrImm shift out of range (0..63): $shift" }
        val insn = 0xD340FC00.toInt() or (shift shl 16) or (src.code shl 5) or dst.code
        buffer.emit32LE(insn)
    }

    fun add32(dst: AArch64Register, lhs: AArch64Register, rhs: AArch64Register) {
        emitDataProcReg3(0x0B000000, dst, lhs, rhs)
    }

    fun sub32(dst: AArch64Register, lhs: AArch64Register, rhs: AArch64Register) {
        emitDataProcReg3(0x4B000000, dst, lhs, rhs)
    }

    fun mul32(dst: AArch64Register, lhs: AArch64Register, rhs: AArch64Register) {
        emitDataProcReg3(0x1B007C00, dst, lhs, rhs)
    }

    fun sdiv32(dst: AArch64Register, lhs: AArch64Register, rhs: AArch64Register) {
        emitDataProcReg3(0x1AC00C00, dst, lhs, rhs)
    }

    fun msub32(dst: AArch64Register, lhs: AArch64Register, rhs: AArch64Register, acc: AArch64Register) {
        requireNotSp(dst, "msub32 dst")
        requireNotSp(lhs, "msub32 lhs")
        requireNotSp(rhs, "msub32 rhs")
        requireNotSp(acc, "msub32 acc")
        val insn = 0x1B008000 or
            (rhs.code shl 16) or
            (acc.code shl 10) or
            (lhs.code shl 5) or
            dst.code
        buffer.emit32LE(insn)
    }

    fun neg32(dst: AArch64Register, src: AArch64Register) {
        requireNotSp(dst, "neg32 dst")
        requireNotSp(src, "neg32 src")
        buffer.emit32LE(0x4B0003E0 or (src.code shl 16) or dst.code)
    }

    fun and32(dst: AArch64Register, lhs: AArch64Register, rhs: AArch64Register) {
        emitDataProcReg3(0x0A000000, dst, lhs, rhs)
    }

    fun orr32(dst: AArch64Register, lhs: AArch64Register, rhs: AArch64Register) {
        emitDataProcReg3(0x2A000000, dst, lhs, rhs)
    }

    fun eor32(dst: AArch64Register, lhs: AArch64Register, rhs: AArch64Register) {
        emitDataProcReg3(0x4A000000, dst, lhs, rhs)
    }

    fun lslv32(dst: AArch64Register, lhs: AArch64Register, shiftReg: AArch64Register) {
        emitDataProcReg3(0x1AC02000, dst, lhs, shiftReg)
    }

    fun lsrv32(dst: AArch64Register, lhs: AArch64Register, shiftReg: AArch64Register) {
        emitDataProcReg3(0x1AC02400, dst, lhs, shiftReg)
    }

    fun asrv32(dst: AArch64Register, lhs: AArch64Register, shiftReg: AArch64Register) {
        emitDataProcReg3(0x1AC02800, dst, lhs, shiftReg)
    }

    fun cmp32(lhs: AArch64Register, rhs: AArch64Register) {
        requireNotSp(lhs, "cmp32 lhs")
        requireNotSp(rhs, "cmp32 rhs")
        buffer.emit32LE(0x6B00001F or (rhs.code shl 16) or (lhs.code shl 5))
    }

    fun cmp32Imm(lhs: AArch64Register, imm: Int) {
        requireNotXzr(lhs, "cmp32Imm lhs")
        val (sh, imm12) = encodeImm12(imm, "cmp32Imm")
        buffer.emit32LE(0x7100001F or (sh shl 22) or (imm12 shl 10) or (lhs.code shl 5))
    }

    fun fmovFromGpr(dst: AArch64FpRegister, src: AArch64Register) {
        requireNotSp(src, "fmovFromGpr src")
        val insn = 0x9E670000.toInt() or (src.code shl 5) or dst.code
        buffer.emit32LE(insn)
    }

    fun fmovToGpr(dst: AArch64Register, src: AArch64FpRegister) {
        requireNotSp(dst, "fmovToGpr dst")
        val insn = 0x9E660000.toInt() or (src.code shl 5) or dst.code
        buffer.emit32LE(insn)
    }

    fun fmovReg(dst: AArch64FpRegister, src: AArch64FpRegister) {
        val insn = 0x1E604000 or (src.code shl 5) or dst.code
        buffer.emit32LE(insn)
    }

    fun ldrFp(dst: AArch64FpRegister, base: AArch64Register, offsetBytes: Int = 0) {
        requireNotXzr(base, "ldrFp base")
        val imm12 = encodeUnsignedScaledOffset8(offsetBytes, "ldrFp")
        val insn = 0xFD400000.toInt() or (imm12 shl 10) or (base.code shl 5) or dst.code
        buffer.emit32LE(insn)
    }

    fun strFp(src: AArch64FpRegister, base: AArch64Register, offsetBytes: Int = 0) {
        requireNotXzr(base, "strFp base")
        val imm12 = encodeUnsignedScaledOffset8(offsetBytes, "strFp")
        val insn = 0xFD000000.toInt() or (imm12 shl 10) or (base.code shl 5) or src.code
        buffer.emit32LE(insn)
    }

    fun ldrFpIndexed(
        dst: AArch64FpRegister,
        base: AArch64Register,
        index: AArch64Register,
        scaledBy8: Boolean = true
    ) {
        requireNotXzr(base, "ldrFpIndexed base")
        requireNotSp(index, "ldrFpIndexed index")
        val baseOp = if (scaledBy8) 0xFC607800.toInt() else 0xFC606800.toInt()
        buffer.emit32LE(baseOp or (index.code shl 16) or (base.code shl 5) or dst.code)
    }

    fun strFpIndexed(
        src: AArch64FpRegister,
        base: AArch64Register,
        index: AArch64Register,
        scaledBy8: Boolean = true
    ) {
        requireNotXzr(base, "strFpIndexed base")
        requireNotSp(index, "strFpIndexed index")
        val baseOp = if (scaledBy8) 0xFC207800.toInt() else 0xFC206800.toInt()
        buffer.emit32LE(baseOp or (index.code shl 16) or (base.code shl 5) or src.code)
    }

    fun fadd(dst: AArch64FpRegister, lhs: AArch64FpRegister, rhs: AArch64FpRegister) {
        emitFpReg3(0x1E602800, dst, lhs, rhs)
    }

    fun fsub(dst: AArch64FpRegister, lhs: AArch64FpRegister, rhs: AArch64FpRegister) {
        emitFpReg3(0x1E603800, dst, lhs, rhs)
    }

    fun fmul(dst: AArch64FpRegister, lhs: AArch64FpRegister, rhs: AArch64FpRegister) {
        emitFpReg3(0x1E600800, dst, lhs, rhs)
    }

    fun fdiv(dst: AArch64FpRegister, lhs: AArch64FpRegister, rhs: AArch64FpRegister) {
        emitFpReg3(0x1E601800, dst, lhs, rhs)
    }

    fun fneg(dst: AArch64FpRegister, src: AArch64FpRegister) {
        val insn = 0x1E614000 or (src.code shl 5) or dst.code
        buffer.emit32LE(insn)
    }

    fun fabs(dst: AArch64FpRegister, src: AArch64FpRegister) {
        val insn = 0x1E60C000 or (src.code shl 5) or dst.code
        buffer.emit32LE(insn)
    }

    fun fsqrt(dst: AArch64FpRegister, src: AArch64FpRegister) {
        val insn = 0x1E61C000 or (src.code shl 5) or dst.code
        buffer.emit32LE(insn)
    }

    fun fmin(dst: AArch64FpRegister, lhs: AArch64FpRegister, rhs: AArch64FpRegister) {
        emitFpReg3(0x1E605800, dst, lhs, rhs)
    }

    fun fmax(dst: AArch64FpRegister, lhs: AArch64FpRegister, rhs: AArch64FpRegister) {
        emitFpReg3(0x1E604800, dst, lhs, rhs)
    }

    fun fmadd(
        dst: AArch64FpRegister,
        mulA: AArch64FpRegister,
        mulB: AArch64FpRegister,
        acc: AArch64FpRegister
    ) {
        val insn = 0x1F400000 or
            (mulB.code shl 16) or
            (acc.code shl 10) or
            (mulA.code shl 5) or
            dst.code
        buffer.emit32LE(insn)
    }

    fun frintp(dst: AArch64FpRegister, src: AArch64FpRegister) {
        buffer.emit32LE(0x1E64C000 or (src.code shl 5) or dst.code)
    }

    fun frintm(dst: AArch64FpRegister, src: AArch64FpRegister) {
        buffer.emit32LE(0x1E654000 or (src.code shl 5) or dst.code)
    }

    fun frintz(dst: AArch64FpRegister, src: AArch64FpRegister) {
        buffer.emit32LE(0x1E65C000 or (src.code shl 5) or dst.code)
    }

    fun fcsel(
        dst: AArch64FpRegister,
        trueSrc: AArch64FpRegister,
        falseSrc: AArch64FpRegister,
        cond: AArch64Condition
    ) {
        val insn = 0x1E600C00 or
            (falseSrc.code shl 16) or
            (cond.code shl 12) or
            (trueSrc.code shl 5) or
            dst.code
        buffer.emit32LE(insn)
    }

    fun scvtf32(dst: AArch64FpRegister, src: AArch64Register) {
        requireNotSp(src, "scvtf32 src")
        buffer.emit32LE(0x1E620000 or (src.code shl 5) or dst.code)
    }

    fun fcvtzs32(dst: AArch64Register, src: AArch64FpRegister) {
        requireNotSp(dst, "fcvtzs32 dst")
        buffer.emit32LE(0x1E780000 or (src.code shl 5) or dst.code)
    }

    fun fcmp(lhs: AArch64FpRegister, rhs: AArch64FpRegister) {
        val insn = 0x1E602000 or (rhs.code shl 16) or (lhs.code shl 5)
        buffer.emit32LE(insn)
    }

    fun scvtf(dst: AArch64FpRegister, src: AArch64Register) {
        requireNotSp(src, "scvtf src")
        val insn = 0x9E620000.toInt() or (src.code shl 5) or dst.code
        buffer.emit32LE(insn)
    }

    fun fcvtzs(dst: AArch64Register, src: AArch64FpRegister) {
        requireNotSp(dst, "fcvtzs dst")
        val insn = 0x9E780000.toInt() or (src.code shl 5) or dst.code
        buffer.emit32LE(insn)
    }

    fun fcvtDToS(dst: AArch64FpRegister, src: AArch64FpRegister) {
        val insn = 0x1E624000 or (src.code shl 5) or dst.code
        buffer.emit32LE(insn)
    }

    fun fcvtSToD(dst: AArch64FpRegister, src: AArch64FpRegister) {
        val insn = 0x1E22C000 or (src.code shl 5) or dst.code
        buffer.emit32LE(insn)
    }

    fun b(label: NativeLabel) {
        val patchOffset = buffer.size
        buffer.emit32LE(0x14000000)
        buffer.addRelocation(patchOffset, label, NativeCodeBuffer.RelocationKind.Arm64Branch26)
    }

    fun bCond(cond: AArch64Condition, label: NativeLabel) {
        val patchOffset = buffer.size
        buffer.emit32LE(0x54000000 or cond.code)
        buffer.addRelocation(patchOffset, label, NativeCodeBuffer.RelocationKind.Arm64Branch19)
    }

    fun cbz(reg: AArch64Register, label: NativeLabel) {
        requireNotSp(reg, "cbz reg")
        val patchOffset = buffer.size
        buffer.emit32LE(0xB4000000.toInt() or reg.code)
        buffer.addRelocation(patchOffset, label, NativeCodeBuffer.RelocationKind.Arm64Branch19)
    }

    fun cbnz(reg: AArch64Register, label: NativeLabel) {
        requireNotSp(reg, "cbnz reg")
        val patchOffset = buffer.size
        buffer.emit32LE(0xB5000000.toInt() or reg.code)
        buffer.addRelocation(patchOffset, label, NativeCodeBuffer.RelocationKind.Arm64Branch19)
    }

    fun blr(reg: AArch64Register) {
        require(reg != AArch64Register.SP && reg != AArch64Register.XZR) {
            "blr target cannot be SP or XZR"
        }
        buffer.emit32LE(0xD63F0000.toInt() or (reg.code shl 5))
    }

    fun ret(reg: AArch64Register = AArch64Register.X30) {
        require(reg != AArch64Register.SP && reg != AArch64Register.XZR) {
            "ret target cannot be SP or XZR"
        }
        buffer.emit32LE(0xD65F0000.toInt() or (reg.code shl 5))
    }

    fun nop() {
        buffer.emit32LE(0xD503201F.toInt())
    }

    private fun emitMovz(dst: AArch64Register, imm16: Int, hw: Int) {
        val insn = 0xD2800000.toInt() or (hw shl 21) or ((imm16 and 0xFFFF) shl 5) or dst.code
        buffer.emit32LE(insn)
    }

    private fun emitMovk(dst: AArch64Register, imm16: Int, hw: Int) {
        val insn = 0xF2800000.toInt() or (hw shl 21) or ((imm16 and 0xFFFF) shl 5) or dst.code
        buffer.emit32LE(insn)
    }

    private fun emitDataProcReg3(baseOpcode: Int, dst: AArch64Register, lhs: AArch64Register, rhs: AArch64Register) {
        requireNotSp(dst, "dst")
        requireNotSp(lhs, "lhs")
        requireNotSp(rhs, "rhs")
        buffer.emit32LE(baseOpcode or (rhs.code shl 16) or (lhs.code shl 5) or dst.code)
    }

    private fun emitFpReg3(
        baseOpcode: Int,
        dst: AArch64FpRegister,
        lhs: AArch64FpRegister,
        rhs: AArch64FpRegister
    ) {
        buffer.emit32LE(baseOpcode or (rhs.code shl 16) or (lhs.code shl 5) or dst.code)
    }

    private fun encodeUnsignedScaledOffset8(offsetBytes: Int, op: String): Int {
        require(offsetBytes >= 0 && offsetBytes % 8 == 0) {
            "$op byte offset must be non-negative and 8-byte aligned: $offsetBytes"
        }
        val imm12 = offsetBytes / 8
        require(imm12 in 0..4095) {
            "$op scaled offset out of 12-bit unsigned range (0..32760): $offsetBytes"
        }
        return imm12
    }

    private fun encodeImm12(imm: Int, op: String): Pair<Int, Int> {
        return when {
            imm in 0..4095 -> 0 to imm
            (imm and 0xFFF) == 0 && (imm ushr 12) in 0..4095 -> 1 to (imm ushr 12)
            else -> throw IllegalArgumentException(
                "$op immediate $imm out of range for 12-bit (or <<12 shifted) AArch64 immediate"
            )
        }
    }

    private fun requireNotSp(reg: AArch64Register, role: String) {
        require(reg != AArch64Register.SP) { "$role cannot be SP (hardware reg 31 encodes XZR in this operand)" }
    }

    private fun requireNotXzr(reg: AArch64Register, role: String) {
        require(reg != AArch64Register.XZR) { "$role cannot be XZR (hardware reg 31 encodes SP in this operand)" }
    }
}

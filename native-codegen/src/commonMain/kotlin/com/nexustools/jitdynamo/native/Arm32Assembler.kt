package com.nexustools.jitdynamo.native

import kotlin.math.abs

/**
 * Pure-Kotlin ARM32 (ARMv7-A + VFPv3-D16) machine-code assembler emitting 32-bit little-endian
 * instructions and PC+8 relative branch relocations into a [NativeCodeBuffer].
 */
internal class Arm32Assembler(val buffer: NativeCodeBuffer = NativeCodeBuffer()) {

    fun createLabel(name: String? = null): NativeLabel = buffer.createLabel(name)

    fun bind(label: NativeLabel) {
        buffer.bind(label)
    }

    fun toByteArray(): ByteArray = buffer.toByteArray()

    fun push(regs: List<Arm32Register>) {
        require(regs.isNotEmpty()) { "push requires at least one register" }
        var mask = 0
        for (reg in regs) {
            mask = mask or (1 shl reg.code)
        }
        buffer.emit32LE(0xE92D0000.toInt() or mask)
    }

    fun pop(regs: List<Arm32Register>) {
        require(regs.isNotEmpty()) { "pop requires at least one register" }
        var mask = 0
        for (reg in regs) {
            mask = mask or (1 shl reg.code)
        }
        buffer.emit32LE(0xE8BD0000.toInt() or mask)
    }

    fun movReg(dst: Arm32Register, src: Arm32Register, cond: Arm32Condition = Arm32Condition.AL) {
        buffer.emit32LE((cond.code shl 28) or 0x01A00000 or (dst.code shl 12) or src.code)
    }

    fun movw(dst: Arm32Register, imm16: Int, cond: Arm32Condition = Arm32Condition.AL) {
        require(imm16 in 0..0xFFFF) { "movw imm16 out of range: $imm16" }
        val imm4 = (imm16 ushr 12) and 0xF
        val imm12 = imm16 and 0xFFF
        buffer.emit32LE((cond.code shl 28) or 0x03000000 or (imm4 shl 16) or (dst.code shl 12) or imm12)
    }

    fun movt(dst: Arm32Register, imm16: Int, cond: Arm32Condition = Arm32Condition.AL) {
        require(imm16 in 0..0xFFFF) { "movt imm16 out of range: $imm16" }
        val imm4 = (imm16 ushr 12) and 0xF
        val imm12 = imm16 and 0xFFF
        buffer.emit32LE((cond.code shl 28) or 0x03400000 or (imm4 shl 16) or (dst.code shl 12) or imm12)
    }

    fun movImm32(dst: Arm32Register, imm: Int, cond: Arm32Condition = Arm32Condition.AL) {
        val imm12 = encodeArmImm12(imm)
        if (imm12 != null) {
            buffer.emit32LE((cond.code shl 28) or 0x03A00000 or (dst.code shl 12) or imm12)
            return
        }
        val inv12 = encodeArmImm12(imm.inv())
        if (inv12 != null) {
            buffer.emit32LE((cond.code shl 28) or 0x03E00000 or (dst.code shl 12) or inv12)
            return
        }
        movw(dst, imm and 0xFFFF, cond)
        val high = (imm ushr 16) and 0xFFFF
        if (high != 0) {
            movt(dst, high, cond)
        }
    }

    fun addReg(
        dst: Arm32Register,
        lhs: Arm32Register,
        rhs: Arm32Register,
        setFlags: Boolean = false,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        emitDpReg(cond, op = 0x4, setFlags = setFlags, rn = lhs.code, rd = dst.code, rm = rhs.code)
    }

    fun adcReg(
        dst: Arm32Register,
        lhs: Arm32Register,
        rhs: Arm32Register,
        setFlags: Boolean = false,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        emitDpReg(cond, op = 0x5, setFlags = setFlags, rn = lhs.code, rd = dst.code, rm = rhs.code)
    }

    fun subReg(
        dst: Arm32Register,
        lhs: Arm32Register,
        rhs: Arm32Register,
        setFlags: Boolean = false,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        emitDpReg(cond, op = 0x2, setFlags = setFlags, rn = lhs.code, rd = dst.code, rm = rhs.code)
    }

    fun sbcReg(
        dst: Arm32Register,
        lhs: Arm32Register,
        rhs: Arm32Register,
        setFlags: Boolean = false,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        emitDpReg(cond, op = 0x6, setFlags = setFlags, rn = lhs.code, rd = dst.code, rm = rhs.code)
    }

    fun addImm(
        dst: Arm32Register,
        lhs: Arm32Register,
        imm: Int,
        setFlags: Boolean = false,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        val imm12 = encodeArmImm12(imm)
            ?: throw IllegalArgumentException("ARM rotated imm12 cannot encode addImm($imm)")
        emitDpImm(cond, op = 0x4, setFlags = setFlags, rn = lhs.code, rd = dst.code, imm12 = imm12)
    }

    fun adcImm(
        dst: Arm32Register,
        lhs: Arm32Register,
        imm: Int,
        setFlags: Boolean = false,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        val imm12 = encodeArmImm12(imm)
            ?: throw IllegalArgumentException("ARM rotated imm12 cannot encode adcImm($imm)")
        emitDpImm(cond, op = 0x5, setFlags = setFlags, rn = lhs.code, rd = dst.code, imm12 = imm12)
    }

    fun subImm(
        dst: Arm32Register,
        lhs: Arm32Register,
        imm: Int,
        setFlags: Boolean = false,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        val imm12 = encodeArmImm12(imm)
            ?: throw IllegalArgumentException("ARM rotated imm12 cannot encode subImm($imm)")
        emitDpImm(cond, op = 0x2, setFlags = setFlags, rn = lhs.code, rd = dst.code, imm12 = imm12)
    }

    fun sbcImm(
        dst: Arm32Register,
        lhs: Arm32Register,
        imm: Int,
        setFlags: Boolean = false,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        val imm12 = encodeArmImm12(imm)
            ?: throw IllegalArgumentException("ARM rotated imm12 cannot encode sbcImm($imm)")
        emitDpImm(cond, op = 0x6, setFlags = setFlags, rn = lhs.code, rd = dst.code, imm12 = imm12)
    }

    fun rsbImm(
        dst: Arm32Register,
        src: Arm32Register,
        imm: Int,
        setFlags: Boolean = false,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        val imm12 = encodeArmImm12(imm)
            ?: throw IllegalArgumentException("ARM rotated imm12 cannot encode rsbImm($imm)")
        emitDpImm(cond, op = 0x3, setFlags = setFlags, rn = src.code, rd = dst.code, imm12 = imm12)
    }

    fun rscImm(
        dst: Arm32Register,
        src: Arm32Register,
        imm: Int,
        setFlags: Boolean = false,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        val imm12 = encodeArmImm12(imm)
            ?: throw IllegalArgumentException("ARM rotated imm12 cannot encode rscImm($imm)")
        emitDpImm(cond, op = 0x7, setFlags = setFlags, rn = src.code, rd = dst.code, imm12 = imm12)
    }

    fun negReg(dst: Arm32Register, src: Arm32Register, cond: Arm32Condition = Arm32Condition.AL) {
        rsbImm(dst, src, 0, setFlags = false, cond = cond)
    }

    fun mul(dst: Arm32Register, lhs: Arm32Register, rhs: Arm32Register, cond: Arm32Condition = Arm32Condition.AL) {
        buffer.emit32LE(
            (cond.code shl 28) or 0x00000090 or (dst.code shl 16) or (rhs.code shl 8) or lhs.code
        )
    }

    fun mla(
        dst: Arm32Register,
        lhs: Arm32Register,
        rhs: Arm32Register,
        acc: Arm32Register,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        buffer.emit32LE(
            (cond.code shl 28) or 0x00200090 or
                (dst.code shl 16) or (acc.code shl 12) or (rhs.code shl 8) or lhs.code
        )
    }

    fun umull(
        dstLo: Arm32Register,
        dstHi: Arm32Register,
        lhs: Arm32Register,
        rhs: Arm32Register,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        require(dstLo != dstHi) { "umull dstLo and dstHi must be distinct" }
        buffer.emit32LE(
            (cond.code shl 28) or 0x00800090 or
                (dstHi.code shl 16) or (dstLo.code shl 12) or (rhs.code shl 8) or lhs.code
        )
    }

    fun clz(dst: Arm32Register, src: Arm32Register, cond: Arm32Condition = Arm32Condition.AL) {
        buffer.emit32LE((cond.code shl 28) or 0x016F0F10 or (dst.code shl 12) or src.code)
    }

    fun andReg(
        dst: Arm32Register,
        lhs: Arm32Register,
        rhs: Arm32Register,
        setFlags: Boolean = false,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        emitDpReg(cond, op = 0x0, setFlags = setFlags, rn = lhs.code, rd = dst.code, rm = rhs.code)
    }

    fun andImm(
        dst: Arm32Register,
        lhs: Arm32Register,
        imm: Int,
        setFlags: Boolean = false,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        val imm12 = encodeArmImm12(imm)
            ?: throw IllegalArgumentException("ARM rotated imm12 cannot encode andImm($imm)")
        emitDpImm(cond, op = 0x0, setFlags = setFlags, rn = lhs.code, rd = dst.code, imm12 = imm12)
    }

    fun orrReg(
        dst: Arm32Register,
        lhs: Arm32Register,
        rhs: Arm32Register,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        emitDpReg(cond, op = 0xC, setFlags = false, rn = lhs.code, rd = dst.code, rm = rhs.code)
    }

    fun orrImm(dst: Arm32Register, lhs: Arm32Register, imm: Int, cond: Arm32Condition = Arm32Condition.AL) {
        val imm12 = encodeArmImm12(imm)
            ?: throw IllegalArgumentException("ARM rotated imm12 cannot encode orrImm($imm)")
        emitDpImm(cond, op = 0xC, setFlags = false, rn = lhs.code, rd = dst.code, imm12 = imm12)
    }

    fun eorReg(
        dst: Arm32Register,
        lhs: Arm32Register,
        rhs: Arm32Register,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        emitDpReg(cond, op = 0x1, setFlags = false, rn = lhs.code, rd = dst.code, rm = rhs.code)
    }

    fun orrRegLslImm(
        dst: Arm32Register,
        lhs: Arm32Register,
        rhs: Arm32Register,
        shift: Int,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        require(shift in 0..31) { "shift out of range: $shift" }
        buffer.emit32LE(
            (cond.code shl 28) or 0x01800000 or
                (lhs.code shl 16) or (dst.code shl 12) or (shift shl 7) or rhs.code
        )
    }

    fun orrRegLsrImm(
        dst: Arm32Register,
        lhs: Arm32Register,
        rhs: Arm32Register,
        shift: Int,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        require(shift in 1..32) { "shift out of range: $shift" }
        val imm5 = if (shift == 32) 0 else shift
        buffer.emit32LE(
            (cond.code shl 28) or 0x01800020 or
                (lhs.code shl 16) or (dst.code shl 12) or (imm5 shl 7) or rhs.code
        )
    }

    fun lslImm(dst: Arm32Register, src: Arm32Register, shift: Int, cond: Arm32Condition = Arm32Condition.AL) {
        require(shift in 0..31) { "lslImm shift out of range: $shift" }
        if (shift == 0) {
            if (dst != src || cond != Arm32Condition.AL) movReg(dst, src, cond)
            return
        }
        buffer.emit32LE((cond.code shl 28) or 0x01A00000 or (dst.code shl 12) or (shift shl 7) or src.code)
    }

    fun lsrImm(dst: Arm32Register, src: Arm32Register, shift: Int, cond: Arm32Condition = Arm32Condition.AL) {
        require(shift in 0..32) { "lsrImm shift out of range: $shift" }
        if (shift == 0) {
            if (dst != src || cond != Arm32Condition.AL) movReg(dst, src, cond)
            return
        }
        val imm5 = if (shift == 32) 0 else shift
        buffer.emit32LE((cond.code shl 28) or 0x01A00020 or (dst.code shl 12) or (imm5 shl 7) or src.code)
    }

    fun asrImm(dst: Arm32Register, src: Arm32Register, shift: Int, cond: Arm32Condition = Arm32Condition.AL) {
        require(shift in 0..32) { "asrImm shift out of range: $shift" }
        if (shift == 0) {
            if (dst != src || cond != Arm32Condition.AL) movReg(dst, src, cond)
            return
        }
        val imm5 = if (shift == 32) 0 else shift
        buffer.emit32LE((cond.code shl 28) or 0x01A00040 or (dst.code shl 12) or (imm5 shl 7) or src.code)
    }

    fun lslReg(
        dst: Arm32Register,
        src: Arm32Register,
        shiftReg: Arm32Register,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        buffer.emit32LE(
            (cond.code shl 28) or 0x01A00010 or (dst.code shl 12) or (shiftReg.code shl 8) or src.code
        )
    }

    fun lsrReg(
        dst: Arm32Register,
        src: Arm32Register,
        shiftReg: Arm32Register,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        buffer.emit32LE(
            (cond.code shl 28) or 0x01A00030 or (dst.code shl 12) or (shiftReg.code shl 8) or src.code
        )
    }

    fun asrReg(
        dst: Arm32Register,
        src: Arm32Register,
        shiftReg: Arm32Register,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        buffer.emit32LE(
            (cond.code shl 28) or 0x01A00050 or (dst.code shl 12) or (shiftReg.code shl 8) or src.code
        )
    }

    fun cmpReg(lhs: Arm32Register, rhs: Arm32Register, cond: Arm32Condition = Arm32Condition.AL) {
        buffer.emit32LE((cond.code shl 28) or 0x01500000 or (lhs.code shl 16) or rhs.code)
    }

    fun cmpImm(lhs: Arm32Register, imm: Int, cond: Arm32Condition = Arm32Condition.AL) {
        val imm12 = encodeArmImm12(imm)
            ?: throw IllegalArgumentException("ARM rotated imm12 cannot encode cmpImm($imm)")
        buffer.emit32LE((cond.code shl 28) or 0x03500000 or (lhs.code shl 16) or imm12)
    }

    fun tstImm(lhs: Arm32Register, imm: Int, cond: Arm32Condition = Arm32Condition.AL) {
        val imm12 = encodeArmImm12(imm)
            ?: throw IllegalArgumentException("ARM rotated imm12 cannot encode tstImm($imm)")
        buffer.emit32LE((cond.code shl 28) or 0x03100000 or (lhs.code shl 16) or imm12)
    }

    fun sxtb(dst: Arm32Register, src: Arm32Register, cond: Arm32Condition = Arm32Condition.AL) {
        buffer.emit32LE((cond.code shl 28) or 0x06AF0070 or (dst.code shl 12) or src.code)
    }

    fun uxtb(dst: Arm32Register, src: Arm32Register, cond: Arm32Condition = Arm32Condition.AL) {
        buffer.emit32LE((cond.code shl 28) or 0x06EF0070 or (dst.code shl 12) or src.code)
    }

    fun sxth(dst: Arm32Register, src: Arm32Register, cond: Arm32Condition = Arm32Condition.AL) {
        buffer.emit32LE((cond.code shl 28) or 0x06BF0070 or (dst.code shl 12) or src.code)
    }

    fun ldrImm(
        dst: Arm32Register,
        base: Arm32Register,
        offsetBytes: Int = 0,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        require(offsetBytes in -4095..4095) { "ldrImm offset out of range: $offsetBytes" }
        val u = if (offsetBytes >= 0) 1 else 0
        val absOff = abs(offsetBytes)
        buffer.emit32LE(
            (cond.code shl 28) or 0x05100000 or (u shl 23) or (base.code shl 16) or (dst.code shl 12) or absOff
        )
    }

    fun strImm(
        src: Arm32Register,
        base: Arm32Register,
        offsetBytes: Int = 0,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        require(offsetBytes in -4095..4095) { "strImm offset out of range: $offsetBytes" }
        val u = if (offsetBytes >= 0) 1 else 0
        val absOff = abs(offsetBytes)
        buffer.emit32LE(
            (cond.code shl 28) or 0x05000000 or (u shl 23) or (base.code shl 16) or (src.code shl 12) or absOff
        )
    }

    fun ldrReg(
        dst: Arm32Register,
        base: Arm32Register,
        idx: Arm32Register,
        lslShift: Int = 0,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        require(lslShift in 0..31) { "ldrReg shift out of range: $lslShift" }
        buffer.emit32LE(
            (cond.code shl 28) or 0x07900000 or
                (base.code shl 16) or (dst.code shl 12) or (lslShift shl 7) or idx.code
        )
    }

    fun strReg(
        src: Arm32Register,
        base: Arm32Register,
        idx: Arm32Register,
        lslShift: Int = 0,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        require(lslShift in 0..31) { "strReg shift out of range: $lslShift" }
        buffer.emit32LE(
            (cond.code shl 28) or 0x07800000 or
                (base.code shl 16) or (src.code shl 12) or (lslShift shl 7) or idx.code
        )
    }

    fun ldrbReg(dst: Arm32Register, base: Arm32Register, idx: Arm32Register, cond: Arm32Condition = Arm32Condition.AL) {
        buffer.emit32LE((cond.code shl 28) or 0x07D00000 or (base.code shl 16) or (dst.code shl 12) or idx.code)
    }

    fun strbReg(src: Arm32Register, base: Arm32Register, idx: Arm32Register, cond: Arm32Condition = Arm32Condition.AL) {
        buffer.emit32LE((cond.code shl 28) or 0x07C00000 or (base.code shl 16) or (src.code shl 12) or idx.code)
    }

    fun b(label: NativeLabel, cond: Arm32Condition = Arm32Condition.AL) {
        val patchOffset = buffer.size
        buffer.emit32LE((cond.code shl 28) or 0x0A000000)
        buffer.addRelocation(patchOffset, label, NativeCodeBuffer.RelocationKind.Arm32Branch24)
    }

    fun bl(label: NativeLabel, cond: Arm32Condition = Arm32Condition.AL) {
        val patchOffset = buffer.size
        buffer.emit32LE((cond.code shl 28) or 0x0B000000)
        buffer.addRelocation(patchOffset, label, NativeCodeBuffer.RelocationKind.Arm32Branch24)
    }

    fun bx(reg: Arm32Register, cond: Arm32Condition = Arm32Condition.AL) {
        buffer.emit32LE((cond.code shl 28) or 0x012FFF10 or reg.code)
    }

    fun blx(reg: Arm32Register, cond: Arm32Condition = Arm32Condition.AL) {
        buffer.emit32LE((cond.code shl 28) or 0x012FFF30 or reg.code)
    }

    fun dmbIsh() {
        buffer.emit32LE(0xF57FF05B.toInt())
    }

    // ---- VFPv3-D16 (64-bit IEEE-754 double D0..D15) ----

    fun vpushF64(startReg: Arm32FpRegister, count: Int) {
        require(count in 1..16 && startReg.code + count <= 16) {
            "vpushF64 range out of D0..D15 bounds: start=$startReg count=$count"
        }
        buffer.emit32LE(0xED2D0B00.toInt() or (startReg.code shl 12) or (count * 2))
    }

    fun vpopF64(startReg: Arm32FpRegister, count: Int) {
        require(count in 1..16 && startReg.code + count <= 16) {
            "vpopF64 range out of D0..D15 bounds: start=$startReg count=$count"
        }
        buffer.emit32LE(0xECBD0B00.toInt() or (startReg.code shl 12) or (count * 2))
    }

    fun vmovF64(dd: Arm32FpRegister, dm: Arm32FpRegister, cond: Arm32Condition = Arm32Condition.AL) {
        buffer.emit32LE((cond.code shl 28) or 0x0EB00B40 or (dd.code shl 12) or dm.code)
    }

    fun vaddF64(dd: Arm32FpRegister, dn: Arm32FpRegister, dm: Arm32FpRegister) {
        buffer.emit32LE(0xEE300B00.toInt() or (dn.code shl 16) or (dd.code shl 12) or dm.code)
    }

    fun vsubF64(dd: Arm32FpRegister, dn: Arm32FpRegister, dm: Arm32FpRegister) {
        buffer.emit32LE(0xEE300B40.toInt() or (dn.code shl 16) or (dd.code shl 12) or dm.code)
    }

    fun vmulF64(dd: Arm32FpRegister, dn: Arm32FpRegister, dm: Arm32FpRegister) {
        buffer.emit32LE(0xEE200B00.toInt() or (dn.code shl 16) or (dd.code shl 12) or dm.code)
    }

    fun vdivF64(dd: Arm32FpRegister, dn: Arm32FpRegister, dm: Arm32FpRegister) {
        buffer.emit32LE(0xEE800B00.toInt() or (dn.code shl 16) or (dd.code shl 12) or dm.code)
    }

    fun vsqrtF64(dd: Arm32FpRegister, dm: Arm32FpRegister) {
        buffer.emit32LE(0xEEB10BC0.toInt() or (dd.code shl 12) or dm.code)
    }

    fun vabsF64(dd: Arm32FpRegister, dm: Arm32FpRegister) {
        buffer.emit32LE(0xEEB00BC0.toInt() or (dd.code shl 12) or dm.code)
    }

    fun vnegF64(dd: Arm32FpRegister, dm: Arm32FpRegister) {
        buffer.emit32LE(0xEEB10B40.toInt() or (dd.code shl 12) or dm.code)
    }

    fun vcmpF64(dd: Arm32FpRegister, dm: Arm32FpRegister) {
        buffer.emit32LE(0xEEB40B40.toInt() or (dd.code shl 12) or dm.code)
    }

    fun vmrsApsrNzcv() {
        buffer.emit32LE(0xEEF1FA10.toInt())
    }

    fun vldrF64(
        dd: Arm32FpRegister,
        base: Arm32Register,
        offsetBytes: Int = 0,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        require(offsetBytes % 4 == 0 && abs(offsetBytes) <= 1020) {
            "vldrF64 offset must be 4-byte aligned in -1020..1020: $offsetBytes"
        }
        val u = if (offsetBytes >= 0) 1 else 0
        val imm8 = abs(offsetBytes) / 4
        buffer.emit32LE(
            (cond.code shl 28) or 0x0D100B00 or (u shl 23) or (base.code shl 16) or (dd.code shl 12) or imm8
        )
    }

    fun vstrF64(
        dd: Arm32FpRegister,
        base: Arm32Register,
        offsetBytes: Int = 0,
        cond: Arm32Condition = Arm32Condition.AL
    ) {
        require(offsetBytes % 4 == 0 && abs(offsetBytes) <= 1020) {
            "vstrF64 offset must be 4-byte aligned in -1020..1020: $offsetBytes"
        }
        val u = if (offsetBytes >= 0) 1 else 0
        val imm8 = abs(offsetBytes) / 4
        buffer.emit32LE(
            (cond.code shl 28) or 0x0D000B00 or (u shl 23) or (base.code shl 16) or (dd.code shl 12) or imm8
        )
    }

    fun vmovGprPairToF64(dm: Arm32FpRegister, rtLo: Arm32Register, rtHi: Arm32Register) {
        buffer.emit32LE(0xEC400B10.toInt() or (rtHi.code shl 16) or (rtLo.code shl 12) or dm.code)
    }

    fun vmovF64ToGprPair(rtLo: Arm32Register, rtHi: Arm32Register, dm: Arm32FpRegister) {
        buffer.emit32LE(0xEC500B10.toInt() or (rtHi.code shl 16) or (rtLo.code shl 12) or dm.code)
    }

    fun vmovGprToS(sIndex: Int, rt: Arm32Register) {
        require(sIndex in 0..31) { "sIndex out of range: $sIndex" }
        val vn = sIndex ushr 1
        val n = sIndex and 1
        buffer.emit32LE(0xEE000A10.toInt() or (vn shl 16) or (rt.code shl 12) or (n shl 7))
    }

    fun vmovSToGpr(rt: Arm32Register, sIndex: Int) {
        require(sIndex in 0..31) { "sIndex out of range: $sIndex" }
        val vn = sIndex ushr 1
        val n = sIndex and 1
        buffer.emit32LE(0xEE100A10.toInt() or (vn shl 16) or (rt.code shl 12) or (n shl 7))
    }

    fun vcvtS32ToF64(dd: Arm32FpRegister, sIndex: Int) {
        require(sIndex in 0..31) { "sIndex out of range: $sIndex" }
        val vm = sIndex ushr 1
        val m = sIndex and 1
        buffer.emit32LE(0xEEB80BC0.toInt() or (dd.code shl 12) or (m shl 5) or vm)
    }

    fun vcvtF64ToS32(sIndex: Int, dm: Arm32FpRegister) {
        require(sIndex in 0..31) { "sIndex out of range: $sIndex" }
        val vd = sIndex ushr 1
        val d = sIndex and 1
        buffer.emit32LE(0xEEBD0BC0.toInt() or (d shl 22) or (vd shl 12) or dm.code)
    }

    fun vcvtF64ToF32(sIndex: Int, dm: Arm32FpRegister) {
        require(sIndex in 0..31) { "sIndex out of range: $sIndex" }
        val vd = sIndex ushr 1
        val d = sIndex and 1
        buffer.emit32LE(0xEEB70BC0.toInt() or (d shl 22) or (vd shl 12) or dm.code)
    }

    fun vcvtF32ToF64(dd: Arm32FpRegister, sIndex: Int) {
        require(sIndex in 0..31) { "sIndex out of range: $sIndex" }
        val vm = sIndex ushr 1
        val m = sIndex and 1
        buffer.emit32LE(0xEEB70AC0.toInt() or (dd.code shl 12) or (m shl 5) or vm)
    }

    private fun emitDpReg(
        cond: Arm32Condition,
        op: Int,
        setFlags: Boolean,
        rn: Int,
        rd: Int,
        rm: Int
    ) {
        val sBit = if (setFlags) (1 shl 20) else 0
        buffer.emit32LE((cond.code shl 28) or (op shl 21) or sBit or (rn shl 16) or (rd shl 12) or rm)
    }

    private fun emitDpImm(
        cond: Arm32Condition,
        op: Int,
        setFlags: Boolean,
        rn: Int,
        rd: Int,
        imm12: Int
    ) {
        val sBit = if (setFlags) (1 shl 20) else 0
        buffer.emit32LE(
            (cond.code shl 28) or (1 shl 25) or (op shl 21) or sBit or (rn shl 16) or (rd shl 12) or imm12
        )
    }

    companion object {
        fun encodeArmImm12(value: Int): Int? {
            for (rot in 0..15) {
                val rotated = if (rot == 0) {
                    value
                } else {
                    (value shl (rot * 2)) or (value ushr (32 - rot * 2))
                }
                if ((rotated and 0xFFFFFF00.toInt()) == 0) {
                    return (rot shl 8) or (rotated and 0xFF)
                }
            }
            return null
        }
    }
}

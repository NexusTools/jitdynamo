package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoLiveInterval
import com.nexustools.jitdynamo.ir.DynamoMemoryFlags
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoRegisterAllocation
import com.nexustools.jitdynamo.ir.DynamoRegisterClass
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoException

/**
 * ARM32 (`armeabi-v7a` / `AndroidArm32Abi`) machine-code backend for [NativeIrCompiler].
 *
 * ABI & Register Discipline:
 * - Entry signature: `int64_t fn(void* framePtr, void* argsPtr)` -> `framePtr` in `R0`, `argsPtr` in `R1`,
 *   64-bit return value in `R0:R1` (low 32 bits in `R0`, high 32 bits in `R1`).
 * - Pinned registers: `R10` (`frameReg`), `R11` (`argsReg`).
 * - Platform register `R9` is strictly reserved and never read or written.
 * - Scratch GPRs: `R0, R1, R2, R3, R12` (`R2, R3` used in `ARM32_LEAF_GPRS` only for leaf functions).
 * - VFPv3-D16 (`D0..D15`): `D0..D2` scratch, `D3..D15` allocatable (`D8..D15` callee-saved).
 * - C-ABI calls follow AAPCS-VFP `softfp` (64-bit ints & `double`s aligned to even GPR pairs
 *   `R0:R1`/`R2:R3` or 8-byte aligned stack slots; `double` returns marshaled from `R0:R1` via `vmov`).
 */
internal class Arm32Backend(
    fn: DynamoFunctionDecl,
    private val abi: NativeCallingConvention.Arm32Abi,
    allocation: DynamoRegisterAllocation,
    intervals: List<DynamoLiveInterval>,
    typePoolMap: Map<DynamoType, Int>,
    paramSlotTypes: Array<DynamoType>,
    frameSlotMap: IntArray,
    frameRegSlotCount: Int,
    moduleContext: NativeModuleCompileContext?,
    pcTable: MutableList<NativePcFrameEntry>,
    useLeafGprPool: Boolean,
    private val enableLoopFuelCheck: Boolean
) : NativeBackendBase(
    fn, allocation, intervals, typePoolMap, paramSlotTypes,
    frameSlotMap, frameRegSlotCount, moduleContext, pcTable
) {
    private val asm = Arm32Assembler()
    private val frameReg = Arm32Register.R10
    private val argsReg = Arm32Register.R11

    private val intPool = if (useLeafGprPool) ARM32_LEAF_GPRS else ARM32_ALLOC_GPRS
    private val fpPool = ARM32_ALLOC_FPS

    private val blockLabels = Array(fn.blocks.size) { b -> asm.createLabel("bb_${b}_${fn.blocks[b].label}") }
    private val catchPadLabels = HashMap<Int, NativeLabel>()
    private val finallyPadLabels = HashMap<Int, NativeLabel>()
    private val epilogueLabel = asm.createLabel("epilogue")

    override fun isAllocatableClass(vReg: Int): Boolean {
        val cls = DynamoRegisterClass.fromType(fn.registerTypes[vReg])
        if (cls == DynamoRegisterClass.FP_REG) return true
        return cls == DynamoRegisterClass.INT_GPR && fn.registerTypes[vReg] != DynamoType.I64
    }

    private fun physInt32OrNull(vReg: Int): Arm32Register? {
        if (!isIntClass(vReg) || fn.registerTypes[vReg] == DynamoType.I64) return null
        val phys = allocation.virtualToPhysical[vReg] ?: return null
        return intPool[phys]
    }

    private fun physFpOrNull(vReg: Int): Arm32FpRegister? {
        if (!isFpClass(vReg)) return null
        val phys = allocation.virtualToPhysical[vReg] ?: return null
        return fpPool[phys]
    }

    private val calleeSavedGprsToSave: List<Arm32Register> = run {
        val used = HashSet<Arm32Register>()
        for ((vReg, physIdx) in allocation.virtualToPhysical) {
            if (isIntClass(vReg) && fn.registerTypes[vReg] != DynamoType.I64) {
                val reg = intPool[physIdx]
                if (reg in abi.calleeSavedGprs) used.add(reg)
            }
        }
        val list = ArrayList<Arm32Register>()
        for (reg in listOf(
            Arm32Register.R4, Arm32Register.R5, Arm32Register.R6,
            Arm32Register.R7, Arm32Register.R8
        )) {
            if (reg in used) list.add(reg)
        }
        list.add(Arm32Register.R10)
        list.add(Arm32Register.R11)
        if (list.size % 2 == 0) {
            // Keep pushed register count even once LR is included so SP stays 8-byte aligned.
            list.add(Arm32Register.R12)
        }
        list.add(Arm32Register.LR)
        list
    }

    private val calleeSavedFpsUsed: List<Arm32FpRegister> = run {
        val used = HashSet<Arm32FpRegister>()
        for ((vReg, physIdx) in allocation.virtualToPhysical) {
            if (isFpClass(vReg)) {
                val fp = fpPool[physIdx]
                if (fp in abi.calleeSavedFps) used.add(fp)
            }
        }
        used.sortedBy { it.code }
    }

    private val maxOutgoingCArgBytes: Int = if (hasAnyTrampolineOrCall || mayInternHandles || maxDirectCalleeFrameBytes > 0) 24 else 0
    private val calleeArgsOffset = maxOutgoingCArgBytes
    private val calleeFrameOffset = calleeArgsOffset + maxDirectCalleeArgsBytes
    private val spReserveBytes = alignUp8(maxOutgoingCArgBytes + maxDirectCalleeArgsBytes + maxDirectCalleeFrameBytes)

    fun emit(): ByteArray {
        emitPrologue()

        for (catchBlock in tryCatchBlocks) {
            catchPadLabels[catchBlock] = asm.createLabel("catch_pad_$catchBlock")
        }
        for (finBlock in finallyBlocks) {
            if (finBlock !in catchPadLabels) {
                finallyPadLabels[finBlock] = asm.createLabel("finally_pad_$finBlock")
            }
        }

        var globalPos = 0
        for (b in fn.blocks.indices) {
            val block = fn.blocks[b]
            asm.bind(blockLabels[b])
            for (instr in block.instructions) {
                emitInstruction(b, globalPos, instr)
                globalPos++
            }
        }

        for (catchBlock in tryCatchBlocks.sorted()) {
            asm.bind(catchPadLabels.getValue(catchBlock))
            storeFrameHeaderZero64(NativeFrameLayout.SLOT_EXC_FLAG)
            reloadLiveRegs(liveAllocatedRegsAt(blockStart[catchBlock]))
            asm.b(blockLabels[catchBlock])
        }
        for (finBlock in finallyBlocks.sorted()) {
            val padLabel = finallyPadLabels[finBlock] ?: continue
            asm.bind(padLabel)
            storeFrameHeaderZero64(NativeFrameLayout.SLOT_EXC_FLAG)
            reloadLiveRegs(liveAllocatedRegsAt(blockStart[finBlock]))
            asm.b(blockLabels[finBlock])
        }

        asm.bind(epilogueLabel)
        emitEpilogue()
        return asm.toByteArray()
    }

    private fun isCallerSavedReg(vReg: Int): Boolean {
        val intPhys = physInt32OrNull(vReg)
        if (intPhys != null) return intPhys in abi.callerSavedGprs
        val fpPhys = physFpOrNull(vReg)
        if (fpPhys != null) return fpPhys in abi.callerSavedFps
        return false
    }

    private fun adjustSpSub(bytes: Int) {
        var remaining = bytes
        while (remaining > 0) {
            val chunk = minOf(remaining, 1020)
            val enc = Arm32Assembler.encodeArmImm12(chunk)
            if (enc != null) {
                asm.subImm(Arm32Register.SP, Arm32Register.SP, chunk)
                remaining -= chunk
            } else {
                asm.movImm32(Arm32Register.R12, remaining)
                asm.subReg(Arm32Register.SP, Arm32Register.SP, Arm32Register.R12)
                remaining = 0
            }
        }
    }

    private fun adjustSpAdd(bytes: Int) {
        var remaining = bytes
        while (remaining > 0) {
            val chunk = minOf(remaining, 1020)
            val enc = Arm32Assembler.encodeArmImm12(chunk)
            if (enc != null) {
                asm.addImm(Arm32Register.SP, Arm32Register.SP, chunk)
                remaining -= chunk
            } else {
                asm.movImm32(Arm32Register.R12, remaining)
                asm.addReg(Arm32Register.SP, Arm32Register.SP, Arm32Register.R12)
                remaining = 0
            }
        }
    }

    private fun emitPrologue() {
        asm.push(calleeSavedGprsToSave)
        if (calleeSavedFpsUsed.isNotEmpty()) {
            // Save contiguous range from D8..maxUsed so VPUSH/VPOP stays valid and 8-byte aligned.
            val maxFp = calleeSavedFpsUsed.maxOf { it.code }
            asm.vpushF64(Arm32FpRegister.D8, maxFp - Arm32FpRegister.D8.code + 1)
        }
        if (spReserveBytes > 0) {
            adjustSpSub(spReserveBytes)
        }
        asm.movReg(frameReg, Arm32Register.R0)
        asm.movReg(argsReg, Arm32Register.R1)
    }

    private fun emitEpilogue() {
        if (spReserveBytes > 0) {
            adjustSpAdd(spReserveBytes)
        }
        if (calleeSavedFpsUsed.isNotEmpty()) {
            val maxFp = calleeSavedFpsUsed.maxOf { it.code }
            asm.vpopF64(Arm32FpRegister.D8, maxFp - Arm32FpRegister.D8.code + 1)
        }
        val popList = calleeSavedGprsToSave.map { if (it == Arm32Register.LR) Arm32Register.PC else it }
        asm.pop(popList)
    }

    private fun computeAddr(base: Arm32Register, offsetBytes: Int, scratch: Arm32Register): Arm32Register {
        asm.movImm32(scratch, offsetBytes)
        asm.addReg(scratch, base, scratch)
        return scratch
    }

    private fun loadWordOffset(dst: Arm32Register, base: Arm32Register, offsetBytes: Int, addrScratch: Arm32Register = Arm32Register.R12) {
        if (offsetBytes in -4095..4095) {
            asm.ldrImm(dst, base, offsetBytes)
        } else {
            val addr = computeAddr(base, offsetBytes, addrScratch)
            asm.ldrImm(dst, addr, 0)
        }
    }

    private fun storeWordOffset(src: Arm32Register, base: Arm32Register, offsetBytes: Int, addrScratch: Arm32Register = Arm32Register.R12) {
        if (offsetBytes in -4095..4095) {
            asm.strImm(src, base, offsetBytes)
        } else {
            val addr = computeAddr(base, offsetBytes, addrScratch)
            asm.strImm(src, addr, 0)
        }
    }

    private fun loadPairOffset(
        dstLo: Arm32Register,
        dstHi: Arm32Register,
        base: Arm32Register,
        offsetBytes: Int,
        addrScratch: Arm32Register = Arm32Register.R12
    ) {
        if (offsetBytes in -4091..4091) {
            asm.ldrImm(dstLo, base, offsetBytes)
            asm.ldrImm(dstHi, base, offsetBytes + 4)
        } else {
            val addr = computeAddr(base, offsetBytes, addrScratch)
            asm.ldrImm(dstLo, addr, 0)
            asm.ldrImm(dstHi, addr, 4)
        }
    }

    private fun storePairOffset(
        srcLo: Arm32Register,
        srcHi: Arm32Register,
        base: Arm32Register,
        offsetBytes: Int,
        addrScratch: Arm32Register = Arm32Register.R12
    ) {
        if (offsetBytes in -4091..4091) {
            asm.strImm(srcLo, base, offsetBytes)
            asm.strImm(srcHi, base, offsetBytes + 4)
        } else {
            val addr = computeAddr(base, offsetBytes, addrScratch)
            asm.strImm(srcLo, addr, 0)
            asm.strImm(srcHi, addr, 4)
        }
    }

    private fun loadFpOffset(dst: Arm32FpRegister, base: Arm32Register, offsetBytes: Int, addrScratch: Arm32Register = Arm32Register.R12) {
        if (offsetBytes % 4 == 0 && offsetBytes in -1020..1020) {
            asm.vldrF64(dst, base, offsetBytes)
        } else {
            val addr = computeAddr(base, offsetBytes, addrScratch)
            asm.vldrF64(dst, addr, 0)
        }
    }

    private fun storeFpOffset(src: Arm32FpRegister, base: Arm32Register, offsetBytes: Int, addrScratch: Arm32Register = Arm32Register.R12) {
        if (offsetBytes % 4 == 0 && offsetBytes in -1020..1020) {
            asm.vstrF64(src, base, offsetBytes)
        } else {
            val addr = computeAddr(base, offsetBytes, addrScratch)
            asm.vstrF64(src, addr, 0)
        }
    }

    private fun leaOffset(dst: Arm32Register, base: Arm32Register, offsetBytes: Int) {
        val enc = Arm32Assembler.encodeArmImm12(offsetBytes)
        when {
            offsetBytes == 0 -> if (dst != base) asm.movReg(dst, base)
            enc != null -> asm.addImm(dst, base, offsetBytes)
            else -> {
                asm.movImm32(Arm32Register.R12, offsetBytes)
                asm.addReg(dst, base, Arm32Register.R12)
            }
        }
    }

    private fun loadFrameHeaderWord(dst: Arm32Register, slot: Int) {
        asm.ldrImm(dst, frameReg, slot * 8)
    }

    private fun storeFrameHeaderWord(slot: Int, src: Arm32Register) {
        asm.strImm(src, frameReg, slot * 8)
    }

    private fun storeFrameHeaderZero64(slot: Int, zeroScratch: Arm32Register = Arm32Register.R12) {
        asm.movImm32(zeroScratch, 0)
        asm.strImm(zeroScratch, frameReg, slot * 8)
        asm.strImm(zeroScratch, frameReg, slot * 8 + 4)
    }

    private fun storeFrameHeaderImm64(slot: Int, value: Long, scratch: Arm32Register = Arm32Register.R12) {
        asm.movImm32(scratch, value.toInt())
        asm.strImm(scratch, frameReg, slot * 8)
        asm.movImm32(scratch, (value ushr 32).toInt())
        asm.strImm(scratch, frameReg, slot * 8 + 4)
    }

    private fun normalizeInt32InGpr(type: DynamoType, reg: Arm32Register) {
        when (type) {
            DynamoType.Bool -> {
                asm.cmpImm(reg, 0)
                asm.movImm32(reg, 1, Arm32Condition.NE)
                asm.movImm32(reg, 0, Arm32Condition.EQ)
            }
            DynamoType.I8 -> asm.sxtb(reg, reg)
            DynamoType.U8 -> asm.uxtb(reg, reg)
            DynamoType.I16 -> asm.sxth(reg, reg)
            else -> Unit
        }
    }

    private fun loadInt32(dst: Arm32Register, vReg: Int) {
        val phys = physInt32OrNull(vReg)
        if (phys != null) {
            if (phys != dst) asm.movReg(dst, phys)
        } else {
            loadWordOffset(dst, frameReg, frameSlotOffset(vReg))
        }
    }

    private fun storeInt32(vReg: Int, src: Arm32Register) {
        val type = fn.registerTypes[vReg]
        normalizeInt32InGpr(type, src)
        val phys = physInt32OrNull(vReg)
        if (phys != null) {
            if (phys != src) asm.movReg(phys, src)
        } else {
            storeWordOffset(src, frameReg, frameSlotOffset(vReg))
            if (type == DynamoType.I64) {
                asm.asrImm(Arm32Register.R12, src, 31)
                storeWordOffset(Arm32Register.R12, frameReg, frameSlotOffset(vReg) + 4, addrScratch = Arm32Register.R3)
            } else {
                val hiZero = if (type == DynamoType.Bool || type == DynamoType.U8) 0 else -1
                if (hiZero == 0) {
                    asm.movImm32(Arm32Register.R12, 0)
                } else {
                    asm.asrImm(Arm32Register.R12, src, 31)
                }
                storeWordOffset(Arm32Register.R12, frameReg, frameSlotOffset(vReg) + 4, addrScratch = Arm32Register.R3)
            }
        }
    }

    private fun loadInt64(dstLo: Arm32Register, dstHi: Arm32Register, vReg: Int) {
        val type = fn.registerTypes[vReg]
        if (type == DynamoType.I64) {
            loadPairOffset(dstLo, dstHi, frameReg, frameSlotOffset(vReg))
        } else {
            loadInt32(dstLo, vReg)
            if (type == DynamoType.Bool || type == DynamoType.U8) {
                asm.movImm32(dstHi, 0)
            } else {
                asm.asrImm(dstHi, dstLo, 31)
            }
        }
    }

    private fun storeInt64(vReg: Int, srcLo: Arm32Register, srcHi: Arm32Register) {
        val type = fn.registerTypes[vReg]
        if (type == DynamoType.I64) {
            storePairOffset(srcLo, srcHi, frameReg, frameSlotOffset(vReg))
        } else {
            storeInt32(vReg, srcLo)
        }
    }

    private fun loadFp(dst: Arm32FpRegister, vReg: Int) {
        val phys = physFpOrNull(vReg)
        if (phys != null) {
            if (phys != dst) asm.vmovF64(dst, phys)
        } else {
            loadFpOffset(dst, frameReg, frameSlotOffset(vReg))
        }
    }

    private fun storeFp(vReg: Int, src: Arm32FpRegister) {
        if (fn.registerTypes[vReg] == DynamoType.F32) {
            val sScratch = Arm32FpRegister.D2.code * 2
            asm.vcvtF64ToF32(sScratch, src)
            asm.vcvtF32ToF64(src, sScratch)
        }
        val phys = physFpOrNull(vReg)
        if (phys != null) {
            if (phys != src) asm.vmovF64(phys, src)
        } else {
            storeFpOffset(src, frameReg, frameSlotOffset(vReg))
        }
    }

    private fun loadFrameRawWord(dst: Arm32Register, vReg: Int) {
        loadWordOffset(dst, frameReg, frameSlotOffset(vReg))
    }

    private fun storeFrameRawHandle(vReg: Int, src: Arm32Register) {
        storeWordOffset(src, frameReg, frameSlotOffset(vReg))
        asm.movImm32(Arm32Register.R12, 0)
        storeWordOffset(Arm32Register.R12, frameReg, frameSlotOffset(vReg) + 4, addrScratch = Arm32Register.R3)
    }

    private fun flushRegList(regs: Collection<Int>) {
        for (vReg in regs) {
            val intPhys = physInt32OrNull(vReg)
            if (intPhys != null) {
                storeWordOffset(intPhys, frameReg, frameSlotOffset(vReg))
                val type = fn.registerTypes[vReg]
                if (type == DynamoType.Bool || type == DynamoType.U8) {
                    asm.movImm32(Arm32Register.R12, 0)
                } else {
                    asm.asrImm(Arm32Register.R12, intPhys, 31)
                }
                storeWordOffset(Arm32Register.R12, frameReg, frameSlotOffset(vReg) + 4, addrScratch = Arm32Register.R3)
                continue
            }
            val fpPhys = physFpOrNull(vReg)
            if (fpPhys != null) {
                storeFpOffset(fpPhys, frameReg, frameSlotOffset(vReg))
            }
        }
    }

    private fun reloadLiveRegs(liveRegs: List<Int>, skipReg: Int = -1, callerSavedOnly: Boolean = false) {
        for (vReg in liveRegs) {
            if (vReg == skipReg) continue
            if (callerSavedOnly && !isCallerSavedReg(vReg)) continue
            val intPhys = physInt32OrNull(vReg)
            if (intPhys != null) {
                loadWordOffset(intPhys, frameReg, frameSlotOffset(vReg))
                continue
            }
            val fpPhys = physFpOrNull(vReg)
            if (fpPhys != null) {
                loadFpOffset(fpPhys, frameReg, frameSlotOffset(vReg))
            }
        }
    }

    private fun stageArgRegs(argRegs: IntArray) {
        for (i in argRegs.indices) {
            asm.movImm32(Arm32Register.R0, argRegs[i])
            asm.asrImm(Arm32Register.R1, Arm32Register.R0, 31)
            storePairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, argStagingOffset(i))
        }
    }

    private fun emitRecordPcAndBlock(blockId: Int, line: Int) {
        val pcOffset = asm.buffer.size
        recordPcEntry(pcOffset, blockId, line)
        storeFrameHeaderImm64(NativeFrameLayout.SLOT_CUR_PC, pcOffset.toLong())
        if (fn.tryRegions.isNotEmpty()) {
            storeFrameHeaderImm64(NativeFrameLayout.SLOT_CUR_BLOCK, blockId.toLong())
        }
    }

    private fun marshalAapcs32Args(args: List<ArgValue>) {
        var ncrn = 0
        var nsaa = 0
        for (arg in args) {
            when (arg) {
                ArgValue.FramePtr -> {
                    if (ncrn <= 3) {
                        asm.movReg(abi.argGprs[ncrn], frameReg)
                        ncrn++
                    } else {
                        asm.strImm(frameReg, Arm32Register.SP, nsaa)
                        nsaa += 4
                    }
                }
                is ArgValue.Imm -> {
                    val v32 = arg.value.toInt()
                    if (ncrn <= 3) {
                        asm.movImm32(abi.argGprs[ncrn], v32)
                        ncrn++
                    } else {
                        asm.movImm32(Arm32Register.R12, v32)
                        asm.strImm(Arm32Register.R12, Arm32Register.SP, nsaa)
                        nsaa += 4
                    }
                }
                is ArgValue.Imm64 -> {
                    if (ncrn % 2 != 0) ncrn++
                    val lo = arg.value.toInt()
                    val hi = (arg.value ushr 32).toInt()
                    if (ncrn <= 2) {
                        asm.movImm32(abi.argGprs[ncrn], lo)
                        asm.movImm32(abi.argGprs[ncrn + 1], hi)
                        ncrn += 2
                    } else {
                        ncrn = 4
                        nsaa = alignUp8(nsaa)
                        asm.movImm32(Arm32Register.R12, lo)
                        asm.strImm(Arm32Register.R12, Arm32Register.SP, nsaa)
                        asm.movImm32(Arm32Register.R12, hi)
                        asm.strImm(Arm32Register.R12, Arm32Register.SP, nsaa + 4)
                        nsaa += 8
                    }
                }
            }
        }
    }

    private fun emitTrampolineCall(
        blockId: Int,
        pos: Int,
        tableIndex: Int,
        args: List<ArgValue>,
        line: Int = -1,
        skipReloadReg: Int = -1,
        preserveReturnInTempSlot: Boolean = false,
        noThrow: Boolean = false,
        inputRegsReadByTrampoline: IntArray = IntArray(0),
        dstWrittenByTrampoline: Int = -1
    ) {
        val liveRegs = liveAllocatedRegsAt(pos)
        val mayCatchHere = !noThrow && regionsByBlock[blockId].isNotEmpty()
        if (mayCatchHere) {
            flushRegList(liveRegs)
        } else {
            val toFlush = LinkedHashSet<Int>()
            for (r in inputRegsReadByTrampoline) {
                if (r >= 0 && isAllocatableClass(r) && r in allocation.virtualToPhysical) {
                    toFlush.add(r)
                }
            }
            for (r in liveRegs) {
                if (isCallerSavedReg(r)) toFlush.add(r)
            }
            if (toFlush.isNotEmpty()) flushRegList(toFlush)
        }

        if (!noThrow) {
            emitRecordPcAndBlock(blockId, line)
        }

        marshalAapcs32Args(args)

        loadFrameHeaderWord(Arm32Register.R12, NativeFrameLayout.SLOT_CALL_TABLE)
        asm.ldrImm(Arm32Register.R12, Arm32Register.R12, tableIndex * 8)
        asm.blx(Arm32Register.R12)

        if (preserveReturnInTempSlot) {
            storePairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        }

        if (!noThrow) {
            emitExceptionCheck(blockId)
        }

        reloadLiveRegs(liveRegs, skipReg = skipReloadReg, callerSavedOnly = true)
        if (dstWrittenByTrampoline >= 0 && dstWrittenByTrampoline != skipReloadReg &&
            dstWrittenByTrampoline in allocation.virtualToPhysical &&
            !isCallerSavedReg(dstWrittenByTrampoline)
        ) {
            val intPhys = physInt32OrNull(dstWrittenByTrampoline)
            if (intPhys != null) {
                loadWordOffset(intPhys, frameReg, frameSlotOffset(dstWrittenByTrampoline))
            } else {
                val fpPhys = physFpOrNull(dstWrittenByTrampoline)
                if (fpPhys != null) {
                    loadFpOffset(fpPhys, frameReg, frameSlotOffset(dstWrittenByTrampoline))
                }
            }
        }
    }

    private fun emitExceptionCheck(blockId: Int) {
        val noExc = asm.createLabel("no_exc")
        loadFrameHeaderWord(Arm32Register.R2, NativeFrameLayout.SLOT_EXC_FLAG)
        asm.cmpImm(Arm32Register.R2, 0)
        asm.b(noExc, Arm32Condition.EQ)

        val candidateTargets = regionsByBlock[blockId]
        if (candidateTargets.isEmpty()) {
            asm.b(epilogueLabel)
        } else {
            loadFrameHeaderWord(Arm32Register.R2, NativeFrameLayout.SLOT_CATCH_BLOCK)
            for (target in candidateTargets) {
                val pad = catchPadLabels[target] ?: finallyPadLabels[target] ?: continue
                asm.movImm32(Arm32Register.R3, target)
                asm.cmpReg(Arm32Register.R2, Arm32Register.R3)
                asm.b(pad, Arm32Condition.EQ)
            }
            asm.b(epilogueLabel)
        }
        asm.bind(noExc)
    }

    private fun emitJumpToBlock(fromBlock: Int, pos: Int, targetBlock: Int, line: Int) {
        if (needsFinallyCheckOnBranch(fromBlock, targetBlock)) {
            val liveRegs = liveAllocatedRegsAt(pos)
            flushRegList(liveRegs)
            emitRecordPcAndBlock(fromBlock, line)
            asm.movReg(Arm32Register.R0, frameReg)
            asm.movImm32(Arm32Register.R1, fromBlock)
            asm.movImm32(Arm32Register.R2, targetBlock)
            loadFrameHeaderWord(Arm32Register.R12, NativeFrameLayout.SLOT_CALL_TABLE)
            asm.ldrImm(Arm32Register.R12, Arm32Register.R12, NativeFrameLayout.FN_FINALLY_BRANCH * 8)
            asm.blx(Arm32Register.R12)

            asm.movImm32(Arm32Register.R2, -1)
            asm.cmpReg(Arm32Register.R0, Arm32Register.R2)
            val notDone = asm.createLabel("fin_not_done")
            asm.b(notDone, Arm32Condition.NE)
            loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            asm.b(epilogueLabel)
            asm.bind(notDone)
            asm.movReg(Arm32Register.R3, Arm32Register.R0)
            for (cand in finallyDispatchTargetsByBlock[fromBlock]) {
                val nextLbl = asm.createLabel("fin_next_$cand")
                asm.movImm32(Arm32Register.R2, cand)
                asm.cmpReg(Arm32Register.R3, Arm32Register.R2)
                asm.b(nextLbl, Arm32Condition.NE)
                reloadLiveRegs(liveAllocatedRegsAt(blockStart[cand]))
                asm.b(blockLabels[cand])
                asm.bind(nextLbl)
            }
            asm.b(blockLabels[targetBlock])
            return
        }

        if (targetBlock <= fromBlock && enableLoopFuelCheck) {
            val skipFuel = asm.createLabel("skip_loop_fuel")
            val exhaustedFuel = asm.createLabel("exhausted_loop_fuel")
            loadPairOffset(Arm32Register.R2, Arm32Register.R3, frameReg, NativeFrameLayout.SLOT_LOOP_FUEL * 8)
            asm.subImm(Arm32Register.R2, Arm32Register.R2, 1, setFlags = true)
            asm.sbcImm(Arm32Register.R3, Arm32Register.R3, 0, setFlags = false)
            storePairOffset(Arm32Register.R2, Arm32Register.R3, frameReg, NativeFrameLayout.SLOT_LOOP_FUEL * 8)
            asm.cmpImm(Arm32Register.R3, 0)
            asm.b(exhaustedFuel, Arm32Condition.LT)
            asm.b(skipFuel, Arm32Condition.GT)
            asm.cmpImm(Arm32Register.R2, 0)
            asm.b(skipFuel, Arm32Condition.NE)
            asm.bind(exhaustedFuel)
            emitTrampolineCall(
                blockId = fromBlock,
                pos = pos,
                tableIndex = NativeFrameLayout.FN_LOOP_FUEL_EXHAUSTED,
                args = listOf(ArgValue.FramePtr)
            )
            asm.bind(skipFuel)
        }
        if (targetBlock <= fromBlock && mayInternHandles) {
            val skipReset = asm.createLabel("skip_handle_reset")
            loadFrameHeaderWord(Arm32Register.R2, NativeFrameLayout.SLOT_HANDLE_COUNT_PTR)
            asm.cmpImm(Arm32Register.R2, 0)
            asm.b(skipReset, Arm32Condition.EQ)
            asm.ldrImm(Arm32Register.R2, Arm32Register.R2, 0)
            loadFrameHeaderWord(Arm32Register.R3, NativeFrameLayout.SLOT_HANDLE_LIMIT)
            asm.cmpReg(Arm32Register.R2, Arm32Register.R3)
            asm.b(skipReset, Arm32Condition.LE)
            emitTrampolineCall(
                blockId = fromBlock,
                pos = pos,
                tableIndex = NativeFrameLayout.FN_RESET_BACKEDGE_HANDLES,
                args = listOf(ArgValue.FramePtr, ArgValue.Imm(targetBlock.toLong())),
                noThrow = true
            )
            asm.bind(skipReset)
        }
        asm.b(blockLabels[targetBlock])
    }

    private fun emitInstruction(blockId: Int, pos: Int, instr: DynamoInstruction) {
        when (instr.opcode) {
            DynamoOpcode.NOP -> Unit

            DynamoOpcode.MOVE -> emitMove(blockId, pos, instr)

            DynamoOpcode.CONST_I32 -> {
                val raw = resolveIntConst(instr).toInt()
                when {
                    isIntClass(instr.dst) && fn.registerTypes[instr.dst] != DynamoType.I64 -> {
                        asm.movImm32(Arm32Register.R0, raw)
                        storeInt32(instr.dst, Arm32Register.R0)
                    }
                    isIntClass(instr.dst) -> {
                        asm.movImm32(Arm32Register.R0, raw)
                        asm.asrImm(Arm32Register.R1, Arm32Register.R0, 31)
                        storeInt64(instr.dst, Arm32Register.R0, Arm32Register.R1)
                    }
                    isFpClass(instr.dst) -> {
                        val bits = raw.toDouble().toRawBits()
                        asm.movImm32(Arm32Register.R0, bits.toInt())
                        asm.movImm32(Arm32Register.R1, (bits ushr 32).toInt())
                        asm.vmovGprPairToF64(Arm32FpRegister.D0, Arm32Register.R0, Arm32Register.R1)
                        storeFp(instr.dst, Arm32FpRegister.D0)
                    }
                    else -> {
                        emitTrampolineCall(
                            blockId, pos, NativeFrameLayout.FN_BOX,
                            listOf(
                                ArgValue.FramePtr,
                                ArgValue.Imm(NativeFrameLayout.BOX_KIND_I32.toLong()),
                                ArgValue.Imm64(raw.toLong()),
                                ArgValue.Imm(instr.dst.toLong())
                            ),
                            noThrow = true
                        )
                    }
                }
            }

            DynamoOpcode.CONST_I64 -> {
                val raw = resolveIntConst(instr)
                when {
                    isIntClass(instr.dst) && fn.registerTypes[instr.dst] != DynamoType.I64 -> {
                        asm.movImm32(Arm32Register.R0, raw.toInt())
                        storeInt32(instr.dst, Arm32Register.R0)
                    }
                    isIntClass(instr.dst) -> {
                        asm.movImm32(Arm32Register.R0, raw.toInt())
                        asm.movImm32(Arm32Register.R1, (raw ushr 32).toInt())
                        storeInt64(instr.dst, Arm32Register.R0, Arm32Register.R1)
                    }
                    isFpClass(instr.dst) -> {
                        val bits = raw.toDouble().toRawBits()
                        asm.movImm32(Arm32Register.R0, bits.toInt())
                        asm.movImm32(Arm32Register.R1, (bits ushr 32).toInt())
                        asm.vmovGprPairToF64(Arm32FpRegister.D0, Arm32Register.R0, Arm32Register.R1)
                        storeFp(instr.dst, Arm32FpRegister.D0)
                    }
                    else -> {
                        emitTrampolineCall(
                            blockId, pos, NativeFrameLayout.FN_BOX,
                            listOf(
                                ArgValue.FramePtr,
                                ArgValue.Imm(NativeFrameLayout.BOX_KIND_I64.toLong()),
                                ArgValue.Imm64(raw),
                                ArgValue.Imm(instr.dst.toLong())
                            ),
                            noThrow = true
                        )
                    }
                }
            }

            DynamoOpcode.CONST_F64 -> {
                val bits = resolveDoubleConst(instr).toRawBits()
                when {
                    isFpClass(instr.dst) -> {
                        asm.movImm32(Arm32Register.R0, bits.toInt())
                        asm.movImm32(Arm32Register.R1, (bits ushr 32).toInt())
                        asm.vmovGprPairToF64(Arm32FpRegister.D0, Arm32Register.R0, Arm32Register.R1)
                        storeFp(instr.dst, Arm32FpRegister.D0)
                    }
                    isIntClass(instr.dst) -> {
                        val asLong = Double.fromBits(bits).toLong()
                        asm.movImm32(Arm32Register.R0, asLong.toInt())
                        asm.movImm32(Arm32Register.R1, (asLong ushr 32).toInt())
                        storeInt64(instr.dst, Arm32Register.R0, Arm32Register.R1)
                    }
                    else -> {
                        emitTrampolineCall(
                            blockId, pos, NativeFrameLayout.FN_BOX,
                            listOf(
                                ArgValue.FramePtr,
                                ArgValue.Imm(NativeFrameLayout.BOX_KIND_F64.toLong()),
                                ArgValue.Imm64(bits),
                                ArgValue.Imm(instr.dst.toLong())
                            ),
                            noThrow = true
                        )
                    }
                }
            }

            DynamoOpcode.CONST_BOOL -> {
                val raw = if (instr.immBool) 1 else 0
                when {
                    isIntClass(instr.dst) && fn.registerTypes[instr.dst] != DynamoType.I64 -> {
                        asm.movImm32(Arm32Register.R0, raw)
                        storeInt32(instr.dst, Arm32Register.R0)
                    }
                    isIntClass(instr.dst) -> {
                        asm.movImm32(Arm32Register.R0, raw)
                        asm.movImm32(Arm32Register.R1, 0)
                        storeInt64(instr.dst, Arm32Register.R0, Arm32Register.R1)
                    }
                    isFpClass(instr.dst) -> {
                        val bits = (if (instr.immBool) 1.0 else 0.0).toRawBits()
                        asm.movImm32(Arm32Register.R0, bits.toInt())
                        asm.movImm32(Arm32Register.R1, (bits ushr 32).toInt())
                        asm.vmovGprPairToF64(Arm32FpRegister.D0, Arm32Register.R0, Arm32Register.R1)
                        storeFp(instr.dst, Arm32FpRegister.D0)
                    }
                    else -> {
                        emitTrampolineCall(
                            blockId, pos, NativeFrameLayout.FN_BOX,
                            listOf(
                                ArgValue.FramePtr,
                                ArgValue.Imm(NativeFrameLayout.BOX_KIND_BOOL.toLong()),
                                ArgValue.Imm64(raw.toLong()),
                                ArgValue.Imm(instr.dst.toLong())
                            ),
                            noThrow = true
                        )
                    }
                }
            }

            DynamoOpcode.CONST_STR -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_CONST_STR,
                listOf(ArgValue.FramePtr, ArgValue.Imm(instr.constIndex.toLong()), ArgValue.Imm(instr.dst.toLong())),
                noThrow = true, dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.CONST_BYTES -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_CONST_BYTES,
                listOf(ArgValue.FramePtr, ArgValue.Imm(instr.constIndex.toLong()), ArgValue.Imm(instr.dst.toLong())),
                noThrow = true, dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.LOAD_PRECOMPILED_REGEX -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_LOAD_PRECOMPILED_REGEX,
                listOf(ArgValue.FramePtr, ArgValue.Imm(instr.constIndex.toLong()), ArgValue.Imm(instr.dst.toLong())),
                line = instr.line, dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.LOAD_FORMAT_TEMPLATE -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_LOAD_FORMAT_TEMPLATE,
                listOf(ArgValue.FramePtr, ArgValue.Imm(instr.constIndex.toLong()), ArgValue.Imm(instr.dst.toLong())),
                line = instr.line, dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.LOAD_PRECOMPILED_OBJECT -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_LOAD_PRECOMPILED_OBJECT,
                listOf(ArgValue.FramePtr, ArgValue.Imm(instr.constIndex.toLong()), ArgValue.Imm(instr.dst.toLong())),
                line = instr.line, dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.CONST_NULL -> {
                when {
                    isObjClass(instr.dst) -> {
                        asm.movImm32(Arm32Register.R0, 0)
                        storeFrameRawHandle(instr.dst, Arm32Register.R0)
                    }
                    isIntClass(instr.dst) -> {
                        asm.movImm32(Arm32Register.R0, 0)
                        asm.movImm32(Arm32Register.R1, 0)
                        storeInt64(instr.dst, Arm32Register.R0, Arm32Register.R1)
                    }
                    else -> {
                        asm.movImm32(Arm32Register.R0, 0)
                        asm.movImm32(Arm32Register.R1, 0)
                        asm.vmovGprPairToF64(Arm32FpRegister.D0, Arm32Register.R0, Arm32Register.R1)
                        storeFp(instr.dst, Arm32FpRegister.D0)
                    }
                }
            }

            DynamoOpcode.LOAD_PARAM -> {
                val idx = instr.immLong.toInt()
                val argOffset = idx * 8
                val slotType = paramSlotTypes.getOrElse(idx) { DynamoType.Dynamic }
                val slotCls = DynamoRegisterClass.fromType(slotType)
                val dstType = fn.registerTypes[instr.dst]
                val dstCls = DynamoRegisterClass.fromType(dstType)
                if (slotCls == dstCls) {
                    when (dstCls) {
                        DynamoRegisterClass.INT_GPR -> {
                            if (dstType == DynamoType.I64) {
                                loadPairOffset(Arm32Register.R0, Arm32Register.R1, argsReg, argOffset)
                                storeInt64(instr.dst, Arm32Register.R0, Arm32Register.R1)
                            } else {
                                val phys = physInt32OrNull(instr.dst)
                                if (phys != null) {
                                    loadWordOffset(phys, argsReg, argOffset)
                                    normalizeInt32InGpr(dstType, phys)
                                } else {
                                    loadWordOffset(Arm32Register.R0, argsReg, argOffset)
                                    storeInt32(instr.dst, Arm32Register.R0)
                                }
                            }
                        }
                        DynamoRegisterClass.FP_REG -> {
                            val phys = physFpOrNull(instr.dst)
                            if (phys != null && dstType != DynamoType.F32) {
                                loadFpOffset(phys, argsReg, argOffset)
                            } else {
                                loadFpOffset(Arm32FpRegister.D0, argsReg, argOffset)
                                storeFp(instr.dst, Arm32FpRegister.D0)
                            }
                        }
                        DynamoRegisterClass.OBJ_REF -> {
                            loadWordOffset(Arm32Register.R0, argsReg, argOffset)
                            storeFrameRawHandle(instr.dst, Arm32Register.R0)
                        }
                    }
                } else {
                    loadPairOffset(Arm32Register.R0, Arm32Register.R1, argsReg, argOffset)
                    storePairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, frameSlotOffset(instr.dst))
                }
            }

            DynamoOpcode.LOAD_THIS -> {
                loadFrameHeaderWord(Arm32Register.R0, NativeFrameLayout.SLOT_RECEIVER_HANDLE)
                when {
                    isObjClass(instr.dst) -> storeFrameRawHandle(instr.dst, Arm32Register.R0)
                    isIntClass(instr.dst) -> {
                        asm.asrImm(Arm32Register.R1, Arm32Register.R0, 31)
                        storeInt64(instr.dst, Arm32Register.R0, Arm32Register.R1)
                    }
                    else -> {
                        asm.movImm32(Arm32Register.R1, 0)
                        asm.vmovGprPairToF64(Arm32FpRegister.D0, Arm32Register.R0, Arm32Register.R1)
                        storeFp(instr.dst, Arm32FpRegister.D0)
                    }
                }
            }

            // ---- 32-bit Integer Operations ----
            DynamoOpcode.ADD_I32 -> emitBinaryI32Direct(blockId, pos, instr) { d, a, b -> asm.addReg(d, a, b) }
            DynamoOpcode.SUB_I32 -> emitBinaryI32Direct(blockId, pos, instr) { d, a, b -> asm.subReg(d, a, b) }
            DynamoOpcode.MUL_I32 -> emitBinaryI32Direct(blockId, pos, instr) { d, a, b -> asm.mul(d, a, b) }
            DynamoOpcode.AND_I32 -> emitBinaryI32Direct(blockId, pos, instr) { d, a, b -> asm.andReg(d, a, b) }
            DynamoOpcode.OR_I32 -> emitBinaryI32Direct(blockId, pos, instr) { d, a, b -> asm.orrReg(d, a, b) }
            DynamoOpcode.XOR_I32 -> emitBinaryI32Direct(blockId, pos, instr) { d, a, b -> asm.eorReg(d, a, b) }
            DynamoOpcode.SHL_I32 -> emitShiftI32(blockId, pos, instr, kind = 0)
            DynamoOpcode.SHR_I32 -> emitShiftI32(blockId, pos, instr, kind = 1)
            DynamoOpcode.USHR_I32 -> emitShiftI32(blockId, pos, instr, kind = 2)
            DynamoOpcode.DIV_I32, DynamoOpcode.REM_I32 -> emitDivRemI32(blockId, pos, instr)

            DynamoOpcode.NEG_I32 -> {
                val physD = physInt32OrNull(instr.dst)
                val physA = physInt32OrNull(instr.srcA)
                if (physD != null && isIntClass(instr.srcA) && fn.registerTypes[instr.srcA] != DynamoType.I64) {
                    val src = physA ?: Arm32Register.R0.also { loadInt32(it, instr.srcA) }
                    asm.negReg(physD, src)
                    normalizeInt32InGpr(fn.registerTypes[instr.dst], physD)
                } else {
                    loadInt32Operand(blockId, pos, Arm32Register.R0, instr.srcA, instr.line)
                    asm.negReg(Arm32Register.R0, Arm32Register.R0)
                    storeInt32Result(blockId, pos, instr.dst, Arm32Register.R0, instr.line)
                }
            }

            DynamoOpcode.CMP_I32 -> {
                val physA = physInt32OrNull(instr.srcA)
                val physB = physInt32OrNull(instr.srcB)
                if (physA != null && physB != null) {
                    asm.cmpReg(physA, physB)
                } else {
                    loadInt32Operand(blockId, pos, Arm32Register.R0, instr.srcA, instr.line)
                    if (!isIntClass(instr.srcB)) {
                        storeFrameHeaderWord(NativeFrameLayout.SLOT_RESERVED, Arm32Register.R0)
                        loadInt32Operand(blockId, pos, Arm32Register.R1, instr.srcB, instr.line)
                        loadFrameHeaderWord(Arm32Register.R0, NativeFrameLayout.SLOT_RESERVED)
                    } else {
                        loadInt32(Arm32Register.R1, instr.srcB)
                    }
                    asm.cmpReg(Arm32Register.R0, Arm32Register.R1)
                }
                val cond = cmpToArm32Cond(instr.predicate)
                val dstReg = physInt32OrNull(instr.dst) ?: Arm32Register.R0
                asm.movImm32(dstReg, 1, cond)
                asm.movImm32(dstReg, 0, cond.invert())
                if (physInt32OrNull(instr.dst) == null) {
                    storeInt32Result(blockId, pos, instr.dst, Arm32Register.R0, instr.line)
                }
            }

            // ---- 64-bit Integer Operations ----
            DynamoOpcode.ADD_I64 -> emitBinaryI64(blockId, pos, instr) {
                asm.addReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R2, setFlags = true)
                asm.adcReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R3)
            }
            DynamoOpcode.SUB_I64 -> emitBinaryI64(blockId, pos, instr) {
                asm.subReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R2, setFlags = true)
                asm.sbcReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R3)
            }
            DynamoOpcode.AND_I64 -> emitBinaryI64(blockId, pos, instr) {
                asm.andReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R2)
                asm.andReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R3)
            }
            DynamoOpcode.OR_I64 -> emitBinaryI64(blockId, pos, instr) {
                asm.orrReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R2)
                asm.orrReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R3)
            }
            DynamoOpcode.XOR_I64 -> emitBinaryI64(blockId, pos, instr) {
                asm.eorReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R2)
                asm.eorReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R3)
            }
            DynamoOpcode.MUL_I64 -> emitMulI64(blockId, pos, instr)
            DynamoOpcode.DIV_I64, DynamoOpcode.REM_I64 -> emitDivRemI64(blockId, pos, instr)
            DynamoOpcode.SHL_I64 -> emitShiftI64(blockId, pos, instr, kind = 0)
            DynamoOpcode.SHR_I64 -> emitShiftI64(blockId, pos, instr, kind = 1)
            DynamoOpcode.USHR_I64 -> emitShiftI64(blockId, pos, instr, kind = 2)

            DynamoOpcode.NEG_I64 -> {
                loadInt64Operand(blockId, pos, Arm32Register.R0, Arm32Register.R1, instr.srcA, instr.line)
                asm.rsbImm(Arm32Register.R0, Arm32Register.R0, 0, setFlags = true)
                asm.rscImm(Arm32Register.R1, Arm32Register.R1, 0)
                storeInt64Result(blockId, pos, instr.dst, Arm32Register.R0, Arm32Register.R1, instr.line)
            }

            DynamoOpcode.CMP_I64 -> emitCmpI64(blockId, pos, instr)

            // ---- F64 Operations (VFPv3-D16) ----
            DynamoOpcode.ADD_F64 -> emitBinaryF64Direct(blockId, pos, instr) { d, a, b -> asm.vaddF64(d, a, b) }
            DynamoOpcode.SUB_F64 -> emitBinaryF64Direct(blockId, pos, instr) { d, a, b -> asm.vsubF64(d, a, b) }
            DynamoOpcode.MUL_F64 -> emitBinaryF64Direct(blockId, pos, instr) { d, a, b -> asm.vmulF64(d, a, b) }
            DynamoOpcode.DIV_F64 -> emitBinaryF64Direct(blockId, pos, instr) { d, a, b -> asm.vdivF64(d, a, b) }
            DynamoOpcode.REM_F64 -> emitLibmCall(blockId, pos, instr, NativeFrameLayout.FN_LIBM_FMOD, 2)
            DynamoOpcode.NEG_F64 -> emitUnaryF64Direct(blockId, pos, instr) { d, s -> asm.vnegF64(d, s) }
            DynamoOpcode.ABS_F64 -> emitUnaryF64Direct(blockId, pos, instr) { d, s -> asm.vabsF64(d, s) }
            DynamoOpcode.SQRT_F64 -> emitUnaryF64Direct(blockId, pos, instr) { d, s -> asm.vsqrtF64(d, s) }
            DynamoOpcode.FLOOR_F64 -> emitRoundF64(blockId, pos, instr, mode = 0)
            DynamoOpcode.CEIL_F64 -> emitRoundF64(blockId, pos, instr, mode = 1)
            DynamoOpcode.TRUNC_F64 -> emitRoundF64(blockId, pos, instr, mode = 2)
            DynamoOpcode.MIN_F64 -> emitMinMaxF64(blockId, pos, instr, isMax = false)
            DynamoOpcode.MAX_F64 -> emitMinMaxF64(blockId, pos, instr, isMax = true)
            DynamoOpcode.COPYSIGN_F64 -> emitCopysignF64(blockId, pos, instr)

            DynamoOpcode.FMA_F64,
            DynamoOpcode.EXP_F64,
            DynamoOpcode.EXPM1_F64,
            DynamoOpcode.LOG_F64,
            DynamoOpcode.LOG1P_F64,
            DynamoOpcode.POW_F64,
            DynamoOpcode.SIN_F64,
            DynamoOpcode.COS_F64,
            DynamoOpcode.TANH_F64,
            DynamoOpcode.SINH_F64,
            DynamoOpcode.COSH_F64,
            DynamoOpcode.ATAN2_F64,
            DynamoOpcode.ERF_F64,
            DynamoOpcode.HYPOT_F64 -> {
                val tableIdx = DirectLibmTable.tableIndexOrNull(instr.opcode)
                    ?: throw DynamoException(null, "Missing DirectLibmTable entry for ${instr.opcode}")
                emitLibmCall(blockId, pos, instr, tableIdx, DirectLibmTable.arityOf(instr.opcode))
            }

            DynamoOpcode.CMP_F64 -> emitCmpF64(blockId, pos, instr)

            // ---- Conversions & Bitcasts ----
            DynamoOpcode.CONV_I32_F64 -> {
                loadInt32Operand(blockId, pos, Arm32Register.R0, instr.srcA, instr.line)
                val sScratch = Arm32FpRegister.D2.code * 2
                asm.vmovGprToS(sScratch, Arm32Register.R0)
                asm.vcvtS32ToF64(Arm32FpRegister.D0, sScratch)
                storeFpResult(blockId, pos, instr.dst, Arm32FpRegister.D0, instr.line)
            }

            DynamoOpcode.CONV_F64_I32 -> {
                loadFpOperand(blockId, pos, Arm32FpRegister.D0, instr.srcA, instr.line)
                val sScratch = Arm32FpRegister.D2.code * 2
                asm.vcvtF64ToS32(sScratch, Arm32FpRegister.D0)
                asm.vmovSToGpr(Arm32Register.R0, sScratch)
                storeInt32Result(blockId, pos, instr.dst, Arm32Register.R0, instr.line)
            }

            DynamoOpcode.CONV_I64_F64 -> {
                loadInt64Operand(blockId, pos, Arm32Register.R0, Arm32Register.R1, instr.srcA, instr.line)
                convertI64PairToD0(Arm32Register.R0, Arm32Register.R1)
                storeFpResult(blockId, pos, instr.dst, Arm32FpRegister.D0, instr.line)
            }

            DynamoOpcode.CONV_F64_I64 -> {
                loadFpOperand(blockId, pos, Arm32FpRegister.D0, instr.srcA, instr.line)
                convertD0ToI64Pair(Arm32Register.R0, Arm32Register.R1)
                storeInt64Result(blockId, pos, instr.dst, Arm32Register.R0, Arm32Register.R1, instr.line)
            }

            DynamoOpcode.CONV_I32_I64, DynamoOpcode.CONV_I64_I32 -> {
                loadInt32Operand(blockId, pos, Arm32Register.R0, instr.srcA, instr.line)
                if (fn.registerTypes[instr.dst] == DynamoType.I64) {
                    asm.asrImm(Arm32Register.R1, Arm32Register.R0, 31)
                    storeInt64Result(blockId, pos, instr.dst, Arm32Register.R0, Arm32Register.R1, instr.line)
                } else {
                    storeInt32Result(blockId, pos, instr.dst, Arm32Register.R0, instr.line)
                }
            }

            DynamoOpcode.F64_TO_BITS_I64 -> {
                loadFpOperand(blockId, pos, Arm32FpRegister.D0, instr.srcA, instr.line)
                asm.vmovF64ToGprPair(Arm32Register.R0, Arm32Register.R1, Arm32FpRegister.D0)
                storeInt64Result(blockId, pos, instr.dst, Arm32Register.R0, Arm32Register.R1, instr.line)
            }

            DynamoOpcode.I64_BITS_TO_F64 -> {
                loadInt64Operand(blockId, pos, Arm32Register.R0, Arm32Register.R1, instr.srcA, instr.line)
                asm.vmovGprPairToF64(Arm32FpRegister.D0, Arm32Register.R0, Arm32Register.R1)
                storeFpResult(blockId, pos, instr.dst, Arm32FpRegister.D0, instr.line)
            }

            DynamoOpcode.SELECT_I32 -> emitSelectI32(blockId, pos, instr)
            DynamoOpcode.SELECT_I64 -> emitSelectI64(blockId, pos, instr)
            DynamoOpcode.SELECT_F64 -> emitSelectF64(blockId, pos, instr)

            // ---- Linear Memory Arena Operations ----
            DynamoOpcode.MEM_LOAD_F64 -> emitMemLoad(blockId, pos, instr, NativeFrameLayout.MEM_KIND_F64, width = 8)
            DynamoOpcode.MEM_STORE_F64 -> emitMemStore(blockId, pos, instr, NativeFrameLayout.MEM_KIND_F64, width = 8)
            DynamoOpcode.MEM_LOAD_I32 -> emitMemLoad(blockId, pos, instr, NativeFrameLayout.MEM_KIND_I32, width = 4)
            DynamoOpcode.MEM_STORE_I32 -> emitMemStore(blockId, pos, instr, NativeFrameLayout.MEM_KIND_I32, width = 4)
            DynamoOpcode.MEM_LOAD_I64 -> emitMemLoad(blockId, pos, instr, NativeFrameLayout.MEM_KIND_I64, width = 8)
            DynamoOpcode.MEM_STORE_I64 -> emitMemStore(blockId, pos, instr, NativeFrameLayout.MEM_KIND_I64, width = 8)
            DynamoOpcode.MEM_LOAD_U8 -> emitMemLoad(blockId, pos, instr, NativeFrameLayout.MEM_KIND_U8, width = 1)
            DynamoOpcode.MEM_STORE_U8 -> emitMemStore(blockId, pos, instr, NativeFrameLayout.MEM_KIND_U8, width = 1)
            DynamoOpcode.MEM_LOAD_I8 -> emitMemLoad(blockId, pos, instr, NativeFrameLayout.MEM_KIND_I8, width = 1)
            DynamoOpcode.MEM_LOAD_I16 -> emitMemLoad(blockId, pos, instr, NativeFrameLayout.MEM_KIND_I16, width = 2)
            DynamoOpcode.MEM_LOAD_U16 -> emitMemLoad(blockId, pos, instr, NativeFrameLayout.MEM_KIND_U16, width = 2)
            DynamoOpcode.MEM_LOAD_F32 -> emitMemLoad(blockId, pos, instr, NativeFrameLayout.MEM_KIND_F32, width = 4)
            DynamoOpcode.MEM_STORE_I16 -> emitMemStore(blockId, pos, instr, NativeFrameLayout.MEM_KIND_I16, width = 2)
            DynamoOpcode.MEM_STORE_F32 -> emitMemStore(blockId, pos, instr, NativeFrameLayout.MEM_KIND_F32, width = 4)
            DynamoOpcode.MEM_GROW -> {
                val reads = buildList {
                    if (instr.srcA >= 0) add(instr.srcA)
                    if (instr.srcB >= 0) add(instr.srcB)
                }.toIntArray()
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_MEM_GROW,
                    listOf(
                        ArgValue.FramePtr,
                        ArgValue.Imm(instr.srcA.toLong()),
                        ArgValue.Imm(instr.srcB.toLong())
                    ),
                    line = instr.line,
                    inputRegsReadByTrampoline = reads,
                    preserveReturnInTempSlot = true
                )
                if (instr.dst >= 0) {
                    loadFrameHeaderWord(Arm32Register.R0, NativeFrameLayout.SLOT_TEMP_0)
                    storeInt32(instr.dst, Arm32Register.R0)
                }
            }
            DynamoOpcode.CALL_INDIRECT_TABLE -> {
                stageArgRegs(instr.argRegs)
                val reads = buildList {
                    if (instr.srcA >= 0) add(instr.srcA)
                    for (r in instr.argRegs) if (r >= 0) add(r)
                }.toIntArray()
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_CALL_INDIRECT_TABLE,
                    listOf(
                        ArgValue.FramePtr,
                        ArgValue.Imm(instr.srcA.toLong()),
                        ArgValue.Imm(instr.argRegs.size.toLong()),
                        ArgValue.Imm(0L),
                        ArgValue.Imm(instr.dst.toLong())
                    ),
                    line = instr.line,
                    inputRegsReadByTrampoline = reads,
                    dstWrittenByTrampoline = instr.dst
                )
            }
            DynamoOpcode.UDIV_I32, DynamoOpcode.UREM_I32 -> emitDivRemI32(blockId, pos, instr)
            DynamoOpcode.UDIV_I64, DynamoOpcode.UREM_I64 -> emitDivRemI64(blockId, pos, instr)
            DynamoOpcode.CMP_U32 -> {
                loadInt32Operand(blockId, pos, Arm32Register.R0, instr.srcA, instr.line)
                loadInt32Operand(blockId, pos, Arm32Register.R1, instr.srcB, instr.line)
                asm.cmpReg(Arm32Register.R0, Arm32Register.R1)
                val cond = when (instr.predicate) {
                    DynamoCmpPredicate.EQ -> Arm32Condition.EQ
                    DynamoCmpPredicate.NE -> Arm32Condition.NE
                    DynamoCmpPredicate.LT -> Arm32Condition.CC
                    DynamoCmpPredicate.LE -> Arm32Condition.LS
                    DynamoCmpPredicate.GT -> Arm32Condition.HI
                    DynamoCmpPredicate.GE -> Arm32Condition.CS
                }
                asm.movImm32(Arm32Register.R0, 0)
                asm.movImm32(Arm32Register.R0, 1, cond)
                storeInt32(instr.dst, Arm32Register.R0)
            }
            DynamoOpcode.CMP_U64 -> emitCmpI64(blockId, pos, instr)
            DynamoOpcode.F64_TO_F32 -> {
                loadFpOperand(blockId, pos, Arm32FpRegister.D0, instr.srcA, instr.line)
                val sScratch = Arm32FpRegister.D2.code * 2
                asm.vcvtF64ToF32(sScratch, Arm32FpRegister.D0)
                asm.vcvtF32ToF64(Arm32FpRegister.D0, sScratch)
                storeFp(instr.dst, Arm32FpRegister.D0)
            }
            DynamoOpcode.F32_TO_F64 -> {
                loadFpOperand(blockId, pos, Arm32FpRegister.D0, instr.srcA, instr.line)
                storeFp(instr.dst, Arm32FpRegister.D0)
            }

            DynamoOpcode.MEM_COPY -> {
                val dstBaseReg = if (instr.argRegs.isEmpty()) -1 else instr.srcA
                val srcBaseReg = if (instr.argRegs.isEmpty()) -1 else instr.srcB
                val dstOffReg = if (instr.argRegs.isEmpty()) instr.srcA else instr.argRegs[0]
                val srcOffReg = if (instr.argRegs.isEmpty()) instr.srcB else instr.argRegs[1]
                val lenReg = instr.srcC
                val reads = buildList {
                    if (dstBaseReg >= 0) add(dstBaseReg)
                    if (srcBaseReg >= 0) add(srcBaseReg)
                    add(dstOffReg)
                    add(srcOffReg)
                    add(lenReg)
                }.toIntArray()
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_MEM_COPY,
                    listOf(
                        ArgValue.FramePtr,
                        ArgValue.Imm(dstBaseReg.toLong()),
                        ArgValue.Imm(srcBaseReg.toLong()),
                        ArgValue.Imm(dstOffReg.toLong()),
                        ArgValue.Imm(srcOffReg.toLong()),
                        ArgValue.Imm(lenReg.toLong())
                    ),
                    line = instr.line,
                    inputRegsReadByTrampoline = reads
                )
            }

            DynamoOpcode.MEM_FILL -> {
                val valReg = if (instr.argRegs.isNotEmpty()) instr.argRegs[0] else -1
                val encodedFill = if (valReg >= 0) {
                    valReg.toLong()
                } else {
                    -(1L + ((instr.immLong ushr 8) and 0xFFL))
                }
                val reads = buildList {
                    if (instr.srcA >= 0) add(instr.srcA)
                    add(instr.srcB)
                    add(instr.srcC)
                    if (valReg >= 0) add(valReg)
                }.toIntArray()
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_MEM_FILL,
                    listOf(
                        ArgValue.FramePtr,
                        ArgValue.Imm(instr.srcA.toLong()),
                        ArgValue.Imm(instr.srcB.toLong()),
                        ArgValue.Imm(instr.srcC.toLong()),
                        ArgValue.Imm(encodedFill)
                    ),
                    line = instr.line,
                    inputRegsReadByTrampoline = reads
                )
            }

            DynamoOpcode.MEM_LEN -> emitMemLen(blockId, pos, instr)

            DynamoOpcode.HOST_SYSCALL -> emitHostSyscall(blockId, pos, instr)

            // ---- Boxing / Unboxing & Dynamic Trampolines ----
            DynamoOpcode.BOX -> {
                val kind = encodeBoxKind(instr.typeArg)
                val isPrimBox = kind in NativeFrameLayout.BOX_KIND_BOOL..NativeFrameLayout.BOX_KIND_F32
                if (isPrimBox && !isObjClass(instr.srcA)) {
                    if (isIntClass(instr.srcA)) {
                        loadInt64(Arm32Register.R2, Arm32Register.R3, instr.srcA)
                    } else {
                        loadFp(Arm32FpRegister.D0, instr.srcA)
                        asm.vmovF64ToGprPair(Arm32Register.R2, Arm32Register.R3, Arm32FpRegister.D0)
                    }
                    boxValuePairResult(blockId, pos, kind, Arm32Register.R2, Arm32Register.R3, instr.dst, instr.line, noThrow = true)
                } else {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_BOX,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(kind.toLong()),
                            ArgValue.Imm64(instr.srcA.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA),
                        dstWrittenByTrampoline = instr.dst
                    )
                }
            }

            DynamoOpcode.UNBOX -> {
                val targetType = instr.typeArg ?: fn.registerTypes[instr.dst]
                val kind = encodeBoxKind(targetType)
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_UNBOX,
                    listOf(
                        ArgValue.FramePtr,
                        ArgValue.Imm(kind.toLong()),
                        ArgValue.Imm(instr.srcA.toLong())
                    ),
                    line = instr.line,
                    skipReloadReg = instr.dst,
                    preserveReturnInTempSlot = true,
                    inputRegsReadByTrampoline = intArrayOf(instr.srcA)
                )
                loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                when {
                    isIntClass(instr.dst) -> storeInt64(instr.dst, Arm32Register.R0, Arm32Register.R1)
                    isFpClass(instr.dst) -> {
                        asm.vmovGprPairToF64(Arm32FpRegister.D0, Arm32Register.R0, Arm32Register.R1)
                        storeFp(instr.dst, Arm32FpRegister.D0)
                    }
                    else -> storePairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, frameSlotOffset(instr.dst))
                }
            }

            DynamoOpcode.DYN_ADD, DynamoOpcode.DYN_SUB, DynamoOpcode.DYN_MUL,
            DynamoOpcode.DYN_DIV, DynamoOpcode.DYN_MOD, DynamoOpcode.DYN_POW,
            DynamoOpcode.DYN_CONCAT, DynamoOpcode.DYN_BIT_AND, DynamoOpcode.DYN_BIT_OR,
            DynamoOpcode.DYN_BIT_XOR, DynamoOpcode.DYN_SHL, DynamoOpcode.DYN_SHR,
            DynamoOpcode.DYN_USHR -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_DYN_BINARY,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(instr.opcode.ordinal.toLong()),
                    ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(instr.srcB.toLong()), ArgValue.Imm(instr.dst.toLong())
                ),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB),
                dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.STR_CONCAT_N -> {
                stageArgRegs(instr.argRegs)
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_STR_CONCAT_N,
                    listOf(
                        ArgValue.FramePtr, ArgValue.Imm(instr.argRegs.size.toLong()),
                        ArgValue.Imm(0L), ArgValue.Imm(instr.dst.toLong())
                    ),
                    line = instr.line, inputRegsReadByTrampoline = instr.argRegs,
                    dstWrittenByTrampoline = instr.dst
                )
            }

            DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_EQ,
            DynamoOpcode.DYN_STRICT_NE, DynamoOpcode.DYN_LT, DynamoOpcode.DYN_LE,
            DynamoOpcode.DYN_GT, DynamoOpcode.DYN_GE, DynamoOpcode.DYN_SPACESHIP -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_DYN_COMPARE,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(instr.opcode.ordinal.toLong()),
                    ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(instr.srcB.toLong()), ArgValue.Imm(instr.dst.toLong())
                ),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB),
                dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.DYN_NEG, DynamoOpcode.DYN_POS, DynamoOpcode.DYN_BIT_NOT,
            DynamoOpcode.DYN_NOT, DynamoOpcode.DYN_TO_BOOL, DynamoOpcode.DYN_TYPEOF -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_DYN_UNARY,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(instr.opcode.ordinal.toLong()),
                    ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(instr.dst.toLong())
                ),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA),
                dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.DYN_INSTANCEOF -> {
                val symName = if (instr.symbolIndex >= 0) fn.constantPool.symbols[instr.symbolIndex] else null
                val knownTypeId = resolveKnownTypeId(symName)
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_INSTANCE_OF,
                    listOf(
                        ArgValue.FramePtr, ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(instr.srcB.toLong()),
                        ArgValue.Imm(instr.symbolIndex.toLong()), ArgValue.Imm(knownTypeId.toLong()), ArgValue.Imm(instr.dst.toLong())
                    ),
                    line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB),
                    dstWrittenByTrampoline = instr.dst
                )
            }

            DynamoOpcode.DYN_CAST -> {
                val targetType = instr.typeArg ?: fn.registerTypes[instr.dst]
                val typeIdx = typePoolMap.getValue(targetType)
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_CAST,
                    listOf(
                        ArgValue.FramePtr, ArgValue.Imm(instr.srcA.toLong()),
                        ArgValue.Imm(typeIdx.toLong()), ArgValue.Imm(instr.dst.toLong())
                    ),
                    line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA),
                    dstWrittenByTrampoline = instr.dst
                )
            }

            DynamoOpcode.NEW_OBJECT -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_NEW_OBJECT,
                listOf(ArgValue.FramePtr, ArgValue.Imm(instr.symbolIndex.toLong()), ArgValue.Imm(instr.dst.toLong())),
                line = instr.line, dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.NEW_ARRAY -> {
                stageArgRegs(instr.argRegs)
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_NEW_ARRAY,
                    listOf(ArgValue.FramePtr, ArgValue.Imm(instr.argRegs.size.toLong()), ArgValue.Imm(0L), ArgValue.Imm(instr.dst.toLong())),
                    line = instr.line, inputRegsReadByTrampoline = instr.argRegs, dstWrittenByTrampoline = instr.dst
                )
            }

            DynamoOpcode.NEW_INSTANCE -> {
                stageArgRegs(instr.argRegs)
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_NEW_INSTANCE,
                    listOf(
                        ArgValue.FramePtr, ArgValue.Imm(instr.symbolIndex.toLong()),
                        ArgValue.Imm(instr.argRegs.size.toLong()), ArgValue.Imm(0L), ArgValue.Imm(instr.dst.toLong())
                    ),
                    line = instr.line, inputRegsReadByTrampoline = instr.argRegs, dstWrittenByTrampoline = instr.dst
                )
            }

            DynamoOpcode.CONSTRUCT -> {
                stageArgRegs(instr.argRegs)
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_CONSTRUCT,
                    listOf(
                        ArgValue.FramePtr, ArgValue.Imm(instr.srcA.toLong()),
                        ArgValue.Imm(instr.argRegs.size.toLong()), ArgValue.Imm(0L), ArgValue.Imm(instr.dst.toLong())
                    ),
                    line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA) + instr.argRegs,
                    dstWrittenByTrampoline = instr.dst
                )
            }

            DynamoOpcode.GET_FIELD -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_FIELD_OP,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.FIELD_OP_GET.toLong()),
                    ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(instr.symbolIndex.toLong()),
                    ArgValue.Imm(-1L), ArgValue.Imm(instr.dst.toLong())
                ),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA), dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.SET_FIELD -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_FIELD_OP,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.FIELD_OP_SET.toLong()),
                    ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(instr.symbolIndex.toLong()),
                    ArgValue.Imm(instr.srcB.toLong()), ArgValue.Imm(-1L)
                ),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB)
            )

            DynamoOpcode.DELETE_PROP -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_FIELD_OP,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.FIELD_OP_DELETE.toLong()),
                    ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(instr.symbolIndex.toLong()),
                    ArgValue.Imm(-1L), ArgValue.Imm(instr.dst.toLong())
                ),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA), dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.GET_PROP_IC -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_GET_PROP_IC,
                listOf(ArgValue.FramePtr, ArgValue.Imm(instr.icSlot.toLong()), ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(instr.dst.toLong())),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA), dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.SET_PROP_IC -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_SET_PROP_IC,
                listOf(ArgValue.FramePtr, ArgValue.Imm(instr.icSlot.toLong()), ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(instr.srcB.toLong())),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB)
            )

            DynamoOpcode.GET_INDEX -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_INDEX_OP,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.INDEX_OP_GET.toLong()),
                    ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(instr.srcB.toLong()),
                    ArgValue.Imm(-1L), ArgValue.Imm(instr.dst.toLong())
                ),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB), dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.SET_INDEX -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_INDEX_OP,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.INDEX_OP_SET.toLong()),
                    ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(instr.srcB.toLong()),
                    ArgValue.Imm(instr.srcC.toLong()), ArgValue.Imm(-1L)
                ),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB, instr.srcC)
            )

            DynamoOpcode.DELETE_INDEX -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_INDEX_OP,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.INDEX_OP_DELETE.toLong()),
                    ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(instr.srcB.toLong()),
                    ArgValue.Imm(-1L), ArgValue.Imm(instr.dst.toLong())
                ),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB), dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.GET_STATIC -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_STATIC_OP,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(0L), ArgValue.Imm(instr.symbolIndex.toLong()),
                    ArgValue.Imm(-1L), ArgValue.Imm(instr.dst.toLong())
                ),
                line = instr.line, dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.SET_STATIC -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_STATIC_OP,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(1L), ArgValue.Imm(instr.symbolIndex.toLong()),
                    ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(-1L)
                ),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA)
            )

            DynamoOpcode.CALL_DIRECT -> emitDirectCall(blockId, pos, instr)

            DynamoOpcode.CALL_VIRTUAL -> {
                stageArgRegs(instr.argRegs)
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_CALL_VIRTUAL,
                    listOf(
                        ArgValue.FramePtr, ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(instr.symbolIndex.toLong()),
                        ArgValue.Imm(instr.argRegs.size.toLong()), ArgValue.Imm(0L), ArgValue.Imm(instr.dst.toLong())
                    ),
                    line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA) + instr.argRegs,
                    dstWrittenByTrampoline = instr.dst
                )
            }

            DynamoOpcode.CALL_METHOD_IC -> {
                stageArgRegs(instr.argRegs)
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_CALL_METHOD_IC,
                    listOf(
                        ArgValue.FramePtr, ArgValue.Imm(instr.icSlot.toLong()), ArgValue.Imm(instr.srcA.toLong()),
                        ArgValue.Imm(instr.argRegs.size.toLong()), ArgValue.Imm(0L), ArgValue.Imm(instr.dst.toLong())
                    ),
                    line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA) + instr.argRegs,
                    dstWrittenByTrampoline = instr.dst
                )
            }

            DynamoOpcode.CALL_DYNAMIC -> {
                stageArgRegs(instr.argRegs)
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_CALL_DYNAMIC,
                    listOf(
                        ArgValue.FramePtr, ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(instr.srcB.toLong()),
                        ArgValue.Imm(instr.argRegs.size.toLong()), ArgValue.Imm(0L), ArgValue.Imm(instr.dst.toLong())
                    ),
                    line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB) + instr.argRegs,
                    dstWrittenByTrampoline = instr.dst
                )
            }

            DynamoOpcode.MAKE_CLOSURE -> {
                stageArgRegs(instr.argRegs)
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_CLOSURE_OR_CELL,
                    listOf(
                        ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.CLOSURE_OP_MAKE.toLong()),
                        ArgValue.Imm(instr.symbolIndex.toLong()), ArgValue.Imm(instr.argRegs.size.toLong()),
                        ArgValue.Imm(instr.dst.toLong())
                    ),
                    line = instr.line, inputRegsReadByTrampoline = instr.argRegs, dstWrittenByTrampoline = instr.dst
                )
            }

            DynamoOpcode.ALLOC_CELL -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_CLOSURE_OR_CELL,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.CELL_OP_ALLOC.toLong()),
                    ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(-1L), ArgValue.Imm(instr.dst.toLong())
                ),
                line = instr.line, inputRegsReadByTrampoline = if (instr.srcA >= 0) intArrayOf(instr.srcA) else IntArray(0),
                dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.LOAD_CELL -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_CLOSURE_OR_CELL,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.CELL_OP_LOAD.toLong()),
                    ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(-1L), ArgValue.Imm(instr.dst.toLong())
                ),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA), dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.STORE_CELL -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_CLOSURE_OR_CELL,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.CELL_OP_STORE.toLong()),
                    ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(instr.srcB.toLong()), ArgValue.Imm(-1L)
                ),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB)
            )

            DynamoOpcode.LOAD_ENV -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_ENV_OP,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.ENV_OP_LOAD.toLong()),
                    ArgValue.Imm(instr.symbolIndex.toLong()), ArgValue.Imm(-1L), ArgValue.Imm(instr.dst.toLong())
                ),
                line = instr.line, dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.STORE_ENV -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_ENV_OP,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.ENV_OP_STORE.toLong()),
                    ArgValue.Imm(instr.symbolIndex.toLong()), ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(-1L)
                ),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA)
            )

            DynamoOpcode.DEFINE_ENV -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_ENV_OP,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.ENV_OP_DEFINE.toLong()),
                    ArgValue.Imm(instr.symbolIndex.toLong()), ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(-1L)
                ),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA)
            )

            DynamoOpcode.JUMP -> emitJumpToBlock(blockId, pos, instr.targetBlock, instr.line)
            DynamoOpcode.BRANCH_IF_TRUE -> emitConditionalBranch(blockId, pos, instr, jumpIfTrue = true)
            DynamoOpcode.BRANCH_IF_FALSE -> emitConditionalBranch(blockId, pos, instr, jumpIfTrue = false)
            DynamoOpcode.GUARD_TYPE -> emitGuardType(blockId, pos, instr)

            DynamoOpcode.SWITCH_TABLE -> {
                loadInt64Operand(blockId, pos, Arm32Register.R0, Arm32Register.R1, instr.srcA, instr.line)
                val caseLabels = Array(instr.switchKeys.size) { asm.createLabel("sw_case_$it") }
                val defaultCaseLabel = asm.createLabel("sw_default")
                for (i in instr.switchKeys.indices) {
                    val key = instr.switchKeys[i]
                    val nextCheck = asm.createLabel("sw_next_$i")
                    asm.movImm32(Arm32Register.R2, key.toInt())
                    asm.cmpReg(Arm32Register.R0, Arm32Register.R2)
                    asm.b(nextCheck, Arm32Condition.NE)
                    asm.movImm32(Arm32Register.R3, (key ushr 32).toInt())
                    asm.cmpReg(Arm32Register.R1, Arm32Register.R3)
                    asm.b(caseLabels[i], Arm32Condition.EQ)
                    asm.bind(nextCheck)
                }
                asm.b(defaultCaseLabel)
                for (i in instr.switchKeys.indices) {
                    asm.bind(caseLabels[i])
                    emitJumpToBlock(blockId, pos, instr.switchTargets[i], instr.line)
                }
                asm.bind(defaultCaseLabel)
                emitJumpToBlock(blockId, pos, instr.targetBlock, instr.line)
            }

            DynamoOpcode.RETURN -> {
                val retType = fn.registerTypes[instr.srcA]
                val retKind = returnKindForType(retType)
                storeFrameHeaderImm64(NativeFrameLayout.SLOT_RETURN_KIND, retKind)
                when {
                    isIntClass(instr.srcA) -> loadInt64(Arm32Register.R0, Arm32Register.R1, instr.srcA)
                    isFpClass(instr.srcA) -> {
                        loadFp(Arm32FpRegister.D0, instr.srcA)
                        asm.vmovF64ToGprPair(Arm32Register.R0, Arm32Register.R1, Arm32FpRegister.D0)
                    }
                    else -> loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, frameSlotOffset(instr.srcA))
                }
                if (needsFinallyCheckOnReturn(blockId)) {
                    emitFinallyReturn(blockId, pos, isVoid = false, retKind = retKind, line = instr.line)
                } else {
                    asm.b(epilogueLabel)
                }
            }

            DynamoOpcode.RETURN_VOID -> {
                storeFrameHeaderZero64(NativeFrameLayout.SLOT_RETURN_KIND)
                if (needsFinallyCheckOnReturn(blockId)) {
                    emitFinallyReturn(blockId, pos, isVoid = true, retKind = NativeFrameLayout.RETURN_VOID, line = instr.line)
                } else {
                    asm.b(epilogueLabel)
                }
            }

            DynamoOpcode.THROW -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_THROW,
                listOf(ArgValue.FramePtr, ArgValue.Imm(instr.srcA.toLong())),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA)
            )

            DynamoOpcode.CATCH_EXCEPTION -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_READ_CATCH,
                listOf(ArgValue.FramePtr, ArgValue.Imm(instr.dst.toLong())),
                line = instr.line, noThrow = true, dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.AWAIT -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_AWAIT,
                listOf(ArgValue.FramePtr, ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(instr.dst.toLong())),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA), dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.YIELD -> throw UnsupportedOperationException(
                "YIELD is not supported in NativeIrCompiler"
            )
        }
    }

    private fun emitFinallyReturn(blockId: Int, pos: Int, isVoid: Boolean, retKind: Long, line: Int) {
        storePairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        val liveRegs = liveAllocatedRegsAt(pos)
        flushRegList(liveRegs)
        emitRecordPcAndBlock(blockId, line)

        // AAPCS32: (ctxPtr: R0, fromBlock: R1, rawRetVal: R2:R3, retKind: [SP+0..7], isVoid: [SP+8])
        loadPairOffset(Arm32Register.R2, Arm32Register.R3, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        asm.movImm32(Arm32Register.R12, retKind.toInt())
        asm.strImm(Arm32Register.R12, Arm32Register.SP, 0)
        asm.movImm32(Arm32Register.R12, (retKind ushr 32).toInt())
        asm.strImm(Arm32Register.R12, Arm32Register.SP, 4)
        asm.movImm32(Arm32Register.R12, if (isVoid) 1 else 0)
        asm.strImm(Arm32Register.R12, Arm32Register.SP, 8)
        asm.movReg(Arm32Register.R0, frameReg)
        asm.movImm32(Arm32Register.R1, blockId)
        loadFrameHeaderWord(Arm32Register.R12, NativeFrameLayout.SLOT_CALL_TABLE)
        asm.ldrImm(Arm32Register.R12, Arm32Register.R12, NativeFrameLayout.FN_FINALLY_RETURN * 8)
        asm.blx(Arm32Register.R12)

        val dispatchFin = asm.createLabel("fin_ret_dispatch")
        asm.movImm32(Arm32Register.R2, -1)
        asm.cmpReg(Arm32Register.R0, Arm32Register.R2)
        asm.b(dispatchFin, Arm32Condition.NE)
        loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        asm.b(epilogueLabel)

        asm.bind(dispatchFin)
        asm.movReg(Arm32Register.R3, Arm32Register.R0)
        for (cand in finallyBlocks.sorted()) {
            val nextLbl = asm.createLabel("fin_ret_next_$cand")
            asm.movImm32(Arm32Register.R2, cand)
            asm.cmpReg(Arm32Register.R3, Arm32Register.R2)
            asm.b(nextLbl, Arm32Condition.NE)
            reloadLiveRegs(liveAllocatedRegsAt(blockStart[cand]))
            asm.b(blockLabels[cand])
            asm.bind(nextLbl)
        }
        asm.b(epilogueLabel)
    }

    private fun emitGuardType(blockId: Int, pos: Int, instr: DynamoInstruction) {
        val targetType = instr.typeArg ?: throw DynamoException(null, "GUARD_TYPE requires typeArg")
        val srcType = fn.registerTypes[instr.srcA]
        val passTarget = instr.targetBlock
        val failTarget = instr.falseBlock

        if (targetType == DynamoType.Dynamic || (srcType == targetType && srcType.isPrimitiveNumeric())) {
            emitJumpToBlock(blockId, pos, passTarget, instr.line)
            return
        }

        val typeIdx = typePoolMap.getValue(targetType)
        val knownTypeId = resolveGuardTypeId(targetType)
        emitTrampolineCall(
            blockId, pos, NativeFrameLayout.FN_GUARD_TYPE,
            listOf(
                ArgValue.FramePtr,
                ArgValue.Imm(instr.srcA.toLong()),
                ArgValue.Imm(typeIdx.toLong()),
                ArgValue.Imm(knownTypeId.toLong())
            ),
            line = instr.line,
            preserveReturnInTempSlot = true,
            inputRegsReadByTrampoline = intArrayOf(instr.srcA)
        )
        loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        asm.orrReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R1)
        val passLabel = asm.createLabel("guard_pass")
        val failLabel = asm.createLabel("guard_fail")
        asm.cmpImm(Arm32Register.R0, 0)
        asm.b(passLabel, Arm32Condition.NE)
        asm.b(failLabel)
        asm.bind(passLabel)
        emitJumpToBlock(blockId, pos, passTarget, instr.line)
        asm.bind(failLabel)
        emitJumpToBlock(blockId, pos, failTarget, instr.line)
    }

    private fun emitDirectCall(blockId: Int, pos: Int, instr: DynamoInstruction) {
        val callee = resolveDirectCallee(instr)
        if (callee == null) {
            stageArgRegs(instr.argRegs)
            emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_CALL_DIRECT,
                listOf(
                    ArgValue.FramePtr,
                    ArgValue.Imm(instr.symbolIndex.toLong()),
                    ArgValue.Imm(instr.argRegs.size.toLong()),
                    ArgValue.Imm(0L),
                    ArgValue.Imm(instr.dst.toLong())
                ),
                line = instr.line,
                inputRegsReadByTrampoline = instr.argRegs,
                dstWrittenByTrampoline = instr.dst
            )
            return
        }

        val fallbackLabel = asm.createLabel("direct_call_fallback")
        val afterCallLabel = asm.createLabel("direct_call_done")

        loadFrameHeaderWord(Arm32Register.R12, NativeFrameLayout.SLOT_DIRECT_CALL_TABLE)
        asm.cmpImm(Arm32Register.R12, 0)
        asm.b(fallbackLabel, Arm32Condition.EQ)
        leaOffset(Arm32Register.R3, Arm32Register.R12, callee.slot * NativeFrameLayout.DIRECT_CALL_ENTRY_STRIDE_BYTES)
        asm.ldrImm(Arm32Register.R12, Arm32Register.R3, 0)
        asm.dmbIsh()
        asm.cmpImm(Arm32Register.R12, 0)
        asm.b(fallbackLabel, Arm32Condition.EQ)

        val liveRegs = liveAllocatedRegsAt(pos)
        if (regionsByBlock[blockId].isNotEmpty()) {
            flushRegList(liveRegs)
        } else {
            val callerLive = liveRegs.filter { isCallerSavedReg(it) }
            if (callerLive.isNotEmpty()) flushRegList(callerLive)
        }

        val pcOffset = asm.buffer.size
        if (!callee.isLeafNoThrowNoAlloc) {
            emitRecordPcAndBlock(blockId, instr.line)
        }

        // Guard recursion depth via SLOT_CALL_DEPTH.
        val depthOkLabel = asm.createLabel("direct_depth_ok")
        loadFrameHeaderWord(Arm32Register.R0, NativeFrameLayout.SLOT_CALL_DEPTH)
        asm.addImm(Arm32Register.R0, Arm32Register.R0, 1)
        asm.movImm32(Arm32Register.R1, NativeFrameLayout.MAX_NATIVE_CALL_DEPTH)
        asm.cmpReg(Arm32Register.R0, Arm32Register.R1)
        asm.b(depthOkLabel, Arm32Condition.LE)
        if (callee.isLeafNoThrowNoAlloc) {
            emitRecordPcAndBlock(blockId, instr.line)
        }
        asm.movReg(Arm32Register.R0, frameReg)
        loadFrameHeaderWord(Arm32Register.R12, NativeFrameLayout.SLOT_CALL_TABLE)
        asm.ldrImm(Arm32Register.R12, Arm32Register.R12, NativeFrameLayout.FN_THROW_STACK_OVERFLOW * 8)
        asm.blx(Arm32Register.R12)
        emitExceptionCheck(blockId)
        asm.b(epilogueLabel)
        asm.bind(depthOkLabel)
        asm.movImm32(Arm32Register.R1, 0)
        storePairOffset(Arm32Register.R0, Arm32Register.R1, Arm32Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_CALL_DEPTH * 8)

        // Marshal arguments into [SP + calleeArgsOffset + i * 8].
        for (i in instr.argRegs.indices) {
            val srcReg = instr.argRegs[i]
            val expectedType = callee.paramSlotTypes.getOrElse(i) { DynamoType.Dynamic }
            val srcType = fn.registerTypes[srcReg]
            val srcCls = DynamoRegisterClass.fromType(srcType)
            val dstCls = DynamoRegisterClass.fromType(expectedType)
            val argStackDisp = calleeArgsOffset + i * 8
            when {
                srcCls == dstCls -> when (dstCls) {
                    DynamoRegisterClass.INT_GPR -> {
                        if (expectedType == DynamoType.I64) {
                            loadInt64(Arm32Register.R0, Arm32Register.R1, srcReg)
                        } else {
                            loadInt32(Arm32Register.R0, srcReg)
                            normalizeInt32InGpr(expectedType, Arm32Register.R0)
                            asm.asrImm(Arm32Register.R1, Arm32Register.R0, 31)
                        }
                        storePairOffset(Arm32Register.R0, Arm32Register.R1, Arm32Register.SP, argStackDisp)
                    }
                    DynamoRegisterClass.FP_REG -> {
                        loadFp(Arm32FpRegister.D0, srcReg)
                        if (expectedType == DynamoType.F32 && srcType != DynamoType.F32) {
                            val sScratch = Arm32FpRegister.D2.code * 2
                            asm.vcvtF64ToF32(sScratch, Arm32FpRegister.D0)
                            asm.vcvtF32ToF64(Arm32FpRegister.D0, sScratch)
                        }
                        storeFpOffset(Arm32FpRegister.D0, Arm32Register.SP, argStackDisp)
                    }
                    DynamoRegisterClass.OBJ_REF -> {
                        loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, frameSlotOffset(srcReg))
                        storePairOffset(Arm32Register.R0, Arm32Register.R1, Arm32Register.SP, argStackDisp)
                    }
                }
                srcCls == DynamoRegisterClass.INT_GPR && dstCls == DynamoRegisterClass.FP_REG -> {
                    if (srcType == DynamoType.I64) {
                        loadInt64(Arm32Register.R0, Arm32Register.R1, srcReg)
                        convertI64PairToD0(Arm32Register.R0, Arm32Register.R1)
                    } else {
                        loadInt32(Arm32Register.R0, srcReg)
                        val sScratch = Arm32FpRegister.D2.code * 2
                        asm.vmovGprToS(sScratch, Arm32Register.R0)
                        asm.vcvtS32ToF64(Arm32FpRegister.D0, sScratch)
                    }
                    if (expectedType == DynamoType.F32) {
                        val sScratch = Arm32FpRegister.D2.code * 2
                        asm.vcvtF64ToF32(sScratch, Arm32FpRegister.D0)
                        asm.vcvtF32ToF64(Arm32FpRegister.D0, sScratch)
                    }
                    storeFpOffset(Arm32FpRegister.D0, Arm32Register.SP, argStackDisp)
                }
                srcCls == DynamoRegisterClass.FP_REG && dstCls == DynamoRegisterClass.INT_GPR -> {
                    loadFp(Arm32FpRegister.D0, srcReg)
                    if (expectedType == DynamoType.I64) {
                        convertD0ToI64Pair(Arm32Register.R0, Arm32Register.R1)
                    } else {
                        val sScratch = Arm32FpRegister.D2.code * 2
                        asm.vcvtF64ToS32(sScratch, Arm32FpRegister.D0)
                        asm.vmovSToGpr(Arm32Register.R0, sScratch)
                        normalizeInt32InGpr(expectedType, Arm32Register.R0)
                        asm.asrImm(Arm32Register.R1, Arm32Register.R0, 31)
                    }
                    storePairOffset(Arm32Register.R0, Arm32Register.R1, Arm32Register.SP, argStackDisp)
                }
                dstCls == DynamoRegisterClass.OBJ_REF -> {
                    if (srcCls == DynamoRegisterClass.INT_GPR) {
                        loadInt64(Arm32Register.R2, Arm32Register.R3, srcReg)
                    } else {
                        loadFp(Arm32FpRegister.D0, srcReg)
                        asm.vmovF64ToGprPair(Arm32Register.R2, Arm32Register.R3, Arm32FpRegister.D0)
                    }
                    asm.movReg(Arm32Register.R0, frameReg)
                    asm.movImm32(Arm32Register.R1, encodeBoxKind(srcType))
                    loadFrameHeaderWord(Arm32Register.R12, NativeFrameLayout.SLOT_CALL_TABLE)
                    asm.ldrImm(Arm32Register.R12, Arm32Register.R12, NativeFrameLayout.FN_BOX_RAW * 8)
                    asm.blx(Arm32Register.R12)
                    storePairOffset(Arm32Register.R0, Arm32Register.R1, Arm32Register.SP, argStackDisp)
                }
                else -> {
                    asm.movReg(Arm32Register.R0, frameReg)
                    asm.movImm32(Arm32Register.R1, encodeBoxKind(expectedType))
                    asm.movImm32(Arm32Register.R2, srcReg)
                    loadFrameHeaderWord(Arm32Register.R12, NativeFrameLayout.SLOT_CALL_TABLE)
                    asm.ldrImm(Arm32Register.R12, Arm32Register.R12, NativeFrameLayout.FN_UNBOX * 8)
                    asm.blx(Arm32Register.R12)
                    storePairOffset(Arm32Register.R0, Arm32Register.R1, Arm32Register.SP, argStackDisp)
                    emitExceptionCheck(blockId)
                }
            }
        }
        asm.movImm32(Arm32Register.R0, 0)
        asm.movImm32(Arm32Register.R1, 0)
        for (i in instr.argRegs.size until callee.paramSlotTypes.size) {
            storePairOffset(Arm32Register.R0, Arm32Register.R1, Arm32Register.SP, calleeArgsOffset + i * 8)
        }

        // Copy shared frame header fields into callee stack frame.
        val sharedSlots = intArrayOf(
            NativeFrameLayout.SLOT_ARENA_BASE_PTR,
            NativeFrameLayout.SLOT_ARENA_BYTE_LEN,
            NativeFrameLayout.SLOT_ARENA_HANDLE,
            NativeFrameLayout.SLOT_CONTEXT_REF,
            NativeFrameLayout.SLOT_CALL_TABLE,
            NativeFrameLayout.SLOT_DIRECT_CALL_TABLE,
            NativeFrameLayout.SLOT_STATS_PTR
        )
        for (slot in sharedSlots) {
            loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, slot * 8)
            storePairOffset(Arm32Register.R0, Arm32Register.R1, Arm32Register.SP, calleeFrameOffset + slot * 8)
        }
        asm.movImm32(Arm32Register.R0, 0)
        asm.movImm32(Arm32Register.R1, 0)
        storePairOffset(Arm32Register.R0, Arm32Register.R1, Arm32Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_EXC_FLAG * 8)

        if (!callee.isLeafNoThrowNoAlloc) {
            loadFrameHeaderWord(Arm32Register.R2, NativeFrameLayout.SLOT_HANDLE_COUNT_PTR)
            asm.movImm32(Arm32Register.R3, 0)
            storePairOffset(Arm32Register.R2, Arm32Register.R3, Arm32Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_HANDLE_COUNT_PTR * 8)

            asm.movImm32(Arm32Register.R0, -1)
            asm.movImm32(Arm32Register.R1, -1)
            storePairOffset(Arm32Register.R0, Arm32Register.R1, Arm32Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_CATCH_BLOCK * 8)

            asm.movImm32(Arm32Register.R0, 0)
            asm.movImm32(Arm32Register.R1, 0)
            for (zSlot in intArrayOf(
                NativeFrameLayout.SLOT_CUR_BLOCK,
                NativeFrameLayout.SLOT_RECEIVER_HANDLE,
                NativeFrameLayout.SLOT_RETURN_KIND,
                NativeFrameLayout.SLOT_CUR_PC
            )) {
                storePairOffset(Arm32Register.R0, Arm32Register.R1, Arm32Register.SP, calleeFrameOffset + zSlot * 8)
            }

            val zeroWmLbl = asm.createLabel("zero_wm")
            val doneWmLbl = asm.createLabel("done_wm")
            asm.cmpImm(Arm32Register.R2, 0)
            asm.b(zeroWmLbl, Arm32Condition.EQ)
            asm.ldrImm(Arm32Register.R0, Arm32Register.R2, 0)
            asm.b(doneWmLbl)
            asm.bind(zeroWmLbl)
            asm.movImm32(Arm32Register.R0, 1)
            asm.bind(doneWmLbl)
            asm.movImm32(Arm32Register.R1, 0)
            storePairOffset(Arm32Register.R0, Arm32Register.R1, Arm32Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_HANDLE_WATERMARK * 8)
            asm.addImm(Arm32Register.R0, Arm32Register.R0, 16)
            storePairOffset(Arm32Register.R0, Arm32Register.R1, Arm32Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_HANDLE_LIMIT * 8)

            if (callee.function.registerTypes.any { DynamoRegisterClass.fromType(it) == DynamoRegisterClass.OBJ_REF }) {
                asm.movImm32(Arm32Register.R0, 0)
                asm.movImm32(Arm32Register.R1, 0)
                for (slot in 0 until callee.frameRegSlotCount) {
                    storePairOffset(
                        Arm32Register.R0, Arm32Register.R1, Arm32Register.SP,
                        calleeFrameOffset + NativeFrameLayout.registerSlotOffsetBytes(slot)
                    )
                }
            }
        }

        // Load directCallTable[slot] -> fnPtr, metaPtr; increment stats if present; call fn(calleeFrame, calleeArgs).
        loadFrameHeaderWord(Arm32Register.R0, NativeFrameLayout.SLOT_DIRECT_CALL_TABLE)
        leaOffset(Arm32Register.R3, Arm32Register.R0, callee.slot * NativeFrameLayout.DIRECT_CALL_ENTRY_STRIDE_BYTES)
        asm.ldrImm(Arm32Register.R12, Arm32Register.R3, 0)
        asm.dmbIsh()
        asm.cmpImm(Arm32Register.R12, 0)
        asm.b(fallbackLabel, Arm32Condition.EQ)
        asm.ldrImm(Arm32Register.R0, Arm32Register.R3, 8)
        asm.movImm32(Arm32Register.R1, 0)
        storePairOffset(Arm32Register.R0, Arm32Register.R1, Arm32Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_FN_META * 8, addrScratch = Arm32Register.R2)

        val skipStatsInc = asm.createLabel("skip_stats_inc")
        loadFrameHeaderWord(Arm32Register.R2, NativeFrameLayout.SLOT_STATS_PTR)
        asm.cmpImm(Arm32Register.R2, 0)
        asm.b(skipStatsInc, Arm32Condition.EQ)
        asm.ldrImm(Arm32Register.R0, Arm32Register.R2, 0)
        asm.ldrImm(Arm32Register.R1, Arm32Register.R2, 4)
        asm.addImm(Arm32Register.R0, Arm32Register.R0, 1, setFlags = true)
        asm.adcImm(Arm32Register.R1, Arm32Register.R1, 0)
        asm.strImm(Arm32Register.R0, Arm32Register.R2, 0)
        asm.strImm(Arm32Register.R1, Arm32Register.R2, 4)
        asm.bind(skipStatsInc)

        leaOffset(Arm32Register.R0, Arm32Register.SP, calleeFrameOffset)
        leaOffset(Arm32Register.R1, Arm32Register.SP, calleeArgsOffset)
        asm.blx(Arm32Register.R12)

        storePairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)

        val calleeRetType = callee.function.returnType
        val calleeRetCls = DynamoRegisterClass.fromType(calleeRetType)
        if (!callee.isLeafNoThrowNoAlloc) {
            val noCalleeExc = asm.createLabel("no_callee_exc")
            loadWordOffset(Arm32Register.R0, Arm32Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_EXC_FLAG * 8)
            asm.cmpImm(Arm32Register.R0, 0)
            asm.b(noCalleeExc, Arm32Condition.EQ)

            asm.movReg(Arm32Register.R0, frameReg)
            asm.movImm32(Arm32Register.R1, blockId)
            asm.movImm32(Arm32Register.R2, pcOffset)
            loadFrameHeaderWord(Arm32Register.R12, NativeFrameLayout.SLOT_CALL_TABLE)
            asm.ldrImm(Arm32Register.R12, Arm32Register.R12, NativeFrameLayout.FN_UNWIND_FRAME * 8)
            asm.blx(Arm32Register.R12)
            emitExceptionCheck(blockId)
            asm.b(epilogueLabel)

            asm.bind(noCalleeExc)

            if (calleeRetCls != DynamoRegisterClass.OBJ_REF) {
                val skipHandleClean = asm.createLabel("skip_callee_clean")
                loadFrameHeaderWord(Arm32Register.R0, NativeFrameLayout.SLOT_HANDLE_COUNT_PTR)
                asm.cmpImm(Arm32Register.R0, 0)
                asm.b(skipHandleClean, Arm32Condition.EQ)
                asm.ldrImm(Arm32Register.R0, Arm32Register.R0, 0)
                loadWordOffset(Arm32Register.R1, Arm32Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_HANDLE_WATERMARK * 8)
                asm.cmpReg(Arm32Register.R0, Arm32Register.R1)
                asm.b(skipHandleClean, Arm32Condition.LE)
                asm.movReg(Arm32Register.R0, frameReg)
                loadFrameHeaderWord(Arm32Register.R12, NativeFrameLayout.SLOT_CALL_TABLE)
                asm.ldrImm(Arm32Register.R12, Arm32Register.R12, NativeFrameLayout.FN_CLEANUP_DIRECT_RETURN * 8)
                asm.blx(Arm32Register.R12)
                asm.bind(skipHandleClean)
            }
        }

        if (instr.dst >= 0) {
            val dstType = fn.registerTypes[instr.dst]
            val dstCls = DynamoRegisterClass.fromType(dstType)
            when {
                calleeRetCls == dstCls -> {
                    reloadLiveRegs(liveRegs, skipReg = instr.dst, callerSavedOnly = true)
                    loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                    when (dstCls) {
                        DynamoRegisterClass.INT_GPR -> storeInt64(instr.dst, Arm32Register.R0, Arm32Register.R1)
                        DynamoRegisterClass.FP_REG -> {
                            asm.vmovGprPairToF64(Arm32FpRegister.D0, Arm32Register.R0, Arm32Register.R1)
                            storeFp(instr.dst, Arm32FpRegister.D0)
                        }
                        DynamoRegisterClass.OBJ_REF -> storePairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, frameSlotOffset(instr.dst))
                    }
                }
                dstCls == DynamoRegisterClass.OBJ_REF -> {
                    val boxKind = if (calleeRetType == DynamoType.Void) {
                        NativeFrameLayout.BOX_KIND_TYPE_POOL_BASE + typePoolMap.getValue(DynamoType.Void)
                    } else {
                        encodeBoxKind(calleeRetType)
                    }
                    loadPairOffset(Arm32Register.R2, Arm32Register.R3, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                    boxValuePairResult(blockId, pos, boxKind, Arm32Register.R2, Arm32Register.R3, instr.dst, instr.line, noThrow = true)
                }
                calleeRetCls == DynamoRegisterClass.INT_GPR && dstCls == DynamoRegisterClass.FP_REG -> {
                    reloadLiveRegs(liveRegs, skipReg = instr.dst, callerSavedOnly = true)
                    loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                    convertI64PairToD0(Arm32Register.R0, Arm32Register.R1)
                    storeFp(instr.dst, Arm32FpRegister.D0)
                }
                calleeRetCls == DynamoRegisterClass.FP_REG && dstCls == DynamoRegisterClass.INT_GPR -> {
                    reloadLiveRegs(liveRegs, skipReg = instr.dst, callerSavedOnly = true)
                    loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                    asm.vmovGprPairToF64(Arm32FpRegister.D0, Arm32Register.R0, Arm32Register.R1)
                    convertD0ToI64Pair(Arm32Register.R0, Arm32Register.R1)
                    storeInt64(instr.dst, Arm32Register.R0, Arm32Register.R1)
                }
                else -> {
                    loadWordOffset(Arm32Register.R2, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                    asm.movReg(Arm32Register.R0, frameReg)
                    asm.movImm32(Arm32Register.R1, encodeBoxKind(dstType))
                    loadFrameHeaderWord(Arm32Register.R12, NativeFrameLayout.SLOT_CALL_TABLE)
                    asm.ldrImm(Arm32Register.R12, Arm32Register.R12, NativeFrameLayout.FN_UNBOX_RAW * 8)
                    asm.blx(Arm32Register.R12)
                    storePairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                    emitExceptionCheck(blockId)
                    reloadLiveRegs(liveRegs, skipReg = instr.dst, callerSavedOnly = true)
                    loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                    if (dstCls == DynamoRegisterClass.INT_GPR) {
                        storeInt64(instr.dst, Arm32Register.R0, Arm32Register.R1)
                    } else {
                        asm.vmovGprPairToF64(Arm32FpRegister.D0, Arm32Register.R0, Arm32Register.R1)
                        storeFp(instr.dst, Arm32FpRegister.D0)
                    }
                }
            }
        } else {
            reloadLiveRegs(liveRegs, skipReg = -1, callerSavedOnly = true)
        }
        asm.b(afterCallLabel)

        asm.bind(fallbackLabel)
        stageArgRegs(instr.argRegs)
        emitTrampolineCall(
            blockId, pos, NativeFrameLayout.FN_CALL_DIRECT,
            listOf(
                ArgValue.FramePtr,
                ArgValue.Imm(instr.symbolIndex.toLong()),
                ArgValue.Imm(instr.argRegs.size.toLong()),
                ArgValue.Imm(0L),
                ArgValue.Imm(instr.dst.toLong())
            ),
            line = instr.line,
            inputRegsReadByTrampoline = instr.argRegs,
            dstWrittenByTrampoline = instr.dst
        )

        asm.bind(afterCallLabel)
    }

    private fun emitMove(blockId: Int, pos: Int, instr: DynamoInstruction) {
        val dstType = fn.registerTypes[instr.dst]
        val srcType = fn.registerTypes[instr.srcA]
        val dstCls = DynamoRegisterClass.fromType(dstType)
        val srcCls = DynamoRegisterClass.fromType(srcType)
        when {
            dstCls == DynamoRegisterClass.INT_GPR && srcCls == DynamoRegisterClass.INT_GPR -> {
                if (dstType == DynamoType.I64 || srcType == DynamoType.I64) {
                    loadInt64(Arm32Register.R0, Arm32Register.R1, instr.srcA)
                    storeInt64(instr.dst, Arm32Register.R0, Arm32Register.R1)
                } else {
                    val physD = physInt32OrNull(instr.dst)
                    val physS = physInt32OrNull(instr.srcA)
                    if (physD != null && physS != null) {
                        if (physD != physS) asm.movReg(physD, physS)
                        normalizeInt32InGpr(dstType, physD)
                    } else {
                        loadInt32(Arm32Register.R0, instr.srcA)
                        storeInt32(instr.dst, Arm32Register.R0)
                    }
                }
            }
            dstCls == DynamoRegisterClass.FP_REG && srcCls == DynamoRegisterClass.FP_REG -> {
                val physD = physFpOrNull(instr.dst)
                val physS = physFpOrNull(instr.srcA)
                if (physD != null && physS != null) {
                    if (physD != physS) asm.vmovF64(physD, physS)
                    if (dstType == DynamoType.F32) {
                        val sScratch = Arm32FpRegister.D2.code * 2
                        asm.vcvtF64ToF32(sScratch, physD)
                        asm.vcvtF32ToF64(physD, sScratch)
                    }
                } else {
                    loadFp(Arm32FpRegister.D0, instr.srcA)
                    storeFp(instr.dst, Arm32FpRegister.D0)
                }
            }
            dstCls == DynamoRegisterClass.OBJ_REF && srcCls == DynamoRegisterClass.OBJ_REF -> {
                loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, frameSlotOffset(instr.srcA))
                storePairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, frameSlotOffset(instr.dst))
            }
            dstCls == DynamoRegisterClass.FP_REG && srcCls == DynamoRegisterClass.INT_GPR -> {
                if (srcType == DynamoType.I64) {
                    loadInt64(Arm32Register.R0, Arm32Register.R1, instr.srcA)
                    convertI64PairToD0(Arm32Register.R0, Arm32Register.R1)
                } else {
                    loadInt32(Arm32Register.R0, instr.srcA)
                    val sScratch = Arm32FpRegister.D2.code * 2
                    asm.vmovGprToS(sScratch, Arm32Register.R0)
                    asm.vcvtS32ToF64(Arm32FpRegister.D0, sScratch)
                }
                storeFp(instr.dst, Arm32FpRegister.D0)
            }
            dstCls == DynamoRegisterClass.INT_GPR && srcCls == DynamoRegisterClass.FP_REG -> {
                loadFp(Arm32FpRegister.D0, instr.srcA)
                if (dstType == DynamoType.I64) {
                    convertD0ToI64Pair(Arm32Register.R0, Arm32Register.R1)
                    storeInt64(instr.dst, Arm32Register.R0, Arm32Register.R1)
                } else {
                    val sScratch = Arm32FpRegister.D2.code * 2
                    asm.vcvtF64ToS32(sScratch, Arm32FpRegister.D0)
                    asm.vmovSToGpr(Arm32Register.R0, sScratch)
                    storeInt32(instr.dst, Arm32Register.R0)
                }
            }
            dstCls == DynamoRegisterClass.OBJ_REF -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_BOX,
                listOf(
                    ArgValue.FramePtr,
                    ArgValue.Imm(NativeFrameLayout.BOX_KIND_NONE.toLong()),
                    ArgValue.Imm64(instr.srcA.toLong()),
                    ArgValue.Imm(instr.dst.toLong())
                ),
                line = instr.line, noThrow = true,
                inputRegsReadByTrampoline = intArrayOf(instr.srcA),
                dstWrittenByTrampoline = instr.dst
            )
            else -> {
                val kind = encodeBoxKind(dstType)
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_UNBOX,
                    listOf(ArgValue.FramePtr, ArgValue.Imm(kind.toLong()), ArgValue.Imm(instr.srcA.toLong())),
                    line = instr.line, skipReloadReg = instr.dst, preserveReturnInTempSlot = true,
                    inputRegsReadByTrampoline = intArrayOf(instr.srcA)
                )
                loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                if (dstCls == DynamoRegisterClass.INT_GPR) {
                    storeInt64(instr.dst, Arm32Register.R0, Arm32Register.R1)
                } else {
                    asm.vmovGprPairToF64(Arm32FpRegister.D0, Arm32Register.R0, Arm32Register.R1)
                    storeFp(instr.dst, Arm32FpRegister.D0)
                }
            }
        }
    }

    private fun loadInt32Operand(blockId: Int, pos: Int, dst: Arm32Register, srcReg: Int, line: Int) {
        when {
            isIntClass(srcReg) -> loadInt32(dst, srcReg)
            isFpClass(srcReg) -> {
                loadFp(Arm32FpRegister.D2, srcReg)
                val sScratch = Arm32FpRegister.D2.code * 2
                asm.vcvtF64ToS32(sScratch, Arm32FpRegister.D2)
                asm.vmovSToGpr(dst, sScratch)
            }
            else -> {
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_UNBOX,
                    listOf(ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.BOX_KIND_I32.toLong()), ArgValue.Imm(srcReg.toLong())),
                    line = line, preserveReturnInTempSlot = true, inputRegsReadByTrampoline = intArrayOf(srcReg)
                )
                loadWordOffset(dst, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
            }
        }
    }

    private fun storeInt32Result(blockId: Int, pos: Int, dstReg: Int, src: Arm32Register, line: Int) {
        when {
            isIntClass(dstReg) -> storeInt32(dstReg, src)
            isFpClass(dstReg) -> {
                val sScratch = Arm32FpRegister.D2.code * 2
                asm.vmovGprToS(sScratch, src)
                asm.vcvtS32ToF64(Arm32FpRegister.D0, sScratch)
                storeFp(dstReg, Arm32FpRegister.D0)
            }
            else -> {
                asm.movReg(Arm32Register.R2, src)
                asm.asrImm(Arm32Register.R3, Arm32Register.R2, 31)
                boxValuePairResult(blockId, pos, NativeFrameLayout.BOX_KIND_I32, Arm32Register.R2, Arm32Register.R3, dstReg, line, noThrow = true)
            }
        }
    }

    private fun loadInt64Operand(blockId: Int, pos: Int, dstLo: Arm32Register, dstHi: Arm32Register, srcReg: Int, line: Int) {
        when {
            isIntClass(srcReg) -> loadInt64(dstLo, dstHi, srcReg)
            isFpClass(srcReg) -> {
                loadFp(Arm32FpRegister.D0, srcReg)
                convertD0ToI64Pair(dstLo, dstHi)
            }
            else -> {
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_UNBOX,
                    listOf(ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.BOX_KIND_I64.toLong()), ArgValue.Imm(srcReg.toLong())),
                    line = line, preserveReturnInTempSlot = true, inputRegsReadByTrampoline = intArrayOf(srcReg)
                )
                loadPairOffset(dstLo, dstHi, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
            }
        }
    }

    private fun storeInt64Result(blockId: Int, pos: Int, dstReg: Int, srcLo: Arm32Register, srcHi: Arm32Register, line: Int) {
        when {
            isIntClass(dstReg) -> storeInt64(dstReg, srcLo, srcHi)
            isFpClass(dstReg) -> {
                convertI64PairToD0(srcLo, srcHi)
                storeFp(dstReg, Arm32FpRegister.D0)
            }
            else -> {
                if (srcLo != Arm32Register.R2 || srcHi != Arm32Register.R3) {
                    asm.movReg(Arm32Register.R2, srcLo)
                    asm.movReg(Arm32Register.R3, srcHi)
                }
                boxValuePairResult(blockId, pos, NativeFrameLayout.BOX_KIND_I64, Arm32Register.R2, Arm32Register.R3, dstReg, line, noThrow = true)
            }
        }
    }

    private fun loadFpOperand(blockId: Int, pos: Int, dstFp: Arm32FpRegister, srcReg: Int, line: Int) {
        when {
            isFpClass(srcReg) -> loadFp(dstFp, srcReg)
            isIntClass(srcReg) -> {
                if (fn.registerTypes[srcReg] == DynamoType.I64) {
                    loadInt64(Arm32Register.R0, Arm32Register.R1, srcReg)
                    convertI64PairToD0(Arm32Register.R0, Arm32Register.R1)
                    if (dstFp != Arm32FpRegister.D0) asm.vmovF64(dstFp, Arm32FpRegister.D0)
                } else {
                    loadInt32(Arm32Register.R0, srcReg)
                    val sScratch = Arm32FpRegister.D2.code * 2
                    asm.vmovGprToS(sScratch, Arm32Register.R0)
                    asm.vcvtS32ToF64(dstFp, sScratch)
                }
            }
            else -> {
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_UNBOX,
                    listOf(ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.BOX_KIND_F64.toLong()), ArgValue.Imm(srcReg.toLong())),
                    line = line, preserveReturnInTempSlot = true, inputRegsReadByTrampoline = intArrayOf(srcReg)
                )
                loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                asm.vmovGprPairToF64(dstFp, Arm32Register.R0, Arm32Register.R1)
            }
        }
    }

    private fun storeFpResult(blockId: Int, pos: Int, dstReg: Int, srcFp: Arm32FpRegister, line: Int) {
        when {
            isFpClass(dstReg) -> storeFp(dstReg, srcFp)
            isIntClass(dstReg) -> {
                if (fn.registerTypes[dstReg] == DynamoType.I64) {
                    if (srcFp != Arm32FpRegister.D0) asm.vmovF64(Arm32FpRegister.D0, srcFp)
                    convertD0ToI64Pair(Arm32Register.R0, Arm32Register.R1)
                    storeInt64(dstReg, Arm32Register.R0, Arm32Register.R1)
                } else {
                    val sScratch = Arm32FpRegister.D2.code * 2
                    asm.vcvtF64ToS32(sScratch, srcFp)
                    asm.vmovSToGpr(Arm32Register.R0, sScratch)
                    storeInt32(dstReg, Arm32Register.R0)
                }
            }
            else -> {
                asm.vmovF64ToGprPair(Arm32Register.R2, Arm32Register.R3, srcFp)
                boxValuePairResult(blockId, pos, NativeFrameLayout.BOX_KIND_F64, Arm32Register.R2, Arm32Register.R3, dstReg, line, noThrow = true)
            }
        }
    }

    private fun boxValuePairResult(
        blockId: Int,
        pos: Int,
        boxKind: Int,
        valLo: Arm32Register,
        valHi: Arm32Register,
        dstReg: Int,
        line: Int,
        noThrow: Boolean
    ) {
        val liveRegs = liveAllocatedRegsAt(pos)
        val mayCatchHere = !noThrow && regionsByBlock[blockId].isNotEmpty()
        if (mayCatchHere) {
            flushRegList(liveRegs)
        } else {
            val callerLive = liveRegs.filter { isCallerSavedReg(it) }
            if (callerLive.isNotEmpty()) flushRegList(callerLive)
        }
        if (!noThrow) {
            emitRecordPcAndBlock(blockId, line)
        }
        if (valLo != Arm32Register.R2 || valHi != Arm32Register.R3) {
            asm.movReg(Arm32Register.R2, valLo)
            asm.movReg(Arm32Register.R3, valHi)
        }
        asm.movReg(Arm32Register.R0, frameReg)
        asm.movImm32(Arm32Register.R1, boxKind)
        asm.movImm32(Arm32Register.R12, dstReg)
        asm.strImm(Arm32Register.R12, Arm32Register.SP, 0)
        loadFrameHeaderWord(Arm32Register.R12, NativeFrameLayout.SLOT_CALL_TABLE)
        asm.ldrImm(Arm32Register.R12, Arm32Register.R12, NativeFrameLayout.FN_BOX * 8)
        asm.blx(Arm32Register.R12)
        if (!noThrow) {
            emitExceptionCheck(blockId)
        }
        reloadLiveRegs(liveRegs, skipReg = dstReg, callerSavedOnly = true)
    }

    private fun emitBinaryI32Direct(
        blockId: Int,
        pos: Int,
        instr: DynamoInstruction,
        emitOp: (Arm32Register, Arm32Register, Arm32Register) -> Unit
    ) {
        val physD = physInt32OrNull(instr.dst)
        val physA = physInt32OrNull(instr.srcA)
        val physB = physInt32OrNull(instr.srcB)

        if (physD != null && isIntClass(instr.srcA) && isIntClass(instr.srcB) &&
            fn.registerTypes[instr.srcA] != DynamoType.I64 && fn.registerTypes[instr.srcB] != DynamoType.I64
        ) {
            val lhs = physA ?: Arm32Register.R0.also { loadInt32(it, instr.srcA) }
            val rhs = physB ?: Arm32Register.R1.also { loadInt32(it, instr.srcB) }
            emitOp(physD, lhs, rhs)
            normalizeInt32InGpr(fn.registerTypes[instr.dst], physD)
            return
        }

        loadInt32Operand(blockId, pos, Arm32Register.R0, instr.srcA, instr.line)
        if (!isIntClass(instr.srcB)) {
            storeFrameHeaderWord(NativeFrameLayout.SLOT_RESERVED, Arm32Register.R0)
            loadInt32Operand(blockId, pos, Arm32Register.R1, instr.srcB, instr.line)
            loadFrameHeaderWord(Arm32Register.R0, NativeFrameLayout.SLOT_RESERVED)
        } else {
            loadInt32(Arm32Register.R1, instr.srcB)
        }
        val dst = physD ?: Arm32Register.R0
        emitOp(dst, Arm32Register.R0, Arm32Register.R1)
        if (physD != null) {
            normalizeInt32InGpr(fn.registerTypes[instr.dst], physD)
        } else {
            storeInt32Result(blockId, pos, instr.dst, Arm32Register.R0, instr.line)
        }
    }

    private fun emitShiftI32(blockId: Int, pos: Int, instr: DynamoInstruction, kind: Int) {
        loadInt32Operand(blockId, pos, Arm32Register.R0, instr.srcA, instr.line)
        if (!isIntClass(instr.srcB)) {
            storeFrameHeaderWord(NativeFrameLayout.SLOT_RESERVED, Arm32Register.R0)
            loadInt32Operand(blockId, pos, Arm32Register.R1, instr.srcB, instr.line)
            loadFrameHeaderWord(Arm32Register.R0, NativeFrameLayout.SLOT_RESERVED)
        } else {
            loadInt32(Arm32Register.R1, instr.srcB)
        }
        // ARM32 masks shift amount by 0xFF; JVM/IR I32 shifts mask by 0x1F.
        asm.andImm(Arm32Register.R1, Arm32Register.R1, 0x1F)
        val dst = physInt32OrNull(instr.dst) ?: Arm32Register.R0
        when (kind) {
            0 -> asm.lslReg(dst, Arm32Register.R0, Arm32Register.R1)
            1 -> asm.asrReg(dst, Arm32Register.R0, Arm32Register.R1)
            else -> asm.lsrReg(dst, Arm32Register.R0, Arm32Register.R1)
        }
        if (physInt32OrNull(instr.dst) != null) {
            normalizeInt32InGpr(fn.registerTypes[instr.dst], dst)
        } else {
            storeInt32Result(blockId, pos, instr.dst, Arm32Register.R0, instr.line)
        }
    }

    private fun emitDivRemI32(blockId: Int, pos: Int, instr: DynamoInstruction) {
        loadInt32Operand(blockId, pos, Arm32Register.R0, instr.srcA, instr.line)
        if (!isIntClass(instr.srcB)) {
            storeFrameHeaderWord(NativeFrameLayout.SLOT_RESERVED, Arm32Register.R0)
            loadInt32Operand(blockId, pos, Arm32Register.R1, instr.srcB, instr.line)
            loadFrameHeaderWord(Arm32Register.R0, NativeFrameLayout.SLOT_RESERVED)
        } else {
            loadInt32(Arm32Register.R1, instr.srcB)
        }

        val nonZeroLbl = asm.createLabel("div32_nz")
        val overflowLbl = asm.createLabel("div32_ovf")
        val doneLbl = asm.createLabel("div32_done")
        asm.cmpImm(Arm32Register.R1, 0)
        asm.b(nonZeroLbl, Arm32Condition.NE)
        emitTrampolineCall(blockId, pos, NativeFrameLayout.FN_THROW_DIV_ZERO, listOf(ArgValue.FramePtr), line = instr.line)
        asm.b(doneLbl)

        asm.bind(nonZeroLbl)
        // Int.MIN_VALUE / -1 -> Int.MIN_VALUE, rem -> 0
        asm.movImm32(Arm32Register.R2, Int.MIN_VALUE)
        asm.cmpReg(Arm32Register.R0, Arm32Register.R2)
        val normalLbl = asm.createLabel("div32_norm")
        asm.b(normalLbl, Arm32Condition.NE)
        asm.movImm32(Arm32Register.R2, -1)
        asm.cmpReg(Arm32Register.R1, Arm32Register.R2)
        asm.b(overflowLbl, Arm32Condition.EQ)

        asm.bind(normalLbl)
        // Unsigned restoring division on |a| (R0) / |b| (R1), keeping signs in SLOT_RESERVED (lo=signQ, hi=signA).
        asm.eorReg(Arm32Register.R2, Arm32Register.R0, Arm32Register.R1)
        asm.asrImm(Arm32Register.R2, Arm32Register.R2, 31)
        asm.asrImm(Arm32Register.R3, Arm32Register.R0, 31)
        storePairOffset(Arm32Register.R2, Arm32Register.R3, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)

        asm.cmpImm(Arm32Register.R0, 0)
        asm.rsbImm(Arm32Register.R0, Arm32Register.R0, 0, cond = Arm32Condition.LT)
        asm.cmpImm(Arm32Register.R1, 0)
        asm.rsbImm(Arm32Register.R1, Arm32Register.R1, 0, cond = Arm32Condition.LT)

        // R0 = dividend/rem, R1 = divisor, R2 = quotient, R3 = bit/shift
        asm.movImm32(Arm32Register.R2, 0)
        asm.clz(Arm32Register.R3, Arm32Register.R1)
        asm.clz(Arm32Register.R12, Arm32Register.R0)
        asm.subReg(Arm32Register.R3, Arm32Register.R3, Arm32Register.R12)
        val divDoneLoop = asm.createLabel("div32_loop_done")
        asm.cmpImm(Arm32Register.R3, 0)
        asm.b(divDoneLoop, Arm32Condition.LT)
        asm.lslReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R3)
        asm.movImm32(Arm32Register.R12, 1)
        asm.lslReg(Arm32Register.R3, Arm32Register.R12, Arm32Register.R3)

        val divLoop = asm.createLabel("div32_loop")
        asm.bind(divLoop)
        asm.cmpReg(Arm32Register.R0, Arm32Register.R1)
        asm.subReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R1, cond = Arm32Condition.CS)
        asm.orrReg(Arm32Register.R2, Arm32Register.R2, Arm32Register.R3, cond = Arm32Condition.CS)
        asm.lsrImm(Arm32Register.R1, Arm32Register.R1, 1)
        asm.lsrImm(Arm32Register.R3, Arm32Register.R3, 1)
        asm.cmpImm(Arm32Register.R3, 0)
        asm.b(divLoop, Arm32Condition.NE)

        asm.bind(divDoneLoop)
        loadPairOffset(Arm32Register.R1, Arm32Register.R3, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        if (instr.opcode == DynamoOpcode.DIV_I32) {
            asm.movReg(Arm32Register.R0, Arm32Register.R2)
            asm.cmpImm(Arm32Register.R1, 0)
            asm.rsbImm(Arm32Register.R0, Arm32Register.R0, 0, cond = Arm32Condition.NE)
        } else {
            asm.cmpImm(Arm32Register.R3, 0)
            asm.rsbImm(Arm32Register.R0, Arm32Register.R0, 0, cond = Arm32Condition.NE)
        }
        asm.b(doneLbl)

        asm.bind(overflowLbl)
        asm.movImm32(Arm32Register.R0, if (instr.opcode == DynamoOpcode.DIV_I32) Int.MIN_VALUE else 0)
        asm.bind(doneLbl)
        storeInt32Result(blockId, pos, instr.dst, Arm32Register.R0, instr.line)
    }

    private fun emitBinaryI64(blockId: Int, pos: Int, instr: DynamoInstruction, op: () -> Unit) {
        loadInt64Operand(blockId, pos, Arm32Register.R0, Arm32Register.R1, instr.srcA, instr.line)
        if (!isIntClass(instr.srcB)) {
            storePairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            loadInt64Operand(blockId, pos, Arm32Register.R2, Arm32Register.R3, instr.srcB, instr.line)
            loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        } else {
            loadInt64(Arm32Register.R2, Arm32Register.R3, instr.srcB)
        }
        op()
        storeInt64Result(blockId, pos, instr.dst, Arm32Register.R0, Arm32Register.R1, instr.line)
    }

    private fun emitMulI64(blockId: Int, pos: Int, instr: DynamoInstruction) {
        loadInt64Operand(blockId, pos, Arm32Register.R0, Arm32Register.R1, instr.srcA, instr.line)
        if (!isIntClass(instr.srcB)) {
            storePairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            loadInt64Operand(blockId, pos, Arm32Register.R2, Arm32Register.R3, instr.srcB, instr.line)
            loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        } else {
            loadInt64(Arm32Register.R2, Arm32Register.R3, instr.srcB)
        }
        asm.mul(Arm32Register.R3, Arm32Register.R0, Arm32Register.R3)
        asm.mla(Arm32Register.R3, Arm32Register.R1, Arm32Register.R2, Arm32Register.R3)
        asm.umull(Arm32Register.R0, Arm32Register.R1, Arm32Register.R0, Arm32Register.R2)
        asm.addReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R3)
        storeInt64Result(blockId, pos, instr.dst, Arm32Register.R0, Arm32Register.R1, instr.line)
    }

    private fun emitShiftI64(blockId: Int, pos: Int, instr: DynamoInstruction, kind: Int) {
        loadInt64Operand(blockId, pos, Arm32Register.R0, Arm32Register.R1, instr.srcA, instr.line)
        if (!isIntClass(instr.srcB)) {
            storePairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            loadInt32Operand(blockId, pos, Arm32Register.R2, instr.srcB, instr.line)
            loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        } else {
            loadInt32(Arm32Register.R2, instr.srcB)
        }
        asm.andImm(Arm32Register.R2, Arm32Register.R2, 63)
        val doneLbl = asm.createLabel("sh64_done")
        val ge32Lbl = asm.createLabel("sh64_ge32")
        asm.cmpImm(Arm32Register.R2, 0)
        asm.b(doneLbl, Arm32Condition.EQ)
        asm.cmpImm(Arm32Register.R2, 32)
        asm.b(ge32Lbl, Arm32Condition.GE)

        // 1..31
        asm.rsbImm(Arm32Register.R3, Arm32Register.R2, 32)
        when (kind) {
            0 -> { // SHL
                asm.lslReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R2)
                asm.lsrReg(Arm32Register.R12, Arm32Register.R0, Arm32Register.R3)
                asm.orrReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R12)
                asm.lslReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R2)
            }
            1 -> { // SHR
                asm.lsrReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R2)
                asm.lslReg(Arm32Register.R12, Arm32Register.R1, Arm32Register.R3)
                asm.orrReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R12)
                asm.asrReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R2)
            }
            else -> { // USHR
                asm.lsrReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R2)
                asm.lslReg(Arm32Register.R12, Arm32Register.R1, Arm32Register.R3)
                asm.orrReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R12)
                asm.lsrReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R2)
            }
        }
        asm.b(doneLbl)

        asm.bind(ge32Lbl)
        asm.subImm(Arm32Register.R2, Arm32Register.R2, 32)
        when (kind) {
            0 -> {
                asm.lslReg(Arm32Register.R1, Arm32Register.R0, Arm32Register.R2)
                asm.movImm32(Arm32Register.R0, 0)
            }
            1 -> {
                asm.asrReg(Arm32Register.R0, Arm32Register.R1, Arm32Register.R2)
                asm.asrImm(Arm32Register.R1, Arm32Register.R1, 31)
            }
            else -> {
                asm.lsrReg(Arm32Register.R0, Arm32Register.R1, Arm32Register.R2)
                asm.movImm32(Arm32Register.R1, 0)
            }
        }
        asm.bind(doneLbl)
        storeInt64Result(blockId, pos, instr.dst, Arm32Register.R0, Arm32Register.R1, instr.line)
    }

    private fun emitDivRemI64(blockId: Int, pos: Int, instr: DynamoInstruction) {
        loadInt64Operand(blockId, pos, Arm32Register.R0, Arm32Register.R1, instr.srcA, instr.line)
        if (!isIntClass(instr.srcB)) {
            storePairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            loadInt64Operand(blockId, pos, Arm32Register.R2, Arm32Register.R3, instr.srcB, instr.line)
            loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        } else {
            loadInt64(Arm32Register.R2, Arm32Register.R3, instr.srcB)
        }

        val nzLbl = asm.createLabel("div64_nz")
        val doneLbl = asm.createLabel("div64_done")
        asm.orrReg(Arm32Register.R12, Arm32Register.R2, Arm32Register.R3)
        asm.cmpImm(Arm32Register.R12, 0)
        asm.b(nzLbl, Arm32Condition.NE)
        emitTrampolineCall(blockId, pos, NativeFrameLayout.FN_THROW_DIV_ZERO, listOf(ArgValue.FramePtr), line = instr.line)
        asm.b(doneLbl)

        asm.bind(nzLbl)
        // Store |b| and signs in frame TEMP_0 / RESERVED, run 64-step restoring loop using R0:R1 as Q and R12/stack for Rem.
        // Push R4..R7 temporarily? Wait: we can use frame slots SLOT_TEMP_0 (divisor), SLOT_RESERVED (signs+rem) or push {R4..R7} cleanly!
        asm.push(listOf(Arm32Register.R4, Arm32Register.R5, Arm32Register.R6, Arm32Register.R7))
        // Signs: R4 = (hiA ^ hiB) >> 31, R5 = hiA >> 31
        asm.eorReg(Arm32Register.R4, Arm32Register.R1, Arm32Register.R3)
        asm.asrImm(Arm32Register.R4, Arm32Register.R4, 31)
        asm.asrImm(Arm32Register.R5, Arm32Register.R1, 31)
        storePairOffset(Arm32Register.R4, Arm32Register.R5, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)

        // abs(a) -> R0:R1
        asm.cmpImm(Arm32Register.R1, 0)
        val aPos = asm.createLabel("div64_apos")
        asm.b(aPos, Arm32Condition.GE)
        asm.rsbImm(Arm32Register.R0, Arm32Register.R0, 0, setFlags = true)
        asm.rscImm(Arm32Register.R1, Arm32Register.R1, 0)
        asm.bind(aPos)

        // abs(b) -> R2:R3
        asm.cmpImm(Arm32Register.R3, 0)
        val bPos = asm.createLabel("div64_bpos")
        asm.b(bPos, Arm32Condition.GE)
        asm.rsbImm(Arm32Register.R2, Arm32Register.R2, 0, setFlags = true)
        asm.rscImm(Arm32Register.R3, Arm32Register.R3, 0)
        asm.bind(bPos)

        // R4:R5 = rem = 0; R6 = count = 64
        asm.movImm32(Arm32Register.R4, 0)
        asm.movImm32(Arm32Register.R5, 0)
        asm.movImm32(Arm32Register.R6, 64)
        val loopLbl = asm.createLabel("div64_loop")
        asm.bind(loopLbl)
        // Shift (R5:R4:R1:R0) left by 1
        asm.addReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R0, setFlags = true)
        asm.adcReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R1, setFlags = true)
        asm.adcReg(Arm32Register.R4, Arm32Register.R4, Arm32Register.R4, setFlags = true)
        asm.adcReg(Arm32Register.R5, Arm32Register.R5, Arm32Register.R5)
        // Compare R5:R4 >= R3:R2 -> subtract and set bit 0 of R0
        asm.subReg(Arm32Register.R7, Arm32Register.R4, Arm32Register.R2, setFlags = true)
        asm.sbcReg(Arm32Register.R12, Arm32Register.R5, Arm32Register.R3, setFlags = true)
        val skipSub = asm.createLabel("div64_skip")
        asm.b(skipSub, Arm32Condition.CC)
        asm.movReg(Arm32Register.R4, Arm32Register.R7)
        asm.movReg(Arm32Register.R5, Arm32Register.R12)
        asm.orrImm(Arm32Register.R0, Arm32Register.R0, 1)
        asm.bind(skipSub)
        asm.subImm(Arm32Register.R6, Arm32Register.R6, 1, setFlags = true)
        asm.b(loopLbl, Arm32Condition.NE)

        // Restore signs from SLOT_RESERVED -> R2 (signQ), R3 (signR)
        loadPairOffset(Arm32Register.R2, Arm32Register.R3, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        if (instr.opcode == DynamoOpcode.DIV_I64) {
            asm.cmpImm(Arm32Register.R2, 0)
            val noNegQ = asm.createLabel("div64_nonegq")
            asm.b(noNegQ, Arm32Condition.EQ)
            asm.rsbImm(Arm32Register.R0, Arm32Register.R0, 0, setFlags = true)
            asm.rscImm(Arm32Register.R1, Arm32Register.R1, 0)
            asm.bind(noNegQ)
        } else {
            asm.movReg(Arm32Register.R0, Arm32Register.R4)
            asm.movReg(Arm32Register.R1, Arm32Register.R5)
            asm.cmpImm(Arm32Register.R3, 0)
            val noNegR = asm.createLabel("div64_nonegr")
            asm.b(noNegR, Arm32Condition.EQ)
            asm.rsbImm(Arm32Register.R0, Arm32Register.R0, 0, setFlags = true)
            asm.rscImm(Arm32Register.R1, Arm32Register.R1, 0)
            asm.bind(noNegR)
        }
        asm.pop(listOf(Arm32Register.R4, Arm32Register.R5, Arm32Register.R6, Arm32Register.R7))
        asm.bind(doneLbl)
        storeInt64Result(blockId, pos, instr.dst, Arm32Register.R0, Arm32Register.R1, instr.line)
    }

    private fun emitCmpI64(blockId: Int, pos: Int, instr: DynamoInstruction) {
        loadInt64Operand(blockId, pos, Arm32Register.R0, Arm32Register.R1, instr.srcA, instr.line)
        if (!isIntClass(instr.srcB)) {
            storePairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            loadInt64Operand(blockId, pos, Arm32Register.R2, Arm32Register.R3, instr.srcB, instr.line)
            loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        } else {
            loadInt64(Arm32Register.R2, Arm32Register.R3, instr.srcB)
        }
        val resDone = asm.createLabel("cmp64_done")
        val lowCheck = asm.createLabel("cmp64_low")
        asm.cmpReg(Arm32Register.R1, Arm32Register.R3)
        asm.b(lowCheck, Arm32Condition.EQ)
        when (instr.predicate) {
            DynamoCmpPredicate.EQ -> asm.movImm32(Arm32Register.R0, 0)
            DynamoCmpPredicate.NE -> asm.movImm32(Arm32Register.R0, 1)
            DynamoCmpPredicate.LT, DynamoCmpPredicate.LE -> {
                asm.movImm32(Arm32Register.R0, 1, Arm32Condition.LT)
                asm.movImm32(Arm32Register.R0, 0, Arm32Condition.GE)
            }
            DynamoCmpPredicate.GT, DynamoCmpPredicate.GE -> {
                asm.movImm32(Arm32Register.R0, 1, Arm32Condition.GT)
                asm.movImm32(Arm32Register.R0, 0, Arm32Condition.LE)
            }
        }
        asm.b(resDone)
        asm.bind(lowCheck)
        asm.cmpReg(Arm32Register.R0, Arm32Register.R2)
        val uCond = when (instr.predicate) {
            DynamoCmpPredicate.EQ -> Arm32Condition.EQ
            DynamoCmpPredicate.NE -> Arm32Condition.NE
            DynamoCmpPredicate.LT -> Arm32Condition.CC
            DynamoCmpPredicate.LE -> Arm32Condition.LS
            DynamoCmpPredicate.GT -> Arm32Condition.HI
            DynamoCmpPredicate.GE -> Arm32Condition.CS
        }
        asm.movImm32(Arm32Register.R0, 1, uCond)
        asm.movImm32(Arm32Register.R0, 0, uCond.invert())
        asm.bind(resDone)
        storeInt32Result(blockId, pos, instr.dst, Arm32Register.R0, instr.line)
    }

    private fun emitUnaryF64Direct(
        blockId: Int,
        pos: Int,
        instr: DynamoInstruction,
        emitOp: (Arm32FpRegister, Arm32FpRegister) -> Unit
    ) {
        val physD = physFpOrNull(instr.dst)
        val physA = physFpOrNull(instr.srcA)
        if (physD != null && isFpClass(instr.srcA)) {
            val src = physA ?: Arm32FpRegister.D0.also { loadFp(it, instr.srcA) }
            emitOp(physD, src)
            if (fn.registerTypes[instr.dst] == DynamoType.F32) {
                val sScratch = Arm32FpRegister.D2.code * 2
                asm.vcvtF64ToF32(sScratch, physD)
                asm.vcvtF32ToF64(physD, sScratch)
            }
        } else {
            loadFpOperand(blockId, pos, Arm32FpRegister.D0, instr.srcA, instr.line)
            emitOp(Arm32FpRegister.D0, Arm32FpRegister.D0)
            storeFpResult(blockId, pos, instr.dst, Arm32FpRegister.D0, instr.line)
        }
    }

    private fun emitBinaryF64Direct(
        blockId: Int,
        pos: Int,
        instr: DynamoInstruction,
        emitOp: (Arm32FpRegister, Arm32FpRegister, Arm32FpRegister) -> Unit
    ) {
        val physD = physFpOrNull(instr.dst)
        val physA = physFpOrNull(instr.srcA)
        val physB = physFpOrNull(instr.srcB)

        if (physD != null && isFpClass(instr.srcA) && isFpClass(instr.srcB)) {
            val lhs = physA ?: Arm32FpRegister.D0.also { loadFp(it, instr.srcA) }
            val rhs = physB ?: Arm32FpRegister.D1.also { loadFp(it, instr.srcB) }
            emitOp(physD, lhs, rhs)
            if (fn.registerTypes[instr.dst] == DynamoType.F32) {
                val sScratch = Arm32FpRegister.D2.code * 2
                asm.vcvtF64ToF32(sScratch, physD)
                asm.vcvtF32ToF64(physD, sScratch)
            }
            return
        }

        loadFpOperand(blockId, pos, Arm32FpRegister.D0, instr.srcA, instr.line)
        if (isObjClass(instr.srcB)) {
            storeFpOffset(Arm32FpRegister.D0, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            loadFpOperand(blockId, pos, Arm32FpRegister.D1, instr.srcB, instr.line)
            loadFpOffset(Arm32FpRegister.D0, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        } else {
            loadFpOperand(blockId, pos, Arm32FpRegister.D1, instr.srcB, instr.line)
        }
        val dst = physD ?: Arm32FpRegister.D0
        emitOp(dst, Arm32FpRegister.D0, Arm32FpRegister.D1)
        if (physD != null) {
            if (fn.registerTypes[instr.dst] == DynamoType.F32) {
                val sScratch = Arm32FpRegister.D2.code * 2
                asm.vcvtF64ToF32(sScratch, physD)
                asm.vcvtF32ToF64(physD, sScratch)
            }
        } else {
            storeFpResult(blockId, pos, instr.dst, Arm32FpRegister.D0, instr.line)
        }
    }

    private fun emitMinMaxF64(blockId: Int, pos: Int, instr: DynamoInstruction, isMax: Boolean) {
        loadFpOperand(blockId, pos, Arm32FpRegister.D0, instr.srcA, instr.line)
        if (isObjClass(instr.srcB)) {
            storeFpOffset(Arm32FpRegister.D0, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            loadFpOperand(blockId, pos, Arm32FpRegister.D1, instr.srcB, instr.line)
            loadFpOffset(Arm32FpRegister.D0, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        } else {
            loadFpOperand(blockId, pos, Arm32FpRegister.D1, instr.srcB, instr.line)
        }
        asm.vcmpF64(Arm32FpRegister.D0, Arm32FpRegister.D1)
        asm.vmrsApsrNzcv()
        val nanLbl = asm.createLabel("minmax_nan")
        val doneLbl = asm.createLabel("minmax_done")
        asm.b(nanLbl, Arm32Condition.VS)
        asm.vmovF64(Arm32FpRegister.D0, Arm32FpRegister.D1, if (isMax) Arm32Condition.LT else Arm32Condition.GT)
        asm.b(doneLbl)
        asm.bind(nanLbl)
        // Propagate NaN (D0 + D1 produces quiet NaN if either is NaN)
        asm.vaddF64(Arm32FpRegister.D0, Arm32FpRegister.D0, Arm32FpRegister.D1)
        asm.bind(doneLbl)
        storeFpResult(blockId, pos, instr.dst, Arm32FpRegister.D0, instr.line)
    }

    private fun emitCopysignF64(blockId: Int, pos: Int, instr: DynamoInstruction) {
        loadFpOperand(blockId, pos, Arm32FpRegister.D0, instr.srcA, instr.line)
        if (isObjClass(instr.srcB)) {
            storeFpOffset(Arm32FpRegister.D0, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            loadFpOperand(blockId, pos, Arm32FpRegister.D1, instr.srcB, instr.line)
            loadFpOffset(Arm32FpRegister.D0, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        } else {
            loadFpOperand(blockId, pos, Arm32FpRegister.D1, instr.srcB, instr.line)
        }
        asm.vmovF64ToGprPair(Arm32Register.R0, Arm32Register.R1, Arm32FpRegister.D0)
        asm.vmovF64ToGprPair(Arm32Register.R2, Arm32Register.R3, Arm32FpRegister.D1)
        asm.movImm32(Arm32Register.R12, 0x7FFF_FFFF)
        asm.andReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R12)
        asm.movImm32(Arm32Register.R12, Int.MIN_VALUE)
        asm.andReg(Arm32Register.R3, Arm32Register.R3, Arm32Register.R12)
        asm.orrReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R3)
        asm.vmovGprPairToF64(Arm32FpRegister.D0, Arm32Register.R0, Arm32Register.R1)
        storeFpResult(blockId, pos, instr.dst, Arm32FpRegister.D0, instr.line)
    }

    private fun emitRoundF64(blockId: Int, pos: Int, instr: DynamoInstruction, mode: Int) {
        // IEEE-754 exact trunc (mode=2), floor (mode=0), ceil (mode=1) using VFPv3-D16 + ARMv7 GPRs.
        loadFpOperand(blockId, pos, Arm32FpRegister.D0, instr.srcA, instr.line)
        asm.vmovF64ToGprPair(Arm32Register.R0, Arm32Register.R1, Arm32FpRegister.D0)
        asm.vmovF64(Arm32FpRegister.D1, Arm32FpRegister.D0) // keep original x in D1

        // e = ((R1 ushr 20) & 0x7FF) - 1023
        asm.lsrImm(Arm32Register.R2, Arm32Register.R1, 20)
        asm.movImm32(Arm32Register.R3, 0x7FF)
        asm.andReg(Arm32Register.R2, Arm32Register.R2, Arm32Register.R3)
        asm.movImm32(Arm32Register.R3, 1023)
        asm.subReg(Arm32Register.R2, Arm32Register.R2, Arm32Register.R3)

        val doneTrunc = asm.createLabel("rnd_trunc_done")
        val smallLbl = asm.createLabel("rnd_small")
        val hiMaskLbl = asm.createLabel("rnd_himask")
        asm.cmpImm(Arm32Register.R2, 52)
        asm.b(doneTrunc, Arm32Condition.GE) // NaN, Inf, or already integer
        asm.cmpImm(Arm32Register.R2, 0)
        asm.b(smallLbl, Arm32Condition.LT)

        asm.cmpImm(Arm32Register.R2, 20)
        asm.b(hiMaskLbl, Arm32Condition.LE)
        // e in 21..51: keep hi, clear (52 - e) low bits of lo
        asm.movImm32(Arm32Register.R3, 52)
        asm.subReg(Arm32Register.R2, Arm32Register.R3, Arm32Register.R2)
        asm.movImm32(Arm32Register.R3, -1)
        asm.lslReg(Arm32Register.R3, Arm32Register.R3, Arm32Register.R2)
        asm.andReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R3)
        asm.b(doneTrunc)

        asm.bind(hiMaskLbl)
        // e in 0..20: lo = 0, clear (20 - e) low bits of hi
        asm.movImm32(Arm32Register.R0, 0)
        asm.movImm32(Arm32Register.R3, 20)
        asm.subReg(Arm32Register.R2, Arm32Register.R3, Arm32Register.R2)
        asm.movImm32(Arm32Register.R3, -1)
        asm.lslReg(Arm32Register.R3, Arm32Register.R3, Arm32Register.R2)
        asm.andReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R3)
        asm.b(doneTrunc)

        asm.bind(smallLbl)
        // |x| < 1.0 -> signed zero
        asm.movImm32(Arm32Register.R0, 0)
        asm.movImm32(Arm32Register.R3, Int.MIN_VALUE)
        asm.andReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R3)

        asm.bind(doneTrunc)
        asm.vmovGprPairToF64(Arm32FpRegister.D0, Arm32Register.R0, Arm32Register.R1)
        if (mode != 2) {
            // Adjust by +/- 1.0 if trunc(x) != x and sign matches floor/ceil.
            asm.vcmpF64(Arm32FpRegister.D0, Arm32FpRegister.D1)
            asm.vmrsApsrNzcv()
            val doneRound = asm.createLabel("rnd_done")
            asm.b(doneRound, Arm32Condition.EQ)
            // Check sign bit of x in R1 (negative if < 0)
            asm.vmovF64ToGprPair(Arm32Register.R2, Arm32Register.R3, Arm32FpRegister.D1)
            asm.cmpImm(Arm32Register.R3, 0)
            if (mode == 0) { // floor: if x < 0, subtract 1.0
                asm.b(doneRound, Arm32Condition.GE)
            } else { // ceil: if x >= 0, add 1.0
                asm.b(doneRound, Arm32Condition.LT)
            }
            val oneBits = 1.0.toRawBits()
            asm.movImm32(Arm32Register.R0, oneBits.toInt())
            asm.movImm32(Arm32Register.R1, (oneBits ushr 32).toInt())
            asm.vmovGprPairToF64(Arm32FpRegister.D2, Arm32Register.R0, Arm32Register.R1)
            if (mode == 0) {
                asm.vsubF64(Arm32FpRegister.D0, Arm32FpRegister.D0, Arm32FpRegister.D2)
            } else {
                asm.vaddF64(Arm32FpRegister.D0, Arm32FpRegister.D0, Arm32FpRegister.D2)
            }
            asm.bind(doneRound)
        }
        storeFpResult(blockId, pos, instr.dst, Arm32FpRegister.D0, instr.line)
    }

    private fun emitCmpF64(blockId: Int, pos: Int, instr: DynamoInstruction) {
        loadFpOperand(blockId, pos, Arm32FpRegister.D0, instr.srcA, instr.line)
        if (isObjClass(instr.srcB)) {
            storeFpOffset(Arm32FpRegister.D0, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            loadFpOperand(blockId, pos, Arm32FpRegister.D1, instr.srcB, instr.line)
            loadFpOffset(Arm32FpRegister.D0, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        } else {
            loadFpOperand(blockId, pos, Arm32FpRegister.D1, instr.srcB, instr.line)
        }
        asm.vcmpF64(Arm32FpRegister.D0, Arm32FpRegister.D1)
        asm.vmrsApsrNzcv()
        when (instr.predicate) {
            DynamoCmpPredicate.EQ -> {
                asm.movImm32(Arm32Register.R0, 1, Arm32Condition.EQ)
                asm.movImm32(Arm32Register.R0, 0, Arm32Condition.NE)
            }
            DynamoCmpPredicate.NE -> {
                asm.movImm32(Arm32Register.R0, 1, Arm32Condition.NE)
                asm.movImm32(Arm32Register.R0, 0, Arm32Condition.EQ)
            }
            DynamoCmpPredicate.GT -> {
                asm.movImm32(Arm32Register.R0, 1, Arm32Condition.GT)
                asm.movImm32(Arm32Register.R0, 0, Arm32Condition.LE)
            }
            DynamoCmpPredicate.GE -> {
                asm.movImm32(Arm32Register.R0, 1, Arm32Condition.GE)
                asm.movImm32(Arm32Register.R0, 0, Arm32Condition.LT)
            }
            DynamoCmpPredicate.LT -> {
                // MI (N==1) means D0 < D1 (strictly less than, false on NaN since VFP sets NZCV=0011 on NaN!).
                asm.movImm32(Arm32Register.R0, 1, Arm32Condition.MI)
                asm.movImm32(Arm32Register.R0, 0, Arm32Condition.PL)
            }
            DynamoCmpPredicate.LE -> {
                // LS (C==0 || Z==1) means D0 <= D1 (false on NaN because VFP sets C=1, Z=0 on NaN!).
                asm.movImm32(Arm32Register.R0, 1, Arm32Condition.LS)
                asm.movImm32(Arm32Register.R0, 0, Arm32Condition.HI)
            }
        }
        storeInt32Result(blockId, pos, instr.dst, Arm32Register.R0, instr.line)
    }

    private fun emitLibmCall(blockId: Int, pos: Int, instr: DynamoInstruction, tableIndex: Int, arity: Int) {
        // AAPCS-VFP softfp: arg0 in R0:R1, arg1 in R2:R3, arg2 (for FMA) in [SP+0..7]; return in R0:R1.
        val liveRegs = liveAllocatedRegsAt(pos)
        val callerLive = liveRegs.filter { isCallerSavedReg(it) }
        if (callerLive.isNotEmpty()) flushRegList(callerLive)

        loadFpOperand(blockId, pos, Arm32FpRegister.D0, instr.srcA, instr.line)
        if (arity >= 2) {
            storeFpOffset(Arm32FpRegister.D0, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
            loadFpOperand(blockId, pos, Arm32FpRegister.D1, instr.srcB, instr.line)
            if (arity >= 3) {
                storeFpOffset(Arm32FpRegister.D1, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
                loadFpOperand(blockId, pos, Arm32FpRegister.D2, instr.srcC, instr.line)
                storeFpOffset(Arm32FpRegister.D2, Arm32Register.SP, 0)
                loadFpOffset(Arm32FpRegister.D1, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            }
            loadFpOffset(Arm32FpRegister.D0, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
            asm.vmovF64ToGprPair(Arm32Register.R2, Arm32Register.R3, Arm32FpRegister.D1)
        }
        asm.vmovF64ToGprPair(Arm32Register.R0, Arm32Register.R1, Arm32FpRegister.D0)

        loadFrameHeaderWord(Arm32Register.R12, NativeFrameLayout.SLOT_CALL_TABLE)
        asm.ldrImm(Arm32Register.R12, Arm32Register.R12, tableIndex * 8)
        asm.blx(Arm32Register.R12)

        asm.vmovGprPairToF64(Arm32FpRegister.D0, Arm32Register.R0, Arm32Register.R1)
        reloadLiveRegs(callerLive, skipReg = instr.dst, callerSavedOnly = true)
        storeFpResult(blockId, pos, instr.dst, Arm32FpRegister.D0, instr.line)
    }

    private fun evalConditionToTemp(blockId: Int, pos: Int, condReg: Int, line: Int) {
        when {
            isIntClass(condReg) -> {
                if (fn.registerTypes[condReg] == DynamoType.I64) {
                    loadInt64(Arm32Register.R0, Arm32Register.R1, condReg)
                    asm.orrReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R1)
                } else {
                    loadInt32(Arm32Register.R0, condReg)
                }
                asm.cmpImm(Arm32Register.R0, 0)
                asm.movImm32(Arm32Register.R0, 1, Arm32Condition.NE)
                asm.movImm32(Arm32Register.R0, 0, Arm32Condition.EQ)
                storeFrameHeaderWord(NativeFrameLayout.SLOT_TEMP_0, Arm32Register.R0)
            }
            isFpClass(condReg) -> {
                loadFp(Arm32FpRegister.D0, condReg)
                asm.vmovF64ToGprPair(Arm32Register.R0, Arm32Register.R1, Arm32FpRegister.D0)
                asm.lslImm(Arm32Register.R1, Arm32Register.R1, 1)
                asm.orrReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R1)
                val zeroOrNan = asm.createLabel("cond_fp_z")
                val done = asm.createLabel("cond_fp_d")
                asm.cmpImm(Arm32Register.R0, 0)
                asm.b(zeroOrNan, Arm32Condition.EQ)
                asm.vcmpF64(Arm32FpRegister.D0, Arm32FpRegister.D0)
                asm.vmrsApsrNzcv()
                asm.movImm32(Arm32Register.R0, 1, Arm32Condition.VC)
                asm.movImm32(Arm32Register.R0, 0, Arm32Condition.VS)
                asm.b(done)
                asm.bind(zeroOrNan)
                asm.movImm32(Arm32Register.R0, 0)
                asm.bind(done)
                storeFrameHeaderWord(NativeFrameLayout.SLOT_TEMP_0, Arm32Register.R0)
            }
            else -> {
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_IS_TRUTHY,
                    listOf(ArgValue.FramePtr, ArgValue.Imm(condReg.toLong())),
                    line = line, preserveReturnInTempSlot = true, inputRegsReadByTrampoline = intArrayOf(condReg)
                )
            }
        }
    }

    private fun emitSelectI32(blockId: Int, pos: Int, instr: DynamoInstruction) {
        evalConditionToTemp(blockId, pos, instr.srcC, instr.line)
        loadInt32Operand(blockId, pos, Arm32Register.R0, instr.srcA, instr.line)
        storeFrameHeaderWord(NativeFrameLayout.SLOT_RESERVED, Arm32Register.R0)
        loadInt32Operand(blockId, pos, Arm32Register.R1, instr.srcB, instr.line)
        loadFrameHeaderWord(Arm32Register.R0, NativeFrameLayout.SLOT_RESERVED)
        loadFrameHeaderWord(Arm32Register.R2, NativeFrameLayout.SLOT_TEMP_0)
        asm.cmpImm(Arm32Register.R2, 0)
        asm.movReg(Arm32Register.R0, Arm32Register.R1, Arm32Condition.EQ)
        storeInt32Result(blockId, pos, instr.dst, Arm32Register.R0, instr.line)
    }

    private fun emitSelectI64(blockId: Int, pos: Int, instr: DynamoInstruction) {
        // Save condition in SLOT_TEMP_0 first, then load A and B!
        evalConditionToTemp(blockId, pos, instr.srcC, instr.line)
        loadInt64Operand(blockId, pos, Arm32Register.R0, Arm32Register.R1, instr.srcA, instr.line)
        storePairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        loadInt64Operand(blockId, pos, Arm32Register.R2, Arm32Register.R3, instr.srcB, instr.line)
        loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        loadFrameHeaderWord(Arm32Register.R12, NativeFrameLayout.SLOT_TEMP_0)
        asm.cmpImm(Arm32Register.R12, 0)
        asm.movReg(Arm32Register.R0, Arm32Register.R2, Arm32Condition.EQ)
        asm.movReg(Arm32Register.R1, Arm32Register.R3, Arm32Condition.EQ)
        storeInt64Result(blockId, pos, instr.dst, Arm32Register.R0, Arm32Register.R1, instr.line)
    }

    private fun emitSelectF64(blockId: Int, pos: Int, instr: DynamoInstruction) {
        evalConditionToTemp(blockId, pos, instr.srcC, instr.line)
        loadFpOperand(blockId, pos, Arm32FpRegister.D0, instr.srcA, instr.line)
        storeFpOffset(Arm32FpRegister.D0, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        loadFpOperand(blockId, pos, Arm32FpRegister.D1, instr.srcB, instr.line)
        loadFpOffset(Arm32FpRegister.D0, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        loadFrameHeaderWord(Arm32Register.R12, NativeFrameLayout.SLOT_TEMP_0)
        asm.cmpImm(Arm32Register.R12, 0)
        asm.vmovF64(Arm32FpRegister.D0, Arm32FpRegister.D1, Arm32Condition.EQ)
        storeFpResult(blockId, pos, instr.dst, Arm32FpRegister.D0, instr.line)
    }

    private fun emitMemLoad(blockId: Int, pos: Int, instr: DynamoInstruction, memKind: Int, width: Int) {
        if (isObjClass(instr.srcB)) {
            val reads = if (instr.srcA >= 0) intArrayOf(instr.srcA, instr.srcB) else intArrayOf(instr.srcB)
            emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_MEM_LOAD,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(memKind.toLong()), ArgValue.Imm(instr.srcA.toLong()),
                    ArgValue.Imm(instr.srcB.toLong()), ArgValue.Imm64(instr.immLong)
                ),
                line = instr.line, skipReloadReg = instr.dst, preserveReturnInTempSlot = true,
                inputRegsReadByTrampoline = reads
            )
            storeMemLoadedFromTemp(blockId, pos, instr.dst, memKind, instr.line)
            return
        }

        val scale = DynamoMemoryFlags.byteScale(instr.immLong)
        val effectiveScale = if (scale > 0) scale else 1
        val doneLbl = asm.createLabel("mem_load_done")
        val oobLbl = asm.createLabel("mem_load_oob")
        val missingLbl = asm.createLabel("mem_load_missing")
        val slowLbl = if (instr.srcA >= 0 && isObjClass(instr.srcA)) asm.createLabel("mem_load_slow") else null
        val activeLbl = asm.createLabel("mem_load_active")

        if (slowLbl != null) {
            loadFrameRawWord(Arm32Register.R0, instr.srcA)
            asm.cmpImm(Arm32Register.R0, 0)
            asm.b(activeLbl, Arm32Condition.EQ)
            loadFrameHeaderWord(Arm32Register.R1, NativeFrameLayout.SLOT_ARENA_BASE_PTR)
            asm.cmpReg(Arm32Register.R0, Arm32Register.R1)
            asm.b(activeLbl, Arm32Condition.EQ)
            loadFrameHeaderWord(Arm32Register.R1, NativeFrameLayout.SLOT_ARENA_HANDLE)
            asm.cmpReg(Arm32Register.R0, Arm32Register.R1)
            asm.b(slowLbl, Arm32Condition.NE)
        }

        asm.bind(activeLbl)
        loadFrameHeaderWord(Arm32Register.R0, NativeFrameLayout.SLOT_ARENA_BASE_PTR)
        asm.cmpImm(Arm32Register.R0, 0)
        asm.b(missingLbl, Arm32Condition.EQ)
        loadPairOffset(Arm32Register.R1, Arm32Register.R12, frameReg, NativeFrameLayout.SLOT_ARENA_BYTE_LEN * 8)
        asm.cmpImm(Arm32Register.R12, 0)
        asm.b(oobLbl, Arm32Condition.NE) // > 4GB not possible on 32-bit pointer space

        loadInt32Operand(blockId, pos, Arm32Register.R2, instr.srcB, instr.line)
        asm.cmpImm(Arm32Register.R2, 0)
        asm.b(oobLbl, Arm32Condition.LT)
        scaleOffsetIntoR2(effectiveScale)
        if (instr.srcA >= 0 && isIntClass(instr.srcA)) {
            loadInt32(Arm32Register.R3, instr.srcA)
            asm.cmpImm(Arm32Register.R3, 0)
            asm.b(oobLbl, Arm32Condition.LT)
            asm.addReg(Arm32Register.R2, Arm32Register.R2, Arm32Register.R3, setFlags = true)
            asm.b(oobLbl, Arm32Condition.CS)
        }
        // R1 = arenaByteLen; check R1 >= width && R2 <= R1 - width (unsigned)
        asm.cmpImm(Arm32Register.R1, width)
        asm.b(oobLbl, Arm32Condition.CC)
        asm.subImm(Arm32Register.R1, Arm32Register.R1, width)
        asm.cmpReg(Arm32Register.R2, Arm32Register.R1)
        asm.b(oobLbl, Arm32Condition.HI)

        // Load from [R0 + R2]
        asm.addReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R2)
        when (memKind) {
            NativeFrameLayout.MEM_KIND_F64 -> {
                asm.vldrF64(Arm32FpRegister.D0, Arm32Register.R0, 0)
                storeFpResult(blockId, pos, instr.dst, Arm32FpRegister.D0, instr.line)
            }
            NativeFrameLayout.MEM_KIND_I32 -> {
                asm.ldrImm(Arm32Register.R0, Arm32Register.R0, 0)
                storeInt32Result(blockId, pos, instr.dst, Arm32Register.R0, instr.line)
            }
            NativeFrameLayout.MEM_KIND_I64 -> {
                asm.ldrImm(Arm32Register.R2, Arm32Register.R0, 4)
                asm.ldrImm(Arm32Register.R0, Arm32Register.R0, 0)
                storeInt64Result(blockId, pos, instr.dst, Arm32Register.R0, Arm32Register.R2, instr.line)
            }
            NativeFrameLayout.MEM_KIND_U8 -> {
                asm.movImm32(Arm32Register.R1, 0)
                asm.ldrbReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R1)
                storeInt32Result(blockId, pos, instr.dst, Arm32Register.R0, instr.line)
            }
        }
        asm.b(doneLbl)

        asm.bind(missingLbl)
        emitTrampolineCall(
            blockId, pos, NativeFrameLayout.FN_THROW_MEM_OOB,
            listOf(ArgValue.FramePtr, ArgValue.Imm64(0L), ArgValue.Imm64(0L), ArgValue.Imm(1L)),
            line = instr.line
        )
        asm.b(doneLbl)

        asm.bind(oobLbl)
        emitTrampolineCall(
            blockId, pos, NativeFrameLayout.FN_THROW_MEM_OOB,
            listOf(ArgValue.FramePtr, ArgValue.Imm64(-1L), ArgValue.Imm64(0L), ArgValue.Imm(0L)),
            line = instr.line
        )
        if (slowLbl != null) {
            asm.b(doneLbl)
            asm.bind(slowLbl)
            emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_MEM_LOAD,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(memKind.toLong()), ArgValue.Imm(instr.srcA.toLong()),
                    ArgValue.Imm(instr.srcB.toLong()), ArgValue.Imm64(instr.immLong)
                ),
                line = instr.line, skipReloadReg = instr.dst, preserveReturnInTempSlot = true,
                inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB)
            )
            storeMemLoadedFromTemp(blockId, pos, instr.dst, memKind, instr.line)
        }
        asm.bind(doneLbl)
    }

    private fun storeMemLoadedFromTemp(blockId: Int, pos: Int, dstReg: Int, memKind: Int, line: Int) {
        loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        when (memKind) {
            NativeFrameLayout.MEM_KIND_F64 -> {
                asm.vmovGprPairToF64(Arm32FpRegister.D0, Arm32Register.R0, Arm32Register.R1)
                storeFpResult(blockId, pos, dstReg, Arm32FpRegister.D0, line)
            }
            NativeFrameLayout.MEM_KIND_I64 -> storeInt64Result(blockId, pos, dstReg, Arm32Register.R0, Arm32Register.R1, line)
            else -> storeInt32Result(blockId, pos, dstReg, Arm32Register.R0, line)
        }
    }

    private fun emitMemStore(blockId: Int, pos: Int, instr: DynamoInstruction, memKind: Int, width: Int) {
        if (isObjClass(instr.srcB) || isObjClass(instr.srcC)) {
            val reads = if (instr.srcA >= 0) intArrayOf(instr.srcA, instr.srcB, instr.srcC) else intArrayOf(instr.srcB, instr.srcC)
            emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_MEM_STORE,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(memKind.toLong()), ArgValue.Imm(instr.srcA.toLong()),
                    ArgValue.Imm(instr.srcB.toLong()), ArgValue.Imm(instr.srcC.toLong()), ArgValue.Imm64(instr.immLong)
                ),
                line = instr.line, inputRegsReadByTrampoline = reads
            )
            return
        }

        val scale = DynamoMemoryFlags.byteScale(instr.immLong)
        val effectiveScale = if (scale > 0) scale else 1
        val doneLbl = asm.createLabel("mem_store_done")
        val oobLbl = asm.createLabel("mem_store_oob")
        val missingLbl = asm.createLabel("mem_store_missing")
        val slowLbl = if (instr.srcA >= 0 && isObjClass(instr.srcA)) asm.createLabel("mem_store_slow") else null
        val activeLbl = asm.createLabel("mem_store_active")

        if (slowLbl != null) {
            loadFrameRawWord(Arm32Register.R0, instr.srcA)
            asm.cmpImm(Arm32Register.R0, 0)
            asm.b(activeLbl, Arm32Condition.EQ)
            loadFrameHeaderWord(Arm32Register.R1, NativeFrameLayout.SLOT_ARENA_BASE_PTR)
            asm.cmpReg(Arm32Register.R0, Arm32Register.R1)
            asm.b(activeLbl, Arm32Condition.EQ)
            loadFrameHeaderWord(Arm32Register.R1, NativeFrameLayout.SLOT_ARENA_HANDLE)
            asm.cmpReg(Arm32Register.R0, Arm32Register.R1)
            asm.b(slowLbl, Arm32Condition.NE)
        }

        asm.bind(activeLbl)
        loadFrameHeaderWord(Arm32Register.R0, NativeFrameLayout.SLOT_ARENA_BASE_PTR)
        asm.cmpImm(Arm32Register.R0, 0)
        asm.b(missingLbl, Arm32Condition.EQ)
        loadPairOffset(Arm32Register.R1, Arm32Register.R12, frameReg, NativeFrameLayout.SLOT_ARENA_BYTE_LEN * 8)
        asm.cmpImm(Arm32Register.R12, 0)
        asm.b(oobLbl, Arm32Condition.NE)

        loadInt32Operand(blockId, pos, Arm32Register.R2, instr.srcB, instr.line)
        asm.cmpImm(Arm32Register.R2, 0)
        asm.b(oobLbl, Arm32Condition.LT)
        scaleOffsetIntoR2(effectiveScale)
        if (instr.srcA >= 0 && isIntClass(instr.srcA)) {
            loadInt32(Arm32Register.R3, instr.srcA)
            asm.cmpImm(Arm32Register.R3, 0)
            asm.b(oobLbl, Arm32Condition.LT)
            asm.addReg(Arm32Register.R2, Arm32Register.R2, Arm32Register.R3, setFlags = true)
            asm.b(oobLbl, Arm32Condition.CS)
        }
        asm.cmpImm(Arm32Register.R1, width)
        asm.b(oobLbl, Arm32Condition.CC)
        asm.subImm(Arm32Register.R1, Arm32Register.R1, width)
        asm.cmpReg(Arm32Register.R2, Arm32Register.R1)
        asm.b(oobLbl, Arm32Condition.HI)

        // Effective target address = R0 + R2; store address in SLOT_RESERVED if loading val clobbers R0..R3.
        asm.addReg(Arm32Register.R3, Arm32Register.R0, Arm32Register.R2)
        storeFrameHeaderWord(NativeFrameLayout.SLOT_RESERVED, Arm32Register.R3)
        when (memKind) {
            NativeFrameLayout.MEM_KIND_F64 -> {
                loadFpOperand(blockId, pos, Arm32FpRegister.D0, instr.srcC, instr.line)
                loadFrameHeaderWord(Arm32Register.R3, NativeFrameLayout.SLOT_RESERVED)
                asm.vstrF64(Arm32FpRegister.D0, Arm32Register.R3, 0)
            }
            NativeFrameLayout.MEM_KIND_I32 -> {
                loadInt32Operand(blockId, pos, Arm32Register.R0, instr.srcC, instr.line)
                loadFrameHeaderWord(Arm32Register.R3, NativeFrameLayout.SLOT_RESERVED)
                asm.strImm(Arm32Register.R0, Arm32Register.R3, 0)
            }
            NativeFrameLayout.MEM_KIND_I64 -> {
                loadInt64Operand(blockId, pos, Arm32Register.R0, Arm32Register.R1, instr.srcC, instr.line)
                loadFrameHeaderWord(Arm32Register.R3, NativeFrameLayout.SLOT_RESERVED)
                asm.strImm(Arm32Register.R0, Arm32Register.R3, 0)
                asm.strImm(Arm32Register.R1, Arm32Register.R3, 4)
            }
            NativeFrameLayout.MEM_KIND_U8 -> {
                loadInt32Operand(blockId, pos, Arm32Register.R0, instr.srcC, instr.line)
                loadFrameHeaderWord(Arm32Register.R3, NativeFrameLayout.SLOT_RESERVED)
                asm.movImm32(Arm32Register.R1, 0)
                asm.strbReg(Arm32Register.R0, Arm32Register.R3, Arm32Register.R1)
            }
        }
        asm.b(doneLbl)

        asm.bind(missingLbl)
        emitTrampolineCall(
            blockId, pos, NativeFrameLayout.FN_THROW_MEM_OOB,
            listOf(ArgValue.FramePtr, ArgValue.Imm64(0L), ArgValue.Imm64(0L), ArgValue.Imm(1L)),
            line = instr.line
        )
        asm.b(doneLbl)

        asm.bind(oobLbl)
        emitTrampolineCall(
            blockId, pos, NativeFrameLayout.FN_THROW_MEM_OOB,
            listOf(ArgValue.FramePtr, ArgValue.Imm64(-1L), ArgValue.Imm64(0L), ArgValue.Imm(0L)),
            line = instr.line
        )
        if (slowLbl != null) {
            asm.b(doneLbl)
            asm.bind(slowLbl)
            emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_MEM_STORE,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(memKind.toLong()), ArgValue.Imm(instr.srcA.toLong()),
                    ArgValue.Imm(instr.srcB.toLong()), ArgValue.Imm(instr.srcC.toLong()), ArgValue.Imm64(instr.immLong)
                ),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB, instr.srcC)
            )
        }
        asm.bind(doneLbl)
    }

    private fun scaleOffsetIntoR2(effectiveScale: Int) {
        when (effectiveScale) {
            1 -> Unit
            2 -> asm.lslImm(Arm32Register.R2, Arm32Register.R2, 1)
            4 -> asm.lslImm(Arm32Register.R2, Arm32Register.R2, 2)
            8 -> asm.lslImm(Arm32Register.R2, Arm32Register.R2, 3)
            else -> {
                asm.movImm32(Arm32Register.R12, effectiveScale)
                asm.mul(Arm32Register.R2, Arm32Register.R2, Arm32Register.R12)
            }
        }
    }

    private fun emitMemLen(blockId: Int, pos: Int, instr: DynamoInstruction) {
        val scale = DynamoMemoryFlags.byteScale(instr.immLong)
        val doneLbl = asm.createLabel("mem_len_done")
        val activeLbl = asm.createLabel("mem_len_active")
        val slowLbl = asm.createLabel("mem_len_slow")

        if (instr.srcA >= 0 && isObjClass(instr.srcA)) {
            loadFrameRawWord(Arm32Register.R0, instr.srcA)
            asm.cmpImm(Arm32Register.R0, 0)
            asm.b(activeLbl, Arm32Condition.EQ)
            loadFrameHeaderWord(Arm32Register.R1, NativeFrameLayout.SLOT_ARENA_BASE_PTR)
            asm.cmpReg(Arm32Register.R0, Arm32Register.R1)
            asm.b(activeLbl, Arm32Condition.EQ)
            loadFrameHeaderWord(Arm32Register.R1, NativeFrameLayout.SLOT_ARENA_HANDLE)
            asm.cmpReg(Arm32Register.R0, Arm32Register.R1)
            asm.b(slowLbl, Arm32Condition.NE)
        }

        asm.bind(activeLbl)
        loadFrameHeaderWord(Arm32Register.R0, NativeFrameLayout.SLOT_ARENA_BASE_PTR)
        asm.cmpImm(Arm32Register.R0, 0)
        asm.b(slowLbl, Arm32Condition.EQ)
        loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_ARENA_BYTE_LEN * 8)
        when {
            scale <= 1 -> Unit
            scale == 2 -> {
                asm.lsrImm(Arm32Register.R0, Arm32Register.R0, 1)
                asm.orrRegLslImm(Arm32Register.R0, Arm32Register.R0, Arm32Register.R1, 31)
                asm.lsrImm(Arm32Register.R1, Arm32Register.R1, 1)
            }
            scale == 4 -> {
                asm.lsrImm(Arm32Register.R0, Arm32Register.R0, 2)
                asm.orrRegLslImm(Arm32Register.R0, Arm32Register.R0, Arm32Register.R1, 30)
                asm.lsrImm(Arm32Register.R1, Arm32Register.R1, 2)
            }
            scale == 8 -> {
                asm.lsrImm(Arm32Register.R0, Arm32Register.R0, 3)
                asm.orrRegLslImm(Arm32Register.R0, Arm32Register.R0, Arm32Register.R1, 29)
                asm.lsrImm(Arm32Register.R1, Arm32Register.R1, 3)
            }
            else -> asm.b(slowLbl)
        }
        storeInt64Result(blockId, pos, instr.dst, Arm32Register.R0, Arm32Register.R1, instr.line)
        asm.b(doneLbl)

        asm.bind(slowLbl)
        emitTrampolineCall(
            blockId, pos, NativeFrameLayout.FN_MEM_LEN,
            listOf(ArgValue.FramePtr, ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm64(instr.immLong)),
            line = instr.line, skipReloadReg = instr.dst, preserveReturnInTempSlot = true,
            inputRegsReadByTrampoline = if (instr.srcA >= 0) intArrayOf(instr.srcA) else IntArray(0)
        )
        loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        storeInt64Result(blockId, pos, instr.dst, Arm32Register.R0, Arm32Register.R1, instr.line)
        asm.bind(doneLbl)
    }

    private fun emitHostSyscall(blockId: Int, pos: Int, instr: DynamoInstruction) {
        if (!instr.immBool) {
            stageArgRegs(instr.argRegs)
            emitTrampolineCall(
                blockId = blockId,
                pos = pos,
                tableIndex = NativeFrameLayout.FN_HOST_SYSCALL,
                args = listOf(
                    ArgValue.FramePtr,
                    ArgValue.Imm(instr.symbolIndex.toLong()),
                    ArgValue.Imm(instr.argRegs.size.toLong()),
                    ArgValue.Imm(0L),
                    ArgValue.Imm(instr.dst.toLong())
                ),
                line = instr.line,
                inputRegsReadByTrampoline = instr.argRegs,
                dstWrittenByTrampoline = instr.dst
            )
        } else {
            val reqOffReg = instr.srcA
            val reqLenReg = instr.srcB
            val respOffReg = instr.srcC
            val respCapReg = instr.argRegs[0]
            val packedReq = (frameSlotOf(reqOffReg) shl 16) or (frameSlotOf(reqLenReg) and 0xFFFF)
            val packedResp = (frameSlotOf(respOffReg) shl 16) or (frameSlotOf(respCapReg) and 0xFFFF)
            val capId = (instr.immLong ushr 32).toInt()
            val opId = instr.immLong.toInt()
            val reads = intArrayOf(reqOffReg, reqLenReg, respOffReg, respCapReg)
            emitTrampolineCall(
                blockId = blockId,
                pos = pos,
                tableIndex = NativeFrameLayout.FN_HOST_SYSCALL_ARENA,
                args = listOf(
                    ArgValue.FramePtr,
                    ArgValue.Imm(instr.symbolIndex.toLong()),
                    ArgValue.Imm(packedReq.toLong()),
                    ArgValue.Imm(packedResp.toLong()),
                    ArgValue.Imm(capId.toLong()),
                    ArgValue.Imm(opId.toLong())
                ),
                line = instr.line,
                skipReloadReg = instr.dst,
                preserveReturnInTempSlot = instr.dst >= 0,
                inputRegsReadByTrampoline = reads
            )
            if (instr.dst >= 0) {
                loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                storeInt64Result(blockId, pos, instr.dst, Arm32Register.R0, Arm32Register.R1, instr.line)
            }
        }
    }

    private fun emitConditionalBranch(blockId: Int, pos: Int, instr: DynamoInstruction, jumpIfTrue: Boolean) {
        val trueBlock = instr.targetBlock
        val falseBlock = instr.falseBlock
        val trueBounce = asm.createLabel("br_true")
        val falseBounce = asm.createLabel("br_false")
        when {
            isIntClass(instr.srcA) -> {
                if (fn.registerTypes[instr.srcA] == DynamoType.I64) {
                    loadInt64(Arm32Register.R0, Arm32Register.R1, instr.srcA)
                    asm.orrReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R1)
                    asm.cmpImm(Arm32Register.R0, 0)
                } else {
                    val phys = physInt32OrNull(instr.srcA)
                    val reg = phys ?: Arm32Register.R0.also { loadInt32(it, instr.srcA) }
                    asm.cmpImm(reg, 0)
                }
                asm.b(trueBounce, if (jumpIfTrue) Arm32Condition.NE else Arm32Condition.EQ)
                asm.b(falseBounce)
            }
            isFpClass(instr.srcA) -> {
                loadFp(Arm32FpRegister.D0, instr.srcA)
                asm.vmovF64ToGprPair(Arm32Register.R0, Arm32Register.R1, Arm32FpRegister.D0)
                asm.lslImm(Arm32Register.R1, Arm32Register.R1, 1)
                asm.orrReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R1)
                asm.cmpImm(Arm32Register.R0, 0)
                asm.b(if (jumpIfTrue) falseBounce else trueBounce, Arm32Condition.EQ)
                asm.vcmpF64(Arm32FpRegister.D0, Arm32FpRegister.D0)
                asm.vmrsApsrNzcv()
                asm.b(trueBounce, if (jumpIfTrue) Arm32Condition.VC else Arm32Condition.VS)
                asm.b(falseBounce)
            }
            else -> {
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_IS_TRUTHY,
                    listOf(ArgValue.FramePtr, ArgValue.Imm(instr.srcA.toLong())),
                    line = instr.line, preserveReturnInTempSlot = true, inputRegsReadByTrampoline = intArrayOf(instr.srcA)
                )
                loadPairOffset(Arm32Register.R0, Arm32Register.R1, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                asm.orrReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R1)
                asm.cmpImm(Arm32Register.R0, 0)
                asm.b(trueBounce, if (jumpIfTrue) Arm32Condition.NE else Arm32Condition.EQ)
                asm.b(falseBounce)
            }
        }
        asm.bind(trueBounce)
        emitJumpToBlock(blockId, pos, trueBlock, instr.line)
        asm.bind(falseBounce)
        emitJumpToBlock(blockId, pos, falseBlock, instr.line)
    }

    private fun convertI64PairToD0(lo: Arm32Register, hi: Arm32Register) {
        // double(hi) * 4294967296.0 + double(uint32(lo))
        if (lo != Arm32Register.R0) asm.movReg(Arm32Register.R0, lo)
        if (hi != Arm32Register.R1) asm.movReg(Arm32Register.R1, hi)
        val sScratch = Arm32FpRegister.D2.code * 2
        asm.vmovGprToS(sScratch, Arm32Register.R1)
        asm.vcvtS32ToF64(Arm32FpRegister.D0, sScratch)
        val pow32 = 4294967296.0.toRawBits()
        asm.movImm32(Arm32Register.R2, pow32.toInt())
        asm.movImm32(Arm32Register.R3, (pow32 ushr 32).toInt())
        asm.vmovGprPairToF64(Arm32FpRegister.D1, Arm32Register.R2, Arm32Register.R3)
        asm.vmulF64(Arm32FpRegister.D0, Arm32FpRegister.D0, Arm32FpRegister.D1)

        // Unsigned lo -> double: (lo ^ 0x80000000) as signed int32 + 2147483648.0
        asm.movImm32(Arm32Register.R2, Int.MIN_VALUE)
        asm.eorReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R2)
        asm.vmovGprToS(sScratch, Arm32Register.R0)
        asm.vcvtS32ToF64(Arm32FpRegister.D1, sScratch)
        val pow31 = 2147483648.0.toRawBits()
        asm.movImm32(Arm32Register.R2, pow31.toInt())
        asm.movImm32(Arm32Register.R3, (pow31 ushr 32).toInt())
        asm.vmovGprPairToF64(Arm32FpRegister.D2, Arm32Register.R2, Arm32Register.R3)
        asm.vaddF64(Arm32FpRegister.D1, Arm32FpRegister.D1, Arm32FpRegister.D2)
        asm.vaddF64(Arm32FpRegister.D0, Arm32FpRegister.D0, Arm32FpRegister.D1)
    }

    private fun convertD0ToI64Pair(dstLo: Arm32Register, dstHi: Arm32Register) {
        // Exact IEEE-754 double -> saturating signed int64 (NaN -> 0, overflow -> Long.MIN_VALUE/MAX_VALUE).
        asm.vmovF64ToGprPair(Arm32Register.R0, Arm32Register.R1, Arm32FpRegister.D0)
        val doneLbl = asm.createLabel("f64i64_done")
        val zeroLbl = asm.createLabel("f64i64_zero")
        val satLbl = asm.createLabel("f64i64_sat")
        val shrLbl = asm.createLabel("f64i64_shr")
        val applySignLbl = asm.createLabel("f64i64_sign")

        // exp = ((R1 ushr 20) & 0x7FF) - 1023
        asm.lsrImm(Arm32Register.R2, Arm32Register.R1, 20)
        asm.movImm32(Arm32Register.R3, 0x7FF)
        asm.andReg(Arm32Register.R2, Arm32Register.R2, Arm32Register.R3)
        asm.movImm32(Arm32Register.R3, 1023)
        asm.subReg(Arm32Register.R2, Arm32Register.R2, Arm32Register.R3)
        // NaN: (R1 & 0x7FF00000 == 0x7FF00000) && ((R1 & 0xFFFFF) | R0 != 0)
        asm.cmpImm(Arm32Register.R2, 1024)
        val notNanInf = asm.createLabel("f64i64_not_naninf")
        asm.b(notNanInf, Arm32Condition.NE)
        asm.movImm32(Arm32Register.R3, 0x000FFFFF)
        asm.andReg(Arm32Register.R3, Arm32Register.R1, Arm32Register.R3)
        asm.orrReg(Arm32Register.R3, Arm32Register.R3, Arm32Register.R0)
        asm.cmpImm(Arm32Register.R3, 0)
        asm.b(zeroLbl, Arm32Condition.NE) // NaN -> 0
        asm.b(satLbl) // Inf -> saturate

        asm.bind(notNanInf)
        asm.cmpImm(Arm32Register.R2, 0)
        asm.b(zeroLbl, Arm32Condition.LT) // |x| < 1.0 -> 0
        asm.cmpImm(Arm32Register.R2, 63)
        asm.b(satLbl, Arm32Condition.GE) // |x| >= 2^63 -> saturate

        // Save sign (R1 < 0) in R12
        asm.asrImm(Arm32Register.R12, Arm32Register.R1, 31)
        // Mantissa = 0x00100000_00000000 | (R1 & 0xFFFFF):R0
        asm.movImm32(Arm32Register.R3, 0x000FFFFF)
        asm.andReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R3)
        asm.orrImm(Arm32Register.R1, Arm32Register.R1, 0x00100000)

        // shift = exp - 52 (R2 - 52)
        asm.subImm(Arm32Register.R2, Arm32Register.R2, 52)
        asm.cmpImm(Arm32Register.R2, 0)
        asm.b(applySignLbl, Arm32Condition.EQ)
        asm.b(shrLbl, Arm32Condition.LT)

        // Left shift by R2 (1..10):
        asm.rsbImm(Arm32Register.R3, Arm32Register.R2, 32)
        asm.lslReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R2)
        asm.lsrReg(Arm32Register.R3, Arm32Register.R0, Arm32Register.R3)
        asm.orrReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R3)
        asm.lslReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R2)
        asm.b(applySignLbl)

        asm.bind(shrLbl)
        // Right shift by -R2 (1..52):
        asm.rsbImm(Arm32Register.R2, Arm32Register.R2, 0)
        val ge32Lbl = asm.createLabel("f64i64_shr32")
        asm.cmpImm(Arm32Register.R2, 32)
        asm.b(ge32Lbl, Arm32Condition.GE)
        asm.rsbImm(Arm32Register.R3, Arm32Register.R2, 32)
        asm.lsrReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R2)
        asm.lslReg(Arm32Register.R3, Arm32Register.R1, Arm32Register.R3)
        asm.orrReg(Arm32Register.R0, Arm32Register.R0, Arm32Register.R3)
        asm.lsrReg(Arm32Register.R1, Arm32Register.R1, Arm32Register.R2)
        asm.b(applySignLbl)

        asm.bind(ge32Lbl)
        asm.subImm(Arm32Register.R2, Arm32Register.R2, 32)
        asm.lsrReg(Arm32Register.R0, Arm32Register.R1, Arm32Register.R2)
        asm.movImm32(Arm32Register.R1, 0)

        asm.bind(applySignLbl)
        asm.cmpImm(Arm32Register.R12, 0)
        asm.b(doneLbl, Arm32Condition.EQ)
        asm.rsbImm(Arm32Register.R0, Arm32Register.R0, 0, setFlags = true)
        asm.rscImm(Arm32Register.R1, Arm32Register.R1, 0)
        asm.b(doneLbl)

        asm.bind(zeroLbl)
        asm.movImm32(Arm32Register.R0, 0)
        asm.movImm32(Arm32Register.R1, 0)
        asm.b(doneLbl)

        asm.bind(satLbl)
        asm.cmpImm(Arm32Register.R1, 0)
        val satPos = asm.createLabel("f64i64_sat_pos")
        asm.b(satPos, Arm32Condition.GE)
        asm.movImm32(Arm32Register.R0, 0)
        asm.movImm32(Arm32Register.R1, Int.MIN_VALUE)
        asm.b(doneLbl)
        asm.bind(satPos)
        asm.movImm32(Arm32Register.R0, -1)
        asm.movImm32(Arm32Register.R1, Int.MAX_VALUE)

        asm.bind(doneLbl)
        if (dstLo != Arm32Register.R0) asm.movReg(dstLo, Arm32Register.R0)
        if (dstHi != Arm32Register.R1) asm.movReg(dstHi, Arm32Register.R1)
    }

    private fun cmpToArm32Cond(pred: DynamoCmpPredicate): Arm32Condition = when (pred) {
        DynamoCmpPredicate.EQ -> Arm32Condition.EQ
        DynamoCmpPredicate.NE -> Arm32Condition.NE
        DynamoCmpPredicate.LT -> Arm32Condition.LT
        DynamoCmpPredicate.LE -> Arm32Condition.LE
        DynamoCmpPredicate.GT -> Arm32Condition.GT
        DynamoCmpPredicate.GE -> Arm32Condition.GE
    }

    private companion object {
        val ARM32_ALLOC_GPRS = listOf(
            Arm32Register.R4,
            Arm32Register.R5,
            Arm32Register.R6,
            Arm32Register.R7,
            Arm32Register.R8
        )
        val ARM32_LEAF_GPRS = listOf(
            Arm32Register.R4,
            Arm32Register.R5,
            Arm32Register.R6,
            Arm32Register.R7,
            Arm32Register.R8,
            Arm32Register.R2,
            Arm32Register.R3
        )
        val ARM32_ALLOC_FPS = listOf(
            Arm32FpRegister.D8,
            Arm32FpRegister.D9,
            Arm32FpRegister.D10,
            Arm32FpRegister.D11,
            Arm32FpRegister.D12,
            Arm32FpRegister.D13,
            Arm32FpRegister.D14,
            Arm32FpRegister.D15,
            Arm32FpRegister.D3,
            Arm32FpRegister.D4,
            Arm32FpRegister.D5,
            Arm32FpRegister.D6,
            Arm32FpRegister.D7
        )
    }
}

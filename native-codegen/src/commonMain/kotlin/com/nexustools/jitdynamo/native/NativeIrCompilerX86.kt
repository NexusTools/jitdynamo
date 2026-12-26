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
 * IA-32 (`x86` / `AndroidX86Abi`, SSE2) machine-code backend for [NativeIrCompiler].
 *
 * ABI & Register Discipline:
 * - Entry signature: `int64_t fn(void* framePtr, void* argsPtr)` -> `framePtr` at `[EBP+8]`,
 *   `argsPtr` at `[EBP+12]`; 64-bit return value in `EAX:EDX` (`EAX` lo32, `EDX` hi32).
 * - Pinned registers: `ESI` (`frameReg`), `EDI` (`argsReg`), `EBP` (stack frame pointer).
 * - Scratch GPRs: `EAX, ECX, EDX` (all support 8-bit `AL/CL/DL` low-byte encodings).
 * - Allocatable GPR: `EBX` (callee-saved, used for 32-bit `I32`/`Bool` registers; `I64` stays frame-backed).
 * - SSE2 `XMM0..XMM7`: `XMM0..XMM2` scratch, `XMM3..XMM7` allocatable for `F64`/`F32` (never x87 math).
 * - C-ABI calls preserve 16-byte `ESP` alignment at every `call` site; `libm` `double` return values
 *   in `ST(0)` are marshaled bit-exact into `XMM0` via `fstpl [esp]` + `movsd xmm0, [esp]`.
 */
internal class X86_32Backend(
    fn: DynamoFunctionDecl,
    private val abi: NativeCallingConvention.X86Abi,
    allocation: DynamoRegisterAllocation,
    intervals: List<DynamoLiveInterval>,
    typePoolMap: Map<DynamoType, Int>,
    paramSlotTypes: Array<DynamoType>,
    frameSlotMap: IntArray,
    frameRegSlotCount: Int,
    moduleContext: NativeModuleCompileContext?,
    pcTable: MutableList<NativePcFrameEntry>,
    private val enableLoopFuelCheck: Boolean
) : NativeBackendBase(
    fn, allocation, intervals, typePoolMap, paramSlotTypes,
    frameSlotMap, frameRegSlotCount, moduleContext, pcTable
) {
    private val asm = X86_32Assembler()
    private val frameReg = X86_32Register.ESI
    private val argsReg = X86_32Register.EDI

    private val intPool = X86_ALLOC_GPRS
    private val fpPool = X86_ALLOC_XMMS

    private val blockLabels = Array(fn.blocks.size) { b -> asm.createLabel("bb_${b}_${fn.blocks[b].label}") }
    private val catchPadLabels = HashMap<Int, NativeLabel>()
    private val finallyPadLabels = HashMap<Int, NativeLabel>()
    private val epilogueLabel = asm.createLabel("epilogue")

    override fun isAllocatableClass(vReg: Int): Boolean {
        val cls = DynamoRegisterClass.fromType(fn.registerTypes[vReg])
        if (cls == DynamoRegisterClass.FP_REG) return true
        return cls == DynamoRegisterClass.INT_GPR && fn.registerTypes[vReg] != DynamoType.I64
    }

    private fun physInt32OrNull(vReg: Int): X86_32Register? {
        if (!isIntClass(vReg) || fn.registerTypes[vReg] == DynamoType.I64) return null
        val phys = allocation.virtualToPhysical[vReg] ?: return null
        return intPool[phys]
    }

    private fun physFpOrNull(vReg: Int): X86_32XmmRegister? {
        if (!isFpClass(vReg)) return null
        val phys = allocation.virtualToPhysical[vReg] ?: return null
        return fpPool[phys]
    }

    private val needsStackScratchForCalls: Boolean =
        hasAnyTrampolineOrCall || mayInternHandles || maxDirectCalleeFrameBytes > 0 ||
            fn.blocks.any { blk ->
                blk.instructions.any {
                    it.opcode == DynamoOpcode.DIV_I64 || it.opcode == DynamoOpcode.REM_I64 ||
                        it.opcode == DynamoOpcode.DIV_I32 || it.opcode == DynamoOpcode.REM_I32 ||
                        it.opcode == DynamoOpcode.MUL_I64 || it.opcode == DynamoOpcode.CONV_F64_I64 ||
                        it.opcode == DynamoOpcode.CONV_I64_F64 || it.opcode == DynamoOpcode.FLOOR_F64 ||
                        it.opcode == DynamoOpcode.CEIL_F64 || it.opcode == DynamoOpcode.TRUNC_F64 ||
                        it.opcode == DynamoOpcode.MEM_LOAD_F64 || it.opcode == DynamoOpcode.MEM_STORE_F64 ||
                        it.opcode == DynamoOpcode.MEM_LOAD_I64 || it.opcode == DynamoOpcode.MEM_STORE_I64 ||
                        it.opcode == DynamoOpcode.MEM_LOAD_I32 || it.opcode == DynamoOpcode.MEM_STORE_I32 ||
                        it.opcode == DynamoOpcode.MEM_LOAD_U8 || it.opcode == DynamoOpcode.MEM_STORE_U8 ||
                        it.opcode == DynamoOpcode.MEM_LOAD_I8 || it.opcode == DynamoOpcode.MEM_LOAD_I16 ||
                        it.opcode == DynamoOpcode.MEM_LOAD_U16 || it.opcode == DynamoOpcode.MEM_LOAD_F32 ||
                        it.opcode == DynamoOpcode.MEM_STORE_I16 || it.opcode == DynamoOpcode.MEM_STORE_F32 ||
                        it.opcode == DynamoOpcode.MEM_GROW || it.opcode == DynamoOpcode.CALL_INDIRECT_TABLE ||
                        it.opcode == DynamoOpcode.UDIV_I32 || it.opcode == DynamoOpcode.UREM_I32 ||
                        it.opcode == DynamoOpcode.UDIV_I64 || it.opcode == DynamoOpcode.UREM_I64 ||
                        it.opcode == DynamoOpcode.MEM_LEN
                }
            }

    private val maxOutgoingCArgBytes: Int = if (needsStackScratchForCalls) 32 else 0
    private val calleeArgsOffset = maxOutgoingCArgBytes
    private val calleeFrameOffset = calleeArgsOffset + maxDirectCalleeArgsBytes
    private val spReserveBytes: Int = run {
        val raw = maxOutgoingCArgBytes + maxDirectCalleeArgsBytes + maxDirectCalleeFrameBytes
        if (raw == 0) 0 else alignUp16(20 + raw) - 20
    }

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
            asm.jmp(blockLabels[catchBlock])
        }
        for (finBlock in finallyBlocks.sorted()) {
            val padLabel = finallyPadLabels[finBlock] ?: continue
            asm.bind(padLabel)
            storeFrameHeaderZero64(NativeFrameLayout.SLOT_EXC_FLAG)
            reloadLiveRegs(liveAllocatedRegsAt(blockStart[finBlock]))
            asm.jmp(blockLabels[finBlock])
        }

        asm.bind(epilogueLabel)
        emitEpilogue()
        return asm.toByteArray()
    }

    private fun isCallerSavedReg(vReg: Int): Boolean {
        val intPhys = physInt32OrNull(vReg)
        if (intPhys != null) return intPhys in abi.callerSavedGprs
        val fpPhys = physFpOrNull(vReg)
        if (fpPhys != null) return fpPhys in abi.callerSavedXmms
        return false
    }

    private fun emitPrologue() {
        asm.push(X86_32Register.EBP)
        asm.movRegReg(X86_32Register.EBP, X86_32Register.ESP)
        asm.push(X86_32Register.EBX)
        asm.push(X86_32Register.ESI)
        asm.push(X86_32Register.EDI)
        if (spReserveBytes > 0) {
            asm.subRegImm32(X86_32Register.ESP, spReserveBytes)
        }
        asm.movLoadDisp(frameReg, X86_32Register.EBP, 8)
        asm.movLoadDisp(argsReg, X86_32Register.EBP, 12)
    }

    private fun emitEpilogue() {
        if (spReserveBytes > 0) {
            asm.addRegImm32(X86_32Register.ESP, spReserveBytes)
        }
        asm.pop(X86_32Register.EDI)
        asm.pop(X86_32Register.ESI)
        asm.pop(X86_32Register.EBX)
        asm.pop(X86_32Register.EBP)
        asm.ret()
    }

    private fun storeFrameHeaderZero64(slot: Int) {
        asm.movStoreImm32Disp(frameReg, slot * 8, 0)
        asm.movStoreImm32Disp(frameReg, slot * 8 + 4, 0)
    }

    private fun storeFrameHeaderImm64(slot: Int, value: Long) {
        asm.movStoreImm32Disp(frameReg, slot * 8, value.toInt())
        asm.movStoreImm32Disp(frameReg, slot * 8 + 4, (value ushr 32).toInt())
    }

    private fun loadXmmImm64(dst: X86_32XmmRegister, bits: Long) {
        storeFrameHeaderImm64(NativeFrameLayout.SLOT_TEMP_0, bits)
        asm.movqLoadDisp(dst, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
    }

    private fun normalizeInt32InGpr(type: DynamoType, reg: X86_32Register) {
        when (type) {
            DynamoType.Bool -> {
                asm.testRegReg(reg, reg)
                asm.setcc(X86_32Condition.NE, reg)
                asm.movzxByteToReg(reg, reg)
            }
            DynamoType.I8 -> asm.movsxByteToReg(reg, reg)
            DynamoType.U8 -> asm.movzxByteToReg(reg, reg)
            DynamoType.I16 -> asm.movsxWordToReg(reg, reg)
            else -> Unit
        }
    }

    private fun loadInt32(dst: X86_32Register, vReg: Int) {
        val phys = physInt32OrNull(vReg)
        if (phys != null) {
            if (phys != dst) asm.movRegReg(dst, phys)
        } else {
            asm.movLoadDisp(dst, frameReg, frameSlotOffset(vReg))
        }
    }

    private fun storeInt32(vReg: Int, src: X86_32Register) {
        val type = fn.registerTypes[vReg]
        normalizeInt32InGpr(type, src)
        val phys = physInt32OrNull(vReg)
        if (phys != null) {
            if (phys != src) asm.movRegReg(phys, src)
        } else {
            val off = frameSlotOffset(vReg)
            asm.movStoreDisp(frameReg, off, src)
            if (type == DynamoType.Bool || type == DynamoType.U8) {
                asm.movStoreImm32Disp(frameReg, off + 4, 0)
            } else {
                // Sign-extend src into high word using scratch without clobbering src if src != EAX
                val tmp = if (src == X86_32Register.ECX) X86_32Register.EDX else X86_32Register.ECX
                asm.movRegReg(tmp, src)
                asm.sarImm(tmp, 31)
                asm.movStoreDisp(frameReg, off + 4, tmp)
            }
        }
    }

    private fun loadInt64(dstLo: X86_32Register, dstHi: X86_32Register, vReg: Int) {
        val type = fn.registerTypes[vReg]
        if (type == DynamoType.I64) {
            val off = frameSlotOffset(vReg)
            asm.movLoadDisp(dstLo, frameReg, off)
            asm.movLoadDisp(dstHi, frameReg, off + 4)
        } else {
            loadInt32(dstLo, vReg)
            if (type == DynamoType.Bool || type == DynamoType.U8) {
                asm.xorRegReg(dstHi, dstHi)
            } else {
                asm.movRegReg(dstHi, dstLo)
                asm.sarImm(dstHi, 31)
            }
        }
    }

    private fun storeInt64(vReg: Int, srcLo: X86_32Register, srcHi: X86_32Register) {
        val type = fn.registerTypes[vReg]
        if (type == DynamoType.I64) {
            val off = frameSlotOffset(vReg)
            asm.movStoreDisp(frameReg, off, srcLo)
            asm.movStoreDisp(frameReg, off + 4, srcHi)
        } else {
            storeInt32(vReg, srcLo)
        }
    }

    private fun loadFp(dst: X86_32XmmRegister, vReg: Int) {
        val phys = physFpOrNull(vReg)
        if (phys != null) {
            if (phys != dst) asm.movsdRegReg(dst, phys)
        } else {
            asm.movsdLoadDisp(dst, frameReg, frameSlotOffset(vReg))
        }
    }

    private fun storeFp(vReg: Int, src: X86_32XmmRegister) {
        if (fn.registerTypes[vReg] == DynamoType.F32) {
            asm.cvtsd2ss(src, src)
            asm.cvtss2sd(src, src)
        }
        val phys = physFpOrNull(vReg)
        if (phys != null) {
            if (phys != src) asm.movsdRegReg(phys, src)
        } else {
            asm.movsdStoreDisp(frameReg, frameSlotOffset(vReg), src)
        }
    }

    private fun storeFrameRawHandle(vReg: Int, src: X86_32Register) {
        val off = frameSlotOffset(vReg)
        asm.movStoreDisp(frameReg, off, src)
        asm.movStoreImm32Disp(frameReg, off + 4, 0)
    }

    private fun flushRegList(regs: Collection<Int>) {
        for (vReg in regs) {
            val intPhys = physInt32OrNull(vReg)
            if (intPhys != null) {
                val off = frameSlotOffset(vReg)
                asm.movStoreDisp(frameReg, off, intPhys)
                val type = fn.registerTypes[vReg]
                if (type == DynamoType.Bool || type == DynamoType.U8) {
                    asm.movStoreImm32Disp(frameReg, off + 4, 0)
                } else {
                    asm.movRegReg(X86_32Register.ECX, intPhys)
                    asm.sarImm(X86_32Register.ECX, 31)
                    asm.movStoreDisp(frameReg, off + 4, X86_32Register.ECX)
                }
                continue
            }
            val fpPhys = physFpOrNull(vReg)
            if (fpPhys != null) {
                asm.movsdStoreDisp(frameReg, frameSlotOffset(vReg), fpPhys)
            }
        }
    }

    private fun reloadLiveRegs(liveRegs: List<Int>, skipReg: Int = -1, callerSavedOnly: Boolean = false) {
        for (vReg in liveRegs) {
            if (vReg == skipReg) continue
            if (callerSavedOnly && !isCallerSavedReg(vReg)) continue
            val intPhys = physInt32OrNull(vReg)
            if (intPhys != null) {
                asm.movLoadDisp(intPhys, frameReg, frameSlotOffset(vReg))
                continue
            }
            val fpPhys = physFpOrNull(vReg)
            if (fpPhys != null) {
                asm.movsdLoadDisp(fpPhys, frameReg, frameSlotOffset(vReg))
            }
        }
    }

    private fun stageArgRegs(argRegs: IntArray) {
        for (i in argRegs.indices) {
            val off = argStagingOffset(i)
            val v = argRegs[i].toLong()
            asm.movStoreImm32Disp(frameReg, off, v.toInt())
            asm.movStoreImm32Disp(frameReg, off + 4, (v ushr 32).toInt())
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

    private fun marshalCdeclArgs(args: List<ArgValue>) {
        var spOff = 0
        for (arg in args) {
            when (arg) {
                ArgValue.FramePtr -> {
                    asm.movStoreDisp(X86_32Register.ESP, spOff, frameReg)
                    spOff += 4
                }
                is ArgValue.Imm -> {
                    asm.movStoreImm32Disp(X86_32Register.ESP, spOff, arg.value.toInt())
                    spOff += 4
                }
                is ArgValue.Imm64 -> {
                    asm.movStoreImm32Disp(X86_32Register.ESP, spOff, arg.value.toInt())
                    asm.movStoreImm32Disp(X86_32Register.ESP, spOff + 4, (arg.value ushr 32).toInt())
                    spOff += 8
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

        marshalCdeclArgs(args)

        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
        asm.movLoadDisp(X86_32Register.EAX, X86_32Register.EAX, tableIndex * 8)
        asm.callReg(X86_32Register.EAX)

        if (preserveReturnInTempSlot) {
            asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8, X86_32Register.EAX)
            asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4, X86_32Register.EDX)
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
                asm.movLoadDisp(intPhys, frameReg, frameSlotOffset(dstWrittenByTrampoline))
            } else {
                val fpPhys = physFpOrNull(dstWrittenByTrampoline)
                if (fpPhys != null) {
                    asm.movsdLoadDisp(fpPhys, frameReg, frameSlotOffset(dstWrittenByTrampoline))
                }
            }
        }
    }

    private fun emitExceptionCheck(blockId: Int) {
        val noExc = asm.createLabel("no_exc")
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_EXC_FLAG * 8)
        asm.cmpRegImm32(X86_32Register.EAX, 0)
        asm.jcc(X86_32Condition.E, noExc)

        val candidateTargets = regionsByBlock[blockId]
        if (candidateTargets.isEmpty()) {
            asm.jmp(epilogueLabel)
        } else {
            asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_CATCH_BLOCK * 8)
            for (target in candidateTargets) {
                val pad = catchPadLabels[target] ?: finallyPadLabels[target] ?: continue
                asm.cmpRegImm32(X86_32Register.EAX, target)
                asm.jcc(X86_32Condition.E, pad)
            }
            asm.jmp(epilogueLabel)
        }
        asm.bind(noExc)
    }

    private fun emitJumpToBlock(fromBlock: Int, pos: Int, targetBlock: Int, line: Int) {
        if (needsFinallyCheckOnBranch(fromBlock, targetBlock)) {
            val liveRegs = liveAllocatedRegsAt(pos)
            flushRegList(liveRegs)
            emitRecordPcAndBlock(fromBlock, line)
            marshalCdeclArgs(
                listOf(ArgValue.FramePtr, ArgValue.Imm(fromBlock.toLong()), ArgValue.Imm(targetBlock.toLong()))
            )
            asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
            asm.movLoadDisp(X86_32Register.EAX, X86_32Register.EAX, NativeFrameLayout.FN_FINALLY_BRANCH * 8)
            asm.callReg(X86_32Register.EAX)

            asm.cmpRegImm32(X86_32Register.EAX, -1)
            val notDone = asm.createLabel("fin_not_done")
            asm.jcc(X86_32Condition.NE, notDone)
            asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8 + 4)
            asm.jmp(epilogueLabel)
            asm.bind(notDone)
            asm.movRegReg(X86_32Register.ECX, X86_32Register.EAX)
            for (cand in finallyDispatchTargetsByBlock[fromBlock]) {
                val nextLbl = asm.createLabel("fin_next_$cand")
                asm.cmpRegImm32(X86_32Register.ECX, cand)
                asm.jcc(X86_32Condition.NE, nextLbl)
                reloadLiveRegs(liveAllocatedRegsAt(blockStart[cand]))
                asm.jmp(blockLabels[cand])
                asm.bind(nextLbl)
            }
            asm.jmp(blockLabels[targetBlock])
            return
        }

        if (targetBlock <= fromBlock && enableLoopFuelCheck) {
            val skipFuel = asm.createLabel("skip_loop_fuel")
            val exhaustedFuel = asm.createLabel("exhausted_loop_fuel")
            asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_LOOP_FUEL * 8)
            asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_LOOP_FUEL * 8 + 4)
            asm.subRegImm32(X86_32Register.EAX, 1)
            asm.sbbRegImm32(X86_32Register.EDX, 0)
            asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_LOOP_FUEL * 8, X86_32Register.EAX)
            asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_LOOP_FUEL * 8 + 4, X86_32Register.EDX)
            asm.testRegReg(X86_32Register.EDX, X86_32Register.EDX)
            asm.jcc(X86_32Condition.L, exhaustedFuel)
            asm.jcc(X86_32Condition.G, skipFuel)
            asm.testRegReg(X86_32Register.EAX, X86_32Register.EAX)
            asm.jcc(X86_32Condition.NE, skipFuel)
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
            asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_HANDLE_COUNT_PTR * 8)
            asm.testRegReg(X86_32Register.EAX, X86_32Register.EAX)
            asm.jcc(X86_32Condition.E, skipReset)
            asm.movLoadDisp(X86_32Register.EAX, X86_32Register.EAX, 0)
            asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_HANDLE_LIMIT * 8)
            asm.cmpRegReg(X86_32Register.EAX, X86_32Register.ECX)
            asm.jcc(X86_32Condition.LE, skipReset)
            emitTrampolineCall(
                blockId = fromBlock,
                pos = pos,
                tableIndex = NativeFrameLayout.FN_RESET_BACKEDGE_HANDLES,
                args = listOf(ArgValue.FramePtr, ArgValue.Imm(targetBlock.toLong())),
                noThrow = true
            )
            asm.bind(skipReset)
        }
        asm.jmp(blockLabels[targetBlock])
    }

    private fun emitInstruction(blockId: Int, pos: Int, instr: DynamoInstruction) {
        when (instr.opcode) {
            DynamoOpcode.NOP -> Unit

            DynamoOpcode.MOVE -> emitMove(blockId, pos, instr)

            DynamoOpcode.CONST_I32 -> {
                val raw = resolveIntConst(instr).toInt()
                when {
                    isIntClass(instr.dst) && fn.registerTypes[instr.dst] != DynamoType.I64 -> {
                        asm.movImm32(X86_32Register.EAX, raw)
                        storeInt32(instr.dst, X86_32Register.EAX)
                    }
                    isIntClass(instr.dst) -> {
                        asm.movImm32(X86_32Register.EAX, raw)
                        asm.cdq()
                        storeInt64(instr.dst, X86_32Register.EAX, X86_32Register.EDX)
                    }
                    isFpClass(instr.dst) -> {
                        loadXmmImm64(X86_32XmmRegister.XMM0, raw.toDouble().toRawBits())
                        storeFp(instr.dst, X86_32XmmRegister.XMM0)
                    }
                    else -> emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_BOX,
                        listOf(
                            ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.BOX_KIND_I32.toLong()),
                            ArgValue.Imm64(raw.toLong()), ArgValue.Imm(instr.dst.toLong())
                        ),
                        noThrow = true
                    )
                }
            }

            DynamoOpcode.CONST_I64 -> {
                val raw = resolveIntConst(instr)
                when {
                    isIntClass(instr.dst) && fn.registerTypes[instr.dst] != DynamoType.I64 -> {
                        asm.movImm32(X86_32Register.EAX, raw.toInt())
                        storeInt32(instr.dst, X86_32Register.EAX)
                    }
                    isIntClass(instr.dst) -> {
                        asm.movImm32(X86_32Register.EAX, raw.toInt())
                        asm.movImm32(X86_32Register.EDX, (raw ushr 32).toInt())
                        storeInt64(instr.dst, X86_32Register.EAX, X86_32Register.EDX)
                    }
                    isFpClass(instr.dst) -> {
                        loadXmmImm64(X86_32XmmRegister.XMM0, raw.toDouble().toRawBits())
                        storeFp(instr.dst, X86_32XmmRegister.XMM0)
                    }
                    else -> emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_BOX,
                        listOf(
                            ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.BOX_KIND_I64.toLong()),
                            ArgValue.Imm64(raw), ArgValue.Imm(instr.dst.toLong())
                        ),
                        noThrow = true
                    )
                }
            }

            DynamoOpcode.CONST_F64 -> {
                val bits = resolveDoubleConst(instr).toRawBits()
                when {
                    isFpClass(instr.dst) -> {
                        loadXmmImm64(X86_32XmmRegister.XMM0, bits)
                        storeFp(instr.dst, X86_32XmmRegister.XMM0)
                    }
                    isIntClass(instr.dst) -> {
                        val asLong = Double.fromBits(bits).toLong()
                        asm.movImm32(X86_32Register.EAX, asLong.toInt())
                        asm.movImm32(X86_32Register.EDX, (asLong ushr 32).toInt())
                        storeInt64(instr.dst, X86_32Register.EAX, X86_32Register.EDX)
                    }
                    else -> emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_BOX,
                        listOf(
                            ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.BOX_KIND_F64.toLong()),
                            ArgValue.Imm64(bits), ArgValue.Imm(instr.dst.toLong())
                        ),
                        noThrow = true
                    )
                }
            }

            DynamoOpcode.CONST_BOOL -> {
                val raw = if (instr.immBool) 1 else 0
                when {
                    isIntClass(instr.dst) && fn.registerTypes[instr.dst] != DynamoType.I64 -> {
                        asm.movImm32(X86_32Register.EAX, raw)
                        storeInt32(instr.dst, X86_32Register.EAX)
                    }
                    isIntClass(instr.dst) -> {
                        asm.movImm32(X86_32Register.EAX, raw)
                        asm.xorRegReg(X86_32Register.EDX, X86_32Register.EDX)
                        storeInt64(instr.dst, X86_32Register.EAX, X86_32Register.EDX)
                    }
                    isFpClass(instr.dst) -> {
                        loadXmmImm64(X86_32XmmRegister.XMM0, (if (instr.immBool) 1.0 else 0.0).toRawBits())
                        storeFp(instr.dst, X86_32XmmRegister.XMM0)
                    }
                    else -> emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_BOX,
                        listOf(
                            ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.BOX_KIND_BOOL.toLong()),
                            ArgValue.Imm64(raw.toLong()), ArgValue.Imm(instr.dst.toLong())
                        ),
                        noThrow = true
                    )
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
                        asm.xorRegReg(X86_32Register.EAX, X86_32Register.EAX)
                        storeFrameRawHandle(instr.dst, X86_32Register.EAX)
                    }
                    isIntClass(instr.dst) -> {
                        asm.xorRegReg(X86_32Register.EAX, X86_32Register.EAX)
                        asm.xorRegReg(X86_32Register.EDX, X86_32Register.EDX)
                        storeInt64(instr.dst, X86_32Register.EAX, X86_32Register.EDX)
                    }
                    else -> {
                        asm.xorpd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM0)
                        storeFp(instr.dst, X86_32XmmRegister.XMM0)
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
                                asm.movLoadDisp(X86_32Register.EAX, argsReg, argOffset)
                                asm.movLoadDisp(X86_32Register.EDX, argsReg, argOffset + 4)
                                storeInt64(instr.dst, X86_32Register.EAX, X86_32Register.EDX)
                            } else {
                                val phys = physInt32OrNull(instr.dst)
                                if (phys != null) {
                                    asm.movLoadDisp(phys, argsReg, argOffset)
                                    normalizeInt32InGpr(dstType, phys)
                                } else {
                                    asm.movLoadDisp(X86_32Register.EAX, argsReg, argOffset)
                                    storeInt32(instr.dst, X86_32Register.EAX)
                                }
                            }
                        }
                        DynamoRegisterClass.FP_REG -> {
                            val phys = physFpOrNull(instr.dst)
                            if (phys != null && dstType != DynamoType.F32) {
                                asm.movsdLoadDisp(phys, argsReg, argOffset)
                            } else {
                                asm.movsdLoadDisp(X86_32XmmRegister.XMM0, argsReg, argOffset)
                                storeFp(instr.dst, X86_32XmmRegister.XMM0)
                            }
                        }
                        DynamoRegisterClass.OBJ_REF -> {
                            asm.movLoadDisp(X86_32Register.EAX, argsReg, argOffset)
                            storeFrameRawHandle(instr.dst, X86_32Register.EAX)
                        }
                    }
                } else {
                    asm.movLoadDisp(X86_32Register.EAX, argsReg, argOffset)
                    asm.movLoadDisp(X86_32Register.EDX, argsReg, argOffset + 4)
                    val dstOff = frameSlotOffset(instr.dst)
                    asm.movStoreDisp(frameReg, dstOff, X86_32Register.EAX)
                    asm.movStoreDisp(frameReg, dstOff + 4, X86_32Register.EDX)
                }
            }

            DynamoOpcode.LOAD_THIS -> {
                asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RECEIVER_HANDLE * 8)
                when {
                    isObjClass(instr.dst) -> storeFrameRawHandle(instr.dst, X86_32Register.EAX)
                    isIntClass(instr.dst) -> {
                        asm.cdq()
                        storeInt64(instr.dst, X86_32Register.EAX, X86_32Register.EDX)
                    }
                    else -> {
                        asm.movdGprToXmm(X86_32XmmRegister.XMM0, X86_32Register.EAX)
                        storeFp(instr.dst, X86_32XmmRegister.XMM0)
                    }
                }
            }

            // ---- 32-bit Integer Operations ----
            DynamoOpcode.ADD_I32 -> emitBinaryI32Direct(blockId, pos, instr) { d, s -> asm.addRegReg(d, s) }
            DynamoOpcode.SUB_I32 -> emitBinaryI32Direct(blockId, pos, instr) { d, s -> asm.subRegReg(d, s) }
            DynamoOpcode.MUL_I32 -> emitBinaryI32Direct(blockId, pos, instr) { d, s -> asm.imulRegReg(d, s) }
            DynamoOpcode.AND_I32 -> emitBinaryI32Direct(blockId, pos, instr) { d, s -> asm.andRegReg(d, s) }
            DynamoOpcode.OR_I32 -> emitBinaryI32Direct(blockId, pos, instr) { d, s -> asm.orRegReg(d, s) }
            DynamoOpcode.XOR_I32 -> emitBinaryI32Direct(blockId, pos, instr) { d, s -> asm.xorRegReg(d, s) }
            DynamoOpcode.SHL_I32 -> emitShiftI32(blockId, pos, instr, kind = 0)
            DynamoOpcode.SHR_I32 -> emitShiftI32(blockId, pos, instr, kind = 1)
            DynamoOpcode.USHR_I32 -> emitShiftI32(blockId, pos, instr, kind = 2)
            DynamoOpcode.DIV_I32, DynamoOpcode.REM_I32 -> emitDivRemI32(blockId, pos, instr)

            DynamoOpcode.NEG_I32 -> {
                loadInt32Operand(blockId, pos, X86_32Register.EAX, instr.srcA, instr.line)
                asm.negReg(X86_32Register.EAX)
                storeInt32Result(blockId, pos, instr.dst, X86_32Register.EAX, instr.line)
            }

            DynamoOpcode.CMP_I32 -> {
                loadInt32Operand(blockId, pos, X86_32Register.EAX, instr.srcA, instr.line)
                if (!isIntClass(instr.srcB)) {
                    asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_32Register.EAX)
                    loadInt32Operand(blockId, pos, X86_32Register.ECX, instr.srcB, instr.line)
                    asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
                } else {
                    loadInt32(X86_32Register.ECX, instr.srcB)
                }
                asm.cmpRegReg(X86_32Register.EAX, X86_32Register.ECX)
                asm.setcc(cmpToX86Cond(instr.predicate), X86_32Register.EAX)
                asm.movzxByteToReg(X86_32Register.EAX, X86_32Register.EAX)
                storeInt32Result(blockId, pos, instr.dst, X86_32Register.EAX, instr.line)
            }

            // ---- 64-bit Integer Operations ----
            DynamoOpcode.ADD_I64 -> emitAddI64(blockId, pos, instr)
            DynamoOpcode.SUB_I64 -> emitSubI64(blockId, pos, instr)
            DynamoOpcode.AND_I64 -> emitBitwiseI64(blockId, pos, instr, op = 0)
            DynamoOpcode.OR_I64 -> emitBitwiseI64(blockId, pos, instr, op = 1)
            DynamoOpcode.XOR_I64 -> emitBitwiseI64(blockId, pos, instr, op = 2)
            DynamoOpcode.MUL_I64 -> emitMulI64(blockId, pos, instr)
            DynamoOpcode.DIV_I64, DynamoOpcode.REM_I64 -> emitDivRemI64(blockId, pos, instr)
            DynamoOpcode.SHL_I64 -> emitShiftI64(blockId, pos, instr, kind = 0)
            DynamoOpcode.SHR_I64 -> emitShiftI64(blockId, pos, instr, kind = 1)
            DynamoOpcode.USHR_I64 -> emitShiftI64(blockId, pos, instr, kind = 2)

            DynamoOpcode.NEG_I64 -> {
                loadInt64Operand(blockId, pos, X86_32Register.EAX, X86_32Register.EDX, instr.srcA, instr.line)
                asm.negReg(X86_32Register.EAX)
                asm.adcRegImm32(X86_32Register.EDX, 0)
                asm.negReg(X86_32Register.EDX)
                storeInt64Result(blockId, pos, instr.dst, X86_32Register.EAX, X86_32Register.EDX, instr.line)
            }

            DynamoOpcode.CMP_I64 -> emitCmpI64(blockId, pos, instr)

            // ---- F64 Operations (SSE2) ----
            DynamoOpcode.ADD_F64 -> emitBinaryF64Direct(blockId, pos, instr) { d, s -> asm.addsd(d, s) }
            DynamoOpcode.SUB_F64 -> emitBinaryF64Direct(blockId, pos, instr) { d, s -> asm.subsd(d, s) }
            DynamoOpcode.MUL_F64 -> emitBinaryF64Direct(blockId, pos, instr) { d, s -> asm.mulsd(d, s) }
            DynamoOpcode.DIV_F64 -> emitBinaryF64Direct(blockId, pos, instr) { d, s -> asm.divsd(d, s) }
            DynamoOpcode.REM_F64 -> emitLibmCall(blockId, pos, instr, NativeFrameLayout.FN_LIBM_FMOD, 2)
            DynamoOpcode.MIN_F64 -> emitBinaryF64Direct(blockId, pos, instr) { d, s -> asm.minsd(d, s) }
            DynamoOpcode.MAX_F64 -> emitBinaryF64Direct(blockId, pos, instr) { d, s -> asm.maxsd(d, s) }

            DynamoOpcode.SQRT_F64 -> {
                val physD = physFpOrNull(instr.dst)
                val physA = physFpOrNull(instr.srcA)
                if (physD != null && isFpClass(instr.srcA)) {
                    val src = physA ?: X86_32XmmRegister.XMM0.also { loadFp(it, instr.srcA) }
                    asm.sqrtsd(physD, src)
                    if (fn.registerTypes[instr.dst] == DynamoType.F32) {
                        asm.cvtsd2ss(physD, physD)
                        asm.cvtss2sd(physD, physD)
                    }
                } else {
                    loadFpOperand(blockId, pos, X86_32XmmRegister.XMM0, instr.srcA, instr.line)
                    asm.sqrtsd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM0)
                    storeFpResult(blockId, pos, instr.dst, X86_32XmmRegister.XMM0, instr.line)
                }
            }

            DynamoOpcode.ABS_F64 -> {
                loadFpOperand(blockId, pos, X86_32XmmRegister.XMM0, instr.srcA, instr.line)
                loadXmmImm64(X86_32XmmRegister.XMM1, Long.MAX_VALUE)
                asm.andpd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM1)
                storeFpResult(blockId, pos, instr.dst, X86_32XmmRegister.XMM0, instr.line)
            }

            DynamoOpcode.NEG_F64 -> {
                loadFpOperand(blockId, pos, X86_32XmmRegister.XMM0, instr.srcA, instr.line)
                loadXmmImm64(X86_32XmmRegister.XMM1, Long.MIN_VALUE)
                asm.xorpd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM1)
                storeFpResult(blockId, pos, instr.dst, X86_32XmmRegister.XMM0, instr.line)
            }

            DynamoOpcode.FLOOR_F64 -> emitRoundF64(blockId, pos, instr, mode = 0)
            DynamoOpcode.CEIL_F64 -> emitRoundF64(blockId, pos, instr, mode = 1)
            DynamoOpcode.TRUNC_F64 -> emitRoundF64(blockId, pos, instr, mode = 2)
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
                loadInt32Operand(blockId, pos, X86_32Register.EAX, instr.srcA, instr.line)
                asm.cvtsi2sd(X86_32XmmRegister.XMM0, X86_32Register.EAX)
                storeFpResult(blockId, pos, instr.dst, X86_32XmmRegister.XMM0, instr.line)
            }

            DynamoOpcode.CONV_F64_I32 -> {
                loadFpOperand(blockId, pos, X86_32XmmRegister.XMM0, instr.srcA, instr.line)
                asm.cvttsd2si(X86_32Register.EAX, X86_32XmmRegister.XMM0)
                storeInt32Result(blockId, pos, instr.dst, X86_32Register.EAX, instr.line)
            }

            DynamoOpcode.CONV_I64_F64 -> {
                loadInt64Operand(blockId, pos, X86_32Register.EAX, X86_32Register.EDX, instr.srcA, instr.line)
                convertI64PairToXmm0(X86_32Register.EAX, X86_32Register.EDX)
                storeFpResult(blockId, pos, instr.dst, X86_32XmmRegister.XMM0, instr.line)
            }

            DynamoOpcode.CONV_F64_I64 -> {
                loadFpOperand(blockId, pos, X86_32XmmRegister.XMM0, instr.srcA, instr.line)
                convertXmm0ToI64Pair(X86_32Register.EAX, X86_32Register.EDX)
                storeInt64Result(blockId, pos, instr.dst, X86_32Register.EAX, X86_32Register.EDX, instr.line)
            }

            DynamoOpcode.CONV_I32_I64, DynamoOpcode.CONV_I64_I32 -> {
                loadInt32Operand(blockId, pos, X86_32Register.EAX, instr.srcA, instr.line)
                if (fn.registerTypes[instr.dst] == DynamoType.I64) {
                    asm.cdq()
                    storeInt64Result(blockId, pos, instr.dst, X86_32Register.EAX, X86_32Register.EDX, instr.line)
                } else {
                    storeInt32Result(blockId, pos, instr.dst, X86_32Register.EAX, instr.line)
                }
            }

            DynamoOpcode.F64_TO_BITS_I64 -> {
                loadFpOperand(blockId, pos, X86_32XmmRegister.XMM0, instr.srcA, instr.line)
                asm.movqStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8, X86_32XmmRegister.XMM0)
                asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
                storeInt64Result(blockId, pos, instr.dst, X86_32Register.EAX, X86_32Register.EDX, instr.line)
            }

            DynamoOpcode.I64_BITS_TO_F64 -> {
                loadInt64Operand(blockId, pos, X86_32Register.EAX, X86_32Register.EDX, instr.srcA, instr.line)
                asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8, X86_32Register.EAX)
                asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4, X86_32Register.EDX)
                asm.movqLoadDisp(X86_32XmmRegister.XMM0, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                storeFpResult(blockId, pos, instr.dst, X86_32XmmRegister.XMM0, instr.line)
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
                    asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                    storeInt32(instr.dst, X86_32Register.EAX)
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
                loadInt32Operand(blockId, pos, X86_32Register.EAX, instr.srcA, instr.line)
                loadInt32Operand(blockId, pos, X86_32Register.ECX, instr.srcB, instr.line)
                asm.cmpRegReg(X86_32Register.EAX, X86_32Register.ECX)
                val cond = when (instr.predicate) {
                    DynamoCmpPredicate.EQ -> X86_32Condition.E
                    DynamoCmpPredicate.NE -> X86_32Condition.NE
                    DynamoCmpPredicate.LT -> X86_32Condition.B
                    DynamoCmpPredicate.LE -> X86_32Condition.BE
                    DynamoCmpPredicate.GT -> X86_32Condition.A
                    DynamoCmpPredicate.GE -> X86_32Condition.AE
                }
                asm.setcc(cond, X86_32Register.EAX)
                asm.movzxByteToReg(X86_32Register.EAX, X86_32Register.EAX)
                storeInt32Result(blockId, pos, instr.dst, X86_32Register.EAX, instr.line)
            }
            DynamoOpcode.CMP_U64 -> emitCmpI64(blockId, pos, instr)
            DynamoOpcode.F64_TO_F32 -> {
                loadFpOperand(blockId, pos, X86_32XmmRegister.XMM0, instr.srcA, instr.line)
                asm.cvtsd2ss(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM0)
                asm.cvtss2sd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM0)
                storeFpResult(blockId, pos, instr.dst, X86_32XmmRegister.XMM0, instr.line)
            }
            DynamoOpcode.F32_TO_F64 -> {
                loadFpOperand(blockId, pos, X86_32XmmRegister.XMM0, instr.srcA, instr.line)
                storeFpResult(blockId, pos, instr.dst, X86_32XmmRegister.XMM0, instr.line)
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
                        ArgValue.FramePtr, ArgValue.Imm(dstBaseReg.toLong()), ArgValue.Imm(srcBaseReg.toLong()),
                        ArgValue.Imm(dstOffReg.toLong()), ArgValue.Imm(srcOffReg.toLong()), ArgValue.Imm(lenReg.toLong())
                    ),
                    line = instr.line, inputRegsReadByTrampoline = reads
                )
            }

            DynamoOpcode.MEM_FILL -> {
                val valReg = if (instr.argRegs.isNotEmpty()) instr.argRegs[0] else -1
                val encodedFill = if (valReg >= 0) valReg.toLong() else -(1L + ((instr.immLong ushr 8) and 0xFFL))
                val reads = buildList {
                    if (instr.srcA >= 0) add(instr.srcA)
                    add(instr.srcB)
                    add(instr.srcC)
                    if (valReg >= 0) add(valReg)
                }.toIntArray()
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_MEM_FILL,
                    listOf(
                        ArgValue.FramePtr, ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(instr.srcB.toLong()),
                        ArgValue.Imm(instr.srcC.toLong()), ArgValue.Imm(encodedFill)
                    ),
                    line = instr.line, inputRegsReadByTrampoline = reads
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
                        loadInt64(X86_32Register.EAX, X86_32Register.EDX, instr.srcA)
                    } else {
                        loadFp(X86_32XmmRegister.XMM0, instr.srcA)
                        asm.movqStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8, X86_32XmmRegister.XMM0)
                        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                        asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
                    }
                    boxValuePairResult(blockId, pos, kind, X86_32Register.EAX, X86_32Register.EDX, instr.dst, instr.line, noThrow = true)
                } else {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_BOX,
                        listOf(
                            ArgValue.FramePtr, ArgValue.Imm(kind.toLong()),
                            ArgValue.Imm64(instr.srcA.toLong()), ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA), dstWrittenByTrampoline = instr.dst
                    )
                }
            }

            DynamoOpcode.UNBOX -> {
                val targetType = instr.typeArg ?: fn.registerTypes[instr.dst]
                val kind = encodeBoxKind(targetType)
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_UNBOX,
                    listOf(ArgValue.FramePtr, ArgValue.Imm(kind.toLong()), ArgValue.Imm(instr.srcA.toLong())),
                    line = instr.line, skipReloadReg = instr.dst, preserveReturnInTempSlot = true,
                    inputRegsReadByTrampoline = intArrayOf(instr.srcA)
                )
                asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
                when {
                    isIntClass(instr.dst) -> storeInt64(instr.dst, X86_32Register.EAX, X86_32Register.EDX)
                    isFpClass(instr.dst) -> {
                        asm.movqLoadDisp(X86_32XmmRegister.XMM0, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                        storeFp(instr.dst, X86_32XmmRegister.XMM0)
                    }
                    else -> {
                        val off = frameSlotOffset(instr.dst)
                        asm.movStoreDisp(frameReg, off, X86_32Register.EAX)
                        asm.movStoreDisp(frameReg, off + 4, X86_32Register.EDX)
                    }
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
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB), dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.STR_CONCAT_N -> {
                stageArgRegs(instr.argRegs)
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_STR_CONCAT_N,
                    listOf(ArgValue.FramePtr, ArgValue.Imm(instr.argRegs.size.toLong()), ArgValue.Imm(0L), ArgValue.Imm(instr.dst.toLong())),
                    line = instr.line, inputRegsReadByTrampoline = instr.argRegs, dstWrittenByTrampoline = instr.dst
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
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB), dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.DYN_NEG, DynamoOpcode.DYN_POS, DynamoOpcode.DYN_BIT_NOT,
            DynamoOpcode.DYN_NOT, DynamoOpcode.DYN_TO_BOOL, DynamoOpcode.DYN_TYPEOF -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_DYN_UNARY,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(instr.opcode.ordinal.toLong()),
                    ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(instr.dst.toLong())
                ),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA), dstWrittenByTrampoline = instr.dst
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
                    line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB), dstWrittenByTrampoline = instr.dst
                )
            }

            DynamoOpcode.DYN_CAST -> {
                val targetType = instr.typeArg ?: fn.registerTypes[instr.dst]
                val typeIdx = typePoolMap.getValue(targetType)
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_CAST,
                    listOf(ArgValue.FramePtr, ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(typeIdx.toLong()), ArgValue.Imm(instr.dst.toLong())),
                    line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA), dstWrittenByTrampoline = instr.dst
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
                    line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA) + instr.argRegs, dstWrittenByTrampoline = instr.dst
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
                listOf(ArgValue.FramePtr, ArgValue.Imm(0L), ArgValue.Imm(instr.symbolIndex.toLong()), ArgValue.Imm(-1L), ArgValue.Imm(instr.dst.toLong())),
                line = instr.line, dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.SET_STATIC -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_STATIC_OP,
                listOf(ArgValue.FramePtr, ArgValue.Imm(1L), ArgValue.Imm(instr.symbolIndex.toLong()), ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(-1L)),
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
                    line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA) + instr.argRegs, dstWrittenByTrampoline = instr.dst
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
                    line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA) + instr.argRegs, dstWrittenByTrampoline = instr.dst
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
                    line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB) + instr.argRegs, dstWrittenByTrampoline = instr.dst
                )
            }

            DynamoOpcode.MAKE_CLOSURE -> {
                stageArgRegs(instr.argRegs)
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_CLOSURE_OR_CELL,
                    listOf(
                        ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.CLOSURE_OP_MAKE.toLong()),
                        ArgValue.Imm(instr.symbolIndex.toLong()), ArgValue.Imm(instr.argRegs.size.toLong()), ArgValue.Imm(instr.dst.toLong())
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
                line = instr.line, inputRegsReadByTrampoline = if (instr.srcA >= 0) intArrayOf(instr.srcA) else IntArray(0), dstWrittenByTrampoline = instr.dst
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
                listOf(ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.ENV_OP_LOAD.toLong()), ArgValue.Imm(instr.symbolIndex.toLong()), ArgValue.Imm(-1L), ArgValue.Imm(instr.dst.toLong())),
                line = instr.line, dstWrittenByTrampoline = instr.dst
            )

            DynamoOpcode.STORE_ENV -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_ENV_OP,
                listOf(ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.ENV_OP_STORE.toLong()), ArgValue.Imm(instr.symbolIndex.toLong()), ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(-1L)),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA)
            )

            DynamoOpcode.DEFINE_ENV -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_ENV_OP,
                listOf(ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.ENV_OP_DEFINE.toLong()), ArgValue.Imm(instr.symbolIndex.toLong()), ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm(-1L)),
                line = instr.line, inputRegsReadByTrampoline = intArrayOf(instr.srcA)
            )

            DynamoOpcode.JUMP -> emitJumpToBlock(blockId, pos, instr.targetBlock, instr.line)
            DynamoOpcode.BRANCH_IF_TRUE -> emitConditionalBranch(blockId, pos, instr, jumpIfTrue = true)
            DynamoOpcode.BRANCH_IF_FALSE -> emitConditionalBranch(blockId, pos, instr, jumpIfTrue = false)
            DynamoOpcode.GUARD_TYPE -> emitGuardType(blockId, pos, instr)

            DynamoOpcode.SWITCH_TABLE -> {
                loadInt64Operand(blockId, pos, X86_32Register.EAX, X86_32Register.EDX, instr.srcA, instr.line)
                val caseLabels = Array(instr.switchKeys.size) { asm.createLabel("sw_case_$it") }
                val defaultCaseLabel = asm.createLabel("sw_default")
                for (i in instr.switchKeys.indices) {
                    val key = instr.switchKeys[i]
                    val nextLbl = asm.createLabel("sw_next_$i")
                    asm.cmpRegImm32(X86_32Register.EAX, key.toInt())
                    asm.jcc(X86_32Condition.NE, nextLbl)
                    asm.cmpRegImm32(X86_32Register.EDX, (key ushr 32).toInt())
                    asm.jcc(X86_32Condition.E, caseLabels[i])
                    asm.bind(nextLbl)
                }
                asm.jmp(defaultCaseLabel)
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
                    isIntClass(instr.srcA) -> loadInt64(X86_32Register.EAX, X86_32Register.EDX, instr.srcA)
                    isFpClass(instr.srcA) -> {
                        loadFp(X86_32XmmRegister.XMM0, instr.srcA)
                        asm.movqStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8, X86_32XmmRegister.XMM0)
                        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                        asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
                    }
                    else -> {
                        val off = frameSlotOffset(instr.srcA)
                        asm.movLoadDisp(X86_32Register.EAX, frameReg, off)
                        asm.movLoadDisp(X86_32Register.EDX, frameReg, off + 4)
                    }
                }
                if (needsFinallyCheckOnReturn(blockId)) {
                    emitFinallyReturn(blockId, pos, isVoid = false, retKind = retKind, line = instr.line)
                } else {
                    asm.jmp(epilogueLabel)
                }
            }

            DynamoOpcode.RETURN_VOID -> {
                storeFrameHeaderZero64(NativeFrameLayout.SLOT_RETURN_KIND)
                if (needsFinallyCheckOnReturn(blockId)) {
                    emitFinallyReturn(blockId, pos, isVoid = true, retKind = NativeFrameLayout.RETURN_VOID, line = instr.line)
                } else {
                    asm.jmp(epilogueLabel)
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
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_32Register.EAX)
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8 + 4, X86_32Register.EDX)
        val liveRegs = liveAllocatedRegsAt(pos)
        flushRegList(liveRegs)
        emitRecordPcAndBlock(blockId, line)

        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8 + 4)
        asm.movStoreDisp(X86_32Register.ESP, 0, frameReg)
        asm.movStoreImm32Disp(X86_32Register.ESP, 4, blockId)
        asm.movStoreDisp(X86_32Register.ESP, 8, X86_32Register.EAX)
        asm.movStoreDisp(X86_32Register.ESP, 12, X86_32Register.EDX)
        asm.movStoreImm32Disp(X86_32Register.ESP, 16, retKind.toInt())
        asm.movStoreImm32Disp(X86_32Register.ESP, 20, (retKind ushr 32).toInt())
        asm.movStoreImm32Disp(X86_32Register.ESP, 24, if (isVoid) 1 else 0)
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
        asm.movLoadDisp(X86_32Register.EAX, X86_32Register.EAX, NativeFrameLayout.FN_FINALLY_RETURN * 8)
        asm.callReg(X86_32Register.EAX)

        val dispatchFin = asm.createLabel("fin_ret_dispatch")
        asm.cmpRegImm32(X86_32Register.EAX, -1)
        asm.jcc(X86_32Condition.NE, dispatchFin)
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8 + 4)
        asm.jmp(epilogueLabel)

        asm.bind(dispatchFin)
        asm.movRegReg(X86_32Register.ECX, X86_32Register.EAX)
        for (cand in finallyBlocks.sorted()) {
            val nextLbl = asm.createLabel("fin_ret_next_$cand")
            asm.cmpRegImm32(X86_32Register.ECX, cand)
            asm.jcc(X86_32Condition.NE, nextLbl)
            reloadLiveRegs(liveAllocatedRegsAt(blockStart[cand]))
            asm.jmp(blockLabels[cand])
            asm.bind(nextLbl)
        }
        asm.jmp(epilogueLabel)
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
                ArgValue.FramePtr, ArgValue.Imm(instr.srcA.toLong()),
                ArgValue.Imm(typeIdx.toLong()), ArgValue.Imm(knownTypeId.toLong())
            ),
            line = instr.line, preserveReturnInTempSlot = true, inputRegsReadByTrampoline = intArrayOf(instr.srcA)
        )
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
        asm.orRegReg(X86_32Register.EAX, X86_32Register.EDX)
        val passLabel = asm.createLabel("guard_pass")
        val failLabel = asm.createLabel("guard_fail")
        asm.testRegReg(X86_32Register.EAX, X86_32Register.EAX)
        asm.jcc(X86_32Condition.NE, passLabel)
        asm.jmp(failLabel)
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
                    ArgValue.FramePtr, ArgValue.Imm(instr.symbolIndex.toLong()),
                    ArgValue.Imm(instr.argRegs.size.toLong()), ArgValue.Imm(0L), ArgValue.Imm(instr.dst.toLong())
                ),
                line = instr.line, inputRegsReadByTrampoline = instr.argRegs, dstWrittenByTrampoline = instr.dst
            )
            return
        }

        val fallbackLabel = asm.createLabel("direct_call_fallback")
        val afterCallLabel = asm.createLabel("direct_call_done")

        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_DIRECT_CALL_TABLE * 8)
        asm.testRegReg(X86_32Register.EAX, X86_32Register.EAX)
        asm.jcc(X86_32Condition.E, fallbackLabel)
        asm.movLoadDisp(X86_32Register.EAX, X86_32Register.EAX, callee.slot * NativeFrameLayout.DIRECT_CALL_ENTRY_STRIDE_BYTES)
        asm.testRegReg(X86_32Register.EAX, X86_32Register.EAX)
        asm.jcc(X86_32Condition.E, fallbackLabel)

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

        val depthOkLabel = asm.createLabel("direct_depth_ok")
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_CALL_DEPTH * 8)
        asm.addRegImm32(X86_32Register.EAX, 1)
        asm.cmpRegImm32(X86_32Register.EAX, NativeFrameLayout.MAX_NATIVE_CALL_DEPTH)
        asm.jcc(X86_32Condition.LE, depthOkLabel)
        if (callee.isLeafNoThrowNoAlloc) {
            emitRecordPcAndBlock(blockId, instr.line)
        }
        asm.movStoreDisp(X86_32Register.ESP, 0, frameReg)
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
        asm.movLoadDisp(X86_32Register.EAX, X86_32Register.EAX, NativeFrameLayout.FN_THROW_STACK_OVERFLOW * 8)
        asm.callReg(X86_32Register.EAX)
        emitExceptionCheck(blockId)
        asm.jmp(epilogueLabel)
        asm.bind(depthOkLabel)
        asm.movStoreDisp(X86_32Register.ESP, calleeFrameOffset + NativeFrameLayout.SLOT_CALL_DEPTH * 8, X86_32Register.EAX)
        asm.movStoreImm32Disp(X86_32Register.ESP, calleeFrameOffset + NativeFrameLayout.SLOT_CALL_DEPTH * 8 + 4, 0)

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
                            loadInt64(X86_32Register.EAX, X86_32Register.EDX, srcReg)
                        } else {
                            loadInt32(X86_32Register.EAX, srcReg)
                            normalizeInt32InGpr(expectedType, X86_32Register.EAX)
                            asm.cdq()
                        }
                        asm.movStoreDisp(X86_32Register.ESP, argStackDisp, X86_32Register.EAX)
                        asm.movStoreDisp(X86_32Register.ESP, argStackDisp + 4, X86_32Register.EDX)
                    }
                    DynamoRegisterClass.FP_REG -> {
                        loadFp(X86_32XmmRegister.XMM0, srcReg)
                        if (expectedType == DynamoType.F32 && srcType != DynamoType.F32) {
                            asm.cvtsd2ss(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM0)
                            asm.cvtss2sd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM0)
                        }
                        asm.movsdStoreDisp(X86_32Register.ESP, argStackDisp, X86_32XmmRegister.XMM0)
                    }
                    DynamoRegisterClass.OBJ_REF -> {
                        val off = frameSlotOffset(srcReg)
                        asm.movLoadDisp(X86_32Register.EAX, frameReg, off)
                        asm.movLoadDisp(X86_32Register.EDX, frameReg, off + 4)
                        asm.movStoreDisp(X86_32Register.ESP, argStackDisp, X86_32Register.EAX)
                        asm.movStoreDisp(X86_32Register.ESP, argStackDisp + 4, X86_32Register.EDX)
                    }
                }
                srcCls == DynamoRegisterClass.INT_GPR && dstCls == DynamoRegisterClass.FP_REG -> {
                    if (srcType == DynamoType.I64) {
                        loadInt64(X86_32Register.EAX, X86_32Register.EDX, srcReg)
                        convertI64PairToXmm0(X86_32Register.EAX, X86_32Register.EDX)
                    } else {
                        loadInt32(X86_32Register.EAX, srcReg)
                        asm.cvtsi2sd(X86_32XmmRegister.XMM0, X86_32Register.EAX)
                    }
                    if (expectedType == DynamoType.F32) {
                        asm.cvtsd2ss(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM0)
                        asm.cvtss2sd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM0)
                    }
                    asm.movsdStoreDisp(X86_32Register.ESP, argStackDisp, X86_32XmmRegister.XMM0)
                }
                srcCls == DynamoRegisterClass.FP_REG && dstCls == DynamoRegisterClass.INT_GPR -> {
                    loadFp(X86_32XmmRegister.XMM0, srcReg)
                    if (expectedType == DynamoType.I64) {
                        convertXmm0ToI64Pair(X86_32Register.EAX, X86_32Register.EDX)
                    } else {
                        asm.cvttsd2si(X86_32Register.EAX, X86_32XmmRegister.XMM0)
                        normalizeInt32InGpr(expectedType, X86_32Register.EAX)
                        asm.cdq()
                    }
                    asm.movStoreDisp(X86_32Register.ESP, argStackDisp, X86_32Register.EAX)
                    asm.movStoreDisp(X86_32Register.ESP, argStackDisp + 4, X86_32Register.EDX)
                }
                dstCls == DynamoRegisterClass.OBJ_REF -> {
                    if (srcCls == DynamoRegisterClass.INT_GPR) {
                        loadInt64(X86_32Register.EAX, X86_32Register.EDX, srcReg)
                    } else {
                        loadFp(X86_32XmmRegister.XMM0, srcReg)
                        asm.movqStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8, X86_32XmmRegister.XMM0)
                        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                        asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
                    }
                    asm.movStoreDisp(X86_32Register.ESP, 0, frameReg)
                    asm.movStoreImm32Disp(X86_32Register.ESP, 4, encodeBoxKind(srcType))
                    asm.movStoreDisp(X86_32Register.ESP, 8, X86_32Register.EAX)
                    asm.movStoreDisp(X86_32Register.ESP, 12, X86_32Register.EDX)
                    asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
                    asm.movLoadDisp(X86_32Register.ECX, X86_32Register.ECX, NativeFrameLayout.FN_BOX_RAW * 8)
                    asm.callReg(X86_32Register.ECX)
                    asm.movStoreDisp(X86_32Register.ESP, argStackDisp, X86_32Register.EAX)
                    asm.movStoreDisp(X86_32Register.ESP, argStackDisp + 4, X86_32Register.EDX)
                }
                else -> {
                    marshalCdeclArgs(listOf(ArgValue.FramePtr, ArgValue.Imm(encodeBoxKind(expectedType).toLong()), ArgValue.Imm(srcReg.toLong())))
                    asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
                    asm.movLoadDisp(X86_32Register.EAX, X86_32Register.EAX, NativeFrameLayout.FN_UNBOX * 8)
                    asm.callReg(X86_32Register.EAX)
                    asm.movStoreDisp(X86_32Register.ESP, argStackDisp, X86_32Register.EAX)
                    asm.movStoreDisp(X86_32Register.ESP, argStackDisp + 4, X86_32Register.EDX)
                    emitExceptionCheck(blockId)
                }
            }
        }
        for (i in instr.argRegs.size until callee.paramSlotTypes.size) {
            asm.movStoreImm32Disp(X86_32Register.ESP, calleeArgsOffset + i * 8, 0)
            asm.movStoreImm32Disp(X86_32Register.ESP, calleeArgsOffset + i * 8 + 4, 0)
        }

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
            asm.movLoadDisp(X86_32Register.EAX, frameReg, slot * 8)
            asm.movLoadDisp(X86_32Register.EDX, frameReg, slot * 8 + 4)
            asm.movStoreDisp(X86_32Register.ESP, calleeFrameOffset + slot * 8, X86_32Register.EAX)
            asm.movStoreDisp(X86_32Register.ESP, calleeFrameOffset + slot * 8 + 4, X86_32Register.EDX)
        }
        asm.movStoreImm32Disp(X86_32Register.ESP, calleeFrameOffset + NativeFrameLayout.SLOT_EXC_FLAG * 8, 0)
        asm.movStoreImm32Disp(X86_32Register.ESP, calleeFrameOffset + NativeFrameLayout.SLOT_EXC_FLAG * 8 + 4, 0)

        if (!callee.isLeafNoThrowNoAlloc) {
            asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_HANDLE_COUNT_PTR * 8)
            asm.movStoreDisp(X86_32Register.ESP, calleeFrameOffset + NativeFrameLayout.SLOT_HANDLE_COUNT_PTR * 8, X86_32Register.ECX)
            asm.movStoreImm32Disp(X86_32Register.ESP, calleeFrameOffset + NativeFrameLayout.SLOT_HANDLE_COUNT_PTR * 8 + 4, 0)
            asm.movStoreImm32Disp(X86_32Register.ESP, calleeFrameOffset + NativeFrameLayout.SLOT_CATCH_BLOCK * 8, -1)
            asm.movStoreImm32Disp(X86_32Register.ESP, calleeFrameOffset + NativeFrameLayout.SLOT_CATCH_BLOCK * 8 + 4, -1)
            for (zSlot in intArrayOf(
                NativeFrameLayout.SLOT_CUR_BLOCK,
                NativeFrameLayout.SLOT_RECEIVER_HANDLE,
                NativeFrameLayout.SLOT_RETURN_KIND,
                NativeFrameLayout.SLOT_CUR_PC
            )) {
                asm.movStoreImm32Disp(X86_32Register.ESP, calleeFrameOffset + zSlot * 8, 0)
                asm.movStoreImm32Disp(X86_32Register.ESP, calleeFrameOffset + zSlot * 8 + 4, 0)
            }
            val zeroWmLbl = asm.createLabel("zero_wm")
            val doneWmLbl = asm.createLabel("done_wm")
            asm.testRegReg(X86_32Register.ECX, X86_32Register.ECX)
            asm.jcc(X86_32Condition.E, zeroWmLbl)
            asm.movLoadDisp(X86_32Register.EAX, X86_32Register.ECX, 0)
            asm.jmp(doneWmLbl)
            asm.bind(zeroWmLbl)
            asm.movImm32(X86_32Register.EAX, 1)
            asm.bind(doneWmLbl)
            asm.movStoreDisp(X86_32Register.ESP, calleeFrameOffset + NativeFrameLayout.SLOT_HANDLE_WATERMARK * 8, X86_32Register.EAX)
            asm.movStoreImm32Disp(X86_32Register.ESP, calleeFrameOffset + NativeFrameLayout.SLOT_HANDLE_WATERMARK * 8 + 4, 0)
            asm.addRegImm32(X86_32Register.EAX, 16)
            asm.movStoreDisp(X86_32Register.ESP, calleeFrameOffset + NativeFrameLayout.SLOT_HANDLE_LIMIT * 8, X86_32Register.EAX)
            asm.movStoreImm32Disp(X86_32Register.ESP, calleeFrameOffset + NativeFrameLayout.SLOT_HANDLE_LIMIT * 8 + 4, 0)

            if (callee.function.registerTypes.any { DynamoRegisterClass.fromType(it) == DynamoRegisterClass.OBJ_REF }) {
                for (slot in 0 until callee.frameRegSlotCount) {
                    val slotOff = calleeFrameOffset + NativeFrameLayout.registerSlotOffsetBytes(slot)
                    asm.movStoreImm32Disp(X86_32Register.ESP, slotOff, 0)
                    asm.movStoreImm32Disp(X86_32Register.ESP, slotOff + 4, 0)
                }
            }
        }

        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_DIRECT_CALL_TABLE * 8)
        val entryOff = callee.slot * NativeFrameLayout.DIRECT_CALL_ENTRY_STRIDE_BYTES
        asm.movLoadDisp(X86_32Register.EAX, X86_32Register.ECX, entryOff)
        asm.testRegReg(X86_32Register.EAX, X86_32Register.EAX)
        asm.jcc(X86_32Condition.E, fallbackLabel)
        asm.movLoadDisp(X86_32Register.EDX, X86_32Register.ECX, entryOff + 8)
        asm.movStoreDisp(X86_32Register.ESP, calleeFrameOffset + NativeFrameLayout.SLOT_FN_META * 8, X86_32Register.EDX)
        asm.movStoreImm32Disp(X86_32Register.ESP, calleeFrameOffset + NativeFrameLayout.SLOT_FN_META * 8 + 4, 0)

        val skipStatsInc = asm.createLabel("skip_stats_inc")
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_STATS_PTR * 8)
        asm.testRegReg(X86_32Register.ECX, X86_32Register.ECX)
        asm.jcc(X86_32Condition.E, skipStatsInc)
        asm.movLoadDisp(X86_32Register.EDX, X86_32Register.ECX, 0)
        asm.addRegImm32(X86_32Register.EDX, 1)
        asm.movStoreDisp(X86_32Register.ECX, 0, X86_32Register.EDX)
        asm.movLoadDisp(X86_32Register.EDX, X86_32Register.ECX, 4)
        asm.adcRegImm32(X86_32Register.EDX, 0)
        asm.movStoreDisp(X86_32Register.ECX, 4, X86_32Register.EDX)
        asm.bind(skipStatsInc)

        asm.leaDisp(X86_32Register.ECX, X86_32Register.ESP, calleeFrameOffset)
        asm.leaDisp(X86_32Register.EDX, X86_32Register.ESP, calleeArgsOffset)
        asm.movStoreDisp(X86_32Register.ESP, 0, X86_32Register.ECX)
        asm.movStoreDisp(X86_32Register.ESP, 4, X86_32Register.EDX)
        asm.callReg(X86_32Register.EAX)

        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8, X86_32Register.EAX)
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4, X86_32Register.EDX)

        val calleeRetType = callee.function.returnType
        val calleeRetCls = DynamoRegisterClass.fromType(calleeRetType)
        if (!callee.isLeafNoThrowNoAlloc) {
            val noCalleeExc = asm.createLabel("no_callee_exc")
            asm.movLoadDisp(X86_32Register.EAX, X86_32Register.ESP, calleeFrameOffset + NativeFrameLayout.SLOT_EXC_FLAG * 8)
            asm.cmpRegImm32(X86_32Register.EAX, 0)
            asm.jcc(X86_32Condition.E, noCalleeExc)

            marshalCdeclArgs(listOf(ArgValue.FramePtr, ArgValue.Imm(blockId.toLong()), ArgValue.Imm(pcOffset.toLong())))
            asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
            asm.movLoadDisp(X86_32Register.EAX, X86_32Register.EAX, NativeFrameLayout.FN_UNWIND_FRAME * 8)
            asm.callReg(X86_32Register.EAX)
            emitExceptionCheck(blockId)
            asm.jmp(epilogueLabel)

            asm.bind(noCalleeExc)

            if (calleeRetCls != DynamoRegisterClass.OBJ_REF) {
                val skipHandleClean = asm.createLabel("skip_callee_clean")
                asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_HANDLE_COUNT_PTR * 8)
                asm.testRegReg(X86_32Register.EAX, X86_32Register.EAX)
                asm.jcc(X86_32Condition.E, skipHandleClean)
                asm.movLoadDisp(X86_32Register.EAX, X86_32Register.EAX, 0)
                asm.movLoadDisp(X86_32Register.ECX, X86_32Register.ESP, calleeFrameOffset + NativeFrameLayout.SLOT_HANDLE_WATERMARK * 8)
                asm.cmpRegReg(X86_32Register.EAX, X86_32Register.ECX)
                asm.jcc(X86_32Condition.LE, skipHandleClean)
                asm.movStoreDisp(X86_32Register.ESP, 0, frameReg)
                asm.movStoreDisp(X86_32Register.ESP, 4, X86_32Register.ECX)
                asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
                asm.movLoadDisp(X86_32Register.EAX, X86_32Register.EAX, NativeFrameLayout.FN_CLEANUP_DIRECT_RETURN * 8)
                asm.callReg(X86_32Register.EAX)
                asm.bind(skipHandleClean)
            }
        }

        if (instr.dst >= 0) {
            val dstType = fn.registerTypes[instr.dst]
            val dstCls = DynamoRegisterClass.fromType(dstType)
            when {
                calleeRetCls == dstCls -> {
                    reloadLiveRegs(liveRegs, skipReg = instr.dst, callerSavedOnly = true)
                    asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                    asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
                    when (dstCls) {
                        DynamoRegisterClass.INT_GPR -> storeInt64(instr.dst, X86_32Register.EAX, X86_32Register.EDX)
                        DynamoRegisterClass.FP_REG -> {
                            asm.movqLoadDisp(X86_32XmmRegister.XMM0, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                            storeFp(instr.dst, X86_32XmmRegister.XMM0)
                        }
                        DynamoRegisterClass.OBJ_REF -> {
                            val off = frameSlotOffset(instr.dst)
                            asm.movStoreDisp(frameReg, off, X86_32Register.EAX)
                            asm.movStoreDisp(frameReg, off + 4, X86_32Register.EDX)
                        }
                    }
                }
                dstCls == DynamoRegisterClass.OBJ_REF -> {
                    val boxKind = if (calleeRetType == DynamoType.Void) {
                        NativeFrameLayout.BOX_KIND_TYPE_POOL_BASE + typePoolMap.getValue(DynamoType.Void)
                    } else {
                        encodeBoxKind(calleeRetType)
                    }
                    asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                    asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
                    boxValuePairResult(blockId, pos, boxKind, X86_32Register.EAX, X86_32Register.EDX, instr.dst, instr.line, noThrow = true)
                }
                calleeRetCls == DynamoRegisterClass.INT_GPR && dstCls == DynamoRegisterClass.FP_REG -> {
                    reloadLiveRegs(liveRegs, skipReg = instr.dst, callerSavedOnly = true)
                    asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                    asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
                    convertI64PairToXmm0(X86_32Register.EAX, X86_32Register.EDX)
                    storeFp(instr.dst, X86_32XmmRegister.XMM0)
                }
                calleeRetCls == DynamoRegisterClass.FP_REG && dstCls == DynamoRegisterClass.INT_GPR -> {
                    reloadLiveRegs(liveRegs, skipReg = instr.dst, callerSavedOnly = true)
                    asm.movqLoadDisp(X86_32XmmRegister.XMM0, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                    convertXmm0ToI64Pair(X86_32Register.EAX, X86_32Register.EDX)
                    storeInt64(instr.dst, X86_32Register.EAX, X86_32Register.EDX)
                }
                else -> {
                    asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                    asm.movStoreDisp(X86_32Register.ESP, 0, frameReg)
                    asm.movStoreImm32Disp(X86_32Register.ESP, 4, encodeBoxKind(dstType))
                    asm.movStoreDisp(X86_32Register.ESP, 8, X86_32Register.ECX)
                    asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
                    asm.movLoadDisp(X86_32Register.EAX, X86_32Register.EAX, NativeFrameLayout.FN_UNBOX_RAW * 8)
                    asm.callReg(X86_32Register.EAX)
                    asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8, X86_32Register.EAX)
                    asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4, X86_32Register.EDX)
                    emitExceptionCheck(blockId)
                    reloadLiveRegs(liveRegs, skipReg = instr.dst, callerSavedOnly = true)
                    asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                    asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
                    if (dstCls == DynamoRegisterClass.INT_GPR) {
                        storeInt64(instr.dst, X86_32Register.EAX, X86_32Register.EDX)
                    } else {
                        asm.movqLoadDisp(X86_32XmmRegister.XMM0, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                        storeFp(instr.dst, X86_32XmmRegister.XMM0)
                    }
                }
            }
        } else {
            reloadLiveRegs(liveRegs, skipReg = -1, callerSavedOnly = true)
        }
        asm.jmp(afterCallLabel)

        asm.bind(fallbackLabel)
        stageArgRegs(instr.argRegs)
        emitTrampolineCall(
            blockId, pos, NativeFrameLayout.FN_CALL_DIRECT,
            listOf(
                ArgValue.FramePtr, ArgValue.Imm(instr.symbolIndex.toLong()),
                ArgValue.Imm(instr.argRegs.size.toLong()), ArgValue.Imm(0L), ArgValue.Imm(instr.dst.toLong())
            ),
            line = instr.line, inputRegsReadByTrampoline = instr.argRegs, dstWrittenByTrampoline = instr.dst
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
                    loadInt64(X86_32Register.EAX, X86_32Register.EDX, instr.srcA)
                    storeInt64(instr.dst, X86_32Register.EAX, X86_32Register.EDX)
                } else {
                    val physD = physInt32OrNull(instr.dst)
                    val physS = physInt32OrNull(instr.srcA)
                    if (physD != null && physS != null) {
                        if (physD != physS) asm.movRegReg(physD, physS)
                        normalizeInt32InGpr(dstType, physD)
                    } else {
                        loadInt32(X86_32Register.EAX, instr.srcA)
                        storeInt32(instr.dst, X86_32Register.EAX)
                    }
                }
            }
            dstCls == DynamoRegisterClass.FP_REG && srcCls == DynamoRegisterClass.FP_REG -> {
                val physD = physFpOrNull(instr.dst)
                val physS = physFpOrNull(instr.srcA)
                if (physD != null && physS != null) {
                    if (physD != physS) asm.movsdRegReg(physD, physS)
                    if (dstType == DynamoType.F32) {
                        asm.cvtsd2ss(physD, physD)
                        asm.cvtss2sd(physD, physD)
                    }
                } else {
                    loadFp(X86_32XmmRegister.XMM0, instr.srcA)
                    storeFp(instr.dst, X86_32XmmRegister.XMM0)
                }
            }
            dstCls == DynamoRegisterClass.OBJ_REF && srcCls == DynamoRegisterClass.OBJ_REF -> {
                val sOff = frameSlotOffset(instr.srcA)
                val dOff = frameSlotOffset(instr.dst)
                asm.movLoadDisp(X86_32Register.EAX, frameReg, sOff)
                asm.movLoadDisp(X86_32Register.EDX, frameReg, sOff + 4)
                asm.movStoreDisp(frameReg, dOff, X86_32Register.EAX)
                asm.movStoreDisp(frameReg, dOff + 4, X86_32Register.EDX)
            }
            dstCls == DynamoRegisterClass.FP_REG && srcCls == DynamoRegisterClass.INT_GPR -> {
                if (srcType == DynamoType.I64) {
                    loadInt64(X86_32Register.EAX, X86_32Register.EDX, instr.srcA)
                    convertI64PairToXmm0(X86_32Register.EAX, X86_32Register.EDX)
                } else {
                    loadInt32(X86_32Register.EAX, instr.srcA)
                    asm.cvtsi2sd(X86_32XmmRegister.XMM0, X86_32Register.EAX)
                }
                storeFp(instr.dst, X86_32XmmRegister.XMM0)
            }
            dstCls == DynamoRegisterClass.INT_GPR && srcCls == DynamoRegisterClass.FP_REG -> {
                loadFp(X86_32XmmRegister.XMM0, instr.srcA)
                if (dstType == DynamoType.I64) {
                    convertXmm0ToI64Pair(X86_32Register.EAX, X86_32Register.EDX)
                    storeInt64(instr.dst, X86_32Register.EAX, X86_32Register.EDX)
                } else {
                    asm.cvttsd2si(X86_32Register.EAX, X86_32XmmRegister.XMM0)
                    storeInt32(instr.dst, X86_32Register.EAX)
                }
            }
            dstCls == DynamoRegisterClass.OBJ_REF -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_BOX,
                listOf(
                    ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.BOX_KIND_NONE.toLong()),
                    ArgValue.Imm64(instr.srcA.toLong()), ArgValue.Imm(instr.dst.toLong())
                ),
                line = instr.line, noThrow = true, inputRegsReadByTrampoline = intArrayOf(instr.srcA), dstWrittenByTrampoline = instr.dst
            )
            else -> {
                val kind = encodeBoxKind(dstType)
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_UNBOX,
                    listOf(ArgValue.FramePtr, ArgValue.Imm(kind.toLong()), ArgValue.Imm(instr.srcA.toLong())),
                    line = instr.line, skipReloadReg = instr.dst, preserveReturnInTempSlot = true,
                    inputRegsReadByTrampoline = intArrayOf(instr.srcA)
                )
                asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
                if (dstCls == DynamoRegisterClass.INT_GPR) {
                    storeInt64(instr.dst, X86_32Register.EAX, X86_32Register.EDX)
                } else {
                    asm.movqLoadDisp(X86_32XmmRegister.XMM0, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                    storeFp(instr.dst, X86_32XmmRegister.XMM0)
                }
            }
        }
    }

    private fun loadInt32Operand(blockId: Int, pos: Int, dst: X86_32Register, srcReg: Int, line: Int) {
        when {
            isIntClass(srcReg) -> loadInt32(dst, srcReg)
            isFpClass(srcReg) -> {
                loadFp(X86_32XmmRegister.XMM2, srcReg)
                asm.cvttsd2si(dst, X86_32XmmRegister.XMM2)
            }
            else -> {
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_UNBOX,
                    listOf(ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.BOX_KIND_I32.toLong()), ArgValue.Imm(srcReg.toLong())),
                    line = line, preserveReturnInTempSlot = true, inputRegsReadByTrampoline = intArrayOf(srcReg)
                )
                asm.movLoadDisp(dst, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
            }
        }
    }

    private fun storeInt32Result(blockId: Int, pos: Int, dstReg: Int, src: X86_32Register, line: Int) {
        when {
            isIntClass(dstReg) -> storeInt32(dstReg, src)
            isFpClass(dstReg) -> {
                asm.cvtsi2sd(X86_32XmmRegister.XMM0, src)
                storeFp(dstReg, X86_32XmmRegister.XMM0)
            }
            else -> {
                if (src != X86_32Register.EAX) asm.movRegReg(X86_32Register.EAX, src)
                asm.cdq()
                boxValuePairResult(blockId, pos, NativeFrameLayout.BOX_KIND_I32, X86_32Register.EAX, X86_32Register.EDX, dstReg, line, noThrow = true)
            }
        }
    }

    private fun loadInt64Operand(blockId: Int, pos: Int, dstLo: X86_32Register, dstHi: X86_32Register, srcReg: Int, line: Int) {
        when {
            isIntClass(srcReg) -> loadInt64(dstLo, dstHi, srcReg)
            isFpClass(srcReg) -> {
                loadFp(X86_32XmmRegister.XMM0, srcReg)
                convertXmm0ToI64Pair(dstLo, dstHi)
            }
            else -> {
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_UNBOX,
                    listOf(ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.BOX_KIND_I64.toLong()), ArgValue.Imm(srcReg.toLong())),
                    line = line, preserveReturnInTempSlot = true, inputRegsReadByTrampoline = intArrayOf(srcReg)
                )
                asm.movLoadDisp(dstLo, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                asm.movLoadDisp(dstHi, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
            }
        }
    }

    private fun storeInt64Result(blockId: Int, pos: Int, dstReg: Int, srcLo: X86_32Register, srcHi: X86_32Register, line: Int) {
        when {
            isIntClass(dstReg) -> storeInt64(dstReg, srcLo, srcHi)
            isFpClass(dstReg) -> {
                convertI64PairToXmm0(srcLo, srcHi)
                storeFp(dstReg, X86_32XmmRegister.XMM0)
            }
            else -> boxValuePairResult(blockId, pos, NativeFrameLayout.BOX_KIND_I64, srcLo, srcHi, dstReg, line, noThrow = true)
        }
    }

    private fun loadFpOperand(blockId: Int, pos: Int, dstFp: X86_32XmmRegister, srcReg: Int, line: Int) {
        when {
            isFpClass(srcReg) -> loadFp(dstFp, srcReg)
            isIntClass(srcReg) -> {
                if (fn.registerTypes[srcReg] == DynamoType.I64) {
                    loadInt64(X86_32Register.EAX, X86_32Register.EDX, srcReg)
                    convertI64PairToXmm0(X86_32Register.EAX, X86_32Register.EDX)
                    if (dstFp != X86_32XmmRegister.XMM0) asm.movsdRegReg(dstFp, X86_32XmmRegister.XMM0)
                } else {
                    loadInt32(X86_32Register.EAX, srcReg)
                    asm.cvtsi2sd(dstFp, X86_32Register.EAX)
                }
            }
            else -> {
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_UNBOX,
                    listOf(ArgValue.FramePtr, ArgValue.Imm(NativeFrameLayout.BOX_KIND_F64.toLong()), ArgValue.Imm(srcReg.toLong())),
                    line = line, preserveReturnInTempSlot = true, inputRegsReadByTrampoline = intArrayOf(srcReg)
                )
                asm.movqLoadDisp(dstFp, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
            }
        }
    }

    private fun storeFpResult(blockId: Int, pos: Int, dstReg: Int, srcFp: X86_32XmmRegister, line: Int) {
        when {
            isFpClass(dstReg) -> storeFp(dstReg, srcFp)
            isIntClass(dstReg) -> {
                if (fn.registerTypes[dstReg] == DynamoType.I64) {
                    if (srcFp != X86_32XmmRegister.XMM0) asm.movsdRegReg(X86_32XmmRegister.XMM0, srcFp)
                    convertXmm0ToI64Pair(X86_32Register.EAX, X86_32Register.EDX)
                    storeInt64(dstReg, X86_32Register.EAX, X86_32Register.EDX)
                } else {
                    asm.cvttsd2si(X86_32Register.EAX, srcFp)
                    storeInt32(dstReg, X86_32Register.EAX)
                }
            }
            else -> {
                asm.movqStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8, srcFp)
                asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
                boxValuePairResult(blockId, pos, NativeFrameLayout.BOX_KIND_F64, X86_32Register.EAX, X86_32Register.EDX, dstReg, line, noThrow = true)
            }
        }
    }

    private fun boxValuePairResult(
        blockId: Int,
        pos: Int,
        boxKind: Int,
        valLo: X86_32Register,
        valHi: X86_32Register,
        dstReg: Int,
        line: Int,
        noThrow: Boolean
    ) {
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8, valLo)
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4, valHi)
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
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
        asm.movStoreDisp(X86_32Register.ESP, 0, frameReg)
        asm.movStoreImm32Disp(X86_32Register.ESP, 4, boxKind)
        asm.movStoreDisp(X86_32Register.ESP, 8, X86_32Register.EAX)
        asm.movStoreDisp(X86_32Register.ESP, 12, X86_32Register.ECX)
        asm.movStoreImm32Disp(X86_32Register.ESP, 16, dstReg)
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
        asm.movLoadDisp(X86_32Register.EAX, X86_32Register.EAX, NativeFrameLayout.FN_BOX * 8)
        asm.callReg(X86_32Register.EAX)
        if (!noThrow) {
            emitExceptionCheck(blockId)
        }
        reloadLiveRegs(liveRegs, skipReg = dstReg, callerSavedOnly = true)
    }

    private fun emitBinaryI32Direct(
        blockId: Int,
        pos: Int,
        instr: DynamoInstruction,
        emitOp: (X86_32Register, X86_32Register) -> Unit
    ) {
        loadInt32Operand(blockId, pos, X86_32Register.EAX, instr.srcA, instr.line)
        if (!isIntClass(instr.srcB)) {
            asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_32Register.EAX)
            loadInt32Operand(blockId, pos, X86_32Register.ECX, instr.srcB, instr.line)
            asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        } else {
            loadInt32(X86_32Register.ECX, instr.srcB)
        }
        emitOp(X86_32Register.EAX, X86_32Register.ECX)
        storeInt32Result(blockId, pos, instr.dst, X86_32Register.EAX, instr.line)
    }

    private fun emitShiftI32(blockId: Int, pos: Int, instr: DynamoInstruction, kind: Int) {
        loadInt32Operand(blockId, pos, X86_32Register.EAX, instr.srcA, instr.line)
        if (!isIntClass(instr.srcB)) {
            asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_32Register.EAX)
            loadInt32Operand(blockId, pos, X86_32Register.ECX, instr.srcB, instr.line)
            asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        } else {
            loadInt32(X86_32Register.ECX, instr.srcB)
        }
        when (kind) {
            0 -> asm.shlCl(X86_32Register.EAX)
            1 -> asm.sarCl(X86_32Register.EAX)
            else -> asm.shrCl(X86_32Register.EAX)
        }
        storeInt32Result(blockId, pos, instr.dst, X86_32Register.EAX, instr.line)
    }

    private fun emitDivRemI32(blockId: Int, pos: Int, instr: DynamoInstruction) {
        loadInt32Operand(blockId, pos, X86_32Register.EAX, instr.srcA, instr.line)
        if (!isIntClass(instr.srcB)) {
            asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_32Register.EAX)
            loadInt32Operand(blockId, pos, X86_32Register.ECX, instr.srcB, instr.line)
            asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        } else {
            loadInt32(X86_32Register.ECX, instr.srcB)
        }

        val nzLbl = asm.createLabel("div32_nz")
        val normalLbl = asm.createLabel("div32_norm")
        val doneLbl = asm.createLabel("div32_done")
        asm.testRegReg(X86_32Register.ECX, X86_32Register.ECX)
        asm.jcc(X86_32Condition.NE, nzLbl)
        emitTrampolineCall(blockId, pos, NativeFrameLayout.FN_THROW_DIV_ZERO, listOf(ArgValue.FramePtr), line = instr.line)
        asm.jmp(doneLbl)

        asm.bind(nzLbl)
        asm.cmpRegImm32(X86_32Register.EAX, Int.MIN_VALUE)
        asm.jcc(X86_32Condition.NE, normalLbl)
        asm.cmpRegImm32(X86_32Register.ECX, -1)
        asm.jcc(X86_32Condition.NE, normalLbl)
        asm.movImm32(X86_32Register.EAX, if (instr.opcode == DynamoOpcode.DIV_I32) Int.MIN_VALUE else 0)
        asm.jmp(doneLbl)

        asm.bind(normalLbl)
        asm.cdq()
        asm.idivReg(X86_32Register.ECX)
        if (instr.opcode == DynamoOpcode.REM_I32) {
            asm.movRegReg(X86_32Register.EAX, X86_32Register.EDX)
        }
        asm.bind(doneLbl)
        storeInt32Result(blockId, pos, instr.dst, X86_32Register.EAX, instr.line)
    }

    private fun loadTwoI64ToTemps(blockId: Int, pos: Int, instr: DynamoInstruction) {
        loadInt64Operand(blockId, pos, X86_32Register.EAX, X86_32Register.EDX, instr.srcA, instr.line)
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_32Register.EAX)
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8 + 4, X86_32Register.EDX)
        if (!isIntClass(instr.srcB)) {
            loadInt64Operand(blockId, pos, X86_32Register.ECX, X86_32Register.EDX, instr.srcB, instr.line)
            asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8, X86_32Register.ECX)
            asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4, X86_32Register.EDX)
            asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8 + 4)
        } else {
            loadInt64(X86_32Register.ECX, X86_32Register.EAX, instr.srcB)
            asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8, X86_32Register.ECX)
            asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4, X86_32Register.EAX)
            asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8 + 4)
        }
    }

    private fun emitAddI64(blockId: Int, pos: Int, instr: DynamoInstruction) {
        loadTwoI64ToTemps(blockId, pos, instr)
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        asm.addRegReg(X86_32Register.EAX, X86_32Register.ECX)
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
        asm.adcRegReg(X86_32Register.EDX, X86_32Register.ECX)
        storeInt64Result(blockId, pos, instr.dst, X86_32Register.EAX, X86_32Register.EDX, instr.line)
    }

    private fun emitSubI64(blockId: Int, pos: Int, instr: DynamoInstruction) {
        loadTwoI64ToTemps(blockId, pos, instr)
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        asm.subRegReg(X86_32Register.EAX, X86_32Register.ECX)
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
        asm.sbbRegReg(X86_32Register.EDX, X86_32Register.ECX)
        storeInt64Result(blockId, pos, instr.dst, X86_32Register.EAX, X86_32Register.EDX, instr.line)
    }

    private fun emitBitwiseI64(blockId: Int, pos: Int, instr: DynamoInstruction, op: Int) {
        loadTwoI64ToTemps(blockId, pos, instr)
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        when (op) {
            0 -> asm.andRegReg(X86_32Register.EAX, X86_32Register.ECX)
            1 -> asm.orRegReg(X86_32Register.EAX, X86_32Register.ECX)
            else -> asm.xorRegReg(X86_32Register.EAX, X86_32Register.ECX)
        }
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
        when (op) {
            0 -> asm.andRegReg(X86_32Register.EDX, X86_32Register.ECX)
            1 -> asm.orRegReg(X86_32Register.EDX, X86_32Register.ECX)
            else -> asm.xorRegReg(X86_32Register.EDX, X86_32Register.ECX)
        }
        storeInt64Result(blockId, pos, instr.dst, X86_32Register.EAX, X86_32Register.EDX, instr.line)
    }

    private fun emitMulI64(blockId: Int, pos: Int, instr: DynamoInstruction) {
        // a in SLOT_RESERVED, b in SLOT_TEMP_0
        loadTwoI64ToTemps(blockId, pos, instr)
        // pHi = aLo * bHi + aHi * bLo
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4) // bHi
        asm.imulRegReg(X86_32Register.ECX, X86_32Register.EAX) // aLo * bHi
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8) // bLo
        asm.imulRegReg(X86_32Register.EDX, X86_32Register.EAX) // aHi * bLo
        asm.addRegReg(X86_32Register.ECX, X86_32Register.EDX) // cross sum in ECX
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8) // aLo
        asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8) // bLo
        asm.mulUnsignedEax(X86_32Register.EDX) // EDX:EAX = aLo * bLo
        asm.addRegReg(X86_32Register.EDX, X86_32Register.ECX)
        storeInt64Result(blockId, pos, instr.dst, X86_32Register.EAX, X86_32Register.EDX, instr.line)
    }

    private fun emitShiftI64(blockId: Int, pos: Int, instr: DynamoInstruction, kind: Int) {
        loadInt64Operand(blockId, pos, X86_32Register.EAX, X86_32Register.EDX, instr.srcA, instr.line)
        if (!isIntClass(instr.srcB)) {
            asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_32Register.EAX)
            asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8 + 4, X86_32Register.EDX)
            loadInt32Operand(blockId, pos, X86_32Register.ECX, instr.srcB, instr.line)
            asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8 + 4)
        } else {
            loadInt32(X86_32Register.ECX, instr.srcB)
        }
        asm.andRegImm32(X86_32Register.ECX, 63)
        val ge32Lbl = asm.createLabel("sh64_ge32")
        val doneLbl = asm.createLabel("sh64_done")
        asm.cmpRegImm32(X86_32Register.ECX, 32)
        asm.jcc(X86_32Condition.GE, ge32Lbl)

        when (kind) {
            0 -> {
                asm.shldCl(X86_32Register.EDX, X86_32Register.EAX)
                asm.shlCl(X86_32Register.EAX)
            }
            1 -> {
                asm.shrdCl(X86_32Register.EAX, X86_32Register.EDX)
                asm.sarCl(X86_32Register.EDX)
            }
            else -> {
                asm.shrdCl(X86_32Register.EAX, X86_32Register.EDX)
                asm.shrCl(X86_32Register.EDX)
            }
        }
        asm.jmp(doneLbl)

        asm.bind(ge32Lbl)
        when (kind) {
            0 -> {
                asm.movRegReg(X86_32Register.EDX, X86_32Register.EAX)
                asm.shlCl(X86_32Register.EDX)
                asm.xorRegReg(X86_32Register.EAX, X86_32Register.EAX)
            }
            1 -> {
                asm.movRegReg(X86_32Register.EAX, X86_32Register.EDX)
                asm.sarCl(X86_32Register.EAX)
                asm.sarImm(X86_32Register.EDX, 31)
            }
            else -> {
                asm.movRegReg(X86_32Register.EAX, X86_32Register.EDX)
                asm.shrCl(X86_32Register.EAX)
                asm.xorRegReg(X86_32Register.EDX, X86_32Register.EDX)
            }
        }
        asm.bind(doneLbl)
        storeInt64Result(blockId, pos, instr.dst, X86_32Register.EAX, X86_32Register.EDX, instr.line)
    }

    private fun emitDivRemI64(blockId: Int, pos: Int, instr: DynamoInstruction) {
        loadTwoI64ToTemps(blockId, pos, instr) // a in SLOT_RESERVED, b in SLOT_TEMP_0
        val nzLbl = asm.createLabel("div64_nz")
        val doneLbl = asm.createLabel("div64_done")
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
        asm.orRegReg(X86_32Register.ECX, X86_32Register.EAX)
        asm.jcc(X86_32Condition.NE, nzLbl)
        emitTrampolineCall(blockId, pos, NativeFrameLayout.FN_THROW_DIV_ZERO, listOf(ArgValue.FramePtr), line = instr.line)
        asm.jmp(doneLbl)

        asm.bind(nzLbl)
        // Use [ESP+0..15] scratch: [ESP+0..7] = rem, [ESP+8] = signQ, [ESP+12] = signR, [ESP+16] = loopCount
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8 + 4)
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
        asm.movStoreDisp(X86_32Register.ESP, 12, X86_32Register.EDX) // signR (bit 31)
        asm.xorRegReg(X86_32Register.ECX, X86_32Register.EDX)
        asm.movStoreDisp(X86_32Register.ESP, 8, X86_32Register.ECX) // signQ (bit 31)

        // abs(a) -> EAX:EDX -> SLOT_RESERVED
        val aPos = asm.createLabel("div64_apos")
        asm.testRegReg(X86_32Register.EDX, X86_32Register.EDX)
        asm.jcc(X86_32Condition.GE, aPos)
        asm.negReg(X86_32Register.EAX)
        asm.adcRegImm32(X86_32Register.EDX, 0)
        asm.negReg(X86_32Register.EDX)
        asm.bind(aPos)
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_32Register.EAX)
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8 + 4, X86_32Register.EDX)

        // abs(b) -> SLOT_TEMP_0
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
        val bPos = asm.createLabel("div64_bpos")
        asm.testRegReg(X86_32Register.EDX, X86_32Register.EDX)
        asm.jcc(X86_32Condition.GE, bPos)
        asm.negReg(X86_32Register.EAX)
        asm.adcRegImm32(X86_32Register.EDX, 0)
        asm.negReg(X86_32Register.EDX)
        asm.bind(bPos)
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8, X86_32Register.EAX)
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4, X86_32Register.EDX)

        // [ESP+0..7] = rem = 0, [ESP+16] = 64
        asm.movStoreImm32Disp(X86_32Register.ESP, 0, 0)
        asm.movStoreImm32Disp(X86_32Register.ESP, 4, 0)
        asm.movStoreImm32Disp(X86_32Register.ESP, 16, 64)

        val loopLbl = asm.createLabel("div64_loop")
        val skipSub = asm.createLabel("div64_skip")
        asm.bind(loopLbl)
        // Shift Q (SLOT_RESERVED) left 1 -> carry into Rem ([ESP+0..7])
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8 + 4)
        asm.addRegReg(X86_32Register.EAX, X86_32Register.EAX)
        asm.adcRegReg(X86_32Register.EDX, X86_32Register.EDX)
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_32Register.EAX)
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8 + 4, X86_32Register.EDX)

        asm.movLoadDisp(X86_32Register.EAX, X86_32Register.ESP, 0)
        asm.movLoadDisp(X86_32Register.EDX, X86_32Register.ESP, 4)
        asm.adcRegReg(X86_32Register.EAX, X86_32Register.EAX)
        asm.adcRegReg(X86_32Register.EDX, X86_32Register.EDX)

        // Compare Rem (EAX:EDX) >= |b| (SLOT_TEMP_0)
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        asm.subRegReg(X86_32Register.EAX, X86_32Register.ECX)
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
        asm.sbbRegReg(X86_32Register.EDX, X86_32Register.ECX)
        asm.jcc(X86_32Condition.B, skipSub)

        // Rem >= |b|: commit subtracted Rem and set bit 0 of Q
        asm.movStoreDisp(X86_32Register.ESP, 0, X86_32Register.EAX)
        asm.movStoreDisp(X86_32Register.ESP, 4, X86_32Register.EDX)
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        asm.orRegImm32(X86_32Register.EAX, 1)
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_32Register.EAX)
        val afterCommit = asm.createLabel("div64_next")
        asm.jmp(afterCommit)

        asm.bind(skipSub)
        // Restore Rem before subtraction
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        asm.addRegReg(X86_32Register.EAX, X86_32Register.ECX)
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
        asm.adcRegReg(X86_32Register.EDX, X86_32Register.ECX)
        asm.movStoreDisp(X86_32Register.ESP, 0, X86_32Register.EAX)
        asm.movStoreDisp(X86_32Register.ESP, 4, X86_32Register.EDX)

        asm.bind(afterCommit)
        asm.movLoadDisp(X86_32Register.ECX, X86_32Register.ESP, 16)
        asm.subRegImm32(X86_32Register.ECX, 1)
        asm.movStoreDisp(X86_32Register.ESP, 16, X86_32Register.ECX)
        asm.jcc(X86_32Condition.NE, loopLbl)

        if (instr.opcode == DynamoOpcode.DIV_I64) {
            asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8 + 4)
            asm.movLoadDisp(X86_32Register.ECX, X86_32Register.ESP, 8)
        } else {
            asm.movLoadDisp(X86_32Register.EAX, X86_32Register.ESP, 0)
            asm.movLoadDisp(X86_32Register.EDX, X86_32Register.ESP, 4)
            asm.movLoadDisp(X86_32Register.ECX, X86_32Register.ESP, 12)
        }
        asm.testRegReg(X86_32Register.ECX, X86_32Register.ECX)
        asm.jcc(X86_32Condition.GE, doneLbl)
        asm.negReg(X86_32Register.EAX)
        asm.adcRegImm32(X86_32Register.EDX, 0)
        asm.negReg(X86_32Register.EDX)

        asm.bind(doneLbl)
        storeInt64Result(blockId, pos, instr.dst, X86_32Register.EAX, X86_32Register.EDX, instr.line)
    }

    private fun emitCmpI64(blockId: Int, pos: Int, instr: DynamoInstruction) {
        loadTwoI64ToTemps(blockId, pos, instr) // a in SLOT_RESERVED (EAX:EDX), b in SLOT_TEMP_0
        val lowCheck = asm.createLabel("cmp64_low")
        val doneLbl = asm.createLabel("cmp64_done")
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
        asm.cmpRegReg(X86_32Register.EDX, X86_32Register.ECX)
        asm.jcc(X86_32Condition.E, lowCheck)
        when (instr.predicate) {
            DynamoCmpPredicate.EQ -> asm.movImm32(X86_32Register.EAX, 0)
            DynamoCmpPredicate.NE -> asm.movImm32(X86_32Register.EAX, 1)
            DynamoCmpPredicate.LT, DynamoCmpPredicate.LE -> {
                asm.setcc(X86_32Condition.L, X86_32Register.EAX)
                asm.movzxByteToReg(X86_32Register.EAX, X86_32Register.EAX)
            }
            DynamoCmpPredicate.GT, DynamoCmpPredicate.GE -> {
                asm.setcc(X86_32Condition.G, X86_32Register.EAX)
                asm.movzxByteToReg(X86_32Register.EAX, X86_32Register.EAX)
            }
        }
        asm.jmp(doneLbl)

        asm.bind(lowCheck)
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        asm.cmpRegReg(X86_32Register.EAX, X86_32Register.ECX)
        val uCond = when (instr.predicate) {
            DynamoCmpPredicate.EQ -> X86_32Condition.E
            DynamoCmpPredicate.NE -> X86_32Condition.NE
            DynamoCmpPredicate.LT -> X86_32Condition.B
            DynamoCmpPredicate.LE -> X86_32Condition.BE
            DynamoCmpPredicate.GT -> X86_32Condition.A
            DynamoCmpPredicate.GE -> X86_32Condition.AE
        }
        asm.setcc(uCond, X86_32Register.EAX)
        asm.movzxByteToReg(X86_32Register.EAX, X86_32Register.EAX)
        asm.bind(doneLbl)
        storeInt32Result(blockId, pos, instr.dst, X86_32Register.EAX, instr.line)
    }

    private fun emitBinaryF64Direct(
        blockId: Int,
        pos: Int,
        instr: DynamoInstruction,
        emitOp: (X86_32XmmRegister, X86_32XmmRegister) -> Unit
    ) {
        val physD = physFpOrNull(instr.dst)
        val physA = physFpOrNull(instr.srcA)
        val physB = physFpOrNull(instr.srcB)

        if (physD != null && physA != null && physB != null && physD != physB) {
            if (physD != physA) asm.movsdRegReg(physD, physA)
            emitOp(physD, physB)
            if (fn.registerTypes[instr.dst] == DynamoType.F32) {
                asm.cvtsd2ss(physD, physD)
                asm.cvtss2sd(physD, physD)
            }
            return
        }

        loadFpOperand(blockId, pos, X86_32XmmRegister.XMM0, instr.srcA, instr.line)
        if (isObjClass(instr.srcB)) {
            asm.movsdStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_32XmmRegister.XMM0)
            loadFpOperand(blockId, pos, X86_32XmmRegister.XMM1, instr.srcB, instr.line)
            asm.movsdLoadDisp(X86_32XmmRegister.XMM0, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        } else {
            loadFpOperand(blockId, pos, X86_32XmmRegister.XMM1, instr.srcB, instr.line)
        }
        emitOp(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM1)
        storeFpResult(blockId, pos, instr.dst, X86_32XmmRegister.XMM0, instr.line)
    }

    private fun emitRoundF64(blockId: Int, pos: Int, instr: DynamoInstruction, mode: Int) {
        // Pure SSE2 + GPR exact IEEE-754 trunc (mode=2), floor (mode=0), ceil (mode=1).
        loadFpOperand(blockId, pos, X86_32XmmRegister.XMM0, instr.srcA, instr.line)
        asm.movqStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_32XmmRegister.XMM0)
        asm.movsdRegReg(X86_32XmmRegister.XMM1, X86_32XmmRegister.XMM0) // keep x in XMM1

        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8 + 4)

        asm.movRegReg(X86_32Register.ECX, X86_32Register.EDX)
        asm.shrImm(X86_32Register.ECX, 20)
        asm.andRegImm32(X86_32Register.ECX, 0x7FF)
        asm.subRegImm32(X86_32Register.ECX, 1023)

        val doneTrunc = asm.createLabel("rnd_trunc_done")
        val smallLbl = asm.createLabel("rnd_small")
        val hiMaskLbl = asm.createLabel("rnd_himask")
        asm.cmpRegImm32(X86_32Register.ECX, 52)
        asm.jcc(X86_32Condition.GE, doneTrunc)
        asm.cmpRegImm32(X86_32Register.ECX, 0)
        asm.jcc(X86_32Condition.L, smallLbl)

        asm.cmpRegImm32(X86_32Register.ECX, 20)
        asm.jcc(X86_32Condition.LE, hiMaskLbl)
        // e in 21..51: shift = 52 - e
        asm.negReg(X86_32Register.ECX)
        asm.addRegImm32(X86_32Register.ECX, 52)
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8, X86_32Register.EDX)
        asm.movImm32(X86_32Register.EDX, -1)
        asm.shlCl(X86_32Register.EDX)
        asm.andRegReg(X86_32Register.EAX, X86_32Register.EDX)
        asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        asm.jmp(doneTrunc)

        asm.bind(hiMaskLbl)
        // e in 0..20: lo = 0, shift = 20 - e
        asm.xorRegReg(X86_32Register.EAX, X86_32Register.EAX)
        asm.negReg(X86_32Register.ECX)
        asm.addRegImm32(X86_32Register.ECX, 20)
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8, X86_32Register.EDX)
        asm.movImm32(X86_32Register.EDX, -1)
        asm.shlCl(X86_32Register.EDX)
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        asm.andRegReg(X86_32Register.ECX, X86_32Register.EDX)
        asm.movRegReg(X86_32Register.EDX, X86_32Register.ECX)
        asm.jmp(doneTrunc)

        asm.bind(smallLbl)
        asm.xorRegReg(X86_32Register.EAX, X86_32Register.EAX)
        asm.andRegImm32(X86_32Register.EDX, Int.MIN_VALUE)

        asm.bind(doneTrunc)
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8, X86_32Register.EAX)
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4, X86_32Register.EDX)
        asm.movqLoadDisp(X86_32XmmRegister.XMM0, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)

        if (mode != 2) {
            val doneRound = asm.createLabel("rnd_done")
            asm.ucomisd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM1)
            asm.jcc(X86_32Condition.P, doneRound) // NaN
            asm.jcc(X86_32Condition.E, doneRound) // already exact integer
            asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8 + 4)
            asm.testRegReg(X86_32Register.EDX, X86_32Register.EDX)
            if (mode == 0) {
                asm.jcc(X86_32Condition.GE, doneRound)
            } else {
                asm.jcc(X86_32Condition.L, doneRound)
            }
            loadXmmImm64(X86_32XmmRegister.XMM2, 1.0.toRawBits())
            if (mode == 0) {
                asm.subsd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM2)
            } else {
                asm.addsd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM2)
            }
            asm.bind(doneRound)
        }
        storeFpResult(blockId, pos, instr.dst, X86_32XmmRegister.XMM0, instr.line)
    }

    private fun emitCopysignF64(blockId: Int, pos: Int, instr: DynamoInstruction) {
        loadFpOperand(blockId, pos, X86_32XmmRegister.XMM0, instr.srcA, instr.line)
        if (isObjClass(instr.srcB)) {
            asm.movsdStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_32XmmRegister.XMM0)
            loadFpOperand(blockId, pos, X86_32XmmRegister.XMM1, instr.srcB, instr.line)
            asm.movsdLoadDisp(X86_32XmmRegister.XMM0, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        } else {
            loadFpOperand(blockId, pos, X86_32XmmRegister.XMM1, instr.srcB, instr.line)
        }
        loadXmmImm64(X86_32XmmRegister.XMM2, Long.MAX_VALUE)
        asm.andpd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM2)
        loadXmmImm64(X86_32XmmRegister.XMM2, Long.MIN_VALUE)
        asm.andpd(X86_32XmmRegister.XMM1, X86_32XmmRegister.XMM2)
        asm.orpd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM1)
        storeFpResult(blockId, pos, instr.dst, X86_32XmmRegister.XMM0, instr.line)
    }

    private fun emitCmpF64(blockId: Int, pos: Int, instr: DynamoInstruction) {
        loadFpOperand(blockId, pos, X86_32XmmRegister.XMM0, instr.srcA, instr.line)
        if (isObjClass(instr.srcB)) {
            asm.movsdStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_32XmmRegister.XMM0)
            loadFpOperand(blockId, pos, X86_32XmmRegister.XMM1, instr.srcB, instr.line)
            asm.movsdLoadDisp(X86_32XmmRegister.XMM0, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        } else {
            loadFpOperand(blockId, pos, X86_32XmmRegister.XMM1, instr.srcB, instr.line)
        }
        when (instr.predicate) {
            DynamoCmpPredicate.EQ -> {
                asm.ucomisd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM1)
                asm.setcc(X86_32Condition.E, X86_32Register.EAX)
                asm.setcc(X86_32Condition.NP, X86_32Register.ECX)
                asm.andRegReg(X86_32Register.EAX, X86_32Register.ECX)
            }
            DynamoCmpPredicate.NE -> {
                asm.ucomisd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM1)
                asm.setcc(X86_32Condition.NE, X86_32Register.EAX)
                asm.setcc(X86_32Condition.P, X86_32Register.ECX)
                asm.orRegReg(X86_32Register.EAX, X86_32Register.ECX)
            }
            DynamoCmpPredicate.GT -> {
                asm.ucomisd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM1)
                asm.setcc(X86_32Condition.A, X86_32Register.EAX)
            }
            DynamoCmpPredicate.GE -> {
                asm.ucomisd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM1)
                asm.setcc(X86_32Condition.AE, X86_32Register.EAX)
            }
            DynamoCmpPredicate.LT -> {
                asm.ucomisd(X86_32XmmRegister.XMM1, X86_32XmmRegister.XMM0)
                asm.setcc(X86_32Condition.A, X86_32Register.EAX)
            }
            DynamoCmpPredicate.LE -> {
                asm.ucomisd(X86_32XmmRegister.XMM1, X86_32XmmRegister.XMM0)
                asm.setcc(X86_32Condition.AE, X86_32Register.EAX)
            }
        }
        asm.movzxByteToReg(X86_32Register.EAX, X86_32Register.EAX)
        storeInt32Result(blockId, pos, instr.dst, X86_32Register.EAX, instr.line)
    }

    private fun emitLibmCall(blockId: Int, pos: Int, instr: DynamoInstruction, tableIndex: Int, arity: Int) {
        val liveRegs = liveAllocatedRegsAt(pos)
        val callerLive = liveRegs.filter { isCallerSavedReg(it) }
        if (callerLive.isNotEmpty()) flushRegList(callerLive)

        loadFpOperand(blockId, pos, X86_32XmmRegister.XMM0, instr.srcA, instr.line)
        asm.movsdStoreDisp(X86_32Register.ESP, 0, X86_32XmmRegister.XMM0)
        if (arity >= 2) {
            loadFpOperand(blockId, pos, X86_32XmmRegister.XMM1, instr.srcB, instr.line)
            asm.movsdStoreDisp(X86_32Register.ESP, 8, X86_32XmmRegister.XMM1)
        }
        if (arity >= 3) {
            loadFpOperand(blockId, pos, X86_32XmmRegister.XMM2, instr.srcC, instr.line)
            asm.movsdStoreDisp(X86_32Register.ESP, 16, X86_32XmmRegister.XMM2)
        }

        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
        asm.movLoadDisp(X86_32Register.EAX, X86_32Register.EAX, tableIndex * 8)
        asm.callReg(X86_32Register.EAX)

        // IA-32 cdecl libm returns double in ST(0); marshal bit-exact into XMM0 without x87 math.
        asm.fstpF64Disp(X86_32Register.ESP, 0)
        asm.movsdLoadDisp(X86_32XmmRegister.XMM0, X86_32Register.ESP, 0)
        reloadLiveRegs(callerLive, skipReg = instr.dst, callerSavedOnly = true)
        storeFpResult(blockId, pos, instr.dst, X86_32XmmRegister.XMM0, instr.line)
    }

    private fun evalConditionToTemp(blockId: Int, pos: Int, condReg: Int, line: Int) {
        when {
            isIntClass(condReg) -> {
                if (fn.registerTypes[condReg] == DynamoType.I64) {
                    loadInt64(X86_32Register.EAX, X86_32Register.EDX, condReg)
                    asm.orRegReg(X86_32Register.EAX, X86_32Register.EDX)
                } else {
                    loadInt32(X86_32Register.EAX, condReg)
                }
                asm.testRegReg(X86_32Register.EAX, X86_32Register.EAX)
                asm.setcc(X86_32Condition.NE, X86_32Register.EAX)
                asm.movzxByteToReg(X86_32Register.EAX, X86_32Register.EAX)
                asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8, X86_32Register.EAX)
            }
            isFpClass(condReg) -> {
                loadFp(X86_32XmmRegister.XMM0, condReg)
                asm.xorpd(X86_32XmmRegister.XMM1, X86_32XmmRegister.XMM1)
                asm.ucomisd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM1)
                asm.setcc(X86_32Condition.NE, X86_32Register.EAX)
                asm.movzxByteToReg(X86_32Register.EAX, X86_32Register.EAX)
                // If NaN (PF=1), ucomisd sets ZF=1,PF=1 -> NE is 0, so NaN is falsy as required!
                asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8, X86_32Register.EAX)
            }
            else -> emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_IS_TRUTHY,
                listOf(ArgValue.FramePtr, ArgValue.Imm(condReg.toLong())),
                line = line, preserveReturnInTempSlot = true, inputRegsReadByTrampoline = intArrayOf(condReg)
            )
        }
    }

    private fun emitSelectI32(blockId: Int, pos: Int, instr: DynamoInstruction) {
        evalConditionToTemp(blockId, pos, instr.srcC, instr.line)
        loadInt32Operand(blockId, pos, X86_32Register.EAX, instr.srcA, instr.line)
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_32Register.EAX)
        loadInt32Operand(blockId, pos, X86_32Register.ECX, instr.srcB, instr.line)
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        asm.testRegReg(X86_32Register.EDX, X86_32Register.EDX)
        val keepA = asm.createLabel("sel32_keepA")
        asm.jcc(X86_32Condition.NE, keepA)
        asm.movRegReg(X86_32Register.EAX, X86_32Register.ECX)
        asm.bind(keepA)
        storeInt32Result(blockId, pos, instr.dst, X86_32Register.EAX, instr.line)
    }

    private fun emitSelectI64(blockId: Int, pos: Int, instr: DynamoInstruction) {
        evalConditionToTemp(blockId, pos, instr.srcC, instr.line)
        loadInt64Operand(blockId, pos, X86_32Register.EAX, X86_32Register.EDX, instr.srcA, instr.line)
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_32Register.EAX)
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8 + 4, X86_32Register.EDX)
        loadInt64Operand(blockId, pos, X86_32Register.EAX, X86_32Register.EDX, instr.srcB, instr.line)
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        asm.testRegReg(X86_32Register.ECX, X86_32Register.ECX)
        val useB = asm.createLabel("sel64_useB")
        asm.jcc(X86_32Condition.E, useB)
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8 + 4)
        asm.bind(useB)
        storeInt64Result(blockId, pos, instr.dst, X86_32Register.EAX, X86_32Register.EDX, instr.line)
    }

    private fun emitSelectF64(blockId: Int, pos: Int, instr: DynamoInstruction) {
        evalConditionToTemp(blockId, pos, instr.srcC, instr.line)
        loadFpOperand(blockId, pos, X86_32XmmRegister.XMM0, instr.srcA, instr.line)
        asm.movsdStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_32XmmRegister.XMM0)
        loadFpOperand(blockId, pos, X86_32XmmRegister.XMM0, instr.srcB, instr.line)
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        asm.testRegReg(X86_32Register.ECX, X86_32Register.ECX)
        val useB = asm.createLabel("self64_useB")
        asm.jcc(X86_32Condition.E, useB)
        asm.movsdLoadDisp(X86_32XmmRegister.XMM0, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
        asm.bind(useB)
        storeFpResult(blockId, pos, instr.dst, X86_32XmmRegister.XMM0, instr.line)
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
                line = instr.line, skipReloadReg = instr.dst, preserveReturnInTempSlot = true, inputRegsReadByTrampoline = reads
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
            asm.movLoadDisp(X86_32Register.EAX, frameReg, frameSlotOffset(instr.srcA))
            asm.testRegReg(X86_32Register.EAX, X86_32Register.EAX)
            asm.jcc(X86_32Condition.E, activeLbl)
            asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_ARENA_BASE_PTR * 8)
            asm.cmpRegReg(X86_32Register.EAX, X86_32Register.ECX)
            asm.jcc(X86_32Condition.E, activeLbl)
            asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_ARENA_HANDLE * 8)
            asm.cmpRegReg(X86_32Register.EAX, X86_32Register.ECX)
            asm.jcc(X86_32Condition.NE, slowLbl)
        }

        asm.bind(activeLbl)
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_ARENA_BASE_PTR * 8)
        asm.testRegReg(X86_32Register.EAX, X86_32Register.EAX)
        asm.jcc(X86_32Condition.E, missingLbl)
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_ARENA_BYTE_LEN * 8 + 4)
        asm.testRegReg(X86_32Register.ECX, X86_32Register.ECX)
        asm.jcc(X86_32Condition.NE, oobLbl)

        loadInt32Operand(blockId, pos, X86_32Register.EDX, instr.srcB, instr.line)
        asm.testRegReg(X86_32Register.EDX, X86_32Register.EDX)
        asm.jcc(X86_32Condition.L, oobLbl)
        scaleOffsetInEdx(effectiveScale)
        if (instr.srcA >= 0 && isIntClass(instr.srcA)) {
            loadInt32(X86_32Register.ECX, instr.srcA)
            asm.testRegReg(X86_32Register.ECX, X86_32Register.ECX)
            asm.jcc(X86_32Condition.L, oobLbl)
            asm.addRegReg(X86_32Register.EDX, X86_32Register.ECX)
            asm.jcc(X86_32Condition.B, oobLbl)
        }
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_ARENA_BYTE_LEN * 8)
        asm.cmpRegImm32(X86_32Register.ECX, width)
        asm.jcc(X86_32Condition.B, oobLbl)
        asm.subRegImm32(X86_32Register.ECX, width)
        asm.cmpRegReg(X86_32Register.EDX, X86_32Register.ECX)
        asm.jcc(X86_32Condition.A, oobLbl)

        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_ARENA_BASE_PTR * 8)
        when (memKind) {
            NativeFrameLayout.MEM_KIND_F64 -> {
                asm.movsdLoadIndexed(X86_32XmmRegister.XMM0, X86_32Register.EAX, X86_32Register.EDX, scaleShift = 0)
                storeFpResult(blockId, pos, instr.dst, X86_32XmmRegister.XMM0, instr.line)
            }
            NativeFrameLayout.MEM_KIND_I32 -> {
                asm.movLoadIndexed(X86_32Register.EAX, X86_32Register.EAX, X86_32Register.EDX, scaleShift = 0)
                storeInt32Result(blockId, pos, instr.dst, X86_32Register.EAX, instr.line)
            }
            NativeFrameLayout.MEM_KIND_I64 -> {
                asm.movLoadIndexed(X86_32Register.ECX, X86_32Register.EAX, X86_32Register.EDX, disp = 4, scaleShift = 0)
                asm.movLoadIndexed(X86_32Register.EAX, X86_32Register.EAX, X86_32Register.EDX, disp = 0, scaleShift = 0)
                storeInt64Result(blockId, pos, instr.dst, X86_32Register.EAX, X86_32Register.ECX, instr.line)
            }
            NativeFrameLayout.MEM_KIND_U8 -> {
                asm.movLoadByteIndexed(X86_32Register.EAX, X86_32Register.EAX, X86_32Register.EDX, scaleShift = 0)
                storeInt32Result(blockId, pos, instr.dst, X86_32Register.EAX, instr.line)
            }
        }
        asm.jmp(doneLbl)

        asm.bind(missingLbl)
        emitTrampolineCall(
            blockId, pos, NativeFrameLayout.FN_THROW_MEM_OOB,
            listOf(ArgValue.FramePtr, ArgValue.Imm64(0L), ArgValue.Imm64(0L), ArgValue.Imm(1L)), line = instr.line
        )
        asm.jmp(doneLbl)

        asm.bind(oobLbl)
        emitTrampolineCall(
            blockId, pos, NativeFrameLayout.FN_THROW_MEM_OOB,
            listOf(ArgValue.FramePtr, ArgValue.Imm64(-1L), ArgValue.Imm64(0L), ArgValue.Imm(0L)), line = instr.line
        )
        if (slowLbl != null) {
            asm.jmp(doneLbl)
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
        when (memKind) {
            NativeFrameLayout.MEM_KIND_F64 -> {
                asm.movqLoadDisp(X86_32XmmRegister.XMM0, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                storeFpResult(blockId, pos, dstReg, X86_32XmmRegister.XMM0, line)
            }
            NativeFrameLayout.MEM_KIND_I64 -> {
                asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
                storeInt64Result(blockId, pos, dstReg, X86_32Register.EAX, X86_32Register.EDX, line)
            }
            else -> {
                asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                storeInt32Result(blockId, pos, dstReg, X86_32Register.EAX, line)
            }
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
            asm.movLoadDisp(X86_32Register.EAX, frameReg, frameSlotOffset(instr.srcA))
            asm.testRegReg(X86_32Register.EAX, X86_32Register.EAX)
            asm.jcc(X86_32Condition.E, activeLbl)
            asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_ARENA_BASE_PTR * 8)
            asm.cmpRegReg(X86_32Register.EAX, X86_32Register.ECX)
            asm.jcc(X86_32Condition.E, activeLbl)
            asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_ARENA_HANDLE * 8)
            asm.cmpRegReg(X86_32Register.EAX, X86_32Register.ECX)
            asm.jcc(X86_32Condition.NE, slowLbl)
        }

        asm.bind(activeLbl)
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_ARENA_BASE_PTR * 8)
        asm.testRegReg(X86_32Register.EAX, X86_32Register.EAX)
        asm.jcc(X86_32Condition.E, missingLbl)
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_ARENA_BYTE_LEN * 8 + 4)
        asm.testRegReg(X86_32Register.ECX, X86_32Register.ECX)
        asm.jcc(X86_32Condition.NE, oobLbl)

        loadInt32Operand(blockId, pos, X86_32Register.EDX, instr.srcB, instr.line)
        asm.testRegReg(X86_32Register.EDX, X86_32Register.EDX)
        asm.jcc(X86_32Condition.L, oobLbl)
        scaleOffsetInEdx(effectiveScale)
        if (instr.srcA >= 0 && isIntClass(instr.srcA)) {
            loadInt32(X86_32Register.ECX, instr.srcA)
            asm.testRegReg(X86_32Register.ECX, X86_32Register.ECX)
            asm.jcc(X86_32Condition.L, oobLbl)
            asm.addRegReg(X86_32Register.EDX, X86_32Register.ECX)
            asm.jcc(X86_32Condition.B, oobLbl)
        }
        asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_ARENA_BYTE_LEN * 8)
        asm.cmpRegImm32(X86_32Register.ECX, width)
        asm.jcc(X86_32Condition.B, oobLbl)
        asm.subRegImm32(X86_32Register.ECX, width)
        asm.cmpRegReg(X86_32Register.EDX, X86_32Register.ECX)
        asm.jcc(X86_32Condition.A, oobLbl)

        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_ARENA_BASE_PTR * 8)
        asm.addRegReg(X86_32Register.EAX, X86_32Register.EDX)
        asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_32Register.EAX)

        when (memKind) {
            NativeFrameLayout.MEM_KIND_F64 -> {
                loadFpOperand(blockId, pos, X86_32XmmRegister.XMM0, instr.srcC, instr.line)
                asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
                asm.movsdStoreDisp(X86_32Register.EAX, 0, X86_32XmmRegister.XMM0)
            }
            NativeFrameLayout.MEM_KIND_I32 -> {
                loadInt32Operand(blockId, pos, X86_32Register.ECX, instr.srcC, instr.line)
                asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
                asm.movStoreDisp(X86_32Register.EAX, 0, X86_32Register.ECX)
            }
            NativeFrameLayout.MEM_KIND_I64 -> {
                loadInt64Operand(blockId, pos, X86_32Register.ECX, X86_32Register.EDX, instr.srcC, instr.line)
                asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
                asm.movStoreDisp(X86_32Register.EAX, 0, X86_32Register.ECX)
                asm.movStoreDisp(X86_32Register.EAX, 4, X86_32Register.EDX)
            }
            NativeFrameLayout.MEM_KIND_U8 -> {
                loadInt32Operand(blockId, pos, X86_32Register.ECX, instr.srcC, instr.line)
                asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
                asm.xorRegReg(X86_32Register.EDX, X86_32Register.EDX)
                asm.movStoreByteIndexed(X86_32Register.EAX, X86_32Register.EDX, X86_32Register.ECX, scaleShift = 0)
            }
        }
        asm.jmp(doneLbl)

        asm.bind(missingLbl)
        emitTrampolineCall(
            blockId, pos, NativeFrameLayout.FN_THROW_MEM_OOB,
            listOf(ArgValue.FramePtr, ArgValue.Imm64(0L), ArgValue.Imm64(0L), ArgValue.Imm(1L)), line = instr.line
        )
        asm.jmp(doneLbl)

        asm.bind(oobLbl)
        emitTrampolineCall(
            blockId, pos, NativeFrameLayout.FN_THROW_MEM_OOB,
            listOf(ArgValue.FramePtr, ArgValue.Imm64(-1L), ArgValue.Imm64(0L), ArgValue.Imm(0L)), line = instr.line
        )
        if (slowLbl != null) {
            asm.jmp(doneLbl)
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

    private fun scaleOffsetInEdx(effectiveScale: Int) {
        when (effectiveScale) {
            1 -> Unit
            2 -> asm.shlImm(X86_32Register.EDX, 1)
            4 -> asm.shlImm(X86_32Register.EDX, 2)
            8 -> asm.shlImm(X86_32Register.EDX, 3)
            else -> {
                asm.movImm32(X86_32Register.ECX, effectiveScale)
                asm.imulRegReg(X86_32Register.EDX, X86_32Register.ECX)
            }
        }
    }

    private fun emitMemLen(blockId: Int, pos: Int, instr: DynamoInstruction) {
        val scale = DynamoMemoryFlags.byteScale(instr.immLong)
        val doneLbl = asm.createLabel("mem_len_done")
        val activeLbl = asm.createLabel("mem_len_active")
        val slowLbl = asm.createLabel("mem_len_slow")

        if (instr.srcA >= 0 && isObjClass(instr.srcA)) {
            asm.movLoadDisp(X86_32Register.EAX, frameReg, frameSlotOffset(instr.srcA))
            asm.testRegReg(X86_32Register.EAX, X86_32Register.EAX)
            asm.jcc(X86_32Condition.E, activeLbl)
            asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_ARENA_BASE_PTR * 8)
            asm.cmpRegReg(X86_32Register.EAX, X86_32Register.ECX)
            asm.jcc(X86_32Condition.E, activeLbl)
            asm.movLoadDisp(X86_32Register.ECX, frameReg, NativeFrameLayout.SLOT_ARENA_HANDLE * 8)
            asm.cmpRegReg(X86_32Register.EAX, X86_32Register.ECX)
            asm.jcc(X86_32Condition.NE, slowLbl)
        }

        asm.bind(activeLbl)
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_ARENA_BASE_PTR * 8)
        asm.testRegReg(X86_32Register.EAX, X86_32Register.EAX)
        asm.jcc(X86_32Condition.E, slowLbl)
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_ARENA_BYTE_LEN * 8)
        asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_ARENA_BYTE_LEN * 8 + 4)
        when {
            scale <= 1 -> Unit
            scale == 2 -> {
                asm.movImm32(X86_32Register.ECX, 1)
                asm.shrdCl(X86_32Register.EAX, X86_32Register.EDX)
                asm.shrImm(X86_32Register.EDX, 1)
            }
            scale == 4 -> {
                asm.movImm32(X86_32Register.ECX, 2)
                asm.shrdCl(X86_32Register.EAX, X86_32Register.EDX)
                asm.shrImm(X86_32Register.EDX, 2)
            }
            scale == 8 -> {
                asm.movImm32(X86_32Register.ECX, 3)
                asm.shrdCl(X86_32Register.EAX, X86_32Register.EDX)
                asm.shrImm(X86_32Register.EDX, 3)
            }
            else -> asm.jmp(slowLbl)
        }
        storeInt64Result(blockId, pos, instr.dst, X86_32Register.EAX, X86_32Register.EDX, instr.line)
        asm.jmp(doneLbl)

        asm.bind(slowLbl)
        emitTrampolineCall(
            blockId, pos, NativeFrameLayout.FN_MEM_LEN,
            listOf(ArgValue.FramePtr, ArgValue.Imm(instr.srcA.toLong()), ArgValue.Imm64(instr.immLong)),
            line = instr.line, skipReloadReg = instr.dst, preserveReturnInTempSlot = true,
            inputRegsReadByTrampoline = if (instr.srcA >= 0) intArrayOf(instr.srcA) else IntArray(0)
        )
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
        storeInt64Result(blockId, pos, instr.dst, X86_32Register.EAX, X86_32Register.EDX, instr.line)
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
                asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
                storeInt64Result(blockId, pos, instr.dst, X86_32Register.EAX, X86_32Register.EDX, instr.line)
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
                    loadInt64(X86_32Register.EAX, X86_32Register.EDX, instr.srcA)
                    asm.orRegReg(X86_32Register.EAX, X86_32Register.EDX)
                } else {
                    loadInt32(X86_32Register.EAX, instr.srcA)
                    asm.testRegReg(X86_32Register.EAX, X86_32Register.EAX)
                }
                asm.jcc(if (jumpIfTrue) X86_32Condition.NE else X86_32Condition.E, trueBounce)
                asm.jmp(falseBounce)
            }
            isFpClass(instr.srcA) -> {
                loadFp(X86_32XmmRegister.XMM0, instr.srcA)
                asm.xorpd(X86_32XmmRegister.XMM1, X86_32XmmRegister.XMM1)
                asm.ucomisd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM1)
                if (jumpIfTrue) {
                    asm.jcc(X86_32Condition.P, falseBounce)
                    asm.jcc(X86_32Condition.NE, trueBounce)
                } else {
                    asm.jcc(X86_32Condition.P, trueBounce)
                    asm.jcc(X86_32Condition.E, trueBounce)
                }
                asm.jmp(falseBounce)
            }
            else -> {
                emitTrampolineCall(
                    blockId, pos, NativeFrameLayout.FN_IS_TRUTHY,
                    listOf(ArgValue.FramePtr, ArgValue.Imm(instr.srcA.toLong())),
                    line = instr.line, preserveReturnInTempSlot = true, inputRegsReadByTrampoline = intArrayOf(instr.srcA)
                )
                asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
                asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)
                asm.orRegReg(X86_32Register.EAX, X86_32Register.EDX)
                asm.jcc(if (jumpIfTrue) X86_32Condition.NE else X86_32Condition.E, trueBounce)
                asm.jmp(falseBounce)
            }
        }
        asm.bind(trueBounce)
        emitJumpToBlock(blockId, pos, trueBlock, instr.line)
        asm.bind(falseBounce)
        emitJumpToBlock(blockId, pos, falseBlock, instr.line)
    }

    private fun convertI64PairToXmm0(lo: X86_32Register, hi: X86_32Register) {
        if (lo != X86_32Register.EAX) asm.movRegReg(X86_32Register.EAX, lo)
        if (hi != X86_32Register.EDX) asm.movRegReg(X86_32Register.EDX, hi)
        asm.cvtsi2sd(X86_32XmmRegister.XMM0, X86_32Register.EDX)
        loadXmmImm64(X86_32XmmRegister.XMM1, 4294967296.0.toRawBits())
        asm.mulsd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM1)

        asm.xorRegImm32(X86_32Register.EAX, Int.MIN_VALUE)
        asm.cvtsi2sd(X86_32XmmRegister.XMM1, X86_32Register.EAX)
        loadXmmImm64(X86_32XmmRegister.XMM2, 2147483648.0.toRawBits())
        asm.addsd(X86_32XmmRegister.XMM1, X86_32XmmRegister.XMM2)
        asm.addsd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM1)
    }

    private fun convertXmm0ToI64Pair(dstLo: X86_32Register, dstHi: X86_32Register) {
        asm.movqStoreDisp(frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8, X86_32XmmRegister.XMM0)
        asm.movLoadDisp(X86_32Register.EAX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8)
        asm.movLoadDisp(X86_32Register.EDX, frameReg, NativeFrameLayout.SLOT_TEMP_0 * 8 + 4)

        val doneLbl = asm.createLabel("f64i64_done")
        val zeroLbl = asm.createLabel("f64i64_zero")
        val satLbl = asm.createLabel("f64i64_sat")
        val shrLbl = asm.createLabel("f64i64_shr")
        val applySignLbl = asm.createLabel("f64i64_sign")

        // exp = ((EDX ushr 20) & 0x7FF) - 1023 -> ECX
        asm.movRegReg(X86_32Register.ECX, X86_32Register.EDX)
        asm.shrImm(X86_32Register.ECX, 20)
        asm.andRegImm32(X86_32Register.ECX, 0x7FF)
        asm.subRegImm32(X86_32Register.ECX, 1023)

        asm.cmpRegImm32(X86_32Register.ECX, 1024)
        val notNanInf = asm.createLabel("f64i64_not_naninf")
        asm.jcc(X86_32Condition.NE, notNanInf)
        asm.movRegReg(X86_32Register.ECX, X86_32Register.EDX)
        asm.andRegImm32(X86_32Register.ECX, 0x000FFFFF)
        asm.orRegReg(X86_32Register.ECX, X86_32Register.EAX)
        asm.jcc(X86_32Condition.NE, zeroLbl)
        asm.jmp(satLbl)

        asm.bind(notNanInf)
        asm.cmpRegImm32(X86_32Register.ECX, 0)
        asm.jcc(X86_32Condition.L, zeroLbl)
        asm.cmpRegImm32(X86_32Register.ECX, 63)
        asm.jcc(X86_32Condition.GE, satLbl)

        // Save sign in [ESP+0], mantissa in EAX:EDX
        asm.movStoreDisp(X86_32Register.ESP, 0, X86_32Register.EDX)
        asm.andRegImm32(X86_32Register.EDX, 0x000FFFFF)
        asm.orRegImm32(X86_32Register.EDX, 0x00100000)

        asm.subRegImm32(X86_32Register.ECX, 52)
        asm.cmpRegImm32(X86_32Register.ECX, 0)
        asm.jcc(X86_32Condition.E, applySignLbl)
        asm.jcc(X86_32Condition.L, shrLbl)

        // shl by CL (1..10)
        asm.shldCl(X86_32Register.EDX, X86_32Register.EAX)
        asm.shlCl(X86_32Register.EAX)
        asm.jmp(applySignLbl)

        asm.bind(shrLbl)
        asm.negReg(X86_32Register.ECX)
        val ge32Lbl = asm.createLabel("f64i64_shr32")
        asm.cmpRegImm32(X86_32Register.ECX, 32)
        asm.jcc(X86_32Condition.GE, ge32Lbl)
        asm.shrdCl(X86_32Register.EAX, X86_32Register.EDX)
        asm.shrCl(X86_32Register.EDX)
        asm.jmp(applySignLbl)

        asm.bind(ge32Lbl)
        asm.movRegReg(X86_32Register.EAX, X86_32Register.EDX)
        asm.shrCl(X86_32Register.EAX)
        asm.xorRegReg(X86_32Register.EDX, X86_32Register.EDX)

        asm.bind(applySignLbl)
        asm.movLoadDisp(X86_32Register.ECX, X86_32Register.ESP, 0)
        asm.testRegReg(X86_32Register.ECX, X86_32Register.ECX)
        asm.jcc(X86_32Condition.GE, doneLbl)
        asm.negReg(X86_32Register.EAX)
        asm.adcRegImm32(X86_32Register.EDX, 0)
        asm.negReg(X86_32Register.EDX)
        asm.jmp(doneLbl)

        asm.bind(zeroLbl)
        asm.xorRegReg(X86_32Register.EAX, X86_32Register.EAX)
        asm.xorRegReg(X86_32Register.EDX, X86_32Register.EDX)
        asm.jmp(doneLbl)

        asm.bind(satLbl)
        asm.testRegReg(X86_32Register.EDX, X86_32Register.EDX)
        val satPos = asm.createLabel("f64i64_sat_pos")
        asm.jcc(X86_32Condition.GE, satPos)
        asm.xorRegReg(X86_32Register.EAX, X86_32Register.EAX)
        asm.movImm32(X86_32Register.EDX, Int.MIN_VALUE)
        asm.jmp(doneLbl)
        asm.bind(satPos)
        asm.movImm32(X86_32Register.EAX, -1)
        asm.movImm32(X86_32Register.EDX, Int.MAX_VALUE)

        asm.bind(doneLbl)
        if (dstLo != X86_32Register.EAX) asm.movRegReg(dstLo, X86_32Register.EAX)
        if (dstHi != X86_32Register.EDX) asm.movRegReg(dstHi, X86_32Register.EDX)
    }

    private fun cmpToX86Cond(pred: DynamoCmpPredicate): X86_32Condition = when (pred) {
        DynamoCmpPredicate.EQ -> X86_32Condition.E
        DynamoCmpPredicate.NE -> X86_32Condition.NE
        DynamoCmpPredicate.LT -> X86_32Condition.L
        DynamoCmpPredicate.LE -> X86_32Condition.LE
        DynamoCmpPredicate.GT -> X86_32Condition.G
        DynamoCmpPredicate.GE -> X86_32Condition.GE
    }

    private companion object {
        val X86_ALLOC_GPRS = listOf(
            X86_32Register.EBX
        )
        val X86_ALLOC_XMMS = listOf(
            X86_32XmmRegister.XMM3,
            X86_32XmmRegister.XMM4,
            X86_32XmmRegister.XMM5,
            X86_32XmmRegister.XMM6,
            X86_32XmmRegister.XMM7
        )
    }
}

package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoLiveInterval
import com.nexustools.jitdynamo.ir.DynamoLivenessAnalyzer
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoRegisterAllocation
import com.nexustools.jitdynamo.ir.DynamoRegisterClass
import com.nexustools.jitdynamo.ir.DynamoTryRegion
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.jitdynamo.spi.DynamoException

/**
 * Compiles verified & optimized [DynamoFunctionDecl] / [DynamoModule] IR into relocated
 * x86_64 or AArch64 machine code backed by [NativeCodeBuffer], spill-slot-reusing linear-scan
 * register allocation, direct native-to-native `CALL_DIRECT` linkage, and PC-to-frame tables.
 */
class NativeIrCompiler(
    val abi: NativeCallingConvention = NativeArchitecture.defaultAbiFor(NativeArchitecture.currentHost()),
    val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
    val intrinsicRegistry: DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry.DEFAULT,
    val customPasses: List<DynamoIrOptimizationPass> = emptyList()
) {
    private val verifier = DynamoIrVerifier()
    private val pipeline = DynamoOptimizationPipeline(
        level = optimizationLevel,
        intrinsicRegistry = intrinsicRegistry,
        customPasses = customPasses
    )
    private val livenessAnalyzer = DynamoLivenessAnalyzer()

    fun optimizeModule(module: DynamoModule): DynamoModule {
        verifier.verifyModule(module)
        if (optimizationLevel == DynamoOptimizationLevel.O0 && customPasses.isEmpty()) {
            return module
        }
        val optimized = pipeline.optimizeModule(module)
        verifier.verifyModule(optimized)
        return optimized
    }

    fun optimizeFunction(fn: DynamoFunctionDecl, optimizeNested: Boolean = true): DynamoFunctionDecl {
        val stripNested = !optimizeNested && fn.nestedFunctions.isNotEmpty()
        val targetFn = if (stripNested) fn.copy(nestedFunctions = emptyList()) else fn
        verifier.verify(targetFn)
        if (optimizationLevel == DynamoOptimizationLevel.O0 && customPasses.isEmpty()) {
            return fn
        }
        val optimized = pipeline.optimizeFunction(targetFn, optimizeNested = optimizeNested)
        verifier.verify(optimized)
        return if (stripNested) optimized.copy(nestedFunctions = fn.nestedFunctions) else optimized
    }

    fun compileModule(module: DynamoModule): List<NativeCompiledUnit> {
        val optimized = optimizeModule(module)
        val moduleContext = NativeModuleCompileContext(optimized)
        return moduleContext.functions.map { fn ->
            compileOptimized(fn, moduleContext)
        }
    }

    fun compile(fn: DynamoFunctionDecl): NativeCompiledUnit {
        val optimized = optimizeFunction(fn)
        return compileOptimized(optimized, moduleContext = null)
    }

    internal fun compileOptimized(
        optimized: DynamoFunctionDecl,
        moduleContext: NativeModuleCompileContext? = null,
        originalFunction: DynamoFunctionDecl = optimized
    ): NativeCompiledUnit {
        verifier.verify(optimized)
        if (optimized.isGenerator) {
            throw UnsupportedOperationException(
                "NativeIrCompiler cannot compile generator function '${optimized.name}' (${optimized.id})"
            )
        }

        val intervals = livenessAnalyzer.analyze(optimized)
        val architecture = when (abi) {
            is NativeCallingConvention.X86_64Abi -> NativeArchitecture.X86_64
            is NativeCallingConvention.AArch64Abi -> NativeArchitecture.AArch64
        }

        val intPoolSize = when (abi) {
            is NativeCallingConvention.Win64Abi -> WIN64_ALLOC_GPRS.size
            is NativeCallingConvention.SysVAmd64Abi -> SYSV_ALLOC_GPRS.size
            is NativeCallingConvention.AArch64Abi -> ARM64_ALLOC_GPRS.size
        }
        val fpPoolSize = when (abi) {
            is NativeCallingConvention.X86_64Abi -> X64_ALLOC_XMMS.size
            is NativeCallingConvention.AArch64Abi -> ARM64_ALLOC_FPS.size
        }

        val allocResult = NativeSpillSlotAllocator(
            maxIntGprs = intPoolSize,
            maxFpRegs = fpPoolSize
        ).allocate(optimized, intervals)
        val allocation = allocResult.allocation

        val typePoolList = ArrayList<DynamoType>()
        val typePoolMap = LinkedHashMap<DynamoType, Int>()
        fun internType(type: DynamoType): Int = typePoolMap.getOrPut(type) {
            val idx = typePoolList.size
            typePoolList.add(type)
            idx
        }

        var maxArgStaging = 0
        var maxParamIdx = optimized.params.size + optimized.captureNames.size - 1
        val loadParamTypesByIdx = LinkedHashMap<Int, LinkedHashSet<DynamoRegisterClass>>()
        val loadParamFirstType = LinkedHashMap<Int, DynamoType>()

        for (block in optimized.blocks) {
            for (instr in block.instructions) {
                if (instr.argRegs.size > maxArgStaging) {
                    maxArgStaging = instr.argRegs.size
                }
                if (instr.typeArg != null) {
                    internType(instr.typeArg!!)
                }
                if (instr.opcode == DynamoOpcode.DYN_CAST && instr.typeArg == null && instr.dst >= 0) {
                    internType(optimized.registerTypes[instr.dst])
                }
                if (instr.opcode == DynamoOpcode.UNBOX && instr.typeArg == null && instr.dst >= 0) {
                    internType(optimized.registerTypes[instr.dst])
                }
                if (instr.opcode == DynamoOpcode.LOAD_PARAM) {
                    val idx = instr.immLong.toInt()
                    if (idx > maxParamIdx) maxParamIdx = idx
                    val dstType = optimized.registerTypes[instr.dst]
                    loadParamTypesByIdx.getOrPut(idx) { LinkedHashSet() }
                        .add(DynamoRegisterClass.fromType(dstType))
                    loadParamFirstType.putIfAbsentCompat(idx, dstType)
                }
                if (instr.opcode == DynamoOpcode.CALL_DIRECT && moduleContext != null) {
                    val sym = optimized.constantPool.symbols.getOrNull(instr.symbolIndex)
                    val callee = if (sym != null) moduleContext.resolveDirectCallee(sym) else null
                    if (callee != null) {
                        internType(callee.function.returnType)
                        for (pt in callee.paramSlotTypes) {
                            internType(pt)
                        }
                    }
                }
            }
        }

        val paramSlotCount = (maxParamIdx + 1).coerceAtLeast(0)
        val paramSlotTypes = Array(paramSlotCount) { idx ->
            val classes = loadParamTypesByIdx[idx]
            when {
                idx < optimized.params.size -> optimized.params[idx].type
                classes != null && classes.size == 1 -> loadParamFirstType[idx] ?: DynamoType.Dynamic
                else -> DynamoType.Dynamic
            }
        }

        val typePool = typePoolList.toTypedArray()
        val pcTable = ArrayList<NativePcFrameEntry>()
        val machineCode = when (abi) {
            is NativeCallingConvention.X86_64Abi -> X86_64Backend(
                fn = optimized,
                abi = abi,
                allocation = allocation,
                intervals = intervals,
                typePoolMap = typePoolMap,
                paramSlotTypes = paramSlotTypes,
                frameSlotMap = allocResult.frameSlotMap,
                frameRegSlotCount = allocResult.frameRegSlotCount,
                moduleContext = moduleContext,
                pcTable = pcTable
            ).emit()

            is NativeCallingConvention.AArch64Abi -> AArch64Backend(
                fn = optimized,
                abi = abi,
                allocation = allocation,
                intervals = intervals,
                typePoolMap = typePoolMap,
                paramSlotTypes = paramSlotTypes,
                frameSlotMap = allocResult.frameSlotMap,
                frameRegSlotCount = allocResult.frameRegSlotCount,
                moduleContext = moduleContext,
                pcTable = pcTable
            ).emit()
        }

        val calleeSlot = moduleContext?.slotOf(optimized.id) ?: -1
        return NativeCompiledUnit(
            originalFunction = originalFunction,
            compiledFunction = optimized,
            abi = abi,
            architecture = architecture,
            machineCode = machineCode,
            allocation = allocation,
            typePool = typePool,
            paramSlotTypes = paramSlotTypes,
            maxArgStagingSlots = maxArgStaging,
            pcTable = pcTable,
            frameSlotMap = allocResult.frameSlotMap,
            frameRegSlotCount = allocResult.frameRegSlotCount,
            liveObjRegsByBlock = allocResult.liveObjRegsByBlock,
            moduleCalleeSlot = calleeSlot
        )
    }

    private fun <K, V> MutableMap<K, V>.putIfAbsentCompat(key: K, value: V) {
        if (!containsKey(key)) put(key, value)
    }

    private sealed class ArgValue {
        data class Imm(val value: Long) : ArgValue()
        data object FramePtr : ArgValue()
    }

    private abstract class BackendBase(
        protected val fn: DynamoFunctionDecl,
        protected val allocation: DynamoRegisterAllocation,
        intervals: List<DynamoLiveInterval>,
        protected val typePoolMap: Map<DynamoType, Int>,
        protected val paramSlotTypes: Array<DynamoType>,
        protected val frameSlotMap: IntArray,
        protected val frameRegSlotCount: Int,
        protected val moduleContext: NativeModuleCompileContext?,
        protected val pcTable: MutableList<NativePcFrameEntry>
    ) {
        protected val blockStart = IntArray(fn.blocks.size)
        protected val tryCatchBlocks: Set<Int> = fn.tryRegions.mapTo(LinkedHashSet()) { it.catchBlock }
        protected val finallyBlocks: Set<Int> = fn.tryRegions.mapNotNullTo(LinkedHashSet()) {
            if (it.finallyBlock >= 0) it.finallyBlock else null
        }
        protected val hasFinallyRegions: Boolean = finallyBlocks.isNotEmpty()
        protected val regionsByBlock: Array<List<Int>>
        protected val finallyDispatchTargetsByBlock: Array<List<Int>>
        protected val sortedIntervals = intervals
        protected val hasAnyObjRefReg: Boolean
        protected val hasAnyTrampolineOrCall: Boolean
        protected val maxDirectCalleeArgsBytes: Int
        protected val maxDirectCalleeFrameBytes: Int

        init {
            var cursor = 0
            for (b in fn.blocks.indices) {
                blockStart[b] = cursor
                cursor += fn.blocks[b].instructions.size
            }
            val sortedRegions = fn.tryRegions.sortedBy { it.tryEndBlock - it.tryStartBlock }
            regionsByBlock = Array(fn.blocks.size) { b ->
                val list = ArrayList<Int>()
                for (r in sortedRegions) {
                    if (b in r.tryStartBlock..r.tryEndBlock && r.catchBlock !in list) {
                        list.add(r.catchBlock)
                    }
                    if (r.finallyBlock >= 0 &&
                        (b in r.tryStartBlock..r.tryEndBlock || b == r.catchBlock) &&
                        r.finallyBlock !in list
                    ) {
                        list.add(r.finallyBlock)
                    }
                }
                list
            }

            finallyDispatchTargetsByBlock = Array(fn.blocks.size) { b ->
                if (!hasFinallyRegions) {
                    emptyList()
                } else {
                    val targets = LinkedHashSet<Int>()
                    for (r in sortedRegions) {
                        if (r.finallyBlock >= 0) targets.add(r.finallyBlock)
                        if (r.catchBlock >= 0) targets.add(r.catchBlock)
                    }
                    for (blk in fn.blocks) {
                        for (ins in blk.instructions) {
                            for (succ in ins.successorBlocks()) {
                                targets.add(succ)
                            }
                        }
                    }
                    targets.toList().sorted()
                }
            }

            var anyObj = false
            for (r in 0 until fn.registerCount) {
                if (DynamoRegisterClass.fromType(fn.registerTypes[r]) == DynamoRegisterClass.OBJ_REF) {
                    anyObj = true
                    break
                }
            }
            hasAnyObjRefReg = anyObj

            var anyCall = false
            var maxCalleeArgs = 0
            var maxCalleeFrame = 0
            for (blk in fn.blocks) {
                for (ins in blk.instructions) {
                    if (!ins.opcode.isPure() || ins.opcode == DynamoOpcode.STR_CONCAT_N ||
                        ins.opcode == DynamoOpcode.CONST_STR || ins.opcode == DynamoOpcode.CONST_BYTES ||
                        ins.opcode == DynamoOpcode.LOAD_PRECOMPILED_REGEX ||
                        ins.opcode == DynamoOpcode.LOAD_FORMAT_TEMPLATE ||
                        ins.opcode == DynamoOpcode.LOAD_PRECOMPILED_OBJECT
                    ) {
                        anyCall = true
                    }
                    if (ins.opcode == DynamoOpcode.CALL_DIRECT && moduleContext != null) {
                        val sym = fn.constantPool.symbols.getOrNull(ins.symbolIndex)
                        val callee = if (sym != null) moduleContext.resolveDirectCallee(sym) else null
                        if (callee != null) {
                            val argSlots = maxOf(callee.paramSlotTypes.size, ins.argRegs.size, 1)
                            val argsBytes = alignUp16(argSlots * 8)
                            if (argsBytes > maxCalleeArgs) maxCalleeArgs = argsBytes
                            val frameSlots = NativeFrameLayout.HEADER_SLOT_COUNT +
                                callee.frameRegSlotCount + callee.maxArgStagingSlots
                            val frameBytes = alignUp16(frameSlots * 8)
                            if (frameBytes > maxCalleeFrame) maxCalleeFrame = frameBytes
                        }
                    }
                }
            }
            hasAnyTrampolineOrCall = anyCall
            maxDirectCalleeArgsBytes = maxCalleeArgs
            maxDirectCalleeFrameBytes = maxCalleeFrame
        }

        protected fun alignUp16(bytes: Int): Int = ((bytes + 15) / 16) * 16

        protected fun frameSlotOf(vReg: Int): Int = frameSlotMap[vReg]

        protected fun frameSlotOffset(vReg: Int): Int =
            NativeFrameLayout.registerSlotOffsetBytes(frameSlotMap[vReg])

        protected fun argStagingOffset(argIndex: Int): Int =
            NativeFrameLayout.argStagingSlotOffsetBytes(frameRegSlotCount, argIndex)

        protected fun resolveDirectCallee(instr: DynamoInstruction): NativeModuleCompileContext.CalleeDescriptor? {
            val ctx = moduleContext ?: return null
            val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex) ?: return null
            return ctx.resolveDirectCallee(sym)
        }

        protected fun resolveKnownTypeId(typeName: String?): Int {
            val ctx = moduleContext ?: return -1
            return ctx.classHierarchy.resolveTypeId(typeName) ?: -1
        }

        protected fun resolveGuardTypeId(type: DynamoType): Int = when (type) {
            is DynamoType.Ref -> resolveKnownTypeId(type.fqn)
            is DynamoType.GenericRef -> resolveKnownTypeId(type.fqn)
            else -> -1
        }

        protected fun needsFinallyCheckOnBranch(fromBlock: Int, nextBlock: Int): Boolean {
            if (!hasFinallyRegions) return false
            if (fromBlock in finallyBlocks) return true
            for (r in fn.tryRegions) {
                if (r.finallyBlock < 0) continue
                val inTry = fromBlock in r.tryStartBlock..r.tryEndBlock
                val inCatch = fromBlock == r.catchBlock && r.catchBlock != r.finallyBlock
                if (inTry) {
                    if (nextBlock !in r.tryStartBlock..r.tryEndBlock &&
                        nextBlock != r.finallyBlock &&
                        nextBlock != r.catchBlock
                    ) {
                        return true
                    }
                } else if (inCatch) {
                    if (nextBlock != r.finallyBlock && nextBlock != r.catchBlock) {
                        return true
                    }
                }
            }
            return false
        }

        protected fun needsFinallyCheckOnReturn(fromBlock: Int): Boolean {
            if (!hasFinallyRegions) return false
            if (fromBlock in finallyBlocks) return true
            for (r in fn.tryRegions) {
                if (r.finallyBlock < 0) continue
                if (fromBlock in r.tryStartBlock..r.tryEndBlock || fromBlock == r.catchBlock) {
                    return true
                }
            }
            return false
        }

        protected fun liveAllocatedRegsAt(pos: Int): List<Int> {
            val out = ArrayList<Int>()
            for (interval in sortedIntervals) {
                if (interval.startPos <= pos && pos <= interval.endPos) {
                    val reg = interval.virtualReg
                    if (reg in allocation.virtualToPhysical && isAllocatableClass(reg)) {
                        out.add(reg)
                    }
                }
            }
            return out
        }

        protected fun isAllocatableClass(vReg: Int): Boolean {
            val cls = DynamoRegisterClass.fromType(fn.registerTypes[vReg])
            return cls == DynamoRegisterClass.INT_GPR || cls == DynamoRegisterClass.FP_REG
        }

        protected fun isIntClass(vReg: Int): Boolean =
            DynamoRegisterClass.fromType(fn.registerTypes[vReg]) == DynamoRegisterClass.INT_GPR

        protected fun isFpClass(vReg: Int): Boolean =
            DynamoRegisterClass.fromType(fn.registerTypes[vReg]) == DynamoRegisterClass.FP_REG

        protected fun isObjClass(vReg: Int): Boolean =
            DynamoRegisterClass.fromType(fn.registerTypes[vReg]) == DynamoRegisterClass.OBJ_REF

        protected fun resolveIntConst(instr: DynamoInstruction): Long =
            if (instr.constIndex >= 0) fn.constantPool.ints[instr.constIndex] else instr.immLong

        protected fun resolveDoubleConst(instr: DynamoInstruction): Double =
            if (instr.constIndex >= 0) fn.constantPool.doubles[instr.constIndex] else instr.immDouble

        protected fun encodeBoxKind(type: DynamoType?): Int = when (type) {
            null -> NativeFrameLayout.BOX_KIND_NONE
            DynamoType.Bool -> NativeFrameLayout.BOX_KIND_BOOL
            DynamoType.I8 -> NativeFrameLayout.BOX_KIND_I8
            DynamoType.U8 -> NativeFrameLayout.BOX_KIND_U8
            DynamoType.I16 -> NativeFrameLayout.BOX_KIND_I16
            DynamoType.I32 -> NativeFrameLayout.BOX_KIND_I32
            DynamoType.I64 -> NativeFrameLayout.BOX_KIND_I64
            DynamoType.F32 -> NativeFrameLayout.BOX_KIND_F32
            DynamoType.F64 -> NativeFrameLayout.BOX_KIND_F64
            else -> NativeFrameLayout.BOX_KIND_TYPE_POOL_BASE + typePoolMap.getValue(type)
        }

        protected fun returnKindForType(type: DynamoType): Long = when (type) {
            DynamoType.Void -> NativeFrameLayout.RETURN_VOID
            DynamoType.Bool -> NativeFrameLayout.RETURN_BOOL
            DynamoType.I8 -> NativeFrameLayout.RETURN_I8
            DynamoType.U8 -> NativeFrameLayout.RETURN_U8
            DynamoType.I16 -> NativeFrameLayout.RETURN_I16
            DynamoType.I32 -> NativeFrameLayout.RETURN_I32
            DynamoType.I64 -> NativeFrameLayout.RETURN_I64
            DynamoType.F32 -> NativeFrameLayout.RETURN_F32
            DynamoType.F64 -> NativeFrameLayout.RETURN_F64
            else -> NativeFrameLayout.RETURN_OBJ_HANDLE
        }

        protected fun recordPcEntry(pcOffset: Int, blockId: Int, line: Int) {
            pcTable.add(
                NativePcFrameEntry(
                    pcOffset = pcOffset,
                    blockId = blockId,
                    line = line,
                    descriptor = fn.frameDescriptor
                )
            )
        }
    }

    private class X86_64Backend(
        fn: DynamoFunctionDecl,
        private val abi: NativeCallingConvention.X86_64Abi,
        allocation: DynamoRegisterAllocation,
        intervals: List<DynamoLiveInterval>,
        typePoolMap: Map<DynamoType, Int>,
        paramSlotTypes: Array<DynamoType>,
        frameSlotMap: IntArray,
        frameRegSlotCount: Int,
        moduleContext: NativeModuleCompileContext?,
        pcTable: MutableList<NativePcFrameEntry>
    ) : BackendBase(
        fn, allocation, intervals, typePoolMap, paramSlotTypes,
        frameSlotMap, frameRegSlotCount, moduleContext, pcTable
    ) {

        private val asm = X86_64Assembler()
        private val frameReg = X86_64Register.R12
        private val argsReg = X86_64Register.R13

        private val intPool = if (abi is NativeCallingConvention.Win64Abi) WIN64_ALLOC_GPRS else SYSV_ALLOC_GPRS
        private val fpPool = X64_ALLOC_XMMS

        private val blockLabels = Array(fn.blocks.size) { b -> asm.createLabel("bb_${b}_${fn.blocks[b].label}") }
        private val catchPadLabels = HashMap<Int, NativeLabel>()
        private val finallyPadLabels = HashMap<Int, NativeLabel>()
        private val epilogueLabel = asm.createLabel("epilogue")

        private val win64CalleeSavedXmmsToSave: List<X86_64XmmRegister> =
            if (abi is NativeCallingConvention.Win64Abi) {
                val used = HashSet<X86_64XmmRegister>()
                for ((vReg, physIdx) in allocation.virtualToPhysical) {
                    if (isFpClass(vReg)) {
                        val xmm = fpPool[physIdx]
                        if (xmm in abi.calleeSavedXmms) {
                            used.add(xmm)
                        }
                    }
                }
                used.sortedBy { it.code }
            } else {
                emptyList()
            }

        private val pushedCalleeGprs: List<X86_64Register> = run {
            val used = LinkedHashSet<X86_64Register>()
            used.add(frameReg)
            used.add(argsReg)
            for ((vReg, physIdx) in allocation.virtualToPhysical) {
                if (isIntClass(vReg)) {
                    val reg = intPool[physIdx]
                    if (reg in abi.calleeSavedGprs) {
                        used.add(reg)
                    }
                }
            }
            val canonicalOrder = if (abi is NativeCallingConvention.Win64Abi) {
                listOf(
                    X86_64Register.RBX,
                    X86_64Register.RSI,
                    X86_64Register.RDI,
                    X86_64Register.R12,
                    X86_64Register.R13,
                    X86_64Register.R14,
                    X86_64Register.R15
                )
            } else {
                listOf(
                    X86_64Register.RBX,
                    X86_64Register.R12,
                    X86_64Register.R13,
                    X86_64Register.R14,
                    X86_64Register.R15
                )
            }
            canonicalOrder.filter { it in used }
        }

        private val win64FixedCallAreaBytes: Int = if (abi is NativeCallingConvention.Win64Abi &&
            (hasAnyTrampolineOrCall || hasAnyObjRefReg || hasFinallyRegions || maxDirectCalleeFrameBytes > 0 ||
                fn.blocks.any { b ->
                    b.instructions.any {
                        it.opcode == DynamoOpcode.REM_F64 ||
                            it.opcode == DynamoOpcode.BOX ||
                            it.opcode == DynamoOpcode.UNBOX ||
                            it.opcode == DynamoOpcode.DIV_I64 ||
                            it.opcode == DynamoOpcode.REM_I64
                    }
                })
        ) 48 else 0

        private val win64XmmSaveBaseOffset = win64FixedCallAreaBytes
        private val win64XmmSaveBytes = if (abi is NativeCallingConvention.Win64Abi) {
            alignUp16(win64CalleeSavedXmmsToSave.size * 8)
        } else 0
        private val calleeArgsOffset = win64FixedCallAreaBytes + win64XmmSaveBytes
        private val calleeFrameOffset = calleeArgsOffset + maxDirectCalleeArgsBytes
        private val stackAlignmentPad = if (pushedCalleeGprs.size % 2 == 1) 8 else 0
        private val stackReserveBytes = calleeFrameOffset + maxDirectCalleeFrameBytes + stackAlignmentPad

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
                asm.xorRegReg(X86_64Register.RAX, X86_64Register.RAX)
                asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_EXC_FLAG * 8, X86_64Register.RAX)
                reloadLiveRegs(liveAllocatedRegsAt(blockStart[catchBlock]))
                asm.jmp(blockLabels[catchBlock])
            }
            for (finBlock in finallyBlocks.sorted()) {
                val padLabel = finallyPadLabels[finBlock] ?: continue
                asm.bind(padLabel)
                asm.xorRegReg(X86_64Register.RAX, X86_64Register.RAX)
                asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_EXC_FLAG * 8, X86_64Register.RAX)
                reloadLiveRegs(liveAllocatedRegsAt(blockStart[finBlock]))
                asm.jmp(blockLabels[finBlock])
            }

            asm.bind(epilogueLabel)
            emitEpilogue()
            return asm.toByteArray()
        }

        private fun emitPrologue() {
            asm.push(X86_64Register.RBP)
            asm.movRegReg(X86_64Register.RBP, X86_64Register.RSP)
            for (reg in pushedCalleeGprs) {
                asm.push(reg)
            }
            // Probe stack pages on Windows if frame reserve >= 4096 bytes.
            if (stackReserveBytes > 0) {
                if (abi is NativeCallingConvention.Win64Abi && stackReserveBytes >= 4096) {
                    var remaining = stackReserveBytes
                    while (remaining >= 4096) {
                        asm.subRegImm32(X86_64Register.RSP, 4096)
                        asm.movStoreDisp(X86_64Register.RSP, 0, X86_64Register.R11)
                        remaining -= 4096
                    }
                    if (remaining > 0) {
                        asm.subRegImm32(X86_64Register.RSP, remaining)
                        asm.movStoreDisp(X86_64Register.RSP, 0, X86_64Register.R11)
                    }
                } else {
                    asm.subRegImm32(X86_64Register.RSP, stackReserveBytes)
                }
            }
            for ((idx, xmm) in win64CalleeSavedXmmsToSave.withIndex()) {
                asm.movsdStoreDisp(X86_64Register.RSP, win64XmmSaveBaseOffset + idx * 8, xmm)
            }
            asm.movRegReg(frameReg, abi.argGprs[0])
            asm.movRegReg(argsReg, abi.argGprs[1])
        }

        private fun emitEpilogue() {
            for ((idx, xmm) in win64CalleeSavedXmmsToSave.withIndex()) {
                asm.movsdLoadDisp(xmm, X86_64Register.RSP, win64XmmSaveBaseOffset + idx * 8)
            }
            if (stackReserveBytes > 0) {
                asm.addRegImm32(X86_64Register.RSP, stackReserveBytes)
            }
            for (reg in pushedCalleeGprs.asReversed()) {
                asm.pop(reg)
            }
            asm.pop(X86_64Register.RBP)
            asm.ret()
        }

        private fun physIntOrNull(vReg: Int): X86_64Register? {
            if (!isIntClass(vReg)) return null
            val phys = allocation.virtualToPhysical[vReg] ?: return null
            return intPool[phys]
        }

        private fun physFpOrNull(vReg: Int): X86_64XmmRegister? {
            if (!isFpClass(vReg)) return null
            val phys = allocation.virtualToPhysical[vReg] ?: return null
            return fpPool[phys]
        }

        private fun isCallerSavedReg(vReg: Int): Boolean {
            val intPhys = physIntOrNull(vReg)
            if (intPhys != null) return intPhys in abi.callerSavedGprs
            val fpPhys = physFpOrNull(vReg)
            if (fpPhys != null) return fpPhys in abi.callerSavedXmms
            return false
        }

        private fun loadInt(dst: X86_64Register, vReg: Int) {
            val phys = physIntOrNull(vReg)
            if (phys != null) {
                if (phys != dst) asm.movRegReg(dst, phys)
            } else {
                asm.movLoadDisp(dst, frameReg, frameSlotOffset(vReg))
            }
        }

        private fun storeInt(vReg: Int, src: X86_64Register) {
            normalizeIntInGpr(fn.registerTypes[vReg], src)
            val phys = physIntOrNull(vReg)
            if (phys != null) {
                if (phys != src) asm.movRegReg(phys, src)
            } else {
                asm.movStoreDisp(frameReg, frameSlotOffset(vReg), src)
            }
        }

        private fun normalizeIntInGpr(type: DynamoType, reg: X86_64Register) {
            when (type) {
                DynamoType.Bool -> {
                    asm.testRegReg(reg, reg)
                    asm.setcc(X86_64Condition.NZ, reg)
                    asm.movzxByteToReg(reg, reg)
                }
                DynamoType.I8 -> asm.movsxByteToReg(reg, reg)
                DynamoType.U8 -> asm.andRegImm32(reg, 0xFF)
                DynamoType.I16 -> asm.movsxWordToReg(reg, reg)
                DynamoType.I32 -> asm.movsxd(reg, reg)
                else -> Unit
            }
        }

        private fun loadFp(dst: X86_64XmmRegister, vReg: Int) {
            val phys = physFpOrNull(vReg)
            if (phys != null) {
                if (phys != dst) asm.movsdRegReg(dst, phys)
            } else {
                asm.movsdLoadDisp(dst, frameReg, frameSlotOffset(vReg))
            }
        }

        private fun storeFp(vReg: Int, src: X86_64XmmRegister) {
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

        private fun loadFrameRaw(dst: X86_64Register, vReg: Int) {
            asm.movLoadDisp(dst, frameReg, frameSlotOffset(vReg))
        }

        private fun storeFrameRaw(vReg: Int, src: X86_64Register) {
            asm.movStoreDisp(frameReg, frameSlotOffset(vReg), src)
        }

        private fun flushRegList(regs: Collection<Int>) {
            for (vReg in regs) {
                val intPhys = physIntOrNull(vReg)
                if (intPhys != null) {
                    asm.movStoreDisp(frameReg, frameSlotOffset(vReg), intPhys)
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
                val intPhys = physIntOrNull(vReg)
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
                asm.movStoreImm32Disp(frameReg, argStagingOffset(i), argRegs[i])
            }
        }

        private fun emitRecordPcAndBlock(blockId: Int, line: Int) {
            val pcOffset = asm.buffer.size
            recordPcEntry(pcOffset, blockId, line)
            asm.movStoreImm32Disp(frameReg, NativeFrameLayout.SLOT_CUR_PC * 8, pcOffset)
            if (fn.tryRegions.isNotEmpty()) {
                asm.movStoreImm32Disp(frameReg, NativeFrameLayout.SLOT_CUR_BLOCK * 8, blockId)
            }
        }

        private fun emitTrampolineCall(
            blockId: Int,
            pos: Int,
            tableIndex: Int,
            args: List<ArgValue>,
            line: Int = -1,
            skipReloadReg: Int = -1,
            preserveReturnInR10: Boolean = false,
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
                flushRegList(toFlush)
            }

            if (!noThrow) {
                emitRecordPcAndBlock(blockId, line)
            }

            emitSetAbiCallArgs(args)
            asm.movLoadDisp(X86_64Register.R11, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
            asm.movLoadDisp(X86_64Register.R11, X86_64Register.R11, tableIndex * 8)
            asm.callReg(X86_64Register.R11)

            if (preserveReturnInR10) {
                asm.movRegReg(X86_64Register.R10, X86_64Register.RAX)
            }

            if (!noThrow) {
                emitExceptionCheck(blockId)
            }

            // Reload caller-saved live regs + dst if written to frame by trampoline.
            reloadLiveRegs(liveRegs, skipReg = skipReloadReg, callerSavedOnly = true)
            if (dstWrittenByTrampoline >= 0 && dstWrittenByTrampoline != skipReloadReg &&
                dstWrittenByTrampoline in allocation.virtualToPhysical &&
                !isCallerSavedReg(dstWrittenByTrampoline)
            ) {
                val intPhys = physIntOrNull(dstWrittenByTrampoline)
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

        private fun emitSetAbiCallArgs(args: List<ArgValue>) {
            require(args.size <= 6) { "Trampoline calls support at most 6 arguments (got ${args.size})" }
            for (i in args.indices) {
                val arg = args[i]
                if (i < abi.argGprs.size) {
                    val reg = abi.argGprs[i]
                    when (arg) {
                        ArgValue.FramePtr -> asm.movRegReg(reg, frameReg)
                        is ArgValue.Imm -> emitMovImmAuto(reg, arg.value)
                    }
                } else {
                    val stackDisp = abi.shadowSpaceBytes + (i - abi.argGprs.size) * 8
                    when (arg) {
                        ArgValue.FramePtr -> asm.movStoreDisp(X86_64Register.RSP, stackDisp, frameReg)
                        is ArgValue.Imm -> {
                            emitMovImmAuto(X86_64Register.R10, arg.value)
                            asm.movStoreDisp(X86_64Register.RSP, stackDisp, X86_64Register.R10)
                        }
                    }
                }
            }
        }

        private fun emitMovImmAuto(dst: X86_64Register, value: Long) {
            if (value == 0L) {
                asm.xorRegReg(dst, dst)
            } else if (value in 0L..Int.MAX_VALUE.toLong()) {
                asm.movImm32(dst, value.toInt())
            } else {
                asm.movImm64(dst, value)
            }
        }

        private fun emitExceptionCheck(blockId: Int) {
            val noExc = asm.createLabel("no_exc")
            asm.movLoadDisp(X86_64Register.R11, frameReg, NativeFrameLayout.SLOT_EXC_FLAG * 8)
            asm.testRegReg(X86_64Register.R11, X86_64Register.R11)
            asm.jcc(X86_64Condition.Z, noExc)

            val candidateTargets = regionsByBlock[blockId]
            if (candidateTargets.isEmpty()) {
                asm.jmp(epilogueLabel)
            } else {
                asm.movLoadDisp(X86_64Register.R11, frameReg, NativeFrameLayout.SLOT_CATCH_BLOCK * 8)
                for (target in candidateTargets) {
                    val pad = catchPadLabels[target] ?: finallyPadLabels[target] ?: continue
                    asm.cmpRegImm32(X86_64Register.R11, target)
                    asm.jcc(X86_64Condition.E, pad)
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
                emitSetAbiCallArgs(
                    listOf(
                        ArgValue.FramePtr,
                        ArgValue.Imm(fromBlock.toLong()),
                        ArgValue.Imm(targetBlock.toLong())
                    )
                )
                asm.movLoadDisp(X86_64Register.R11, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
                asm.movLoadDisp(X86_64Register.R11, X86_64Register.R11, NativeFrameLayout.FN_FINALLY_BRANCH * 8)
                asm.callReg(X86_64Register.R11)
                // Check if pending return / uncaught rethrow completed (RAX == -1).
                asm.cmpRegImm32(X86_64Register.RAX, -1)
                val notDone = asm.createLabel("fin_not_done")
                asm.jcc(X86_64Condition.NE, notDone)
                asm.movLoadDisp(X86_64Register.RAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
                asm.jmp(epilogueLabel)
                asm.bind(notDone)
                asm.movRegReg(X86_64Register.R10, X86_64Register.RAX)
                for (cand in finallyDispatchTargetsByBlock[fromBlock]) {
                    val nextLbl = asm.createLabel("fin_next_$cand")
                    asm.cmpRegImm32(X86_64Register.R10, cand)
                    asm.jcc(X86_64Condition.NE, nextLbl)
                    reloadLiveRegs(liveAllocatedRegsAt(blockStart[cand]))
                    asm.jmp(blockLabels[cand])
                    asm.bind(nextLbl)
                }
                asm.jmp(blockLabels[targetBlock])
                return
            }

            // Back-edge handle-watermark reset when jumping backward in a function that may intern handles.
            if (targetBlock <= fromBlock && (hasAnyObjRefReg || hasAnyTrampolineOrCall)) {
                val skipReset = asm.createLabel("skip_handle_reset")
                asm.movLoadDisp(X86_64Register.R10, frameReg, NativeFrameLayout.SLOT_HANDLE_COUNT_PTR * 8)
                asm.testRegReg(X86_64Register.R10, X86_64Register.R10)
                asm.jcc(X86_64Condition.Z, skipReset)
                asm.movLoadDisp(X86_64Register.R10, X86_64Register.R10, 0)
                asm.movLoadDisp(X86_64Register.R11, frameReg, NativeFrameLayout.SLOT_HANDLE_LIMIT * 8)
                asm.cmpRegReg(X86_64Register.R10, X86_64Register.R11)
                asm.jcc(X86_64Condition.LE, skipReset)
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
                    val raw = resolveIntConst(instr).toInt().toLong()
                    if (isIntClass(instr.dst)) {
                        emitMovImmAuto(X86_64Register.RAX, raw)
                        storeInt(instr.dst, X86_64Register.RAX)
                    } else if (isFpClass(instr.dst)) {
                        emitMovImmAuto(X86_64Register.RAX, raw.toDouble().toRawBits())
                        asm.movqGprToXmm(X86_64XmmRegister.XMM0, X86_64Register.RAX)
                        storeFp(instr.dst, X86_64XmmRegister.XMM0)
                    } else {
                        emitTrampolineCall(
                            blockId, pos, NativeFrameLayout.FN_BOX,
                            listOf(
                                ArgValue.FramePtr,
                                ArgValue.Imm(NativeFrameLayout.BOX_KIND_I32.toLong()),
                                ArgValue.Imm(raw),
                                ArgValue.Imm(instr.dst.toLong())
                            ),
                            noThrow = true
                        )
                    }
                }

                DynamoOpcode.CONST_I64 -> {
                    val raw = resolveIntConst(instr)
                    if (isIntClass(instr.dst)) {
                        emitMovImmAuto(X86_64Register.RAX, raw)
                        storeInt(instr.dst, X86_64Register.RAX)
                    } else if (isFpClass(instr.dst)) {
                        emitMovImmAuto(X86_64Register.RAX, raw.toDouble().toRawBits())
                        asm.movqGprToXmm(X86_64XmmRegister.XMM0, X86_64Register.RAX)
                        storeFp(instr.dst, X86_64XmmRegister.XMM0)
                    } else {
                        emitTrampolineCall(
                            blockId, pos, NativeFrameLayout.FN_BOX,
                            listOf(
                                ArgValue.FramePtr,
                                ArgValue.Imm(NativeFrameLayout.BOX_KIND_I64.toLong()),
                                ArgValue.Imm(raw),
                                ArgValue.Imm(instr.dst.toLong())
                            ),
                            noThrow = true
                        )
                    }
                }

                DynamoOpcode.CONST_F64 -> {
                    val bits = resolveDoubleConst(instr).toRawBits()
                    if (isFpClass(instr.dst)) {
                        emitMovImmAuto(X86_64Register.RAX, bits)
                        asm.movqGprToXmm(X86_64XmmRegister.XMM0, X86_64Register.RAX)
                        storeFp(instr.dst, X86_64XmmRegister.XMM0)
                    } else if (isIntClass(instr.dst)) {
                        emitMovImmAuto(X86_64Register.RAX, Double.fromBits(bits).toLong())
                        storeInt(instr.dst, X86_64Register.RAX)
                    } else {
                        emitTrampolineCall(
                            blockId, pos, NativeFrameLayout.FN_BOX,
                            listOf(
                                ArgValue.FramePtr,
                                ArgValue.Imm(NativeFrameLayout.BOX_KIND_F64.toLong()),
                                ArgValue.Imm(bits),
                                ArgValue.Imm(instr.dst.toLong())
                            ),
                            noThrow = true
                        )
                    }
                }

                DynamoOpcode.CONST_BOOL -> {
                    val raw = if (instr.immBool) 1L else 0L
                    if (isIntClass(instr.dst)) {
                        emitMovImmAuto(X86_64Register.RAX, raw)
                        storeInt(instr.dst, X86_64Register.RAX)
                    } else if (isFpClass(instr.dst)) {
                        emitMovImmAuto(X86_64Register.RAX, (if (instr.immBool) 1.0 else 0.0).toRawBits())
                        asm.movqGprToXmm(X86_64XmmRegister.XMM0, X86_64Register.RAX)
                        storeFp(instr.dst, X86_64XmmRegister.XMM0)
                    } else {
                        emitTrampolineCall(
                            blockId, pos, NativeFrameLayout.FN_BOX,
                            listOf(
                                ArgValue.FramePtr,
                                ArgValue.Imm(NativeFrameLayout.BOX_KIND_BOOL.toLong()),
                                ArgValue.Imm(raw),
                                ArgValue.Imm(instr.dst.toLong())
                            ),
                            noThrow = true
                        )
                    }
                }

                DynamoOpcode.CONST_STR -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CONST_STR,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.constIndex.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        noThrow = true,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.CONST_BYTES -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CONST_BYTES,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.constIndex.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        noThrow = true,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.LOAD_PRECOMPILED_REGEX -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_LOAD_PRECOMPILED_REGEX,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.constIndex.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.LOAD_FORMAT_TEMPLATE -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_LOAD_FORMAT_TEMPLATE,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.constIndex.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.LOAD_PRECOMPILED_OBJECT -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_LOAD_PRECOMPILED_OBJECT,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.constIndex.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.CONST_NULL -> {
                    when {
                        isObjClass(instr.dst) -> {
                            asm.xorRegReg(X86_64Register.RAX, X86_64Register.RAX)
                            storeFrameRaw(instr.dst, X86_64Register.RAX)
                        }
                        isIntClass(instr.dst) -> {
                            asm.xorRegReg(X86_64Register.RAX, X86_64Register.RAX)
                            storeInt(instr.dst, X86_64Register.RAX)
                        }
                        else -> {
                            asm.xorRegReg(X86_64Register.RAX, X86_64Register.RAX)
                            asm.movqGprToXmm(X86_64XmmRegister.XMM0, X86_64Register.RAX)
                            storeFp(instr.dst, X86_64XmmRegister.XMM0)
                        }
                    }
                }

                DynamoOpcode.LOAD_PARAM -> {
                    val idx = instr.immLong.toInt()
                    val argDisp = idx * 8
                    val slotType = paramSlotTypes.getOrElse(idx) { DynamoType.Dynamic }
                    val slotCls = DynamoRegisterClass.fromType(slotType)
                    val dstCls = DynamoRegisterClass.fromType(fn.registerTypes[instr.dst])
                    if (slotCls == dstCls) {
                        when (dstCls) {
                            DynamoRegisterClass.INT_GPR -> {
                                val phys = physIntOrNull(instr.dst)
                                if (phys != null) {
                                    asm.movLoadDisp(phys, argsReg, argDisp)
                                    normalizeIntInGpr(fn.registerTypes[instr.dst], phys)
                                } else {
                                    asm.movLoadDisp(X86_64Register.RAX, argsReg, argDisp)
                                    storeInt(instr.dst, X86_64Register.RAX)
                                }
                            }
                            DynamoRegisterClass.FP_REG -> {
                                val phys = physFpOrNull(instr.dst)
                                if (phys != null && fn.registerTypes[instr.dst] != DynamoType.F32) {
                                    asm.movsdLoadDisp(phys, argsReg, argDisp)
                                } else {
                                    asm.movsdLoadDisp(X86_64XmmRegister.XMM0, argsReg, argDisp)
                                    storeFp(instr.dst, X86_64XmmRegister.XMM0)
                                }
                            }
                            DynamoRegisterClass.OBJ_REF -> {
                                asm.movLoadDisp(X86_64Register.RAX, argsReg, argDisp)
                                storeFrameRaw(instr.dst, X86_64Register.RAX)
                            }
                        }
                    } else {
                        asm.movLoadDisp(X86_64Register.RAX, argsReg, argDisp)
                        storeFrameRaw(instr.dst, X86_64Register.RAX)
                    }
                }

                DynamoOpcode.LOAD_THIS -> {
                    asm.movLoadDisp(X86_64Register.RAX, frameReg, NativeFrameLayout.SLOT_RECEIVER_HANDLE * 8)
                    if (isObjClass(instr.dst)) {
                        storeFrameRaw(instr.dst, X86_64Register.RAX)
                    } else if (isIntClass(instr.dst)) {
                        storeInt(instr.dst, X86_64Register.RAX)
                    } else {
                        asm.movqGprToXmm(X86_64XmmRegister.XMM0, X86_64Register.RAX)
                        storeFp(instr.dst, X86_64XmmRegister.XMM0)
                    }
                }

                DynamoOpcode.ADD_I64 -> emitBinaryI64Direct(blockId, pos, instr, commutative = true) { d, s -> asm.addRegReg(d, s) }
                DynamoOpcode.SUB_I64 -> emitBinaryI64Direct(blockId, pos, instr, commutative = false) { d, s -> asm.subRegReg(d, s) }
                DynamoOpcode.MUL_I64 -> emitBinaryI64Direct(blockId, pos, instr, commutative = true) { d, s -> asm.imulRegReg(d, s) }
                DynamoOpcode.AND_I64 -> emitBinaryI64Direct(blockId, pos, instr, commutative = true) { d, s -> asm.andRegReg(d, s) }
                DynamoOpcode.OR_I64 -> emitBinaryI64Direct(blockId, pos, instr, commutative = true) { d, s -> asm.orRegReg(d, s) }
                DynamoOpcode.XOR_I64 -> emitBinaryI64Direct(blockId, pos, instr, commutative = true) { d, s -> asm.xorRegReg(d, s) }
                DynamoOpcode.SHL_I64 -> emitShiftI64Direct(blockId, pos, instr) { r -> asm.shlCl(r) }
                DynamoOpcode.SHR_I64 -> emitShiftI64Direct(blockId, pos, instr) { r -> asm.sarCl(r) }
                DynamoOpcode.USHR_I64 -> emitShiftI64Direct(blockId, pos, instr) { r -> asm.shrCl(r) }

                DynamoOpcode.DIV_I64, DynamoOpcode.REM_I64 -> emitDivRemI64(blockId, pos, instr)

                DynamoOpcode.NEG_I64 -> {
                    val physD = physIntOrNull(instr.dst)
                    val physA = physIntOrNull(instr.srcA)
                    if (physD != null && isIntClass(instr.srcA)) {
                        if (physA != physD) loadInt(physD, instr.srcA)
                        asm.negReg(physD)
                        normalizeIntInGpr(fn.registerTypes[instr.dst], physD)
                    } else {
                        loadIntOperand(blockId, pos, X86_64Register.RAX, instr.srcA, instr.line)
                        asm.negReg(X86_64Register.RAX)
                        storeIntResult(blockId, pos, instr.dst, X86_64Register.RAX, instr.line)
                    }
                }

                DynamoOpcode.CMP_I64 -> {
                    val physA = physIntOrNull(instr.srcA)
                    val physB = physIntOrNull(instr.srcB)
                    if (physA != null && physB != null) {
                        asm.cmpRegReg(physA, physB)
                    } else {
                        loadIntOperand(blockId, pos, X86_64Register.RAX, instr.srcA, instr.line)
                        if (!isIntClass(instr.srcB)) {
                            asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_64Register.RAX)
                            loadIntOperand(blockId, pos, X86_64Register.RCX, instr.srcB, instr.line)
                            asm.movLoadDisp(X86_64Register.RAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
                        } else {
                            loadInt(X86_64Register.RCX, instr.srcB)
                        }
                        asm.cmpRegReg(X86_64Register.RAX, X86_64Register.RCX)
                    }
                    val physD = physIntOrNull(instr.dst)
                    val targetReg = physD ?: X86_64Register.RAX
                    asm.setcc(cmpToX64IntCond(instr.predicate), targetReg)
                    asm.movzxByteToReg(targetReg, targetReg)
                    if (physD == null) {
                        storeIntResult(blockId, pos, instr.dst, X86_64Register.RAX, instr.line)
                    }
                }

                DynamoOpcode.ADD_F64 -> emitBinaryF64Direct(blockId, pos, instr, commutative = true) { d, s -> asm.addsd(d, s) }
                DynamoOpcode.SUB_F64 -> emitBinaryF64Direct(blockId, pos, instr, commutative = false) { d, s -> asm.subsd(d, s) }
                DynamoOpcode.MUL_F64 -> emitBinaryF64Direct(blockId, pos, instr, commutative = true) { d, s -> asm.mulsd(d, s) }
                DynamoOpcode.DIV_F64 -> emitBinaryF64Direct(blockId, pos, instr, commutative = false) { d, s -> asm.divsd(d, s) }

                DynamoOpcode.REM_F64 -> {
                    loadFpOperand(blockId, pos, X86_64XmmRegister.XMM0, instr.srcA, instr.line)
                    if (isObjClass(instr.srcB)) {
                        asm.movsdStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_64XmmRegister.XMM0)
                        loadFpOperand(blockId, pos, X86_64XmmRegister.XMM1, instr.srcB, instr.line)
                        asm.movsdLoadDisp(X86_64XmmRegister.XMM0, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
                    } else {
                        loadFpOperand(blockId, pos, X86_64XmmRegister.XMM1, instr.srcB, instr.line)
                    }
                    val liveRegs = liveAllocatedRegsAt(pos)
                    // noThrow leaf trampoline: only flush/reload caller-saved live regs.
                    val callerLive = liveRegs.filter { isCallerSavedReg(it) }
                    flushRegList(callerLive)
                    asm.movqXmmToGpr(abi.argGprs[0], X86_64XmmRegister.XMM0)
                    asm.movqXmmToGpr(abi.argGprs[1], X86_64XmmRegister.XMM1)
                    asm.movLoadDisp(X86_64Register.R11, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
                    asm.movLoadDisp(X86_64Register.R11, X86_64Register.R11, NativeFrameLayout.FN_REM_F64 * 8)
                    asm.callReg(X86_64Register.R11)
                    asm.movRegReg(X86_64Register.R10, X86_64Register.RAX)
                    reloadLiveRegs(callerLive, skipReg = instr.dst, callerSavedOnly = true)
                    asm.movqGprToXmm(X86_64XmmRegister.XMM0, X86_64Register.R10)
                    storeFpResult(blockId, pos, instr.dst, X86_64XmmRegister.XMM0, instr.line)
                }

                DynamoOpcode.NEG_F64 -> {
                    loadFpOperand(blockId, pos, X86_64XmmRegister.XMM0, instr.srcA, instr.line)
                    asm.movqXmmToGpr(X86_64Register.RAX, X86_64XmmRegister.XMM0)
                    asm.movImm64(X86_64Register.RCX, Long.MIN_VALUE)
                    asm.xorRegReg(X86_64Register.RAX, X86_64Register.RCX)
                    asm.movqGprToXmm(X86_64XmmRegister.XMM0, X86_64Register.RAX)
                    storeFpResult(blockId, pos, instr.dst, X86_64XmmRegister.XMM0, instr.line)
                }

                DynamoOpcode.CMP_F64 -> {
                    loadFpOperand(blockId, pos, X86_64XmmRegister.XMM0, instr.srcA, instr.line)
                    if (isObjClass(instr.srcB)) {
                        asm.movsdStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_64XmmRegister.XMM0)
                        loadFpOperand(blockId, pos, X86_64XmmRegister.XMM1, instr.srcB, instr.line)
                        asm.movsdLoadDisp(X86_64XmmRegister.XMM0, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
                    } else {
                        loadFpOperand(blockId, pos, X86_64XmmRegister.XMM1, instr.srcB, instr.line)
                    }
                    when (instr.predicate) {
                        DynamoCmpPredicate.EQ -> {
                            asm.ucomisd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM1)
                            asm.setcc(X86_64Condition.E, X86_64Register.RAX)
                            asm.setcc(X86_64Condition.AE, X86_64Register.RCX)
                            asm.andRegReg(X86_64Register.RAX, X86_64Register.RCX)
                            asm.movzxByteToReg(X86_64Register.RAX, X86_64Register.RAX)
                        }
                        DynamoCmpPredicate.NE -> {
                            asm.ucomisd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM1)
                            asm.setcc(X86_64Condition.NE, X86_64Register.RAX)
                            asm.setcc(X86_64Condition.B, X86_64Register.RCX)
                            asm.orRegReg(X86_64Register.RAX, X86_64Register.RCX)
                            asm.movzxByteToReg(X86_64Register.RAX, X86_64Register.RAX)
                        }
                        DynamoCmpPredicate.GT -> {
                            asm.ucomisd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM1)
                            asm.setcc(X86_64Condition.A, X86_64Register.RAX)
                            asm.movzxByteToReg(X86_64Register.RAX, X86_64Register.RAX)
                        }
                        DynamoCmpPredicate.GE -> {
                            asm.ucomisd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM1)
                            asm.setcc(X86_64Condition.AE, X86_64Register.RAX)
                            asm.movzxByteToReg(X86_64Register.RAX, X86_64Register.RAX)
                        }
                        DynamoCmpPredicate.LT -> {
                            asm.ucomisd(X86_64XmmRegister.XMM1, X86_64XmmRegister.XMM0)
                            asm.setcc(X86_64Condition.A, X86_64Register.RAX)
                            asm.movzxByteToReg(X86_64Register.RAX, X86_64Register.RAX)
                        }
                        DynamoCmpPredicate.LE -> {
                            asm.ucomisd(X86_64XmmRegister.XMM1, X86_64XmmRegister.XMM0)
                            asm.setcc(X86_64Condition.AE, X86_64Register.RAX)
                            asm.movzxByteToReg(X86_64Register.RAX, X86_64Register.RAX)
                        }
                    }
                    storeIntResult(blockId, pos, instr.dst, X86_64Register.RAX, instr.line)
                }

                DynamoOpcode.CONV_I64_F64 -> {
                    loadIntOperand(blockId, pos, X86_64Register.RAX, instr.srcA, instr.line)
                    asm.cvtsi2sd(X86_64XmmRegister.XMM0, X86_64Register.RAX)
                    storeFpResult(blockId, pos, instr.dst, X86_64XmmRegister.XMM0, instr.line)
                }

                DynamoOpcode.CONV_F64_I64 -> {
                    loadFpOperand(blockId, pos, X86_64XmmRegister.XMM0, instr.srcA, instr.line)
                    asm.cvttsd2si(X86_64Register.RAX, X86_64XmmRegister.XMM0)
                    storeIntResult(blockId, pos, instr.dst, X86_64Register.RAX, instr.line)
                }

                DynamoOpcode.CONV_I32_I64, DynamoOpcode.CONV_I64_I32 -> {
                    loadIntOperand(blockId, pos, X86_64Register.RAX, instr.srcA, instr.line)
                    asm.movsxd(X86_64Register.RAX, X86_64Register.RAX)
                    storeIntResult(blockId, pos, instr.dst, X86_64Register.RAX, instr.line)
                }

                DynamoOpcode.BOX -> {
                    val kind = encodeBoxKind(instr.typeArg)
                    val isPrimBox = kind in NativeFrameLayout.BOX_KIND_BOOL..NativeFrameLayout.BOX_KIND_F32
                    if (isPrimBox && !isObjClass(instr.srcA)) {
                        // Box directly from register/frame without flushing callee-saved regs!
                        val valReg = if (isIntClass(instr.srcA)) {
                            loadInt(X86_64Register.R10, instr.srcA)
                            X86_64Register.R10
                        } else {
                            loadFp(X86_64XmmRegister.XMM0, instr.srcA)
                            asm.movqXmmToGpr(X86_64Register.R10, X86_64XmmRegister.XMM0)
                            X86_64Register.R10
                        }
                        boxValueRegisterResult(blockId, pos, kind, valReg, instr.dst, instr.line, noThrow = true)
                    } else {
                        emitTrampolineCall(
                            blockId, pos, NativeFrameLayout.FN_BOX,
                            listOf(
                                ArgValue.FramePtr,
                                ArgValue.Imm(kind.toLong()),
                                ArgValue.Imm(instr.srcA.toLong()),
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
                        preserveReturnInR10 = true,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA)
                    )
                    when {
                        isIntClass(instr.dst) -> storeInt(instr.dst, X86_64Register.R10)
                        isFpClass(instr.dst) -> {
                            asm.movqGprToXmm(X86_64XmmRegister.XMM0, X86_64Register.R10)
                            storeFp(instr.dst, X86_64XmmRegister.XMM0)
                        }
                        else -> storeFrameRaw(instr.dst, X86_64Register.R10)
                    }
                }

                DynamoOpcode.DYN_ADD, DynamoOpcode.DYN_SUB, DynamoOpcode.DYN_MUL,
                DynamoOpcode.DYN_DIV, DynamoOpcode.DYN_MOD, DynamoOpcode.DYN_POW,
                DynamoOpcode.DYN_CONCAT, DynamoOpcode.DYN_BIT_AND, DynamoOpcode.DYN_BIT_OR,
                DynamoOpcode.DYN_BIT_XOR, DynamoOpcode.DYN_SHL, DynamoOpcode.DYN_SHR,
                DynamoOpcode.DYN_USHR -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_DYN_BINARY,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.opcode.ordinal.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.srcB.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.STR_CONCAT_N -> {
                    stageArgRegs(instr.argRegs)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_STR_CONCAT_N,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.argRegs.size.toLong()),
                            ArgValue.Imm(0L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = instr.argRegs,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_EQ,
                DynamoOpcode.DYN_STRICT_NE, DynamoOpcode.DYN_LT, DynamoOpcode.DYN_LE,
                DynamoOpcode.DYN_GT, DynamoOpcode.DYN_GE, DynamoOpcode.DYN_SPACESHIP -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_DYN_COMPARE,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.opcode.ordinal.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.srcB.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.DYN_NEG, DynamoOpcode.DYN_POS, DynamoOpcode.DYN_BIT_NOT,
                DynamoOpcode.DYN_NOT, DynamoOpcode.DYN_TO_BOOL, DynamoOpcode.DYN_TYPEOF -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_DYN_UNARY,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.opcode.ordinal.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.DYN_INSTANCEOF -> {
                    val symName = if (instr.symbolIndex >= 0) fn.constantPool.symbols[instr.symbolIndex] else null
                    val knownTypeId = resolveKnownTypeId(symName)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_INSTANCE_OF,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.srcB.toLong()),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(knownTypeId.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.DYN_CAST -> {
                    val targetType = instr.typeArg ?: fn.registerTypes[instr.dst]
                    val typeIdx = typePoolMap.getValue(targetType)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CAST,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(typeIdx.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.NEW_OBJECT -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_NEW_OBJECT,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.NEW_ARRAY -> {
                    stageArgRegs(instr.argRegs)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_NEW_ARRAY,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.argRegs.size.toLong()),
                            ArgValue.Imm(0L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = instr.argRegs,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.NEW_INSTANCE -> {
                    stageArgRegs(instr.argRegs)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_NEW_INSTANCE,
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
                }

                DynamoOpcode.CONSTRUCT -> {
                    stageArgRegs(instr.argRegs)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CONSTRUCT,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.argRegs.size.toLong()),
                            ArgValue.Imm(0L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA) + instr.argRegs,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.GET_FIELD -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_FIELD_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.FIELD_OP_GET.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(-1L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.SET_FIELD -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_FIELD_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.FIELD_OP_SET.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(instr.srcB.toLong()),
                            ArgValue.Imm(-1L)
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB)
                    )
                }

                DynamoOpcode.DELETE_PROP -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_FIELD_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.FIELD_OP_DELETE.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(-1L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.GET_PROP_IC -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_GET_PROP_IC,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.icSlot.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.SET_PROP_IC -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_SET_PROP_IC,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.icSlot.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.srcB.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB)
                    )
                }

                DynamoOpcode.GET_INDEX -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_INDEX_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.INDEX_OP_GET.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.srcB.toLong()),
                            ArgValue.Imm(-1L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.SET_INDEX -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_INDEX_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.INDEX_OP_SET.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.srcB.toLong()),
                            ArgValue.Imm(instr.srcC.toLong()),
                            ArgValue.Imm(-1L)
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB, instr.srcC)
                    )
                }

                DynamoOpcode.DELETE_INDEX -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_INDEX_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.INDEX_OP_DELETE.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.srcB.toLong()),
                            ArgValue.Imm(-1L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.GET_STATIC -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_STATIC_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(0L),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(-1L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.SET_STATIC -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_STATIC_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(1L),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(-1L)
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA)
                    )
                }

                DynamoOpcode.CALL_DIRECT -> emitDirectCall(blockId, pos, instr)

                DynamoOpcode.CALL_VIRTUAL -> {
                    stageArgRegs(instr.argRegs)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CALL_VIRTUAL,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(instr.argRegs.size.toLong()),
                            ArgValue.Imm(0L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA) + instr.argRegs,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.CALL_METHOD_IC -> {
                    stageArgRegs(instr.argRegs)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CALL_METHOD_IC,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.icSlot.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.argRegs.size.toLong()),
                            ArgValue.Imm(0L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA) + instr.argRegs,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.CALL_DYNAMIC -> {
                    stageArgRegs(instr.argRegs)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CALL_DYNAMIC,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.srcB.toLong()),
                            ArgValue.Imm(instr.argRegs.size.toLong()),
                            ArgValue.Imm(0L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB) + instr.argRegs,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.MAKE_CLOSURE -> {
                    stageArgRegs(instr.argRegs)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CLOSURE_OR_CELL,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.CLOSURE_OP_MAKE.toLong()),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(instr.argRegs.size.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = instr.argRegs,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.ALLOC_CELL -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CLOSURE_OR_CELL,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.CELL_OP_ALLOC.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(-1L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = if (instr.srcA >= 0) intArrayOf(instr.srcA) else IntArray(0),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.LOAD_CELL -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CLOSURE_OR_CELL,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.CELL_OP_LOAD.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(-1L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.STORE_CELL -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CLOSURE_OR_CELL,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.CELL_OP_STORE.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.srcB.toLong()),
                            ArgValue.Imm(-1L)
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB)
                    )
                }

                DynamoOpcode.LOAD_ENV -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_ENV_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.ENV_OP_LOAD.toLong()),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(-1L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.STORE_ENV -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_ENV_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.ENV_OP_STORE.toLong()),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(-1L)
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA)
                    )
                }

                DynamoOpcode.DEFINE_ENV -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_ENV_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.ENV_OP_DEFINE.toLong()),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(-1L)
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA)
                    )
                }

                DynamoOpcode.JUMP -> emitJumpToBlock(blockId, pos, instr.targetBlock, instr.line)

                DynamoOpcode.BRANCH_IF_TRUE -> emitConditionalBranch(blockId, pos, instr, jumpIfTrue = true)

                DynamoOpcode.BRANCH_IF_FALSE -> emitConditionalBranch(blockId, pos, instr, jumpIfTrue = false)

                DynamoOpcode.GUARD_TYPE -> emitGuardType(blockId, pos, instr)

                DynamoOpcode.SWITCH_TABLE -> {
                    loadIntOperand(blockId, pos, X86_64Register.RAX, instr.srcA, instr.line)
                    val caseLabels = Array(instr.switchKeys.size) { asm.createLabel("sw_case_$it") }
                    val defaultCaseLabel = asm.createLabel("sw_default")
                    for (i in instr.switchKeys.indices) {
                        val key = instr.switchKeys[i]
                        if (key in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
                            asm.cmpRegImm32(X86_64Register.RAX, key.toInt())
                        } else {
                            asm.movImm64(X86_64Register.RCX, key)
                            asm.cmpRegReg(X86_64Register.RAX, X86_64Register.RCX)
                        }
                        asm.jcc(X86_64Condition.E, caseLabels[i])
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
                    emitMovImmAuto(X86_64Register.RAX, retKind)
                    asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RETURN_KIND * 8, X86_64Register.RAX)
                    when {
                        isIntClass(instr.srcA) -> loadInt(X86_64Register.RAX, instr.srcA)
                        isFpClass(instr.srcA) -> {
                            loadFp(X86_64XmmRegister.XMM0, instr.srcA)
                            asm.movqXmmToGpr(X86_64Register.RAX, X86_64XmmRegister.XMM0)
                        }
                        else -> loadFrameRaw(X86_64Register.RAX, instr.srcA)
                    }
                    if (needsFinallyCheckOnReturn(blockId)) {
                        emitFinallyReturn(blockId, pos, isVoid = false, retKind = retKind, line = instr.line)
                    } else {
                        asm.jmp(epilogueLabel)
                    }
                }

                DynamoOpcode.RETURN_VOID -> {
                    asm.xorRegReg(X86_64Register.RAX, X86_64Register.RAX)
                    asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RETURN_KIND * 8, X86_64Register.RAX)
                    if (needsFinallyCheckOnReturn(blockId)) {
                        emitFinallyReturn(blockId, pos, isVoid = true, retKind = NativeFrameLayout.RETURN_VOID, line = instr.line)
                    } else {
                        asm.jmp(epilogueLabel)
                    }
                }

                DynamoOpcode.THROW -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_THROW,
                        listOf(ArgValue.FramePtr, ArgValue.Imm(instr.srcA.toLong())),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA)
                    )
                }

                DynamoOpcode.CATCH_EXCEPTION -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_READ_CATCH,
                        listOf(ArgValue.FramePtr, ArgValue.Imm(instr.dst.toLong())),
                        line = instr.line,
                        noThrow = true,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.AWAIT -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_AWAIT,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.YIELD -> throw UnsupportedOperationException(
                    "YIELD is not supported in NativeIrCompiler"
                )
            }
        }

        private fun emitFinallyReturn(blockId: Int, pos: Int, isVoid: Boolean, retKind: Long, line: Int) {
            asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_64Register.RAX)
            val liveRegs = liveAllocatedRegsAt(pos)
            flushRegList(liveRegs)
            emitRecordPcAndBlock(blockId, line)

            val savedRetVal = X86_64Register.R10
            asm.movLoadDisp(savedRetVal, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            // Args: (framePtr, fromBlock, rawRetVal, retKind, isVoid)
            asm.movRegReg(abi.argGprs[0], frameReg)
            emitMovImmAuto(abi.argGprs[1], blockId.toLong())
            if (abi.argGprs[2] != savedRetVal) asm.movRegReg(abi.argGprs[2], savedRetVal)
            emitMovImmAuto(abi.argGprs[3], retKind)
            if (4 < abi.argGprs.size) {
                emitMovImmAuto(abi.argGprs[4], if (isVoid) 1L else 0L)
            } else {
                emitMovImmAuto(X86_64Register.R11, if (isVoid) 1L else 0L)
                asm.movStoreDisp(X86_64Register.RSP, abi.shadowSpaceBytes, X86_64Register.R11)
            }
            asm.movLoadDisp(X86_64Register.R11, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
            asm.movLoadDisp(X86_64Register.R11, X86_64Register.R11, NativeFrameLayout.FN_FINALLY_RETURN * 8)
            asm.callReg(X86_64Register.R11)

            val dispatchFin = asm.createLabel("fin_ret_dispatch")
            asm.cmpRegImm32(X86_64Register.RAX, -1)
            asm.jcc(X86_64Condition.NE, dispatchFin)
            asm.movLoadDisp(X86_64Register.RAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            asm.jmp(epilogueLabel)

            asm.bind(dispatchFin)
            asm.movRegReg(X86_64Register.R10, X86_64Register.RAX)
            for (cand in finallyBlocks.sorted()) {
                val nextLbl = asm.createLabel("fin_ret_next_$cand")
                asm.cmpRegImm32(X86_64Register.R10, cand)
                asm.jcc(X86_64Condition.NE, nextLbl)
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

            // Fast inline path when statically identical primitive type.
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
                preserveReturnInR10 = true,
                inputRegsReadByTrampoline = intArrayOf(instr.srcA)
            )
            val passLabel = asm.createLabel("guard_pass")
            val failLabel = asm.createLabel("guard_fail")
            asm.testRegReg(X86_64Register.R10, X86_64Register.R10)
            asm.jcc(X86_64Condition.NZ, passLabel)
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

            // Check directCallTable != null && directCallTable[slot].fnPtr != 0.
            asm.movLoadDisp(X86_64Register.R11, frameReg, NativeFrameLayout.SLOT_DIRECT_CALL_TABLE * 8)
            asm.testRegReg(X86_64Register.R11, X86_64Register.R11)
            asm.jcc(X86_64Condition.Z, fallbackLabel)
            asm.movLoadDisp(
                X86_64Register.R11,
                X86_64Register.R11,
                callee.slot * NativeFrameLayout.DIRECT_CALL_ENTRY_STRIDE_BYTES
            )
            asm.testRegReg(X86_64Register.R11, X86_64Register.R11)
            asm.jcc(X86_64Condition.Z, fallbackLabel)

            // Flush live registers before call (all live if try-catch covers blockId; else caller-saved only).
            val liveRegs = liveAllocatedRegsAt(pos)
            val mayCatchHere = regionsByBlock[blockId].isNotEmpty()
            if (mayCatchHere) {
                flushRegList(liveRegs)
            } else {
                flushRegList(liveRegs.filter { isCallerSavedReg(it) })
            }

            // Record PC & block for lazy stack trace / try unwinding.
            val pcOffset = asm.buffer.size
            if (!callee.isLeafNoThrowNoAlloc) {
                recordPcEntry(pcOffset, blockId, instr.line)
                asm.movStoreImm32Disp(frameReg, NativeFrameLayout.SLOT_CUR_PC * 8, pcOffset)
                if (fn.tryRegions.isNotEmpty()) {
                    asm.movStoreImm32Disp(frameReg, NativeFrameLayout.SLOT_CUR_BLOCK * 8, blockId)
                }
            }

            // Guard against unbounded native recursion via SLOT_CALL_DEPTH.
            val depthOkLabel = asm.createLabel("direct_depth_ok")
            asm.movLoadDisp(X86_64Register.RAX, frameReg, NativeFrameLayout.SLOT_CALL_DEPTH * 8)
            asm.addRegImm32(X86_64Register.RAX, 1)
            asm.cmpRegImm32(X86_64Register.RAX, NativeFrameLayout.MAX_NATIVE_CALL_DEPTH)
            asm.jcc(X86_64Condition.LE, depthOkLabel)
            if (callee.isLeafNoThrowNoAlloc) {
                emitRecordPcAndBlock(blockId, instr.line)
            }
            asm.movRegReg(abi.argGprs[0], frameReg)
            asm.movLoadDisp(X86_64Register.R11, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
            asm.movLoadDisp(X86_64Register.R11, X86_64Register.R11, NativeFrameLayout.FN_THROW_STACK_OVERFLOW * 8)
            asm.callReg(X86_64Register.R11)
            emitExceptionCheck(blockId)
            asm.jmp(epilogueLabel)
            asm.bind(depthOkLabel)
            asm.movStoreDisp(X86_64Register.RSP, calleeFrameOffset + NativeFrameLayout.SLOT_CALL_DEPTH * 8, X86_64Register.RAX)

            // Marshal unboxed/handle arguments directly onto stack [RSP + calleeArgsOffset + i*8].
            var clobberedCallerSavedInMarshal = false
            for (i in instr.argRegs.indices) {
                val srcReg = instr.argRegs[i]
                val expectedType = callee.paramSlotTypes.getOrElse(i) { DynamoType.Dynamic }
                val srcType = fn.registerTypes[srcReg]
                val srcCls = DynamoRegisterClass.fromType(srcType)
                val dstCls = DynamoRegisterClass.fromType(expectedType)
                val argStackDisp = calleeArgsOffset + i * 8
                val readIntArg: (X86_64Register) -> Unit = { dst ->
                    if (clobberedCallerSavedInMarshal && isCallerSavedReg(srcReg)) {
                        asm.movLoadDisp(dst, frameReg, frameSlotOffset(srcReg))
                    } else {
                        loadInt(dst, srcReg)
                    }
                }
                val readFpArg: (X86_64XmmRegister) -> Unit = { dst ->
                    if (clobberedCallerSavedInMarshal && isCallerSavedReg(srcReg)) {
                        asm.movsdLoadDisp(dst, frameReg, frameSlotOffset(srcReg))
                    } else {
                        loadFp(dst, srcReg)
                    }
                }
                when {
                    srcCls == dstCls -> when (dstCls) {
                        DynamoRegisterClass.INT_GPR -> {
                            readIntArg(X86_64Register.RAX)
                            normalizeIntInGpr(expectedType, X86_64Register.RAX)
                            asm.movStoreDisp(X86_64Register.RSP, argStackDisp, X86_64Register.RAX)
                        }
                        DynamoRegisterClass.FP_REG -> {
                            readFpArg(X86_64XmmRegister.XMM0)
                            if (expectedType == DynamoType.F32 && srcType != DynamoType.F32) {
                                asm.cvtsd2ss(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM0)
                                asm.cvtss2sd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM0)
                            }
                            asm.movsdStoreDisp(X86_64Register.RSP, argStackDisp, X86_64XmmRegister.XMM0)
                        }
                        DynamoRegisterClass.OBJ_REF -> {
                            loadFrameRaw(X86_64Register.RAX, srcReg)
                            asm.movStoreDisp(X86_64Register.RSP, argStackDisp, X86_64Register.RAX)
                        }
                    }
                    srcCls == DynamoRegisterClass.INT_GPR && dstCls == DynamoRegisterClass.FP_REG -> {
                        readIntArg(X86_64Register.RAX)
                        asm.cvtsi2sd(X86_64XmmRegister.XMM0, X86_64Register.RAX)
                        if (expectedType == DynamoType.F32) {
                            asm.cvtsd2ss(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM0)
                            asm.cvtss2sd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM0)
                        }
                        asm.movsdStoreDisp(X86_64Register.RSP, argStackDisp, X86_64XmmRegister.XMM0)
                    }
                    srcCls == DynamoRegisterClass.FP_REG && dstCls == DynamoRegisterClass.INT_GPR -> {
                        readFpArg(X86_64XmmRegister.XMM0)
                        asm.cvttsd2si(X86_64Register.RAX, X86_64XmmRegister.XMM0)
                        normalizeIntInGpr(expectedType, X86_64Register.RAX)
                        asm.movStoreDisp(X86_64Register.RSP, argStackDisp, X86_64Register.RAX)
                    }
                    dstCls == DynamoRegisterClass.OBJ_REF -> {
                        // Box primitive arg directly via FN_BOX_RAW(framePtr, kind, rawBits).
                        if (srcCls == DynamoRegisterClass.INT_GPR) {
                            readIntArg(X86_64Register.R10)
                        } else {
                            readFpArg(X86_64XmmRegister.XMM0)
                            asm.movqXmmToGpr(X86_64Register.R10, X86_64XmmRegister.XMM0)
                        }
                        asm.movRegReg(abi.argGprs[0], frameReg)
                        emitMovImmAuto(abi.argGprs[1], encodeBoxKind(srcType).toLong())
                        if (abi.argGprs[2] != X86_64Register.R10) asm.movRegReg(abi.argGprs[2], X86_64Register.R10)
                        asm.movLoadDisp(X86_64Register.R11, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
                        asm.movLoadDisp(X86_64Register.R11, X86_64Register.R11, NativeFrameLayout.FN_BOX_RAW * 8)
                        asm.callReg(X86_64Register.R11)
                        asm.movStoreDisp(X86_64Register.RSP, argStackDisp, X86_64Register.RAX)
                        clobberedCallerSavedInMarshal = true
                    }
                    else -> {
                        // OBJ_REF -> primitive arg via FN_UNBOX(framePtr, kind, srcReg).
                        if (mayCatchHere) flushRegList(liveRegs)
                        emitSetAbiCallArgs(
                            listOf(
                                ArgValue.FramePtr,
                                ArgValue.Imm(encodeBoxKind(expectedType).toLong()),
                                ArgValue.Imm(srcReg.toLong())
                            )
                        )
                        asm.movLoadDisp(X86_64Register.R11, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
                        asm.movLoadDisp(X86_64Register.R11, X86_64Register.R11, NativeFrameLayout.FN_UNBOX * 8)
                        asm.callReg(X86_64Register.R11)
                        asm.movStoreDisp(X86_64Register.RSP, argStackDisp, X86_64Register.RAX)
                        emitExceptionCheck(blockId)
                        clobberedCallerSavedInMarshal = true
                    }
                }
            }
            for (i in instr.argRegs.size until callee.paramSlotTypes.size) {
                asm.movStoreImm32Disp(X86_64Register.RSP, calleeArgsOffset + i * 8, 0)
            }

            // Initialize callee's stack-allocated NativeFrameLayout header.
            asm.movLoadDisp(X86_64Register.RAX, frameReg, NativeFrameLayout.SLOT_CONTEXT_REF * 8)
            asm.movStoreDisp(X86_64Register.RSP, calleeFrameOffset + NativeFrameLayout.SLOT_CONTEXT_REF * 8, X86_64Register.RAX)
            asm.movLoadDisp(X86_64Register.RAX, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
            asm.movStoreDisp(X86_64Register.RSP, calleeFrameOffset + NativeFrameLayout.SLOT_CALL_TABLE * 8, X86_64Register.RAX)
            asm.movLoadDisp(X86_64Register.RAX, frameReg, NativeFrameLayout.SLOT_DIRECT_CALL_TABLE * 8)
            asm.movStoreDisp(X86_64Register.RSP, calleeFrameOffset + NativeFrameLayout.SLOT_DIRECT_CALL_TABLE * 8, X86_64Register.RAX)
            asm.movLoadDisp(X86_64Register.RCX, frameReg, NativeFrameLayout.SLOT_STATS_PTR * 8)
            asm.movStoreDisp(X86_64Register.RSP, calleeFrameOffset + NativeFrameLayout.SLOT_STATS_PTR * 8, X86_64Register.RCX)
            asm.movStoreImm32Disp(X86_64Register.RSP, calleeFrameOffset + NativeFrameLayout.SLOT_EXC_FLAG * 8, 0)

            if (!callee.isLeafNoThrowNoAlloc) {
                asm.movLoadDisp(X86_64Register.RDX, frameReg, NativeFrameLayout.SLOT_HANDLE_COUNT_PTR * 8)
                asm.movStoreDisp(X86_64Register.RSP, calleeFrameOffset + NativeFrameLayout.SLOT_HANDLE_COUNT_PTR * 8, X86_64Register.RDX)
                asm.movStoreImm32Disp(X86_64Register.RSP, calleeFrameOffset + NativeFrameLayout.SLOT_CATCH_BLOCK * 8, -1)
                asm.movStoreImm32Disp(X86_64Register.RSP, calleeFrameOffset + NativeFrameLayout.SLOT_CUR_BLOCK * 8, 0)
                asm.movStoreImm32Disp(X86_64Register.RSP, calleeFrameOffset + NativeFrameLayout.SLOT_RECEIVER_HANDLE * 8, 0)
                asm.movStoreImm32Disp(X86_64Register.RSP, calleeFrameOffset + NativeFrameLayout.SLOT_RETURN_KIND * 8, 0)
                asm.movStoreImm32Disp(X86_64Register.RSP, calleeFrameOffset + NativeFrameLayout.SLOT_CUR_PC * 8, 0)

                // Propagate handle watermark from [handleCountPtr] (or 1).
                val zeroWatermarkLbl = asm.createLabel("zero_wm")
                val setWatermarkDoneLbl = asm.createLabel("done_wm")
                asm.testRegReg(X86_64Register.RDX, X86_64Register.RDX)
                asm.jcc(X86_64Condition.Z, zeroWatermarkLbl)
                asm.movLoadDisp(X86_64Register.RDX, X86_64Register.RDX, 0)
                asm.jmp(setWatermarkDoneLbl)
                asm.bind(zeroWatermarkLbl)
                asm.movImm32(X86_64Register.RDX, 1)
                asm.bind(setWatermarkDoneLbl)
                asm.movStoreDisp(X86_64Register.RSP, calleeFrameOffset + NativeFrameLayout.SLOT_HANDLE_WATERMARK * 8, X86_64Register.RDX)
                asm.addRegImm32(X86_64Register.RDX, 16)
                asm.movStoreDisp(X86_64Register.RSP, calleeFrameOffset + NativeFrameLayout.SLOT_HANDLE_LIMIT * 8, X86_64Register.RDX)

                // Zero frame register slots in callee frame if callee uses OBJ_REF slots.
                if (callee.function.registerTypes.any { DynamoRegisterClass.fromType(it) == DynamoRegisterClass.OBJ_REF }) {
                    for (slot in 0 until callee.frameRegSlotCount) {
                        asm.movStoreImm32Disp(
                            X86_64Register.RSP,
                            calleeFrameOffset + NativeFrameLayout.registerSlotOffsetBytes(slot),
                            0
                        )
                    }
                }
            }

            // Load fnPtr into R11 and verify still non-zero, then load metaPtr and call directly.
            asm.movLoadDisp(
                X86_64Register.R11,
                X86_64Register.RAX,
                callee.slot * NativeFrameLayout.DIRECT_CALL_ENTRY_STRIDE_BYTES
            )
            asm.testRegReg(X86_64Register.R11, X86_64Register.R11)
            asm.jcc(X86_64Condition.Z, fallbackLabel)

            // Store callee metaPtr from directCallTable[slot * 16 + 8] into calleeFrame[SLOT_FN_META].
            asm.movLoadDisp(
                X86_64Register.RDX,
                X86_64Register.RAX,
                callee.slot * NativeFrameLayout.DIRECT_CALL_ENTRY_STRIDE_BYTES + 8
            )
            asm.movStoreDisp(X86_64Register.RSP, calleeFrameOffset + NativeFrameLayout.SLOT_FN_META * 8, X86_64Register.RDX)

            // Increment native invocation counter directly in native memory (no trampoline).
            val skipStatsInc = asm.createLabel("skip_stats_inc")
            asm.testRegReg(X86_64Register.RCX, X86_64Register.RCX)
            asm.jcc(X86_64Condition.Z, skipStatsInc)
            asm.incMemDisp(X86_64Register.RCX, 0)
            asm.bind(skipStatsInc)

            asm.leaDisp(abi.argGprs[0], X86_64Register.RSP, calleeFrameOffset)
            asm.leaDisp(abi.argGprs[1], X86_64Register.RSP, calleeArgsOffset)
            asm.callReg(X86_64Register.R11)

            // Preserve raw return value in R10 and check callee exception flag.
            asm.movRegReg(X86_64Register.R10, X86_64Register.RAX)
            val calleeRetType = callee.function.returnType
            val calleeRetCls = DynamoRegisterClass.fromType(calleeRetType)
            if (!callee.isLeafNoThrowNoAlloc) {
                val noCalleeExc = asm.createLabel("no_callee_exc")
                asm.movLoadDisp(
                    X86_64Register.R11,
                    X86_64Register.RSP,
                    calleeFrameOffset + NativeFrameLayout.SLOT_EXC_FLAG * 8
                )
                asm.testRegReg(X86_64Register.R11, X86_64Register.R11)
                asm.jcc(X86_64Condition.Z, noCalleeExc)

                // Unwind frame: record stack trace entry & dispatch catch/finally in caller if present.
                emitSetAbiCallArgs(
                    listOf(
                        ArgValue.FramePtr,
                        ArgValue.Imm(blockId.toLong()),
                        ArgValue.Imm(pcOffset.toLong())
                    )
                )
                asm.movLoadDisp(X86_64Register.R11, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
                asm.movLoadDisp(X86_64Register.R11, X86_64Register.R11, NativeFrameLayout.FN_UNWIND_FRAME * 8)
                asm.callReg(X86_64Register.R11)
                emitExceptionCheck(blockId)
                asm.jmp(epilogueLabel)

                asm.bind(noCalleeExc)

                // Clean up any temporary object handles allocated inside callee if return is non-object.
                if (calleeRetCls != DynamoRegisterClass.OBJ_REF) {
                    val skipHandleClean = asm.createLabel("skip_callee_clean")
                    asm.movLoadDisp(X86_64Register.R11, frameReg, NativeFrameLayout.SLOT_HANDLE_COUNT_PTR * 8)
                    asm.testRegReg(X86_64Register.R11, X86_64Register.R11)
                    asm.jcc(X86_64Condition.Z, skipHandleClean)
                    asm.movLoadDisp(X86_64Register.R11, X86_64Register.R11, 0)
                    asm.movLoadDisp(
                        X86_64Register.RAX,
                        X86_64Register.RSP,
                        calleeFrameOffset + NativeFrameLayout.SLOT_HANDLE_WATERMARK * 8
                    )
                    asm.cmpRegReg(X86_64Register.R11, X86_64Register.RAX)
                    asm.jcc(X86_64Condition.LE, skipHandleClean)
                    asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_64Register.R10)
                    asm.movRegReg(abi.argGprs[0], frameReg)
                    if (abi.argGprs[1] != X86_64Register.RAX) asm.movRegReg(abi.argGprs[1], X86_64Register.RAX)
                    asm.movLoadDisp(X86_64Register.R11, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
                    asm.movLoadDisp(X86_64Register.R11, X86_64Register.R11, NativeFrameLayout.FN_CLEANUP_DIRECT_RETURN * 8)
                    asm.callReg(X86_64Register.R11)
                    asm.movLoadDisp(X86_64Register.R10, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
                    asm.bind(skipHandleClean)
                }
            }

            if (instr.dst >= 0) {
                val dstType = fn.registerTypes[instr.dst]
                val dstCls = DynamoRegisterClass.fromType(dstType)
                when {
                    calleeRetCls == dstCls -> {
                        reloadLiveRegs(liveRegs, skipReg = instr.dst, callerSavedOnly = true)
                        when (dstCls) {
                            DynamoRegisterClass.INT_GPR -> storeInt(instr.dst, X86_64Register.R10)
                            DynamoRegisterClass.FP_REG -> {
                                asm.movqGprToXmm(X86_64XmmRegister.XMM0, X86_64Register.R10)
                                storeFp(instr.dst, X86_64XmmRegister.XMM0)
                            }
                            DynamoRegisterClass.OBJ_REF -> storeFrameRaw(instr.dst, X86_64Register.R10)
                        }
                    }
                    dstCls == DynamoRegisterClass.OBJ_REF -> {
                        val boxKind = if (calleeRetType == DynamoType.Void) {
                            NativeFrameLayout.BOX_KIND_TYPE_POOL_BASE + typePoolMap.getValue(DynamoType.Void)
                        } else {
                            encodeBoxKind(calleeRetType)
                        }
                        boxValueRegisterResult(
                            blockId,
                            pos,
                            boxKind,
                            X86_64Register.R10,
                            instr.dst,
                            instr.line,
                            noThrow = true,
                            skipFlush = true
                        )
                    }
                    calleeRetCls == DynamoRegisterClass.INT_GPR && dstCls == DynamoRegisterClass.FP_REG -> {
                        reloadLiveRegs(liveRegs, skipReg = instr.dst, callerSavedOnly = true)
                        asm.cvtsi2sd(X86_64XmmRegister.XMM0, X86_64Register.R10)
                        storeFp(instr.dst, X86_64XmmRegister.XMM0)
                    }
                    calleeRetCls == DynamoRegisterClass.FP_REG && dstCls == DynamoRegisterClass.INT_GPR -> {
                        reloadLiveRegs(liveRegs, skipReg = instr.dst, callerSavedOnly = true)
                        asm.movqGprToXmm(X86_64XmmRegister.XMM0, X86_64Register.R10)
                        asm.cvttsd2si(X86_64Register.RAX, X86_64XmmRegister.XMM0)
                        storeInt(instr.dst, X86_64Register.RAX)
                    }
                    else -> {
                        // callee returned OBJ_REF, caller expects primitive -> FN_UNBOX_RAW(framePtr, boxKind, handle)
                        asm.movRegReg(abi.argGprs[0], frameReg)
                        emitMovImmAuto(abi.argGprs[1], encodeBoxKind(dstType).toLong())
                        if (abi.argGprs[2] != X86_64Register.R10) asm.movRegReg(abi.argGprs[2], X86_64Register.R10)
                        asm.movLoadDisp(X86_64Register.R11, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
                        asm.movLoadDisp(X86_64Register.R11, X86_64Register.R11, NativeFrameLayout.FN_UNBOX_RAW * 8)
                        asm.callReg(X86_64Register.R11)
                        asm.movRegReg(X86_64Register.R10, X86_64Register.RAX)
                        emitExceptionCheck(blockId)
                        reloadLiveRegs(liveRegs, skipReg = instr.dst, callerSavedOnly = true)
                        if (dstCls == DynamoRegisterClass.INT_GPR) {
                            storeInt(instr.dst, X86_64Register.R10)
                        } else {
                            asm.movqGprToXmm(X86_64XmmRegister.XMM0, X86_64Register.R10)
                            storeFp(instr.dst, X86_64XmmRegister.XMM0)
                        }
                    }
                }
            } else {
                reloadLiveRegs(liveRegs, skipReg = -1, callerSavedOnly = true)
            }
            asm.jmp(afterCallLabel)

            // Fallback to trampoline if callee not yet promoted to native JIT.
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
                    val physD = physIntOrNull(instr.dst)
                    val physS = physIntOrNull(instr.srcA)
                    if (physD != null && physS != null) {
                        if (physD != physS) asm.movRegReg(physD, physS)
                        normalizeIntInGpr(dstType, physD)
                    } else {
                        loadInt(X86_64Register.RAX, instr.srcA)
                        storeInt(instr.dst, X86_64Register.RAX)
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
                        loadFp(X86_64XmmRegister.XMM0, instr.srcA)
                        storeFp(instr.dst, X86_64XmmRegister.XMM0)
                    }
                }
                dstCls == DynamoRegisterClass.OBJ_REF && srcCls == DynamoRegisterClass.OBJ_REF -> {
                    loadFrameRaw(X86_64Register.RAX, instr.srcA)
                    storeFrameRaw(instr.dst, X86_64Register.RAX)
                }
                dstCls == DynamoRegisterClass.FP_REG && srcCls == DynamoRegisterClass.INT_GPR -> {
                    loadInt(X86_64Register.RAX, instr.srcA)
                    asm.cvtsi2sd(X86_64XmmRegister.XMM0, X86_64Register.RAX)
                    storeFp(instr.dst, X86_64XmmRegister.XMM0)
                }
                dstCls == DynamoRegisterClass.INT_GPR && srcCls == DynamoRegisterClass.FP_REG -> {
                    loadFp(X86_64XmmRegister.XMM0, instr.srcA)
                    asm.cvttsd2si(X86_64Register.RAX, X86_64XmmRegister.XMM0)
                    storeInt(instr.dst, X86_64Register.RAX)
                }
                dstCls == DynamoRegisterClass.OBJ_REF -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_BOX,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.BOX_KIND_NONE.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        noThrow = true,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA),
                        dstWrittenByTrampoline = instr.dst
                    )
                }
                else -> {
                    val kind = encodeBoxKind(dstType)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_UNBOX,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(kind.toLong()),
                            ArgValue.Imm(instr.srcA.toLong())
                        ),
                        line = instr.line,
                        skipReloadReg = instr.dst,
                        preserveReturnInR10 = true,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA)
                    )
                    if (dstCls == DynamoRegisterClass.INT_GPR) {
                        storeInt(instr.dst, X86_64Register.R10)
                    } else {
                        asm.movqGprToXmm(X86_64XmmRegister.XMM0, X86_64Register.R10)
                        storeFp(instr.dst, X86_64XmmRegister.XMM0)
                    }
                }
            }
        }

        private fun loadIntOperand(blockId: Int, pos: Int, dstGpr: X86_64Register, srcReg: Int, line: Int) {
            when {
                isIntClass(srcReg) -> loadInt(dstGpr, srcReg)
                isFpClass(srcReg) -> {
                    loadFp(X86_64XmmRegister.XMM2, srcReg)
                    asm.cvttsd2si(dstGpr, X86_64XmmRegister.XMM2)
                }
                else -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_UNBOX,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.BOX_KIND_I64.toLong()),
                            ArgValue.Imm(srcReg.toLong())
                        ),
                        line = line,
                        preserveReturnInR10 = true,
                        inputRegsReadByTrampoline = intArrayOf(srcReg)
                    )
                    asm.movRegReg(dstGpr, X86_64Register.R10)
                }
            }
        }

        private fun storeIntResult(blockId: Int, pos: Int, dstReg: Int, srcGpr: X86_64Register, line: Int) {
            when {
                isIntClass(dstReg) -> storeInt(dstReg, srcGpr)
                isFpClass(dstReg) -> {
                    asm.cvtsi2sd(X86_64XmmRegister.XMM0, srcGpr)
                    storeFp(dstReg, X86_64XmmRegister.XMM0)
                }
                else -> boxValueRegisterResult(blockId, pos, NativeFrameLayout.BOX_KIND_I64, srcGpr, dstReg, line, noThrow = true)
            }
        }

        private fun emitBinaryI64Direct(
            blockId: Int,
            pos: Int,
            instr: DynamoInstruction,
            commutative: Boolean,
            emitOp: (X86_64Register, X86_64Register) -> Unit
        ) {
            val physD = physIntOrNull(instr.dst)
            val physA = physIntOrNull(instr.srcA)
            val physB = physIntOrNull(instr.srcB)

            if (physD != null && isIntClass(instr.srcA) && isIntClass(instr.srcB)) {
                when {
                    physA == physD -> {
                        val rhs = if (physB != null) physB else {
                            loadInt(X86_64Register.RCX, instr.srcB)
                            X86_64Register.RCX
                        }
                        emitOp(physD, rhs)
                    }
                    physB == physD && commutative -> {
                        val lhs = if (physA != null) physA else {
                            loadInt(X86_64Register.RCX, instr.srcA)
                            X86_64Register.RCX
                        }
                        emitOp(physD, lhs)
                    }
                    physB == physD -> {
                        // Non-commutative and dst aliases srcB: compute into RAX first.
                        loadInt(X86_64Register.RAX, instr.srcA)
                        emitOp(X86_64Register.RAX, physB)
                        asm.movRegReg(physD, X86_64Register.RAX)
                    }
                    else -> {
                        loadInt(physD, instr.srcA)
                        val rhs = if (physB != null) physB else {
                            loadInt(X86_64Register.RCX, instr.srcB)
                            X86_64Register.RCX
                        }
                        emitOp(physD, rhs)
                    }
                }
                normalizeIntInGpr(fn.registerTypes[instr.dst], physD)
                return
            }

            loadIntOperand(blockId, pos, X86_64Register.RAX, instr.srcA, instr.line)
            if (!isIntClass(instr.srcB)) {
                asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_64Register.RAX)
                loadIntOperand(blockId, pos, X86_64Register.RCX, instr.srcB, instr.line)
                asm.movLoadDisp(X86_64Register.RAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            } else {
                loadInt(X86_64Register.RCX, instr.srcB)
            }
            emitOp(X86_64Register.RAX, X86_64Register.RCX)
            storeIntResult(blockId, pos, instr.dst, X86_64Register.RAX, instr.line)
        }

        private fun emitShiftI64Direct(
            blockId: Int,
            pos: Int,
            instr: DynamoInstruction,
            emitShift: (X86_64Register) -> Unit
        ) {
            val physD = physIntOrNull(instr.dst)
            val physA = physIntOrNull(instr.srcA)
            val physB = physIntOrNull(instr.srcB)
            if (physD != null && isIntClass(instr.srcA) && isIntClass(instr.srcB)) {
                loadInt(X86_64Register.RCX, instr.srcB)
                if (physA != physD) {
                    loadInt(physD, instr.srcA)
                }
                emitShift(physD)
                normalizeIntInGpr(fn.registerTypes[instr.dst], physD)
                return
            }
            loadIntOperand(blockId, pos, X86_64Register.RAX, instr.srcA, instr.line)
            if (!isIntClass(instr.srcB)) {
                asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_64Register.RAX)
                loadIntOperand(blockId, pos, X86_64Register.RCX, instr.srcB, instr.line)
                asm.movLoadDisp(X86_64Register.RAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            } else if (physB != X86_64Register.RCX) {
                loadInt(X86_64Register.RCX, instr.srcB)
            }
            emitShift(X86_64Register.RAX)
            storeIntResult(blockId, pos, instr.dst, X86_64Register.RAX, instr.line)
        }

        private fun emitDivRemI64(blockId: Int, pos: Int, instr: DynamoInstruction) {
            loadIntOperand(blockId, pos, X86_64Register.RAX, instr.srcA, instr.line)
            if (!isIntClass(instr.srcB)) {
                asm.movStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_64Register.RAX)
                loadIntOperand(blockId, pos, X86_64Register.RCX, instr.srcB, instr.line)
                asm.movLoadDisp(X86_64Register.RAX, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            } else {
                loadInt(X86_64Register.RCX, instr.srcB)
            }

            val nonZeroLabel = asm.createLabel("div_nonzero")
            val normalDivLabel = asm.createLabel("div_normal")
            val doneDivLabel = asm.createLabel("div_done")

            asm.testRegReg(X86_64Register.RCX, X86_64Register.RCX)
            asm.jcc(X86_64Condition.NZ, nonZeroLabel)
            emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_THROW_DIV_ZERO,
                listOf(ArgValue.FramePtr),
                line = instr.line
            )
            asm.jmp(doneDivLabel)

            asm.bind(nonZeroLabel)
            asm.cmpRegImm32(X86_64Register.RCX, -1)
            asm.jcc(X86_64Condition.NE, normalDivLabel)
            asm.movImm64(X86_64Register.R10, Long.MIN_VALUE)
            asm.cmpRegReg(X86_64Register.RAX, X86_64Register.R10)
            asm.jcc(X86_64Condition.NE, normalDivLabel)
            if (instr.opcode == DynamoOpcode.REM_I64) {
                asm.xorRegReg(X86_64Register.RDX, X86_64Register.RDX)
            }
            asm.jmp(doneDivLabel)

            asm.bind(normalDivLabel)
            asm.cqo()
            asm.idivReg(X86_64Register.RCX)

            asm.bind(doneDivLabel)
            val resultReg = if (instr.opcode == DynamoOpcode.DIV_I64) X86_64Register.RAX else X86_64Register.RDX
            if (isObjClass(instr.dst)) {
                boxValueRegisterResult(blockId, pos, NativeFrameLayout.BOX_KIND_I64, resultReg, instr.dst, instr.line, noThrow = true)
            } else {
                storeIntResult(blockId, pos, instr.dst, resultReg, instr.line)
            }
        }

        private fun loadFpOperand(blockId: Int, pos: Int, dstFp: X86_64XmmRegister, srcReg: Int, line: Int) {
            when {
                isFpClass(srcReg) -> loadFp(dstFp, srcReg)
                isIntClass(srcReg) -> {
                    loadInt(X86_64Register.RAX, srcReg)
                    asm.cvtsi2sd(dstFp, X86_64Register.RAX)
                }
                else -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_UNBOX,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.BOX_KIND_F64.toLong()),
                            ArgValue.Imm(srcReg.toLong())
                        ),
                        line = line,
                        preserveReturnInR10 = true,
                        inputRegsReadByTrampoline = intArrayOf(srcReg)
                    )
                    asm.movqGprToXmm(dstFp, X86_64Register.R10)
                }
            }
        }

        private fun storeFpResult(blockId: Int, pos: Int, dstReg: Int, srcFp: X86_64XmmRegister, line: Int) {
            when {
                isFpClass(dstReg) -> storeFp(dstReg, srcFp)
                isIntClass(dstReg) -> {
                    asm.cvttsd2si(X86_64Register.RAX, srcFp)
                    storeInt(dstReg, X86_64Register.RAX)
                }
                else -> {
                    asm.movqXmmToGpr(X86_64Register.RAX, srcFp)
                    boxValueRegisterResult(blockId, pos, NativeFrameLayout.BOX_KIND_F64, X86_64Register.RAX, dstReg, line, noThrow = true)
                }
            }
        }

        private fun emitBinaryF64Direct(
            blockId: Int,
            pos: Int,
            instr: DynamoInstruction,
            commutative: Boolean,
            emitOp: (X86_64XmmRegister, X86_64XmmRegister) -> Unit
        ) {
            val physD = physFpOrNull(instr.dst)
            val physA = physFpOrNull(instr.srcA)
            val physB = physFpOrNull(instr.srcB)

            if (physD != null && isFpClass(instr.srcA) && isFpClass(instr.srcB)) {
                when {
                    physA == physD -> {
                        val rhs = if (physB != null) physB else {
                            loadFp(X86_64XmmRegister.XMM1, instr.srcB)
                            X86_64XmmRegister.XMM1
                        }
                        emitOp(physD, rhs)
                    }
                    physB == physD && commutative -> {
                        val lhs = if (physA != null) physA else {
                            loadFp(X86_64XmmRegister.XMM1, instr.srcA)
                            X86_64XmmRegister.XMM1
                        }
                        emitOp(physD, lhs)
                    }
                    physB == physD -> {
                        loadFp(X86_64XmmRegister.XMM0, instr.srcA)
                        emitOp(X86_64XmmRegister.XMM0, physB)
                        asm.movsdRegReg(physD, X86_64XmmRegister.XMM0)
                    }
                    else -> {
                        loadFp(physD, instr.srcA)
                        val rhs = if (physB != null) physB else {
                            loadFp(X86_64XmmRegister.XMM1, instr.srcB)
                            X86_64XmmRegister.XMM1
                        }
                        emitOp(physD, rhs)
                    }
                }
                if (fn.registerTypes[instr.dst] == DynamoType.F32) {
                    asm.cvtsd2ss(physD, physD)
                    asm.cvtss2sd(physD, physD)
                }
                return
            }

            loadFpOperand(blockId, pos, X86_64XmmRegister.XMM0, instr.srcA, instr.line)
            if (isObjClass(instr.srcB)) {
                asm.movsdStoreDisp(frameReg, NativeFrameLayout.SLOT_RESERVED * 8, X86_64XmmRegister.XMM0)
                loadFpOperand(blockId, pos, X86_64XmmRegister.XMM1, instr.srcB, instr.line)
                asm.movsdLoadDisp(X86_64XmmRegister.XMM0, frameReg, NativeFrameLayout.SLOT_RESERVED * 8)
            } else {
                loadFpOperand(blockId, pos, X86_64XmmRegister.XMM1, instr.srcB, instr.line)
            }
            emitOp(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM1)
            storeFpResult(blockId, pos, instr.dst, X86_64XmmRegister.XMM0, instr.line)
        }

        private fun boxValueRegisterResult(
            blockId: Int,
            pos: Int,
            boxKind: Int,
            valGpr: X86_64Register,
            dstReg: Int,
            line: Int,
            noThrow: Boolean = false,
            skipFlush: Boolean = false
        ) {
            val liveRegs = liveAllocatedRegsAt(pos)
            if (!skipFlush) {
                val mayCatchHere = !noThrow && regionsByBlock[blockId].isNotEmpty()
                if (mayCatchHere) {
                    flushRegList(liveRegs)
                } else {
                    flushRegList(liveRegs.filter { isCallerSavedReg(it) })
                }
            }
            if (!noThrow) {
                emitRecordPcAndBlock(blockId, line)
            }
            val arg2Reg = abi.argGprs[2]
            if (valGpr != arg2Reg) {
                asm.movRegReg(arg2Reg, valGpr)
            }
            asm.movRegReg(abi.argGprs[0], frameReg)
            emitMovImmAuto(abi.argGprs[1], boxKind.toLong())
            emitMovImmAuto(abi.argGprs[3], dstReg.toLong())
            asm.movLoadDisp(X86_64Register.R11, frameReg, NativeFrameLayout.SLOT_CALL_TABLE * 8)
            asm.movLoadDisp(X86_64Register.R11, X86_64Register.R11, NativeFrameLayout.FN_BOX * 8)
            asm.callReg(X86_64Register.R11)
            if (!noThrow) {
                emitExceptionCheck(blockId)
            }
            reloadLiveRegs(liveRegs, skipReg = dstReg, callerSavedOnly = true)
        }

        private fun emitConditionalBranch(
            blockId: Int,
            pos: Int,
            instr: DynamoInstruction,
            jumpIfTrue: Boolean
        ) {
            val trueBlock = instr.targetBlock
            val falseBlock = instr.falseBlock
            val trueBounce = asm.createLabel("br_true")
            val falseBounce = asm.createLabel("br_false")
            when {
                isIntClass(instr.srcA) -> {
                    val phys = physIntOrNull(instr.srcA)
                    val reg = phys ?: X86_64Register.RAX.also { loadInt(it, instr.srcA) }
                    asm.testRegReg(reg, reg)
                    asm.jcc(if (jumpIfTrue) X86_64Condition.NZ else X86_64Condition.Z, trueBounce)
                    asm.jmp(falseBounce)
                }
                isFpClass(instr.srcA) -> {
                    loadFp(X86_64XmmRegister.XMM0, instr.srcA)
                    asm.xorRegReg(X86_64Register.RAX, X86_64Register.RAX)
                    asm.movqGprToXmm(X86_64XmmRegister.XMM1, X86_64Register.RAX)
                    asm.ucomisd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM1)
                    asm.jcc(if (jumpIfTrue) X86_64Condition.NZ else X86_64Condition.Z, trueBounce)
                    asm.jmp(falseBounce)
                }
                else -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_IS_TRUTHY,
                        listOf(ArgValue.FramePtr, ArgValue.Imm(instr.srcA.toLong())),
                        line = instr.line,
                        preserveReturnInR10 = true,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA)
                    )
                    asm.testRegReg(X86_64Register.R10, X86_64Register.R10)
                    asm.jcc(if (jumpIfTrue) X86_64Condition.NZ else X86_64Condition.Z, trueBounce)
                    asm.jmp(falseBounce)
                }
            }
            asm.bind(trueBounce)
            emitJumpToBlock(blockId, pos, trueBlock, instr.line)
            asm.bind(falseBounce)
            emitJumpToBlock(blockId, pos, falseBlock, instr.line)
        }

        private fun cmpToX64IntCond(pred: DynamoCmpPredicate): X86_64Condition = when (pred) {
            DynamoCmpPredicate.EQ -> X86_64Condition.E
            DynamoCmpPredicate.NE -> X86_64Condition.NE
            DynamoCmpPredicate.LT -> X86_64Condition.L
            DynamoCmpPredicate.LE -> X86_64Condition.LE
            DynamoCmpPredicate.GT -> X86_64Condition.G
            DynamoCmpPredicate.GE -> X86_64Condition.GE
        }
    }

    private class AArch64Backend(
        fn: DynamoFunctionDecl,
        private val abi: NativeCallingConvention.AArch64Abi,
        allocation: DynamoRegisterAllocation,
        intervals: List<DynamoLiveInterval>,
        typePoolMap: Map<DynamoType, Int>,
        paramSlotTypes: Array<DynamoType>,
        frameSlotMap: IntArray,
        frameRegSlotCount: Int,
        moduleContext: NativeModuleCompileContext?,
        pcTable: MutableList<NativePcFrameEntry>
    ) : BackendBase(
        fn, allocation, intervals, typePoolMap, paramSlotTypes,
        frameSlotMap, frameRegSlotCount, moduleContext, pcTable
    ) {

        private val asm = AArch64Assembler()
        private val frameReg = AArch64Register.X19
        private val argsReg = AArch64Register.X20

        private val intPool = ARM64_ALLOC_GPRS
        private val fpPool = ARM64_ALLOC_FPS

        private val blockLabels = Array(fn.blocks.size) { b -> asm.createLabel("bb_${b}_${fn.blocks[b].label}") }
        private val catchPadLabels = HashMap<Int, NativeLabel>()
        private val finallyPadLabels = HashMap<Int, NativeLabel>()
        private val epilogueLabel = asm.createLabel("epilogue")

        private val calleeSavedGprPairsToSave: List<Pair<AArch64Register, AArch64Register>> = run {
            val used = HashSet<AArch64Register>()
            for ((vReg, physIdx) in allocation.virtualToPhysical) {
                if (isIntClass(vReg)) {
                    used.add(intPool[physIdx])
                }
            }
            val pairs = ArrayList<Pair<AArch64Register, AArch64Register>>(5)
            pairs.add(AArch64Register.X19 to AArch64Register.X20)
            val optionalPairs = listOf(
                AArch64Register.X21 to AArch64Register.X22,
                AArch64Register.X23 to AArch64Register.X24,
                AArch64Register.X25 to AArch64Register.X26,
                AArch64Register.X27 to AArch64Register.X28
            )
            for (pair in optionalPairs) {
                if (pair.first in used || pair.second in used) {
                    pairs.add(pair)
                }
            }
            pairs
        }

        private val calleeSavedFpsUsed: List<AArch64FpRegister> = run {
            val used = HashSet<AArch64FpRegister>()
            for ((vReg, physIdx) in allocation.virtualToPhysical) {
                if (isFpClass(vReg)) {
                    used.add(fpPool[physIdx])
                }
            }
            used.sortedBy { it.code }
        }
        private val fpSaveBytes: Int = if (calleeSavedFpsUsed.isEmpty()) 0 else alignUp16(calleeSavedFpsUsed.size * 8)
        private val calleeArgsOffset = fpSaveBytes
        private val calleeFrameOffset = fpSaveBytes + maxDirectCalleeArgsBytes
        private val spReserveBytes = fpSaveBytes + maxDirectCalleeArgsBytes + maxDirectCalleeFrameBytes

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
                storeFrameHeaderSlot(NativeFrameLayout.SLOT_EXC_FLAG, AArch64Register.XZR)
                reloadLiveRegs(liveAllocatedRegsAt(blockStart[catchBlock]))
                asm.b(blockLabels[catchBlock])
            }
            for (finBlock in finallyBlocks.sorted()) {
                val padLabel = finallyPadLabels[finBlock] ?: continue
                asm.bind(padLabel)
                storeFrameHeaderSlot(NativeFrameLayout.SLOT_EXC_FLAG, AArch64Register.XZR)
                reloadLiveRegs(liveAllocatedRegsAt(blockStart[finBlock]))
                asm.b(blockLabels[finBlock])
            }

            asm.bind(epilogueLabel)
            emitEpilogue()
            return asm.toByteArray()
        }

        private fun adjustSpSub(bytes: Int) {
            var remaining = bytes
            while (remaining > 4080) {
                asm.subImm(AArch64Register.SP, AArch64Register.SP, 4080)
                remaining -= 4080
            }
            if (remaining > 0) {
                asm.subImm(AArch64Register.SP, AArch64Register.SP, remaining)
            }
        }

        private fun adjustSpAdd(bytes: Int) {
            var remaining = bytes
            while (remaining > 4080) {
                asm.addImm(AArch64Register.SP, AArch64Register.SP, 4080)
                remaining -= 4080
            }
            if (remaining > 0) {
                asm.addImm(AArch64Register.SP, AArch64Register.SP, remaining)
            }
        }

        private fun emitPrologue() {
            asm.stpPreIndex(AArch64Register.X29, AArch64Register.X30, AArch64Register.SP, -16)
            asm.movSp(AArch64Register.X29, AArch64Register.SP)
            for ((r1, r2) in calleeSavedGprPairsToSave) {
                asm.stpPreIndex(r1, r2, AArch64Register.SP, -16)
            }
            if (spReserveBytes > 0) {
                adjustSpSub(spReserveBytes)
                for ((idx, fp) in calleeSavedFpsUsed.withIndex()) {
                    asm.strFp(fp, AArch64Register.SP, idx * 8)
                }
            }
            asm.movReg(frameReg, abi.argGprs[0])
            asm.movReg(argsReg, abi.argGprs[1])
        }

        private fun emitEpilogue() {
            if (spReserveBytes > 0) {
                for ((idx, fp) in calleeSavedFpsUsed.withIndex()) {
                    asm.ldrFp(fp, AArch64Register.SP, idx * 8)
                }
                adjustSpAdd(spReserveBytes)
            }
            for ((r1, r2) in calleeSavedGprPairsToSave.asReversed()) {
                asm.ldpPostIndex(r1, r2, AArch64Register.SP, 16)
            }
            asm.ldpPostIndex(AArch64Register.X29, AArch64Register.X30, AArch64Register.SP, 16)
            asm.ret()
        }

        private fun physIntOrNull(vReg: Int): AArch64Register? {
            if (!isIntClass(vReg)) return null
            val phys = allocation.virtualToPhysical[vReg] ?: return null
            return intPool[phys]
        }

        private fun physFpOrNull(vReg: Int): AArch64FpRegister? {
            if (!isFpClass(vReg)) return null
            val phys = allocation.virtualToPhysical[vReg] ?: return null
            return fpPool[phys]
        }

        private fun loadGprOffset(dst: AArch64Register, base: AArch64Register, offsetBytes: Int) {
            if (offsetBytes in 0..32760 && offsetBytes % 8 == 0) {
                asm.ldrImm(dst, base, offsetBytes)
            } else {
                if (base == AArch64Register.SP) {
                    asm.movSp(AArch64Register.X17, AArch64Register.SP)
                    asm.movImm64(AArch64Register.X15, offsetBytes.toLong())
                    asm.addReg(AArch64Register.X17, AArch64Register.X17, AArch64Register.X15)
                } else {
                    asm.movImm64(AArch64Register.X17, offsetBytes.toLong())
                    asm.addReg(AArch64Register.X17, base, AArch64Register.X17)
                }
                asm.ldrImm(dst, AArch64Register.X17, 0)
            }
        }

        private fun storeGprOffset(src: AArch64Register, base: AArch64Register, offsetBytes: Int) {
            if (offsetBytes in 0..32760 && offsetBytes % 8 == 0) {
                asm.strImm(src, base, offsetBytes)
            } else {
                if (base == AArch64Register.SP) {
                    asm.movSp(AArch64Register.X17, AArch64Register.SP)
                    asm.movImm64(AArch64Register.X15, offsetBytes.toLong())
                    asm.addReg(AArch64Register.X17, AArch64Register.X17, AArch64Register.X15)
                } else {
                    asm.movImm64(AArch64Register.X17, offsetBytes.toLong())
                    asm.addReg(AArch64Register.X17, base, AArch64Register.X17)
                }
                asm.strImm(src, AArch64Register.X17, 0)
            }
        }

        private fun loadFpOffset(dst: AArch64FpRegister, base: AArch64Register, offsetBytes: Int) {
            if (offsetBytes in 0..32760 && offsetBytes % 8 == 0) {
                asm.ldrFp(dst, base, offsetBytes)
            } else {
                if (base == AArch64Register.SP) {
                    asm.movSp(AArch64Register.X17, AArch64Register.SP)
                    asm.movImm64(AArch64Register.X15, offsetBytes.toLong())
                    asm.addReg(AArch64Register.X17, AArch64Register.X17, AArch64Register.X15)
                } else {
                    asm.movImm64(AArch64Register.X17, offsetBytes.toLong())
                    asm.addReg(AArch64Register.X17, base, AArch64Register.X17)
                }
                asm.ldrFp(dst, AArch64Register.X17, 0)
            }
        }

        private fun storeFpOffset(src: AArch64FpRegister, base: AArch64Register, offsetBytes: Int) {
            if (offsetBytes in 0..32760 && offsetBytes % 8 == 0) {
                asm.strFp(src, base, offsetBytes)
            } else {
                if (base == AArch64Register.SP) {
                    asm.movSp(AArch64Register.X17, AArch64Register.SP)
                    asm.movImm64(AArch64Register.X15, offsetBytes.toLong())
                    asm.addReg(AArch64Register.X17, AArch64Register.X17, AArch64Register.X15)
                } else {
                    asm.movImm64(AArch64Register.X17, offsetBytes.toLong())
                    asm.addReg(AArch64Register.X17, base, AArch64Register.X17)
                }
                asm.strFp(src, AArch64Register.X17, 0)
            }
        }

        private fun leaGprOffset(dst: AArch64Register, base: AArch64Register, offsetBytes: Int) {
            when {
                offsetBytes == 0 -> if (dst != base) asm.movReg(dst, base)
                offsetBytes in 0..4095 -> asm.addImm(dst, base, offsetBytes)
                else -> {
                    asm.movImm64(AArch64Register.X15, offsetBytes.toLong())
                    asm.addReg(dst, base, AArch64Register.X15)
                }
            }
        }

        private fun leaSpOffset(dst: AArch64Register, offsetBytes: Int) {
            if (offsetBytes in 0..4095) {
                asm.addImm(dst, AArch64Register.SP, offsetBytes)
            } else {
                asm.movSp(dst, AArch64Register.SP)
                asm.movImm64(AArch64Register.X17, offsetBytes.toLong())
                asm.addReg(dst, dst, AArch64Register.X17)
            }
        }

        private fun storeFrameHeaderSlot(slot: Int, src: AArch64Register) {
            asm.strImm(src, frameReg, slot * 8)
        }

        private fun loadFrameHeaderSlot(dst: AArch64Register, slot: Int) {
            asm.ldrImm(dst, frameReg, slot * 8)
        }

        private fun loadInt(dst: AArch64Register, vReg: Int) {
            val phys = physIntOrNull(vReg)
            if (phys != null) {
                if (phys != dst) asm.movReg(dst, phys)
            } else {
                loadGprOffset(dst, frameReg, frameSlotOffset(vReg))
            }
        }

        private fun storeInt(vReg: Int, src: AArch64Register) {
            normalizeIntInGpr(fn.registerTypes[vReg], src)
            val phys = physIntOrNull(vReg)
            if (phys != null) {
                if (phys != src) asm.movReg(phys, src)
            } else {
                storeGprOffset(src, frameReg, frameSlotOffset(vReg))
            }
        }

        private fun normalizeIntInGpr(type: DynamoType, reg: AArch64Register) {
            when (type) {
                DynamoType.Bool -> {
                    asm.cmpImm(reg, 0)
                    asm.cset(reg, AArch64Condition.NE)
                }
                DynamoType.I8 -> asm.sxtb(reg, reg)
                DynamoType.U8 -> asm.andImmByteMask(reg, reg)
                DynamoType.I16 -> asm.sxth(reg, reg)
                DynamoType.I32 -> asm.sxtw(reg, reg)
                else -> Unit
            }
        }

        private fun loadFp(dst: AArch64FpRegister, vReg: Int) {
            val phys = physFpOrNull(vReg)
            if (phys != null) {
                if (phys != dst) asm.fmovReg(dst, phys)
            } else {
                loadFpOffset(dst, frameReg, frameSlotOffset(vReg))
            }
        }

        private fun storeFp(vReg: Int, src: AArch64FpRegister) {
            if (fn.registerTypes[vReg] == DynamoType.F32) {
                asm.fcvtDToS(src, src)
                asm.fcvtSToD(src, src)
            }
            val phys = physFpOrNull(vReg)
            if (phys != null) {
                if (phys != src) asm.fmovReg(phys, src)
            } else {
                storeFpOffset(src, frameReg, frameSlotOffset(vReg))
            }
        }

        private fun loadFrameRaw(dst: AArch64Register, vReg: Int) {
            loadGprOffset(dst, frameReg, frameSlotOffset(vReg))
        }

        private fun storeFrameRaw(vReg: Int, src: AArch64Register) {
            storeGprOffset(src, frameReg, frameSlotOffset(vReg))
        }

        private fun flushRegList(regs: Collection<Int>) {
            for (vReg in regs) {
                val intPhys = physIntOrNull(vReg)
                if (intPhys != null) {
                    storeGprOffset(intPhys, frameReg, frameSlotOffset(vReg))
                    continue
                }
                val fpPhys = physFpOrNull(vReg)
                if (fpPhys != null) {
                    storeFpOffset(fpPhys, frameReg, frameSlotOffset(vReg))
                }
            }
        }

        private fun reloadLiveRegs(liveRegs: List<Int>, skipReg: Int = -1) {
            for (vReg in liveRegs) {
                if (vReg == skipReg) continue
                val intPhys = physIntOrNull(vReg)
                if (intPhys != null) {
                    loadGprOffset(intPhys, frameReg, frameSlotOffset(vReg))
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
                asm.movImm64(AArch64Register.X9, argRegs[i].toLong())
                storeGprOffset(AArch64Register.X9, frameReg, argStagingOffset(i))
            }
        }

        private fun emitRecordPcAndBlock(blockId: Int, line: Int) {
            val pcOffset = asm.buffer.size
            recordPcEntry(pcOffset, blockId, line)
            asm.movImm64(AArch64Register.X9, pcOffset.toLong())
            storeFrameHeaderSlot(NativeFrameLayout.SLOT_CUR_PC, AArch64Register.X9)
            if (fn.tryRegions.isNotEmpty()) {
                asm.movImm64(AArch64Register.X9, blockId.toLong())
                storeFrameHeaderSlot(NativeFrameLayout.SLOT_CUR_BLOCK, AArch64Register.X9)
            }
        }

        private fun emitTrampolineCall(
            blockId: Int,
            pos: Int,
            tableIndex: Int,
            args: List<ArgValue>,
            line: Int = -1,
            skipReloadReg: Int = -1,
            preserveReturnInX10: Boolean = false,
            noThrow: Boolean = false,
            inputRegsReadByTrampoline: IntArray = IntArray(0),
            dstWrittenByTrampoline: Int = -1
        ) {
            require(args.size <= abi.argGprs.size) { "Too many trampoline args for AArch64: ${args.size}" }
            val liveRegs = liveAllocatedRegsAt(pos)
            val mayCatchHere = !noThrow && regionsByBlock[blockId].isNotEmpty()
            // On AArch64 all ARM64_ALLOC_GPRS (X21..X28) and ARM64_ALLOC_FPS (D8..D15) are callee-saved!
            if (mayCatchHere) {
                flushRegList(liveRegs)
            } else {
                val toFlush = ArrayList<Int>()
                for (r in inputRegsReadByTrampoline) {
                    if (r >= 0 && isAllocatableClass(r) && r in allocation.virtualToPhysical) {
                        toFlush.add(r)
                    }
                }
                if (toFlush.isNotEmpty()) flushRegList(toFlush)
            }

            if (!noThrow) {
                emitRecordPcAndBlock(blockId, line)
            }

            for ((idx, arg) in args.withIndex()) {
                val reg = abi.argGprs[idx]
                when (arg) {
                    ArgValue.FramePtr -> asm.movReg(reg, frameReg)
                    is ArgValue.Imm -> asm.movImm64(reg, arg.value)
                }
            }

            loadFrameHeaderSlot(AArch64Register.X16, NativeFrameLayout.SLOT_CALL_TABLE)
            asm.ldrImm(AArch64Register.X16, AArch64Register.X16, tableIndex * 8)
            asm.blr(AArch64Register.X16)

            if (preserveReturnInX10) {
                asm.movReg(AArch64Register.X10, AArch64Register.X0)
            }

            if (!noThrow) {
                emitExceptionCheck(blockId)
            }

            // Only reload dstReg if written to frame by trampoline (callee-saved regs are ABI-preserved!).
            if (dstWrittenByTrampoline >= 0 && dstWrittenByTrampoline != skipReloadReg &&
                dstWrittenByTrampoline in allocation.virtualToPhysical
            ) {
                val intPhys = physIntOrNull(dstWrittenByTrampoline)
                if (intPhys != null) {
                    loadGprOffset(intPhys, frameReg, frameSlotOffset(dstWrittenByTrampoline))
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
            loadFrameHeaderSlot(AArch64Register.X11, NativeFrameLayout.SLOT_EXC_FLAG)
            asm.cbz(AArch64Register.X11, noExc)

            val candidateTargets = regionsByBlock[blockId]
            if (candidateTargets.isEmpty()) {
                asm.b(epilogueLabel)
            } else {
                loadFrameHeaderSlot(AArch64Register.X11, NativeFrameLayout.SLOT_CATCH_BLOCK)
                for (target in candidateTargets) {
                    val pad = catchPadLabels[target] ?: finallyPadLabels[target] ?: continue
                    asm.movImm64(AArch64Register.X12, target.toLong())
                    asm.cmpReg(AArch64Register.X11, AArch64Register.X12)
                    asm.bCond(AArch64Condition.EQ, pad)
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
                asm.movReg(abi.argGprs[0], frameReg)
                asm.movImm64(abi.argGprs[1], fromBlock.toLong())
                asm.movImm64(abi.argGprs[2], targetBlock.toLong())
                loadFrameHeaderSlot(AArch64Register.X16, NativeFrameLayout.SLOT_CALL_TABLE)
                asm.ldrImm(AArch64Register.X16, AArch64Register.X16, NativeFrameLayout.FN_FINALLY_BRANCH * 8)
                asm.blr(AArch64Register.X16)

                asm.movImm64(AArch64Register.X11, -1L)
                asm.cmpReg(AArch64Register.X0, AArch64Register.X11)
                val notDone = asm.createLabel("fin_not_done")
                asm.bCond(AArch64Condition.NE, notDone)
                loadFrameHeaderSlot(AArch64Register.X0, NativeFrameLayout.SLOT_RESERVED)
                asm.b(epilogueLabel)
                asm.bind(notDone)
                asm.movReg(AArch64Register.X10, AArch64Register.X0)
                for (cand in finallyDispatchTargetsByBlock[fromBlock]) {
                    val nextLbl = asm.createLabel("fin_next_$cand")
                    asm.movImm64(AArch64Register.X11, cand.toLong())
                    asm.cmpReg(AArch64Register.X10, AArch64Register.X11)
                    asm.bCond(AArch64Condition.NE, nextLbl)
                    reloadLiveRegs(liveAllocatedRegsAt(blockStart[cand]))
                    asm.b(blockLabels[cand])
                    asm.bind(nextLbl)
                }
                asm.b(blockLabels[targetBlock])
                return
            }

            if (targetBlock <= fromBlock && (hasAnyObjRefReg || hasAnyTrampolineOrCall)) {
                val skipReset = asm.createLabel("skip_handle_reset")
                loadFrameHeaderSlot(AArch64Register.X10, NativeFrameLayout.SLOT_HANDLE_COUNT_PTR)
                asm.cbz(AArch64Register.X10, skipReset)
                asm.ldrImm(AArch64Register.X10, AArch64Register.X10, 0)
                loadFrameHeaderSlot(AArch64Register.X11, NativeFrameLayout.SLOT_HANDLE_LIMIT)
                asm.cmpReg(AArch64Register.X10, AArch64Register.X11)
                asm.bCond(AArch64Condition.LE, skipReset)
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
                    val raw = resolveIntConst(instr).toInt().toLong()
                    if (isIntClass(instr.dst)) {
                        asm.movImm64(AArch64Register.X9, raw)
                        storeInt(instr.dst, AArch64Register.X9)
                    } else if (isFpClass(instr.dst)) {
                        asm.movImm64(AArch64Register.X9, raw.toDouble().toRawBits())
                        asm.fmovFromGpr(AArch64FpRegister.D0, AArch64Register.X9)
                        storeFp(instr.dst, AArch64FpRegister.D0)
                    } else {
                        emitTrampolineCall(
                            blockId, pos, NativeFrameLayout.FN_BOX,
                            listOf(
                                ArgValue.FramePtr,
                                ArgValue.Imm(NativeFrameLayout.BOX_KIND_I32.toLong()),
                                ArgValue.Imm(raw),
                                ArgValue.Imm(instr.dst.toLong())
                            ),
                            noThrow = true
                        )
                    }
                }

                DynamoOpcode.CONST_I64 -> {
                    val raw = resolveIntConst(instr)
                    if (isIntClass(instr.dst)) {
                        asm.movImm64(AArch64Register.X9, raw)
                        storeInt(instr.dst, AArch64Register.X9)
                    } else if (isFpClass(instr.dst)) {
                        asm.movImm64(AArch64Register.X9, raw.toDouble().toRawBits())
                        asm.fmovFromGpr(AArch64FpRegister.D0, AArch64Register.X9)
                        storeFp(instr.dst, AArch64FpRegister.D0)
                    } else {
                        emitTrampolineCall(
                            blockId, pos, NativeFrameLayout.FN_BOX,
                            listOf(
                                ArgValue.FramePtr,
                                ArgValue.Imm(NativeFrameLayout.BOX_KIND_I64.toLong()),
                                ArgValue.Imm(raw),
                                ArgValue.Imm(instr.dst.toLong())
                            ),
                            noThrow = true
                        )
                    }
                }

                DynamoOpcode.CONST_F64 -> {
                    val bits = resolveDoubleConst(instr).toRawBits()
                    if (isFpClass(instr.dst)) {
                        asm.movImm64(AArch64Register.X9, bits)
                        asm.fmovFromGpr(AArch64FpRegister.D0, AArch64Register.X9)
                        storeFp(instr.dst, AArch64FpRegister.D0)
                    } else if (isIntClass(instr.dst)) {
                        asm.movImm64(AArch64Register.X9, Double.fromBits(bits).toLong())
                        storeInt(instr.dst, AArch64Register.X9)
                    } else {
                        emitTrampolineCall(
                            blockId, pos, NativeFrameLayout.FN_BOX,
                            listOf(
                                ArgValue.FramePtr,
                                ArgValue.Imm(NativeFrameLayout.BOX_KIND_F64.toLong()),
                                ArgValue.Imm(bits),
                                ArgValue.Imm(instr.dst.toLong())
                            ),
                            noThrow = true
                        )
                    }
                }

                DynamoOpcode.CONST_BOOL -> {
                    val raw = if (instr.immBool) 1L else 0L
                    if (isIntClass(instr.dst)) {
                        asm.movImm64(AArch64Register.X9, raw)
                        storeInt(instr.dst, AArch64Register.X9)
                    } else if (isFpClass(instr.dst)) {
                        asm.movImm64(AArch64Register.X9, (if (instr.immBool) 1.0 else 0.0).toRawBits())
                        asm.fmovFromGpr(AArch64FpRegister.D0, AArch64Register.X9)
                        storeFp(instr.dst, AArch64FpRegister.D0)
                    } else {
                        emitTrampolineCall(
                            blockId, pos, NativeFrameLayout.FN_BOX,
                            listOf(
                                ArgValue.FramePtr,
                                ArgValue.Imm(NativeFrameLayout.BOX_KIND_BOOL.toLong()),
                                ArgValue.Imm(raw),
                                ArgValue.Imm(instr.dst.toLong())
                            ),
                            noThrow = true
                        )
                    }
                }

                DynamoOpcode.CONST_STR -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CONST_STR,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.constIndex.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        noThrow = true,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.CONST_BYTES -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CONST_BYTES,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.constIndex.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        noThrow = true,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.LOAD_PRECOMPILED_REGEX -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_LOAD_PRECOMPILED_REGEX,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.constIndex.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.LOAD_FORMAT_TEMPLATE -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_LOAD_FORMAT_TEMPLATE,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.constIndex.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.LOAD_PRECOMPILED_OBJECT -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_LOAD_PRECOMPILED_OBJECT,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.constIndex.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.CONST_NULL -> {
                    when {
                        isObjClass(instr.dst) -> storeFrameRaw(instr.dst, AArch64Register.XZR)
                        isIntClass(instr.dst) -> {
                            asm.movImm64(AArch64Register.X9, 0L)
                            storeInt(instr.dst, AArch64Register.X9)
                        }
                        else -> {
                            asm.fmovFromGpr(AArch64FpRegister.D0, AArch64Register.XZR)
                            storeFp(instr.dst, AArch64FpRegister.D0)
                        }
                    }
                }

                DynamoOpcode.LOAD_PARAM -> {
                    val idx = instr.immLong.toInt()
                    val argOffset = idx * 8
                    val slotType = paramSlotTypes.getOrElse(idx) { DynamoType.Dynamic }
                    val slotCls = DynamoRegisterClass.fromType(slotType)
                    val dstCls = DynamoRegisterClass.fromType(fn.registerTypes[instr.dst])
                    if (slotCls == dstCls) {
                        when (dstCls) {
                            DynamoRegisterClass.INT_GPR -> {
                                val phys = physIntOrNull(instr.dst)
                                if (phys != null) {
                                    loadGprOffset(phys, argsReg, argOffset)
                                    normalizeIntInGpr(fn.registerTypes[instr.dst], phys)
                                } else {
                                    loadGprOffset(AArch64Register.X9, argsReg, argOffset)
                                    storeInt(instr.dst, AArch64Register.X9)
                                }
                            }
                            DynamoRegisterClass.FP_REG -> {
                                val phys = physFpOrNull(instr.dst)
                                if (phys != null && fn.registerTypes[instr.dst] != DynamoType.F32) {
                                    loadFpOffset(phys, argsReg, argOffset)
                                } else {
                                    loadFpOffset(AArch64FpRegister.D0, argsReg, argOffset)
                                    storeFp(instr.dst, AArch64FpRegister.D0)
                                }
                            }
                            DynamoRegisterClass.OBJ_REF -> {
                                loadGprOffset(AArch64Register.X9, argsReg, argOffset)
                                storeFrameRaw(instr.dst, AArch64Register.X9)
                            }
                        }
                    } else {
                        loadGprOffset(AArch64Register.X9, argsReg, argOffset)
                        storeFrameRaw(instr.dst, AArch64Register.X9)
                    }
                }

                DynamoOpcode.LOAD_THIS -> {
                    loadFrameHeaderSlot(AArch64Register.X9, NativeFrameLayout.SLOT_RECEIVER_HANDLE)
                    if (isObjClass(instr.dst)) {
                        storeFrameRaw(instr.dst, AArch64Register.X9)
                    } else if (isIntClass(instr.dst)) {
                        storeInt(instr.dst, AArch64Register.X9)
                    } else {
                        asm.fmovFromGpr(AArch64FpRegister.D0, AArch64Register.X9)
                        storeFp(instr.dst, AArch64FpRegister.D0)
                    }
                }

                DynamoOpcode.ADD_I64 -> emitBinaryI64Direct(blockId, pos, instr) { d, a, b -> asm.addReg(d, a, b) }
                DynamoOpcode.SUB_I64 -> emitBinaryI64Direct(blockId, pos, instr) { d, a, b -> asm.subReg(d, a, b) }
                DynamoOpcode.MUL_I64 -> emitBinaryI64Direct(blockId, pos, instr) { d, a, b -> asm.mul(d, a, b) }
                DynamoOpcode.AND_I64 -> emitBinaryI64Direct(blockId, pos, instr) { d, a, b -> asm.andReg(d, a, b) }
                DynamoOpcode.OR_I64 -> emitBinaryI64Direct(blockId, pos, instr) { d, a, b -> asm.orrReg(d, a, b) }
                DynamoOpcode.XOR_I64 -> emitBinaryI64Direct(blockId, pos, instr) { d, a, b -> asm.eorReg(d, a, b) }
                DynamoOpcode.SHL_I64 -> emitBinaryI64Direct(blockId, pos, instr) { d, a, b -> asm.lslv(d, a, b) }
                DynamoOpcode.SHR_I64 -> emitBinaryI64Direct(blockId, pos, instr) { d, a, b -> asm.asrv(d, a, b) }
                DynamoOpcode.USHR_I64 -> emitBinaryI64Direct(blockId, pos, instr) { d, a, b -> asm.lsrv(d, a, b) }

                DynamoOpcode.DIV_I64, DynamoOpcode.REM_I64 -> emitDivRemI64(blockId, pos, instr)

                DynamoOpcode.NEG_I64 -> {
                    val physD = physIntOrNull(instr.dst)
                    val physA = physIntOrNull(instr.srcA)
                    if (physD != null && isIntClass(instr.srcA)) {
                        val src = physA ?: AArch64Register.X9.also { loadInt(it, instr.srcA) }
                        asm.neg(physD, src)
                        normalizeIntInGpr(fn.registerTypes[instr.dst], physD)
                    } else {
                        loadIntOperand(blockId, pos, AArch64Register.X9, instr.srcA, instr.line)
                        asm.neg(AArch64Register.X9, AArch64Register.X9)
                        storeIntResult(blockId, pos, instr.dst, AArch64Register.X9, instr.line)
                    }
                }

                DynamoOpcode.CMP_I64 -> {
                    val physA = physIntOrNull(instr.srcA)
                    val physB = physIntOrNull(instr.srcB)
                    if (physA != null && physB != null) {
                        asm.cmpReg(physA, physB)
                    } else {
                        loadIntOperand(blockId, pos, AArch64Register.X9, instr.srcA, instr.line)
                        if (!isIntClass(instr.srcB)) {
                            storeFrameHeaderSlot(NativeFrameLayout.SLOT_RESERVED, AArch64Register.X9)
                            loadIntOperand(blockId, pos, AArch64Register.X10, instr.srcB, instr.line)
                            loadFrameHeaderSlot(AArch64Register.X9, NativeFrameLayout.SLOT_RESERVED)
                        } else {
                            loadInt(AArch64Register.X10, instr.srcB)
                        }
                        asm.cmpReg(AArch64Register.X9, AArch64Register.X10)
                    }
                    val physD = physIntOrNull(instr.dst)
                    if (physD != null) {
                        asm.cset(physD, cmpToArm64Cond(instr.predicate))
                    } else {
                        asm.cset(AArch64Register.X9, cmpToArm64Cond(instr.predicate))
                        storeIntResult(blockId, pos, instr.dst, AArch64Register.X9, instr.line)
                    }
                }

                DynamoOpcode.ADD_F64 -> emitBinaryF64Direct(blockId, pos, instr) { d, a, b -> asm.fadd(d, a, b) }
                DynamoOpcode.SUB_F64 -> emitBinaryF64Direct(blockId, pos, instr) { d, a, b -> asm.fsub(d, a, b) }
                DynamoOpcode.MUL_F64 -> emitBinaryF64Direct(blockId, pos, instr) { d, a, b -> asm.fmul(d, a, b) }
                DynamoOpcode.DIV_F64 -> emitBinaryF64Direct(blockId, pos, instr) { d, a, b -> asm.fdiv(d, a, b) }

                DynamoOpcode.REM_F64 -> {
                    loadFpOperand(blockId, pos, AArch64FpRegister.D0, instr.srcA, instr.line)
                    if (isObjClass(instr.srcB)) {
                        asm.fmovToGpr(AArch64Register.X9, AArch64FpRegister.D0)
                        storeFrameHeaderSlot(NativeFrameLayout.SLOT_RESERVED, AArch64Register.X9)
                        loadFpOperand(blockId, pos, AArch64FpRegister.D1, instr.srcB, instr.line)
                        loadFrameHeaderSlot(AArch64Register.X9, NativeFrameLayout.SLOT_RESERVED)
                        asm.fmovFromGpr(AArch64FpRegister.D0, AArch64Register.X9)
                    } else {
                        loadFpOperand(blockId, pos, AArch64FpRegister.D1, instr.srcB, instr.line)
                    }
                    // noThrow leaf trampoline: AArch64 X21..X28 and D8..D15 are all callee-saved.
                    asm.fmovToGpr(abi.argGprs[0], AArch64FpRegister.D0)
                    asm.fmovToGpr(abi.argGprs[1], AArch64FpRegister.D1)
                    loadFrameHeaderSlot(AArch64Register.X16, NativeFrameLayout.SLOT_CALL_TABLE)
                    asm.ldrImm(AArch64Register.X16, AArch64Register.X16, NativeFrameLayout.FN_REM_F64 * 8)
                    asm.blr(AArch64Register.X16)
                    asm.fmovFromGpr(AArch64FpRegister.D0, AArch64Register.X0)
                    storeFpResult(blockId, pos, instr.dst, AArch64FpRegister.D0, instr.line)
                }

                DynamoOpcode.NEG_F64 -> {
                    val physD = physFpOrNull(instr.dst)
                    val physA = physFpOrNull(instr.srcA)
                    if (physD != null && isFpClass(instr.srcA)) {
                        val src = physA ?: AArch64FpRegister.D0.also { loadFp(it, instr.srcA) }
                        asm.fneg(physD, src)
                        if (fn.registerTypes[instr.dst] == DynamoType.F32) {
                            asm.fcvtDToS(physD, physD)
                            asm.fcvtSToD(physD, physD)
                        }
                    } else {
                        loadFpOperand(blockId, pos, AArch64FpRegister.D0, instr.srcA, instr.line)
                        asm.fneg(AArch64FpRegister.D0, AArch64FpRegister.D0)
                        storeFpResult(blockId, pos, instr.dst, AArch64FpRegister.D0, instr.line)
                    }
                }

                DynamoOpcode.CMP_F64 -> {
                    loadFpOperand(blockId, pos, AArch64FpRegister.D0, instr.srcA, instr.line)
                    if (isObjClass(instr.srcB)) {
                        asm.fmovToGpr(AArch64Register.X9, AArch64FpRegister.D0)
                        storeFrameHeaderSlot(NativeFrameLayout.SLOT_RESERVED, AArch64Register.X9)
                        loadFpOperand(blockId, pos, AArch64FpRegister.D1, instr.srcB, instr.line)
                        loadFrameHeaderSlot(AArch64Register.X9, NativeFrameLayout.SLOT_RESERVED)
                        asm.fmovFromGpr(AArch64FpRegister.D0, AArch64Register.X9)
                    } else {
                        loadFpOperand(blockId, pos, AArch64FpRegister.D1, instr.srcB, instr.line)
                    }
                    when (instr.predicate) {
                        DynamoCmpPredicate.EQ -> {
                            asm.fcmp(AArch64FpRegister.D0, AArch64FpRegister.D1)
                            asm.cset(AArch64Register.X9, AArch64Condition.EQ)
                        }
                        DynamoCmpPredicate.NE -> {
                            asm.fcmp(AArch64FpRegister.D0, AArch64FpRegister.D1)
                            asm.cset(AArch64Register.X9, AArch64Condition.NE)
                        }
                        DynamoCmpPredicate.GT -> {
                            asm.fcmp(AArch64FpRegister.D0, AArch64FpRegister.D1)
                            asm.cset(AArch64Register.X9, AArch64Condition.GT)
                        }
                        DynamoCmpPredicate.GE -> {
                            asm.fcmp(AArch64FpRegister.D0, AArch64FpRegister.D1)
                            asm.cset(AArch64Register.X9, AArch64Condition.GE)
                        }
                        DynamoCmpPredicate.LT -> {
                            asm.fcmp(AArch64FpRegister.D1, AArch64FpRegister.D0)
                            asm.cset(AArch64Register.X9, AArch64Condition.GT)
                        }
                        DynamoCmpPredicate.LE -> {
                            asm.fcmp(AArch64FpRegister.D1, AArch64FpRegister.D0)
                            asm.cset(AArch64Register.X9, AArch64Condition.GE)
                        }
                    }
                    storeIntResult(blockId, pos, instr.dst, AArch64Register.X9, instr.line)
                }

                DynamoOpcode.CONV_I64_F64 -> {
                    loadIntOperand(blockId, pos, AArch64Register.X9, instr.srcA, instr.line)
                    asm.scvtf(AArch64FpRegister.D0, AArch64Register.X9)
                    storeFpResult(blockId, pos, instr.dst, AArch64FpRegister.D0, instr.line)
                }

                DynamoOpcode.CONV_F64_I64 -> {
                    loadFpOperand(blockId, pos, AArch64FpRegister.D0, instr.srcA, instr.line)
                    asm.fcvtzs(AArch64Register.X9, AArch64FpRegister.D0)
                    storeIntResult(blockId, pos, instr.dst, AArch64Register.X9, instr.line)
                }

                DynamoOpcode.CONV_I32_I64, DynamoOpcode.CONV_I64_I32 -> {
                    loadIntOperand(blockId, pos, AArch64Register.X9, instr.srcA, instr.line)
                    asm.sxtw(AArch64Register.X9, AArch64Register.X9)
                    storeIntResult(blockId, pos, instr.dst, AArch64Register.X9, instr.line)
                }

                DynamoOpcode.BOX -> {
                    val kind = encodeBoxKind(instr.typeArg)
                    val isPrimBox = kind in NativeFrameLayout.BOX_KIND_BOOL..NativeFrameLayout.BOX_KIND_F32
                    if (isPrimBox && !isObjClass(instr.srcA)) {
                        if (isIntClass(instr.srcA)) {
                            loadInt(AArch64Register.X10, instr.srcA)
                        } else {
                            loadFp(AArch64FpRegister.D0, instr.srcA)
                            asm.fmovToGpr(AArch64Register.X10, AArch64FpRegister.D0)
                        }
                        boxValueRegisterResult(blockId, pos, kind, AArch64Register.X10, instr.dst, instr.line, noThrow = true)
                    } else {
                        emitTrampolineCall(
                            blockId, pos, NativeFrameLayout.FN_BOX,
                            listOf(
                                ArgValue.FramePtr,
                                ArgValue.Imm(kind.toLong()),
                                ArgValue.Imm(instr.srcA.toLong()),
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
                        preserveReturnInX10 = true,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA)
                    )
                    when {
                        isIntClass(instr.dst) -> storeInt(instr.dst, AArch64Register.X10)
                        isFpClass(instr.dst) -> {
                            asm.fmovFromGpr(AArch64FpRegister.D0, AArch64Register.X10)
                            storeFp(instr.dst, AArch64FpRegister.D0)
                        }
                        else -> storeFrameRaw(instr.dst, AArch64Register.X10)
                    }
                }

                DynamoOpcode.DYN_ADD, DynamoOpcode.DYN_SUB, DynamoOpcode.DYN_MUL,
                DynamoOpcode.DYN_DIV, DynamoOpcode.DYN_MOD, DynamoOpcode.DYN_POW,
                DynamoOpcode.DYN_CONCAT, DynamoOpcode.DYN_BIT_AND, DynamoOpcode.DYN_BIT_OR,
                DynamoOpcode.DYN_BIT_XOR, DynamoOpcode.DYN_SHL, DynamoOpcode.DYN_SHR,
                DynamoOpcode.DYN_USHR -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_DYN_BINARY,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.opcode.ordinal.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.srcB.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.STR_CONCAT_N -> {
                    stageArgRegs(instr.argRegs)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_STR_CONCAT_N,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.argRegs.size.toLong()),
                            ArgValue.Imm(0L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = instr.argRegs,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_EQ,
                DynamoOpcode.DYN_STRICT_NE, DynamoOpcode.DYN_LT, DynamoOpcode.DYN_LE,
                DynamoOpcode.DYN_GT, DynamoOpcode.DYN_GE, DynamoOpcode.DYN_SPACESHIP -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_DYN_COMPARE,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.opcode.ordinal.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.srcB.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.DYN_NEG, DynamoOpcode.DYN_POS, DynamoOpcode.DYN_BIT_NOT,
                DynamoOpcode.DYN_NOT, DynamoOpcode.DYN_TO_BOOL, DynamoOpcode.DYN_TYPEOF -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_DYN_UNARY,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.opcode.ordinal.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.DYN_INSTANCEOF -> {
                    val symName = if (instr.symbolIndex >= 0) fn.constantPool.symbols[instr.symbolIndex] else null
                    val knownTypeId = resolveKnownTypeId(symName)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_INSTANCE_OF,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.srcB.toLong()),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(knownTypeId.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.DYN_CAST -> {
                    val targetType = instr.typeArg ?: fn.registerTypes[instr.dst]
                    val typeIdx = typePoolMap.getValue(targetType)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CAST,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(typeIdx.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.NEW_OBJECT -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_NEW_OBJECT,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.NEW_ARRAY -> {
                    stageArgRegs(instr.argRegs)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_NEW_ARRAY,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.argRegs.size.toLong()),
                            ArgValue.Imm(0L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = instr.argRegs,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.NEW_INSTANCE -> {
                    stageArgRegs(instr.argRegs)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_NEW_INSTANCE,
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
                }

                DynamoOpcode.CONSTRUCT -> {
                    stageArgRegs(instr.argRegs)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CONSTRUCT,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.argRegs.size.toLong()),
                            ArgValue.Imm(0L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA) + instr.argRegs,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.GET_FIELD -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_FIELD_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.FIELD_OP_GET.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(-1L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.SET_FIELD -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_FIELD_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.FIELD_OP_SET.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(instr.srcB.toLong()),
                            ArgValue.Imm(-1L)
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB)
                    )
                }

                DynamoOpcode.DELETE_PROP -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_FIELD_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.FIELD_OP_DELETE.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(-1L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.GET_PROP_IC -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_GET_PROP_IC,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.icSlot.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.SET_PROP_IC -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_SET_PROP_IC,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.icSlot.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.srcB.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB)
                    )
                }

                DynamoOpcode.GET_INDEX -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_INDEX_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.INDEX_OP_GET.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.srcB.toLong()),
                            ArgValue.Imm(-1L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.SET_INDEX -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_INDEX_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.INDEX_OP_SET.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.srcB.toLong()),
                            ArgValue.Imm(instr.srcC.toLong()),
                            ArgValue.Imm(-1L)
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB, instr.srcC)
                    )
                }

                DynamoOpcode.DELETE_INDEX -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_INDEX_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.INDEX_OP_DELETE.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.srcB.toLong()),
                            ArgValue.Imm(-1L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.GET_STATIC -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_STATIC_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(0L),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(-1L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.SET_STATIC -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_STATIC_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(1L),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(-1L)
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA)
                    )
                }

                DynamoOpcode.CALL_DIRECT -> emitDirectCall(blockId, pos, instr)

                DynamoOpcode.CALL_VIRTUAL -> {
                    stageArgRegs(instr.argRegs)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CALL_VIRTUAL,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(instr.argRegs.size.toLong()),
                            ArgValue.Imm(0L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA) + instr.argRegs,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.CALL_METHOD_IC -> {
                    stageArgRegs(instr.argRegs)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CALL_METHOD_IC,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.icSlot.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.argRegs.size.toLong()),
                            ArgValue.Imm(0L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA) + instr.argRegs,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.CALL_DYNAMIC -> {
                    stageArgRegs(instr.argRegs)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CALL_DYNAMIC,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.srcB.toLong()),
                            ArgValue.Imm(instr.argRegs.size.toLong()),
                            ArgValue.Imm(0L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB) + instr.argRegs,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.MAKE_CLOSURE -> {
                    stageArgRegs(instr.argRegs)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CLOSURE_OR_CELL,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.CLOSURE_OP_MAKE.toLong()),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(instr.argRegs.size.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = instr.argRegs,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.ALLOC_CELL -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CLOSURE_OR_CELL,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.CELL_OP_ALLOC.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(-1L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = if (instr.srcA >= 0) intArrayOf(instr.srcA) else IntArray(0),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.LOAD_CELL -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CLOSURE_OR_CELL,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.CELL_OP_LOAD.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(-1L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.STORE_CELL -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_CLOSURE_OR_CELL,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.CELL_OP_STORE.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.srcB.toLong()),
                            ArgValue.Imm(-1L)
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA, instr.srcB)
                    )
                }

                DynamoOpcode.LOAD_ENV -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_ENV_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.ENV_OP_LOAD.toLong()),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(-1L),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.STORE_ENV -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_ENV_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.ENV_OP_STORE.toLong()),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(-1L)
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA)
                    )
                }

                DynamoOpcode.DEFINE_ENV -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_ENV_OP,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.ENV_OP_DEFINE.toLong()),
                            ArgValue.Imm(instr.symbolIndex.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(-1L)
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA)
                    )
                }

                DynamoOpcode.JUMP -> emitJumpToBlock(blockId, pos, instr.targetBlock, instr.line)

                DynamoOpcode.BRANCH_IF_TRUE -> emitConditionalBranch(blockId, pos, instr, jumpIfTrue = true)

                DynamoOpcode.BRANCH_IF_FALSE -> emitConditionalBranch(blockId, pos, instr, jumpIfTrue = false)

                DynamoOpcode.GUARD_TYPE -> emitGuardType(blockId, pos, instr)

                DynamoOpcode.SWITCH_TABLE -> {
                    loadIntOperand(blockId, pos, AArch64Register.X9, instr.srcA, instr.line)
                    val caseLabels = Array(instr.switchKeys.size) { asm.createLabel("sw_case_$it") }
                    val defaultCaseLabel = asm.createLabel("sw_default")
                    for (i in instr.switchKeys.indices) {
                        val key = instr.switchKeys[i]
                        asm.movImm64(AArch64Register.X10, key)
                        asm.cmpReg(AArch64Register.X9, AArch64Register.X10)
                        asm.bCond(AArch64Condition.EQ, caseLabels[i])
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
                    asm.movImm64(AArch64Register.X9, retKind)
                    storeFrameHeaderSlot(NativeFrameLayout.SLOT_RETURN_KIND, AArch64Register.X9)
                    when {
                        isIntClass(instr.srcA) -> loadInt(AArch64Register.X0, instr.srcA)
                        isFpClass(instr.srcA) -> {
                            loadFp(AArch64FpRegister.D0, instr.srcA)
                            asm.fmovToGpr(AArch64Register.X0, AArch64FpRegister.D0)
                        }
                        else -> loadFrameRaw(AArch64Register.X0, instr.srcA)
                    }
                    if (needsFinallyCheckOnReturn(blockId)) {
                        emitFinallyReturn(blockId, pos, isVoid = false, retKind = retKind, line = instr.line)
                    } else {
                        asm.b(epilogueLabel)
                    }
                }

                DynamoOpcode.RETURN_VOID -> {
                    storeFrameHeaderSlot(NativeFrameLayout.SLOT_RETURN_KIND, AArch64Register.XZR)
                    if (needsFinallyCheckOnReturn(blockId)) {
                        emitFinallyReturn(blockId, pos, isVoid = true, retKind = NativeFrameLayout.RETURN_VOID, line = instr.line)
                    } else {
                        asm.b(epilogueLabel)
                    }
                }

                DynamoOpcode.THROW -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_THROW,
                        listOf(ArgValue.FramePtr, ArgValue.Imm(instr.srcA.toLong())),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA)
                    )
                }

                DynamoOpcode.CATCH_EXCEPTION -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_READ_CATCH,
                        listOf(ArgValue.FramePtr, ArgValue.Imm(instr.dst.toLong())),
                        line = instr.line,
                        noThrow = true,
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.AWAIT -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_AWAIT,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA),
                        dstWrittenByTrampoline = instr.dst
                    )
                }

                DynamoOpcode.YIELD -> throw UnsupportedOperationException(
                    "YIELD is not supported in NativeIrCompiler"
                )
            }
        }

        private fun emitFinallyReturn(blockId: Int, pos: Int, isVoid: Boolean, retKind: Long, line: Int) {
            storeFrameHeaderSlot(NativeFrameLayout.SLOT_RESERVED, AArch64Register.X0)
            val liveRegs = liveAllocatedRegsAt(pos)
            flushRegList(liveRegs)
            emitRecordPcAndBlock(blockId, line)

            loadFrameHeaderSlot(AArch64Register.X10, NativeFrameLayout.SLOT_RESERVED)
            asm.movReg(abi.argGprs[0], frameReg)
            asm.movImm64(abi.argGprs[1], blockId.toLong())
            asm.movReg(abi.argGprs[2], AArch64Register.X10)
            asm.movImm64(abi.argGprs[3], retKind)
            asm.movImm64(abi.argGprs[4], if (isVoid) 1L else 0L)
            loadFrameHeaderSlot(AArch64Register.X16, NativeFrameLayout.SLOT_CALL_TABLE)
            asm.ldrImm(AArch64Register.X16, AArch64Register.X16, NativeFrameLayout.FN_FINALLY_RETURN * 8)
            asm.blr(AArch64Register.X16)

            val dispatchFin = asm.createLabel("fin_ret_dispatch")
            asm.movImm64(AArch64Register.X11, -1L)
            asm.cmpReg(AArch64Register.X0, AArch64Register.X11)
            asm.bCond(AArch64Condition.NE, dispatchFin)
            loadFrameHeaderSlot(AArch64Register.X0, NativeFrameLayout.SLOT_RESERVED)
            asm.b(epilogueLabel)

            asm.bind(dispatchFin)
            asm.movReg(AArch64Register.X10, AArch64Register.X0)
            for (cand in finallyBlocks.sorted()) {
                val nextLbl = asm.createLabel("fin_ret_next_$cand")
                asm.movImm64(AArch64Register.X11, cand.toLong())
                asm.cmpReg(AArch64Register.X10, AArch64Register.X11)
                asm.bCond(AArch64Condition.NE, nextLbl)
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
                preserveReturnInX10 = true,
                inputRegsReadByTrampoline = intArrayOf(instr.srcA)
            )
            val passLabel = asm.createLabel("guard_pass")
            val failLabel = asm.createLabel("guard_fail")
            asm.cbnz(AArch64Register.X10, passLabel)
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

            loadFrameHeaderSlot(AArch64Register.X16, NativeFrameLayout.SLOT_DIRECT_CALL_TABLE)
            asm.cbz(AArch64Register.X16, fallbackLabel)
            leaGprOffset(
                AArch64Register.X17,
                AArch64Register.X16,
                callee.slot * NativeFrameLayout.DIRECT_CALL_ENTRY_STRIDE_BYTES
            )
            asm.ldar(AArch64Register.X16, AArch64Register.X17)
            asm.cbz(AArch64Register.X16, fallbackLabel)

            val liveRegs = liveAllocatedRegsAt(pos)
            if (regionsByBlock[blockId].isNotEmpty()) {
                flushRegList(liveRegs)
            }

            val pcOffset = asm.buffer.size
            if (!callee.isLeafNoThrowNoAlloc) {
                recordPcEntry(pcOffset, blockId, instr.line)
                asm.movImm64(AArch64Register.X9, pcOffset.toLong())
                storeFrameHeaderSlot(NativeFrameLayout.SLOT_CUR_PC, AArch64Register.X9)
                if (fn.tryRegions.isNotEmpty()) {
                    asm.movImm64(AArch64Register.X9, blockId.toLong())
                    storeFrameHeaderSlot(NativeFrameLayout.SLOT_CUR_BLOCK, AArch64Register.X9)
                }
            }

            // Guard against unbounded native recursion via SLOT_CALL_DEPTH.
            val depthOkLabel = asm.createLabel("direct_depth_ok")
            loadFrameHeaderSlot(AArch64Register.X9, NativeFrameLayout.SLOT_CALL_DEPTH)
            asm.addImm(AArch64Register.X9, AArch64Register.X9, 1)
            asm.movImm64(AArch64Register.X10, NativeFrameLayout.MAX_NATIVE_CALL_DEPTH.toLong())
            asm.cmpReg(AArch64Register.X9, AArch64Register.X10)
            asm.bCond(AArch64Condition.LE, depthOkLabel)
            if (callee.isLeafNoThrowNoAlloc) {
                emitRecordPcAndBlock(blockId, instr.line)
            }
            asm.movReg(abi.argGprs[0], frameReg)
            loadFrameHeaderSlot(AArch64Register.X16, NativeFrameLayout.SLOT_CALL_TABLE)
            asm.ldrImm(AArch64Register.X16, AArch64Register.X16, NativeFrameLayout.FN_THROW_STACK_OVERFLOW * 8)
            asm.blr(AArch64Register.X16)
            emitExceptionCheck(blockId)
            asm.b(epilogueLabel)
            asm.bind(depthOkLabel)
            storeGprOffset(AArch64Register.X9, AArch64Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_CALL_DEPTH * 8)

            // Marshal arguments into [SP + calleeArgsOffset + i*8].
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
                            loadInt(AArch64Register.X9, srcReg)
                            normalizeIntInGpr(expectedType, AArch64Register.X9)
                            storeGprOffset(AArch64Register.X9, AArch64Register.SP, argStackDisp)
                        }
                        DynamoRegisterClass.FP_REG -> {
                            loadFp(AArch64FpRegister.D0, srcReg)
                            if (expectedType == DynamoType.F32 && srcType != DynamoType.F32) {
                                asm.fcvtDToS(AArch64FpRegister.D0, AArch64FpRegister.D0)
                                asm.fcvtSToD(AArch64FpRegister.D0, AArch64FpRegister.D0)
                            }
                            storeFpOffset(AArch64FpRegister.D0, AArch64Register.SP, argStackDisp)
                        }
                        DynamoRegisterClass.OBJ_REF -> {
                            loadFrameRaw(AArch64Register.X9, srcReg)
                            storeGprOffset(AArch64Register.X9, AArch64Register.SP, argStackDisp)
                        }
                    }
                    srcCls == DynamoRegisterClass.INT_GPR && dstCls == DynamoRegisterClass.FP_REG -> {
                        loadInt(AArch64Register.X9, srcReg)
                        asm.scvtf(AArch64FpRegister.D0, AArch64Register.X9)
                        if (expectedType == DynamoType.F32) {
                            asm.fcvtDToS(AArch64FpRegister.D0, AArch64FpRegister.D0)
                            asm.fcvtSToD(AArch64FpRegister.D0, AArch64FpRegister.D0)
                        }
                        storeFpOffset(AArch64FpRegister.D0, AArch64Register.SP, argStackDisp)
                    }
                    srcCls == DynamoRegisterClass.FP_REG && dstCls == DynamoRegisterClass.INT_GPR -> {
                        loadFp(AArch64FpRegister.D0, srcReg)
                        asm.fcvtzs(AArch64Register.X9, AArch64FpRegister.D0)
                        normalizeIntInGpr(expectedType, AArch64Register.X9)
                        storeGprOffset(AArch64Register.X9, AArch64Register.SP, argStackDisp)
                    }
                    dstCls == DynamoRegisterClass.OBJ_REF -> {
                        if (srcCls == DynamoRegisterClass.INT_GPR) {
                            loadInt(AArch64Register.X10, srcReg)
                        } else {
                            loadFp(AArch64FpRegister.D0, srcReg)
                            asm.fmovToGpr(AArch64Register.X10, AArch64FpRegister.D0)
                        }
                        asm.movReg(abi.argGprs[0], frameReg)
                        asm.movImm64(abi.argGprs[1], encodeBoxKind(srcType).toLong())
                        asm.movReg(abi.argGprs[2], AArch64Register.X10)
                        loadFrameHeaderSlot(AArch64Register.X16, NativeFrameLayout.SLOT_CALL_TABLE)
                        asm.ldrImm(AArch64Register.X16, AArch64Register.X16, NativeFrameLayout.FN_BOX_RAW * 8)
                        asm.blr(AArch64Register.X16)
                        storeGprOffset(AArch64Register.X0, AArch64Register.SP, argStackDisp)
                    }
                    else -> {
                        asm.movReg(abi.argGprs[0], frameReg)
                        asm.movImm64(abi.argGprs[1], encodeBoxKind(expectedType).toLong())
                        asm.movImm64(abi.argGprs[2], srcReg.toLong())
                        loadFrameHeaderSlot(AArch64Register.X16, NativeFrameLayout.SLOT_CALL_TABLE)
                        asm.ldrImm(AArch64Register.X16, AArch64Register.X16, NativeFrameLayout.FN_UNBOX * 8)
                        asm.blr(AArch64Register.X16)
                        storeGprOffset(AArch64Register.X0, AArch64Register.SP, argStackDisp)
                        emitExceptionCheck(blockId)
                    }
                }
            }
            for (i in instr.argRegs.size until callee.paramSlotTypes.size) {
                storeGprOffset(AArch64Register.XZR, AArch64Register.SP, calleeArgsOffset + i * 8)
            }

            // Initialize callee's stack-allocated frame header.
            loadFrameHeaderSlot(AArch64Register.X9, NativeFrameLayout.SLOT_CONTEXT_REF)
            storeGprOffset(AArch64Register.X9, AArch64Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_CONTEXT_REF * 8)
            loadFrameHeaderSlot(AArch64Register.X9, NativeFrameLayout.SLOT_CALL_TABLE)
            storeGprOffset(AArch64Register.X9, AArch64Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_CALL_TABLE * 8)
            loadFrameHeaderSlot(AArch64Register.X11, NativeFrameLayout.SLOT_DIRECT_CALL_TABLE)
            storeGprOffset(AArch64Register.X11, AArch64Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_DIRECT_CALL_TABLE * 8)
            loadFrameHeaderSlot(AArch64Register.X12, NativeFrameLayout.SLOT_STATS_PTR)
            storeGprOffset(AArch64Register.X12, AArch64Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_STATS_PTR * 8)
            storeGprOffset(AArch64Register.XZR, AArch64Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_EXC_FLAG * 8)

            if (!callee.isLeafNoThrowNoAlloc) {
                loadFrameHeaderSlot(AArch64Register.X13, NativeFrameLayout.SLOT_HANDLE_COUNT_PTR)
                storeGprOffset(AArch64Register.X13, AArch64Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_HANDLE_COUNT_PTR * 8)
                asm.movImm64(AArch64Register.X9, -1L)
                storeGprOffset(AArch64Register.X9, AArch64Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_CATCH_BLOCK * 8)
                storeGprOffset(AArch64Register.XZR, AArch64Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_CUR_BLOCK * 8)
                storeGprOffset(AArch64Register.XZR, AArch64Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_RECEIVER_HANDLE * 8)
                storeGprOffset(AArch64Register.XZR, AArch64Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_RETURN_KIND * 8)
                storeGprOffset(AArch64Register.XZR, AArch64Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_CUR_PC * 8)

                val zeroWmLbl = asm.createLabel("zero_wm")
                val doneWmLbl = asm.createLabel("done_wm")
                asm.cbz(AArch64Register.X13, zeroWmLbl)
                asm.ldrImm(AArch64Register.X13, AArch64Register.X13, 0)
                asm.b(doneWmLbl)
                asm.bind(zeroWmLbl)
                asm.movImm64(AArch64Register.X13, 1L)
                asm.bind(doneWmLbl)
                storeGprOffset(AArch64Register.X13, AArch64Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_HANDLE_WATERMARK * 8)
                asm.addImm(AArch64Register.X13, AArch64Register.X13, 16)
                storeGprOffset(AArch64Register.X13, AArch64Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_HANDLE_LIMIT * 8)

                if (callee.function.registerTypes.any { DynamoRegisterClass.fromType(it) == DynamoRegisterClass.OBJ_REF }) {
                    for (slot in 0 until callee.frameRegSlotCount) {
                        storeGprOffset(
                            AArch64Register.XZR,
                            AArch64Register.SP,
                            calleeFrameOffset + NativeFrameLayout.registerSlotOffsetBytes(slot)
                        )
                    }
                }
            }

            // Load-acquire fnPtr (LDAR) before reading metaPtr so lazy promotion publication is ordered!
            leaGprOffset(
                AArch64Register.X17,
                AArch64Register.X11,
                callee.slot * NativeFrameLayout.DIRECT_CALL_ENTRY_STRIDE_BYTES
            )
            asm.ldar(AArch64Register.X16, AArch64Register.X17)
            asm.cbz(AArch64Register.X16, fallbackLabel)
            asm.ldrImm(AArch64Register.X9, AArch64Register.X17, 8)
            storeGprOffset(AArch64Register.X9, AArch64Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_FN_META * 8)

            val skipStatsInc = asm.createLabel("skip_stats_inc")
            asm.cbz(AArch64Register.X12, skipStatsInc)
            asm.ldrImm(AArch64Register.X9, AArch64Register.X12, 0)
            asm.addImm(AArch64Register.X9, AArch64Register.X9, 1)
            asm.strImm(AArch64Register.X9, AArch64Register.X12, 0)
            asm.bind(skipStatsInc)

            leaSpOffset(abi.argGprs[0], calleeFrameOffset)
            leaSpOffset(abi.argGprs[1], calleeArgsOffset)
            asm.blr(AArch64Register.X16)

            asm.movReg(AArch64Register.X10, AArch64Register.X0)
            val calleeRetType = callee.function.returnType
            val calleeRetCls = DynamoRegisterClass.fromType(calleeRetType)
            if (!callee.isLeafNoThrowNoAlloc) {
                val noCalleeExc = asm.createLabel("no_callee_exc")
                loadGprOffset(AArch64Register.X9, AArch64Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_EXC_FLAG * 8)
                asm.cbz(AArch64Register.X9, noCalleeExc)

                asm.movReg(abi.argGprs[0], frameReg)
                asm.movImm64(abi.argGprs[1], blockId.toLong())
                asm.movImm64(abi.argGprs[2], pcOffset.toLong())
                loadFrameHeaderSlot(AArch64Register.X16, NativeFrameLayout.SLOT_CALL_TABLE)
                asm.ldrImm(AArch64Register.X16, AArch64Register.X16, NativeFrameLayout.FN_UNWIND_FRAME * 8)
                asm.blr(AArch64Register.X16)
                emitExceptionCheck(blockId)
                asm.b(epilogueLabel)

                asm.bind(noCalleeExc)

                if (calleeRetCls != DynamoRegisterClass.OBJ_REF) {
                    val skipHandleClean = asm.createLabel("skip_callee_clean")
                    loadFrameHeaderSlot(AArch64Register.X11, NativeFrameLayout.SLOT_HANDLE_COUNT_PTR)
                    asm.cbz(AArch64Register.X11, skipHandleClean)
                    asm.ldrImm(AArch64Register.X11, AArch64Register.X11, 0)
                    loadGprOffset(AArch64Register.X12, AArch64Register.SP, calleeFrameOffset + NativeFrameLayout.SLOT_HANDLE_WATERMARK * 8)
                    asm.cmpReg(AArch64Register.X11, AArch64Register.X12)
                    asm.bCond(AArch64Condition.LE, skipHandleClean)
                    storeFrameHeaderSlot(NativeFrameLayout.SLOT_RESERVED, AArch64Register.X10)
                    asm.movReg(abi.argGprs[0], frameReg)
                    asm.movReg(abi.argGprs[1], AArch64Register.X12)
                    loadFrameHeaderSlot(AArch64Register.X16, NativeFrameLayout.SLOT_CALL_TABLE)
                    asm.ldrImm(AArch64Register.X16, AArch64Register.X16, NativeFrameLayout.FN_CLEANUP_DIRECT_RETURN * 8)
                    asm.blr(AArch64Register.X16)
                    loadFrameHeaderSlot(AArch64Register.X10, NativeFrameLayout.SLOT_RESERVED)
                    asm.bind(skipHandleClean)
                }
            }

            if (instr.dst >= 0) {
                val dstType = fn.registerTypes[instr.dst]
                val dstCls = DynamoRegisterClass.fromType(dstType)
                when {
                    calleeRetCls == dstCls -> when (dstCls) {
                        DynamoRegisterClass.INT_GPR -> storeInt(instr.dst, AArch64Register.X10)
                        DynamoRegisterClass.FP_REG -> {
                            asm.fmovFromGpr(AArch64FpRegister.D0, AArch64Register.X10)
                            storeFp(instr.dst, AArch64FpRegister.D0)
                        }
                        DynamoRegisterClass.OBJ_REF -> storeFrameRaw(instr.dst, AArch64Register.X10)
                    }
                    dstCls == DynamoRegisterClass.OBJ_REF -> {
                        val boxKind = if (calleeRetType == DynamoType.Void) {
                            NativeFrameLayout.BOX_KIND_TYPE_POOL_BASE + typePoolMap.getValue(DynamoType.Void)
                        } else {
                            encodeBoxKind(calleeRetType)
                        }
                        boxValueRegisterResult(blockId, pos, boxKind, AArch64Register.X10, instr.dst, instr.line, noThrow = true)
                    }
                    calleeRetCls == DynamoRegisterClass.INT_GPR && dstCls == DynamoRegisterClass.FP_REG -> {
                        asm.scvtf(AArch64FpRegister.D0, AArch64Register.X10)
                        storeFp(instr.dst, AArch64FpRegister.D0)
                    }
                    calleeRetCls == DynamoRegisterClass.FP_REG && dstCls == DynamoRegisterClass.INT_GPR -> {
                        asm.fmovFromGpr(AArch64FpRegister.D0, AArch64Register.X10)
                        asm.fcvtzs(AArch64Register.X9, AArch64FpRegister.D0)
                        storeInt(instr.dst, AArch64Register.X9)
                    }
                    else -> {
                        asm.movReg(abi.argGprs[0], frameReg)
                        asm.movImm64(abi.argGprs[1], encodeBoxKind(dstType).toLong())
                        asm.movReg(abi.argGprs[2], AArch64Register.X10)
                        loadFrameHeaderSlot(AArch64Register.X16, NativeFrameLayout.SLOT_CALL_TABLE)
                        asm.ldrImm(AArch64Register.X16, AArch64Register.X16, NativeFrameLayout.FN_UNBOX_RAW * 8)
                        asm.blr(AArch64Register.X16)
                        asm.movReg(AArch64Register.X10, AArch64Register.X0)
                        emitExceptionCheck(blockId)
                        if (dstCls == DynamoRegisterClass.INT_GPR) {
                            storeInt(instr.dst, AArch64Register.X10)
                        } else {
                            asm.fmovFromGpr(AArch64FpRegister.D0, AArch64Register.X10)
                            storeFp(instr.dst, AArch64FpRegister.D0)
                        }
                    }
                }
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
                    val physD = physIntOrNull(instr.dst)
                    val physS = physIntOrNull(instr.srcA)
                    if (physD != null && physS != null) {
                        if (physD != physS) asm.movReg(physD, physS)
                        normalizeIntInGpr(dstType, physD)
                    } else {
                        loadInt(AArch64Register.X9, instr.srcA)
                        storeInt(instr.dst, AArch64Register.X9)
                    }
                }
                dstCls == DynamoRegisterClass.FP_REG && srcCls == DynamoRegisterClass.FP_REG -> {
                    val physD = physFpOrNull(instr.dst)
                    val physS = physFpOrNull(instr.srcA)
                    if (physD != null && physS != null) {
                        if (physD != physS) asm.fmovReg(physD, physS)
                        if (dstType == DynamoType.F32) {
                            asm.fcvtDToS(physD, physD)
                            asm.fcvtSToD(physD, physD)
                        }
                    } else {
                        loadFp(AArch64FpRegister.D0, instr.srcA)
                        storeFp(instr.dst, AArch64FpRegister.D0)
                    }
                }
                dstCls == DynamoRegisterClass.OBJ_REF && srcCls == DynamoRegisterClass.OBJ_REF -> {
                    loadFrameRaw(AArch64Register.X9, instr.srcA)
                    storeFrameRaw(instr.dst, AArch64Register.X9)
                }
                dstCls == DynamoRegisterClass.FP_REG && srcCls == DynamoRegisterClass.INT_GPR -> {
                    loadInt(AArch64Register.X9, instr.srcA)
                    asm.scvtf(AArch64FpRegister.D0, AArch64Register.X9)
                    storeFp(instr.dst, AArch64FpRegister.D0)
                }
                dstCls == DynamoRegisterClass.INT_GPR && srcCls == DynamoRegisterClass.FP_REG -> {
                    loadFp(AArch64FpRegister.D0, instr.srcA)
                    asm.fcvtzs(AArch64Register.X9, AArch64FpRegister.D0)
                    storeInt(instr.dst, AArch64Register.X9)
                }
                dstCls == DynamoRegisterClass.OBJ_REF -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_BOX,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.BOX_KIND_NONE.toLong()),
                            ArgValue.Imm(instr.srcA.toLong()),
                            ArgValue.Imm(instr.dst.toLong())
                        ),
                        line = instr.line,
                        noThrow = true,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA),
                        dstWrittenByTrampoline = instr.dst
                    )
                }
                else -> {
                    val kind = encodeBoxKind(dstType)
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_UNBOX,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(kind.toLong()),
                            ArgValue.Imm(instr.srcA.toLong())
                        ),
                        line = instr.line,
                        skipReloadReg = instr.dst,
                        preserveReturnInX10 = true,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA)
                    )
                    if (dstCls == DynamoRegisterClass.INT_GPR) {
                        storeInt(instr.dst, AArch64Register.X10)
                    } else {
                        asm.fmovFromGpr(AArch64FpRegister.D0, AArch64Register.X10)
                        storeFp(instr.dst, AArch64FpRegister.D0)
                    }
                }
            }
        }

        private fun loadIntOperand(blockId: Int, pos: Int, dstGpr: AArch64Register, srcReg: Int, line: Int) {
            when {
                isIntClass(srcReg) -> loadInt(dstGpr, srcReg)
                isFpClass(srcReg) -> {
                    loadFp(AArch64FpRegister.D2, srcReg)
                    asm.fcvtzs(dstGpr, AArch64FpRegister.D2)
                }
                else -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_UNBOX,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.BOX_KIND_I64.toLong()),
                            ArgValue.Imm(srcReg.toLong())
                        ),
                        line = line,
                        preserveReturnInX10 = true,
                        inputRegsReadByTrampoline = intArrayOf(srcReg)
                    )
                    asm.movReg(dstGpr, AArch64Register.X10)
                }
            }
        }

        private fun storeIntResult(blockId: Int, pos: Int, dstReg: Int, srcGpr: AArch64Register, line: Int) {
            when {
                isIntClass(dstReg) -> storeInt(dstReg, srcGpr)
                isFpClass(dstReg) -> {
                    asm.scvtf(AArch64FpRegister.D0, srcGpr)
                    storeFp(dstReg, AArch64FpRegister.D0)
                }
                else -> boxValueRegisterResult(blockId, pos, NativeFrameLayout.BOX_KIND_I64, srcGpr, dstReg, line, noThrow = true)
            }
        }

        private fun emitBinaryI64Direct(
            blockId: Int,
            pos: Int,
            instr: DynamoInstruction,
            emitOp: (AArch64Register, AArch64Register, AArch64Register) -> Unit
        ) {
            val physD = physIntOrNull(instr.dst)
            val physA = physIntOrNull(instr.srcA)
            val physB = physIntOrNull(instr.srcB)

            if (physD != null && isIntClass(instr.srcA) && isIntClass(instr.srcB)) {
                val lhs = physA ?: AArch64Register.X9.also { loadInt(it, instr.srcA) }
                val rhs = physB ?: AArch64Register.X10.also { loadInt(it, instr.srcB) }
                emitOp(physD, lhs, rhs)
                normalizeIntInGpr(fn.registerTypes[instr.dst], physD)
                return
            }

            loadIntOperand(blockId, pos, AArch64Register.X9, instr.srcA, instr.line)
            if (!isIntClass(instr.srcB)) {
                storeFrameHeaderSlot(NativeFrameLayout.SLOT_RESERVED, AArch64Register.X9)
                loadIntOperand(blockId, pos, AArch64Register.X10, instr.srcB, instr.line)
                loadFrameHeaderSlot(AArch64Register.X9, NativeFrameLayout.SLOT_RESERVED)
            } else {
                loadInt(AArch64Register.X10, instr.srcB)
            }
            val dst = physD ?: AArch64Register.X9
            emitOp(dst, AArch64Register.X9, AArch64Register.X10)
            if (physD != null) {
                normalizeIntInGpr(fn.registerTypes[instr.dst], physD)
            } else {
                storeIntResult(blockId, pos, instr.dst, AArch64Register.X9, instr.line)
            }
        }

        private fun emitDivRemI64(blockId: Int, pos: Int, instr: DynamoInstruction) {
            loadIntOperand(blockId, pos, AArch64Register.X9, instr.srcA, instr.line)
            if (!isIntClass(instr.srcB)) {
                storeFrameHeaderSlot(NativeFrameLayout.SLOT_RESERVED, AArch64Register.X9)
                loadIntOperand(blockId, pos, AArch64Register.X10, instr.srcB, instr.line)
                loadFrameHeaderSlot(AArch64Register.X9, NativeFrameLayout.SLOT_RESERVED)
            } else {
                loadInt(AArch64Register.X10, instr.srcB)
            }

            val nonZeroLabel = asm.createLabel("div_nonzero")
            val doneLabel = asm.createLabel("div_done")
            asm.cbnz(AArch64Register.X10, nonZeroLabel)
            emitTrampolineCall(
                blockId, pos, NativeFrameLayout.FN_THROW_DIV_ZERO,
                listOf(ArgValue.FramePtr),
                line = instr.line
            )
            asm.b(doneLabel)

            asm.bind(nonZeroLabel)
            asm.sdiv(AArch64Register.X11, AArch64Register.X9, AArch64Register.X10)
            if (instr.opcode == DynamoOpcode.REM_I64) {
                asm.msub(AArch64Register.X11, AArch64Register.X11, AArch64Register.X10, AArch64Register.X9)
            }
            asm.bind(doneLabel)
            storeIntResult(blockId, pos, instr.dst, AArch64Register.X11, instr.line)
        }

        private fun loadFpOperand(blockId: Int, pos: Int, dstFp: AArch64FpRegister, srcReg: Int, line: Int) {
            when {
                isFpClass(srcReg) -> loadFp(dstFp, srcReg)
                isIntClass(srcReg) -> {
                    loadInt(AArch64Register.X9, srcReg)
                    asm.scvtf(dstFp, AArch64Register.X9)
                }
                else -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_UNBOX,
                        listOf(
                            ArgValue.FramePtr,
                            ArgValue.Imm(NativeFrameLayout.BOX_KIND_F64.toLong()),
                            ArgValue.Imm(srcReg.toLong())
                        ),
                        line = line,
                        preserveReturnInX10 = true,
                        inputRegsReadByTrampoline = intArrayOf(srcReg)
                    )
                    asm.fmovFromGpr(dstFp, AArch64Register.X10)
                }
            }
        }

        private fun storeFpResult(blockId: Int, pos: Int, dstReg: Int, srcFp: AArch64FpRegister, line: Int) {
            when {
                isFpClass(dstReg) -> storeFp(dstReg, srcFp)
                isIntClass(dstReg) -> {
                    asm.fcvtzs(AArch64Register.X9, srcFp)
                    storeInt(dstReg, AArch64Register.X9)
                }
                else -> {
                    asm.fmovToGpr(AArch64Register.X9, srcFp)
                    boxValueRegisterResult(blockId, pos, NativeFrameLayout.BOX_KIND_F64, AArch64Register.X9, dstReg, line, noThrow = true)
                }
            }
        }

        private fun emitBinaryF64Direct(
            blockId: Int,
            pos: Int,
            instr: DynamoInstruction,
            emitOp: (AArch64FpRegister, AArch64FpRegister, AArch64FpRegister) -> Unit
        ) {
            val physD = physFpOrNull(instr.dst)
            val physA = physFpOrNull(instr.srcA)
            val physB = physFpOrNull(instr.srcB)

            if (physD != null && isFpClass(instr.srcA) && isFpClass(instr.srcB)) {
                val lhs = physA ?: AArch64FpRegister.D0.also { loadFp(it, instr.srcA) }
                val rhs = physB ?: AArch64FpRegister.D1.also { loadFp(it, instr.srcB) }
                emitOp(physD, lhs, rhs)
                if (fn.registerTypes[instr.dst] == DynamoType.F32) {
                    asm.fcvtDToS(physD, physD)
                    asm.fcvtSToD(physD, physD)
                }
                return
            }

            loadFpOperand(blockId, pos, AArch64FpRegister.D0, instr.srcA, instr.line)
            if (isObjClass(instr.srcB)) {
                asm.fmovToGpr(AArch64Register.X9, AArch64FpRegister.D0)
                storeFrameHeaderSlot(NativeFrameLayout.SLOT_RESERVED, AArch64Register.X9)
                loadFpOperand(blockId, pos, AArch64FpRegister.D1, instr.srcB, instr.line)
                loadFrameHeaderSlot(AArch64Register.X9, NativeFrameLayout.SLOT_RESERVED)
                asm.fmovFromGpr(AArch64FpRegister.D0, AArch64Register.X9)
            } else {
                loadFpOperand(blockId, pos, AArch64FpRegister.D1, instr.srcB, instr.line)
            }
            val dst = physD ?: AArch64FpRegister.D0
            emitOp(dst, AArch64FpRegister.D0, AArch64FpRegister.D1)
            if (physD != null) {
                if (fn.registerTypes[instr.dst] == DynamoType.F32) {
                    asm.fcvtDToS(physD, physD)
                    asm.fcvtSToD(physD, physD)
                }
            } else {
                storeFpResult(blockId, pos, instr.dst, AArch64FpRegister.D0, instr.line)
            }
        }

        private fun boxValueRegisterResult(
            blockId: Int,
            pos: Int,
            boxKind: Int,
            valGpr: AArch64Register,
            dstReg: Int,
            line: Int,
            noThrow: Boolean = false
        ) {
            val liveRegs = liveAllocatedRegsAt(pos)
            val mayCatchHere = !noThrow && regionsByBlock[blockId].isNotEmpty()
            if (mayCatchHere) {
                flushRegList(liveRegs)
            }
            if (!noThrow) {
                emitRecordPcAndBlock(blockId, line)
            }
            if (valGpr != abi.argGprs[2]) {
                asm.movReg(abi.argGprs[2], valGpr)
            }
            asm.movReg(abi.argGprs[0], frameReg)
            asm.movImm64(abi.argGprs[1], boxKind.toLong())
            asm.movImm64(abi.argGprs[3], dstReg.toLong())
            loadFrameHeaderSlot(AArch64Register.X16, NativeFrameLayout.SLOT_CALL_TABLE)
            asm.ldrImm(AArch64Register.X16, AArch64Register.X16, NativeFrameLayout.FN_BOX * 8)
            asm.blr(AArch64Register.X16)
            if (!noThrow) {
                emitExceptionCheck(blockId)
            }
        }

        private fun emitConditionalBranch(
            blockId: Int,
            pos: Int,
            instr: DynamoInstruction,
            jumpIfTrue: Boolean
        ) {
            val trueBlock = instr.targetBlock
            val falseBlock = instr.falseBlock
            val trueBounce = asm.createLabel("br_true")
            val falseBounce = asm.createLabel("br_false")
            when {
                isIntClass(instr.srcA) -> {
                    val phys = physIntOrNull(instr.srcA)
                    val reg = phys ?: AArch64Register.X9.also { loadInt(it, instr.srcA) }
                    if (jumpIfTrue) {
                        asm.cbnz(reg, trueBounce)
                    } else {
                        asm.cbz(reg, trueBounce)
                    }
                    asm.b(falseBounce)
                }
                isFpClass(instr.srcA) -> {
                    loadFp(AArch64FpRegister.D0, instr.srcA)
                    asm.fmovToGpr(AArch64Register.X9, AArch64FpRegister.D0)
                    asm.movImm64(AArch64Register.X10, 1L)
                    asm.lslv(AArch64Register.X9, AArch64Register.X9, AArch64Register.X10)
                    asm.cbz(AArch64Register.X9, if (jumpIfTrue) falseBounce else trueBounce)
                    asm.fcmp(AArch64FpRegister.D0, AArch64FpRegister.D0)
                    asm.bCond(if (jumpIfTrue) AArch64Condition.GE else AArch64Condition.LT, trueBounce)
                    asm.b(falseBounce)
                }
                else -> {
                    emitTrampolineCall(
                        blockId, pos, NativeFrameLayout.FN_IS_TRUTHY,
                        listOf(ArgValue.FramePtr, ArgValue.Imm(instr.srcA.toLong())),
                        line = instr.line,
                        preserveReturnInX10 = true,
                        inputRegsReadByTrampoline = intArrayOf(instr.srcA)
                    )
                    if (jumpIfTrue) {
                        asm.cbnz(AArch64Register.X10, trueBounce)
                    } else {
                        asm.cbz(AArch64Register.X10, trueBounce)
                    }
                    asm.b(falseBounce)
                }
            }
            asm.bind(trueBounce)
            emitJumpToBlock(blockId, pos, trueBlock, instr.line)
            asm.bind(falseBounce)
            emitJumpToBlock(blockId, pos, falseBlock, instr.line)
        }

        private fun cmpToArm64Cond(pred: DynamoCmpPredicate): AArch64Condition = when (pred) {
            DynamoCmpPredicate.EQ -> AArch64Condition.EQ
            DynamoCmpPredicate.NE -> AArch64Condition.NE
            DynamoCmpPredicate.LT -> AArch64Condition.LT
            DynamoCmpPredicate.LE -> AArch64Condition.LE
            DynamoCmpPredicate.GT -> AArch64Condition.GT
            DynamoCmpPredicate.GE -> AArch64Condition.GE
        }
    }

    private companion object {
        val WIN64_ALLOC_GPRS = listOf(
            X86_64Register.RBX,
            X86_64Register.RSI,
            X86_64Register.RDI,
            X86_64Register.R14,
            X86_64Register.R15
        )
        val SYSV_ALLOC_GPRS = listOf(
            X86_64Register.RBX,
            X86_64Register.R14,
            X86_64Register.R15,
            X86_64Register.R8,
            X86_64Register.R9
        )
        val X64_ALLOC_XMMS = listOf(
            X86_64XmmRegister.XMM3,
            X86_64XmmRegister.XMM4,
            X86_64XmmRegister.XMM5,
            X86_64XmmRegister.XMM6,
            X86_64XmmRegister.XMM7,
            X86_64XmmRegister.XMM8,
            X86_64XmmRegister.XMM9,
            X86_64XmmRegister.XMM10,
            X86_64XmmRegister.XMM11,
            X86_64XmmRegister.XMM12,
            X86_64XmmRegister.XMM13
        )
        val ARM64_ALLOC_GPRS = listOf(
            AArch64Register.X21,
            AArch64Register.X22,
            AArch64Register.X23,
            AArch64Register.X24,
            AArch64Register.X25,
            AArch64Register.X26,
            AArch64Register.X27,
            AArch64Register.X28
        )
        val ARM64_ALLOC_FPS = listOf(
            AArch64FpRegister.D8,
            AArch64FpRegister.D9,
            AArch64FpRegister.D10,
            AArch64FpRegister.D11,
            AArch64FpRegister.D12,
            AArch64FpRegister.D13,
            AArch64FpRegister.D14,
            AArch64FpRegister.D15
        )
    }
}

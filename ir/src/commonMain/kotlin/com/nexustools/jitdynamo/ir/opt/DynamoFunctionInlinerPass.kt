package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoTryRegion

/**
 * Automatic helper-function inlining pass.
 * Computes natural loop nesting depth per block, scores eligible `CALL_DIRECT` call sites against
 * instruction-count and loop-hot/single-callsite thresholds, splices callee CFGs into callers with
 * remapped registers/blocks/constant-pools/IC-slots/try-regions, and verifies the resulting IR.
 */
class DynamoFunctionInlinerPass(
    val maxInlineInstructions: Int = 35,
    val maxHotOrSingleInlineInstructions: Int = 80,
    val maxInlineDepth: Int = 4,
    val maxCallerInstructions: Int = 1500,
    private val verifyInlined: Boolean = true
) {
    private val verifier = DynamoIrVerifier()

    fun runModule(module: DynamoModule): DynamoModule =
        runModuleTracked(module, null).first

    internal fun runModuleTracked(
        module: DynamoModule,
        analysisCache: FunctionAnalysisCache? = null
    ): Pair<DynamoModule, Int> {
        val allFns = module.allFunctions()
        if (allFns.isEmpty()) return module to 0

        val byId = LinkedHashMap<String, DynamoFunctionDecl>(allFns.size)
        val nameCounts = HashMap<String, Int>()
        val byUniqueName = HashMap<String, DynamoFunctionDecl>()
        for (fn in allFns) {
            byId[fn.id] = fn
            nameCounts[fn.name] = (nameCounts[fn.name] ?: 0) + 1
        }
        for (fn in allFns) {
            if (nameCounts[fn.name] == 1) {
                byUniqueName[fn.name] = fn
            }
        }
        fun resolveCallee(sym: String): DynamoFunctionDecl? = byId[sym] ?: byUniqueName[sym]

        // Count direct call sites per callee across the entire module.
        val callSiteCounts = HashMap<String, Int>()
        for (fn in allFns) {
            for (block in fn.blocks) {
                for (instr in block.instructions) {
                    if (instr.opcode == DynamoOpcode.CALL_DIRECT) {
                        val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex) ?: continue
                        val callee = resolveCallee(sym) ?: continue
                        callSiteCounts[callee.id] = (callSiteCounts[callee.id] ?: 0) + 1
                    }
                }
            }
        }

        var inlinedCount = 0
        val updated = module.rewriteAllFunctions { caller ->
            val (nextCaller, count) = inlineIntoCallerTracked(caller, ::resolveCallee, callSiteCounts, analysisCache)
            inlinedCount += count
            nextCaller
        }
        return updated to inlinedCount
    }

    fun inlineIntoCaller(
        initialCaller: DynamoFunctionDecl,
        resolveCallee: (String) -> DynamoFunctionDecl?,
        callSiteCounts: Map<String, Int> = emptyMap()
    ): DynamoFunctionDecl = inlineIntoCallerTracked(initialCaller, resolveCallee, callSiteCounts, null).first

    private fun inlineIntoCallerTracked(
        initialCaller: DynamoFunctionDecl,
        resolveCallee: (String) -> DynamoFunctionDecl?,
        callSiteCounts: Map<String, Int>,
        analysisCache: FunctionAnalysisCache?
    ): Pair<DynamoFunctionDecl, Int> {
        if (initialCaller.blocks.isEmpty()) return initialCaller to 0

        var caller = initialCaller
        var blockOriginStacks = List(caller.blocks.size) { emptySet<String>() }
        var inlinedCount = 0

        for (round in 0 until maxInlineDepth) {
            val loopDepth = analysisCache?.loopDepths(caller)
                ?: DynamoCfgDomTree(caller).computeLoopNestingDepth(caller)
            var callerInstrCount = caller.blocks.sumOf { it.instructions.size }
            var inlinedAnyThisRound = false

            // Scan blocks in order; restart scan upon splicing a call site so block indices stay exact.
            var blockIdx = 0
            while (blockIdx < caller.blocks.size) {
                val block = caller.blocks[blockIdx]
                val originStack = blockOriginStacks.getOrElse(blockIdx) { emptySet() }
                if (originStack.size >= maxInlineDepth) {
                    blockIdx++
                    continue
                }

                var spliced = false
                for (instrIdx in block.instructions.indices) {
                    val instr = block.instructions[instrIdx]
                    if (instr.opcode != DynamoOpcode.CALL_DIRECT) continue

                    val sym = caller.constantPool.symbols.getOrNull(instr.symbolIndex) ?: continue
                    val callee = resolveCallee(sym) ?: continue
                    if (!isEligibleToInline(caller, callee, blockIdx, originStack, loopDepth.getOrElse(blockIdx) { 0 }, callerInstrCount, callSiteCounts)) {
                        continue
                    }

                    val spliceResult = spliceCallSite(
                        caller = caller,
                        callerBlockIdx = blockIdx,
                        callInstrIdx = instrIdx,
                        callee = callee,
                        originStacks = blockOriginStacks
                    )
                    caller = spliceResult.first
                    blockOriginStacks = spliceResult.second
                    callerInstrCount = caller.blocks.sumOf { it.instructions.size }
                    if (verifyInlined) {
                        verifier.verify(caller)
                    }
                    inlinedAnyThisRound = true
                    inlinedCount++
                    spliced = true
                    break
                }
                if (!spliced) {
                    blockIdx++
                }
            }

            if (!inlinedAnyThisRound) break
        }

        return caller to inlinedCount
    }

    private fun isEligibleToInline(
        caller: DynamoFunctionDecl,
        callee: DynamoFunctionDecl,
        callerBlockIdx: Int,
        originStack: Set<String>,
        blockLoopDepth: Int,
        callerInstrCount: Int,
        callSiteCounts: Map<String, Int>
    ): Boolean {
        if (callee.blocks.isEmpty()) return false
        if (callee.id == caller.id || callee.id in originStack) return false
        if (callee.isGenerator || callee.isAsync) return false
        if (callee.effects.isNeverInline) return false
        if (callee.captureNames.isNotEmpty()) return false
        if (originStack.size >= maxInlineDepth) return false

        // CALL_DIRECT invokes with receiver = null; avoid inlining methods that expect a non-null `this`.
        val calleeUsesThis = callee.blocks.any { b -> b.instructions.any { it.opcode == DynamoOpcode.LOAD_THIS } }
        if (calleeUsesThis) return false

        val calleeInstrCount = callee.blocks.sumOf { it.instructions.size }
        val isSingleOrHot = callSiteCounts[callee.id] == 1 || blockLoopDepth >= 1
        val limit = if (isSingleOrHot) maxHotOrSingleInlineInstructions else maxInlineInstructions
        if (calleeInstrCount > limit) return false
        if (callerInstrCount + calleeInstrCount > maxCallerInstructions) return false

        // Do not cross unmatched try regions if callee has try regions of its own and caller block is inside a try region
        // unless safe: contiguous insertion preserves strict nesting when callee try regions are self-contained,
        // and we disallow if callee could leave an unmatched catchReg/finally invariant.
        val inCallerTry = caller.tryRegions.any { callerBlockIdx in it.tryStartBlock..it.tryEndBlock }
        if (inCallerTry && !callee.effects.isNoThrow && callee.tryRegions.isNotEmpty()) {
            return false
        }

        return true
    }

    private fun spliceCallSite(
        caller: DynamoFunctionDecl,
        callerBlockIdx: Int,
        callInstrIdx: Int,
        callee: DynamoFunctionDecl,
        originStacks: List<Set<String>>
    ): Pair<DynamoFunctionDecl, List<Set<String>>> {
        val callBlock = caller.blocks[callerBlockIdx]
        val callInstr = callBlock.instructions[callInstrIdx]

        val regTypes = caller.registerTypes.toMutableList()
        val regOffset = regTypes.size
        regTypes.addAll(callee.registerTypes)

        // Materialize stable parameter-snapshot registers in the caller so LOAD_PARAM inside loops
        // or overwritten callee parameter registers never alias caller argument registers.
        val paramSnapshotRegs = IntArray(callee.params.size.coerceAtLeast(callInstr.argRegs.size)) { pIdx ->
            val pType = callee.params.getOrNull(pIdx)?.type
                ?: if (pIdx < callInstr.argRegs.size) regTypes[callInstr.argRegs[pIdx]] else com.nexustools.jitdynamo.ir.DynamoType.Dynamic
            val reg = regTypes.size
            regTypes.add(pType)
            reg
        }

        val poolSession = DynamoConstantPoolSession(caller.constantPool)
        val poolRemap = poolSession.mergePoolFrom(callee.constantPool)
        val icSlotOffset = caller.icSlotNames.size
        val mergedIcSlots = caller.icSlotNames + callee.icSlotNames

        val calleeBlockCount = callee.blocks.size
        val delta = calleeBlockCount + 1 // calleeBlocks + afterCallBlock inserted right after callerBlockIdx
        val calleeBlockBase = callerBlockIdx + 1
        val afterCallBlockId = callerBlockIdx + 1 + calleeBlockCount

        fun shiftCallerBlockId(id: Int): Int = if (id > callerBlockIdx) id + delta else id

        fun remapCallerInstr(instr: DynamoInstruction): DynamoInstruction = when (instr.opcode) {
            DynamoOpcode.JUMP -> instr.copy(targetBlock = shiftCallerBlockId(instr.targetBlock))
            DynamoOpcode.BRANCH_IF_TRUE, DynamoOpcode.BRANCH_IF_FALSE -> instr.copy(
                targetBlock = shiftCallerBlockId(instr.targetBlock),
                falseBlock = shiftCallerBlockId(instr.falseBlock)
            )
            DynamoOpcode.GUARD_TYPE -> if (instr.targetBlock >= 0 || instr.falseBlock >= 0) {
                instr.copy(
                    targetBlock = if (instr.targetBlock >= 0) shiftCallerBlockId(instr.targetBlock) else -1,
                    falseBlock = if (instr.falseBlock >= 0) shiftCallerBlockId(instr.falseBlock) else -1
                )
            } else {
                instr
            }
            DynamoOpcode.SWITCH_TABLE -> instr.copy(
                targetBlock = shiftCallerBlockId(instr.targetBlock),
                switchTargets = IntArray(instr.switchTargets.size) { i -> shiftCallerBlockId(instr.switchTargets[i]) }
            )
            else -> instr
        }

        fun remapCalleeReg(reg: Int): Int = if (reg >= 0) reg + regOffset else -1

        fun remapCalleeConstIndex(instr: DynamoInstruction): Int = when {
            instr.constIndex < 0 -> -1
            instr.opcode == DynamoOpcode.CONST_I32 || instr.opcode == DynamoOpcode.CONST_I64 ->
                poolRemap.intMap[instr.constIndex]
            instr.opcode == DynamoOpcode.CONST_F64 ->
                poolRemap.doubleMap[instr.constIndex]
            instr.opcode == DynamoOpcode.CONST_STR ->
                poolRemap.stringMap[instr.constIndex]
            instr.opcode == DynamoOpcode.CONST_BYTES ->
                poolRemap.bytesMap[instr.constIndex]
            instr.opcode == DynamoOpcode.LOAD_PRECOMPILED_REGEX ->
                poolRemap.regexMap[instr.constIndex]
            instr.opcode == DynamoOpcode.LOAD_FORMAT_TEMPLATE ->
                poolRemap.formatMap[instr.constIndex]
            instr.opcode == DynamoOpcode.LOAD_PRECOMPILED_OBJECT ->
                poolRemap.precompiledArtifactMap[instr.constIndex]
            else -> instr.constIndex
        }

        // 1. Prefix block at callerBlockIdx: instructions before call + parameter snapshots + JUMP to callee entry.
        val prefixInstrs = ArrayList<DynamoInstruction>(callInstrIdx + paramSnapshotRegs.size + 1)
        for (i in 0 until callInstrIdx) {
            prefixInstrs.add(callBlock.instructions[i])
        }
        for (pIdx in paramSnapshotRegs.indices) {
            if (pIdx < callInstr.argRegs.size) {
                prefixInstrs.add(
                    DynamoInstruction(
                        DynamoOpcode.MOVE,
                        dst = paramSnapshotRegs[pIdx],
                        srcA = callInstr.argRegs[pIdx],
                        line = callInstr.line
                    )
                )
            } else {
                prefixInstrs.add(poolSession.constNull(paramSnapshotRegs[pIdx], callInstr.line))
            }
        }
        prefixInstrs.add(DynamoInstruction(DynamoOpcode.JUMP, targetBlock = calleeBlockBase, line = callInstr.line))

        // 2. Cloned callee blocks at calleeBlockBase .. calleeBlockBase + calleeBlockCount - 1
        val clonedCalleeBlocks = callee.blocks.mapIndexed { cIdx, cBlock ->
            val newBlockId = calleeBlockBase + cIdx
            val outInstrs = ArrayList<DynamoInstruction>(cBlock.instructions.size + 1)
            for (cInstr in cBlock.instructions) {
                when (cInstr.opcode) {
                    DynamoOpcode.LOAD_PARAM -> {
                        val pIdx = cInstr.immLong.toInt()
                        val dst = remapCalleeReg(cInstr.dst)
                        if (pIdx in paramSnapshotRegs.indices) {
                            outInstrs.add(
                                DynamoInstruction(
                                    DynamoOpcode.MOVE,
                                    dst = dst,
                                    srcA = paramSnapshotRegs[pIdx],
                                    line = cInstr.line
                                )
                            )
                        } else {
                            outInstrs.add(poolSession.constNull(dst, cInstr.line))
                        }
                    }
                    DynamoOpcode.RETURN -> {
                        if (callInstr.dst >= 0) {
                            outInstrs.add(
                                DynamoInstruction(
                                    DynamoOpcode.MOVE,
                                    dst = callInstr.dst,
                                    srcA = remapCalleeReg(cInstr.srcA),
                                    line = cInstr.line
                                )
                            )
                        }
                        outInstrs.add(DynamoInstruction(DynamoOpcode.JUMP, targetBlock = afterCallBlockId, line = cInstr.line))
                    }
                    DynamoOpcode.RETURN_VOID -> {
                        if (callInstr.dst >= 0) {
                            outInstrs.add(poolSession.constNull(callInstr.dst, cInstr.line))
                        }
                        outInstrs.add(DynamoInstruction(DynamoOpcode.JUMP, targetBlock = afterCallBlockId, line = cInstr.line))
                    }
                    else -> {
                        outInstrs.add(
                            cInstr.copy(
                                dst = remapCalleeReg(cInstr.dst),
                                srcA = remapCalleeReg(cInstr.srcA),
                                srcB = remapCalleeReg(cInstr.srcB),
                                srcC = remapCalleeReg(cInstr.srcC),
                                argRegs = IntArray(cInstr.argRegs.size) { i -> remapCalleeReg(cInstr.argRegs[i]) },
                                constIndex = remapCalleeConstIndex(cInstr),
                                symbolIndex = if (cInstr.symbolIndex >= 0) poolRemap.symbolMap[cInstr.symbolIndex] else -1,
                                icSlot = if (cInstr.icSlot >= 0) cInstr.icSlot + icSlotOffset else -1,
                                targetBlock = if (cInstr.targetBlock >= 0) cInstr.targetBlock + calleeBlockBase else -1,
                                falseBlock = if (cInstr.falseBlock >= 0) cInstr.falseBlock + calleeBlockBase else -1,
                                switchTargets = if (cInstr.switchTargets.isEmpty()) {
                                    cInstr.switchTargets
                                } else {
                                    IntArray(cInstr.switchTargets.size) { i -> cInstr.switchTargets[i] + calleeBlockBase }
                                }
                            )
                        )
                    }
                }
            }
            DynamoBasicBlock(id = newBlockId, label = "${cBlock.label}_inl", instructions = outInstrs)
        }

        // 3. Continuation block at afterCallBlockId: instructions after call + remapped terminator.
        val afterInstrs = ArrayList<DynamoInstruction>(callBlock.instructions.size - callInstrIdx)
        for (i in (callInstrIdx + 1) until callBlock.instructions.size) {
            afterInstrs.add(remapCallerInstr(callBlock.instructions[i]))
        }
        val afterBlock = DynamoBasicBlock(
            id = afterCallBlockId,
            label = "${callBlock.label}_cont",
            instructions = afterInstrs
        )

        // Assemble full block list and origin stacks.
        val newBlocks = ArrayList<DynamoBasicBlock>(caller.blocks.size + delta)
        val newOrigins = ArrayList<Set<String>>(caller.blocks.size + delta)
        val callerOrigin = originStacks[callerBlockIdx]
        val calleeOrigin = callerOrigin + callee.id

        for (i in 0 until callerBlockIdx) {
            val orig = caller.blocks[i]
            newBlocks.add(
                orig.copy(
                    id = i,
                    instructions = orig.instructions.map(::remapCallerInstr)
                )
            )
            newOrigins.add(originStacks[i])
        }

        newBlocks.add(callBlock.copy(id = callerBlockIdx, instructions = prefixInstrs))
        newOrigins.add(callerOrigin)

        for (cb in clonedCalleeBlocks) {
            newBlocks.add(cb)
            newOrigins.add(calleeOrigin)
        }

        newBlocks.add(afterBlock)
        newOrigins.add(callerOrigin)

        for (i in (callerBlockIdx + 1) until caller.blocks.size) {
            val orig = caller.blocks[i]
            val shiftedId = i + delta
            newBlocks.add(
                orig.copy(
                    id = shiftedId,
                    instructions = orig.instructions.map(::remapCallerInstr)
                )
            )
            newOrigins.add(originStacks[i])
        }

        // Remap caller tryRegions and append remapped callee tryRegions.
        val newTryRegions = ArrayList<DynamoTryRegion>(caller.tryRegions.size + callee.tryRegions.size)
        for (r in caller.tryRegions) {
            val newStart = if (r.tryStartBlock > callerBlockIdx) r.tryStartBlock + delta else r.tryStartBlock
            val newEnd = if (r.tryEndBlock >= callerBlockIdx) r.tryEndBlock + delta else r.tryEndBlock
            val newCatch = shiftCallerBlockId(r.catchBlock)
            val newFinally = if (r.finallyBlock >= 0) shiftCallerBlockId(r.finallyBlock) else -1
            newTryRegions.add(
                r.copy(
                    tryStartBlock = newStart,
                    tryEndBlock = newEnd,
                    catchBlock = newCatch,
                    finallyBlock = newFinally
                )
            )
        }
        for (cr in callee.tryRegions) {
            newTryRegions.add(
                cr.copy(
                    tryStartBlock = cr.tryStartBlock + calleeBlockBase,
                    tryEndBlock = cr.tryEndBlock + calleeBlockBase,
                    catchBlock = cr.catchBlock + calleeBlockBase,
                    finallyBlock = if (cr.finallyBlock >= 0) cr.finallyBlock + calleeBlockBase else -1,
                    catchReg = if (cr.catchReg >= 0) cr.catchReg + regOffset else -1
                )
            )
        }

        val updatedCaller = caller.copy(
            blocks = newBlocks,
            tryRegions = newTryRegions,
            registerCount = regTypes.size,
            registerTypes = regTypes,
            constantPool = poolSession.build(),
            icSlotNames = mergedIcSlots
        )
        return updatedCaller to newOrigins
    }
}

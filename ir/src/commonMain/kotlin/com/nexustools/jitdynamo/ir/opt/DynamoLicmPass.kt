package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoLivenessAnalyzer
import com.nexustools.jitdynamo.ir.DynamoMemoryFlags
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode

/**
 * Loop-Invariant Code Motion (LICM) pass.
 * Detects natural loops (`u -> h` where `h` dominates `u`), inserts or reuses loop preheaders,
 * and hoists loop-invariant pure operations, regex/format loads, and non-aliased `LOAD_ENV` /
 * `GET_STATIC` / `GET_FIELD` reads out of loops.
 */
class DynamoLicmPass {
    private val livenessAnalyzer = DynamoLivenessAnalyzer()

    fun runModule(module: DynamoModule): DynamoModule =
        runModuleTracked(module, null).first

    internal fun runModuleTracked(
        module: DynamoModule,
        analysisCache: FunctionAnalysisCache? = null
    ): Pair<DynamoModule, Int> {
        val allFns = module.allFunctions()
        val byId = LinkedHashMap<String, DynamoFunctionDecl>(allFns.size)
        val byUniqueName = HashMap<String, DynamoFunctionDecl>()
        val nameCounts = HashMap<String, Int>()
        for (fn in allFns) {
            byId[fn.id] = fn
            nameCounts[fn.name] = (nameCounts[fn.name] ?: 0) + 1
        }
        for (fn in allFns) {
            if (nameCounts[fn.name] == 1) byUniqueName[fn.name] = fn
        }
        fun resolveCallee(sym: String): DynamoFunctionDecl? = byId[sym] ?: byUniqueName[sym]

        var hoistedTotal = 0
        val updated = module.rewriteAllFunctions { fn ->
            val (nextFn, hoisted) = runTracked(fn, ::resolveCallee, analysisCache)
            hoistedTotal += hoisted
            nextFn
        }
        return updated to hoistedTotal
    }

    fun run(
        fn: DynamoFunctionDecl,
        resolveCallee: (String) -> DynamoFunctionDecl? = { null }
    ): DynamoFunctionDecl = runTracked(fn, resolveCallee, null).first

    private fun runTracked(
        fn: DynamoFunctionDecl,
        resolveCallee: (String) -> DynamoFunctionDecl?,
        analysisCache: FunctionAnalysisCache?
    ): Pair<DynamoFunctionDecl, Int> {
        if (fn.blocks.size < 2) return fn to 0

        val current = fn
        val loops = analysisCache?.naturalLoops(current) ?: DynamoCfgDomTree(current).computeNaturalLoops(current)
        if (loops.isEmpty()) return current to 0

        val blocks = current.blocks.toMutableList()
        val tryRegions = current.tryRegions.toMutableList()
        var changed = false
        var hoistedCount = 0
        var cachedDom: DynamoCfgDomTree? = analysisCache?.domTree(current)
        var cachedLiveIn: Array<LongArray>? = null

        for (loop in loops) {
            val header = loop.header
            if (header == 0 || header !in blocks.indices) continue
            val body = loop.body

            // Find all outside predecessors of header.
            val currentDom = cachedDom ?: DynamoCfgDomTree(current.copy(blocks = blocks, tryRegions = tryRegions)).also {
                cachedDom = it
            }
            val outsidePreds = currentDom.preds[header].filter { it !in body }
            if (outsidePreds.isEmpty()) continue

            // Collect loop-wide write counts and memory alias flags.
            val loopDefCounts = HashMap<Int, Int>()
            var loopHasCall = false
            var loopClobbersAllFields = false
            var loopClobbersAllStatics = false
            var loopClobbersAllEnvs = false
            var loopClobbersAllMem = false
            val storedFields = HashSet<String>()
            val storedStatics = HashSet<String>()
            val storedEnvs = HashSet<String>()
            val storedMemRegions = HashSet<Long>()

            for (b in body) {
                val block = blocks[b]
                for (ins in block.instructions) {
                    if (ins.dst >= 0) {
                        loopDefCounts[ins.dst] = (loopDefCounts[ins.dst] ?: 0) + 1
                    }
                    when (ins.opcode) {
                        DynamoOpcode.SET_FIELD -> {
                            val sym = current.constantPool.symbols.getOrNull(ins.symbolIndex)
                            if (sym != null) storedFields.add(sym) else loopClobbersAllFields = true
                        }
                        DynamoOpcode.SET_PROP_IC, DynamoOpcode.DELETE_PROP -> {
                            val sym = current.constantPool.symbols.getOrNull(ins.symbolIndex)
                            if (sym != null) storedFields.add(sym) else loopClobbersAllFields = true
                        }
                        DynamoOpcode.SET_STATIC -> {
                            val sym = current.constantPool.symbols.getOrNull(ins.symbolIndex)
                            if (sym != null) storedStatics.add(sym) else loopClobbersAllStatics = true
                        }
                        DynamoOpcode.STORE_ENV, DynamoOpcode.DEFINE_ENV -> {
                            val sym = current.constantPool.symbols.getOrNull(ins.symbolIndex)
                            if (sym != null) storedEnvs.add(sym) else loopClobbersAllEnvs = true
                        }
                        DynamoOpcode.MEM_STORE_F64, DynamoOpcode.MEM_STORE_I32,
                        DynamoOpcode.MEM_STORE_I64, DynamoOpcode.MEM_STORE_U8 -> {
                            val region = DynamoMemoryFlags.regionId(ins.immLong)
                            if (region != 0L) storedMemRegions.add(region) else loopClobbersAllMem = true
                        }
                        DynamoOpcode.MEM_COPY, DynamoOpcode.MEM_FILL -> {
                            loopClobbersAllMem = true
                        }
                        DynamoOpcode.CALL_DIRECT -> {
                            val sym = current.constantPool.symbols.getOrNull(ins.symbolIndex) ?: ""
                            val callee = resolveCallee(sym)
                            if (callee == null || !callee.effects.isReadOnly) {
                                loopHasCall = true
                                loopClobbersAllFields = true
                                loopClobbersAllStatics = true
                                loopClobbersAllEnvs = true
                                loopClobbersAllMem = true
                            }
                        }
                        DynamoOpcode.CALL_VIRTUAL, DynamoOpcode.CALL_METHOD_IC, DynamoOpcode.CALL_DYNAMIC,
                        DynamoOpcode.CONSTRUCT, DynamoOpcode.NEW_INSTANCE, DynamoOpcode.HOST_SYSCALL,
                        DynamoOpcode.AWAIT, DynamoOpcode.YIELD -> {
                            loopHasCall = true
                            loopClobbersAllFields = true
                            loopClobbersAllStatics = true
                            loopClobbersAllEnvs = true
                            loopClobbersAllMem = true
                        }
                        else -> Unit
                    }
                }
            }
            for (r in tryRegions) {
                if (r.catchBlock in body && r.catchReg >= 0) {
                    loopDefCounts[r.catchReg] = (loopDefCounts[r.catchReg] ?: 0) + 1
                }
            }

            val liveInAll = cachedLiveIn ?: livenessAnalyzer.computeBlockLivenessBitsets(
                if (!changed) current else current.copy(blocks = blocks, tryRegions = tryRegions)
            ).first.also { cachedLiveIn = it }
            val liveInHeaderBits = liveInAll[header]

            // Find exit blocks inside the loop (blocks in body that jump to a block outside body).
            val exitDomBlocks = body.filter { b -> blocks[b].allSuccessorIds().any { it !in body } }

            // Collect invariant instructions in RPO order inside the loop body.
            val invariantRegs = HashSet<Int>()
            val toHoist = ArrayList<Triple<Int, Int, DynamoInstruction>>() // (blockId, instrIdx, instr)
            val bodyRpo = currentDom.rpo.filter { it in body }
            val dominatesExitsByBlock = BooleanArray(blocks.size)
            for (b in bodyRpo) {
                dominatesExitsByBlock[b] = exitDomBlocks.all { exitB -> currentDom.dominates(b, exitB) }
            }

            var foundNew = true
            while (foundNew) {
                foundNew = false
                for (b in bodyRpo) {
                    val dominatesExits = dominatesExitsByBlock[b]
                    val instrs = blocks[b].instructions
                    for (idx in instrs.indices) {
                        val ins = instrs[idx]
                        if (ins.opcode == DynamoOpcode.NOP || ins.opcode.isTerminator() || ins.opcode == DynamoOpcode.LOAD_PARAM) continue
                        if (ins.dst < 0) continue
                        if (ins.dst in invariantRegs) continue // already scheduled for hoisting
                        if ((loopDefCounts[ins.dst] ?: 0) != 1) continue
                        val dstWord = ins.dst ushr 6
                        if (dstWord in liveInHeaderBits.indices &&
                            (liveInHeaderBits[dstWord] and (1L shl (ins.dst and 63))) != 0L
                        ) continue

                        var inputsInvariant = true
                        ins.forEachReadReg { r ->
                            if ((loopDefCounts[r] ?: 0) != 0 && r !in invariantRegs) {
                                inputsInvariant = false
                            }
                        }
                        if (!inputsInvariant) continue

                        val safe = isSafeToHoist(
                            ins = ins,
                            fn = current,
                            dominatesExits = dominatesExits,
                            loopHasCall = loopHasCall,
                            loopClobbersAllFields = loopClobbersAllFields,
                            loopClobbersAllStatics = loopClobbersAllStatics,
                            loopClobbersAllEnvs = loopClobbersAllEnvs,
                            loopClobbersAllMem = loopClobbersAllMem,
                            storedFields = storedFields,
                            storedStatics = storedStatics,
                            storedEnvs = storedEnvs,
                            storedMemRegions = storedMemRegions,
                            resolveCallee = resolveCallee
                        )
                        if (safe) {
                            invariantRegs.add(ins.dst)
                            toHoist.add(Triple(b, idx, ins))
                            foundNew = true
                        }
                    }
                }
            }

            if (toHoist.isEmpty()) continue

            // Reuse single outside predecessor if it ends with unconditional JUMP header and shares try-region set;
            // otherwise create a dedicated preheader block.
            val headerTrySet = activeTryRegionSet(header, tryRegions)
            val reusablePreheader = outsidePreds.singleOrNull()?.takeIf { pred ->
                val term = blocks[pred].terminatorOrNull()
                term?.opcode == DynamoOpcode.JUMP &&
                    term.targetBlock == header &&
                    activeTryRegionSet(pred, tryRegions) == headerTrySet
            }

            if (reusablePreheader != null) {
                val preInstrs = blocks[reusablePreheader].instructions.toMutableList()
                val jumpTerm = preInstrs.removeAt(preInstrs.lastIndex)
                for ((_, _, ins) in toHoist) {
                    preInstrs.add(ins)
                }
                preInstrs.add(jumpTerm)
                blocks[reusablePreheader] = blocks[reusablePreheader].copy(instructions = preInstrs)
            } else {
                val preheaderId = blocks.size
                val preInstrs = ArrayList<DynamoInstruction>(toHoist.size + 1)
                for ((_, _, ins) in toHoist) {
                    preInstrs.add(ins)
                }
                preInstrs.add(DynamoInstruction(DynamoOpcode.JUMP, targetBlock = header, line = blocks[header].instructions.firstOrNull()?.line ?: -1))
                blocks.add(DynamoBasicBlock(id = preheaderId, label = "preheader_$header", instructions = preInstrs))

                // Redirect all outside predecessors of header to preheaderId.
                for (pred in outsidePreds) {
                    blocks[pred] = redirectTarget(blocks[pred], header, preheaderId)
                }
            }

            // Replace hoisted instructions with NOP in the loop body.
            val hoistedByBlock = toHoist.groupBy({ it.first }, { it.second })
            for ((b, indices) in hoistedByBlock) {
                val idxSet = indices.toHashSet()
                val replaced = blocks[b].instructions.mapIndexed { i, ins ->
                    if (i in idxSet) DynamoInstruction(DynamoOpcode.NOP, line = ins.line) else ins
                }
                blocks[b] = blocks[b].copy(instructions = replaced)
            }
            changed = true
            hoistedCount += toHoist.size
            cachedDom = null
            cachedLiveIn = null
        }

        return if (!changed) fn to 0 else current.copy(blocks = blocks, tryRegions = tryRegions) to hoistedCount
    }

    private fun isSafeToHoist(
        ins: DynamoInstruction,
        fn: DynamoFunctionDecl,
        dominatesExits: Boolean,
        loopHasCall: Boolean,
        loopClobbersAllFields: Boolean,
        loopClobbersAllStatics: Boolean,
        loopClobbersAllEnvs: Boolean,
        loopClobbersAllMem: Boolean,
        storedFields: Set<String>,
        storedStatics: Set<String>,
        storedEnvs: Set<String>,
        storedMemRegions: Set<Long>,
        resolveCallee: (String) -> DynamoFunctionDecl?
    ): Boolean = when (ins.opcode) {
        DynamoOpcode.CONST_I32,
        DynamoOpcode.CONST_I64,
        DynamoOpcode.CONST_F64,
        DynamoOpcode.CONST_BOOL,
        DynamoOpcode.CONST_STR,
        DynamoOpcode.CONST_NULL,
        DynamoOpcode.CONST_BYTES,
        DynamoOpcode.LOAD_THIS,
        DynamoOpcode.LOAD_PRECOMPILED_REGEX,
        DynamoOpcode.LOAD_FORMAT_TEMPLATE,
        DynamoOpcode.LOAD_PRECOMPILED_OBJECT,
        DynamoOpcode.ADD_I64,
        DynamoOpcode.SUB_I64,
        DynamoOpcode.MUL_I64,
        DynamoOpcode.NEG_I64,
        DynamoOpcode.AND_I64,
        DynamoOpcode.OR_I64,
        DynamoOpcode.XOR_I64,
        DynamoOpcode.SHL_I64,
        DynamoOpcode.SHR_I64,
        DynamoOpcode.USHR_I64,
        DynamoOpcode.CMP_I64,
        DynamoOpcode.ADD_F64,
        DynamoOpcode.SUB_F64,
        DynamoOpcode.MUL_F64,
        DynamoOpcode.DIV_F64,
        DynamoOpcode.REM_F64,
        DynamoOpcode.NEG_F64,
        DynamoOpcode.CMP_F64,
        DynamoOpcode.CONV_I64_F64,
        DynamoOpcode.CONV_F64_I64,
        DynamoOpcode.CONV_I32_I64,
        DynamoOpcode.CONV_I64_I32,
        DynamoOpcode.ADD_I32,
        DynamoOpcode.SUB_I32,
        DynamoOpcode.MUL_I32,
        DynamoOpcode.NEG_I32,
        DynamoOpcode.AND_I32,
        DynamoOpcode.OR_I32,
        DynamoOpcode.XOR_I32,
        DynamoOpcode.SHL_I32,
        DynamoOpcode.SHR_I32,
        DynamoOpcode.USHR_I32,
        DynamoOpcode.CMP_I32,
        DynamoOpcode.CONV_I32_F64,
        DynamoOpcode.CONV_F64_I32,
        DynamoOpcode.F64_TO_BITS_I64,
        DynamoOpcode.I64_BITS_TO_F64,
        DynamoOpcode.SELECT_I32,
        DynamoOpcode.SELECT_I64,
        DynamoOpcode.SELECT_F64,
        DynamoOpcode.SQRT_F64,
        DynamoOpcode.ABS_F64,
        DynamoOpcode.MIN_F64,
        DynamoOpcode.MAX_F64,
        DynamoOpcode.FLOOR_F64,
        DynamoOpcode.CEIL_F64,
        DynamoOpcode.TRUNC_F64,
        DynamoOpcode.COPYSIGN_F64,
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
        DynamoOpcode.HYPOT_F64,
        DynamoOpcode.STR_CONCAT_N,
        DynamoOpcode.MOVE -> true

        DynamoOpcode.DIV_I64, DynamoOpcode.REM_I64,
        DynamoOpcode.DIV_I32, DynamoOpcode.REM_I32 -> dominatesExits
        DynamoOpcode.MEM_LOAD_F64, DynamoOpcode.MEM_LOAD_I32,
        DynamoOpcode.MEM_LOAD_I64, DynamoOpcode.MEM_LOAD_U8,
        DynamoOpcode.MEM_LEN -> {
            val region = DynamoMemoryFlags.regionId(ins.immLong)
            val regionUnaliased = if (region == 0L) storedMemRegions.isEmpty() else region !in storedMemRegions
            DynamoMemoryFlags.isReadOnly(ins.immLong) &&
                dominatesExits &&
                !loopHasCall &&
                !loopClobbersAllMem &&
                regionUnaliased
        }
        DynamoOpcode.LOAD_ENV -> {
            val sym = fn.constantPool.symbols.getOrNull(ins.symbolIndex)
            dominatesExits && !loopHasCall && !loopClobbersAllEnvs && (sym != null && sym !in storedEnvs)
        }
        DynamoOpcode.GET_STATIC -> {
            val sym = fn.constantPool.symbols.getOrNull(ins.symbolIndex)
            dominatesExits && !loopHasCall && !loopClobbersAllStatics && (sym != null && sym !in storedStatics)
        }
        DynamoOpcode.GET_FIELD -> {
            val sym = fn.constantPool.symbols.getOrNull(ins.symbolIndex)
            dominatesExits && !loopHasCall && !loopClobbersAllFields && (sym != null && sym !in storedFields)
        }
        DynamoOpcode.CALL_DIRECT -> {
            val sym = fn.constantPool.symbols.getOrNull(ins.symbolIndex) ?: return false
            val callee = resolveCallee(sym)
            callee != null && callee.effects.isPure && callee.effects.isNoThrow
        }
        else -> false
    }

    private fun redirectTarget(block: DynamoBasicBlock, oldTarget: Int, newTarget: Int): DynamoBasicBlock {
        if (block.instructions.isEmpty()) return block
        val lastIdx = block.instructions.lastIndex
        val term = block.instructions[lastIdx]
        val newTerm = when (term.opcode) {
            DynamoOpcode.JUMP -> if (term.targetBlock == oldTarget) term.copy(targetBlock = newTarget) else term
            DynamoOpcode.BRANCH_IF_TRUE, DynamoOpcode.BRANCH_IF_FALSE -> term.copy(
                targetBlock = if (term.targetBlock == oldTarget) newTarget else term.targetBlock,
                falseBlock = if (term.falseBlock == oldTarget) newTarget else term.falseBlock
            )
            DynamoOpcode.GUARD_TYPE -> if (term.targetBlock >= 0 || term.falseBlock >= 0) {
                term.copy(
                    targetBlock = if (term.targetBlock == oldTarget) newTarget else term.targetBlock,
                    falseBlock = if (term.falseBlock == oldTarget) newTarget else term.falseBlock
                )
            } else {
                term
            }
            DynamoOpcode.SWITCH_TABLE -> term.copy(
                targetBlock = if (term.targetBlock == oldTarget) newTarget else term.targetBlock,
                switchTargets = IntArray(term.switchTargets.size) { i ->
                    if (term.switchTargets[i] == oldTarget) newTarget else term.switchTargets[i]
                }
            )
            else -> term
        }
        if (newTerm == term) return block
        val out = block.instructions.toMutableList()
        out[lastIdx] = newTerm
        return block.copy(instructions = out)
    }
}

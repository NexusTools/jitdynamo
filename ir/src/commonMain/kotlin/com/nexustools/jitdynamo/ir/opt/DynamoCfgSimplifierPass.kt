package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoTryRegion

/**
 * CFG cleanup pass performing identical-target branch folding, empty-trampoline jump threading,
 * linear block chain merging, dead try-region pruning, and unreachable-block compaction.
 */
class DynamoCfgSimplifierPass(
    val threadJumps: Boolean = true,
    val mergeLinearBlocks: Boolean = true,
    val foldIdenticalBranches: Boolean = true,
    val pruneEmptyTryRegions: Boolean = true
) {
    fun runModule(module: DynamoModule): DynamoModule =
        module.rewriteAllFunctions(::run)

    internal fun runModuleTracked(module: DynamoModule): Pair<DynamoModule, Int> {
        var blocksSimplified = 0
        val updated = module.rewriteAllFunctions { fn ->
            val next = run(fn)
            if (next !== fn) {
                val delta = fn.blocks.size - next.blocks.size
                if (delta > 0) blocksSimplified += delta
            }
            next
        }
        return updated to blocksSimplified
    }

    fun run(fn: DynamoFunctionDecl): DynamoFunctionDecl {
        if (fn.blocks.isEmpty()) return fn

        var blocks = fn.blocks
        var tryRegions = fn.tryRegions
        var changed = false

        if (foldIdenticalBranches) {
            val folded = mapListPreservingIdentity(blocks, ::foldBranchesInBlock)
            if (folded !== blocks) {
                blocks = folded
                changed = true
            }
        }

        if (threadJumps) {
            val threaded = threadEmptyJumpTrampolines(blocks, tryRegions)
            if (threaded != null) {
                blocks = threaded.first
                tryRegions = threaded.second
                changed = true
            }
        }

        if (pruneEmptyTryRegions && tryRegions.isNotEmpty()) {
            val filtered = tryRegions.filter { region ->
                if (region.finallyBlock >= 0) return@filter true
                var hasThrowingInstr = false
                for (b in region.tryStartBlock..region.tryEndBlock) {
                    if (b in blocks.indices && blocks[b].instructions.any { it.canThrowException() }) {
                        hasThrowingInstr = true
                        break
                    }
                }
                hasThrowingInstr
            }
            if (filtered.size != tryRegions.size) {
                tryRegions = filtered
                changed = true
            }
        }

        if (mergeLinearBlocks) {
            val merged = mergeLinearChains(blocks, tryRegions)
            if (merged !== blocks) {
                blocks = merged
                changed = true
            }
        }

        val compacted = compactReachableBlocks(blocks, tryRegions)
        if (compacted == null) {
            return if (!changed) fn else fn.copy(blocks = blocks, tryRegions = tryRegions)
        }
        return fn.copy(blocks = compacted.first, tryRegions = compacted.second)
    }

    private fun foldBranchesInBlock(block: DynamoBasicBlock): DynamoBasicBlock {
        if (block.instructions.isEmpty()) return block
        val lastIdx = block.instructions.lastIndex
        val term = block.instructions[lastIdx]
        val replacement: List<DynamoInstruction>? = when (term.opcode) {
            DynamoOpcode.BRANCH_IF_TRUE, DynamoOpcode.BRANCH_IF_FALSE -> {
                if (term.targetBlock >= 0 && term.targetBlock == term.falseBlock) {
                    listOf(DynamoInstruction(DynamoOpcode.JUMP, targetBlock = term.targetBlock, line = term.line))
                } else {
                    null
                }
            }
            DynamoOpcode.SWITCH_TABLE -> {
                if (term.targetBlock >= 0 && term.switchTargets.all { it == term.targetBlock }) {
                    listOf(DynamoInstruction(DynamoOpcode.JUMP, targetBlock = term.targetBlock, line = term.line))
                } else {
                    null
                }
            }
            DynamoOpcode.GUARD_TYPE -> {
                if (term.targetBlock >= 0 && term.falseBlock >= 0 && term.targetBlock == term.falseBlock) {
                    if (term.dst >= 0 && term.dst != term.srcA) {
                        listOf(
                            DynamoInstruction(DynamoOpcode.MOVE, dst = term.dst, srcA = term.srcA, line = term.line),
                            DynamoInstruction(DynamoOpcode.JUMP, targetBlock = term.targetBlock, line = term.line)
                        )
                    } else {
                        listOf(DynamoInstruction(DynamoOpcode.JUMP, targetBlock = term.targetBlock, line = term.line))
                    }
                } else {
                    null
                }
            }
            else -> null
        }
        if (replacement == null) return block
        val out = ArrayList<DynamoInstruction>(block.instructions.size + 1)
        for (i in 0 until lastIdx) {
            out.add(block.instructions[i])
        }
        out.addAll(replacement)
        return block.copy(instructions = out)
    }

    private fun threadEmptyJumpTrampolines(
        blocks: List<DynamoBasicBlock>,
        tryRegions: List<DynamoTryRegion>
    ): Pair<List<DynamoBasicBlock>, List<DynamoTryRegion>>? {
        val tryHandlers = HashSet<Int>()
        for (region in tryRegions) {
            if (region.catchBlock >= 0) tryHandlers.add(region.catchBlock)
            if (region.finallyBlock >= 0) tryHandlers.add(region.finallyBlock)
        }
        val trampolineTarget = IntArray(blocks.size) { -1 }
        var hasAnyTrampoline = false
        for (b in blocks.indices) {
            if (b in tryHandlers) continue
            val instrs = blocks[b].instructions
            if (instrs.isEmpty()) continue
            val term = instrs.last()
            if (term.opcode == DynamoOpcode.JUMP && term.targetBlock in blocks.indices && term.targetBlock != b) {
                var onlyNopsBefore = true
                for (i in 0 until instrs.lastIndex) {
                    if (instrs[i].opcode != DynamoOpcode.NOP) {
                        onlyNopsBefore = false
                        break
                    }
                }
                if (onlyNopsBefore &&
                    activeTryRegionSet(b, tryRegions) == activeTryRegionSet(term.targetBlock, tryRegions)
                ) {
                    trampolineTarget[b] = term.targetBlock
                    hasAnyTrampoline = true
                }
            }
        }
        if (!hasAnyTrampoline) return null

        fun resolve(start: Int): Int {
            if (start !in blocks.indices) return start
            var cur = start
            val seen = HashSet<Int>()
            while (cur in blocks.indices && trampolineTarget[cur] >= 0 && seen.add(cur)) {
                cur = trampolineTarget[cur]
            }
            return cur
        }

        val resolvedAll = IntArray(blocks.size) { i -> resolve(i) }
        var anyChanged = false
        val newBlocks = mapListPreservingIdentity(blocks) { block ->
            val newInstrs = mapListPreservingIdentity(block.instructions) { instr ->
                when (instr.opcode) {
                    DynamoOpcode.JUMP -> {
                        val t = resolvedAll[instr.targetBlock]
                        if (t != instr.targetBlock) instr.copy(targetBlock = t) else instr
                    }
                    DynamoOpcode.BRANCH_IF_TRUE, DynamoOpcode.BRANCH_IF_FALSE -> {
                        val t = resolvedAll[instr.targetBlock]
                        val f = resolvedAll[instr.falseBlock]
                        if (t == f) {
                            DynamoInstruction(DynamoOpcode.JUMP, targetBlock = t, line = instr.line)
                        } else if (t != instr.targetBlock || f != instr.falseBlock) {
                            instr.copy(targetBlock = t, falseBlock = f)
                        } else {
                            instr
                        }
                    }
                    DynamoOpcode.GUARD_TYPE -> {
                        if (instr.targetBlock >= 0 && instr.falseBlock >= 0) {
                            val t = resolvedAll[instr.targetBlock]
                            val f = resolvedAll[instr.falseBlock]
                            if (t != instr.targetBlock || f != instr.falseBlock) {
                                instr.copy(targetBlock = t, falseBlock = f)
                            } else {
                                instr
                            }
                        } else {
                            instr
                        }
                    }
                    DynamoOpcode.SWITCH_TABLE -> {
                        val defT = resolvedAll[instr.targetBlock]
                        var changed = defT != instr.targetBlock
                        val newTargets = IntArray(instr.switchTargets.size) { i ->
                            val nt = resolvedAll[instr.switchTargets[i]]
                            if (nt != instr.switchTargets[i]) changed = true
                            nt
                        }
                        if (changed) {
                            if (newTargets.all { it == defT }) {
                                DynamoInstruction(DynamoOpcode.JUMP, targetBlock = defT, line = instr.line)
                            } else {
                                instr.copy(targetBlock = defT, switchTargets = newTargets)
                            }
                        } else {
                            instr
                        }
                    }
                    else -> instr
                }
            }
            if (newInstrs !== block.instructions) {
                anyChanged = true
                block.copy(instructions = newInstrs)
            } else {
                block
            }
        }

        val newTryRegions = mapListPreservingIdentity(tryRegions) { region ->
            val nc = if (region.catchBlock in resolvedAll.indices) resolvedAll[region.catchBlock] else region.catchBlock
            val nf = if (region.finallyBlock in resolvedAll.indices) resolvedAll[region.finallyBlock] else region.finallyBlock
            if (nc != region.catchBlock || nf != region.finallyBlock) {
                anyChanged = true
                region.copy(catchBlock = nc, finallyBlock = nf)
            } else {
                region
            }
        }
        return if (!anyChanged) null else newBlocks to newTryRegions
    }

    private fun mergeLinearChains(
        blocksInput: List<DynamoBasicBlock>,
        tryRegions: List<DynamoTryRegion>
    ): List<DynamoBasicBlock> {
        var blocks: MutableList<DynamoBasicBlock>? = null
        val tryHandlers = HashSet<Int>()
        for (r in tryRegions) {
            if (r.catchBlock >= 0) tryHandlers.add(r.catchBlock)
            if (r.finallyBlock >= 0) tryHandlers.add(r.finallyBlock)
        }

        val retired = BooleanArray(blocksInput.size)
        var changed = true
        while (changed) {
            changed = false
            val activeBlocks = blocks ?: blocksInput
            val reachable = BooleanArray(activeBlocks.size)
            val q = ArrayDeque<Int>()
            if (activeBlocks.isNotEmpty() && !retired[0]) {
                reachable[0] = true
                q.addLast(0)
            }
            while (q.isNotEmpty()) {
                val cur = q.removeFirst()
                activeBlocks[cur].forEachAllSuccessorId { s ->
                    if (s in activeBlocks.indices && !retired[s] && !reachable[s]) {
                        reachable[s] = true
                        q.addLast(s)
                    }
                }
                for (region in tryRegions) {
                    if (cur in region.tryStartBlock..region.tryEndBlock) {
                        if (region.catchBlock in activeBlocks.indices && !retired[region.catchBlock] && !reachable[region.catchBlock]) {
                            reachable[region.catchBlock] = true
                            q.addLast(region.catchBlock)
                        }
                        if (region.finallyBlock in activeBlocks.indices && !retired[region.finallyBlock] && !reachable[region.finallyBlock]) {
                            reachable[region.finallyBlock] = true
                            q.addLast(region.finallyBlock)
                        }
                    }
                }
            }
            val predCount = IntArray(activeBlocks.size)
            for (b in activeBlocks.indices) {
                if (retired[b] || !reachable[b]) continue
                activeBlocks[b].forEachAllSuccessorId { s ->
                    if (s in activeBlocks.indices && !retired[s]) {
                        predCount[s]++
                    }
                }
            }

            for (a in activeBlocks.indices) {
                if (retired[a] || !reachable[a]) continue
                val aInstrs = activeBlocks[a].instructions
                val term = aInstrs.lastOrNull() ?: continue
                if (term.opcode != DynamoOpcode.JUMP) continue
                val b = term.targetBlock
                if (b == a || b !in activeBlocks.indices || retired[b]) continue
                if (b == 0 || b in tryHandlers || predCount[b] != 1) continue
                if (activeTryRegionSet(a, tryRegions) != activeTryRegionSet(b, tryRegions)) continue

                val mutableBlocks = blocks ?: activeBlocks.toMutableList().also { blocks = it }
                val merged = ArrayList<DynamoInstruction>(aInstrs.size + mutableBlocks[b].instructions.size)
                for (i in 0 until aInstrs.lastIndex) {
                    val ins = aInstrs[i]
                    if (ins.opcode != DynamoOpcode.NOP) merged.add(ins)
                }
                val bInstrs = mutableBlocks[b].instructions
                for (i in bInstrs.indices) {
                    val ins = bInstrs[i]
                    if (ins.opcode != DynamoOpcode.NOP || i == bInstrs.lastIndex) {
                        merged.add(ins)
                    }
                }
                mutableBlocks[a] = mutableBlocks[a].copy(instructions = merged)
                retired[b] = true
                changed = true
                break
            }
        }

        return blocks ?: blocksInput
    }

    private fun compactReachableBlocks(
        blocks: List<DynamoBasicBlock>,
        tryRegions: List<DynamoTryRegion>
    ): Pair<List<DynamoBasicBlock>, List<DynamoTryRegion>>? {
        val reachable = BooleanArray(blocks.size)
        val queue = ArrayDeque<Int>()
        if (blocks.isNotEmpty()) {
            reachable[0] = true
            queue.addLast(0)
        }
        while (queue.isNotEmpty()) {
            val b = queue.removeFirst()
            blocks[b].forEachAllSuccessorId { succ ->
                if (succ in blocks.indices && !reachable[succ]) {
                    reachable[succ] = true
                    queue.addLast(succ)
                }
            }
            for (region in tryRegions) {
                if (b in region.tryStartBlock..region.tryEndBlock) {
                    if (region.catchBlock in blocks.indices && !reachable[region.catchBlock]) {
                        reachable[region.catchBlock] = true
                        queue.addLast(region.catchBlock)
                    }
                    if (region.finallyBlock in blocks.indices && !reachable[region.finallyBlock]) {
                        reachable[region.finallyBlock] = true
                        queue.addLast(region.finallyBlock)
                    }
                }
            }
        }

        val oldToNew = IntArray(blocks.size) { -1 }
        var nextId = 0
        var hasUnreachableOrReorder = false
        for (i in blocks.indices) {
            if (reachable[i]) {
                if (nextId != i || blocks[i].id != nextId) {
                    hasUnreachableOrReorder = true
                }
                oldToNew[i] = nextId++
            } else {
                hasUnreachableOrReorder = true
            }
        }

        var hasInlineNops = false
        for (b in blocks) {
            val instrs = b.instructions
            for (i in 0 until instrs.lastIndex) {
                if (instrs[i].opcode == DynamoOpcode.NOP) {
                    hasInlineNops = true
                    break
                }
            }
            if (hasInlineNops) break
        }

        if (!hasUnreachableOrReorder && !hasInlineNops) {
            return null
        }

        val compactedBlocks = buildList {
            for (oldId in blocks.indices) {
                if (!reachable[oldId]) continue
                val newId = oldToNew[oldId]
                val rawInstrs = blocks[oldId].instructions
                val cleaned = ArrayList<DynamoInstruction>(rawInstrs.size)
                for (i in rawInstrs.indices) {
                    val ins = rawInstrs[i]
                    if (ins.opcode == DynamoOpcode.NOP && i < rawInstrs.lastIndex) continue
                    cleaned.add(ins.remapBlockTargets(oldToNew))
                }
                add(DynamoBasicBlock(id = newId, label = blocks[oldId].label, instructions = cleaned))
            }
        }

        val compactedTryRegions = buildList {
            for (region in tryRegions) {
                var minNew = Int.MAX_VALUE
                var maxNew = Int.MIN_VALUE
                for (oldB in region.tryStartBlock..region.tryEndBlock) {
                    val mapped = oldToNew.getOrElse(oldB) { -1 }
                    if (mapped >= 0) {
                        if (mapped < minNew) minNew = mapped
                        if (mapped > maxNew) maxNew = mapped
                    }
                }
                if (minNew <= maxNew) {
                    val newCatch = oldToNew.getOrElse(region.catchBlock) { -1 }
                    val newFinally = if (region.finallyBlock >= 0) oldToNew.getOrElse(region.finallyBlock) { -1 } else -1
                    if (newCatch >= 0) {
                        add(
                            region.copy(
                                tryStartBlock = minNew,
                                tryEndBlock = maxNew,
                                catchBlock = newCatch,
                                finallyBlock = newFinally
                            )
                        )
                    }
                }
            }
        }

        return compactedBlocks to compactedTryRegions
    }
}

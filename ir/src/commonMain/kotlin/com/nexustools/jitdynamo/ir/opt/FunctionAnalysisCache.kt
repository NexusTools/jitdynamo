package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoTryRegion

internal class FunctionDefUse(
    val defCounts: IntArray,
    val readCounts: IntArray,
    val singleDefBlock: IntArray,
    val singleDefIndex: IntArray
)

/**
 * Lazily-invalidated per-function analysis cache shared across built-in optimization passes
 * within a [DynamoOptimizationPipeline] run, avoiding redundant dominator-tree, natural-loop,
 * and def-use rebuilds when a function's CFG has not changed.
 */
internal class FunctionAnalysisCache {
    private class Entry(
        var blocks: List<DynamoBasicBlock>,
        var tryRegions: List<DynamoTryRegion>,
        var registerCount: Int,
        var domTree: DynamoCfgDomTree? = null,
        var naturalLoops: List<NaturalLoopInfo>? = null,
        var loopDepths: IntArray? = null,
        var defUse: FunctionDefUse? = null
    )

    private val entries = HashMap<String, Entry>()

    private fun entryFor(fn: DynamoFunctionDecl): Entry {
        val existing = entries[fn.id]
        if (existing != null) {
            if (existing.blocks !== fn.blocks || existing.tryRegions !== fn.tryRegions) {
                existing.blocks = fn.blocks
                existing.tryRegions = fn.tryRegions
                existing.registerCount = fn.registerCount
                existing.domTree = null
                existing.naturalLoops = null
                existing.loopDepths = null
                existing.defUse = null
            } else if (existing.registerCount != fn.registerCount) {
                existing.registerCount = fn.registerCount
                existing.defUse = null
            }
            return existing
        }
        return Entry(fn.blocks, fn.tryRegions, fn.registerCount).also { entries[fn.id] = it }
    }

    fun domTree(fn: DynamoFunctionDecl): DynamoCfgDomTree {
        val entry = entryFor(fn)
        return entry.domTree ?: DynamoCfgDomTree(fn).also { entry.domTree = it }
    }

    fun naturalLoops(fn: DynamoFunctionDecl): List<NaturalLoopInfo> {
        val entry = entryFor(fn)
        entry.naturalLoops?.let { return it }
        val dom = entry.domTree ?: DynamoCfgDomTree(fn).also { entry.domTree = it }
        return dom.computeNaturalLoops(fn).also { entry.naturalLoops = it }
    }

    fun loopDepths(fn: DynamoFunctionDecl): IntArray {
        val entry = entryFor(fn)
        entry.loopDepths?.let { return it }
        val loops = naturalLoops(fn)
        val depths = IntArray(fn.blocks.size)
        for (loop in loops) {
            for (b in loop.body) {
                if (b in depths.indices) {
                    depths[b]++
                }
            }
        }
        entry.loopDepths = depths
        return depths
    }

    fun defUse(fn: DynamoFunctionDecl): FunctionDefUse {
        val entry = entryFor(fn)
        entry.defUse?.let { return it }
        val regCount = fn.registerCount
        val defCounts = IntArray(regCount)
        val readCounts = IntArray(regCount)
        val singleDefBlock = IntArray(regCount) { -1 }
        val singleDefIndex = IntArray(regCount) { -1 }

        for (bIdx in fn.blocks.indices) {
            val instrs = fn.blocks[bIdx].instructions
            for (iIdx in instrs.indices) {
                val instr = instrs[iIdx]
                instr.forEachReadReg { r ->
                    if (r in 0 until regCount) {
                        readCounts[r]++
                    }
                }
                val dst = instr.dst
                if (dst in 0 until regCount) {
                    val c = defCounts[dst] + 1
                    defCounts[dst] = c
                    if (c == 1) {
                        singleDefBlock[dst] = bIdx
                        singleDefIndex[dst] = iIdx
                    } else {
                        singleDefBlock[dst] = -1
                        singleDefIndex[dst] = -1
                    }
                }
            }
        }
        for (region in fn.tryRegions) {
            val cReg = region.catchReg
            if (cReg in 0 until regCount) {
                defCounts[cReg]++
                singleDefBlock[cReg] = -1
                singleDefIndex[cReg] = -1
            }
        }
        return FunctionDefUse(defCounts, readCounts, singleDefBlock, singleDefIndex).also {
            entry.defUse = it
        }
    }

    fun invalidate(fnId: String) {
        entries.remove(fnId)
    }

    fun clear() {
        entries.clear()
    }
}

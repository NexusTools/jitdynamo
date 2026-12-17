package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoType

/**
 * Tail-call optimization pass converting self-recursive tail `CALL_DIRECT` + `RETURN` sequences
 * (outside active try regions) into parallel parameter-register `MOVE`s and a `JUMP` to a
 * post-prologue loop header.
 */
class DynamoTailCallOptimizerPass {
    fun runModule(module: DynamoModule): DynamoModule =
        runModuleTracked(module).first

    internal fun runModuleTracked(module: DynamoModule): Pair<DynamoModule, Int> {
        var totalEliminated = 0
        val updated = module.rewriteAllFunctions { fn ->
            val (nextFn, count) = runTracked(fn)
            totalEliminated += count
            nextFn
        }
        return updated to totalEliminated
    }

    fun run(fn: DynamoFunctionDecl): DynamoFunctionDecl = runTracked(fn).first

    private fun runTracked(fn: DynamoFunctionDecl): Pair<DynamoFunctionDecl, Int> {
        if (fn.blocks.isEmpty() || fn.isAsync || fn.isGenerator) return fn to 0

        // Find all self-recursive tail calls outside try regions.
        val tailCallBlocks = ArrayList<Pair<Int, Int>>() // (blockIdx, callInstrIdx)
        for (bIdx in fn.blocks.indices) {
            if (fn.tryRegions.any { bIdx in it.tryStartBlock..it.tryEndBlock }) continue
            val instrs = fn.blocks[bIdx].instructions
            for (i in instrs.indices) {
                val instr = instrs[i]
                if (instr.opcode != DynamoOpcode.CALL_DIRECT) continue
                val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex) ?: continue
                if (sym != fn.id && sym != fn.name) continue
                if (isTailReturnSequence(instrs, i, instr.dst)) {
                    tailCallBlocks.add(bIdx to i)
                    break
                }
            }
        }

        if (tailCallBlocks.isEmpty()) return fn to 0

        // Determine maximum parameter index referenced by LOAD_PARAM or tail-call argRegs.
        var maxParamIndex = fn.params.lastIndex
        for (block in fn.blocks) {
            for (instr in block.instructions) {
                if (instr.opcode == DynamoOpcode.LOAD_PARAM) {
                    val p = instr.immLong.toInt()
                    if (p > maxParamIndex) maxParamIndex = p
                }
            }
        }
        for ((bIdx, callIdx) in tailCallBlocks) {
            val call = fn.blocks[bIdx].instructions[callIdx]
            if (call.argRegs.lastIndex > maxParamIndex) {
                maxParamIndex = call.argRegs.lastIndex
            }
        }

        val regTypes = fn.registerTypes.toMutableList()
        fun allocReg(type: DynamoType): Int {
            val id = regTypes.size
            regTypes.add(type)
            return id
        }

        // Canonical parameter registers hold loop-carried parameter values across tail iterations.
        val paramCount = (maxParamIndex + 1).coerceAtLeast(0)
        val canonicalParamRegs = IntArray(paramCount) { pIdx ->
            val pType = fn.params.getOrNull(pIdx)?.type ?: DynamoType.Dynamic
            allocReg(pType)
        }
        val scratchArgRegs = IntArray(paramCount) { pIdx ->
            val pType = fn.params.getOrNull(pIdx)?.type ?: DynamoType.Dynamic
            allocReg(pType)
        }

        // Shift all existing blocks by +1 so block 0 is the parameter-load prologue and block 1 is loop header.
        val loopHeaderBlockId = 1
        val prologueInstrs = ArrayList<DynamoInstruction>(paramCount + 1)
        for (pIdx in 0 until paramCount) {
            prologueInstrs.add(DynamoInstruction(DynamoOpcode.LOAD_PARAM, dst = canonicalParamRegs[pIdx], immLong = pIdx.toLong()))
        }
        prologueInstrs.add(DynamoInstruction(DynamoOpcode.JUMP, targetBlock = loopHeaderBlockId))

        val tailBlockMap = tailCallBlocks.toMap()
        val oldToNew = IntArray(fn.blocks.size) { it + 1 }

        val newBlocks = ArrayList<DynamoBasicBlock>(fn.blocks.size + 1)
        newBlocks.add(DynamoBasicBlock(id = 0, label = "tco_prologue", instructions = prologueInstrs))

        for (bIdx in fn.blocks.indices) {
            val block = fn.blocks[bIdx]
            val tailIdx = tailBlockMap[bIdx]
            val outInstrs = ArrayList<DynamoInstruction>(block.instructions.size + paramCount * 2)

            if (tailIdx != null) {
                for (i in 0 until tailIdx) {
                    outInstrs.add(rewriteLoadParamAndTargets(block.instructions[i], canonicalParamRegs, oldToNew))
                }
                val call = block.instructions[tailIdx]
                // Parallel copy via scratch registers so swapped arguments like gcd(b, a % b) never clobber.
                for (pIdx in 0 until paramCount) {
                    if (pIdx < call.argRegs.size) {
                        outInstrs.add(
                            DynamoInstruction(
                                DynamoOpcode.MOVE,
                                dst = scratchArgRegs[pIdx],
                                srcA = call.argRegs[pIdx],
                                line = call.line
                            )
                        )
                    } else {
                        outInstrs.add(DynamoInstruction(DynamoOpcode.CONST_NULL, dst = scratchArgRegs[pIdx], line = call.line))
                    }
                }
                for (pIdx in 0 until paramCount) {
                    outInstrs.add(
                        DynamoInstruction(
                            DynamoOpcode.MOVE,
                            dst = canonicalParamRegs[pIdx],
                            srcA = scratchArgRegs[pIdx],
                            line = call.line
                        )
                    )
                }
                outInstrs.add(DynamoInstruction(DynamoOpcode.JUMP, targetBlock = loopHeaderBlockId, line = call.line))
            } else {
                for (instr in block.instructions) {
                    outInstrs.add(rewriteLoadParamAndTargets(instr, canonicalParamRegs, oldToNew))
                }
            }

            newBlocks.add(DynamoBasicBlock(id = bIdx + 1, label = block.label, instructions = outInstrs))
        }

        val newTryRegions = fn.tryRegions.map { region ->
            region.copy(
                tryStartBlock = region.tryStartBlock + 1,
                tryEndBlock = region.tryEndBlock + 1,
                catchBlock = region.catchBlock + 1,
                finallyBlock = if (region.finallyBlock >= 0) region.finallyBlock + 1 else -1
            )
        }

        return fn.copy(
            blocks = newBlocks,
            tryRegions = newTryRegions,
            registerCount = regTypes.size,
            registerTypes = regTypes
        ) to tailCallBlocks.size
    }

    private fun rewriteLoadParamAndTargets(
        instr: DynamoInstruction,
        canonicalParamRegs: IntArray,
        oldToNew: IntArray
    ): DynamoInstruction {
        if (instr.opcode == DynamoOpcode.LOAD_PARAM) {
            val pIdx = instr.immLong.toInt()
            if (pIdx in canonicalParamRegs.indices) {
                return DynamoInstruction(
                    DynamoOpcode.MOVE,
                    dst = instr.dst,
                    srcA = canonicalParamRegs[pIdx],
                    line = instr.line
                )
            }
        }
        return instr.remapBlockTargets(oldToNew)
    }

    private fun isTailReturnSequence(
        instructions: List<DynamoInstruction>,
        callIndex: Int,
        callDst: Int
    ): Boolean {
        var trackedReg = callDst
        for (j in (callIndex + 1) until instructions.size) {
            val next = instructions[j]
            when (next.opcode) {
                DynamoOpcode.NOP -> Unit
                DynamoOpcode.MOVE -> {
                    if (next.srcA == trackedReg && next.dst >= 0) {
                        trackedReg = next.dst
                    } else {
                        return false
                    }
                }
                DynamoOpcode.RETURN -> return trackedReg >= 0 && next.srcA == trackedReg
                DynamoOpcode.RETURN_VOID -> return callDst < 0
                else -> return false
            }
        }
        return false
    }
}
